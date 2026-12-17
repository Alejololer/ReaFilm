"""Phase 2b blind vote page, local only (the photos never leave this PC).

    votar.py samples/prueba2b      # reads <escena>__<pelicula>__sim.jpg / __filtro.jpg and escenas.json
                                   # writes samples/prueba2b/web/index.html: open it in a browser

escenas.json: {"<escena>": "dia" | "noche", ...}. Left/right and order are shuffled; votes stay in the browser
(localStorage) and the end screen shows the tally per category plus a button to save them as JSON.
"""
import json, random, sys, uuid
from pathlib import Path
from PIL import Image

root = Path(sys.argv[1]); web = root / "web"; web.mkdir(exist_ok=True)
cats = json.loads((root / "escenas.json").read_text(encoding="utf-8"))
pairs = []
for sim in sorted(root.glob("*__sim.jpg")):
    key = sim.name[:-len("__sim.jpg")]; escena, film = key.split("__")
    p = dict(id=key, cat=cats[escena], film=film)
    for kind in ("sim", "filtro"):   # random file names: "open image" must not tell which is which
        p[kind] = uuid.uuid4().hex[:10] + ".jpg"
        im = Image.open(root / f"{key}__{kind}.jpg"); im.thumbnail((2400, 2400))
        im.save(web / p[kind], quality=92)
    pairs.append(p)
random.seed(); random.shuffle(pairs)
for p in pairs: p["simLeft"] = random.random() < 0.5

html = """<!doctype html><meta charset=utf-8><title>ReaFilm 2b</title>
<style>body{background:#111;color:#ddd;font:16px system-ui;margin:0}#imgs{display:flex;gap:6px}
#imgs img{width:calc(50% - 3px);cursor:zoom-in}#imgs.z img{width:auto;max-width:none;height:95vh;cursor:zoom-out}
#q{padding:10px;text-align:center}button{font-size:16px;margin:4px;padding:8px 16px}</style>
<div id=q></div><div id=imgs></div>
<script>
const P=__PAIRS__, KEY='reafilm2b';
let S;try{S=window.localStorage;S.getItem(KEY)}catch(e){S={getItem:()=>null,setItem(){},removeItem(){}}}  // some viewers block storage
let V=JSON.parse(S.getItem(KEY)||'{}');
const qs=[['film','¿Cuál se parece más a una foto de película?'],['like','¿Cuál te gusta más?']];
function next(){const i=P.findIndex(p=>!V[p.id]||Object.keys(V[p.id]).length<2);return i}
function show(){const i=next(),q=document.getElementById('q'),im=document.getElementById('imgs');
 if(i<0){return done()}const p=P[i],v=V[p.id]||{},k=qs.find(x=>!(x[0] in v));
 const L=p.simLeft?'sim':'filtro',R=p.simLeft?'filtro':'sim';
 im.innerHTML=`<img src="${p[L]}"><img src="${p[R]}">`;
 im.onclick=()=>im.classList.toggle('z');
 q.innerHTML=`${i+1} / ${P.length} &nbsp; ${k[1]}<br><button onclick="vote('${p.id}','${k[0]}','${L}')">Izquierda</button><button onclick="vote('${p.id}','${k[0]}','${R}')">Derecha</button> <small>(clic en la foto: zoom)</small>`}
function vote(id,k,w){V[id]=V[id]||{};V[id][k]=w;S.setItem(KEY,JSON.stringify(V));show()}
function done(){const t={};for(const p of P){for(const[k]of qs){const c=t[p.cat+' / '+k]=t[p.cat+' / '+k]||[0,0];c[0]+=V[p.id][k]=='sim';c[1]++}}
 document.getElementById('imgs').innerHTML='';
 document.getElementById('q').innerHTML='<h3>Simulación gana:</h3>'+Object.entries(t).map(([k,[a,n]])=>`${k}: ${a}/${n} (${Math.round(100*a/n)} %)`).join('<br>')+
 '<br><br><button onclick="save()">Guardar votos (JSON)</button> <button onclick="if(confirm(\\'¿Borrar votos?\\')){S.removeItem(KEY);V={};show()}">Empezar de nuevo</button>'}
function save(){const a=document.createElement('a');a.href=URL.createObjectURL(new Blob([JSON.stringify({pairs:P,votes:V},null,1)]));a.download='votos_2b.json';a.click()}
show();
</script>"""
(web / "index.html").write_text(html.replace("__PAIRS__", json.dumps(pairs)), encoding="utf-8")
print(web / "index.html", len(pairs), "pares")
