"""How shift-variant is the halo pyramid? Point lights at many sub-grid positions, each one's halo profile against
the mean profile of all of them (= the shift-invariant kernel the pyramid stands for).

  py tools/halovar.py [down.comp up.comp]   -> max and p95 relative deviation in the ring 5-120 px, per radius"""
import sys
from pathlib import Path
import numpy as np
from PIL import Image
from pcrender import render

H, W = 3060, 4080
SP = 680                         # light spacing: the halo is ~0 past 320 px
RADII = [5, 10, 20, 40, 80, 120, 160, 200, 260]


def profiles(shaders=None, seed=1):
    rng = np.random.default_rng(seed)
    out = []
    for rep in range(4):
        sc = np.full((H, W, 3), 0.05, np.float32)
        pts = []
        for x in range(SP // 2, W - SP // 2, SP):
            y = H // 2 + int(rng.integers(-128, 128)); xx = x + int(rng.integers(-128, 128))
            sc[y - 2:y + 3, xx - 2:xx + 3] = 50.0
            pts.append((y, xx))
        dbg = {}
        render(None, "vision500t", grain=0, scene=sc, debug=dbg, shaders=shaders)
        hf = np.asarray(Image.fromarray(dbg["halo"][..., 0]).resize((W, H), Image.BILINEAR))
        def at(yy, xx):   # bilinear, so diagonal radii are exact too
            y0, x0 = int(np.floor(yy)), int(np.floor(xx)); fy, fx = yy - y0, xx - x0
            return ((1 - fy) * ((1 - fx) * hf[y0, x0] + fx * hf[y0, x0 + 1])
                    + fy * ((1 - fx) * hf[y0 + 1, x0] + fx * hf[y0 + 1, x0 + 1]))
        for y, x in pts:   # 8 directions per radius, so anisotropy counts as error too
            out.append([[at(y + r * np.sin(a), x + r * np.cos(a)) - 0.05
                         for a in np.arange(8) * np.pi / 4] for r in RADII])
    return np.array(out)          # (lights, radii, directions)


if __name__ == "__main__":
    sh = None
    if len(sys.argv) == 3:
        sh = {"down": Path(sys.argv[1]).read_text(encoding="utf-8"), "up": Path(sys.argv[2]).read_text(encoding="utf-8")}
    p = profiles(sh)
    mean = p.mean((0, 2))
    dev = np.abs(p / mean[None, :, None] - 1)
    for i, r in enumerate(RADII):
        iso = 100 * (p[:, i].mean(0) / mean[i] - 1)          # mean per direction: anisotropy
        shift = 100 * np.abs(p[:, i] / p[:, i].mean(0) - 1)   # per direction, across positions: shift variance
        print(f"  r={r:4d} px  halo {mean[i]:.4f}   total máx {100 * dev[:, i].max():5.1f} % p95 {100 * np.percentile(dev[:, i], 95):4.1f} %"
              f" | por posición máx {shift.max():4.1f} % | por dirección {iso.min():+4.1f}…{iso.max():+4.1f} %")
