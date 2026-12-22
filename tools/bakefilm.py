"""Bake a film + print paper (spektrafilm profiles) into what the phone shader needs:

  layer matrix 3x3   scene-linear sRGB (no white balance) -> exposure of each emulsion layer (spectral, but linear)
  curves 256x3       log10 exposure -> layer density (the datasheet characteristic curves)
  print LUT 33^3     negative layer densities -> display sRGB (negative dyes, enlarger light, paper, paper dyes, viewing)

  py tools/bakefilm.py [portra400 ...]   # -> app/src/main/assets/films/<id>.json + .lut (all of CATALOG by default)
  py tools/bakefilm.py --chart                                           # PNG test chart of every baked film

Profiles: spektrafilm (A. Volpato), CC BY-SA 4.0 — https://github.com/andreavolpato/spektrafilm
ponytail: CIE 1931 CMFs and illuminants are analytic (Wyman 2013 fit, Planck); swap in the CIE tables if
colours measure off by more than ~1 ΔE against spektrafilm itself.
"""
import json
import sys
from pathlib import Path

import numpy as np

ROOT = Path(__file__).resolve().parent.parent
FILMS = ROOT / "data" / "films"
OUT = ROOT / "app" / "src" / "main" / "assets" / "films"
WL = np.arange(380.0, 781.0, 5.0)
LUT_N = 33

SRGB_TO_XYZ = np.array([[0.4124, 0.3576, 0.1805], [0.2126, 0.7152, 0.0722], [0.0193, 0.1192, 0.9505]])
XYZ_TO_SRGB = np.linalg.inv(SRGB_TO_XYZ)
BRADFORD = np.array([[0.8951, 0.2664, -0.1614], [-0.7502, 1.7135, 0.0367], [0.0389, -0.0685, 1.0296]])


def _g(x, mu, s1, s2):
    s = np.where(x < mu, s1, s2)
    return np.exp(-0.5 * ((x - mu) / s) ** 2)


def cmf(wl=WL):
    """CIE 1931 2° colour matching functions, multi-lobe fit (Wyman, Sloan, Shirley 2013)."""
    x = 1.056 * _g(wl, 599.8, 37.9, 31.0) + 0.362 * _g(wl, 442.0, 16.0, 26.7) - 0.065 * _g(wl, 501.1, 20.4, 26.2)
    y = 0.821 * _g(wl, 568.8, 46.9, 40.5) + 0.286 * _g(wl, 530.9, 16.3, 31.1)
    z = 1.217 * _g(wl, 437.0, 11.8, 36.0) + 0.681 * _g(wl, 459.0, 26.0, 13.8)
    return np.stack([x, y, z], 1)


def planck(t, wl=WL):
    s = wl ** -5.0 / np.expm1(1.4388e7 / (wl * t))
    return s / s[np.argmin(abs(wl - 560))]


ILLUM = {"D50": 5003, "D55": 5503, "D65": 6504, "T": 3200, "TH-KG3": 3200, "K75P": 7500}
CMF = cmf()


def xyz(spec):
    return spec @ CMF


def smooth_basis(illum):
    """Three smooth, nonnegative reflectances that sum to 1 and, under `illum`, reproduce the sRGB primaries.
    Any scene-linear RGB becomes the spectrum illum * (basis @ rgb): white under the illuminant stays its spectrum.
    Nonnegative matters: an earlier version had lobes down to -0.8 at 680 nm (greens printed yellow-olive), and a
    least-squares fit that replaced it put -0.35 on green in Portra's blue layer (a leaf under LED, scene B ~ 0, got
    no blue exposure and printed orange like the street). A layer's exposure is an integral of nonnegative light x
    sensitivity: no colour may subtract from it. Same idea as Mallett & Yuksel 2019."""
    n = len(WL)
    d2 = np.diff(np.eye(n), 2, axis=0)
    q = d2.T @ d2
    a = xyz(illum[:, None] * np.eye(n)).T                       # 3 x n: reflectance -> XYZ under illum
    white = a.sum(1)
    target = SRGB_TO_XYZ * (white / SRGB_TO_XYZ.sum(1))[:, None]  # crude von Kries to the illuminant's white
    N = 3 * n                                                    # unknowns: rho_r, rho_g, rho_b
    big = np.kron(np.eye(3), 2 * q)                              # minimise curvature of all three
    cons = [np.kron(np.eye(3)[c], a) for c in range(3)] + [np.kron(np.ones(3), np.eye(n))]
    rhs = [target[:, c] for c in range(3)] + [np.ones(n)]
    pinned = []                                                  # active set: negative values pinned to 0
    while True:
        C = np.vstack(cons + [np.eye(N)[pinned]]); r = np.concatenate(rhs + [np.zeros(len(pinned))])
        k = len(r)
        kkt = np.block([[big, C.T], [C, np.zeros((k, k))]])
        sol = np.linalg.lstsq(kkt, np.concatenate([np.zeros(N), r]), rcond=None)[0][:N]
        neg = [i for i in np.flatnonzero(sol < -1e-9) if i not in pinned]
        if not neg:
            break
        pinned += neg
    return np.maximum(sol, 0).reshape(3, n).T                    # n x 3


def fit_layer_matrix(sens):
    """3x3 from scene-linear sRGB (no white balance, D65 white = 1) to the exposure of each layer (columns of
    `sens`): integrate the nonnegative smooth spectrum of each primary under D65. Checked against spektrafilm's
    spectral upsampling on a night photo (tree and grass under LED, street, wall): every layer within 0.1 log;
    on 3000 plausible reflectances under D65 and 3200 K it errs as little as a least-squares fit to them."""
    d65 = planck(ILLUM["D65"])
    return sens.T @ (d65[:, None] * smooth_basis(d65))


def load(name):
    d = json.loads((FILMS / f"{name}.json").read_text())
    D = {k: np.array(v, float) if isinstance(v, list) else v for k, v in d["data"].items()}
    return d["info"], D


def layer_densities(spectral_minus_base, dye):
    """Least-squares layer amounts that explain a spectral density with the three dyes."""
    return np.linalg.lstsq(dye, spectral_minus_base, rcond=None)[0]


SMOOTH = 0.15    # sigma in log E of that correction: point by point it left small breaks in the grey scale
# DIR couplers: a layer that develops releases an inhibitor that holds the others (and itself) back, which is what gives
# colour negative its saturation. Greys are unchanged by construction. log E lost by the row layer per unit of density
# of the column layer (cyan, magenta, yellow). Values: spektrafilm's default for negatives x COUPLERS.
COUPLERS = 0.75
DIR = np.array([[.336, .154, .168], [.353, .319, .226], [.302, .353, .273]])
MAX_FIX = 0.4    # largest density correction, about what masking couplers do


def neutral_balance(curves, le, grey_log_e, to_linear, iters=12):
    """Masking couplers and the lab make a grey shot under the film's own light print grey at every exposure.
    This model has no masking couplers, so it shows a colour crossover (blue shadows, yellow highlights); instead,
    re-solve the red and blue layer curves so the grey scale prints neutral, keeping the green layer as it is.
    ponytail: corrects neutrals only; saturated colours keep the unmasked dyes' extra saturation."""
    shift = grey_log_e - grey_log_e[1]            # layer i sees log E_green + shift_i for a grey
    dg = curves[:, 1]
    d = np.stack([np.interp(le + shift[i], le, curves[:, i]) for i in range(3)], 1)   # grey ramp, per green log E
    d0 = d.copy()
    def err(dd):
        rgb = np.maximum(to_linear(dd), 1e-6)
        return np.stack([np.log(rgb[:, 0] / rgb[:, 1]), np.log(rgb[:, 2] / rgb[:, 1])], 1)

    for _ in range(iters):                          # 2x2 Newton on log(R/G), log(B/G), green density fixed
        e0 = err(d)
        jac = np.zeros((len(le), 2, 2))
        for k, c in enumerate((0, 2)):
            dd = d.copy(); dd[:, c] += 1e-3
            jac[:, :, k] = (err(dd) - e0) / 1e-3
        ok = np.abs(np.linalg.det(jac)) > 0.05       # only where the paper still responds (not toe/shoulder)
        step = np.zeros_like(e0)
        step[ok] = np.linalg.solve(jac[ok], -e0[ok][..., None])[..., 0]
        d[:, 0] = np.maximum(d[:, 0] + np.clip(step[:, 0], -0.1, 0.1), 0)
        d[:, 2] = np.maximum(d[:, 2] + np.clip(step[:, 1], -0.1, 0.1), 0)
    # Keep the solved correction only where it converged to neutral with a mask-sized change; past that (paper
    # toe/shoulder) hold the last good correction constant, like a mask does, instead of chasing the error.
    corr = d - d0
    good = (np.abs(err(d)).max(1) < 0.03) & (np.abs(corr).max(1) < MAX_FIX)
    good &= (le >= np.log10(2.0 ** -6)) & (le <= np.log10(2.0 ** 4))
    idx = np.flatnonzero(good)
    step = le[1] - le[0]; n = int(4 * SMOOTH / step)
    for c in (0, 2):
        fix = np.interp(np.arange(len(le)), idx, corr[idx, c])                   # ends held constant
        k = np.exp(-.5 * (np.arange(-n, n + 1) * step / SMOOTH) ** 2)            # a mask is smooth in log E
        d[:, c] = np.maximum(d0[:, c] + np.convolve(np.pad(fix, n, mode="edge"), k / k.sum(), "valid"), 0)
    d[:, 1] = dg
    d = np.maximum.accumulate(d, 0)                 # characteristic curves never go down
    # back to each layer's own log E axis
    return np.stack([np.interp(le - shift[i], le, d[:, i]) for i in range(3)], 1)



def before_couplers(curves, le, shift, K):
    """Curves without the inhibition between layers, on their own log E grid, such that greys still land on `curves`.
    shift: log E of the grey in each layer relative to the first argument's axis (grey under the film's own light)."""
    t = np.linspace(le[0] - 3, le[-1] + 3, 6000)
    dg = np.stack([np.interp(t + shift[i], le, curves[:, i]) for i in range(3)], 1)   # grey scale: density of each layer
    lp = t[:, None] + shift - dg @ K.T                                                # log E each layer really develops
    assert (np.diff(lp, axis=0) > 0).all(), "couplers too strong for these curves: exposure folds back"
    le0 = np.linspace(le[0] - (dg @ K.T).max(), le[-1], len(le))
    return le0, np.stack([np.interp(le0, lp[:, i], dg[:, i]) for i in range(3)], 1)


def wratten25(wl=WL):
    """Red filter: passes above ~590 nm (smooth edge)."""
    return 1 / (1 + np.exp(-(wl - 595) / 8))


def light_rgb(name):
    l = xyz(planck(ILLUM[name])) / xyz(planck(ILLUM["D65"]))[1] @ XYZ_TO_SRGB.T
    return (l / (l @ SRGB_TO_XYZ[1])).round(5).tolist()


def bake(film_name, paper_name, spec=None):
    spec = spec or {}
    fi, F = load(film_name)
    pi, P = load(paper_name)
    sens = 10 ** F["log_sensitivity"]                           # n x 3, relative spectral sensitivity
    sens = np.nan_to_num(sens)
    m = fit_layer_matrix(sens)                                  # 3x3: scene RGB -> layer exposure

    # Exposure: an 18 % grey under the film's own reference light lands at log E = 0 on the green layer.
    ref = planck(ILLUM[fi["reference_illuminant"]])
    ref = ref / xyz(ref)[1] * xyz(planck(ILLUM["D65"]))[1]     # same brightness as the D65 white
    # through the matrix, not the exact spectrum: the lab's grey balance must hold in the path the photo takes. RGB
    # upsampling misses tungsten's blue by up to +0.15 log (500T), which tinted the grey under the film's own light.
    grey_ref = m @ ((xyz(ref * 0.18) / xyz(planck(ILLUM["D65"]))[1]) @ XYZ_TO_SRGB.T)
    norm = grey_ref[1]
    m = m / norm
    grey_ref = grey_ref / grey_ref[1]

    # Catalog variations change only what light reaches each layer; curves, printer lights and the lab's grey
    # balance stay the base film's own, so the result is the film "shot differently", not a re-tuned film.
    if spec.get("sens") == "redscale":
        # loaded backwards: light crosses the orange base first and the yellow filter before the blue layer
        t = 10 ** -np.nan_to_num(F["base_density"])
        s2 = sens * t[:, None]
        s2[:, 2] *= wratten25(WL + 95)                           # yellow filter: cuts below ~500 nm
        m = fit_layer_matrix(s2) / norm
        m /= (m @ np.full(3, 0.18)).max()                         # metered for the brightest layer (+stops, as people do)
    elif spec.get("sens") == "pan_red":
        # one panchromatic layer behind a red filter; every colour lands on the film's own grey scale
        pan = (sens / sens.max(0)).sum(1) * wratten25()
        p = fit_layer_matrix(pan[:, None])[0]
        p /= p @ np.full(3, 0.18)                                 # metered through the filter
        m = np.outer(grey_ref, p)
    if "mix" in spec:
        g = m @ np.full(3, 0.18)
        m = np.array(spec["mix"], float) @ m
        if spec.get("keep_grey"):                                 # greys expose every layer as before: only colours move
            m = np.diag(g / (m @ np.full(3, 0.18))) @ m

    le = F["log_exposure"]; curves = np.nan_to_num(F["density_curves"])
    dmax = curves.max(0)

    def neg_density(log_e, x=le, y=None):  # per-layer curve lookup
        y = curves if y is None else y
        return np.array([np.interp(log_e[i], x, y[:, i]) for i in range(3)])

    def develop(log_e):  # curve + couplers, as finish.comp
        d = neg_density(log_e)
        return neg_density(log_e - np.tensordot(K, d, 1), le0, curves0)

    # Printer lights: a lab prints the properly exposed grey (under the film's light) to the paper's mid grey.
    pdye = np.nan_to_num(P["channel_density"]); pbase = np.nan_to_num(P["base_density"])
    p_mid = layer_densities(np.nan_to_num(P["midscale_neutral_density"]) - pbase, pdye)
    ple = P["log_exposure"]; pcurves = np.nan_to_num(P["density_curves"])
    p_target_logh = np.array([np.interp(p_mid[j], pcurves[:, j], ple) for j in range(3)])
    psens = np.nan_to_num(10 ** P["log_sensitivity"])
    lamp = planck(ILLUM[pi["reference_illuminant"]])
    ndye = np.nan_to_num(F["channel_density"]); nbase = np.nan_to_num(F["base_density"])

    def print_logh(dn):  # dn: (..., 3) negative layer densities -> paper layer log exposure
        spectral = nbase + dn @ ndye.T
        return np.log10(np.maximum((lamp * 10 ** -spectral) @ psens, 1e-30))

    light = p_target_logh - print_logh(neg_density(np.log10(np.maximum(grey_ref * 0.18 / 0.18, 1e-9))))

    view = planck(ILLUM[pi["viewing_illuminant"]])
    paper_white = xyz(view * 10 ** -pbase)
    # adapt the paper white (under its viewing light) to the display's D65 white
    dst = SRGB_TO_XYZ.sum(1)
    cat = np.linalg.inv(BRADFORD) @ np.diag((BRADFORD @ dst) / (BRADFORD @ (paper_white / paper_white[1]))) @ BRADFORD

    def to_linear(dn):
        logh = print_logh(dn) + light
        dp = np.stack([np.interp(logh[..., j], ple, pcurves[:, j]) for j in range(3)], -1)
        refl = 10 ** -(pbase + dp @ pdye.T)
        x = xyz(view * refl) / paper_white[1]
        return (x @ cat.T) @ XYZ_TO_SRGB.T

    def to_display(dn):
        rgb = to_linear(dn)
        if spec.get("mono"):
            rgb = (rgb @ SRGB_TO_XYZ[1])[..., None].repeat(3, -1)  # black and white: luminance only
        rgb = np.clip(rgb, 0, 1)
        return np.where(rgb <= 0.0031308, 12.92 * rgb, 1.055 * rgb ** (1 / 2.4) - 0.055)

    curves = neutral_balance(curves, le, np.log10(grey_ref), to_linear)
    K = DIR * COUPLERS
    le0, curves0 = before_couplers(curves, le, np.log10(grey_ref), K)
    dmax = curves.max(0)

    lut_max = float(np.ceil(dmax.max() * 10) / 10)
    g = np.linspace(0, lut_max, LUT_N)
    dn = np.stack(np.meshgrid(g, g, g, indexing="ij"), -1)     # [r][g][b] layer densities (cyan, magenta, yellow)
    lut = to_display(dn)                                        # 33 x 33 x 33 x 3
    meta = dict(film=fi["name"], paper=pi["name"], layer_matrix=m.flatten().tolist(),
                log_e_min=float(le[0]), log_e_max=float(le[-1]), curves=curves.round(5).tolist(),
                curves0=curves0.round(5).tolist(), log_e0_min=float(le0[0]), log_e0_max=float(le0[-1]),
                couplers=K.flatten().round(5).tolist(),
                d_max=dmax.round(4).tolist(), lut_size=LUT_N, lut_max=lut_max,
                source="spektrafilm (A. Volpato), CC BY-SA 4.0",
                nombre=spec.get("nombre", fi["name"]), descripcion=spec.get("descripcion", ""),
                rms_granularity=spec.get("rms", 10.0), cloud_um=spec.get("cloud_um", 6.0),
                halo=list(spec.get("halo", AH[fi["antihalation"]])),
                halo_radius_um=spec.get("halo_radius_um", 100.0),
                # the lab: scene RGB (luminance 1) of the light this film is made for, and of the Día / Noche settings
                luz_ref=light_rgb(fi["reference_illuminant"]), luz_dia=light_rgb("D55"), luz_noche=light_rgb("T"))
    return meta, lut, (m, develop, to_display)


def write(meta, lut, out_name):
    OUT.mkdir(parents=True, exist_ok=True)
    (OUT / f"{out_name}.json").write_text(json.dumps(meta))
    # 3D texture order: x = red-layer density (fastest), then green, then blue -> transpose [r][g][b] to [b][g][r]
    rgba = np.concatenate([lut, np.ones(lut.shape[:3] + (1,))], -1).transpose(2, 1, 0, 3)
    (OUT / f"{out_name}.lut").write_bytes(np.round(rgba * 255).astype(np.uint8).tobytes())


def chart(models):
    """Grey ramp + saturated patches under daylight (D65) and tungsten (3200 K), through each baked film."""
    from PIL import Image
    pats = [(.18, .18, .18), (.5, .1, .1), (.1, .4, .1), (.1, .1, .5), (.6, .5, .1), (.4, .25, .2), (.1, .3, .45)]
    ramp = [(v, v, v) for v in 0.18 * 2.0 ** np.arange(-5, 5.5)]
    tung = planck(3200) / xyz(planck(3200))[1] * xyz(planck(6504))[1]
    basis = smooth_basis(planck(6504))
    # tungsten-lit scene in camera-linear sRGB: the reflectance spectra under 3200 K, seen by the CMFs
    to_rgb = lambda refl_rgb: (xyz(tung * (basis @ np.array(refl_rgb))) @ XYZ_TO_SRGB.T) / xyz(planck(6504))[1]
    rows = []
    for name, (m, neg, disp) in models.items():
        for light in ("D65", "3200K"):
            cells = []
            for c in ramp + pats:
                rgb = np.array(c) if light == "D65" else to_rgb(c)
                dn = neg(np.log10(np.maximum(m @ rgb, 1e-9)))
                cells.append(disp(dn))
            rows.append((f"{name} {light}", cells))
    w = 40
    img = np.ones((len(rows) * w, len(rows[0][1]) * w, 3))
    for i, (_, cells) in enumerate(rows):
        for j, c in enumerate(cells):
            img[i * w:(i + 1) * w, j * w:(j + 1) * w] = c
    out = ROOT / "samples" / "out" / "chart.png"
    Image.fromarray((img * 255).astype(np.uint8)).save(out)
    print("chart:", out, "| filas:", ", ".join(r[0] for r in rows))


# Halation: how much of the light bounced back from the base re-exposes each layer (red layer sits nearest the base).
# Physical range for a film with no anti-halation layer: 0.16-0.5 of the red light. The glow's size follows the base
# thickness (~65 µm per bounce, up to 3 bounces), not the film: hence one radius, 100 µm in the pyramid's terms.
AH = {"strong": (0.01, 0.0033, 0.0),  # Kodak still films: anti-halation backing, a small amber glow on lamps only
      "weak": (0.08, 0.02, 0.0),     # red : green as in spektrafilm for these two
      "none": (0.20, 0.01, 0.0)}      # rem-jet removed (CineStill). Checked against real scans: night glow profile by
                                      # distance (7 scans, 35mmc) and sunlit edges (sillystill pair: none visible).
                                      # Green 1/20 of red: white core, orange ring, red falloff, as in the scans
# Grain: RMS granularity relative to Portra 400 = 10, scaled by Kodak's Print Grain Index (Portra 400 PGI 37,
# Gold 200 PGI 44, E-4050 / E-7022). Films without published data: estimates from reviews, marked "est.".
P = "kodak_portra_endura"
CATALOG = {  # app id: (negative, paper, spec)
    "portra400": ("kodak_portra_400", P, dict(nombre="Retrato 400", rms=10,
        descripcion="Natural y suave, piel cálida. Con el laboratorio en DÍA, los bombillos salen naranja.")),
    "vision500t": ("kodak_vision3_500t", P, dict(nombre="Tungsteno 800", rms=11, halo=AH["none"],  # pushed: est.
        descripcion="Hecha para la noche: halos rojos alrededor de las luces. Con el laboratorio en NOCHE, el día sale azul.")),
    "gold200": ("kodak_gold_200", P, dict(nombre="Oro 200", rms=12,
        descripcion="Cálida y amarilla, de álbum familiar. Mejor con sol.")),
    "fenix200": ("kodak_gold_200", P, dict(nombre="Fénix 200", rms=16, halo=(0.18, 0.025, 0.0),  # est.: no anti-halation, warmer glow
        descripcion="Grano grueso y halos rojos alrededor de las luces (sin capa antihalo). Día y noche.")),
    "purpura": ("kodak_portra_400", P, dict(nombre="Púrpura", rms=14,  # est.
        keep_grey=True, mix=[[.5, .5, 0], [0, 0, 1], [0, .5, .5]],   # cyan<-red+green, magenta<-blue, yellow<-green+blue
        descripcion="Los verdes salen morados y los azules verdes. Más visible de día con vegetación.")),
    "redscale": ("kodak_portra_400", P, dict(nombre="Redscale", rms=13, sens="redscale",  # est.
        descripcion="Película al revés: todo rojo-naranja-amarillo, el azul desaparece. Mejor con sol.")),
    "bn_rojo": ("kodak_portra_400", P, dict(nombre="B/N filtro rojo", rms=14, sens="pan_red", mono=True,  # est.
        descripcion="Blanco y negro con filtro rojo: cielo azul casi negro, nubes y piel claras. Mejor con sol.")),
    "azul": ("kodak_portra_400", P, dict(nombre="Azul imposible", rms=10, mix=[[1, 0, 0], [0, 1, 0], [0, 0, 2]],
        halo=(0.0, 0.01, 0.20),
        descripcion="Un paso más de exposición en el azul: todo azulado, y halos azules en las luces de noche.")),
}

if __name__ == "__main__":
    models = {}
    only = [a for a in sys.argv[1:] if not a.startswith("--")]
    for out_name, (film, paper, spec) in CATALOG.items():
        if only and out_name not in only:
            continue
        meta, lut, model = bake(film, paper, spec)
        write(meta, lut, out_name)
        models[out_name] = model
        print(f"{out_name}: {meta['film']} -> {meta['paper']}, matriz {np.round(model[0], 3).tolist()}")
    if "--chart" in sys.argv:
        chart(models)
