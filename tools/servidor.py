"""ReaFilm en la PC: revela las fotos del teléfono con la GPU de la PC (mismos shaders, tools/pcrender.py).

  py tools/servidor.py              Wi-Fi (QR) y, si hay un teléfono con depuración USB, también por cable
  py tools/servidor.py --usb        solo por cable: no escucha en la red
  py tools/servidor.py --prueba F   se prueba solo con samples/raw/F.dng

One request = one photo, nothing is kept: POST /render, body = DNG + short-exposure DNG, headers X-Token, X-Receta
(the app's Recipe as JSON, plus rotation and exacto) and X-Corta (bytes of the second DNG). Answers the JPEG.
The batch is the phone sending one after another. Single-threaded on purpose: one OpenGL context, one queue.
ponytail: plain HTTP with a token, for a home network; put it behind Tailscale or TLS before using it anywhere else."""
import argparse, contextlib, hmac, io, json, os, secrets, socket, subprocess, sys, tempfile, time, webbrowser
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

import dng2bayer
import pcrender
import qr
from PIL import Image

PORT = 8765
MAX = 200_000_000   # bytes per request (two 12 MP DNGs are ~50 MB)
CONF = Path.home() / ".reafilm.json"   # keeps the token, so the phone stays paired
FILMS = {p.stem for p in (pcrender.ASSETS / "films").glob("*.json")}
PAGE = """<!doctype html><meta charset=utf-8><meta name=viewport content="width=device-width"><title>ReaFilm</title>
<body style="font:18px monospace;background:#1c1814;color:#ece0c4;text-align:center;padding:3em 1em">
<h1>ReaFilm · PC</h1><p id=t></p><a id=a style="display:inline-block;padding:1em 2em;background:#be3c28;color:#fff;text-decoration:none;border-radius:10px">CONECTAR LA APP</a>
<script>const k=location.hash.slice(1);t.textContent=k?"Toca para conectar ReaFilm con "+location.host:"Falta el código: escanea otra vez el QR.";
a.href="intent://pc?h="+location.host+"&t="+encodeURIComponent(k)+"#Intent;scheme=reafilm;package=dev.reafilm;end"</script>"""


def clean(o):
    """The recipe comes from the network: known film, finite numbers inside the app's own ranges."""
    if o.get("film") not in FILMS:
        raise ValueError("película desconocida")
    def num(k, lo, hi, d):
        v = float(o.get(k, d))
        if v != v:
            raise ValueError(k)
        return min(max(v, lo), hi)
    return dict(film=o["film"], ev=num("ev", -4, 4, 0), color=num("color", -1, 1, 0), halo=num("halo", 0, 2, 1),
                halo_size=num("halo_size", 0.5, 2, 1), grain=num("grain", 0, 2, 1),
                lab=o["lab"] if o.get("lab") in ("auto", "dia", "noche") else "auto"), int(o.get("rotation", 0)) // 90 * 90 % 360


def develop(dng, corta, receta, exacto):
    args, rot = clean(receta)
    with tempfile.TemporaryDirectory(prefix="reafilm_") as d:
        d = Path(d)
        (d / "foto.dng").write_bytes(dng)
        if corta:
            (d / "foto_short.dng").write_bytes(corta)
        with contextlib.redirect_stdout(io.StringIO()):
            dng2bayer.convert(d / "foto.dng", d)
        img, _ = pcrender.render("foto", exact=pcrender.EXACT if exacto else (), folder=d, **args)
    im = Image.fromarray(img)
    if rot:   # clockwise, as Android's postRotate
        im = im.transpose({90: Image.Transpose.ROTATE_270, 180: Image.Transpose.ROTATE_180, 270: Image.Transpose.ROTATE_90}[rot])
    out = io.BytesIO()
    im.save(out, "JPEG", quality=95, subsampling=0)
    return out.getvalue()


class Handler(BaseHTTPRequestHandler):
    timeout = 4   # browsers open spare connections and say nothing: they must not block the queue
    token = ""

    def answer(self, code, body, kind="text/plain; charset=utf-8"):
        body = body.encode() if isinstance(body, str) else body
        self.send_response(code)
        self.send_header("Content-Type", kind); self.send_header("Content-Length", str(len(body)))
        self.end_headers(); self.wfile.write(body)

    def allowed(self):
        if hmac.compare_digest(self.headers.get("X-Token", "").encode(), self.token.encode()):
            return True
        self.close_connection = True
        self.answer(401, "código incorrecto: vuelve a escanear el QR"); return False

    def do_GET(self):
        if self.path == "/":
            self.answer(200, PAGE, "text/html; charset=utf-8")
        elif self.path == "/ping":
            if self.allowed():
                self.answer(200, socket.gethostname())
        else:
            self.answer(404, "no existe")

    def do_POST(self):
        if not self.allowed():
            return
        t0 = time.perf_counter()
        try:
            n, short = int(self.headers["Content-Length"]), int(self.headers.get("X-Corta", 0))
            if self.path != "/render" or not 0 <= short < n <= MAX:
                raise ValueError("petición no válida")
            receta = json.loads(self.headers["X-Receta"])
            self.connection.settimeout(60)   # a photo over slow Wi-Fi
            body = self.rfile.read(n)
            if len(body) != n:
                raise ValueError("la foto llegó incompleta")
            exacto = receta.get("exacto") is True
            jpg = develop(body[:n - short], body[n - short:], receta, exacto)
        except Exception as e:   # one bad photo must not stop the batch
            self.close_connection = True
            print(f"  error: {type(e).__name__}: {e}", flush=True)
            return self.answer(500, f"{type(e).__name__}: {e}")
        self.answer(200, jpg, "image/jpeg")
        print(f"  {time.strftime('%H:%M:%S')}  {receta['film']}{' · Extra Pro' if exacto else ''}  {time.perf_counter() - t0:.1f} s", flush=True)

    def log_message(self, *a):
        pass


def token():
    try:
        return json.loads(CONF.read_text())["token"]
    except (OSError, ValueError, KeyError):
        t = secrets.token_urlsafe(16)
        CONF.write_text(json.dumps({"token": t}))
        return t


def lan_ip():
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
        s.connect(("192.0.2.1", 9))   # sends nothing: only asks which interface would be used
        return s.getsockname()[0]


def usb(port, tok):
    """Cable: the phone reaches this server at its own 127.0.0.1, and the app opens asking to pair."""
    adb = Path(os.environ.get("LOCALAPPDATA", "")) / "Android/Sdk/platform-tools/adb.exe"
    adb = str(adb) if adb.exists() else "adb"
    try:
        out = subprocess.run([adb, "devices"], capture_output=True, text=True, timeout=20).stdout
        for dev in [l.split("\t")[0] for l in out.splitlines()[1:] if l.endswith("\tdevice")]:
            subprocess.run([adb, "-s", dev, "reverse", f"tcp:{port}", f"tcp:{port}"], check=True, capture_output=True, timeout=20)
            subprocess.run([adb, "-s", dev, "shell", f"am start -a android.intent.action.VIEW -d 'reafilm://pc?h=127.0.0.1:{port}&t={tok}' dev.reafilm"],
                           check=True, capture_output=True, timeout=20)
            print("Teléfono por USB: acepta la conexión en la app.")
    except (OSError, subprocess.SubprocessError):
        pass   # no adb or no phone: Wi-Fi is the main way


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--usb", action="store_true"); ap.add_argument("--port", type=int, default=PORT); ap.add_argument("--prueba")
    a = ap.parse_args()
    if a.prueba:
        src = pcrender.ROOT / "samples/raw" / f"{a.prueba}.dng"
        corta = src.with_name(src.stem + "_short.dng")
        jpg = develop(src.read_bytes(), corta.read_bytes() if corta.exists() else b"", {"film": "portra400", "rotation": 90}, False)
        assert Image.open(io.BytesIO(jpg)).size == (3060, 4080); print("ok", len(jpg)); return
    Handler.token = token()
    srv = HTTPServer(("127.0.0.1" if a.usb else "0.0.0.0", a.port), Handler)
    print("ReaFilm en la PC. Deja esta ventana abierta; Ctrl+C para cerrar.")
    if not a.usb:
        ip = lan_ip(); url = f"http://{ip}:{a.port}/#{Handler.token}"
        page = Path(tempfile.gettempdir()) / "reafilm_qr.html"
        page.write_text(f'<!doctype html><meta charset=utf-8><title>ReaFilm · conectar</title><body style="font:20px monospace;background:#1c1814;'
                        f'color:#ece0c4;text-align:center;padding:2em"><h1>ReaFilm · PC</h1><p>Con el teléfono en el mismo Wi-Fi, escanea este código '
                        f'con la cámara normal y toca CONECTAR LA APP.</p>{qr.svg(url)}<p>{ip}:{a.port}</p>'
                        f'<p style="opacity:.6">No compartas este código: quien lo tenga puede usar tu PC para revelar.</p>', encoding="utf-8")
        webbrowser.open(page.as_uri())
        print(f"Wi-Fi: {ip}:{a.port} (el QR se abrió en el navegador). Si Windows pregunta, permite la red privada.")
    usb(a.port, Handler.token)
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8")
    main()
