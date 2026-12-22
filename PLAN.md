# ReaFilm — Plan concreto (v2, app Android primero)

Fecha: 2026-12-16

## Estado y siguiente paso (para retomar)

- **Hecho:** setup completo (ADB, Android Studio, Gradle wrapper, `.venv`); corte vertical del motor en el teléfono (`app/`, shaders en `app/src/main/assets/shaders/`); captura RAW propia (`--es mode capture`) confirmada como Bayer real de una sola toma; primera foto real procesada (`samples/raw/capture.dng`).
- **Herramientas:** `tools/bench.ps1` (compila, instala, mide, trae el JPEG), `tools/dng2bayer.py` (DNG → `.u16` + `.json`, con sombreado de lente y matriz de color), `tools/dnginfo.py` (¿es Bayer real o viene procesado?).
- **Siguiente: Fase 2**, en este orden:
  1. ✅ Demosaic Malvar-He-Cutler, con caída a bilineal junto a píxeles saturados (ahí MHC dejaba un borde punteado). A/B sin grano ni halo: bordes más nítidos, mismo costo (11–16 ms contra 13–19 ms, dentro del ruido).
  2. ✅ Sombreado del lente en el shader (textura 17×13, un canal por posición del CFA). Mismo resultado que la corrección en Python (diferencia media 1,5/255). Falta: rotación según cómo se sostiene el teléfono (Fase 3, sensor de orientación).
  3. ✅ Luces: **bracket de 2 RAW por disparo** (normal + uno ~4 EV más corto) y fusión HDR en el shader. Ver hallazgos abajo.
  4. ✅ Grano físico: la intensidad sale de la **granularidad RMS de la hoja técnica** (σ de densidad en apertura de 48 µm) escalada con la ley de Selwyn al área de una nube de tinte (σ ≈ 6 µm, ~15 µm de ancho); cada capa de tinte es independiente y el ruido se desenfoca 3×3 con el tamaño de la nube. Antes era ~2,4× más fuerte y con puntos de color por píxel; ahora es suave y orgánico. Costo: +4 ms (21 contra 17 ms sin grano). Valores provisionales (RMS 10) hasta cargar cada película.
  5. ✅ **Películas reales** (`tools/bakefilm.py` → `app/src/main/assets/films/<id>.json` + `.lut`), corriendo en el teléfono a 43–53 ms de GPU por foto:
     - Escena → exposición por capa es **lineal**: matriz 3×3 por película (sensibilidades espectrales × base espectral suave del RGB lineal bajo D65, sin balance de blancos).
     - Curva característica por capa en una textura 1D; el grano va en densidad, entre la curva y la copia.
     - **Densidades del negativo → sRGB en una LUT 3D 33³** (tintes del negativo, lámpara de la ampliadora, papel, tintes del papel, luz de visión, blanco del papel adaptado a D65).
     - Exposición: un gris 18 % bajo la luz de referencia de la película cae en log E = 0 de la capa verde. La copia se equilibra como en el laboratorio: ese gris imprime al gris medio del papel.
     - **Corrección de cruce de color:** el modelo no simula los acopladores de máscara, así que el gris salía azul en sombras y amarillo en altas luces. Las curvas roja y azul se re-resuelven (Newton 2×2) para que la escala de grises bajo la luz propia de la película imprima neutra. Donde el papel ya no responde (pie u hombro) se **mantiene constante la última corrección buena**, como hace una máscara, en vez de perseguir el error; corrección máxima ±0,4 de densidad, y nunca densidad negativa. Probé un recorte duro a ±0,25 (dejaba la ventana crema en 500T de día) y un ajuste lineal (azulaba los medios tonos); ambos descartados. Portra neutra de −3 a +3 EV; 500T neutra con bombillo de −3 a +2 EV.
     - Hechas: `portra400` (Portra 400 → Endura), `vision500t` (Vision3 500T → Endura, porque CineStill es C-41 y se copia como cualquier negativo; con 2383 las altas luces salían amarillas), `gold200` (Gold 200 → Endura).
     - Coherente con lo esperado (contra el mismo modelo, no contra película real): la 500T sale azul/turquesa de día y neutra con bombillo; Portra y Gold neutras de día y naranjas con bombillo (`samples/out/chart.png`). De día, las altas luces muy brillantes de la 500T (> +4 EV) tiran levemente a crema: va en la ficha de Tungsteno 800.
     - **LUT 3D medida** (`tools/lutcheck.py`, 20 000 colores de −6 a +5 EV, LUT de 8 bits con interpolación trilineal como en la GPU, contra el modelo exacto): ΔE2000 medio 0,16–0,17, p99 0,45–0,50, máximo 0,68–0,79 en las tres películas. Pasa el umbral (medio < 1, máximo < 3); 33³ alcanza.
     - Pendiente: aproximaciones (CMF analíticas Wyman 2013, iluminantes de Planck, sin filtro KG3 en la ampliadora): comparar contra spektrafilm en la PC.
  6. ✅ **Catálogo completo (8 películas)**, en `CATALOG` de `tools/bakefilm.py`. Las variantes solo cambian **qué luz llega a cada capa** (matriz de capas); curvas, luces de copia y balance de grises son los de la película base, así que es "la misma película usada de otra forma", no otra película inventada.
     - Fénix 200 = Gold 200 sin capa antihalo (halo 0,2) y grano RMS 16 (est.).
     - Púrpura = Portra con capas reasignadas (cian ← rojo+verde, magenta ← azul, amarillo ← verde+azul), con los grises intactos: los verdes salen rosa-morado, los amarillos rosados, las paredes neutras.
     - Redscale = Portra cargada al revés: la luz cruza la base naranja (su densidad espectral real) y el filtro amarillo antes de la capa azul; medida a la capa más expuesta. Sale rojo-naranja-amarillo sin corrección de laboratorio.
     - B/N filtro rojo = suma pancromática de las 3 sensibilidades × filtro tipo Wratten 25 (> 590 nm), sobre la escala de grises de Portra; la copia es solo luminancia.
     - Azul imposible = Portra con +1 paso en la capa azul y halo que nace de la luz azul y expone la capa azul. De día todo azulado; con bombillo casi normal pero con halos azules.
     - **Grano por película:** RMS relativo a Portra 400 = 10, escalado por el Print Grain Index de Kodak (Portra 400 PGI 37, Gold 200 PGI 44 → 12). Las que no tienen datos publicados son estimaciones marcadas "est." (Tungsteno 11 por forzado, Fénix 16, Púrpura 14, Redscale 13, B/N 14).
     - **Halo por película:** según el campo `antihalation` del perfil (fuerte 0,01, débil 0,04, ninguno 0,25 hacia la capa roja). El halo solo suma la luz que llega de alrededor **por encima** de la local (`max(h − e, 0)`): la primera versión sumaba también en zonas planas y teñía todo el cuadro (+14 de rojo en la pared con Fénix), algo que en la realidad el laboratorio cancela con las luces de copia. Corregido y medido con halo 0 contra 1 en la misma compilación: la pared cambia ≤ 2 niveles, y el resplandor naranja queda solo en el marco, los cables y el borde de la cortina. A tamaño normal todavía es sutil: la fuerza se calibra con fotos de noche.
     - LUT medida en las 8: ΔE2000 medio 0,06–0,17, máximo ≤ 0,83. GPU 44–55 ms por foto de 12,5 MP (sin cambio de costo; el halo por capa es un `dot` más).
     - Nombre y descripción de la ficha van en el JSON de cada película (`nombre`, `descripcion`).
  8. ✅ **Fotos de atardecer (7, 18:10–18:31, ISO 117–918)**, todas las películas en `samples/out/atardecer_8_peliculas.jpg`:
     - **Anillo de puntos amarillos/verdes alrededor de las farolas:** venía de la fusión HDR. El frame corto es 16× más oscuro: en el borde de la luz su azul son ~15–20 DN de ruido ×16. Además las farolas parpadean (60 Hz): la relación corto/normal cerca de una lámpara medida en 13 en vez de 16–17. **Arreglo:** la fusión ahora es solo de intensidad: el color de la luz sale del frame normal (blanco, como el recorte) y el corto solo dice cuánto más brilla, con la suma de 3×3 muestras. El halo recibe la energía real y no hay puntos. Probé antes mezclar colores enteros por ventana y promediar el corto por canal: los dos dejaban puntos. 3×3 en vez de 5×5 conserva los cables del cielo en la foto de la ventana igual que la fusión anterior.
     - **Ruido de color del sensor en sombras (ISO alto):** la película no tiene ruido de color, solo grano por capa. Ahora cada píxel conserva su luminancia y toma el color del nivel ¼ de la pirámide (que ya existía para el halo). De noche quita casi todo el moteado; de día, en bordes de color finos, no se ve corrimiento. +5 ms. Si alguna vez se ve en detalle fino de color a ISO bajo, escalarlo por ISO.
     - **Halo:** con fondo oscuro (lámpara contra el follaje) la fuerza 1 da un resplandor naranja-rojo visible sobre la pared y el árbol; 2 se ve exagerado. Se queda 1. Con cielo de atardecer apenas se nota (rojo sobre azul claro tira a blanco), igual que en la película real. **Sin referencia real todavía:** confirmar con fotos de noche cerrada.
     - Gran parte del resplandor alrededor de las farolas ya está en el RAW (con halo 0): es brillo del lente del teléfono y, en algunas tomas, del vidrio de la ventana. Para pruebas de halo, tomar sin vidrio delante.
     - GPU 51–58 ms por foto de 12,5 MP con todo.
  9. ✅ **Fotos de noche (3, 18:45, ISO 1175–2742)**, todas las películas en `samples/out/noche_8_peliculas.jpg`:
     - **Halo:** con fondo oscuro se ve como en la película: rosado-rojo alrededor de una luz roja y cálido alrededor de los faros. Se queda en 1.
     - **Luces de color quemadas:** el umbral de señal para el color del disparo corto dibujaba parches de borde duro en una caja de luz verde. Se quitó: dentro de lo quemado el color siempre sale del corto y el color a ¼ limpia el ruido. Una caja verde muy sobreexpuesta sale amarilla con centro blanco en Retrato 400 (la capa roja también se expone); verde en Oro y Fénix. **Por confirmar** contra spektrafilm o fotos reales de neón.
     - Detalle de cada cambio en [CAMBIOS.md](CAMBIOS.md).
  10. ✅ **Fotos de noche sin vidrio (2, 18:57–18:58, ISO 731 y 2427):** mucho más limpias; las puntas de estrella y el reflejo cian alrededor de la farola ya están con halo 0 (lente del teléfono). El halo 1 da un resplandor cálido-rojo como el de CineStill. Se arregló un velo rojo en las sombras de ISO alto (el halo se comparaba contra el píxel con ruido; ver [CAMBIOS.md](CAMBIOS.md)).
  11. **Fase 2b en curso (16 dic):** la cámara guarda RAW + JPEG del teléfono de la misma toma; `tools/filtro.py` (filtro de referencia), `tools/prueba2b.ps1` (una escena) y `tools/votar.py` (votación a ciegas local). 6 escenas de noche × 2 películas, con el filtro sobre el JPEG de Camera2 (alineado píxel a píxel) y aparte sobre la foto del modo Noche de Samsung (otra toma, categoría `noche_samsung`): 24 pares. Color y brillo del filtro igualados a la simulación en los medios tonos (≤ 2 niveles). **Votos de Alejo (noche):** "parece película" 24/24 para la simulación (12/12 contra el JPEG de Camera2, 12/12 contra el modo Noche de Samsung); "me gusta más" 21/24. Pasa de sobra el criterio del 70 %. **Ojo:** esas imágenes estaban sobreexpuestas por nuestro fotómetro (corregido después, ver CAMBIOS); los dos lados por igual, pero conviene repetir la votación con la exposición nueva. **Falta:** las 4 escenas de día, los chequeos medibles y el benchmark contra película real (Alejo lo pide explícitamente).
      - **Corregido:** de noche la simulación subía la exposición hasta parecer de día (fotómetro propio, hasta 12×). Ahora usa la exposición de la cámara.
      - **Sospechas para el benchmark contra película real:** el piso de madera bajo bombillos sale rosado-lila con Vision3 500T (una película de tungsteno debería dejarlo cálido/natural); los árboles bajo farolas salen amarillo-dorado intenso.
  12. ✅ **Fase 2b cerrada (17 dic), veredicto de Alejo:** la simulación gana claramente a un buen filtro; un filtro no puede imitar el grano ni cómo interactúa la luz (halo, luces). Esa física es lo que diferencia a ReaFilm. No se repite la votación ni se hacen las escenas de día. Después de los votos se corrigieron color y halo contra película real (CineStill 800T de noche, 35mmc): matriz de color por CCT, sin recorte de negativos, matriz de capas ajustada (verdes), halo ×7 con rodilla 2× (ver [CAMBIOS.md](CAMBIOS.md)).
  14. **Benchmark exacto en la PC (17 dic):** `tools/pcrender.py` corre los mismos shaders en la GPU de la PC (paridad con el teléfono 0,16 niveles; 12–16 ms por foto). Versiones exactas medidas: fp32 invisible (0,11 niveles), halo con FFT 0,06 niveles de media, LUT ΔE máx. 0,85. **Cristal por cristal** (`crystal.comp`, ~7 s la foto en la RTX 5060 Ti): el benchmark encontró tres diferencias del grano estadístico y se corrigieron en el atajo (varianza ∝ f, tamaño de nube, la imagen también pasa por las nubes); ahora en la cuña de grises y en recortes reales coinciden dentro del 2–6 %. Falta: la prueba del triángulo a ciegas de Alejo (`samples/triangulo`, `tools/triangulo.py`) y el tiempo de cristal por cristal en el teléfono.
  13. **Siguiente: benchmark del render exacto en la GPU de la PC (RTX 5060 Ti 16 GB).** Un render sin ninguno de los atajos de CAMBIOS.md (columna "versión exacta"), con su tiempo, y una prueba a ciegas atajos contra exacto: ¿se nota? Es la base del modo Extra Pro (Fase 6) y del enlace con la PC (Fase 4).
  7. Cámara mínima en la app ✅ (visor + disparador; guarda `foto_<fecha>.dng` + `_short.dng`). Se usa para tomar las fotos de prueba.
  5. **Prueba justa contra filtro** (ver Fase 2b).

**Alcance:** proyecto personal / demo para compartir con amigos como **APK** (sin Play Store), en **cualquier Android razonable**, no solo el Z Flip 7. iOS por sideload como última fase. Nada de complejidad de fotografía profesional en la interfaz: pocas opciones, en lenguaje simple, con resultados predecibles. La física queda escondida dentro del motor.

## Qué cambia respecto al plan anterior

El plan del 15-dic ("Plan técnico simulador de película PC y Android") decía *sin app propia al inicio, Syncthing + web en la torre, motor CuPy*. Este plan lo reemplaza:

| Antes | Ahora |
|---|---|
| Sin app Android | **App Android propia** con el motor dentro (captura RAW, vista previa, export) |
| Motor solo en PC (CuPy/CUDA) | **Un solo motor en shaders GLSL** que corre igual en el teléfono (GLES 3.1) y en la PC (OpenGL 4.3) |
| Syncthing + web Django/Next.js | **Enlace directo app ↔ PC**: por cable USB (`adb reverse`) o por Wi-Fi local con token. Sin web, sin Syncthing |
| PC obligatoria | PC **opcional**: acelera, procesa en batch y da privacidad extra |

Lo que se conserva: grano por conteo estadístico (Poisson/binomial) en vez de cristal por cristal, halación como reexposición de la capa roja, RAW Bayer real vía Camera2, la idea del "impossible film stock".

---

## 1. Investigación: cómo hacerlo rápido sin perder la física

**Idea central (la tuya):** no simular 14 700 millones de cristales; simular *dónde llega la luz y cuánta*, y de ahí sacar por estadística lo que esos cristales harían en cada píxel. Matemáticamente da el mismo resultado visual (Zhang et al., SIGGRAPH 2023, sobre el modelo de Newson 2017).

El pipeline se parte en dos tipos de trabajo:

### A. Lo que depende solo del color del píxel → se hornea en LUTs (costo ≈ 0 por foto)

Conversión RGB→espectro, integración contra la sensibilidad de cada capa, impresión/escaneo del negativo. Todo eso depende solo del valor RGB del píxel y del preset de película, así que se calcula **una vez cuando cambias el preset** (en Kotlin, en el teléfono, <100 ms) y se guarda como:

- **LUT de exposición**: RGB lineal de escena en un espacio fijo (XYZ o Rec.2020 lineal) → exposición de las 3 capas (azul, verde, roja). Como la exposición es lineal en la intensidad de luz, basta una LUT 2D de cromaticidad × luminancia (o 3D de 33³). Depende **solo del preset**.
- **Matriz cámara → espacio fijo, por foto**: 3×3 calculada en Kotlin con la matriz de color del DNG/Camera2 (inversa de `ColorMatrix`, interpolada entre los dos iluminantes) y pasada como uniform en la pasada de demosaic. Costo cero. Así la misma LUT sirve para cualquier cámara y cualquier luz, también en un batch mezclado en la PC.
- **Sin balance de blancos automático** (`AsShotNeutral` no se usa): el balance lo pone la película. Una 800T *tiene* que salir azul de día; si no, el preset CineStill está mal. Una corrección "de laboratorio" opcional va en la etapa de copia/escaneo.
- **LUT de copia/escaneo**: densidades de tinte CMY + máscara naranja → RGB final (3D, 33³).

El teléfono **nunca hace matemática espectral por píxel**. Esto solo es lo que hace que spektrafilm tarde minutos en CPU y aquí tarde milisegundos.

### B. Lo espacial (lo que hace que NO sea un filtro) → shaders, en espacio de exposición de capas

| Efecto | Física | Cómo se calcula barato |
|---|---|---|
| **Difusión / bloom** (niebla sin niebla) | Luz dispersada en la gelatina; cuánto depende de la longitud de onda (σ ∝ λ⁻ⁿ) | Pirámide de mipmaps (dual-Kawase, ARM SIGGRAPH 2015, pensado para GPUs de celular). Un kernel de cientos de píxeles cuesta ≈1,3 pasadas a resolución completa. **Sin FFT en el teléfono** |
| **Halación** | Luz que atraviesa las capas, rebota en la base y reexpone primero la capa más cercana a la base | Misma pirámide, otros pesos. Lo que llega a la base = transmitancia de cada capa; radio = grosor de base; reflexión = 0 con remjet, ~4 % sin remjet (CineStill) |
| **Grano** | Cada píxel contiene N cristales; se revela una fracción k/N que sigue la curva de la película | La **curva característica sale de la hoja técnica** (datos de spektrafilm) y va en una LUT 1D: así cada película se ve como debe y es predecible. El grano solo agrega la **varianza** alrededor de esa curva: muestra por píxel y capa con hash RNG en el shader (gaussiana con var Np(1−p)). Como el ruido relativo es ∝ 1/√(Np), el grano sale solo más visible en las sombras |
| **Nubes de tinte** | El tinte se forma alrededor de cada cristal y se difumina | Blur separable pequeño (σ = tamaño de nube en píxeles) sobre el ruido del grano |

**Todo parámetro espacial va en unidades físicas (µm sobre el cuadro simulado), nunca en píxeles**: radio de halación, σ de difusión, tamaño de nube de tinte, densidad de cristales. En cada render se convierte con `µm_por_px = ancho_cuadro_mm · 1000 / ancho_imagen_px`. Así la vista previa de 2 MP, el export de 12 MP y un render de 50 MP en la PC se ven iguales, y la prueba de oro PC↔teléfono funciona a cualquier resolución.

N (cristales por píxel) sale del formato simulado: 35 mm a 12 MP → píxel ≈ 8,5 µm → cientos de cristales por píxel y capa, así que la aproximación gaussiana es exacta a efectos visuales. Para zoom extremo (ver granos individuales) queda un **modo cristal** opcional con Monte Carlo de Newson, solo en recortes.

### Regla: una optimización solo entra si no se ve

Cada atajo, mejora o ajuste queda registrado en [CAMBIOS.md](CAMBIOS.md) con su commit, para poder volver atrás si una foto empieza a salir mal.

**El export nunca sacrifica calidad visible por velocidad.** Sobra margen: la foto completa cuesta ~45 ms de GPU contra los ~400 ms que ya tarda guardar el JPEG. Una mejora visible que cueste menos de ~100 ms siempre entra. Solo la vista previa en vivo puede aproximar, y únicamente en cosas que la foto final sí hace bien.

Cómo se decide: cada atajo se compara A/B contra la versión exacta, renderizada en la PC con calidad `alta`, sobre las mismas fotos. Umbral: diferencia de color media ΔE2000 < 1 y máxima < 3 (invisible a simple vista). Si no pasa, se arregla o se quita.

| Optimización | ¿Se ve? | Decisión |
|---|---|---|
| Física espectral horneada en LUT 33³ | Medido: ΔE2000 medio 0,17, máximo 0,79 | Se queda; la PC puede usar 65³ |
| Grano estadístico en vez de cristal por cristal | Idéntico mientras el píxel sea más grande que el cristal | Se queda. Para recortes con mucho zoom, modo cristal (PC) |
| Grano gaussiano en vez de binomial | Falla si hay pocos cristales por píxel (sensores de 200 MP, píxel ~2 µm) | Usar muestreo de Poisson cuando N < ~30 |
| Halo con pirámide en vez de kernel exacto | La forma del anillo puede ser algo más suave | **Medir** contra FFT en la Fase 2; si no pasa el umbral, más niveles o kernel exacto |
| fp16 en la GPU | Bandas mínimas, que el grano disimula | Se queda |
| Demosaic bilineal | Sí: bordes suaves y franjas de color | ✅ Reemplazado por Malvar-He-Cutler, sin costo medible |
| Recorte de luces estilo dcraw | Neones saturados pierden color antes de pasar a blanco | Solo actúa si también satura el frame corto del bracket; el resto lo recupera la fusión HDR (color del frame corto) |
| Fusión HDR sin alinear | Bordes dobles si la mano se mueve entre los 2 frames (33 ms) | Sin bordes dobles visibles en la foto de la ventana; alinear solo si aparece |
| Color de luces quemadas del frame corto promediado 3×3 | Pierde detalle fino de color dentro de la luz | Se queda: el color por píxel dibujaba puntos (ruido ×16); el resto lo limpia el color a ¼ |
| Color a ¼ de resolución (quita el ruido de color) | Bordes de color se corren ~4 px a 12 MP | Se queda: no se ve de día en bordes finos; de noche quita el moteado |
| Vista previa a menos resolución | Solo en el visor | Se queda; la foto final es a resolución completa |

### Orden de pasadas (todo en la GPU)

```
Bayer uint16 ─► demosaic (Malvar-He-Cutler, 1 pasada) + negro/blanco + mapa de sombreado del lente
            ─► LUT de exposición → 3 capas lineales (fp16)
            ─► pirámide → difusión por capa + halación (reexposición desde la base)
            ─► curva de la película (LUT 1D por capa) + grano (varianza de Poisson)
            ─► nubes de tinte (blur pequeño)
            ─► LUT de copia/escaneo → RGB final → JPEG / TIFF 16 bits
```

### Benchmark real (2026-12-16, Z Flip 7, escena sintética 4080×3060 GRBG 10 bits)

Medido con `tools/bench.ps1` (mediana de 5 corridas, sin la primera, que compila shaders).

| Pasada | ms |
|---|---|
| Subida del Bayer a la GPU | 9 |
| Demosaic + matriz de color | 12,5 |
| Halo (pirámide de 7 niveles) | 7,8 |
| Grano + curva + copia | 8,8 |
| **Total GPU por foto de 12,5 MP** | **≈ 29** |
| Lectura GPU → memoria | 20 |
| Codificar JPEG (CPU, `Bitmap.compress`) | **490** ← el verdadero cuello de botella |

- GL: OpenGL ES 3.2 sobre **ANGLE → Vulkan 1.3** (Xclipse 950); fp16 renderizable: sí.
- **El pipeline aún es parcial**: falta nubes de tinte, difusión por capa, LUTs 3D, y el demosaic es bilineal. Al completarlo espero **≈1,5–2×** (≈50–60 ms por foto de 12,5 MP), todavía muy por debajo de la estimación original (0,3–1 s).
- **Vista previa en vivo**: la cámara principal entrega `RAW_SENSOR` 4080×3060 **a 30 fps** (duración mínima de cuadro 33,3 ms, según `dumpsys`). El visor puede usar el mismo motor sobre RAW real, con tope de 30 fps por la cámara, no por la GPU. Hay que confirmar en la Fase 3 que RAW + vista previa caben juntos en una sesión. Plan B: YUV con AWB apagado, ganancias de color unitarias y curva de tono lineal (la cámara anuncia `MANUAL_POST_PROCESSING`).
- Lo lento es guardar el archivo, no simular. Arreglo (Fase 3): codificar en un hilo aparte mientras ya puedes disparar de nuevo, o usar el codificador por hardware (HEIC/JPEG vía `ImageWriter`/`MediaCodec`).
- **Halo A/B** (`bench.ps1 -Halo 0|1|2`): rojo menos verde en el anillo alrededor de las luces = 0,7 / 5,6 / 10,3 niveles de 8 bits. Funciona y es monótono, pero a fuerza 1 es **sutil**. Causa: el RAW de 10 bits recorta las luces (una farola real está 10+ pasos sobre las sombras), así que la halación solo recibe una fracción de su energía real. **Arreglo en la Fase 2:** en el demosaic, amplificar los píxeles cerca del nivel de blanco (×k, con k del preset y ligado al control Halo). Es lo que hacen las herramientas de look de película, y el resultado sigue siendo predecible.
- Pendiente: repetir con un DNG real del modo Pro (`tools/dng2bayer.py foto.dng samples/`). Con luz de día y sin balance de blancos debe salir más o menos neutro. Un tinte verde o magenta fuerte = matriz de color mal (o traspuesta).

### Presupuesto de rendimiento (estimación original, antes de medir)

- 12 MP en fp16 = ~96 MB por textura; ~10 recorridos completos ≈ 1 GB de ancho de banda.
- GPU de gama media (Mali-G68 / Adreno 6xx, 15–25 GB/s): **≈0,3–1 s por export de 12 MP**. Vista previa a resolución de pantalla (~2 MP): interactiva.
- 50/200 MP: la pirámide se calcula entera (sus niveles bajos son pequeños) y solo las pasadas a resolución completa van **por tiles**.
- Comparación: spektrafilm en Python/CPU tarda decenas de segundos a minutos por foto.

### Películas: datos escondidos, controles simples

Cada película es un JSON con sus parámetros físicos (sensibilidad espectral por capa, orden de capas, curva, tamaño de cristal, transmitancia a la base, reflexión de la base, radio de halación, exponente de dispersión, tintes). **El usuario nunca ve esos parámetros.** Ve solo esto:

| Control | Qué cambia (una sola cosa visible, siempre en la misma dirección) |
|---|---|
| **Exposición** | Más clara / más oscura (−2 a +2 pasos) |
| **Color** | Un deslizador: más azul ⟷ más rojo (ganancia de la capa azul vs roja) |
| **Halo** | Fuerza del brillo alrededor de las luces (0 = nada, 1 = como la película real, 2 = exagerado) |
| **Tamaño del halo** | Halo pegado a la luz ⟷ halo amplio |
| **Grano** | Fino ⟷ grueso |

Todos parten en "como la película real". Un botón "Restablecer" vuelve ahí. Las películas surrealistas son solo películas con otros datos escondidos; los mismos 5 controles.

### Presets: los nuestros + los tuyos, ajustados en vivo

- **Presets de fábrica**: cada película del catálogo viene con valores ya ajustados a nuestro gusto (p. ej. "Tungsteno 800 · Noche neón" = halo 1,3, grano 1,1).
- **Mis presets**: película base + los 5 controles + nombre. Se crean desde el visor: mueves los controles, ves el cambio en vivo y tocas "Guardar como rollo". Se guardan como JSON (el mismo formato de la receta), así que también se pueden mandar a la PC o compartir.
- **Vista previa en vivo = el mismo motor**, no una aproximación aparte. El visor corre los mismos shaders a resolución de pantalla (~1080p, objetivo ≥ 24 fps en la Xclipse 950). Como el color espectral va en LUTs y los parámetros espaciales en µm, el halo, el color y la intensidad del grano en el visor coinciden con la foto final. La única diferencia visible es el detalle fino del grano, que solo aparece en el export a resolución completa.
- Si al medir no llega a 24 fps: el visor baja a ~720p y desactiva primero los niveles más grandes de la pirámide (el halo se ve igual, un poco más suave). Al soltar el control se renderiza un cuadro completo en ~0,3 s.
- Para películas totalmente nuevas (cambiar el orden de capas, la base espejo, etc.) queda una sección **"Laboratorio"** escondida en Ajustes con algunos parámetros físicos. Es opcional y se hace en la Fase 5.

### Catálogo inicial (cada ficha: nombre, una línea, Día ★/Noche ★, basada en información real)

| Película | Descripción en la ficha | Día | Noche | Cómo se simula |
|---|---|---|---|---|
| **Tungsteno 800** (tipo CineStill 800T) | Película para luz de bombillo. De día todo sale azul/turquesa; de noche, halos rojos alrededor de las luces | ★★★ (azul) | ★★★ (halos) | Balance tungsteno (sin corrección) + sin remjet: reflexión de base ~4 % hacia la capa roja |
| **Fénix 200** (tipo Harman Phoenix) | Grano fuerte y halos incluso de día, sobre todo a contraluz o mirando al sol | ★★★ | ★★ | Sin capa antihalo, grano grueso, sombras que se pierden |
| **Púrpura** (tipo LomoChrome Purple) | Los verdes se vuelven morados, los azules verdes, los amarillos rosados. Brilla con sol directo | ★★★ | ★ | Reasignación de la luz entre capas (cian ← rojo+verde, magenta ← azul, amarillo ← verde+azul), grises intactos. Aproximación del comportamiento descrito, no datos del fabricante |
| **Redscale** | Película cargada al revés: todo rojo-naranja; con más exposición, más amarillo | ★★★ | ★ | La luz cruza la base naranja (densidad real del perfil) y el filtro amarillo antes de la capa azul; sin corrección del laboratorio |
| **B/N filtro rojo** | Blanco y negro; el cielo azul sale casi negro y las nubes resaltan. Con cielo nublado no cambia nada | ★★★ | ★ | Una capa pancromática × transmisión de un filtro rojo (tipo Wratten 25) |
| **Retrato 400** (tipo Portra 400) | Natural y suave, la referencia "normal" para comparar | ★★ | ★ | Datos de hoja técnica de spektrafilm |
| **Azul imposible** (surrealista) | Un paso más de exposición en el azul: de día todo azulado; con bombillos casi normal pero con halos azules | ★★ | ★★★ | +1 paso en la capa azul; el halo nace de la luz azul y expone la capa azul |

Fuera del catálogo: Aerochrome (película infrarroja). El teléfono filtra el infrarrojo, así que no se puede simular con información real.

Para responder "¿qué película se nota de día?": **Tungsteno 800** (se pone azul), **Púrpura**, **Redscale** y **B/N filtro rojo** cambian la foto de forma evidente con sol.

Fuentes: [CineStill: filtro de día](https://help.cinestillfilm.com/hc/en-us/articles/360029186431-Should-I-use-a-filter-on-800Tungsten-in-daylight) · [800T de día](https://analog.cafe/r/how-to-shoot-cinestill-800t-in-daylight-4n1v) · [Phoenix 200](https://www.35mmc.com/01/12/2023/harman-phoenix-200-first-roll-experiences/) · [Phoenix: halación sin capa antihalo](https://www.digitalcameraworld.com/uk/reviews/harman-phoenix-200-35mm-film-review) · [LomoChrome Purple](https://emulsive.org/reviews/what-ive-learned-from-my-lomochrome-purple-xr-100-400-experiences-a-users-guide) · [Redscale](https://en.wikipedia.org/wiki/Redscale) · [Filtros en B/N](https://emulsive.org/articles/guides/using-filters-with-monochrome-film)

### Vistas previas en el selector

Cada ficha muestra la misma foto de ejemplo renderizada en vivo con el motor: 1–2 imágenes pequeñas (~1024 px, lineales de 16 bits) incluidas en la app. Como los parámetros van en µm, escalan bien. Fotos de ejemplo: DNGs propios, o muestras CC0 de raw.pixls.us (se revisa la licencia de cada una antes de descargar).

### Licencias

spektrafilm (y su port `thetechgeekko/Spektrafilm-android`) son **GPL-3.0** como código. **Los perfiles de película** (`data/films/*.json`, descargados el 2026-12-16) son **CC BY-SA 4.0**: uso libre, incluso comercial, con crédito ("Perfiles de película: spektrafilm, A. Volpato, CC BY-SA 4.0", en una pantalla "Acerca de") y las versiones modificadas de los perfiles se comparten con la misma licencia. Alternativa sin dependencia: digitalizar las curvas de las hojas técnicas de Kodak (E-4050, H-1-5219…); el motor solo necesita 4 curvas por película. Para uso personal no hay restricción. Si algún día se publica la app: o se publica como GPL-3.0 (Play Store lo permite), o se reimplementa desde los papers y las hojas técnicas. **Decisión por defecto: usar spektrafilm como referencia y fuente de curvas; la app queda GPL si se publica.**

---

## 2. Arquitectura

```
ReaFilm/
  engine/    Kotlin JVM puro: presets JSON, datos espectrales, horneado de LUTs, lector DNG
  shaders/   GLSL compartido (cabecera #version distinta para GLES 3.1 y GL 4.3)
  app/       Android (Kotlin + Compose): Camera2 RAW, vista previa, export, cola local
  tools/servidor.py   en la PC: HTTP de la librería estándar de Python + pcrender.py (cambió: no hizo falta Kotlin ni LWJGL)
```

- **Un motor, dos lugares.** `engine/` + `shaders/` se usan tal cual en el teléfono y en la PC. Así "procesar en PC" y "procesar en el teléfono" dan la misma imagen. Prueba de oro: mismo DNG + mismo preset → misma salida dentro de una tolerancia (PSNR > 45 dB).
- **CUDA/CuPy ya no hace falta.** La RTX 5060 Ti corre los mismos shaders con OpenGL a una velocidad de sobra. CUDA queda solo si se hace el modo cristal a gran escala.
- **Captura:** Camera2 con `RAW_SENSOR`. El buffer Bayer va directo a una textura, sin pasar por archivo. Se guardan también el DNG (`DngCreator`), la matriz de color, los niveles de negro/blanco y el mapa de sombreado del lente.
- **Importar DNGs existentes:** lector mínimo para DNG sin compresión (lo que escribe `DngCreator`). LibRaw vía NDK solo si aparece un DNG que no se pueda leer.

### Varios celulares: qué cambia

El Z Flip 7 es el teléfono de desarrollo, no el objetivo. Nada en el motor puede asumir sus números:

| Varía entre teléfonos | Cómo se maneja |
|---|---|
| **RAW disponible o no** (muchas gamas medias no dan `RAW_SENSOR` a apps de terceros, o solo `LIMITED`) | Al iniciar, la app revisa la cámara. **Con RAW**: el pipeline completo. **Sin RAW**: YUV con AWB apagado, ganancias unitarias y curva de tono lineal si la cámara tiene `MANUAL_POST_PROCESSING`; si no, YUV normal deshaciendo el gamma (el halo y el color salen menos fieles y la app lo avisa en la ficha). Además siempre se puede **importar** una foto o un DNG de la galería |
| Patrón Bayer (RGGB/GRBG/…), bits (10/12/14), nivel de negro, matriz de color, mapa de sombreado del lente | Todo se lee de `CameraCharacteristics`/`CaptureResult` por foto; el shader ya recibe CFA, negro y blanco como uniforms. Sensores Quad Bayer entregan RAW agrupado (binned), que es Bayer normal |
| Resolución (12 a 200 MP) | Parámetros en µm (ya decidido) + export por tiles si la imagen no cabe en memoria de GPU |
| GPU (Adreno, Mali, Xclipse, PowerVR) y drivers | Mínimo **GLES 3.1** con compute (prácticamente todo Android 10+). `highp` explícito (los Mali tienden a `mediump`). Si no hay fp16 renderizable, RGBA8 con codificación log. Pantalla **"Diagnóstico"** en Ajustes que corre el benchmark y exporta el reporte para que tus amigos te lo manden |
| Rendimiento | La vista previa ajusta su resolución sola para mantener ≥ 24 fps; el export no tiene límite de tiempo |

`minSdk` = 29 (Android 10), que cubre casi todos los teléfonos en uso.

### Distribución como APK

- **APK de release firmado** con una keystore propia. Las actualizaciones solo instalan encima si van firmadas con la misma clave, así que la keystore se respalda y nunca se pierde. La keystore y sus contraseñas no van al repositorio.
- Se reparte por un enlace (GitHub Releases o Drive). Tus amigos activan "Instalar apps desconocidas" una vez; Play Protect puede avisar la primera vez porque la app no viene de la tienda.
- La app revisa al abrir si hay versión nueva (un JSON en la misma página de releases) y muestra el enlace. Sin actualizaciones automáticas.
- **Licencia:** si se usan datos o código de spektrafilm (GPL-3.0), compartir el APK cuenta como distribución, así que el **código fuente se publica bajo GPL-3.0** (un repositorio público basta). Encaja con un proyecto para amigos.
- Sin cuentas, sin analítica, sin internet salvo la PC local y el chequeo de versión. Las fotos nunca salen del teléfono ni de tu PC.

### Enlace con la PC

**Por USB, para quien tiene la depuración USB activa (17 dic):** el teléfono no puede mandarle trabajo a la PC por sí solo: con ADB la PC siempre da las órdenes. El programa de la PC (un `.exe` empaquetado) detecta el teléfono al conectarlo y corre `adb reverse tcp:<puerto> tcp:<puerto>`; así la app ve el servidor de la PC en `localhost` sin Wi-Fi. Para el usuario: "conecto el cable y funciona". Queda como extra; el Wi-Fi con QR sigue siendo el modo principal porque la depuración USB es técnica para amigos.

**Modo principal: Wi-Fi local con QR.**

1. En la PC corres `server` y muestra un **QR** con `{ip, puerto, token}`.
2. En la app: Ajustes → "Conectar PC" → escaneas el QR. Queda guardado.
3. Al disparar o en la galería eliges "Revelar en PC" (una foto o un lote).

Lo que viaja es el **DNG + una "receta" JSON** con las instrucciones:

```json
{
  "receta": 1,
  "pelicula": { "...": "parámetros físicos completos de la película" },
  "controles": { "exposicion": 0.5, "color": -0.2, "halo": 1.0, "tamano_halo": 1.0, "grano": 1.0 },
  "calidad": "alta",
  "salida": ["jpeg", "tiff16"]
}
```

La receta lleva la película completa (no solo su nombre), así que las películas que inventes en el teléfono funcionan en la PC sin sincronizar nada. La metadata de cámara ya va dentro del DNG.

**"Optimizado para PC" = misma receta, calidad más alta, mismos shaders:**

| | `estandar` (teléfono) | `alta` (PC) |
|---|---|---|
| LUTs | 33³ | 65³ |
| Halación / difusión | Pirámide de 6 niveles | Pirámide de 9 niveles, o kernel exacto por FFT |
| Resolución | Por tiles si hace falta | Completa, sin tiles |
| Grano | Gaussiano por píxel | + modo cristal opcional en recortes |
| Salida | JPEG | JPEG + TIFF 16 bits |
| Lotes | Uno por uno | En paralelo |

La prueba de oro (PC = teléfono) compara solo `estandar`.

API: `POST /render` (los 2 DNG + la receta en cabeceras → JPEG) y `GET /ping`. El lote es el teléfono mandando una foto tras otra. Token obligatorio en cada llamada; sin token, 401. La PC no guarda nada.

`adb reverse` (por cable) queda solo para desarrollo. Tailscale, opcional para fuera de casa.

### Interfaz: cámara antigua, simple

Estilo de cámara de rollo genérica (sin logos ni marcas reales), una mano, tres pantallas:

1. **Cámara**
   - Visor con marco: líneas de encuadre, contador de "fotos restantes" estilo rollo y vista previa en vivo con la película aplicada.
   - Abajo: disparador grande y palanca de avance (animación).
   - A la izquierda, el "rollo" cargado (nombre de la película). Tocarlo abre el selector.
2. **Rollos** (selector)
   - Fichas tipo caja de película: foto de ejemplo renderizada, nombre, una línea de descripción y etiquetas **Día ★★★ / Noche ★**.
   - Al tocar una ficha se carga el rollo.
   - Abajo de la ficha activa, los 5 controles simples.
3. **Ajustes**
   - Conectar PC (QR), calidad (`estandar` / `alta` en PC), formato de salida, revelar automático en PC sí/no.

Galería: hoja deslizable desde la cámara con las fotos reveladas. Mantener pulsado compara antes / después.

---

## 3. Fases

Cada fase termina con algo medible.

| Fase | Qué | Termina cuando |
|---|---|---|
| **0. Setup + datos del teléfono** ✅ | ~~ADB, conexión, modelo, SoC, capacidad RAW~~ (hecho, ver sección 4). Android Studio (en curso). Tomar 3–5 DNG en modo Pro con RAW (de día sirven para medir tiempos) | DNGs de prueba en `samples/` |
| **1. Corte vertical = benchmark** ✅ (con escena sintética) | Una Activity sin UI, todo manejado por adb. DNG → `bayer.u16` + `meta.json` en la PC (rawpy). `adb push`. La app registra `GL_VERSION`/`GL_RENDERER` y si hay fp16 renderizable. Luego: demosaic + matriz por foto → curva fija → halo con pirámide → grano → copia → JPEG. Mide ms por pasada (`glFinish`, mediana de 5, la primera se descarta) | Tiempos reales por pasada en el Z Flip 7 + un JPEG traído con `adb pull` |
| **2. Películas reales** ✅ | Datos espectrales y curvas de spektrafilm → LUTs horneadas en Kotlin. El catálogo de 7 películas con sus presets de fábrica. Referencia: los mismos DNG procesados con spektrafilm en la PC | Tungsteno 800 sale azul de día y con halos rojos de noche |
| **2b. Prueba justa: ¿vale la pena vs un filtro?** ✅ | Ver protocolo abajo (incluye benchmark contra película real) | Conclusión escrita: dónde gana la simulación, dónde empata, qué tanto se parece a la película real y si vale su complejidad |
| **3. App** ✅ (21-12; con vistas de Android, no Compose, para no sumar dependencias) | Mockup de las 3 pantallas → Compose. Cámara Camera2 RAW con visor en vivo, selector de rollos con ejemplos, 5 controles, Mis presets, galería, export | Disparas y ves la foto revelada en el teléfono sin PC |
| **3b. Laboratorio: Automático / Día / Noche** ✅ (21-12, corrección en la exposición; quedan para después la luz de copiadora y el aviso de luz mezclada) | Ver abajo | Tungsteno 800 de día sale neutro en Automático y azul en Día→Noche; Retrato 400 con bombillos sale neutro en Automático; la detección acierta en las 27 fotos de prueba |
| **4. Enlace PC** (hecho el 21-12, `tools/servidor.py` + `PcLink.kt`; probado por USB; faltan el Wi-Fi y el lote de 50) | `server/` con los mismos shaders, QR + token, receta JSON, calidad `alta`, lotes | Un lote de 50 DNG revelado en la PC desde el teléfono |
| **5. Compartir** (en parte: APK 0.2 de release listo; faltan el Release y los teléfonos de amigos) | Prueba en 2–3 teléfonos de amigos (gamas distintas) con la pantalla Diagnóstico, modo sin RAW, APK de release firmado, chequeo de versión, repositorio público GPL | Un amigo instala el APK y revela una foto sin ayuda |
| **6. Modo Extra Pro** (en parte: **Cristal β** en el teléfono con su aviso, ~60–72 s; en la PC `pcrender.py --exacto fp32,halo,cristal`. Falta: halo exacto y fp32 en el teléfono, y Extra Pro en la PC desde la app, que necesita la Fase 4) | Un selector de calidad con 3 opciones: **Rápido** (por defecto, con los atajos de la tabla de arriba), **Extra Pro en el teléfono** y **Extra Pro en la PC**. Extra Pro apaga *todos* los atajos aunque su impacto sea mínimo: halo con kernel exacto (FFT) en vez de pirámide, física espectral directa o LUT 65³, grano con muestreo de Poisson o modo cristal, fusión HDR con alineación, fp32 en vez de fp16, color a resolución completa. Cada atajo de [CAMBIOS.md](CAMBIOS.md) dice cuál es su versión exacta. La app avisa del tiempo y la batería que cuesta en el teléfono | Cada atajo tiene su versión exacta seleccionable, y hay tiempos medidos en el teléfono y en la PC. Va después de que el modo Rápido ya dé muy buenas fotos |
| **6b. Extras** | Laboratorio (parámetros físicos), modo cristal para recortes | Opcional |
| **7. iOS (sideload)** | Ver abajo | La app corre en un iPhone instalada con AltStore/Sideloadly |

### Fase 2b: prueba justa contra un buen filtro

Pregunta: ¿la simulación física mejora de verdad lo que haría un buen filtro, o basta con el filtro?

**El filtro de referencia tiene que ser bueno, no un hombre de paja.** Se arma con lo mejor que hacen las apps de filtros, sobre la entrada que ellas reciben:
- **Entrada:** el JPEG procesado del teléfono (HDR, nitidez, reducción de ruido), como cualquier app de filtros. La simulación usa el RAW **de la misma toma**: el modo `capture` guarda RAW + JPEG juntos en una sola captura.
- **Color:** la misma LUT de película que usa la simulación. Así la prueba aísla la física (halo, grano, luces), no una diferencia de color.
- **Grano:** textura de grano superpuesta, de la misma intensidad media.
- **Halo/bloom:** bloom por umbral de brillo con tinte rojo (la técnica habitual de los filtros), ajustado a mano para que se vea lo mejor posible.

**Escenas** (las mismas tomas para ambos), 8 en total:

| Día | Noche |
|---|---|
| Sol directo | Farolas en la calle |
| Contraluz / sol en cuadro | Neones / letreros |
| Nublado | Faros de autos |
| Retrato o persona | Interior con bombillos |

**Evaluación:**
1. **A/B a ciegas:** pares lado a lado en orden aleatorio. Lo hace Alejo y tiene la última palabra; amigos, opcional. Dos preguntas: "¿cuál se parece más a una foto de película?" y "¿cuál te gusta más?". Se puede hacer como una página simple.
2. **Chequeos medibles:**
   - ¿Aparece halo donde no hay luz real (camisas blancas, cielo)? Falso positivo típico del bloom por umbral.
   - ¿El grano cambia con la exposición (más en sombras)?
   - ¿Se pierde detalle en las luces altas?
   - Tiempo por foto de cada método.

**Criterio de decisión** (escrito antes de ver resultados):
- La simulación "vale la pena" en una categoría si gana **≥ 70 %** de los pares de "parece película" de Alejo en esa categoría (varios pares por categoría).
- Si de día empata (40–60 %), el resultado se acepta tal cual: la simulación vale por la noche y las películas raras, no por el día.
- Si de noche no gana claramente, se replantea el proyecto: un filtro bien hecho bastaría.

Mi expectativa (por verificar): empate de día; victoria clara de noche y en luces fuertes, que es justo lo del video original.

#### Benchmark contra película real

Pregunta aparte de la del filtro: ¿la simulación se parece a la película de verdad? Los datos vienen de hojas técnicas (vía spektrafilm), así que en teoría deberían ser válidos, pero hasta ahora todo se ha medido contra nuestro propio modelo.

- **Es cualitativo y lo juzga Alejo.** No hay rollo: se compara contra fotos publicadas de esa película, en escenas lo más parecidas posible. La última palabra es de Alejo.
- **Películas:** Portra 400, Gold 200 y, para noche, CineStill 800T (contra `vision500t`). Las inventadas quedan fuera: no hay contra qué compararlas.
- **Ojo:** cada foto publicada trae su propio escaneo y edición. Usar 3 a 5 referencias por película, de autores distintos, para no confundir el gusto de alguien con la película.

**1. A ciegas, primero.** Mismo A/B, con tres opciones en orden aleatorio y sin etiquetas: filtro, ReaFilm, película real. Como la foto real es de otra escena, recortar detalles comparables (una luz, un cielo, una pared) para que el contenido no la delate.
- ¿Cuál crees que es la película real?
- ¿Cuál se parece más a una foto de película?
- ¿Cuál te gusta más?
- ¿Qué te hizo elegir? (una línea)

**2. Lado a lado con la referencia, después.** Por cada criterio: se parece / más o menos / no se parece, y una nota si algo molesta.

| Criterio | Pregunta |
|---|---|
| Color general | ¿Tira hacia el mismo lado (cálido, frío, verde, magenta)? |
| Grises y blancos | ¿Paredes, asfalto y nubes tienen un tinte parecido? |
| Sombras | ¿Los negros se ven igual de profundos o de lavados? |
| Luces altas | ¿Lo más brillante se quema de forma parecida, suave o de golpe? |
| Grano | ¿Se ve del mismo tamaño y fuerza? ¿Parece parte de la foto o pegado encima? |
| Halo: color | ¿El borde de las farolas o neones tiene ese rojo o naranja? |
| Halo: tamaño | ¿Se extiende más o menos lo mismo? ¿Falta o sobra? |
| Halo: dónde sale | ¿Aparece en luces de verdad y no en camisas blancas o en el cielo? |
| Niebla | ¿Las luces tienen esa suavidad alrededor o se ve demasiado digital? |
| General | Si te la mostraran sin contexto, ¿creerías que es de rollo? ¿Qué la delata? |

**3. Quién hace qué.** La IA prepara el material (recortes, orden aleatorio, registro de respuestas) y solo mide lo que se puede medir de forma confiable en nuestras propias imágenes: tiempo por foto, % de píxeles quemados, radio e intensidad del halo con halo 0 contra 1, varianza del grano por nivel de tono, bordes dobles del bracket. La IA no decide si algo se parece a la película ni si se ve mejor.

### Fase 3b: Laboratorio (Automático / Día / Noche)

**Por qué.** El par real de CineStill (COMPARACION.md 2b) mostró que el escaneo real sale cálido de día y el nuestro azul. No es error de película: el laboratorio de verdad corrige el color de cada foto a la luz de la escena, y nosotros siempre corregimos a la luz para la que se hizo la película (bombillo para Tungsteno 800, día para las demás). Por eso Tungsteno 800 solo sirve de noche y Retrato 400 sale naranja con bombillos.

**Qué ve el usuario.** Un selector **LAB** con 3 opciones, en la ficha de la película y en AJUSTAR:
- **Automático** (por defecto): el laboratorio equilibra el gris para la luz que midió el teléfono. Muestra lo que detectó, p. ej. "Auto · noche, luz cálida ~3800 K".
- **Día:** equilibra para luz de sol (5500 K). Es lo que hace hoy Retrato 400 siempre.
- **Noche:** equilibra para bombillo (3200 K). Es lo que hace hoy Tungsteno 800 siempre.
- Experimentos: Noche con una foto de día la deja azul; Día con una foto de bombillos la deja naranja. Es el "error de laboratorio" a propósito.

**Qué mide la detección.** Para el color no importa si es de día o de noche, importa **de qué color es la luz**. Hay dos datos en cada foto:
- **Color de la luz:** el `AsShotNeutral` del DNG (el balance de blancos que eligió el propio teléfono), pasado a K como ya hace `dng2bayer.py`. Es lo que usa Automático.
- **Brillo de la escena:** EV100 = log2(1,8² / t) − log2(ISO/100). Solo sirve para el letrero (día / interior / noche), no para el color.

Prueba con las 27 fotos (21-12):

| Escena | Fotos | Luz medida | EV100 |
|---|---|---|---|
| Día exterior (sol o nublado) | 111111–111202, 140639, 140725 | 4380–5140 K | 12,2–15,7 |
| Atardecer | 181045–182331 | 5640–7280 K | 5,2–8,4 |
| Noche, calle | 183135–185817, 202437–202505 | 3710–5350 K | 1,8–3,7 |
| Interior con bombillos | 191618, 202422 | 3020–3120 K | 5,2–5,9 |
| Oficina (LED/fluorescente) | 140448, 140600 | 4300–4400 K | 7,0–7,4 |

- El EV separa sin error día (≥ 12) de noche (≤ 4); en medio quedan atardecer e interiores. Letrero: ≥ 10 "día", ≤ 5 "noche", en medio "interior/atardecer".
- La luz medida es la del teléfono, que deja algo de calidez a propósito (calle de noche 3700–4000 K, aunque el sodio real está en ~2000 K). Así Automático hereda su gusto: corrige casi todo, no todo. Es lo que hace un escáner.
- **Ojo:** luz mezclada (ventana + bombillo) da un valor intermedio; ver abajo.

**Las dos limitaciones, investigadas (21-12).**

*1. Corrección como la de un laboratorio real: sí se puede, y se hace.* El laboratorio no toca el negativo: corrige al copiar, con la luz de la copiadora (filtros C, M, Y de la ampliadora). spektrafilm lo modela así (`color_enlarger`, valores CC). Como el papel solo "ve" el negativo a través de sus densidades, cambiar la luz de la copiadora equivale exactamente a restar una densidad fija por capa antes de la tabla de copia. Es una línea en `develop.comp` y `crystal.comp` (`d -= uLab`), sin costo medible.
- Diferencia con la v1 del plan (ganancia en la exposición, antes de la curva): la v1 deja una escala de grises perfecta (0 de tinte en todos los pasos); la corrección en la copia deja el gris medio neutro y sombras y luces con un tinte residual, como el laboratorio real.
- Prueba con una escala de grises de −3 a +3 pasos (a\*/b\*, ideal 0/0):

| | −3 | −2 | −1 | 0 | +1 | +2 | +3 |
|---|---|---|---|---|---|---|---|
| Tungsteno 800 a 5500 K, sin corregir | −1/−11 | −3/−17 | −3/−21 | −6/−20 | −5/−16 | −5/−5 | −4/+4 |
| v1: ganancia en exposición | +1/−1 | 0/0 | 0/0 | 0/0 | 0/0 | 0/+1 | −1/+7 |
| v2: luz de copiadora | 0/−2 | −1/0 | 0/+2 | 0/0 | +1/−6 | −1/+3 | −1/+8 |
| spektrafilm, Vision3 500T a 5500 K, con su copiadora de día por defecto, sin neutralizar el gris medio: solo sirve para ver la forma (medio +2/+7) | +1/+1 | +3/+4 | +3/+7 | +2/+7 | +1/+5 | −1/+5 | −2/+3 |

- spektrafilm deja un residual suave (±3–6 alrededor del gris medio). El nuestro sube y baja paso a paso (+2, −6, +3): eso no es física. **Comprobado (A/B):** horneando Tungsteno 800 sin las curvas de balance de gris (`neutral_balance` en `bakefilm.py`), la diferencia entre la v2 y la película con su propia luz queda suave y chica (±0,4…1,7 en todos los pasos, contra +2,4/−5,9/+3,1 con las curvas). Los quiebres están en esas curvas, que hoy no se ven porque cada película se usa con su propia luz. **Trabajo extra:** que `neutral_balance` dé curvas suaves (ajuste suave en log E en vez de la corrección punto a punto con cortes) y comparar la escala contra spektrafilm a 3200 K con `y/m_filter_shift` para que el gris medio quede neutro. Hasta entonces la v2 se ve peor que la v1.

**Cerrado (21-12, noche): se queda la v1, y se probó contra una copiadora de verdad.** Patrón: spektrafilm con los filtros Y/M y la exposición de su ampliadora ajustados hasta que el gris medio sale neutro y con L\* 55, sin velo y con el blanco del papel igualado. Diferencia media de a\*b\* en la escala de grises (−4…+4 pasos):

| Caso | v1 (la de la app) | v2 (luz de copiadora) |
|---|---|---|
| Tungsteno 800 con luz de día | **1,7** | 3,0 |
| Retrato 400 con bombillo | **2,5** | 2,9 |
| Tungsteno 800 con bombillo (luz propia) | 1,6 | 1,7 |
| Retrato 400 de día (luz propia) | 2,0 | 1,9 |

- Suavizar las curvas de balance (0,15 y 0,3 en log E) no cambia la decisión: v2 mejora con Retrato 400, pero sigue peor con Tungsteno 800 de día (3,1 y 2,8 contra 1,9 y 2,2).
- Lo que sí estaba mal era el brillo con luz cruzada: corregido (ver CAMBIOS.md).
- **Corrección:** la fila de spektrafilm de la tabla de arriba (Vision3 500T "a 5500 K") no vale. spektrafilm adapta el blanco de la entrada a la luz propia de la película, así que esa fila era la película con su propia luz. Deshaciendo esa adaptación, sin corregir sale azul (b\* −40), como debe.

*2. Luz mezclada: un laboratorio real tampoco la arregla; lo que se automatiza es avisar.*
- El laboratorio y los escáneres (Frontier, Noritsu) corrigen **una vez por fotograma**. Con ventana y bombillo, la película real queda con dos colores: eso es la película, no un error. Corregir por zonas existe ([Afifi et al., WACV 2022](https://openaccess.thecvf.com/content/WACV2022/html/Afifi_Auto_White-Balance_Correction_for_Mixed-Illuminant_Scenes_WACV_2022_paper.html), una red neuronal que mezcla varios balances por píxel), pero ningún laboratorio de película puede hacerlo. Si algún día se agrega, sería un efecto "imposible", no Automático.
- Lo que sí: **detectar** la luz mezclada y decirlo. Prueba con 12 fotos: color de la luz por zona (48 zonas, píxeles claros), dispersión entre zonas en log2 de K:

| Foto | Luz | Dispersión |
|---|---|---|
| 191618 sala, solo bombillo | 2550–3090 K | 0,28 |
| 140725, 111111, 111142 día | 4460–5790 K | 0,30–0,36 |
| 185740 calle con farola, 18:57 (¿quedaba cielo de atardecer? por confirmar) | 4120–5520 K | 0,42 |
| 140600, 140448 oficina (ventana + LED) | 3020–4790 K | 0,52–0,56 |
| 202422 sala con bombillos (¿hay otra luz? por confirmar) | 1950–2930 K | 0,58 |
| 184557, 202437, 202450 calle (sodio + LED) | 2710–5760 K | 0,58–0,74 |
| 182306 atardecer (cielo + farolas) | 6780–12000 K | 0,82 |

- Umbral **provisional** 0,5: separa estas 12 según cómo las clasifiqué yo, pero 202422 y 185740 hay que confirmarlas con Alejo, y los colores de los objetos también suben la cifra (un día uniforme ya da 0,30). Hacen falta más fotos con luz conocida antes de confiar. Un error aquí solo cambia el letrero, nunca la imagen.
- En la app: "Auto · luz mezclada: cálida ~2700 K y fría ~4800 K. Elegí un punto medio; prueba Día o Noche". Las opciones Día y Noche ya son "favorecer la luz fría o la cálida".

**Cómo se hace.**
- La foto lleva `luz_rgb` (AsShotNeutral en RGB de escena), `ev100` y `luz_mezcla` (la dispersión) en su JSON (`dng2bayer.py` y el JSON que arma el teléfono).
- `bakefilm.py` hornea `gris_ref`, `gris_dia` y `gris_noche` por película.
- `Recipe` suma `lab: auto | dia | noche`. Lo mismo en `pcrender.py`; el enlace con la PC lo manda en la receta.
- Corrección: **v2, luz de copiadora** (densidad por capa antes de la tabla de copia), después de suavizar las curvas. Si eso se complica, v1 (ganancia en exposición, sin residual) como paso intermedio.
- El visor sí cambia (corregido al implementarlo): el teléfono entrega la imagen ya equilibrada, así que `FilmPreview.kt` le devuelve la luz medida por capa y aplica la misma corrección que la foto.

**Pruebas antes de darlo por bueno** (con fila en CAMBIOS, commit y push):
1. Gris de la carta bajo D65 y bajo A: neutro en Automático para las 3 películas base (a\*, b\* dentro de ±2).
2. Par real de CineStill: con Automático, el color de la pared se acerca al escaneo real (antes azul).
3. Mis fotos: Retrato 400 en la sala (202422) pasa de naranja a casi neutro; Tungsteno 800 de día (140725) deja de ser azul; de noche en la calle, casi igual que hoy.
4. Halo: sin cambios en el anillo de las farolas (el laboratorio va después del halo).
5. Teléfono contra PC: misma imagen (paridad ≤ 1 de media).

### Fase 7: iOS por sideload

- **GPU:** iOS no tiene compute shaders en OpenGL ES (solo GLES 3.0, y además obsoleto), así que hace falta **Metal**. Para no mantener dos motores, los shaders siguen escritos una sola vez en GLSL y se traducen a Metal (MSL) al compilar, con `glslang` → SPIR-V → `SPIRV-Cross`. La prueba de oro se extiende a iPhone.
- **Código compartido:** desde ahora, `engine/` se escribe en Kotlin puro, sin imports de Android (películas, horneado de LUTs, receta). En iOS se reutiliza con Kotlin Multiplatform. La UI se rehace en SwiftUI o se comparte con Compose Multiplatform; se decide en la Fase 7.
- **Captura:** AVFoundation entrega RAW Bayer (`availableRawPhotoPixelFormatTypes`) en la mayoría de iPhones. **No usar ProRAW**, que ya viene procesado (como Expert RAW de Samsung).
- **Requisitos:** compilar para iOS necesita **una Mac con Xcode**. Con un Apple ID gratis, la app firmada dura 7 días y hay que refirmarla (AltStore lo hace solo); con la cuenta de desarrollador de pago dura 1 año. En la UE también existen tiendas alternativas.
- Riesgo: es la fase más cara (otra plataforma completa). Por eso va al final y solo si la versión Android ya gusta.

### Riesgos

| Riesgo | Mitigación |
|---|---|
| ~~El Samsung no da `RAW_SENSOR` a apps de terceros~~ | **Descartado**: la cámara principal del Z Flip 7 anuncia `RAW` y nivel `FULL` (ver sección 4) |
| Solo 10 bits de RAW (blanco = 1023): las luces se recortan y el halo sale débil | Amplificar las luces recortadas en el demosaic (Fase 2). Opcional: apilar 2–4 RAW de ráfaga con distinta exposición (`BURST_CAPTURE`) |
| Nivel de negro estático = 0 (sospechoso) | Leer `SENSOR_DYNAMIC_BLACK_LEVEL` del `CaptureResult` de cada foto |
| GPU del teléfono sin buen fp16 renderizable | Poco probable en la Xclipse 950; se confirma en Fase 2. Plan B: RGBA8 con codificación log |
| Calentamiento (throttling) en batch largo en el teléfono | Para batch grande, usar la PC; en el teléfono, procesar uno por uno y pausar si sube la temperatura (`PowerManager.getThermalHeadroom`) |
| Diferencias entre GPUs | Prueba de oro con tolerancia en CI local, y el reporte de Diagnóstico de los teléfonos de amigos |
| Teléfono de un amigo sin RAW | Modo sin RAW (YUV lineal) + importar fotos; la ficha avisa que el halo es aproximado |
| Se pierde la keystore de firma | Respaldo fuera del PC; sin ella nadie puede actualizar el APK encima |

---

## 4. Setup de la PC: estado

| Pieza | Estado |
|---|---|
| Android SDK (`%LOCALAPPDATA%\Android\Sdk`), platforms 35 y 36.1, build-tools 35/36.1 | Ya estaba instalado |
| ADB 36.0.2 | Ya estaba; **agregado al PATH del usuario** y `ANDROID_HOME` definido (abrir una terminal nueva para que lo vea) |
| CUDA 12.9 + RTX 5060 Ti (driver 610.88) | Instalado (opcional ahora) |
| Python 3.11.9 | Instalado; `py -3.11` funciona. El alias `python` de la Microsoft Store lo tapa (se puede desactivar en Configuración → Apps → Alias de ejecución) |
| JDK | Android Studio trae JBR 25 en `C:\Program Files\Android\Android Studio\jbr`; `JAVA_HOME` del usuario apunta ahí. Java 8 sigue primero en el PATH, pero Gradle usa `JAVA_HOME` |
| Android Studio 2026.2.3 | Instalado con winget (`Google.AndroidStudio`) |
| Build | Gradle 9.9.4 (wrapper), AGP 9.5.3 con Kotlin integrado, compileSdk 36, minSdk 31, sin dependencias externas |
| Python | `.venv/` con numpy, rawpy y pillow para `tools/dng2bayer.py` |

### Pasos en el teléfono (Samsung)

1. Ajustes → Acerca del teléfono → Información de software → tocar **Número de compilación** 7 veces.
2. Ajustes → **Opciones de desarrollador** → activar **Depuración USB**.
3. Conectar con un cable **de datos** (no solo de carga); si pregunta el modo USB, elegir "Transferir archivos".
4. Aceptar el aviso **"¿Permitir depuración USB?"** (marcar "Permitir siempre desde este equipo").
5. En una terminal nueva: `adb devices` debe mostrar el teléfono como `device` (si dice `unauthorized`, falta el paso 4).

Si no aparece: revisar el Administrador de dispositivos; instalar el Samsung Android USB Driver; o usar **Depuración inalámbrica** (Opciones de desarrollador → Depuración inalámbrica → Vincular con código → `adb pair IP:PUERTO` y luego `adb connect IP:PUERTO`).

### Consultas del dispositivo

```powershell
adb shell getprop ro.product.model
adb shell getprop ro.soc.model
adb shell getprop ro.build.version.release
adb shell "dumpsys media.camera | grep -A1 -E 'availableCapabilities|supportedHardwareLevel|colorFilterArrangement|pixelArraySize|whiteLevel'"
adb shell "dumpsys SurfaceFlinger | grep -i Xclipse"
```

### Resultado (2026-12-16, teléfono conectado por USB)

| Dato | Valor |
|---|---|
| Modelo | Samsung Galaxy Z Flip 7, SM-F766B |
| SoC / GPU | Exynos 2500 (s5e9955) / **Samsung Xclipse 950** (arquitectura AMD RDNA) |
| Android | 17 (API 37) |
| Cámara principal (id 0, trasera) | Nivel **FULL**, capacidades incluyen **RAW**, `MANUAL_SENSOR`, `BURST_CAPTURE` |
| RAW de la principal | **4080 × 3060 (12,5 MP)**, Bayer **GRBG**, **10 bits** (blanco 1023), sensor 8,16 × 6,12 mm, focal 5,4 mm |
| Otras cámaras | Ultra gran angular y frontales: RAW sí, pero nivel LIMITED |

**DNG del modo Pro de Samsung: NO sirven como RAW real** (revisado con `tools/dnginfo.py`, 3 fotos de exterior, 2026-12-16):
- `PhotometricInterpretation = LinearRaw`, 3 canales de 12 bits: ya vienen demosaiceados, no es mosaico Bayer.
- Usan todos los códigos por igual (un sensor de 10 bits leído una sola vez y escalado a 12 usaría solo múltiplos de 4) y hay valores por encima del nivel de blanco declarado (4245 > 4095). Eso indica procesamiento: reducción de ruido y/o mezcla de varias tomas, igual que Expert RAW.
- El `NoiseProfile` es sintético (S = 1,5e-4, O = 0, igual en los 3 canales).
- Conclusión: el Bayer real se obtiene **solo con captura propia por Camera2 `RAW_SENSOR`** (modo `capture` de la app). Los DNG `LinearRaw` de otras apps se aceptan solo como importación de respaldo: se tratan como RGB lineal y se saltan el demosaic.

**Captura propia por Camera2 `RAW_SENSOR`: Bayer real, una sola toma** (modo `capture`, 2026-12-16):
- `CFA (mosaico Bayer)` sin compresión, GRBG, 10 bits (blanco 1023, se usan los 1024 valores). El ruido de sombras coincide con el perfil de una sola toma (ratio 0,75–1,34).
- Probado en el motor del teléfono (44 ms de GPU). Cosas que hubo que manejar, y que la app debe hacer en el shader:
  - **Sombreado del lente** (`OpcodeList2` GainMap, 4 mapas 17×13, uno por posición del CFA, ganancia de hasta 5,8× en las esquinas): sin él, esquinas oscuras y tintes. Ya se aplica en el shader del demosaic; `dng2bayer.py` solo lo exporta. En la app sale de `LENS_SHADING_MAP` del `CaptureResult`.
  - **Recorte de luces**: el verde satura primero y el cielo sale magenta. Arreglado en el shader limitando a `clip_white`.
  - **Matriz de color**: LibRaw deja `rgb_xyz_matrix` vacía para DNG de teléfono, así que se lee `ColorMatrix1/2` directo de las etiquetas (se usa la de D65).
  - **Orientación**: el sensor está a 90°; la app debe rotar al guardar.
- El nivel de negro dinámico y el blanco del `CaptureResult` vienen `null` en este teléfono; se usan los estáticos.

**Bracket de luces** (2026-12-16, 4 fotos con la cámara de la app):
- **De día, afuera, la exposición automática ya protege las luces:** el normal no satura nada (p99,9 en 310–400 de 1023, ~1,3 EV de margen). El frame corto choca con la exposición mínima (0,085 ms), así que solo queda ~0,6 EV más corto. No hace falta más.
- **Interior con ventana:** el normal satura un 9 %; el corto (−3,5 EV) satura un **0 %**. La fusión recupera las nubes y los cables del cielo.
- La relación entre frames se calcula de tiempo × ISO del EXIF (la ISO del corto puede diferir: 76 contra 46–76).
- Atardecer (18:10–18:31): el normal satura 0,01–0,22 % (solo luces); el corto aún satura 0,00–0,02 % en el centro de las farolas. Ahí queda blanco, como debe. Fusión solo de intensidad: ver item 8 arriba.
- Cuesta ~12 ms más de subida + demosaic en el teléfono (dos texturas Bayer).

Consecuencias: Fase 0 de RAW resuelta (no hace falta Camera2 Probe); el presupuesto de 12 MP de la sección 1 es exactamente el caso real; la GPU es de gama alta, así que la vista previa en vivo a resolución de pantalla es realista. La depuración USB ya funcionaba sin instalar driver de Samsung.

## Fuentes

- Newson, Delon, Galerne (2017), *Realistic film grain rendering* — modelo booleano y Monte Carlo en GPU.
- Zhang et al. (2023), *Film grain rendering and parameter estimation*, ACM TOG (SIGGRAPH) — estadística del mismo modelo, hasta 10⁶× más rápido.
- Marius Bjørge (ARM), *Bandwidth-efficient rendering*, SIGGRAPH 2015 — blur dual-Kawase para GPUs móviles.
- Jimenez (2014), *Next generation post processing in Call of Duty: Advanced Warfare* — bloom con pirámide de mipmaps.
- Malvar, He, Cutler (2004), *High-quality linear interpolation for demosaicing of Bayer-patterned color images*.
- spektrafilm (A. Volpato), GPL-3.0 — https://github.com/andreavolpato/spektrafilm
