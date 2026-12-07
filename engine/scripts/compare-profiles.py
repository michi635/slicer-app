"""Compare the filament (and process) profiles of Anycubic Slicer Next with the ones the app uses.

usage: compare-profiles.py <asn-profiles-dir> <app-profiles-dir> <out-dir>

Both directories are OrcaSlicer-style "profiles" folders (<Vendor>.json + <Vendor>/{filament,process,machine}/...).
Every preset is resolved through its "inherits" chain, then presets with the same name are compared key by key for
the printers Kobra S1, Kobra 3 Max and Kobra X. Writes report.md and diff.json.
"""
import json
import os
import sys

PRINTERS = {"S1": "Kobra S1", "3 Max": "Kobra 3 Max", "X": "Kobra X"}
META = {"name", "inherits", "from", "instantiation", "setting_id", "version", "is_custom_defined", "type",
        "filament_settings_id", "print_settings_id", "description", "compatible_printers_condition",
        "compatible_prints", "compatible_prints_condition", "renamed_from"}
# The settings that decide how a filament prints; listed first in the report
IMPORTANT = [
    "filament_type", "filament_vendor", "filament_id", "nozzle_temperature", "nozzle_temperature_initial_layer",
    "nozzle_temperature_range_low", "nozzle_temperature_range_high", "hot_plate_temp", "hot_plate_temp_initial_layer",
    "textured_plate_temp", "textured_plate_temp_initial_layer", "cool_plate_temp", "eng_plate_temp",
    "filament_flow_ratio", "filament_max_volumetric_speed", "enable_pressure_advance", "pressure_advance",
    "fan_min_speed", "fan_max_speed", "fan_cooling_layer_time", "slow_down_layer_time", "slow_down_min_speed",
    "close_fan_the_first_x_layers", "full_fan_speed_layer", "overhang_fan_speed", "additional_cooling_fan_speed",
    "during_print_exhaust_fan_speed", "filament_retraction_length", "filament_retraction_speed", "filament_z_hop",
    "filament_density", "filament_diameter", "filament_cost", "filament_shrink", "temperature_vitrification",
    "filament_start_gcode", "filament_end_gcode",
]


def load(root):
    """(vendor, name) -> preset, plus name -> [vendors]."""
    presets, vendors_of = {}, {}
    for vendor in sorted(os.listdir(root)):
        vdir = os.path.join(root, vendor)
        if not os.path.isdir(vdir):
            continue
        for dirpath, _, files in os.walk(vdir):
            for f in files:
                if not f.endswith(".json"):
                    continue
                try:
                    with open(os.path.join(dirpath, f), encoding="utf-8") as fh:
                        d = json.load(fh)
                except (OSError, ValueError):
                    continue
                if not isinstance(d, dict) or "name" not in d:
                    continue
                kind = d.get("type") or os.path.basename(os.path.dirname(os.path.join(dirpath, f)))
                d["_kind"] = kind
                d["_vendor"] = vendor
                presets[(vendor, d["name"])] = d
                vendors_of.setdefault(d["name"], []).append(vendor)
    return presets, vendors_of


def resolver(presets, vendors_of):
    cache = {}

    def find(name, vendor):
        if (vendor, name) in presets:
            return presets[(vendor, name)]
        for v in ("OrcaFilamentLibrary", *vendors_of.get(name, [])):
            if (v, name) in presets:
                return presets[(v, name)]
        return None

    def resolve(p):
        key = (p["_vendor"], p["name"])
        if key in cache:
            return cache[key]
        merged = {}
        parent = p.get("inherits")
        if parent:
            pp = find(parent, p["_vendor"])
            if pp is not None and pp is not p:
                merged.update(resolve(pp))
        merged.update(p)
        cache[key] = merged
        return merged

    return resolve


def norm(v):
    if isinstance(v, list):
        v = [norm(x) for x in v]
        if len(v) == 1:
            return v[0]
        if len(set(map(str, v))) == 1:
            return v[0]
        return ",".join(map(str, v))
    if isinstance(v, str):
        s = v.strip()
        try:
            f = float(s)
            return str(int(f)) if f == int(f) and "e" not in s.lower() else str(f)
        except ValueError:
            return s
    return str(v)


def for_printers(p):
    """Which of our printers a resolved preset is for ('all' when it has no printer list)."""
    cp = p.get("compatible_printers") or []
    if isinstance(cp, str):
        cp = [cp] if cp else []
    if not cp:
        return {"all"}
    hit = set()
    for short, name in PRINTERS.items():
        for c in cp:
            # "Kobra S1" must not match "Kobra S1 Max", "Kobra X" not "Kobra X1"
            if f"Anycubic {name} " in c + " " or c.strip() == f"Anycubic {name}":
                hit.add(short)
    return hit


def collect(root, kind):
    presets, vendors_of = load(root)
    resolve = resolver(presets, vendors_of)
    out = {}
    for (vendor, name), p in presets.items():
        r = resolve(p)
        if str(r.get("instantiation", "true")).lower() != "true":
            continue
        if r.get("_kind") != kind:
            continue
        printers = for_printers(r)
        if not printers:
            continue
        out[name] = (vendor, printers, {k: norm(v) for k, v in r.items() if not k.startswith("_") and k not in META})
    return out


def short(v, n=60):
    v = str(v).replace("\n", "\\n")
    return v if len(v) <= n else v[: n - 1] + "…"


def compare(asn, app, kind):
    rows = []
    common = sorted(set(asn) & set(app))
    for name in common:
        a, b = asn[name][2], app[name][2]
        diff = {}
        for k in sorted(set(a) | set(b)):
            if k == "compatible_printers":
                continue
            va, vb = a.get(k, "—"), b.get(k, "—")
            if va != vb:
                diff[k] = (va, vb)
        rows.append((name, asn[name][1], diff))
    only_asn = sorted(n for n in asn if n not in app)
    only_app = sorted(n for n in app if n not in asn)
    return rows, only_asn, only_app


def main(asn_dir, app_dir, out_dir):
    os.makedirs(out_dir, exist_ok=True)
    lines = ["# Profilvergleich: Anycubic Slicer Next ↔ App", ""]
    data = {}
    for kind, title in (("filament", "Materialprofile"), ("process", "Druckprofile (Qualitäten)")):
        asn, app = collect(asn_dir, kind), collect(app_dir, kind)
        # Only what concerns the three printers, or generic profiles from Anycubic's own vendor folder
        def ours(d, vendor_only):
            return {n: v for n, v in d.items()
                    if (v[1] - {"all"}) or (vendor_only and "all" in v[1] and v[0] == "Anycubic")}
        asn_f, app_f = ours(asn, True), ours(app, True)
        rows, only_asn, only_app = compare(asn_f, app_f, kind)
        same = [r for r in rows if not r[2]]
        diffs = [r for r in rows if r[2]]
        lines += [f"## {title}", "",
                  f"- In Anycubic Slicer Next: {len(asn_f)}, in der App: {len(app_f)} (für Kobra S1 / 3 Max / X)",
                  f"- Gleichnamig in beiden: {len(rows)} – davon identisch: {len(same)}, mit Unterschieden: {len(diffs)}",
                  f"- Nur in Anycubic Slicer Next: {len(only_asn)}", f"- Nur in der App: {len(only_app)}", ""]
        if diffs:
            lines += ["### Unterschiede bei gleichnamigen Profilen", ""]
            for name, printers, diff in diffs:
                keys = sorted(diff, key=lambda k: (IMPORTANT.index(k) if k in IMPORTANT else 999, k))
                lines.append(f"**{name}** ({', '.join(sorted(printers))}) – {len(diff)} Werte")
                lines.append("")
                lines.append("| Einstellung | Anycubic Slicer Next | App |")
                lines.append("|---|---|---|")
                for k in keys[:40]:
                    lines.append(f"| {k} | {short(diff[k][0])} | {short(diff[k][1])} |")
                if len(keys) > 40:
                    lines.append(f"| … {len(keys) - 40} weitere | | |")
                lines.append("")
        for label, names, src in (("Nur in Anycubic Slicer Next", only_asn, asn_f), ("Nur in der App", only_app, app_f)):
            if names:
                lines += [f"### {label}", ""]
                for n in names:
                    lines.append(f"- {n} ({', '.join(sorted(src[n][1]))}; {src[n][0]})")
                lines.append("")
        data[kind] = {
            "diffs": {n: {"printers": sorted(p), "diff": d} for n, p, d in rows if d},
            "same": [r[0] for r in same], "only_asn": only_asn, "only_app": only_app,
            "asn": {n: v[2] for n, v in asn_f.items()}, "app": {n: v[2] for n, v in app_f.items()},
        }
    with open(os.path.join(out_dir, "report.md"), "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")
    with open(os.path.join(out_dir, "diff.json"), "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, indent=1)
    print("\n".join(lines[:60]))


if __name__ == "__main__":
    main(*sys.argv[1:4])
