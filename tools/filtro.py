"""Phase 2b reference: the best a filter app can do, on the phone's own JPEG.

    filtro.py foto.jpg <film> <sim_h1g1.jpg> <sim_h1g0.jpg> <sim_h0g0.jpg> out.jpg [--bloom 0.6] [--nulo]

Same colour as the simulation (the film's baked curves + print LUT, applied to the linearised JPEG), a uniform grain
overlay with the simulation's average strength, and the usual threshold bloom with a red tint. Per-channel gains match the
JPEG to the simulation without halo or grain (h0g0) in the mid-tones: the phone's auto white balance and exposure are
undone, so the vote compares the physics (halo, grain, highlights), not colour. --nulo: no bloom, no grain, prints the
mid-tone colour difference left against h0g0 (should be ~0: then colour alone can't tell them apart).
--otra: the JPEG comes from another shot (the stock camera's Night mode), not pixel-aligned: each image picks its own
mid-tones for the colour match.
"""
import argparse, json
from pathlib import Path

import numpy as np
from PIL import Image

FILMS = Path(__file__).resolve().parent.parent / "app" / "src" / "main" / "assets" / "films"


def srgb_to_lin(x):
    return np.where(x <= 0.04045, x / 12.92, ((x + 0.055) / 1.055) ** 2.4)


def load_film(fid):
    meta = json.loads((FILMS / f"{fid}.json").read_text())
    n = meta["lut_size"]
    lut = np.frombuffer((FILMS / f"{fid}.lut").read_bytes(), np.uint8).reshape(n, n, n, 4)
    lut = lut.transpose(2, 1, 0, 3)[..., :3].astype(np.float32) / 255   # stored [b][g][r] -> [r][g][b]
    return meta, lut


def film_colour(lin, meta, lut):
    """Scene-linear RGB -> display sRGB, as finish.comp does without grain or halo."""
    m = np.array(meta["layer_matrix"], np.float32).reshape(3, 3)
    e = lin @ m.T
    curves = np.array(meta["curves"], np.float32)
    grid = np.linspace(meta["log_e_min"], meta["log_e_max"], len(curves))
    loge = np.log10(np.maximum(e, 1e-9))
    d = np.stack([np.interp(loge[..., c], grid, curves[:, c]) for c in range(3)], -1)
    curves0 = np.array(meta["curves0"], np.float32); grid0 = np.linspace(meta["log_e0_min"], meta["log_e0_max"], len(curves0))
    loge = loge - d @ np.array(meta["couplers"], np.float32).reshape(3, 3).T
    d = np.stack([np.interp(loge[..., c], grid0, curves0[:, c]) for c in range(3)], -1)
    n = lut.shape[0]
    x = np.clip(d / meta["lut_max"], 0, 1) * (n - 1)
    i0 = np.minimum(x.astype(np.int32), n - 2); f = x - i0
    out = 0
    for dr in (0, 1):
        for dg in (0, 1):
            for db in (0, 1):
                w = (f[..., 0] if dr else 1 - f[..., 0]) * (f[..., 1] if dg else 1 - f[..., 1]) * (f[..., 2] if db else 1 - f[..., 2])
                out = out + w[..., None] * lut[i0[..., 0] + dr, i0[..., 1] + dg, i0[..., 2] + db]
    return out


def blur(img, sigma):
    """Gaussian-ish blur: three box passes (no scipy here)."""
    r = max(1, int(round(sigma * 0.8)))
    for _ in range(3):
        for ax in (0, 1):
            c = np.cumsum(np.pad(img, [(r + 1, r) if a == ax else (0, 0) for a in range(img.ndim)], mode="edge"), ax)
            img = (np.take(c, range(2 * r + 1, c.shape[ax]), ax) - np.take(c, range(0, c.shape[ax] - 2 * r - 1), ax)) / (2 * r + 1)
    return img


def luma(x):
    return x @ np.array([0.2126, 0.7152, 0.0722], np.float32)


def main():
    a = argparse.ArgumentParser()
    a.add_argument("jpg"); a.add_argument("film"); a.add_argument("sim"); a.add_argument("sim_nograin"); a.add_argument("sim_plain")
    a.add_argument("out"); a.add_argument("--nulo", action="store_true"); a.add_argument("--otra", action="store_true")
    a.add_argument("--bloom", type=float, default=0.6, help="bloom strength (0 off)")
    a.add_argument("--umbral", type=float, default=0.85, help="display brightness where the bloom starts")
    args = a.parse_args()

    sim = np.asarray(Image.open(args.sim).convert("RGB"), np.float32) / 255
    sim0 = np.asarray(Image.open(args.sim_nograin).convert("RGB"), np.float32) / 255
    plain = np.asarray(Image.open(args.sim_plain).convert("RGB"), np.float32) / 255
    src = Image.open(args.jpg).convert("RGB")
    if src.size != (sim.shape[1], sim.shape[0]):
        src = src.resize((sim.shape[1], sim.shape[0]), Image.LANCZOS)
    lin = srgb_to_lin(np.asarray(src, np.float32) / 255)
    meta, lut = load_film(args.film)

    # Per-channel gains (exposure + white balance) so the mid-tones match h0g0. Fixed point: the LUT mixes channels.
    small = lin[::8, ::8]
    mask = (luma(plain[::8, ::8]) > 0.15) & (luma(plain[::8, ::8]) < 0.85)
    g = np.ones(3, np.float32)
    for _ in range(20):
        od = film_colour(small * g, meta, lut)
        mo = ((luma(od) > 0.15) & (luma(od) < 0.85)) if args.otra else mask
        # compare on screen (display values), where a brightness difference shows; ^1.6: under the ~2.4 display gamma, damped so it converges
        g *= (plain[::8, ::8][mask].mean(0) / np.maximum(od[mo].mean(0), 1e-6)) ** 1.6
    out = film_colour(lin * g, meta, lut)
    o = film_colour(small * g, meta, lut)
    mo = ((luma(o) > 0.15) & (luma(o) < 0.85)) if args.otra else mask
    diff = (o[mo].mean(0) - plain[::8, ::8][mask].mean(0)) * 255
    print(f"ganancias {np.round(g, 3)}  diferencia media en medios tonos vs h0g0 (niveles 0-255): {diff.round(1)}")
    if args.nulo:
        Image.fromarray((np.clip(out, 0, 1) * 255 + 0.5).astype(np.uint8)).save(args.out, quality=92); return

    # Bloom: what filter apps do. Everything brighter than the threshold glows red-orange, whatever it is.
    if args.bloom > 0:
        y = luma(out)
        t = np.clip((y - args.umbral) / (1 - args.umbral), 0, 1)[..., None] * out
        s = 4                                                                 # blur at 1/4 res
        g = blur(t[::s, ::s], sigma=0.012 * out.shape[1] / s)
        g = np.asarray(Image.fromarray(luma(g).astype(np.float32), "F").resize((out.shape[1], out.shape[0]), Image.BILINEAR))
        glow = args.bloom * g[..., None] * np.array([1.0, 0.45, 0.25], np.float32)
        out = 1 - (1 - out) * (1 - np.clip(glow, 0, 1))                       # screen blend

    # Grain overlay: same average strength as the simulation's, but the same texture everywhere.
    d = sim - sim0                                                            # grain (+ nothing else if both have halo)
    sd = (d - blur(d, 3)).reshape(-1, 3).std(0)                               # high-pass: grain only
    rng = np.random.default_rng(1)
    n = rng.standard_normal(out.shape).astype(np.float32)
    n = blur(n, 1) ; n /= n.reshape(-1, 3).std(0)
    out = out + n * sd

    Image.fromarray((np.clip(out, 0, 1) * 255 + 0.5).astype(np.uint8)).save(args.out, quality=92)
    print(f"{args.out}: grano σ {sd.round(4)}")


if __name__ == "__main__":
    main()
