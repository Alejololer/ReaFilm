"""Blind triangle test: statistical grain vs crystal by crystal, on 100 % crops of real photos.

  py tools/triangulo.py  -> samples/triangulo/index.html (local, no internet)

Each trial shows three crops of the same spot: two from one mode, one from the other, all with different seeds
(the grain pattern itself is no tell). You pick the odd one out. By chance you get 1 in 3 right; with 12 trials,
8 or more right (p ≈ 0.02) means the difference is visible."""
import json, random, uuid
from pathlib import Path
import numpy as np
from PIL import Image
from pcrender import render, ROOT

OUT = ROOT / "samples" / "triangulo"
FOTOS = [("foto_20261216_202450", "vision500t", -90), ("foto_20261216_202440", "vision500t", -90),
         ("foto_20261216_111142", "portra400", -90), ("foto_20261216_202422", "portra400", 0)]
S = 512
TONES = {"sombra": 45, "medio": 120, "luz": 195}


def pick_crops(img):
    """The 512² block (on a 256 grid) whose mean luminance is closest to each tone, avoiding the image border."""
    y = img.mean(2)
    best = {}
    for by in range(256, img.shape[0] - S - 256, 256):
        for bx in range(256, img.shape[1] - S - 256, 256):
            m = y[by:by + S, bx:bx + S].mean()
            for t, target in TONES.items():
                if t not in best or abs(m - target) < best[t][0]:
                    best[t] = (abs(m - target), bx, by)
    return {t: (bx, by) for t, (_, bx, by) in best.items()}


def main():
    rng = random.Random()
    (OUT / "img").mkdir(parents=True, exist_ok=True)
    trials = []
    for name, film, rot in FOTOS:
        base, _ = render(name, film)
        for tone, (bx, by) in pick_crops(base).items():
            crop = (bx, by, S, S)
            odd = rng.choice(["estadístico", "cristal"])
            same = "cristal" if odd == "estadístico" else "estadístico"
            imgs = []
            for k, mode in enumerate([same, same, odd]):
                seed = rng.randrange(1, 10 ** 6)
                ex = ("cristal",) if mode == "cristal" else ()
                im, _ = render(name, film, exact=ex, crop=crop, seed_run=seed)
                f = f"{uuid.uuid4().hex}.png"
                Image.fromarray(im).rotate(rot, expand=True).save(OUT / "img" / f)
                imgs.append((f, mode))
            rng.shuffle(imgs)
            trials.append(dict(foto=name, pelicula=film, tono=tone, imgs=[f for f, _ in imgs],
                               odd=[i for i, (_, m) in enumerate(imgs) if m == odd][0], odd_mode=odd))
            print(name, tone, "listo", flush=True)
    rng.shuffle(trials)
    (OUT / "index.html").write_text(PAGE.replace("__TRIALS__", json.dumps(trials)), encoding="utf-8")
    print(OUT / "index.html")


PAGE = """<!doctype html><meta charset="utf-8"><title>Prueba del triángulo</title>
<style>body{font-family:system-ui;background:#111;color:#eee;margin:16px}
.row{display:flex;gap:8px}.row img{width:calc(33.3% - 6px);image-rendering:pixelated;cursor:pointer;border:3px solid #111}
.row img:hover{border-color:#fc0}button{font-size:16px;padding:6px 14px}</style>
<h2>¿Cuál de las tres es diferente?</h2>
<p id="info"></p><div class="row" id="row"></div>
<p>Al 100 %: mira de cerca el grano. Haz clic en la imagen que creas distinta. Si no ves diferencia, elige al azar.</p>
<div id="end" style="display:none"><h2 id="score"></h2><pre id="det"></pre><button id="save">Guardar resultados (JSON)</button></div>
<script>
const T=__TRIALS__; let i=0; const ans=[];
function show(){ if(i>=T.length) return end();
  document.getElementById('info').textContent=`Prueba ${i+1} de ${T.length}`;
  const r=document.getElementById('row'); r.innerHTML='';
  T[i].imgs.forEach((f,k)=>{const im=document.createElement('img'); im.src='img/'+f; im.onclick=()=>{ans.push(k); i++; show();}; r.appendChild(im);});}
function end(){ document.getElementById('row').innerHTML=''; document.getElementById('info').textContent='';
  const ok=T.map((t,k)=>ans[k]===t.odd); const n=ok.filter(x=>x).length;
  document.getElementById('score').textContent=`Acertaste ${n} de ${T.length} (al azar se esperan ${(T.length/3).toFixed(1)}; 8 o más = se nota)`;
  document.getElementById('det').textContent=T.map((t,k)=>`${ok[k]?'✔':'✘'} ${t.foto} ${t.tono} (distinta: ${t.odd_mode})`).join('\\n');
  document.getElementById('end').style.display='block';
  document.getElementById('save').onclick=()=>{const a=document.createElement('a');
    a.href=URL.createObjectURL(new Blob([JSON.stringify({T,ans},null,1)],{type:'application/json'})); a.download='triangulo.json'; a.click();};}
show();
</script>"""

if __name__ == "__main__":
    main()
