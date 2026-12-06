// slicercore: the slicing engine of the app, a small command-line program around OrcaSlicer's libslic3r.
//
// The app runs it as a separate process and talks to it through files and stdout lines:
//   slicercore version
//   slicercore describe <resources-dir> <data-dir> [<printer> [<process>]]
//   slicercore arrange  <resources-dir> <data-dir> <job.json>
//   slicercore slice    <resources-dir> <data-dir> <job.json> <out.gcode>
//
// stdout protocol, one message per line:
//   PROGRESS <percent> <text>
//   RESULT <json>            (always the last line; {"ok":false,"error":...} on failure)
// Diagnostics go to stderr.
//
// <data-dir>/system holds the vendor profiles (Anycubic, OrcaFilamentLibrary, ...), exactly as OrcaSlicer keeps them.
// Preset resolution, the filament merge for multi-material (ACE) and the slicing itself are OrcaSlicer's own code;
// this program only does what the desktop GUI does around them (plate, bed type, flush volumes, prime tower).

#include "libslic3r/libslic3r.h"
#include "libslic3r_version.h"
#include "libslic3r/AppConfig.hpp"
#include "libslic3r/Arrange.hpp"
#include "libslic3r/BoundingBox.hpp"
#include "libslic3r/Exception.hpp"
#include "libslic3r/ExtrusionEntity.hpp"
#include "libslic3r/FlushVolCalc.hpp"
#include "libslic3r/GCode/GCodeProcessor.hpp"
#include "libslic3r/GCode/GCodeStatistics.hpp"
#include "libslic3r/GCode/WipeTower.hpp"
#include "libslic3r/GCode/WipeTowerEstimate.hpp"
#include "libslic3r/Geometry.hpp"
#include "libslic3r/LocalesUtils.hpp"
#include "libslic3r/Model.hpp"
#include "libslic3r/TriangleSelector.hpp"
#include "libslic3r/ModelArrange.hpp"
#include "libslic3r/Preset.hpp"
#include "libslic3r/PresetBundle.hpp"
#include "libslic3r/Print.hpp"
#include "libslic3r/PrintConfig.hpp"
#include "libslic3r/Utils.hpp"

#include "Thumbnail.hpp"

#include <boost/algorithm/string.hpp>
#include <boost/algorithm/string/predicate.hpp>
#include <nlohmann/json.hpp>

#include <algorithm>
#include <cfloat>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <exception>
#include <fstream>
#include <iostream>
#include <array>
#include <unordered_map>
#include <iterator>
#include <map>
#include <memory>
#include <set>
#include <sstream>
#include <stdexcept>
#include <string>
#include <vector>

using namespace Slic3r;
using json = nlohmann::json;

namespace {

// ---------------------------------------------------------------------------------------------------------------------
// Output

void print_line(const std::string &tag, const std::string &payload)
{
    std::cout << tag << ' ' << payload << '\n' << std::flush;
}

void progress(int percent, const std::string &text)
{
    print_line("PROGRESS", std::to_string(percent) + " " + text);
}

void result(const json &j)
{
    print_line("RESULT", j.dump());
}

struct UserError : std::runtime_error
{
    using std::runtime_error::runtime_error;
};

// The settings the app shows. Everything else stays as the presets define it.
// A single value for a setting that is a list (one entry per extruder variant, e.g. speeds): repeat it, so the list
// keeps its length.
std::string same_length(const DynamicPrintConfig &config, const std::string &key, const std::string &value)
{
    const auto *vec = dynamic_cast<const ConfigOptionVectorBase *>(config.option(key));
    if (vec == nullptr || vec->size() <= 1 || value.find(',') != std::string::npos)
        return value;
    std::vector<std::string> values(vec->size(), value);
    return boost::join(values, ",");
}

const std::vector<std::string> &ui_keys()
{
    static const std::vector<std::string> keys = {
        "layer_height",
        "sparse_infill_density", "sparse_infill_pattern", "infill_combination",
        "wall_loops",
        "enable_support", "support_type", "support_on_build_plate_only",
        "support_filament", "support_interface_filament",
        "brim_type", "skirt_loops",
        "spiral_mode",
        "thick_bridges", "enable_extra_bridge_layer",
        "fuzzy_skin", "fuzzy_skin_thickness", "fuzzy_skin_point_distance",
        "initial_layer_print_height",
        "top_shell_layers", "bottom_shell_layers",
        "enable_prime_tower", "prime_tower_width",
        // Speed (mm/s) and acceleration (mm/s²)
        "outer_wall_speed", "inner_wall_speed", "sparse_infill_speed", "internal_solid_infill_speed",
        "top_surface_speed", "gap_infill_speed", "bridge_speed", "support_speed", "initial_layer_speed",
        "initial_layer_infill_speed", "travel_speed", "enable_overhang_speed", "slowdown_for_curled_perimeters",
        "default_acceleration", "outer_wall_acceleration", "inner_wall_acceleration", "top_surface_acceleration",
        "initial_layer_acceleration",
        // Flow
        "print_flow_ratio", "top_solid_infill_flow_ratio", "bottom_solid_infill_flow_ratio", "bridge_flow",
        "internal_bridge_flow",
        // Quality: seam, walls, surfaces, accuracy, line widths
        "seam_position", "seam_slope_type", "staggered_inner_seams", "wall_generator", "wall_sequence",
        "precise_outer_wall", "only_one_wall_top", "detect_overhang_wall", "ensure_vertical_shell_thickness",
        "top_surface_pattern", "bottom_surface_pattern", "ironing_type", "ironing_flow", "ironing_spacing",
        "ironing_speed", "reduce_crossing_wall", "elefant_foot_compensation", "xy_hole_compensation",
        "xy_contour_compensation", "line_width", "outer_wall_line_width", "inner_wall_line_width",
        "top_surface_line_width", "sparse_infill_line_width",
    };
    return keys;
}

// ---------------------------------------------------------------------------------------------------------------------
// Presets

struct Engine
{
    std::unique_ptr<AppConfig>    app_config;
    std::unique_ptr<PresetBundle> bundle;

    void load(const std::string &resources, const std::string &data)
    {
        set_resources_dir(resources);
        set_data_dir(data);
        app_config = std::make_unique<AppConfig>();
        bundle     = std::make_unique<PresetBundle>();
        std::string errors;
        bundle->load_presets(*app_config, ForwardCompatibilitySubstitutionRule::EnableSilent, PresetBundle::PresetPreferences(), &errors, false);
        if (!errors.empty())
            std::cerr << "preset warnings: " << errors << std::endl;
        if (bundle->printers.size() == 0)
            throw UserError("Keine Druckerprofile gefunden (" + data + "/system).");
        // The desktop app shows only the printers and filaments installed in its setup wizard (app config);
        // PresetCollection::select_preset_by_name() silently picks another preset for a hidden one. We ship only
        // the profiles we offer, so all of them are installed.
        for (Preset &p : bundle->printers)
            p.is_visible = true;
        for (Preset &p : bundle->prints)
            p.is_visible = true;
        for (Preset &p : bundle->filaments)
            p.is_visible = true;
    }

    void select_printer(const std::string &printer)
    {
        if (printer.empty())
            return;
        if (!bundle->printers.select_preset_by_name(printer, true) || bundle->printers.get_selected_preset_name() != printer)
            throw UserError("Druckerprofil nicht gefunden: " + printer);
        // Like the GUI after a printer change: pick a compatible process and filament if the current ones are not.
        bundle->update_compatible(PresetSelectCompatibleType::Always, PresetSelectCompatibleType::Always);
        // update_compatible() never unselects the built-in "- Default Print -" (selected at load, as the app config is
        // empty), so pick the printer's own default process like the desktop app's setup does.
        const Preset &current = bundle->prints.get_selected_preset();
        if (current.is_default || !current.is_compatible || !current.is_system) {
            // Some printers list several defaults ("0.20mm Standard @…;0.08mm Standard @…"): the first one counts.
            std::string preferred = bundle->printers.get_selected_preset().config.opt_string("default_print_profile");
            preferred             = preferred.substr(0, preferred.find(';'));
            const Preset     *choice    = bundle->prints.find_preset(preferred, false);
            // The Kobra X names its default "… @Anycubic Kobra X 0.4 nozzle", its qualities "… @Anycubic Kobra X".
            if (!usable_process(choice) && boost::ends_with(preferred, " nozzle")) {
                const size_t cut = preferred.rfind(' ', preferred.size() - 8);
                if (cut != std::string::npos)
                    choice = bundle->prints.find_preset(preferred.substr(0, cut), false);
            }
            if (!usable_process(choice)) {
                choice = nullptr;
                for (const Preset &p : bundle->prints)
                    if (usable_process(&p)) {
                        choice = &p;
                        break;
                    }
            }
            if (choice == nullptr)
                throw UserError("Kein Qualitätsprofil für " + printer + " gefunden.");
            const std::string name = choice->name;
            if (!bundle->prints.select_preset_by_name(name, true) || bundle->prints.get_selected_preset_name() != name)
                throw UserError("Qualitätsprofil nicht wählbar: " + name);
        }
    }

    static bool usable_process(const Preset *p) { return p != nullptr && p->is_system && !p->is_default && p->is_compatible; }

    void select_process(const std::string &process)
    {
        if (process.empty())
            return;
        // Only Anycubic's (and our) process profiles for the selected printer, never the built-in default.
        if (!usable_process(bundle->prints.find_preset(process, false)))
            throw UserError("Qualitätsprofil nicht gefunden: " + process);
        if (!bundle->prints.select_preset_by_name(process, true) || bundle->prints.get_selected_preset_name() != process)
            throw UserError("Qualitätsprofil nicht gefunden: " + process);
    }

    void select_filaments(const std::vector<std::string> &names)
    {
        if (names.empty())
            return;
        for (const std::string &name : names)
            if (bundle->filaments.find_preset(name, false) == nullptr)
                throw UserError("Filamentprofil nicht gefunden: " + name);
        if (!bundle->filaments.select_preset_by_name(names.front(), true) || bundle->filaments.get_selected_preset_name() != names.front())
            throw UserError("Filamentprofil nicht wählbar: " + names.front());
        bundle->filament_presets = names;
        bundle->update_multi_material_filament_presets();
    }
};

std::string first_string(const DynamicPrintConfig &config, const std::string &key)
{
    if (const auto *opt = config.option<ConfigOptionStrings>(key); opt != nullptr && !opt->values.empty())
        return opt->values.front();
    if (const auto *opt = config.option<ConfigOptionString>(key); opt != nullptr)
        return opt->value;
    return {};
}

BoundingBoxf bed_box(const DynamicPrintConfig &config)
{
    const auto *area = config.option<ConfigOptionPoints>("printable_area");
    if (area == nullptr || area->values.empty())
        throw UserError("Druckerprofil ohne Bauplatte (printable_area).");
    return BoundingBoxf(area->values);
}

json option_choices(const std::string &key)
{
    const ConfigOptionDef *def = print_config_def.get(key);
    json out = json::object();
    if (def == nullptr)
        return out;
    out["label"] = def->label;
    switch (def->type) {
    case coEnum: out["type"] = "enum"; break;
    case coBool: out["type"] = "bool"; break;
    case coInt: out["type"] = "int"; break;
    case coFloat: out["type"] = "float"; break;
    case coPercent: out["type"] = "percent"; break;
    default: out["type"] = "string"; break;
    }
    if (def->type == coEnum) {
        json values = json::array();
        for (size_t i = 0; i < def->enum_values.size(); ++i)
            values.push_back({{"value", def->enum_values[i]}, {"label", i < def->enum_labels.size() ? def->enum_labels[i] : def->enum_values[i]}});
        out["choices"] = values;
    }
    if (def->min > -FLT_MAX)
        out["min"] = def->min;
    if (def->max < FLT_MAX)
        out["max"] = def->max;
    return out;
}

// Anycubic's own slicer lists the filaments a print uses as "paint_info" in the G-code header and again in an ams_info
// block at the end. The Anycubic app builds its filament selection (ACE slot per filament) from it; OrcaSlicer does
// not write it, so the app showed no filaments. One entry per used filament: type, colour as RGB, filament index.
void add_anycubic_filament_info(const std::string &path, const DynamicPrintConfig &config, const std::map<size_t, double> &used)
{
    const auto *types   = config.option<ConfigOptionStrings>("filament_type");
    const auto *colours = config.option<ConfigOptionStrings>("filament_colour");
    json paint = json::array();
    for (const auto &[index, volume] : used) {
        if (volume <= 0.)
            continue;
        const std::string type   = types != nullptr && index < types->values.size() ? types->values[index] : "PLA";
        const std::string colour = colours != nullptr && index < colours->values.size() ? colours->values[index] : "#FFFFFF";
        int rgb[3] = {255, 255, 255};
        if (colour.size() >= 7 && colour[0] == '#')
            for (int i = 0; i < 3; ++i)
                rgb[i] = int(std::strtol(colour.substr(1 + 2 * i, 2).c_str(), nullptr, 16));
        paint.push_back({{"material_type", type}, {"paint_color", {rgb[0], rgb[1], rgb[2]}}, {"paint_index", index}});
    }
    if (paint.empty())
        return;
    const std::string line = "; paint_info = " + paint.dump() + "\n";

    std::string text;
    {
        std::ifstream in(path, std::ios::binary);
        text.assign(std::istreambuf_iterator<char>(in), std::istreambuf_iterator<char>());
    }
    const size_t header_end = text.find("; HEADER_BLOCK_END");
    if (header_end == std::string::npos || header_end > 4096)
        return;
    text.insert(header_end, line);
    if (!text.empty() && text.back() != '\n')
        text += '\n';
    text += "; ams_info = begin\n" + line + "; ams_info = end\n";

    const std::string tmp = path + ".tmp";
    {
        std::ofstream out(tmp, std::ios::binary | std::ios::trunc);
        out.write(text.data(), std::streamsize(text.size()));
        if (!out)
            throw UserError("G-code konnte nicht geschrieben werden.");
    }
    if (std::rename(tmp.c_str(), path.c_str()) != 0)
        throw UserError("G-code konnte nicht geschrieben werden.");
}

json describe(Engine &engine, const std::string &printer, const std::string &process)
{
    PresetBundle &bundle = *engine.bundle;
    json out;
    out["ok"]      = true;
    out["version"] = SoftFever_VERSION;

    json printers = json::array();
    for (const Preset &p : bundle.printers) {
        if (!p.is_system || p.is_default)
            continue;
        BoundingBoxf bed = bed_box(p.config);
        json item;
        item["name"]    = p.name;
        item["model"]   = p.config.opt_string("printer_model");
        item["bed"]     = {bed.min.x(), bed.min.y(), bed.max.x(), bed.max.y()};
        item["height"]  = p.config.opt_float("printable_height");
        item["nozzle"]  = p.config.option<ConfigOptionFloats>("nozzle_diameter")->values.front();
        const std::string default_process = p.config.opt_string("default_print_profile");
        item["default_process"]           = default_process.substr(0, default_process.find(';'));
        if (const auto *fil = p.config.option<ConfigOptionStrings>("default_filament_profile"))
            item["default_filaments"] = fil->values;
        printers.push_back(item);
    }
    out["printers"] = printers;

    if (printer.empty())
        return out;
    engine.select_printer(printer);
    engine.select_process(process);

    json processes = json::array();
    for (const Preset &p : bundle.prints) {
        if (!p.is_compatible || p.is_default || !p.is_system)
            continue;
        processes.push_back({{"name", p.name}, {"layer_height", p.config.opt_float("layer_height")}});
    }
    out["processes"] = processes;

    json filaments = json::array();
    for (const Preset &f : bundle.filaments) {
        if (!f.is_compatible || f.is_default || !f.is_system)
            continue;
        filaments.push_back({{"name", f.name},
                             {"vendor", first_string(f.config, "filament_vendor")},
                             {"type", first_string(f.config, "filament_type")},
                             {"color", first_string(f.config, "default_filament_colour")},
                             {"temperature", f.config.option<ConfigOptionInts>("nozzle_temperature")->values.front()}});
    }
    out["filaments"] = filaments;

    out["selected"] = {{"printer", bundle.printers.get_selected_preset_name()}, {"process", bundle.prints.get_selected_preset_name()}};

    DynamicPrintConfig full = bundle.full_config(false);
    json values = json::object();
    json options = json::object();
    for (const std::string &key : ui_keys()) {
        if (full.has(key))
            values[key] = full.opt_serialize(key);
        options[key] = option_choices(key);
    }
    out["values"]  = values;
    out["options"] = options;
    return out;
}

// ---------------------------------------------------------------------------------------------------------------------
// Job

struct JobObject
{
    std::string path;
    std::string name;
    double      x = 0., y = 0.;
    Vec3d       rotation_deg = Vec3d::Zero();
    Vec3d       scale        = Vec3d::Ones();
    int         filament     = 1;
    // Painted surfaces: runs of <first triangle, count, filament (1-based, 0 = object's)> over the STL file's triangles
    std::vector<std::array<int, 3>> paint;
    // Settings for this object only (layer height, infill, walls, supports, …)
    std::map<std::string, std::string> overrides;
};

struct Job
{
    std::string                        printer, process;
    std::vector<std::string>           filaments;
    std::vector<std::string>           colors;
    std::map<std::string, std::string> overrides;
    std::string                        bed_type;
    std::vector<JobObject>             objects;
    bool                               arrange = false;
    // Switch to another filament from a height on: <z in mm, 1-based filament>, for the whole plate.
    std::vector<std::pair<double, int>> color_changes;
    // Pause the print before the layer at these heights (mm)
    std::vector<double> pauses;
};

std::string as_setting(const json &v)
{
    if (v.is_string())
        return v.get<std::string>();
    if (v.is_boolean())
        return v.get<bool>() ? "1" : "0";
    if (v.is_number_integer())
        return std::to_string(v.get<long long>());
    if (v.is_number())
        return float_to_string_decimal_point(v.get<double>());
    return v.dump();
}

Vec3d as_vec3(const json &v, const Vec3d &fallback)
{
    if (v.is_array() && v.size() == 3)
        return Vec3d(v[0].get<double>(), v[1].get<double>(), v[2].get<double>());
    if (v.is_number())
        return Vec3d(v.get<double>(), v.get<double>(), v.get<double>());
    return fallback;
}

Job read_job(const std::string &path)
{
    std::ifstream in(path);
    if (!in)
        throw UserError("Auftrag nicht lesbar: " + path);
    json j = json::parse(in);
    Job  job;
    job.printer = j.value("printer", "");
    job.process = j.value("process", "");
    for (const json &f : j.value("filaments", json::array())) {
        job.filaments.push_back(f.value("preset", ""));
        job.colors.push_back(f.value("color", "#FFFFFF"));
    }
    const json overrides = j.value("overrides", json::object());
    for (auto it = overrides.begin(); it != overrides.end(); ++it)
        job.overrides[it.key()] = as_setting(it.value());
    job.bed_type = j.value("bed_type", "");
    job.arrange  = j.value("arrange", false);
    for (const json &z : j.value("pauses", json::array()))
        job.pauses.push_back(z.get<double>());
    std::sort(job.pauses.begin(), job.pauses.end());
    for (const json &c : j.value("color_changes", json::array()))
        job.color_changes.emplace_back(c.value("z", 0.), c.value("filament", 1));
    std::sort(job.color_changes.begin(), job.color_changes.end());
    for (const json &o : j.value("objects", json::array())) {
        JobObject obj;
        obj.path         = o.value("path", "");
        obj.name         = o.value("name", "");
        obj.x            = o.value("x", 0.);
        obj.y            = o.value("y", 0.);
        obj.rotation_deg = as_vec3(o.value("rotation", json()), Vec3d::Zero());
        obj.scale        = as_vec3(o.value("scale", json()), Vec3d::Ones());
        obj.filament     = o.value("filament", 1);
        for (const json &run : o.value("paint", json::array()))
            if (run.is_array() && run.size() == 3)
                obj.paint.push_back({run[0].get<int>(), run[1].get<int>(), run[2].get<int>()});
        const json oo = o.value("overrides", json::object());
        for (auto it = oo.begin(); it != oo.end(); ++it)
            obj.overrides[it.key()] = as_setting(it.value());
        job.objects.push_back(obj);
    }
    if (job.printer.empty())
        throw UserError("Kein Drucker gewählt.");
    if (job.objects.empty())
        throw UserError("Keine Objekte auf der Platte.");
    return job;
}

// Minimum flush volume per filament, as the GUI computes it (Plater.cpp get_min_flush_volumes).
std::vector<int> min_flush_volumes(const DynamicPrintConfig &config, size_t nozzle_id)
{
    const auto *nozzle_volume_opt = config.option<ConfigOptionFloatsNullable>("nozzle_volume");
    const int   nozzle_volume     = nozzle_volume_opt ? int(nozzle_volume_opt->get_at(nozzle_id)) : 0;
    const auto *level_opt         = config.option<ConfigOptionInt>("enable_long_retraction_when_cut");
    const int   machine_level     = level_opt ? level_opt->value : 0;
    const auto *activated_opt     = config.option<ConfigOptionBools>("long_retractions_when_cut");
    const bool  machine_activated = activated_opt && nozzle_id < activated_opt->values.size() && activated_opt->values[nozzle_id] == 1;

    const size_t        count = config.option<ConfigOptionFloats>("filament_diameter")->values.size();
    std::vector<double> filament_cut(count, 18.), printer_cut(std::max<size_t>(count, nozzle_id + 1), 18.);
    std::vector<unsigned char> filament_long(count, 0);
    if (const auto *o = config.option<ConfigOptionFloats>("filament_retraction_distances_when_cut"))
        filament_cut = o->values;
    if (const auto *o = config.option<ConfigOptionFloats>("retraction_distances_when_cut"))
        printer_cut = o->values;
    if (const auto *o = config.option<ConfigOptionBools>("filament_long_retractions_when_cut"))
        filament_long = o->values;
    filament_cut.resize(count, 18.);
    filament_long.resize(count, 0);
    printer_cut.resize(std::max<size_t>(printer_cut.size(), nozzle_id + 1), 18.);

    std::vector<int> out;
    for (size_t i = 0; i < count; ++i) {
        int retract = machine_level && machine_activated ? int(printer_cut[nozzle_id]) : 0;
        if (filament_long[i] == 0)
            retract = 0;
        else if (filament_long[i] == 1 && machine_level == LongRectrationLevel::EnableFilament)
            retract = std::isnan(filament_cut[i]) ? int(printer_cut[nozzle_id]) : int(filament_cut[i]);
        out.push_back(nozzle_volume - int(PI * 1.75 * 1.75 / 4 * retract));
    }
    return out;
}

bool parse_rgb(const std::string &text, unsigned char rgba[4])
{
    rgba[0] = rgba[1] = rgba[2] = 255;
    rgba[3]                     = 255;
    std::string s = text;
    if (!s.empty() && s[0] == '#')
        s.erase(0, 1);
    if (s.size() != 6 && s.size() != 8)
        return false;
    for (size_t i = 0; i < s.size() / 2; ++i)
        rgba[i] = (unsigned char) std::stoi(s.substr(2 * i, 2), nullptr, 16);
    return true;
}

// Flush (purge) volumes between the filaments from their colours, as the GUI does when colours change.
void compute_flush_volumes(DynamicPrintConfig &config, const std::vector<std::string> &colors)
{
    const size_t n = colors.size();
    if (n < 2)
        return;
    const size_t nozzles = config.option<ConfigOptionFloats>("nozzle_diameter")->values.size();

    std::vector<int> dataset(nozzles, 0);
    if (const auto *o = config.option<ConfigOptionIntsNullable>("nozzle_flush_dataset"); o != nullptr && !o->values.empty())
        for (size_t z = 0; z < nozzles; ++z)
            dataset[z] = o->get_at(z);

    std::vector<unsigned char> is_support(n, 0);
    if (const auto *o = config.option<ConfigOptionBools>("filament_is_support"))
        for (size_t i = 0; i < n && i < o->values.size(); ++i)
            is_support[i] = o->values[i];

    std::vector<double> matrix(n * n * nozzles, 0.);
    for (size_t z = 0; z < nozzles; ++z) {
        const std::vector<int> min_volumes = min_flush_volumes(config, z);
        for (size_t from = 0; from < n; ++from) {
            unsigned char a[4];
            parse_rgb(colors[from], a);
            for (size_t to = 0; to < n; ++to) {
                double volume = 0.;
                if (from != to) {
                    if (is_support[to]) {
                        volume = g_flush_volume_to_support;
                    } else {
                        unsigned char b[4];
                        parse_rgb(colors[to], b);
                        FlushVolCalculator calc(from < min_volumes.size() ? min_volumes[from] : 0, g_max_flush_volume, dataset[z]);
                        volume = calc.calc_flush_vol(a[3], a[0], a[1], a[2], b[3], b[0], b[1], b[2]);
                        if (is_support[from])
                            volume = std::max<double>(volume, g_min_flush_volume_from_support);
                    }
                }
                matrix[z * n * n + from * n + to] = volume;
            }
        }
    }
    config.option<ConfigOptionFloats>("flush_volumes_matrix", true)->values = matrix;
    auto &mult = config.option<ConfigOptionFloats>("flush_multiplier", true)->values;
    mult.resize(nozzles, 1.);
}

// Vase mode only works with these settings; the desktop GUI asks and then sets exactly these.
void apply_spiral_mode(DynamicPrintConfig &config)
{
    if (!config.opt_bool("spiral_mode"))
        return;
    config.set_key_value("wall_loops", new ConfigOptionInt(1));
    config.set_key_value("top_shell_layers", new ConfigOptionInt(0));
    config.set_key_value("sparse_infill_density", new ConfigOptionPercent(0));
    config.set_key_value("enable_support", new ConfigOptionBool(false));
    config.set_key_value("enforce_support_layers", new ConfigOptionInt(0));
    config.set_key_value("detect_thin_wall", new ConfigOptionBool(false));
    config.set_key_value("overhang_reverse", new ConfigOptionBool(false));
    config.set_key_value("timelapse_type", new ConfigOptionEnum<TimelapseType>(tlTraditional));
    if (config.has("enable_wrapping_detection"))
        config.set_key_value("enable_wrapping_detection", new ConfigOptionBool(false));
}

// Some of our quality profiles also adjust every filament's settings (bed temperature, cooling), which OrcaSlicer
// keeps in the filament profiles: data/filament_tweaks.json lists them per profile. A value "+N" adds N, "max:N"
// caps at N, "atleast:N" raises to N, anything else replaces the value.
void apply_filament_tweaks(DynamicPrintConfig &config, const std::string &process)
{
    std::ifstream in(data_dir() + "/filament_tweaks.json");
    if (!in)
        return;
    const json all = json::parse(in, nullptr, false);
    if (all.is_discarded() || !all.contains("profiles") || !all["profiles"].contains(process))
        return;
    ConfigSubstitutionContext ctx(ForwardCompatibilitySubstitutionRule::Disable);
    for (auto it = all["profiles"][process].begin(); it != all["profiles"][process].end(); ++it) {
        const std::string key = it.key();
        const std::string op  = it.value().get<std::string>();
        const ConfigOption *opt = config.option(key);
        if (opt == nullptr)
            continue;
        std::vector<std::string> values;
        boost::split(values, opt->serialize(), boost::is_any_of(","));
        for (std::string &v : values) {
            const double cur = std::atof(v.c_str());
            double       res = cur;
            if (boost::starts_with(op, "+"))
                res = cur + std::atof(op.c_str() + 1);
            else if (boost::starts_with(op, "max:"))
                res = std::min(cur, std::atof(op.c_str() + 4));
            else if (boost::starts_with(op, "atleast:"))
                res = std::max(cur, std::atof(op.c_str() + 8));
            else
                res = std::atof(op.c_str());
            char buf[32];
            std::snprintf(buf, sizeof(buf), "%g", res);
            v = buf;
        }
        config.set_deserialize(key, boost::join(values, ","), ctx);
    }
}

DynamicPrintConfig build_config(Engine &engine, const Job &job)
{
    engine.select_printer(job.printer);
    engine.select_process(job.process);
    engine.select_filaments(job.filaments);

    PresetBundle      &bundle = *engine.bundle;
    DynamicPrintConfig config = bundle.full_config(false);

    // Filament colours (the ACE slots) replace the presets' defaults.
    if (!job.colors.empty()) {
        std::vector<std::string> colors = job.colors;
        colors.resize(bundle.filament_presets.size(), colors.back());
        config.option<ConfigOptionStrings>("filament_colour", true)->values = colors;
        if (config.has("filament_multi_colour"))
            config.option<ConfigOptionStrings>("filament_multi_colour", true)->values = colors;
    }

    apply_filament_tweaks(config, bundle.prints.get_selected_preset_name());

    // The user's settings from the app.
    ConfigSubstitutionContext ctx(ForwardCompatibilitySubstitutionRule::Disable);
    for (const auto &[key, value] : job.overrides) {
        if (print_config_def.get(key) == nullptr)
            throw UserError("Unbekannte Einstellung: " + key);
        try {
            config.set_deserialize(key, same_length(config, key, value), ctx);
        } catch (const std::exception &ex) {
            throw UserError("Ungültiger Wert für " + key + ": " + value);
        }
    }
    apply_spiral_mode(config);

    // Plate type: the printer's default unless the job names one.
    if (!job.bed_type.empty())
        config.set_deserialize("curr_bed_type", job.bed_type, ctx);
    else
        config.set_key_value("curr_bed_type", new ConfigOptionEnum<BedType>(bundle.printers.get_edited_preset().get_default_bed_type(&bundle)));

    compute_flush_volumes(config, config.option<ConfigOptionStrings>("filament_colour")->values);
    return config;
}

// Centres of the triangles of an STL file, in file order (binary or ASCII, like the app reads it).
std::vector<Vec3d> stl_triangle_centres(const std::string &path)
{
    std::ifstream in(path, std::ios::binary);
    std::string   data((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());
    std::vector<Vec3d> out;
    auto centre = [](const float *v) {
        return Vec3d((double(v[0]) + double(v[3]) + double(v[6])) / 3., (double(v[1]) + double(v[4]) + double(v[7])) / 3.,
                     (double(v[2]) + double(v[5]) + double(v[8])) / 3.);
    };
    if (data.size() >= 84) {
        uint32_t count = 0;
        std::memcpy(&count, data.data() + 80, 4);
        if (count > 0 && data.size() == 84 + 50 * size_t(count)) {
            out.reserve(count);
            float v[9];
            for (uint32_t t = 0; t < count; ++t) {
                std::memcpy(v, data.data() + 84 + 50 * size_t(t) + 12, 36);
                out.push_back(centre(v));
            }
            return out;
        }
    }
    std::istringstream text(data);
    std::string        word;
    float              v[9];
    int                n = 0;
    while (text >> word)
        if (word == "vertex") {
            text >> v[3 * n] >> v[3 * n + 1] >> v[3 * n + 2];
            if (++n == 3) {
                out.push_back(centre(v));
                n = 0;
            }
        }
    return out;
}

struct CentreKey
{
    long long x, y, z;
    bool operator==(const CentreKey &o) const { return x == o.x && y == o.y && z == o.z; }
};
struct CentreKeyHash
{
    size_t operator()(const CentreKey &k) const { return size_t(k.x * 73856093LL ^ k.y * 19349663LL ^ k.z * 83492791LL); }
};
CentreKey centre_key(const Vec3d &c) { return {llround(c.x() * 1000.), llround(c.y() * 1000.), llround(c.z() * 1000.)}; }

// Colours painted on surfaces in the app become OrcaSlicer's multi-material painting. The app counts triangles as they
// stand in the file; OrcaSlicer's repair may drop or reorder some, so triangles are matched by their centres.
void apply_paint(ModelObject &obj, const JobObject &o, int filament_count)
{
    if (o.paint.empty() || obj.volumes.size() != 1)
        return;
    const std::vector<Vec3d> centres = stl_triangle_centres(o.path);
    std::unordered_map<CentreKey, int, CentreKeyHash> painted;
    for (const auto &run : o.paint)
        for (int i = run[0]; i < run[0] + run[1] && i < int(centres.size()); ++i)
            if (run[2] > 0)
                painted[centre_key(centres[size_t(i)])] = std::min(run[2], filament_count);
    if (painted.empty())
        return;
    ModelVolume                 *volume = obj.volumes.front();
    const indexed_triangle_set &its    = volume->mesh().its;
    // OrcaSlicer centres a volume's mesh when it creates it and keeps the shift in the volume's transformation:
    // apply it to get back to the file's coordinates.
    const Transform3d           toFile = volume->get_matrix();
    TriangleSelector             selector(volume->mesh());
    size_t                       found = 0;
    for (size_t f = 0; f < its.indices.size(); ++f) {
        const auto &t = its.indices[f];
        const Vec3d c = toFile * ((its.vertices[t[0]].cast<double>() + its.vertices[t[1]].cast<double>() + its.vertices[t[2]].cast<double>()) / 3.);
        auto it = painted.find(centre_key(c));
        if (it != painted.end()) {
            selector.set_facet(int(f), EnforcerBlockerType(it->second));
            ++found;
        }
    }
    if (found == 0)
        throw UserError("Die Bemalung von „" + obj.name + "“ passt nicht zum Modell. Bitte neu bemalen.");
    volume->mmu_segmentation_facets.set(selector);
}

// Settings the app offers per object. Anything else would not apply to a single object.
const std::set<std::string> &object_keys()
{
    static const std::set<std::string> keys = {
        "layer_height", "sparse_infill_density", "sparse_infill_pattern", "wall_loops", "top_shell_layers",
        "bottom_shell_layers", "enable_support", "support_type", "brim_type", "fuzzy_skin",
    };
    return keys;
}

Model load_model(const Job &job, int filament_count)
{
    Model model;
    for (size_t i = 0; i < job.objects.size(); ++i) {
        const JobObject &o = job.objects[i];
        Model loaded;
        try {
            loaded = Model::read_from_file(o.path, nullptr, nullptr, LoadStrategy::AddDefaultInstances);
        } catch (const std::exception &ex) {
            throw UserError("Datei nicht lesbar: " + (o.name.empty() ? o.path : o.name) + " (" + ex.what() + ")");
        }
        if (loaded.objects.empty())
            throw UserError("Datei enthält kein Modell: " + (o.name.empty() ? o.path : o.name));
        for (ModelObject *src : loaded.objects) {
            ModelObject *obj = model.add_object(*src);
            apply_paint(*obj, o, filament_count);
            ConfigSubstitutionContext ctx(ForwardCompatibilitySubstitutionRule::Disable);
            for (const auto &[key, value] : o.overrides) {
                if (object_keys().count(key) == 0)
                    throw UserError("Einstellung pro Objekt nicht möglich: " + key);
                obj->config.set_deserialize(key, value, ctx);
            }
            if (!o.name.empty())
                obj->name = o.name;
            if (obj->instances.empty())
                obj->add_instance();
            obj->center_around_origin();
            ModelInstance *inst = obj->instances.front();
            inst->set_rotation(Vec3d(Geometry::deg2rad(o.rotation_deg.x()), Geometry::deg2rad(o.rotation_deg.y()), Geometry::deg2rad(o.rotation_deg.z())));
            inst->set_scaling_factor(o.scale);
            inst->set_offset(Vec3d(o.x, o.y, 0.));
            obj->ensure_on_bed();
            obj->config.set_key_value("extruder", new ConfigOptionInt(std::clamp(o.filament, 1, std::max(1, filament_count))));
        }
    }
    return model;
}

double max_object_height(const Model &model);

std::vector<unsigned int> used_filaments(const Model &model, const DynamicPrintConfig &config)
{
    std::set<unsigned int> ids;
    for (const ModelObject *obj : model.objects) {
        const ConfigOption *opt = obj->config.option("extruder");
        ids.insert(opt ? std::max(1, opt->getInt()) - 1 : 0);
        for (const ModelVolume *v : obj->volumes)
            for (size_t e : v->get_extruders_from_multi_material_painting())
                ids.insert(unsigned(e));
        if (const ConfigOption *sup = obj->config.option("enable_support"); sup != nullptr && sup->getBool()) {
            if (int f = config.opt_int("support_filament"); f > 0)
                ids.insert(f - 1);
            if (int f = config.opt_int("support_interface_filament"); f > 0)
                ids.insert(f - 1);
        }
    }
    if (config.opt_bool("enable_support")) {
        if (int f = config.opt_int("support_filament"); f > 0)
            ids.insert(f - 1);
        if (int f = config.opt_int("support_interface_filament"); f > 0)
            ids.insert(f - 1);
    }
    for (const CustomGCode::Item &item : model.get_curr_plate_custom_gcodes().gcodes)
        if (item.type == CustomGCode::ToolChange)
            ids.insert(unsigned(item.extruder - 1));
    return std::vector<unsigned int>(ids.begin(), ids.end());
}

// Colour changes by height: from each height on, the whole plate is printed with another filament. OrcaSlicer does
// this with its per-layer tool changes, which only apply while everything on the plate uses one filament.
void apply_color_changes(Model &model, const DynamicPrintConfig &config, const Job &job, int filament_count)
{
    if (job.color_changes.empty() && job.pauses.empty())
        return;
    const double      height  = max_object_height(model);
    const auto       *colours = config.option<ConfigOptionStrings>("filament_colour");
    CustomGCode::Info info;
    info.mode = filament_count == 1 ? CustomGCode::SingleExtruder : CustomGCode::MultiAsSingle;
    if (!job.color_changes.empty()) {
        if (config.opt_bool("spiral_mode"))
            throw UserError("Farbwechsel nach Höhe geht nicht im Vasenmodus.");
        if (used_filaments(model, config).size() != 1)
            throw UserError("Farbwechsel nach Höhe geht nur, wenn alle Objekte (und die Stützen) dasselbe Filament verwenden und nichts bemalt ist.");
    }
    for (const auto &[z, filament] : job.color_changes) {
        if (filament < 1 || filament > filament_count)
            throw UserError("Farbwechsel: Slot " + std::to_string(filament) + " gibt es nicht.");
        if (z <= 0. || z >= height)
            throw UserError("Farbwechsel: Die Höhe muss zwischen 0 und der Objekthöhe (" + float_to_string_decimal_point(height, 1) + " mm) liegen.");
        CustomGCode::Item item;
        item.print_z  = z;
        item.type     = CustomGCode::ToolChange;
        item.extruder = filament;
        item.color    = colours != nullptr && size_t(filament - 1) < colours->values.size() ? colours->values[filament - 1] : "";
        info.gcodes.push_back(item);
    }
    for (double z : job.pauses) {
        if (z <= 0. || z >= height)
            throw UserError("Pause: Die Höhe muss zwischen 0 und der Objekthöhe (" + float_to_string_decimal_point(height, 1) + " mm) liegen.");
        CustomGCode::Item item;
        item.print_z  = z;
        item.type     = CustomGCode::PausePrint;
        item.extruder = 1;
        item.extra    = "Pause bei " + float_to_string_decimal_point(z, 2) + " mm";
        info.gcodes.push_back(item);
    }
    std::stable_sort(info.gcodes.begin(), info.gcodes.end());
    model.curr_plate_index        = 0;
    model.plates_custom_gcodes[0] = info;
}

double max_object_height(const Model &model)
{
    double h = 0.;
    for (const ModelObject *obj : model.objects)
        for (size_t i = 0; i < obj->instances.size(); ++i)
            h = std::max(h, obj->instance_bounding_box(i).size().z());
    return h;
}

struct Tower
{
    bool   present = false;
    double x = 0., y = 0., width = 0., depth = 0., brim = 0.;
};

// The prime tower for ACE filament changes, placed where the desktop GUI places it by default.
Tower place_prime_tower(DynamicPrintConfig &config, const Model &model)
{
    Tower tower;
    const std::vector<unsigned int> filaments = used_filaments(model, config);
    if (!config.opt_bool("enable_prime_tower") || filaments.size() < 2)
        return tower;

    const WipeTowerFootprint footprint = estimate_wipe_tower_footprint(config, resolve_wipe_tower_type(config), filaments,
                                                                       config.opt_float("layer_height"), max_object_height(model));
    if (footprint.depth <= 0.)
        return tower;
    tower.present = true;
    tower.width   = footprint.width;
    tower.depth   = footprint.depth;
    tower.brim    = footprint.brim_width;

    const BoundingBoxf bed    = bed_box(config);
    const double       margin = WIPE_TOWER_AUTO_MARGIN + footprint.brim_width;
    bool               i3     = false;
    if (const auto *structure = config.option<ConfigOptionEnum<PrinterStructure>>("printer_structure"))
        i3 = structure->value == PrinterStructure::psI3;
    double x = i3 ? 0. : 165.;
    double y = 250.;
    if (x + margin + tower.width > bed.max.x())
        x = bed.max.x() - tower.width - margin;
    else if (x < margin + bed.min.x())
        x = margin + bed.min.x();
    if (y + margin + tower.depth > bed.max.y())
        y = bed.max.y() - tower.depth - margin;
    else if (y < margin)
        y = margin;
    tower.x = x;
    tower.y = y;

    config.option<ConfigOptionFloats>("wipe_tower_x", true)->values = {x};
    config.option<ConfigOptionFloats>("wipe_tower_y", true)->values = {y};
    return tower;
}

ExPolygon rectangle(double x, double y, double w, double h)
{
    Polygon p;
    p.points = {Point::new_scale(x, y), Point::new_scale(x + w, y), Point::new_scale(x + w, y + h), Point::new_scale(x, y + h)};
    return ExPolygon(p);
}

// Arranging: the objects go into tidy rows with an even gap, the whole group centred on the plate (or on the part of
// the plate the prime tower leaves free). Of all row widths that fit, the most compact (squarest) layout wins.
// Objects that do not fit this way are packed by OrcaSlicer's arrange instead.
struct RowLayout
{
    double              width = 0, depth = 0;
    std::vector<size_t> order;      // item index per position
    std::vector<Vec2d>  centres;    // footprint centre per item index
    bool                ok = false;
};

RowLayout layout_rows(const std::vector<Vec2d> &sizes, const BoundingBoxf &area, double gap)
{
    const size_t n = sizes.size();
    std::vector<size_t> order(n);
    for (size_t i = 0; i < n; ++i)
        order[i] = i;
    // Deepest first, so each row holds objects of similar depth
    std::stable_sort(order.begin(), order.end(), [&sizes](size_t a, size_t b) {
        return sizes[a].y() > sizes[b].y() + 1e-6 || (std::abs(sizes[a].y() - sizes[b].y()) <= 1e-6 && sizes[a].x() > sizes[b].x());
    });
    const double W = area.size().x(), H = area.size().y();
    double widest = 0;
    for (const Vec2d &s : sizes)
        widest = std::max(widest, s.x());

    RowLayout best;
    double    best_score = DBL_MAX;
    for (double limit = widest; limit <= W + 1e-6; limit += 1.) {
        // Greedy rows up to this width
        std::vector<std::vector<size_t>> rows;
        std::vector<double>              row_w, row_d;
        for (size_t i : order) {
            const Vec2d s = sizes[i];
            if (!rows.empty() && row_w.back() + gap + s.x() <= limit + 1e-6) {
                rows.back().push_back(i);
                row_w.back() += gap + s.x();
                row_d.back() = std::max(row_d.back(), s.y());
            } else {
                rows.push_back({i});
                row_w.push_back(s.x());
                row_d.push_back(s.y());
            }
        }
        double total_w = 0, total_d = gap * double(rows.size() - 1);
        for (size_t r = 0; r < rows.size(); ++r) {
            total_w = std::max(total_w, row_w[r]);
            total_d += row_d[r];
        }
        if (total_w > W + 1e-6 || total_d > H + 1e-6)
            continue;
        // Compact first (the larger side), then the smaller area
        const double score = std::max(total_w, total_d) * 1e6 + total_w * total_d;
        if (score >= best_score)
            continue;
        best_score = score;
        RowLayout l;
        l.ok = true;
        l.width = total_w;
        l.depth = total_d;
        l.centres.assign(n, Vec2d::Zero());
        const Vec2d c = area.center();
        double      y = c.y() + total_d / 2; // rows from the back of the plate to the front
        for (size_t r = 0; r < rows.size(); ++r) {
            double x = c.x() - row_w[r] / 2;
            const double row_y = y - row_d[r] / 2;
            for (size_t i : rows[r]) {
                l.centres[i] = Vec2d(x + sizes[i].x() / 2, row_y);
                x += sizes[i].x() + gap;
                l.order.push_back(i);
            }
            y -= row_d[r] + gap;
        }
        best = std::move(l);
    }
    return best;
}

// OrcaSlicer's own arrange (libnest2d): packs tightly, used when the rows do not fit.
void arrange_packed(Model &model, const DynamicPrintConfig &config, const Tower &tower, double distance)
{
    const BoundingBoxf bed = bed_box(config);
    BoundingBox        bed_scaled(Point::new_scale(bed.min.x(), bed.min.y()), Point::new_scale(bed.max.x(), bed.max.y()));

    arrangement::ArrangeParams params;
    params.min_obj_distance = scaled(distance);
    params.allow_rotations  = false;
    params.printable_height = config.opt_float("printable_height");

    arrangement::ArrangePolygons excludes;
    if (tower.present) {
        arrangement::ArrangePolygon wt;
        const double m  = tower.brim + 2.;
        wt.poly         = rectangle(tower.x - m, tower.y - m, tower.width + 2 * m, tower.depth + 2 * m);
        wt.bed_idx      = 0;
        wt.is_wipe_tower = true;
        excludes.push_back(wt);
    }

    ModelInstancePtrs instances;
    arrangement::ArrangePolygons items = get_arrange_polys(model, instances);
    arrangement::arrange(items, excludes, bed_scaled, params);
    for (const auto &item : items)
        if (item.bed_idx != 0)
            throw UserError("Nicht alle Objekte passen auf die Bauplatte.");
    apply_arrange_polys(items, instances, [](arrangement::ArrangePolygon &) {});
    for (ModelObject *obj : model.objects)
        obj->ensure_on_bed();
}

// Arrange all objects on the plate with a sensible gap between them, keeping the prime tower's corner free.
void arrange(Model &model, const DynamicPrintConfig &config, const Tower &tower)
{
    if (model.objects.empty())
        return;
    for (ModelObject *obj : model.objects)
        obj->ensure_on_bed();

    // Gap between objects: room to grab them and for the skirt, plus the brim of both neighbours
    const bool   brim      = config.opt_enum<BrimType>("brim_type") != btNoBrim;
    const double brim_room = brim ? 2 * config.opt_float("brim_width") : 0.;
    const double margin    = 5.; // to the plate edge
    const BoundingBoxf bed = bed_box(config);

    std::vector<Vec2d> sizes;
    for (const ModelObject *obj : model.objects) {
        const BoundingBoxf3 bb = obj->instance_bounding_box(0);
        sizes.emplace_back(bb.size().x(), bb.size().y());
    }

    // Areas to centre the group in: the whole plate, or with a prime tower the plate in front of it or beside it
    std::vector<BoundingBoxf> areas;
    BoundingBoxf full(Vec2d(bed.min.x() + margin, bed.min.y() + margin), Vec2d(bed.max.x() - margin, bed.max.y() - margin));
    if (!tower.present) {
        areas.push_back(full);
    } else {
        const double m = tower.brim + 10.;
        if (tower.y - m > full.min.y())
            areas.emplace_back(full.min, Vec2d(full.max.x(), tower.y - m));
        if (tower.x - m > full.min.x())
            areas.emplace_back(full.min, Vec2d(tower.x - m, full.max.y()));
        if (tower.x + tower.width + m < full.max.x())
            areas.emplace_back(Vec2d(tower.x + tower.width + m, full.min.y()), full.max);
    }

    for (const double gap : {12. + brim_room, 6. + brim_room}) {
        RowLayout    best;
        BoundingBoxf best_area;
        for (const BoundingBoxf &area : areas) {
            RowLayout l = layout_rows(sizes, area, gap);
            if (l.ok && (!best.ok || std::max(l.width, l.depth) < std::max(best.width, best.depth))) {
                best      = std::move(l);
                best_area = area;
            }
        }
        if (!best.ok)
            continue;
        for (size_t i = 0; i < model.objects.size(); ++i) {
            ModelObject        *obj = model.objects[i];
            const BoundingBoxf3 bb  = obj->instance_bounding_box(0);
            const Vec2d         now(bb.center().x(), bb.center().y());
            const Vec2d         delta = best.centres[i] - now;
            for (ModelInstance *inst : obj->instances)
                inst->set_offset(inst->get_offset() + Vec3d(delta.x(), delta.y(), 0.));
            obj->invalidate_bounding_box();
        }
        return;
    }
    arrange_packed(model, config, tower, 6. + brim_room / 2);
}

json object_positions(const Model &model)
{
    json out = json::array();
    for (const ModelObject *obj : model.objects) {
        const Vec3d off = obj->instances.front()->get_offset();
        BoundingBoxf3 bb = obj->instance_bounding_box(0);
        out.push_back({{"name", obj->name}, {"x", off.x()}, {"y", off.y()},
                       {"size", {bb.size().x(), bb.size().y(), bb.size().z()}},
                       {"bbox", {bb.min.x(), bb.min.y(), bb.max.x(), bb.max.y()}}});
    }
    return out;
}

json tower_json(const Tower &t)
{
    if (!t.present)
        return nullptr;
    return {{"x", t.x}, {"y", t.y}, {"width", t.width}, {"depth", t.depth}, {"brim", t.brim}};
}

json run_arrange(Engine &engine, const Job &job)
{
    progress(5, "Profile laden");
    DynamicPrintConfig config = build_config(engine, job);
    Model              model  = load_model(job, int(engine.bundle->filament_presets.size()));
    apply_color_changes(model, config, job, int(engine.bundle->filament_presets.size()));
    Tower              tower  = place_prime_tower(config, model);
    arrange(model, config, tower);
    return {{"ok", true}, {"objects", object_positions(model)}, {"prime_tower", tower_json(tower)}};
}

// Material and time per filament and per feature (outer wall, infill, support, ...), the flush of each filament and the
// filament changes, for the result screen. Summed like the statistics file: a feature gets the time of its extrusions.
json usage_json(const GCodeProcessorResult &result)
{
    constexpr size_t normal = static_cast<size_t>(PrintEstimatedStatistics::ETimeMode::Normal);
    const auto area = [&result](size_t f) {
        const double d = f < result.filament_diameters.size() ? double(result.filament_diameters[f]) : 1.75;
        return M_PI * 0.25 * d * d;
    };
    const auto grams = [&result](size_t f, double volume) {
        const double density = f < result.filament_densities.size() && result.filament_densities[f] > 0.f ?
                                   double(result.filament_densities[f]) : 1.24;
        return 0.001 * volume * density;
    };
    const auto round2 = [](double v) { return std::round(v * 100.) / 100.; };
    struct Use { double time = 0., volume = 0.; };
    std::map<size_t, std::map<std::string, Use>> per_filament;
    std::map<std::string, Use>                   features;
    double                                       travel = 0.;
    for (const GCodeProcessorResult::MoveVertex &move : result.moves) {
        const double time = move.time[normal];
        if (move.type == EMoveType::Travel)
            travel += time;
        if (move.type != EMoveType::Extrude || move.internal_only)
            continue;
        const std::string role   = ExtrusionEntity::role_to_string(move.extrusion_role);
        const double      volume = double(move.delta_extruder) * area(move.extruder_id);
        Use &u = per_filament[move.extruder_id][role];
        u.time += time;
        u.volume += volume;
        Use &f = features[role];
        f.time += time;
        f.volume += volume;
    }
    const PrintEstimatedStatistics &stats     = result.print_statistics;
    json                            filaments = json::array();
    for (const auto &[f, total] : stats.total_volumes_per_extruder) {
        json   feats = json::object();
        double time  = 0.;
        for (const auto &[role, u] : per_filament[f]) {
            feats[role] = json{ { "time", std::round(u.time) }, { "weight", round2(grams(f, u.volume)) } };
            time += u.time;
        }
        const auto   flush        = stats.flush_per_filament.find(f);
        const double flush_volume = flush == stats.flush_per_filament.end() ? 0. : flush->second;
        filaments.push_back(json{ { "id", f + 1 },
                                  { "weight", round2(grams(f, total)) },
                                  { "length", std::round(total / area(f)) / 1000. },
                                  { "time", std::round(time) },
                                  { "flush", round2(grams(f, flush_volume)) },
                                  { "features", feats } });
    }
    json feats = json::object();
    for (const auto &[role, u] : features)
        feats[role] = json{ { "time", std::round(u.time) }, { "volume", std::round(u.volume) } };
    const double change_time = double(stats.total_filament_load_time) + double(stats.total_filament_unload_time) +
                               double(stats.total_tool_change_time);
    return json{ { "filaments", filaments },
                 { "features", feats },
                 { "travel_time", std::round(travel) },
                 { "prepare_time", std::round(stats.modes[normal].prepare_time) },
                 { "changes", json{ { "count", stats.total_filament_changes }, { "time", std::round(change_time) } } } };
}

json run_slice(Engine &engine, const Job &job, const std::string &out_path)
{
    progress(2, "Profile vorbereiten");
    DynamicPrintConfig config = build_config(engine, job);

    progress(4, "Modelle laden");
    const int filament_count = int(engine.bundle->filament_presets.size());
    Model     model          = load_model(job, filament_count);
    apply_color_changes(model, config, job, filament_count);
    Tower     tower          = place_prime_tower(config, model);
    if (job.arrange)
        arrange(model, config, tower);

    // Objects completely outside the plate are not sliced; tell the user instead of producing an empty print.
    const BoundingBoxf bed = bed_box(config);
    for (const ModelObject *obj : model.objects) {
        BoundingBoxf3 bb = obj->instance_bounding_box(0);
        if (bb.min.x() < bed.min.x() - EPSILON || bb.min.y() < bed.min.y() - EPSILON || bb.max.x() > bed.max.x() + EPSILON ||
            bb.max.y() > bed.max.y() + EPSILON || bb.size().z() > config.opt_float("printable_height") + EPSILON)
            throw UserError("„" + obj->name + "“ ragt über die Bauplatte hinaus.");
    }

    Print print;
    print.set_plate_origin(Vec3d::Zero());
    print.apply(model, config);
    print.is_BBL_printer() = false;
    print.set_check_multi_filaments_compatibility(true);

    std::vector<StringObjectException> warnings;
    StringObjectException              err = print.validate(&warnings);
    if (!err.string.empty())
        throw UserError(err.string);
    if (print.empty())
        throw UserError("Nichts zu slicen: kein Objekt liegt vollständig auf der Bauplatte.");

    print.set_status_callback([](const PrintBase::SlicingStatus &s) {
        if (s.percent >= 0)
            progress(std::clamp(5 + s.percent * 90 / 100, 5, 95), s.text);
    });

    const PrintConfig &print_config = print.config();
    Model::setExtruderParams(config, filament_count);
    Model::setPrintSpeedTable(config, print_config);

    print.process();
    progress(96, "G-code schreiben");
    GCodeProcessorResult gcode_result;
    const std::vector<std::string> colours = config.option<ConfigOptionStrings>("filament_colour")->values;
    const std::string gcode_path = print.export_gcode(out_path, &gcode_result, [&model, &colours](const ThumbnailsParams &params) {
        return render_thumbnails(model, colours, params);
    });
    if (gcode_result.gcode_check_result.error_code & 0b1100)
        throw UserError("Der G-code reicht über den Druckbereich hinaus (z. B. durch Brim oder Stützen). Objekte weiter zur Mitte schieben.");
    if (boost::starts_with(config.opt_string("printer_model"), "Anycubic"))
        add_anycubic_filament_info(gcode_path, config, gcode_result.print_statistics.total_volumes_per_extruder);

    // Full statistics (per layer and object) go to a file next to the G-code; the reply carries the summary.
    const std::string statistics_path = gcode_statistics_path(gcode_path);
    export_gcode_statistics(gcode_result, statistics_path);
    const json statistics = json::parse(gcode_statistics_json(gcode_result));

    json out;
    out["ok"]          = true;
    out["gcode"]       = gcode_path;
    out["statistics"]  = statistics_path;
    out["summary"]     = statistics["summary"];
    out["usage"]       = usage_json(gcode_result);
    out["objects"]     = object_positions(model);
    out["prime_tower"] = tower_json(tower);
    json w = json::array();
    for (const auto &warning : warnings)
        w.push_back(warning.string);
    out["warnings"] = w;
    progress(100, "Fertig");
    return out;
}

int usage()
{
    std::cerr << "usage:\n"
                 "  slicercore version\n"
                 "  slicercore describe <resources> <data> [<printer> [<process>]]\n"
                 "  slicercore arrange  <resources> <data> <job.json>\n"
                 "  slicercore slice    <resources> <data> <job.json> <out.gcode>\n";
    return 2;
}

} // namespace

int main(int argc, char **argv)
{
    std::vector<std::string> args(argv + 1, argv + argc);
    if (args.empty())
        return usage();
    const std::string cmd = args[0];
    if (cmd == "version") {
        result({{"ok", true}, {"version", SoftFever_VERSION}, {"engine", "OrcaSlicer"}});
        return 0;
    }
    if ((cmd == "describe" && args.size() < 3) || (cmd == "arrange" && args.size() < 4) || (cmd == "slice" && args.size() < 5))
        return usage();

    set_logging_level(1); // errors only; libslic3r logs a lot at info level
    try {
        Engine engine;
        engine.load(args[1], args[2]);
        json out;
        if (cmd == "describe")
            out = describe(engine, args.size() > 3 ? args[3] : "", args.size() > 4 ? args[4] : "");
        else if (cmd == "arrange")
            out = run_arrange(engine, read_job(args[3]));
        else if (cmd == "slice")
            out = run_slice(engine, read_job(args[3]), args[4]);
        else
            return usage();
        result(out);
        return 0;
    } catch (const UserError &ex) {
        result({{"ok", false}, {"error", ex.what()}});
    } catch (const SlicingError &ex) {
        result({{"ok", false}, {"error", ex.what()}});
    } catch (const std::exception &ex) {
        result({{"ok", false}, {"error", std::string("Interner Fehler: ") + ex.what()}});
    }
    return 1;
}
