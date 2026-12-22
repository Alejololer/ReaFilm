"""Same film engine as the phone, on the PC GPU (desktop OpenGL 4.3 via moderngl): same shaders, same passes.

  py tools/pcrender.py <foto> <film> out.jpg [--halo 1] [--grain 1] [--runs 3] [--exacto fp32,halo]
  <foto> = samples/<foto>.u16 + .json (+ .short.u16), from tools/dng2bayer.py

Host side mirrors app/src/main/kotlin/dev/reafilm/Bench.kt line for line; keep them in step."""
import argparse, json, math, time
from pathlib import Path
import numpy as np
import moderngl
from PIL import Image

ROOT = Path(__file__).resolve().parent.parent
ASSETS = ROOT / "app/src/main/assets"
HEADER = "#version 430\n"   # the phone prepends "#version 310 es" + precisions; bodies are shared
LEVELS = 7
LAB_MAX = 6.0   # limit of the lab correction per layer (2.6 stops)
MARGIN = 4   # texels kept outside the frame on every pyramid level (down.comp)
LIGHTS = 300.0   # clipped lights vs the clip level when the photo has no measurement ("luces"); as in Bench.kt
PAD = 768   # exact halo: kernel support (level 7 = 128 px, weight ~2 %), well inside


# Exact versions of the numerical shortcuts in CAMBIOS.md (Extra Pro). Look choices (knee, chroma, layer matrix,
# exposure) are not here: their "exact" version is a different look, not a more precise one.
#   fp32  half floats (textures and images) -> 32-bit floats
#   halo  Dual-Kawase pyramid -> the kernel the pyramid stands for (its impulse response averaged over positions,
#         so the same kernel without the aliasing), convolved at full resolution with an FFT
#   cristal  statistical grain -> crystal by crystal (crystal.comp), on the layer exposure finish.comp computes
EXACT = ("fp32", "halo", "cristal")
FIN_STORE = "imageStore(uOut, p, vec4(textureLod(uPrint, w, 0.0).rgb, 1.0));"
OUT8 = "layout(rgba8, binding = 0)"
# Measured calibration to the datasheet RMS at D = 1 (tools/cuna.py): the 48 µm aperture also cuts through dye
# clouds at its edge, so the point-crystal formula gives ~15 % less granularity than it aims for.
K_CRYSTAL = (8.5 / 10) ** 2    # fewer, heavier crystals
K_STAT = 10 / 9.3              # keep in step with Bench.kt
TILE = 256   # crystal pass: one dispatch per 256x256 tile, finish() between, under the ~2 s GPU watchdog


def pyramid_kernel(run_pyramid, size, tex_in, upload):
    """Impulse response of the pyramid, averaged over 16 sub-cell positions, at full resolution."""
    w, h = size
    acc = np.zeros((h, w))
    for dy in range(4):
        for dx in range(4):
            img = np.zeros((h, w, 4), np.float32)
            img[h // 2 + dy, w // 2 + dx] = 1e4   # not 1: the far tail (~1e-7 of the peak) underflows in fp16
            upload(tex_in, img)
            r = run_pyramid()                          # half res
            r = np.asarray(Image.fromarray(r[..., 1]).resize((w, h), Image.BILINEAR))   # as finish samples it
            acc += np.roll(r, (-dy, -dx), (0, 1))
    k = acc / acc.sum()
    return np.fft.ifftshift(k)                         # centre at (0, 0) for the FFT


def gtri(k, s):
    """(Gaussian σ = s px ⊗ triangle [-1, 1]) at offset k: a dye cloud integrated over the cell its crystal sits in and
    over the pixel it lands on. The dye-cloud image blur, crystal by crystal, in expectation."""
    n = 400
    return sum((1 - abs(t)) * math.exp(-0.5 * ((k - t) / s) ** 2)
               for t in (-1 + (i + 0.5) * 2 / n for i in range(n))) * 2 / n / (s * math.sqrt(2 * math.pi))


def noise_weights(s):
    """Grain filter, 1D taps at |offset| 0, 1, 2: the zero-phase square root of the crystals' noise correlation.
    Two clouds each integrated over cell and pixel correlate as gtri at σ√2; its spectrum's square root is the filter.
    Scaled so white noise of variance 1/12 through the 5x5 (no corners) comes out with variance 1."""
    R = [gtri(k, s * math.sqrt(2)) for k in range(7)]
    N = 64
    sq = [math.sqrt(max(R[0] + 2 * sum(R[k] * math.cos(2 * math.pi * m * k / N) for k in range(1, 7)), 0)) for m in range(N)]
    w = [sum(sq[m] * math.cos(2 * math.pi * m * j / N) for m in range(N)) / N for j in range(3)]
    v = sum((w[abs(i)] * w[abs(j)]) ** 2 for i in range(-2, 3) for j in range(-2, 3) if abs(i) + abs(j) < 4)
    return [x * (12 / v) ** 0.25 for x in w]


def lab_gain(fm, lab, luz):
    """The lab's colour correction, as exposure per layer: what brings a grey under light `luz` to where the film's own
    light puts it, colour and brightness (a lab prints the grey to the same density). auto = the light the phone measured (none: untouched).
    Clamped: under sodium the blue layer sees almost nothing and no lab could bring it back either. = Bench.labGain"""
    luz = {"auto": luz, "dia": fm["luz_dia"], "noche": fm["luz_noche"]}[lab]
    if luz is None:
        return np.ones(3)
    M = np.array(fm["layer_matrix"]).reshape(3, 3)
    g = (M @ fm["luz_ref"]) / np.maximum(M @ luz, 1e-4)
    return g[1] * np.clip(g / g[1], 1 / LAB_MAX, LAB_MAX)


def render(name, film, halo=1.0, grain=1.0, runs=1, seed_run=0, exact=(), density=False, crop=None, scene=None,
           debug=None, shaders=None, ev=0.0, color=0.0, halo_size=1.0, lab="auto", folder=None):
    """ev, color, halo_size (+ halo, grain): the user's 5 controls, as Recipe in Bench.kt."""
    """lab: auto | dia | noche, see lab_gain. folder: where <name>.u16 + .json are (samples/ by default)."""
    """shaders: {name: GLSL body} to try a variant of a pass without touching the app's shaders."""
    """density: write layer densities (float) instead of the print, to measure grain.
    crop: (x, y, w, h), the crystal pass only runs there and only that part is returned.
    scene: (h, w, 3) scene-linear array instead of a photo (synthetic wedges); `name` is then ignored."""
    ctx = moderngl.create_standalone_context(require=430)
    fdt = "f4" if "fp32" in exact else "f2"
    folder = Path(folder or ROOT / "samples")
    if scene is None:
        meta = json.loads((folder / f"{name}.json").read_text())
        raw = (folder / f"{name}.u16").read_bytes()
    else:
        meta = dict(width=scene.shape[1], height=scene.shape[0], cfa=[1, 0, 2, 1], black=[0] * 4, white=1,
                    cam_to_scene=list(np.eye(3).ravel()), frame_mm=scene.shape[1] * 36 / 4080)  # 12 MP pixel pitch
        raw = np.zeros(scene.shape[:2], np.uint16).tobytes()
    w, h = meta["width"], meta["height"]
    short_ratio = meta.get("short_ratio", 0.0)
    short_path = folder / f"{name}.short.u16"
    short = short_path.read_bytes() if scene is None and short_ratio > 0 and short_path.exists() else None

    um_per_px = meta.get("frame_mm", 36.0) * 1000.0 / w
    fm = json.loads((ASSETS / "films" / f"{film}.json").read_text())
    cloud_um = fm["cloud_um"]
    cloud_area = max(um_per_px ** 2, 4 * math.pi * cloud_um ** 2)
    grain_sigma = fm["rms_granularity"] / 1000 * math.sqrt(1810.0 / cloud_area) * K_STAT
    img_w = [gtri(k, cloud_um / um_per_px) for k in range(3)]
    noise_w = noise_weights(cloud_um / um_per_px)

    def src(k):
        s = (shaders or {}).get(k) or (ASSETS / "shaders" / f"{k}.comp").read_text(encoding="utf-8")
        if "fp32" in exact:
            s = s.replace("rgba16f", "rgba32f")
        if density and OUT8 in s:   # only the passes that write the final image
            s = s.replace(OUT8, "layout(rgba32f, binding = 0)")
        if density and FIN_STORE in s:
            s = s.replace(FIN_STORE, "imageStore(uOut, p, vec4(d, 1.0));")
        if "halo" in exact and k == "finish":   # the exact halo is uploaded at full res, not on pyramid level 1
            hs = "(fp / 2.0 + MARGIN) / vec2(textureSize(uHalo, 0))"
            assert s.count(hs) == 1
            s = s.replace(hs, "fp / vec2(textureSize(uHalo, 0))")
        return HEADER + s
    prog = {k: ctx.compute_shader(src(k)) for k in ("demosaic", "down", "up", "finish", "develop")}
    if "cristal" in exact:
        prog["crystal"] = ctx.compute_shader(src("crystal"))
        s48 = fm["rms_granularity"] / 1000   # σ(D) through the 48 µm datasheet aperture (area 1810 µm²)
        # Poisson crystals, developed with probability f: var(D over A) = d_max² f / (λ A). Matched to the
        # datasheet at f = 1/2, the point where the statistical grain is calibrated too.
        lam_px = [0.5 * dm ** 2 / (s48 ** 2 * 1810) * um_per_px ** 2 * K_CRYSTAL / max(grain, 0.7) ** 2 for dm in fm["d_max"]]

    def tex(size, comps, dtype, data=None, linear=True):
        t = ctx.texture(size, comps, data, dtype=dtype)
        t.filter = (moderngl.LINEAR, moderngl.LINEAR) if linear else (moderngl.NEAREST, moderngl.NEAREST)
        t.repeat_x = t.repeat_y = False
        return t

    curves = np.array(fm["curves"] + fm["curves0"], np.float32)   # row 0, row 1
    curves4 = np.concatenate([curves, np.ones((len(curves), 1), np.float32)], 1)
    tex_curves = tex((len(curves) // 2, 2), 4, "f2", curves4.astype(np.float16).tobytes())
    n = fm["lut_size"]
    tex_print = ctx.texture3d((n, n, n), 4, (ASSETS / "films" / f"{film}.lut").read_bytes())
    tex_print.filter = (moderngl.LINEAR, moderngl.LINEAR)
    tex_print.repeat_x = tex_print.repeat_y = tex_print.repeat_z = False

    tex_bayer = tex((w, h), 1, "u2", raw, linear=False)
    tex_short = tex((w, h), 1, "u2", short, linear=False) if short else tex((1, 1), 1, "u2", None, linear=False)
    tex_exp = tex((w, h), 4, fdt)
    sizes, lw, lh = [], w, h
    for _ in range(LEVELS):
        lw, lh = max(1, (lw + 1) // 2), max(1, (lh + 1) // 2)
        sizes.append((lw + 2 * MARGIN, lh + 2 * MARGIN))
    pyr = [tex(s, 4, fdt) for s in sizes]
    acc = [tex(s, 4, fdt) for s in sizes]
    tex_halo = acc[0]
    tex_layers = tex((w, h), 4, fdt, linear=False)   # density of each layer (finish.comp)
    tex_out = tex((w, h), 4, "f4" if density else "f1", linear=False)
    sh = meta.get("shading")
    if sh:
        shm = np.array(sh["maps"], np.float32).T.reshape(sh["h"], sh["w"], 4)
        tex_shading = tex((sh["w"], sh["h"]), 4, "f2", shm.astype(np.float16).tobytes())
    else:
        tex_shading = tex((1, 1), 4, "f2", np.ones(4, np.float16).tobytes())

    center = math.log(fm["halo_radius_um"] * min(max(halo_size, 0.5), 2.0) / um_per_px) / math.log(2.0)
    weights = [math.exp(-0.5 * ((i - center) / 0.8) ** 2) for i in range(1, LEVELS + 1)]
    wsum = sum(weights)

    def mat3(rowmajor):   # GLSL wants column-major; Bench.kt passes row-major with transpose=true
        m = np.array(rowmajor, np.float32).reshape(3, 3)
        return tuple(m.T.ravel())

    def setu(p, name, value):
        if name in p:
            p[name].value = value

    def sampler(p, name, unit, t):
        t.use(location=unit)
        setu(p, name, unit)

    def dispatch(p, size):
        p.run((size[0] + 15) // 16, (size[1] + 15) // 16, 1)
        ctx.memory_barrier()

    times, cache = {}, {}

    def timed(label, fn):
        ctx.finish(); t0 = time.perf_counter(); fn(); ctx.finish()
        times.setdefault(label, []).append((time.perf_counter() - t0) * 1000)

    if scene is not None:
        tex_exp.write(np.concatenate([scene, np.zeros(scene.shape[:2] + (1,))], -1).astype(
            np.float16 if fdt == "f2" else np.float32).tobytes())
    for run in range(runs):
        def demosaic():
            if scene is not None:
                return
            p = prog["demosaic"]
            sampler(p, "uBayer", 0, tex_bayer); sampler(p, "uShading", 1, tex_shading); sampler(p, "uShort", 2, tex_short)
            setu(p, "uShortRatio", short_ratio if short else 0.0); setu(p, "uLightBoost", float(meta.get("luces", LIGHTS)))
            setu(p, "uCfa", tuple(meta["cfa"])); setu(p, "uBlack", tuple(meta["black"])); setu(p, "uWhite", float(meta["white"]))
            setu(p, "uCamToScene", mat3(meta["cam_to_scene"])); setu(p, "uGain", float(meta.get("gain", 1.0)) * 2.0 ** ev)
            setu(p, "uClipWhite", tuple(meta.get("clip_white", (1, 1, 1))))
            tex_exp.bind_to_image(0, read=False, write=True)
            dispatch(p, (w, h))

        def halo_pass(source=None):
            p = prog["down"]
            for i in range(LEVELS):
                sampler(p, "uSrc", 0, (source or tex_exp) if i == 0 else pyr[i - 1])
                setu(p, "uSrcMargin", 0.0 if i == 0 else float(MARGIN))
                pyr[i].bind_to_image(0, read=False, write=True)
                dispatch(p, sizes[i])
            p = prog["up"]
            for i in range(LEVELS - 1, -1, -1):
                sampler(p, "uLevel", 0, pyr[i])
                sampler(p, "uCoarse", 1, pyr[i] if i == LEVELS - 1 else acc[i + 1])
                setu(p, "uWeight", weights[i] / wsum)
                setu(p, "uHasCoarse", 0.0 if i == LEVELS - 1 else 1.0)
                acc[i].bind_to_image(0, read=False, write=True)
                dispatch(p, sizes[i])

        def finish():   # layer density per pixel
            p = prog["finish"]
            sampler(p, "uExp", 0, tex_exp); sampler(p, "uHalo", 1, tex_halo)
            sampler(p, "uChroma", 4, pyr[1]); sampler(p, "uChroma2", 5, pyr[3])
            setu(p, "uHaloBack", tuple(fm["halo"]))
            setu(p, "uHaloStrength", float(halo)); setu(p, "uLayerM", mat3(fm["layer_matrix"]))
            setu(p, "uLayerGain", tuple(lab_gain(fm, lab, meta.get("luz_rgb")) * (2.0 ** (0.5 * color), 1.0, 2.0 ** (-0.5 * color))))
            sampler(p, "uCurves", 2, tex_curves); setu(p, "uLogE", (fm["log_e_min"], fm["log_e_max"]))
            setu(p, "uLogE0", (fm["log_e0_min"], fm["log_e0_max"])); setu(p, "uCouplers", tuple(np.array(fm["couplers"]).reshape(3, 3).T.flatten()))
            tex_layers.bind_to_image(0, read=False, write=True)
            dispatch(p, (w, h))

        def film_uniforms(p):   # shared by develop.comp and crystal.comp
            sampler(p, "uE", 0, tex_layers)
            tex_print.use(location=3); setu(p, "uPrint", 3)
            setu(p, "uDMax", tuple(fm["d_max"]))
            setu(p, "uLutMax", float(fm["lut_max"]))

        def develop():
            p = prog["develop"]
            film_uniforms(p)
            setu(p, "uGrain", float(grain)); setu(p, "uGrainSigma", grain_sigma)
            setu(p, "uNoiseW", tuple(noise_w)); setu(p, "uImgW", tuple(img_w))
            setu(p, "uSeed", ((seed_run + run + 1) * -1640531535) & 0xFFFFFFFF)   # same seeds as Bench.kt
            tex_out.bind_to_image(0, read=False, write=True)
            dispatch(p, (w, h))

        timed("demosaic", demosaic); timed("halo (pirámide)", halo_pass)
        if "halo" in exact:
            def exact_halo():
                nonlocal tex_halo
                fl = np.float16 if fdt == "f2" else np.float32
                if "kf" not in cache:   # the pyramid's own kernel, measured once
                    probe = tex((w, h), 4, "f4")
                    def run_pyr():
                        halo_pass(probe)
                        return np.frombuffer(acc[0].read(), fl).reshape(sizes[0][1], sizes[0][0], 4).astype(np.float32)[
                            MARGIN:-MARGIN, MARGIN:-MARGIN]
                    k = np.fft.fftshift(pyramid_kernel(run_pyr, (w, h), probe, lambda t, a: t.write(a.tobytes())))
                    probe.release()
                    halo_pass()   # the probe overwrote the pyramid, which also feeds the chroma: rebuild it
                    cy, cx = h // 2, w // 2
                    k = k[cy - PAD:cy + PAD + 1, cx - PAD:cx + PAD + 1]
                    kp = np.zeros((h + 2 * PAD, w + 2 * PAD)); kp[:k.shape[0], :k.shape[1]] = k
                    cache["kf"] = np.fft.rfft2(np.roll(kp, (-PAD, -PAD), (0, 1)))
                scene = np.frombuffer(tex_exp.read(), fl).reshape(h, w, 4).astype(np.float32)
                # zero padding: no light outside the frame (the camera gate), as down.comp; no wrap-around
                out = [np.fft.irfft2(np.fft.rfft2(np.pad(scene[..., c], PAD)) * cache["kf"],
                                     s=(h + 2 * PAD, w + 2 * PAD))[PAD:-PAD, PAD:-PAD] for c in range(4)]
                tex_halo = tex((w, h), 4, "f4", np.stack(out, -1).astype(np.float32).tobytes())
            timed("halo exacto (FFT, CPU)", exact_halo)
        timed("capas (color + halo + curva)", finish)
        if "cristal" not in exact:
            timed("nubes + grano + copia", develop)
        else:
            def crystal():
                p = prog["crystal"]
                film_uniforms(p)
                setu(p, "uLambda", tuple(lam_px))
                setu(p, "uCloud", cloud_um / um_per_px)
                setu(p, "uSeed", ((seed_run + run + 1) * -1640531535 + 12345) & 0xFFFFFFFF)
                tex_out.bind_to_image(0, read=False, write=True)
                x0, y0, cw_, ch_ = crop or (0, 0, w, h)
                for ty in range(y0 - y0 % TILE, y0 + ch_, TILE):
                    for tx in range(x0 - x0 % TILE, x0 + cw_, TILE):
                        setu(p, "uOffset", (tx, ty))
                        p.run(TILE // 16, TILE // 16, 1)
                        ctx.finish()
                ctx.memory_barrier()
            timed("cristal por cristal", crystal)
    if debug is not None:   # scene-linear exposure and the halo the finish pass saw, for measurements
        fl = np.float16 if fdt == "f2" else np.float32
        debug["scene"] = np.frombuffer(tex_exp.read(), fl).reshape(h, w, 4)[..., :3].astype(np.float32)
        hw, hh = tex_halo.size
        debug["halo"] = np.frombuffer(tex_halo.read(), np.float32 if tex_halo.dtype == "f4" else fl).reshape(
            hh, hw, 4)[..., :3].astype(np.float32)
        if tex_halo is acc[0]:   # the pyramid's level keeps a margin outside the frame
            debug["halo"] = debug["halo"][MARGIN:-MARGIN, MARGIN:-MARGIN]
        debug["layers"] = np.frombuffer(tex_layers.read(), fl).reshape(h, w, 4)[..., :3].astype(np.float32)
    img = np.frombuffer(tex_out.read(), np.float32 if density else np.uint8).reshape(h, w, 4)[..., :3]
    if crop:
        x0, y0, cw_, ch_ = crop
        img = img[y0:y0 + ch_, x0:x0 + cw_]
    med = {k: sorted(v[1:] or v)[len(v[1:] or v) // 2] for k, v in times.items()}
    ctx.release()
    return img, med


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("foto"); ap.add_argument("film"); ap.add_argument("out")
    ap.add_argument("--halo", type=float, default=1.0); ap.add_argument("--grain", type=float, default=1.0)
    ap.add_argument("--runs", type=int, default=3)
    ap.add_argument("--ev", type=float, default=0.0); ap.add_argument("--color", type=float, default=0.0)
    ap.add_argument("--halo-size", type=float, default=1.0)
    ap.add_argument("--lab", default="auto", choices=("auto", "dia", "noche"))
    ap.add_argument("--exacto", default="", help="coma: " + ",".join(EXACT))
    ap.add_argument("--recorte", default="", help="x,y,ancho,alto")
    a = ap.parse_args()
    ex = tuple(x for x in a.exacto.split(",") if x)
    assert all(x in EXACT for x in ex), ex
    crop = tuple(int(v) for v in a.recorte.split(",")) if a.recorte else None
    img, med = render(a.foto, a.film, a.halo, a.grain, a.runs, exact=ex, crop=crop, ev=a.ev, color=a.color,
                      halo_size=a.halo_size, lab=a.lab)
    Image.fromarray(img).save(a.out, quality=92)
    for k, v in med.items():
        print(f"  {k:24s} {v:7.1f} ms")
    print(f"  {'TOTAL GPU':24s} {sum(med.values()):7.1f} ms")
