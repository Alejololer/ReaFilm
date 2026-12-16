"""Is this DNG a real single-shot Bayer RAW, or already merged/processed (HDR, Expert RAW, ProRAW)?

  .venv\\Scripts\\python.exe tools\\dnginfo.py samples\\raw\\*.dng

Evidence, strongest first:
  1. PhotometricInterpretation: 32803 = CFA (Bayer mosaic) vs 34892 = LinearRaw (already demosaiced).
  2. WhiteLevel vs the data: a 10-bit sensor read once tops out at 1023; merged frames are rescaled to 12-16 bits.
  3. Noise: measured noise vs the DNG NoiseProfile (single-frame model var = S*x + O).
     Stacking N frames divides the variance by ~N, so a ratio well below 1 means multi-frame.
  4. Missing histogram codes: digital gain / rescaling leaves gaps between used values.
"""
import glob
import sys

import numpy as np
import rawpy
import tifffile

TAGS = {
    254: "NewSubfileType", 256: "Width", 257: "Height", 258: "BitsPerSample", 259: "Compression",
    262: "Photometric", 271: "Make", 272: "Model", 305: "Software", 33422: "CFAPattern",
    50708: "UniqueCameraModel", 50714: "BlackLevel", 50717: "WhiteLevel", 50730: "BaselineExposure",
    51041: "NoiseProfile", 51008: "OpcodeList1", 51009: "OpcodeList2", 51022: "OpcodeList3",
    50936: "ProfileName", 33434: "ExposureTime", 34855: "ISO", 37386: "FocalLength",
}
PHOTO = {32803: "CFA (mosaico Bayer)", 34892: "LinearRaw (ya demosaiceado)", 2: "RGB", 6: "YCbCr"}


def tags_of(path):
    out = []
    with tifffile.TiffFile(path) as tf:
        exif = {}
        for page in tf.pages:
            t = {TAGS[k.code]: k.value for k in page.tags.values() if k.code in TAGS}
            if "ExifTag" in page.tags:
                exif = page.tags["ExifTag"].value
            out.append(t)
            for sub in getattr(page, "pages", []) or []:
                out.append({TAGS[k.code]: k.value for k in sub.tags.values() if k.code in TAGS})
        return out, exif


def short(v):
    if isinstance(v, bytes) and len(v) > 24:
        return f"<{len(v)} bytes>"
    if isinstance(v, (tuple, list)) and len(v) > 8:
        return f"{tuple(v[:6])}…({len(v)})"
    return v


def noise_check(raw, s_o):
    """Photon-transfer style: variance of the difference between same-colour neighbours, per signal bin."""
    b = raw.raw_image_visible.astype(np.float64)
    pat = raw.raw_pattern
    black = np.array(raw.black_level_per_channel, dtype=np.float64)
    white = float(raw.white_level)
    rows = []
    for y, x in [(0, 0), (0, 1), (1, 0), (1, 1)]:
        ch = b[y::2, x::2] - black[pat[y][x]]
        a, c = ch[:, :-1], ch[:, 1:]                 # horizontal same-colour neighbours (2 px apart)
        m = (a + c) / 2 / (white - black[pat[y][x]])  # normalised signal
        d = (a - c) / (white - black[pat[y][x]])
        flat = np.abs(d) < 0.05                        # skip edges
        rows.append((m[flat], d[flat]))
    m = np.concatenate([r[0] for r in rows]); d = np.concatenate([r[1] for r in rows])
    res = []
    for lo, hi in [(0.02, 0.05), (0.05, 0.1), (0.1, 0.2), (0.2, 0.4), (0.4, 0.7)]:
        sel = (m > lo) & (m < hi)
        if sel.sum() < 5000:
            continue
        # robust variance of the difference (MAD), /2 because it's a difference of two pixels
        mad = np.median(np.abs(d[sel] - np.median(d[sel])))
        var = (1.4826 * mad) ** 2 / 2
        x = float(np.median(m[sel]))
        expected = s_o[0] * x + s_o[1] if s_o else None
        res.append((x, var, expected))
    return res


def main():
    for path in sorted(sum((glob.glob(a) for a in sys.argv[1:]), [])):
        print(f"\n=== {path}")
        pages, exif = tags_of(path)
        noise_profile = None
        for i, t in enumerate(pages):
            ph = t.get("Photometric")
            print(f"  IFD{i}: {t.get('Width')}x{t.get('Height')} bits={short(t.get('BitsPerSample'))} "
                  f"comp={t.get('Compression')} photometric={PHOTO.get(ph, ph)} subfile={t.get('NewSubfileType')}")
            for k in ("Make", "Model", "Software", "UniqueCameraModel", "ProfileName", "BlackLevel", "WhiteLevel",
                      "BaselineExposure", "NoiseProfile", "CFAPattern"):
                if k in t:
                    print(f"        {k}: {short(t[k])}")
            for k in ("OpcodeList1", "OpcodeList2", "OpcodeList3"):
                if k in t:
                    print(f"        {k}: presente ({len(t[k])} bytes)")
            if "NoiseProfile" in t:
                noise_profile = t["NoiseProfile"]
        if exif:
            print(f"  EXIF: exposición={exif.get('ExposureTime')} ISO={exif.get('ISOSpeedRatings') or exif.get('PhotographicSensitivity')}")

        with rawpy.imread(path) as raw:
            img = raw.raw_image_visible
            vals = np.unique(img)
            print(f"  rawpy: ndim={img.ndim} shape={img.shape} patrón={raw.color_desc.decode()} {raw.raw_pattern.tolist()} "
                  f"negro={list(raw.black_level_per_channel)} blanco={raw.white_level}")
            print(f"  datos: min={int(img.min())} max={int(img.max())} valores distintos={vals.size} "
                  f"(de {int(vals.max()) - int(vals.min()) + 1} posibles en el rango)")
            s_o = tuple(noise_profile[:2]) if noise_profile is not None and len(noise_profile) >= 2 else None
            print("  ruido (var medida vs perfil de una toma):")
            for x, var, exp in noise_check(raw, s_o):
                ratio = f"  ratio={var / exp:.2f}" if exp else ""
                print(f"     señal {x:.3f}: var={var:.2e}" + (f"  esperado={exp:.2e}{ratio}" if exp else ""))


if __name__ == "__main__":
    main()
