# Handoff — ReaFilm (17-12-2026)

Para retomar en otro dispositivo sin acordarse de todo. Detalle de cada cambio de imagen: [CAMBIOS.md](CAMBIOS.md). Plan completo y fases: [PLAN.md](PLAN.md).

## Estado al 21-12-2026, noche (lo más reciente; manda sobre lo de abajo)

**22-12, publicado como [0.4.1](https://github.com/Alejololer/ReaFilm/releases/tag/v0.4.1)** (el teléfono tiene el mismo código, con número 0.4):
- **Teléfono cerrado:** la imagen llena la pantalla, se dispara tocándola, y los controles van pequeños encima. Samsung recorta la app por encima de los lentes hasta que se toca su botón ⤢; ni el modo de la ventana ni el del tema lo evitan. Falta ver la pantalla completa tras tocar ⤢.
- **Corregido, y presente en la 0.4:** al abrir con el teléfono cerrado, Android puede crear la actividad dos veces y la vieja le quitaba la cámara a la nueva (visor negro). Ahora `camWork` es único para toda la app. 8 de 8 aperturas con foto.

**22-12: interfaz rehecha, publicada como 0.4:**
- Un solo concepto: **Presets | Personalizado**, desde la barra "Cambiar". Ya no hay rollos, contador de 36 ni palanca. Se quitaron 7 variantes de fábrica (Noche neón, Cálido…).
- "Tipo de luz" (antes laboratorio) está en Ajustes; si no es automática, la cámara lo avisa.
- "Mezclar dos fotos" (antes "pasar la foto a mano") se activa a propósito, deja una sola foto y se apaga sola. La clave vieja `manualWind` se ignora. Si la app se cierra a mitad, la primera foto se revela sola.
- Texto sin jerga: el dueño no es fotógrafo; cada término se cambia o se explica.
- Confirmado en el teléfono cerrado de verdad: controles, volver, palma derecha. Falta: palma de lado, permiso de cámara denegado y revelado en la PC con esta interfaz.
- Al publicar: subir `versionCode`/`versionName`, firmar con la misma clave y rehacer el Release.

**App 0.3, probada en el Z Flip 7:** halo físico, laboratorio fiel, acopladores entre capas, ejemplos rehechos. Funciones nuevas (`Flip.kt`, `MainActivity.kt`): pantalla externa con visor, cuenta atrás y foto; modo mesa y visor de cintura; pasar la foto con la palanca o la bisagra; doble exposición si no la pasas (solo en el teléfono, no en la PC); temporizador; volumen como disparador; RAW a Descargas; diseño para el teléfono cerrado (visor en espejo, tocar = disparar).

**Pendientes y publicación:**
1. Lámpara dentro del cuadro: la medición **funciona pero se queda corta**. En 193430 dio `"luces_medidas": true` con valor 1: la señal del tercer disparo quedó bajo el umbral de ruido (12 niveles) y el valor real está entre 1 y 12×. Idea: con píxeles recortados y suma 0, devolver un valor intermedio en vez de 1 (`lights()` y `dng2bayer.py`; cambio de imagen, con su fila).
2. ~~Selfie con el teléfono cerrado~~ **confirmado con fotos reales (21-12):** color correcto y derecho, también de lado. ~~FUERA a medio doblar~~: usada por el usuario sin fallos en el registro.
3. **Falta probar con una mano:** palma de lado (`Palm.kt`). El usuario vio que no la reconocía; ahora prueba la imagen girada y mide los dedos en 3D, no solo el gesto del modelo. Si aún falla, `adb logcat -s ReaFilm` dice si vio "sin mano", "mano, no abierta" o "palma abierta, giro N".
   - **Cola (`Cola.kt`):** disparar solo captura (~0,4 s); guardar y revelar van detrás, en orden, y lo pendiente (`"pendiente"` en el `.recipe.json`) se retoma al abrir. Una foto cuya captura aún no llegó al disco se pierde si se fuerza el cierre.
   - La foto ya no aparece sola al disparar: miniatura con contador y galería por días; visor con deslizar, Antes, Ajustar, Compartir y Borrar.
   - La telemetría de MediaPipe está excluida (`sinTelemetria/`); si se actualiza la biblioteca, revisar otra vez permisos y servicios del APK.
4. ~~Publicar~~ **hecho (21-12):** [Release v0.3](https://github.com/Alejololer/ReaFilm/releases/tag/v0.3) con el APK (SHA-256 `e0fef40b…`), y el caso de estudio en https://alejololer.is-a.dev/reafilm y `/es/reafilm` (Vercel despliega solo desde `main`). Próxima versión: subir `versionCode`/`versionName` y firmar con la misma clave de esta PC, o Android no dejará actualizar encima.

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

**Hecho y probado en el teléfono (21-12-2026):**
- Interfaz rehecha con medidas en dp y sin quedar debajo de las barras del sistema. Cámara: rollo cargado a la izquierda (abre Rollos), contador "RESTAN" estilo LCD, ⚙ Ajustes; visor 3:4 con líneas de encuadre y la película en vivo (`FilmPreview.kt`, aproximado: exposición y color, ±⅓ de paso); abajo última foto (abre la galería), disparador y palanca de avance animada.
- Rollos: hoja sobre la cámara con fichas (color de caja, nombre, descripción, estrellas Día/Noche), la cargada primero y con los 5 controles debajo; PRESETS (5 de fábrica + "Mis presets" con nombre).
- Ajustes: modo Rápido / Cristal β, rebobinar el rollo, borrar mis presets, Acerca de con el logo y el crédito de spektrafilm (CC BY-SA 4.0).
- Galería: mantener pulsada la foto muestra el "antes" (JPEG del teléfono); AJUSTAR (últimas 5 fotos) re-revela exacto desde el RAW al soltar; GUARDAR crea una foto nueva. Probado: disparo (1,1 s), ajuste, guardado.
- Logo: `logo.svg` (tu lambda con doble anillo como lente de una cámara; disparador inclinado como el brazo de la lambda). Ícono adaptable en `res/`. Hecho con un script en el scratchpad; si se cambia, editar `logo.svg` y las rutas iguales en `res/drawable/ic_logo.xml` e `ic_launcher_fg.xml`.
- Teléfono: `adb shell svc power stayon usb` deja la pantalla encendida mientras esté conectado; para quitarlo: `adb shell svc power stayon false`. La app además mantiene la pantalla encendida mientras está abierta.
- Capturas de pantalla: el Flip tiene dos pantallas, usar `screencap -d 4633128672291735937`, y solo con la app al frente y sin bloqueo (el fondo de pantalla es personal).

**Por hacer:**
1. ~~Fichas con foto de ejemplo~~ **hecho (21-12):** el usuario autorizó usar sus fotos de calle sin personas ni vidrio. Cada ficha muestra la misma escena de día (`foto_20261217_140725`) y de noche (`foto_20261216_202450`) revelada con esa película (`assets/ejemplos/<id>_dia|noche.jpg`, 360×480, 563 KB en total, hechas con `pcrender.py`). **Fase 3 cerrada.**
2. **Comparación contra película real** en [COMPARACION.md](COMPARACION.md) (21-12): medida contra spektrafilm y contra fotos publicadas de Portra 400 y CineStill 800T. Hallazgos por revisar: de día ~25–30 % menos saturados que spektrafilm; Tungsteno 800 con grises de noche más verdes que las referencias; negros de Retrato 400 más lavados que los escaneos. Falta bajar referencias de Gold 200, Phoenix 200, LomoChrome Purple, Redscale XR y B/N + filtro rojo (pedir permiso), la prueba a ciegas y el veredicto de Alejo. **Par real RAW + CineStill (EPFL, local en `samples/pares/`):** el halo de Tungsteno 800/Fénix 200 con sol es demasiado fuerte (bandas naranjas en todo borde iluminado; la película real no las tiene). Ningún umbral ni fuerza lo separa del halo de las farolas: hace falta recuperar la energía de las luces recortadas (ver COMPARACION.md 2b).
3. ~~Fase 3b, laboratorio Automático / Día / Noche~~ **hecha (21-12)**, con Automático por defecto y corrección en la exposición. Para después: luz de copiadora (antes hay que suavizar `neutral_balance`; A/B comprobado: ahí están los saltos) y el aviso de luz mezclada (umbral provisional 0,5; falta que Alejo confirme las luces de 202422 y 185740).
4. ~~Fase 4, enlace con la PC~~ **hecha (21-12):** `ReaFilm-PC.bat` → `tools/servidor.py`; en la app, `PcLink.kt`. Probado por USB: emparejar, disparar con Extra Pro (18 s), lote con Detener, y PC apagada (revela en el teléfono y avisa). Rápido en la PC: 0,6 s por foto. El QR lo lee el Android, y la página que abre conecta la app (probado con Chrome por USB); **falta probarlo por Wi-Fi** (Windows pedirá permiso de red privada). El lote probado fue de 4 fotos y 12 seguidas por HTTP, no de 50.
5. **Fase 5, compartir: APK 0.2 listo** (`gradlew :app:assembleRelease`). Va firmado con la llave de depuración de esta PC (`~/.android/debug.keystore`: **hacer copia**; sin ella no se puede actualizar la app sin desinstalar, y desinstalar borra los RAW). Falta: publicar el Release en GitHub (pedir permiso) y probar en teléfonos de amigos. El botón atrás en Android 16+ quedó corregido. Código bajo GPL-3.0 (`LICENSE`), como decía el plan. Sin cámara RAW, la app lo dice en vez de cerrarse (sin probar en un teléfono así).
6. **Caso de estudio para la web:** rama local `caso-reafilm` en `Documents/alejololer-reafilm` (worktree de `Página Web`), páginas `/reafilm/` y `/es/reafilm/`. Sin subir: falta el visto bueno de Alejo. Falta el nombre del artista del reel para darle crédito (no está en el doc original). `202450` parece tomada desde la casa de Alejo: que confirme si la quiere en la web.
7. Las fotos de personas de la galería de la app se pueden ver para revisar, nunca distribuir.
2. Fase 4: enlace con la PC.
