"""DNG -> <name>.u16 (raw Bayer, little-endian) + <name>.json for the phone benchmark.

  py -3.11 tools/dng2bayer.py foto.dng samples/        # real DNG (needs rawpy)
  py -3.11 tools/dng2bayer.py --synthetic samples/     # night scene with neon points, no DNG needed
"""
import json
import sys
from pathlib import Path

import numpy as np

# XYZ (D65) -> linear sRGB/Rec.709
XYZ_TO_SRGB = np.array([[3.2406, -1.5372, -0.4986],
                        [-0.9689, 1.8758, 0.0415],
                        [0.0557, -0.2040, 1.0570]])
CH = {"R": 0, "G": 1, "B": 2}


# Exposure: trust the camera's auto-exposure, like a film camera's meter. In daylight our old mid-grey meter
# (geometric mean -> 0.18) agreed with it at gain ~1.6-2.0; at night it metered the black sky and pushed up to 12x
# (+2.7 EV over the camera: lamps, sky and lit buildings blown, photos unusable). The camera's AE already decides how
# dark a night should look, and when it runs out of shutter/ISO the photo is darker, as film would be.
# ponytail: one constant, the median daylight gain of the Z Flip 7; per-phone calibration if other phones look off.
CAMERA_GAIN = 1.85


def gain_maps(opcodes):
    """DNG OpcodeList2 GainMap (id 9): lens shading gains, one map per CFA position (phone RAW_SENSOR is not
    shading-corrected). Returned for the demosaic shader, which applies them (the app gets the same grid from
    Camera2 LENS_SHADING_MAP). ponytail: assumes the 4 maps share one grid spanning the frame, as Camera2 writes them."""
    import struct
    n, = struct.unpack(">I", opcodes[:4]); off = 4; maps = [None] * 4; grid = None
    for _ in range(n):
        oid, _ver, _flags, size = struct.unpack(">IIII", opcodes[off:off + 16]); p = off + 16; off = p + size
        if oid != 9:
            continue
        top, left, _b, _r, _plane, _planes, rp, cp, mv, mh = struct.unpack(">10I", opcodes[p:p + 40])
        sv, sh, ov, oh = struct.unpack(">4d", opcodes[p + 40:p + 72])
        assert (rp, cp, ov, oh) == (2, 2, 0, 0) and abs(sv * (mv - 1) - 1) < 1e-6 and abs(sh * (mh - 1) - 1) < 1e-6, \
            "GainMap grid not in the Camera2 layout"
        grid = (mh, mv)
        maps[(left & 1) + 2 * (top & 1)] = np.frombuffer(opcodes[p + 76:p + 76 + 4 * mv * mh], ">f4").astype(float).tolist()
    if grid is None or None in maps:
        return None
    print(f"lens shading: mapa {grid[0]}x{grid[1]}, ganancia max {max(max(m) for m in maps):.2f}")
    return dict(w=grid[0], h=grid[1], maps=maps)


CCT = {17: 2856.0, 21: 6504.0, 20: 5503.0, 23: 5003.0, 2: 3200.0, 3: 2856.0, 1: 5500.0, 22: 7504.0}   # DNG LightSource


def color_matrix(t, rat):
    """XYZ -> camera for the scene light, interpolated between ColorMatrix1/2 in 1/CCT as the DNG spec says, with the
    CCT found from AsShotNeutral. The D65 matrix alone turned an orange floor under bulbs pink and greens under warm
    street lights yellow-gold (saturated colours are where the two calibrations differ most)."""
    m1 = rat(t[50721]).reshape(3, 3)
    if 50722 not in t or 50728 not in t:
        return m1, None
    m2 = rat(t[50722]).reshape(3, 3)
    c1, c2 = CCT.get(t.get(50778), 6504.0), CCT.get(t.get(50779), 2856.0)
    neutral = rat(t[50728])
    cct = 5000.0
    for _ in range(20):
        w = np.clip((1 / cct - 1 / c2) / (1 / c1 - 1 / c2), 0, 1)   # weight of matrix 1
        m = w * m1 + (1 - w) * m2
        X, Y, Z = np.linalg.solve(m, neutral)
        x, y = X / (X + Y + Z), Y / (X + Y + Z)
        n = (x - 0.3320) / (0.1858 - y)                              # McCamy
        cct = float(np.clip(449 * n ** 3 + 3525 * n ** 2 + 6823.3 * n + 5520.33, 1500, 15000))
    print(f"luz de la escena ~{cct:.0f} K (peso de la matriz {c1:.0f} K: {w:.2f})")
    return m, cct


def from_dng(path):
    import rawpy
    with rawpy.imread(str(path)) as raw:
        bayer = raw.raw_image_visible.astype(np.uint16).copy()
        assert bayer.ndim == 2, "not a Bayer mosaic (already demosaiced?)"
        desc = raw.color_desc.decode()
        pat = raw.raw_pattern
        cfa = [CH[desc[pat[y][x]]] for (x, y) in [(0, 0), (1, 0), (0, 1), (1, 1)]]
        black = [float(raw.black_level_per_channel[pat[y][x]]) for (x, y) in [(0, 0), (1, 0), (0, 1), (1, 1)]]
        white = float(raw.white_level)
    # LibRaw leaves rgb_xyz_matrix empty for phone DNGs, so read ColorMatrix straight from the tags.
    import tifffile
    with tifffile.TiffFile(str(path)) as tf:
        t = {k.code: k.value for k in tf.pages[0].tags.values()}
    rat = lambda v: np.array(v[0::2], float) / np.array(v[1::2], float)
    cam_from_xyz, cct = color_matrix(t, rat)
    shading = gain_maps(bytes(t[51009])) if 51009 in t else None
    # Camera -> XYZ keeps the scene illuminant (no white balance) -> linear sRGB.
    m = XYZ_TO_SRGB @ np.linalg.inv(cam_from_xyz)
    h, w = bayer.shape
    clip_white = cam_from_xyz @ np.array([0.9505, 1.0, 1.089])  # camera response to D65 white
    meta = dict(width=w, height=h, cfa=cfa, black=black, white=white,
                cam_to_scene=m.flatten().tolist(), gain=CAMERA_GAIN, frame_mm=36.0,
                clip_white=(clip_white / clip_white.max()).tolist(), source=path.name)
    if shading:
        meta["shading"] = shading
    if 50728 in t:  # sanity: the camera's own neutral should land near grey for a daylight scene
        n = m @ rat(t[50728])
        # the light the phone measured, for the lab (Auto): scene RGB at luminance 1. Capture.kt writes the same.
        meta["luz_rgb"] = (n / (n @ [0.2126, 0.7152, 0.0722])).tolist()
        if cct:
            meta["luz_k"] = round(cct)
        print(f"AsShotNeutral -> sRGB lineal {np.round(n / n.max(), 3)} (≈ [1,1,1] con luz de día)")
    return bayer, meta


def synthetic(w=4080, h=3060, seed=1):
    """Dark street with neon points, GRBG 10-bit like the Z Flip 7 main camera."""
    rng = np.random.default_rng(seed)
    yy, xx = np.mgrid[0:h, 0:w].astype(np.float32)
    rgb = np.zeros((h, w, 3), np.float32)
    rgb += (0.004 + 0.01 * (yy / h))[..., None] * np.array([0.6, 0.8, 1.0], np.float32)  # night sky gradient
    rgb[int(h * 0.7):, :] += np.array([0.02, 0.018, 0.015], np.float32)                 # pavement
    neon = [(1.0, 0.1, 0.3), (0.1, 0.6, 1.0), (1.0, 0.8, 0.3), (1.0, 1.0, 1.0)]
    for _ in range(40):
        cx, cy, r = rng.uniform(0, w), rng.uniform(0, h * 0.75), rng.uniform(4, 30)
        col = np.array(neon[rng.integers(len(neon))], np.float32)
        k = 6 * r  # wide enough that even the brightest lights fade to zero (no square edges)
        x0, x1, y0, y1 = int(max(cx - k, 0)), int(min(cx + k, w)), int(max(cy - k, 0)), int(min(cy + k, h))
        d2 = (xx[y0:y1, x0:x1] - cx) ** 2 + (yy[y0:y1, x0:x1] - cy) ** 2
        rgb[y0:y1, x0:x1] += np.exp(-d2 / (2 * r * r))[..., None] * col * rng.uniform(5, 40)
    cfa = [1, 0, 2, 1]  # GRBG
    bayer = np.zeros((h, w), np.float32)
    for i, (x, y) in enumerate([(0, 0), (1, 0), (0, 1), (1, 1)]):
        bayer[y::2, x::2] = rgb[y::2, x::2, cfa[i]]
    bayer = np.clip(bayer * 1023 * 0.6 + rng.normal(0, 1.5, bayer.shape), 0, 1023).astype(np.uint16)
    meta = dict(width=w, height=h, cfa=cfa, black=[0.0] * 4, white=1023.0,
                cam_to_scene=np.eye(3).flatten().tolist(), gain=8.0, frame_mm=36.0, source="synthetic")
    return bayer, meta


def exposure(path):
    """Exposure time x ISO from the DNG's EXIF."""
    import tifffile
    with tifffile.TiffFile(str(path)) as tf:
        t = {k.code: k.value for k in tf.pages[0].tags.values()}
    ex = t.get(34665) or {}  # Camera2's DngCreator puts these in IFD0, other cameras in the EXIF IFD
    et = t.get(33434) or ex["ExposureTime"]
    iso = t.get(34855) or ex["ISOSpeedRatings"]
    iso = iso[0] if isinstance(iso, (tuple, list)) else iso
    return (et[0] / et[1]) * iso


def short_bayer(path):
    import rawpy
    with rawpy.imread(str(path)) as raw:
        return raw.raw_image_visible.astype(np.uint16).copy()


def convert(src, out):
    """DNG (+ its `_short.dng` bracket, if there is one) -> the engine's files in `out`."""
    name = src.stem.lower(); bayer, meta = from_dng(src)
    short = src.with_name(src.stem + "_short.dng")
    if short.exists():  # bracket frame from the app's camera: highlights for the halation
        meta["short_ratio"] = exposure(src) / exposure(short)
        short_bayer(short).astype("<u2").tofile(out / f"{name}.short.u16")
        print(f"bracket: {short.name}, {np.log2(meta['short_ratio']):.1f} EV más corto")
        meta["luces"] = lights(src) or lights_guess(ev100(src), meta["short_ratio"])
    save(name, bayer, meta, out)


def ev100(path):
    import tifffile
    with tifffile.TiffFile(str(path)) as tf:
        f = tf.pages[0].tags.get(33437)
        f = f.value[0] / f.value[1] if f else 1.8
    return float(np.log2(f * f / (exposure(path) / 100)))


def lights_guess(ev, short_ratio):
    """No measurement: a street lamp has about the same luminance in every scene, so it is further past the clip level
    the darker the scene. ponytail: the sun in the frame gets nothing extra by day. Same as Capture.kt."""
    return min(max(5e4 / (2 ** ev * short_ratio), 1.0), 1000.0)


def lights(path):
    """Brightness of the clipped lights, measured by the app's ultra-short frame and kept in the DNG's description."""
    import re, tifffile
    with tifffile.TiffFile(str(path)) as tf:
        d = tf.pages[0].tags.get(270)
    m = re.search(r"luces=([0-9.]+)", str(d.value)) if d else None
    return min(max(float(m[1]), 1.0), 1e5) if m else None


def save(name, bayer, meta, out):
    bayer.astype("<u2").tofile(out / f"{name}.u16")
    (out / f"{name}.json").write_text(json.dumps(meta, indent=1))
    print(f"{name}: {meta['width']}x{meta['height']} cfa={meta['cfa']} white={meta['white']} gain={meta['gain']:.2f}")


def main():
    args = sys.argv[1:]; out = Path(args[1]); out.mkdir(parents=True, exist_ok=True)
    if args[0] == "--synthetic":
        save("synthetic", *synthetic(), out)
    else:
        convert(Path(args[0]), out)


if __name__ == "__main__":
    main()
