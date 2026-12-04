"""Checks the engine test results (run-on-device.sh): engine replies and the G-code itself.
usage: check_results.py <results-dir>
Exit code 1 if any check fails; a summary is printed either way.
"""
import json
import os
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
failures = []


def fail(what):
    failures.append(what)
    print("FAIL", what)


def ok(what):
    print("ok  ", what)


def reply(results, name):
    path = os.path.join(results, name + ".txt")
    if not os.path.isfile(path):
        fail(f"{name}: no reply")
        return None
    progress = 0
    result = None
    for line in open(path, encoding="utf-8", errors="replace"):
        line = line.rstrip("\r\n")
        if line.startswith("PROGRESS "):
            progress += 1
        elif line.startswith("RESULT "):
            result = json.loads(line[7:])
    if result is None:
        log = os.path.join(results, name + ".log")
        tail = open(log, encoding="utf-8", errors="replace").read()[-1500:] if os.path.isfile(log) else ""
        fail(f"{name}: no RESULT line (crash?)\n{tail}")
    return result


def check_describe(results):
    r = reply(results, "describe-all")
    if r and r.get("ok"):
        models = {p["model"] for p in r["printers"]}
        for m in ("Anycubic Kobra S1", "Anycubic Kobra 3 Max"):
            (ok if m in models else fail)(f"describe: printer model {m}")
    elif r:
        fail(f"describe-all: {r.get('error')}")
    # Kobra S1: Anycubic's 0.20 mm profile plus our seven derived ones (engine/profiles/Anycubic/process)
    # Without a process the printer's own default is selected (never OrcaSlicer's built-in "- Default Print -"),
    # and the values shown in the app are that profile's: Anycubic uses 15 % infill and tree supports.
    for name, printer, processes in (("describe-s1", "Anycubic Kobra S1 0.4 nozzle", 15),
                                     ("describe-3max", "Anycubic Kobra 3 Max 0.4 nozzle", 13),
                                     ("describe-kobrax", "Anycubic Kobra X 0.4 nozzle", 16)):
        # OrcaSlicer names the Kobra X qualities without the nozzle ("0.20mm Standard @Anycubic Kobra X")
        default_process = "0.20mm Standard @" + printer.replace("Kobra X 0.4 nozzle", "Kobra X")
        r = reply(results, name)
        if not r:
            continue
        if not r.get("ok"):
            fail(f"{name}: {r.get('error')}")
            continue
        (ok if r["selected"]["printer"] == printer else fail)(f"{name}: selected printer {r['selected']['printer']}")
        (ok if r["selected"]["process"] == default_process else fail)(f"{name}: selected process {r['selected']['process']}")
        for key, value in (("sparse_infill_density", "15%"), ("support_type", "tree(auto)")):
            (ok if r["values"].get(key) == value else fail)(f"{name}: profile value {key} = {r['values'].get(key)} (expected {value})")
        (ok if len(r["processes"]) >= processes else fail)(f"{name}: {len(r['processes'])} processes (expected >= {processes})")
        vendors = {f.get("vendor") for f in r["filaments"]}
        names = [f["name"] for f in r["filaments"]]
        for brand in ("Anycubic", "Extrudr"):
            (ok if any(v and v.startswith(brand) for v in vendors) else fail)(f"{name}: {brand} filaments")
        (ok if any(n.startswith("Bambu") for n in names) else fail)(f"{name}: Bambu Lab filaments")
        for key in ("sparse_infill_density", "sparse_infill_pattern", "wall_loops", "brim_type", "support_type", "spiral_mode"):
            (ok if key in r["values"] else fail)(f"{name}: value {key} = {r['values'].get(key)}")
        print(f"     {len(r['filaments'])} filaments, processes: {[p['name'] for p in r['processes']]}")


MOVE = re.compile(r"^G[01]\s")
# OrcaSlicer drops the leading zero of values below 1 ("E.0234"), so the integer part is optional.
COORD = re.compile(r"([XYZEF])(-?(?:\d+\.?\d*|\.\d+))")


def check_gcode(name, path, expect):
    text = open(path, encoding="utf-8", errors="replace").read()
    lines = text.splitlines()
    (ok if len(lines) > 500 else fail)(f"{name}: {len(lines)} G-code lines")
    if "start" in expect:
        (ok if expect["start"] in text else fail)(f"{name}: start G-code contains {expect['start']}")
    if "paint" in expect:
        # Filament list for the Anycubic app: in the header and again in the ams_info block at the end
        head = [l for l in lines[:300] if l.startswith("; paint_info = ")]
        tail = [l for l in lines[-10:] if l.startswith("; paint_info = ")]
        types = [p["material_type"] for p in json.loads(head[0][15:])] if head else None
        (ok if types == expect["paint"] and tail == head[:1] else fail)(f"{name}: paint_info for the Anycubic app {types}")
    if "tool_at" in expect:
        # Colour changes by height: which tool prints the outer wall of the layer at each height
        tool, z, by_z = None, 0.0, {}
        for l in lines:
            m = re.match(r"^T(\d+)\s*(;.*)?$", l.strip())
            if m:
                tool = int(m.group(1))
            elif l.startswith(";Z:"):
                z = float(l[3:])
            elif l.startswith(";TYPE:Outer wall"):
                by_z.setdefault(z, tool)
        zs = sorted(by_z)
        first = by_z[zs[0]] if zs else None
        for at, want in expect["tool_at"].items():
            layer = min((q for q in zs if q >= float(at) - 1e-6), default=None)
            got = None if layer is None or by_z[layer] is None or first is None else by_z[layer] - first
            (ok if got == want else fail)(f"{name}: at {at} mm filament +{got} relative to the first (expected +{want})")
    if "outer_wall_moves_min" in expect:
        # Fuzzy skin breaks the outer wall into many short moves
        n, outer = 0, False
        for l in lines:
            if l.startswith(";TYPE:"):
                outer = l.startswith(";TYPE:Outer wall")
            elif outer and l.startswith("G1 ") and " E" in l:
                n += 1
        (ok if n >= expect["outer_wall_moves_min"] else fail)(f"{name}: {n} outer wall moves (expected >= {expect['outer_wall_moves_min']})")
    for line, want in expect.get("line_count", {}).items():
        n = sum(1 for l in lines if l.split(";")[0].strip() == line)
        (ok if n == want else fail)(f"{name}: {n} lines '{line}' (expected {want})")
    for needle in expect.get("contains", []):
        (ok if needle in text else fail)(f"{name}: G-code contains {needle!r}")
    if expect.get("thumbnail"):
        (ok if "thumbnail begin" in text or "thumbnail_PNG begin" in text else fail)(f"{name}: thumbnail for the printer screen")
    tool_changes = sum(1 for l in lines if re.match(r"^T\d+\s*(;.*)?$", l.strip()))
    if "tool_changes" in expect:
        (ok if tool_changes == expect["tool_changes"] else fail)(f"{name}: {tool_changes} tool changes (expected {expect['tool_changes']})")
    if "tool_changes_min" in expect:
        (ok if tool_changes >= expect["tool_changes_min"] else fail)(f"{name}: {tool_changes} tool changes (expected >= {expect['tool_changes_min']})")
    if "nozzle_temp" in expect:
        t = expect["nozzle_temp"]
        found = re.search(rf"(M10[49]\s.*S{t}\b|extruderTemp={t}\b)", text)
        (ok if found else fail)(f"{name}: nozzle temperature {t} °C set")
    # Extrusion moves stay on the bed
    x = y = 0.0
    lo_x = lo_y = 1e9
    hi_x = hi_y = -1e9
    relative = False
    extrusions = 0
    for l in lines:
        s = l.split(";")[0].strip()
        if s.startswith("G91"):
            relative = True
        elif s.startswith("G90"):
            relative = False
        if not MOVE.match(s) or relative:
            continue
        c = dict(COORD.findall(s))
        if "X" in c:
            x = float(c["X"])
        if "Y" in c:
            y = float(c["Y"])
        if "E" in c and float(c["E"]) > 0 and ("X" in c or "Y" in c):
            lo_x, lo_y, hi_x, hi_y = min(lo_x, x), min(lo_y, y), max(hi_x, x), max(hi_y, y)
            extrusions += 1
    if extrusions < 100:
        fail(f"{name}: only {extrusions} extrusion moves found")
        return
    bx0, by0, bx1, by1 = expect.get("bed", [0, 0, 1e9, 1e9])
    inside = lo_x >= bx0 - 0.5 and lo_y >= by0 - 0.5 and hi_x <= bx1 + 0.5 and hi_y <= by1 + 0.5
    (ok if inside else fail)(f"{name}: {extrusions} extrusion moves within X {lo_x:.1f}..{hi_x:.1f}, Y {lo_y:.1f}..{hi_y:.1f}")


def check_jobs(results):
    for fn in sorted(os.listdir(os.path.join(HERE, "jobs"))):
        name = fn[:-5]
        expect = json.load(open(os.path.join(HERE, "jobs", fn), encoding="utf-8")).get("expect", {})
        r = reply(results, name)
        if r is None:
            continue
        if not expect.get("ok", True):
            (ok if not r.get("ok") else fail)(f"{name}: rejected as expected ({r.get('error')})")
            continue
        if not r.get("ok"):
            fail(f"{name}: {r.get('error')}")
            continue
        s = r.get("summary", {})
        print(f"     {name}: {s.get('time', 0) / 60:.0f} min, {s.get('weight', 0):.1f} g, {s.get('layer_count')} layers, "
              f"{s.get('filament_changes')} filament changes, warnings {r.get('warnings')}")
        objects = r.get("objects", [])
        # Breakdown for the result screen: per filament and element, and the filament changes
        u = r.get("usage") or {}
        fils = u.get("filaments", [])
        feats = u.get("features", {})
        good = bool(fils) and "Outer wall" in feats and all(f.get("features") for f in fils)
        summed = sum(f.get("weight", 0) for f in fils)
        (ok if good and abs(summed - s.get("weight", 0)) < 0.05 * max(1.0, s.get("weight", 0)) else fail)(
            f"{name}: usage {len(fils)} filaments, {len(feats)} elements, {summed:.1f} g")
        changes = (u.get("changes") or {})
        if (s.get("filament_changes") or 0) != (changes.get("count") or 0):
            fail(f"{name}: usage counts {changes.get('count')} filament changes, summary {s.get('filament_changes')}")
        if name.startswith("s1-") and (changes.get("count") or 0) > 0:
            (ok if (changes.get("time") or 0) > 0 else fail)(f"{name}: {changes.get('count')} changes take {changes.get('time')} s")
        if "layers_min" in expect:
            (ok if (s.get("layer_count") or 0) >= expect["layers_min"] else fail)(f"{name}: {s.get('layer_count')} layers (expected >= {expect['layers_min']})")
        if expect.get("prime_tower"):
            (ok if r.get("prime_tower") else fail)(f"{name}: prime tower {r.get('prime_tower')}")
        if "min_gap" in expect:
            # Arranged objects keep this gap between their footprints (x or y separation)
            gaps = []
            for i in range(len(objects)):
                for j in range(i + 1, len(objects)):
                    a, b = objects[i]["bbox"], objects[j]["bbox"]
                    gaps.append(max(b[0] - a[2], a[0] - b[2], b[1] - a[3], a[1] - b[3]))
            g = min(gaps) if gaps else 0
            (ok if g >= expect["min_gap"] - 0.5 else fail)(f"{name}: smallest gap between objects {g:.1f} mm (expected >= {expect['min_gap']})")
        if "centred" in expect and objects:
            x0 = min(o["bbox"][0] for o in objects); x1 = max(o["bbox"][2] for o in objects)
            y0 = min(o["bbox"][1] for o in objects); y1 = max(o["bbox"][3] for o in objects)
            cx, cy = (x0 + x1) / 2, (y0 + y1) / 2
            ex, ey = expect["centred"]
            (ok if abs(cx - ex) < 2 and abs(cy - ey) < 2 else fail)(f"{name}: group centred at {cx:.1f}/{cy:.1f}")
        path = os.path.join(results, name + ".gcode")
        if not os.path.isfile(path):
            fail(f"{name}: no G-code file")
            continue
        check_gcode(name, path, expect)


def main(results):
    v = reply(results, "version")
    if v:
        print("engine", v.get("version"))
    check_describe(results)
    check_jobs(results)
    print()
    print(f"{len(failures)} failures")
    sys.exit(1 if failures else 0)


if __name__ == "__main__":
    main(sys.argv[1])
