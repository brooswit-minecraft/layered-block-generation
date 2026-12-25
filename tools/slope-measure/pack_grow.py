#!/usr/bin/env python3
"""Measurement only: Sickos' own hill check on its own patch and seed, then on more patches, naming every layer right under liquid."""
import sys
from pathlib import Path
root, out = Path(sys.argv[1]).resolve(), Path(sys.argv[2]).resolve()
p = Path('scripts/check_beta16.py'); s = p.read_text()
a = 'if at(x, k, z)["Name"].startswith("dynamicterrain:layered_"): info["layers right under liquid"] += 1'
assert s.count(a) == 1
s = s.replace(a, a.replace('info["layers right under liquid"] += 1', '\n                    info["layers right under liquid"] += 1; print("LAYERUNDER", x + c["xPos"] * 16, k, z + c["zPos"] * 16, at(x, k, z), "under", at(x, k + 1, z), "then", at(x, k + 2, z), flush=True)'))
Path('scripts/check_patched.py').write_text(s)
sys.path.insert(0, 'scripts')
import check_patched as c
whole = c.surface
for n, (x, z) in enumerate(((320, 320), (-640, 320))):
    x1, z1 = x + 159, z + 159
    c.AREA = f"{x} {z} {x1} {z1}"
    c.CORNERS = tuple(f"{i} 100 {j}" for i in (x, x + 80, x1) for j in (z, z + 80, z1))
    c.surface = lambda world, x=x, z=z, x1=x1, z1=z1: whole(world, x, z, x1, z1)
    try:
        c.grow(root, out / f"patch{n}.json")
    except sys.modules['active_suite'].SuiteError as e:
        print("RESULT patch", n, "error", e, flush=True)
    log = root.parent / "extra-logs" / f"patch{n}.log"
    if log.is_file():
        lines = [l for l in log.read_text(errors="replace").splitlines() if "WETNOW" in l or "SLOPESTAT" in l or "UNDERLIQUID" in l or "SCANSTAT" in l]
        wet = [l for l in lines if "WETNOW" in l]
        print(f"PATCH {n} writes that got wet: {len(wet)}")
        for l in wet: print("  ", l[l.index("WETNOW"):][:900])
        for l in [l for l in lines if "SLOPESTAT" in l or "SCANSTAT" in l]: print("  ", l[l.index("STAT") - 5:])
        if n == 0:
            shown = 0
            for i, l in enumerate(log.read_text(errors="replace").splitlines()):
                if shown < 60 and ("STAT" in l and not "SLOPE" in l or "Exception" in l or "smoothslopes" in l and "at " in l): print("   LOG", i, l[:260]); shown += 1
