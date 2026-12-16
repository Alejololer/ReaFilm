"""Measures the error of each baked 33^3 print LUT (8-bit, trilinear like the GPU) against the exact print model.
  py tools/lutcheck.py      -> mean / p99 / max ΔE2000 per film, over scene colours from -6 to +5 EV."""
import json
import numpy as np
import bakefilm as b


def lab(srgb):
    lin = np.where(srgb <= 0.04045, srgb / 12.92, ((srgb + 0.055) / 1.055) ** 2.4)
    x = lin @ b.SRGB_TO_XYZ.T / b.SRGB_TO_XYZ.sum(1)
    f = np.where(x > (6 / 29) ** 3, np.cbrt(x), x / (3 * (6 / 29) ** 2) + 4 / 29)
    return np.stack([116 * f[:, 1] - 16, 500 * (f[:, 0] - f[:, 1]), 200 * (f[:, 1] - f[:, 2])], 1)


def de2000(l1, l2):
    L1, a1, b1 = l1.T; L2, a2, b2 = l2.T
    c1, c2 = np.hypot(a1, b1), np.hypot(a2, b2); cm = (c1 + c2) / 2
    g = 0.5 * (1 - np.sqrt(cm ** 7 / (cm ** 7 + 25 ** 7)))
    a1p, a2p = a1 * (1 + g), a2 * (1 + g)
    c1p, c2p = np.hypot(a1p, b1), np.hypot(a2p, b2)
    h1, h2 = np.degrees(np.arctan2(b1, a1p)) % 360, np.degrees(np.arctan2(b2, a2p)) % 360
    dl, dc = L2 - L1, c2p - c1p
    dh = np.where(c1p * c2p == 0, 0, ((h2 - h1 + 180) % 360) - 180)
    dH = 2 * np.sqrt(c1p * c2p) * np.sin(np.radians(dh / 2))
    lm, cpm = (L1 + L2) / 2, (c1p + c2p) / 2
    hm = np.where(c1p * c2p == 0, h1 + h2, np.where(abs(h1 - h2) > 180, (h1 + h2 + 360) / 2, (h1 + h2) / 2)) % 360
    t = 1 - .17 * np.cos(np.radians(hm - 30)) + .24 * np.cos(np.radians(2 * hm)) + .32 * np.cos(np.radians(3 * hm + 6)) - .2 * np.cos(np.radians(4 * hm - 63))
    sl = 1 + .015 * (lm - 50) ** 2 / np.sqrt(20 + (lm - 50) ** 2); sc = 1 + .045 * cpm; sh = 1 + .015 * cpm * t
    rt = -2 * np.sqrt(cpm ** 7 / (cpm ** 7 + 25 ** 7)) * np.sin(np.radians(60 * np.exp(-((hm - 275) / 25) ** 2)))
    return np.sqrt((dl / sl) ** 2 + (dc / sc) ** 2 + (dH / sh) ** 2 + rt * (dc / sc) * (dH / sh))


def trilinear(lut, x):  # lut [r][g][b][3], x in grid units
    i = np.clip(np.floor(x).astype(int), 0, lut.shape[0] - 2); f = x - i
    out = 0
    for dr in (0, 1):
        for dg in (0, 1):
            for db in (0, 1):
                w = (f[:, 0] if dr else 1 - f[:, 0]) * (f[:, 1] if dg else 1 - f[:, 1]) * (f[:, 2] if db else 1 - f[:, 2])
                out = out + w[:, None] * lut[i[:, 0] + dr, i[:, 1] + dg, i[:, 2] + db]
    return out


if __name__ == "__main__":
    rng = np.random.default_rng(0)
    lum = 0.18 * 2.0 ** rng.uniform(-6, 5, 20000)                 # scene exposure range after the HDR merge
    rgb = lum[:, None] * 2.0 ** rng.uniform(-1.5, 1.5, (20000, 3))  # plus colour
    for name, (film, paper, spec) in b.CATALOG.items():
        meta, _, (m, neg, disp) = b.bake(film, paper, spec)
        n = meta["lut_size"]
        raw = np.frombuffer((b.OUT / f"{name}.lut").read_bytes(), np.uint8).reshape(n, n, n, 4)
        lut = raw.transpose(2, 1, 0, 3)[..., :3] / 255.0           # back to [r][g][b]
        dn = np.stack([neg(np.log10(np.maximum(m @ c, 1e-9))) for c in rgb])
        exact = disp(dn)
        approx = trilinear(lut, np.clip(dn / meta["lut_max"], 0, 1) * (n - 1))
        d = de2000(lab(exact), lab(np.clip(approx, 0, 1)))
        print(f"{name}: ΔE2000 media {d.mean():.2f}  p99 {np.percentile(d, 99):.2f}  max {d.max():.2f}  "
              f"(lut_max {meta['lut_max']}, densidad usada hasta {dn.max(0).round(2)})")
