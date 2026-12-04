"""Writes the UI test's models as binary STL: OrcaSlicer's 3DBenchy and calibration cube (Draco files in OrcaSlicer).
usage: decode_models.py <dir with .drc files> <out-dir>
"""
import os
import sys

import DracoPy
import numpy as np
import trimesh

src, out = sys.argv[1], sys.argv[2]
os.makedirs(out, exist_ok=True)
for name in ("3DBenchy", "OrcaCube_v2"):
    with open(os.path.join(src, name + ".drc"), "rb") as f:
        m = DracoPy.decode(f.read())
    mesh = trimesh.Trimesh(np.array(m.points).reshape(-1, 3), np.array(m.faces).reshape(-1, 3), process=False)
    mesh.export(os.path.join(out, name + ".stl"))
    print(name, len(mesh.faces), "triangles", mesh.extents.round(1))
