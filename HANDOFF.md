# Handoff — ReaFilm (17-12-2026)

Para retomar en otro dispositivo sin acordarse de todo. Detalle de cada cambio de imagen: [CAMBIOS.md](CAMBIOS.md). Plan completo y fases: [PLAN.md](PLAN.md).

## Qué es

App Android (APK para amigos, iOS por sideload al final) que simula película de verdad a partir del RAW: grano por nubes de tinte, halo, curvas y copia sacadas de datos de Kodak (perfiles de spektrafilm, CC BY-SA 4.0). Presets sencillos y surrealistas, interfaz de cámara antigua. Enlace opcional con la PC (Wi-Fi + QR, o USB con `adb reverse`) para renderizar más rápido, en lote y en modo Extra Pro.

## Reglas que siguen en pie

- **Cada cambio de imagen:** fila en CAMBIOS.md + commit propio + push, antes del siguiente cambio.
- Un atajo solo entra si no se ve. Se compara contra el render exacto en la PC.
- Las fotos del usuario (`samples/`, `*.dng`) nunca se suben: están en `.gitignore`.
- La keystore y sus contraseñas nunca van al repo.

## Hecho

- **Fase 1, base:** ADB y Android Studio instalados. Cámara propia en la app: RAW Bayer real (Camera2 `RAW_SENSOR`), un disparo normal + uno 4 pasos más oscuro (`_short.dng`) + el JPEG del teléfono. El modo Pro de Samsung no sirve (DNG ya procesado).
- **Fase 2, motor (GLSL compartido teléfono/PC):**
  - demosaic MHC + fusión HDR con el disparo corto + corrección de sombreado del lente;
  - matriz de color según la temperatura de la luz; sin recorte de negativos;
  - limpieza de croma a 1/4 y 1/16;
  - matriz de capas ajustada con reflectancias reales;
  - halo con rodilla 2× (fuerza ×7, radio 250 µm en 500T);
  - grano por nube de tinte calibrado con la granularidad de Kodak;
  - tabla 3D para la copia (ΔE medio ≤ 0,18, máx 0,85).
  - **8 películas:** Portra 400, Vision3 500T, Gold 200, Tungsteno 800, Púrpura, Redscale, ByN filtro rojo, Fénix 200 y Azul imposible (horneadas con `tools/bakefilm.py`).
  - **Tiempo:** ~45–55 ms de GPU por foto de 12,5 MP en el Z Flip 7; 8–16 ms en la RTX 5060 Ti.
- **Fase 2b cerrada:** contra un buen filtro, la simulación ganó 24/24 en "parece película". Veredicto: la física (halo, grano, luces) es la ventaja frente a los filtros.
- **Benchmark exacto en la PC** (`tools/pcrender.py`, el mismo motor vía moderngl, `--exacto fp32,halo,cristal`):
  - fp32 contra fp16: invisible (0,11).
  - Copia exacta contra tabla: invisible.
  - **Cristal por cristal** (`crystal.comp`): funciona, ~7 s por foto en la PC. Sirvió para corregir el grano estadístico (varianza ∝ f, tamaño de nube, nitidez por las nubes).
  - **Prueba del triángulo** estadístico contra cristal: 9/12, estadísticamente visible. Según el usuario, la diferencia es mínima y costó mucho encontrarla; cristal queda para los muy exigentes.
  - **Halo:** la pirámide nueva (binomial + B-spline, alineada a píxel) ya no depende de la posición de la luz. Contra la FFT exacta queda máx ≤ 0,4 en 2 fotos, 10 en 202440 y 36 en 202450.

## App beta (17-12-2026, versión para salir a tomar fotos)

- **Cámara:** visor con marco, botón de película arriba (nombre y descripción de cada una), disparador rojo y botón GALERÍA.
- **Revelado en el teléfono al disparar:** la app arma sola la entrada del motor desde Camera2 (`Capture.meta()`, el equivalente de `dng2bayer.py`: matriz de color según la luz, sombreado del lente, negro/blanco, disparo corto) y revela con la película elegida.
- **Galería:** el JPEG va a la galería del teléfono, en `Pictures/ReaFilm` (sobrevive si se desinstala la app). La galería de la app muestra esas fotos con botón COMPARTIR.
- **Orientación:** se toma del sensor de orientación al disparar, así que las fotos horizontales ya salen derechas.
- **Modo CRISTAL β** (Extra Pro): cristal por cristal en el teléfono, ~60 s por foto. Avisa antes de activarse. Coincide con la PC (|d| 0,38 en bloques 8×8).
- Los RAW (`.dng` y `_short.dng`) se siguen guardando en la carpeta interna para la PC; las copias de trabajo `.u16` se borran.
- **Verificado con 23 fotos reales** (17-12, interiores con gente y exteriores, las 8 películas, 3 en cristal): todas se revelaron en el teléfono. El JSON que arma el teléfono es idéntico al de `dng2bayer.py` (matriz, sombreado, negro/blanco, disparo corto). Modo rápido: ~0,12 s de GPU + 0,22 s de JPEG.

## Por hacer (en orden)

1. ~~Zona de 36 niveles del halo en 202450~~ **Resuelto (17-12):** era el borde del cuadro. Fuera del cuadro ahora no hay luz y la pirámide guarda márgenes. Atajo contra exacto ≤ 2,2 niveles (bloques 8×8) en las 4 fotos; teléfono contra PC 0,24 de media.
2. ~~Probar la pirámide nueva en el teléfono~~ Hecho: halo ~10 ms.
3. ~~Grano estadístico contra cristal~~ **resuelto (17-12, commits `453f2b9`, `f2585a3` y `128395c`):** las nubes difuminan la densidad después de la curva, el grano tiene su propio filtro con el espectro del cristal, y el revelado va en dos pasadas (`finish.comp` → exposición por capa, `develop.comp` → curva, nubes, grano y copia), así cada vecino usa su propio color y halo. Los 12 recortes de prueba coinciden: media ≤ 0,38 niveles, espectro ±3 %, grano fino ±1 %. El recorte `max(d+n,0)` no influía. **Queda:**
   - ~~Teléfono~~ **verificado (17-12):** shaders compilan, pesos idénticos a la PC, paridad sin grano 0,45 de media (máx. 2,55 en 8×8), modo cristal 72 s y medias iguales a la PC. Además dos atajos sin efecto visible (`bf45f4f` curva una vez por píxel, `485b961` un hash por píxel) dejan el total de GPU en 55 ms (antes de la serie ~47). El APK nuevo ya está instalado. `bench.ps1 -Crystal` corre el modo cristal.
   - ~~Prueba del triángulo de nuevo~~ **hecha (17-12): 6 de 12, p≈0,18, ya no se distingue** (antes 9 de 12).
4. Medir cristal por cristal en el teléfono (por mosaicos, sin que salte el watchdog) e integrarlo como Extra Pro con su aviso de tiempo y batería.
5. ~~Comparar contra spektrafilm~~: hecho. El neón verde quemado sale amarillo también en spektrafilm (es la película). El árbol amarillo bajo LED era un error de la matriz de capas: corregido con una base espectral no negativa (ver CAMBIOS.md). spektrafilm queda instalado como referencia fuera del repo: `C:\Users\acarl\Documents\spektrafilm-ref` con su entorno `.venv-spektra` (Python 3.11, solo el motor); se usa con `PYTHONPATH=src`. Es GPL-3.0: no copiar su código ni datos a este repo.
6. ~~Exposición de noche~~: resuelto sin cambios. Con los JSON reconvertidos ya sale igual o más oscura que CineStill real (ver CAMBIOS.md). Si una foto vieja sale muy clara, reconvertirla con `dng2bayer.py`.
7. **Fase 3, interfaz:** cámara antigua con visor y contador de rollo, selector de rollos con ficha y ejemplo, presets propios con ajuste en vivo, orientación con el sensor (las fotos horizontales salen giradas).
8. **Fase 4, enlace con la PC:** ejecutable distribuible que detecta el teléfono (`adb reverse`) o se empareja por QR en Wi-Fi; manda RAW + receta JSON; lotes.
9. Fase 5 (compartir: pruebas en 2–3 teléfonos de amigos, firma, GitHub Releases), Fase 6 (Extra Pro completo) y Fase 7 (iOS: Metal, Kotlin Multiplatform, AltStore).

## Cómo retomar

- **Repo:** https://github.com/Alejololer/ReaFilm. Las fotos de prueba **no** están en el repo: copia `samples/` desde la PC original o tráelas del celular.
- **Fotos en el celular:** todas las tomadas con la app (incluida `foto_20261216_202450`: los dos RAW `.dng` y `_short.dng`, el JPEG del teléfono, los `.u16`/`.json` ya convertidos y el último render) están en la carpeta interna de la app, `/sdcard/Android/data/dev.reafilm/files`. No salen en la galería y **Android las borra si se desinstala la app**. Para traerlas a otra PC por USB:
  ```powershell
  adb pull /sdcard/Android/data/dev.reafilm/files samples\phone
  ```
- **Python:** `.venv` con numpy, rawpy, tifffile, Pillow y moderngl 5.13. Los scripts de `tools/` se corren desde `tools/` (`cd tools; ..\.venv\Scripts\python.exe pcrender.py ...`).
- **Teléfono:** depuración USB activa; `tools/bench.ps1` compila, instala, mide y trae el JPEG.
- **Herramientas útiles:**
  - `tools/halovar.py`: variación del halo según la posición.
  - `tools/cuna.py`: cuña de grises, grano por exposición.
  - `tools/triangulo.py`: prueba a ciegas.
  - `tools/filtro.py` y `tools/votar.py`: prueba contra el filtro.
  - `tools/dnginfo.py` y `tools/dng2bayer.py`: inspeccionar y convertir RAW.

## Fase 3 (en curso, 17-12-2026)

Decisión del usuario: ajustes en vivo **en los dos lugares, con avisos**: en el visor (aproximado) y sobre la foto ya tomada (exacto).

**Hecho (commit e1b3976):** los 5 controles ya están en el motor como `Recipe` (`Bench.kt`) y en `pcrender.py` con las mismas claves (`film, ev, color, halo, halo_size, grain`): la receta que enviará el enlace con la PC. Con todo por defecto la imagen es idéntica bit a bit a la anterior; con controles movidos, teléfono contra PC 0,57 de media. `bench.ps1` acepta `-Ev -Color -HaloSize`.

**Por hacer, en orden:**
1. **Ajuste exacto sobre la foto tomada:** dejar de borrar los `.u16` en el disparador (`MainActivity.kt`, tras `Bench.run`), conservar solo las últimas 5 fotos (~50 MB cada una) y escribir `foto_X.recipe.json` (receta + rotación). Pantalla AJUSTAR desde la foto: 5 deslizadores, re-revelar al soltar en un hilo único (el último pedido gana, siempre modo rápido, semilla fija), `publish=false` mientras se ajusta y GUARDAR publica una sola vez. El nombre de la foto sale del DISPLAY_NAME `ReaFilm_<fecha_hora>_...`. Aviso: solo las últimas 5 fotos se pueden ajustar.
2. **Visor aproximado:** GLSurfaceView + textura OES con el camino de color de `tools/filtro.py` (linealizar → ganancia → matriz de capas → curva → LUT de copia). Calibrar la ganancia fija con los pares JPEG+RAW de `samples/raw` y dar el error en el aviso. Solo exposición y color se ven en vivo; halo y grano solo en la foto. Ojo con la matriz de transformación del SurfaceTexture y con cambiar la superficie de salida en `Capture.open`.
3. **Presets:** algunos de fábrica (p. ej. "Tungsteno 800 · Noche neón" = halo 1,3, grano 1,1) y "Mis presets" (receta + nombre en prefs).
4. **Contador de rollo** decorativo (n/36, mantener pulsado para rebobinar, sin bloquear).
5. Compilar, instalar y probar en el teléfono; CAMBIOS.md si algo cambia la imagen; HANDOFF y push.
