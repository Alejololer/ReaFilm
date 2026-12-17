"""Grain on a grey wedge (-4..+4 EV): statistical grain against crystal by crystal, in layer density.

  py tools/cuna.py [film]   -> mean D, RMS granularity (48 µm datasheet aperture, x1000), per-pixel σ, skewness
                               and the noise spectrum per step, for both modes."""
import sys
import numpy as np
from pcrender import render

film = sys.argv[1] if len(sys.argv) > 1 else "portra400"
EV = np.arange(-4, 5)
SW, H = 256, 512
scene = np.concatenate([np.full((H, SW, 3), 0.18 * 2.0 ** ev / 1.85, np.float32) for ev in EV], 1)
um_px = 36000 / 4080             # same pixel pitch as a 12 MP photo of a 36 mm frame (pcrender does the same)
modes = {}
for mode, ex in (("estadístico", ()), ("cristal", ("cristal",))):
    d, _ = render(None, film, halo=0.0, exact=ex, density=True, scene=scene)
    modes[mode] = d


def stats(patch):
    k = max(1, round(np.sqrt(1810) / um_px))           # square of the aperture's area, in px
    hh, ww = patch.shape[0] // k * k, patch.shape[1] // k * k
    blocks = patch[:hh, :ww].reshape(hh // k, k, ww // k, k).mean((1, 3))
    rms48 = blocks.std() * np.sqrt((k * um_px) ** 2 / 1810) * 1000
    x = patch - patch.mean()
    return patch.mean(), rms48, patch.std(), (x ** 3).mean() / max(x.std() ** 3, 1e-12)


def spectrum(patch):
    f = np.abs(np.fft.fft2(patch - patch.mean())) ** 2
    fy, fx = np.meshgrid(np.fft.fftfreq(patch.shape[0]), np.fft.fftfreq(patch.shape[1]), indexing="ij")
    r = np.hypot(fx, fy)
    return [f[(r >= a) & (r < b)].mean() for a, b in ((0.02, 0.08), (0.08, 0.2), (0.2, 0.35), (0.35, 0.5))]


print(f"{film}: k = {max(1, round(np.sqrt(1810) / um_px))} px; RMS de la hoja técnica = densidad 1,0")
for c, layer in enumerate("RGB"):
    print(f"\ncapa {layer}:  EV | D media (est / crist) | RMS48 (est / crist) | σ px (est / crist) | asimetría (est / crist) | espectro crist/est (bajo→alto)")
    for i, ev in enumerate(EV):
        sl = (slice(64, H - 64), slice(i * SW + 32, (i + 1) * SW - 32))
        a = stats(modes["estadístico"][sl][..., c]); b = stats(modes["cristal"][sl][..., c])
        sa, sb = spectrum(modes["estadístico"][sl][..., c]), spectrum(modes["cristal"][sl][..., c])
        ratio = " ".join(f"{y / max(x, 1e-12):.2f}" for x, y in zip(sa, sb))
        print(f"  {ev:+d}  | {a[0]:.3f} / {b[0]:.3f} | {a[1]:5.1f} / {b[1]:5.1f} | {a[2]:.4f} / {b[2]:.4f} | {a[3]:+.2f} / {b[3]:+.2f} | {ratio}")
