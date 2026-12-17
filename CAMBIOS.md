# Registro de ajustes de imagen

Cada atajo, mejora o ajuste que cambia cómo se ven las fotos. Si algo empieza a salir mal, aquí está qué se cambió, por qué y cómo volver.

- **Volver atrás:** `git revert <commit>` deshace un cambio sin tocar los demás. Para ver una foto como era antes: `git checkout <commit>` y luego `.\tools\bench.ps1 -Name <foto> -Film <id>`.
- **Tipo:** `atajo` = aproxima algo para ir más rápido (el modo Extra Pro lo apaga); `mejora` = corrige un error o acerca a la película real; `ajuste` = un valor elegido a ojo o estimado.
- **Fotos de prueba** (solo en esta PC, no en el repo): día `foto_20261216_111142`, ventana `111111`, atardecer con farolas `183151`, letrero verde `182306`.

## Antes del registro (16-12-2026, sin commit propio)

Todo esto está en el commit inicial. No hay commits por separado; para revertir uno hay que deshacerlo a mano.

| Tipo | Qué | Por qué / efecto visible | Versión exacta (Extra Pro) |
|---|---|---|---|
| atajo | Física espectral horneada en LUT 33³ por película | ΔE2000 medio 0,06–0,17, máximo ≤ 0,83 en las 8 películas | LUT 65³ o cálculo espectral directo |
| atajo | Grano estadístico (gaussiano por capa) en vez de cristal por cristal | Igual mientras el píxel sea más grande que el cristal | Poisson / modo cristal |
| atajo | Halo con pirámide Dual-Kawase en vez de kernel exacto | Anillo quizá algo más suave; sin medir contra FFT | Kernel exacto con FFT |
| atajo | fp16 en la GPU | Bandas mínimas que el grano tapa | fp32 |
| atajo | Fusión HDR sin alinear los 2 disparos | Bordes dobles si la mano se mueve; no se vio en las pruebas | Alineación |
| mejora | Demosaic Malvar-He-Cutler (antes bilineal) | Bordes más nítidos, sin franjas. Cerca de lo quemado vuelve a bilineal porque MHC dejaba un borde punteado | — |
| mejora | Corrección de sombreado del lente (GainMap del DNG) en el shader | Esquinas parejas | — |
| mejora | Recorte de luces: si un canal satura, los otros se limitan al blanco | El cielo quemado salía rosado, ahora sale blanco | Reconstrucción de luces |
| mejora | Curvas con balance de gris neutro (`neutral_balance`) | El gris salía azul en sombras y amarillo en luces | — |
| mejora | Halo solo por exceso sobre lo local, `max(h − e, 0)` | Antes teñía toda la foto (+14 de rojo en la pared con Fénix); ahora la pared cambia ≤ 2 niveles | — |
| ajuste | Grano por película (RMS): Portra 10, Gold 12 (de PGI); Tungsteno 11, Fénix 16, Púrpura 14, Redscale 13, B/N 14 | Estimados ("est.") salvo Portra y Gold | — |
| ajuste | Halo por película: antihalo fuerte 0,01 / débil 0,04 / ninguno 0,25 hacia la capa roja; radio 400 µm | Valores físicos aproximados, sin referencia real | — |
| ajuste | Púrpura, Redscale, B/N rojo y Azul imposible: solo cambia la matriz de capas | Curvas y revelado de la película base, resultado predecible | — |

## Fotos de atardecer (16-12-2026)

| Tipo | Qué | Por qué / efecto visible | Versión exacta (Extra Pro) |
|---|---|---|---|
| mejora | Fusión HDR solo de intensidad: el color de la luz quemada sale del disparo normal y el corto solo da cuánto más brilla (suma 3×3) | Quitó un anillo de puntos amarillos y verdes alrededor de las farolas: en el borde de la lámpara el corto tiene ~15–20 DN de ruido ×16, y la farola parpadea a 60 Hz (relación 13 en vez de 16–17). **Costo:** un neón o letrero de color quemado sale blanco | Color del corto donde tiene señal (siguiente commit) |
| atajo | Color a ¼ de resolución (luminancia del píxel, color del nivel 2 de la pirámide) | Quita el ruido de color del sensor con ISO alto (la película no lo tiene). De día no se ve corrimiento en bordes finos. +5 ms. **No es física**: es un arreglo del sensor, no de la película | Reducción de ruido de color que conserve el borde, o color a resolución completa |
| ajuste | Halo fuerza 1 (valor por defecto) | Con fondo oscuro da un resplandor naranja-rojo visible; con 2 se ve exagerado. Sin referencia de película real | — |

## Desde el registro

(cada entrada con su commit)

| Commit | Tipo | Qué | Por qué / efecto visible | Versión exacta (Extra Pro) |
|---|---|---|---|---|
| 6226ccb | mejora | Fusión HDR: el color de la luz quemada sale del disparo corto **solo si tiene señal** (canal más débil del promedio 3×3 entre 0,05 y 0,15 del blanco); si no, blanco | Un neón o un cielo quemado vuelven a tener color; el borde de una farola (~15–20 DN, sesgado por el corte en negro) sigue blanco y sin puntos. Probado: farola 183151 sin puntos, letrero 182306 igual, cielo 111111 igual (223 contra 222). +1 ms | — |
| *Color de luces quemadas siempre del disparo corto* | mejora | Se quita el umbral de señal del commit anterior: dentro de lo quemado el color siempre sale del promedio 3×3 del disparo corto; el ruido lo limpia el color a ¼ que corre después | Con el umbral, una caja de luz verde (foto 184557, verde en el RAW) salía blanca con parches amarillos de borde duro: mirar el canal más débil blanqueaba todo letrero saturado, y mirar el más fuerte dejaba el borde entre blanco y color. Ahora la caja sale amarilla pareja con centro blanco, que es lo que hace la película con un verde ~20× sobreexpuesto (la capa roja también se expone y rojo + verde da amarillo en la copia). La farola sigue sin puntos y el cielo de la ventana no cambia (223,6 contra 223,0). **Duda:** el RAW→espectro suave puede exagerar cuánto ve la capa roja de un LED verde estrecho; comparar con spektrafilm o con fotos reales de neón | — |
| *Halo: comparar contra el promedio local, no contra el píxel* | mejora | El exceso que reexpone la capa roja es `halo − promedio local (nivel ¼)` en vez de `halo − píxel` | Con ISO alto, la mitad de los píxeles de una sombra pareja quedaban bajo su propio promedio por ruido y recibían rojo extra: un velo rojo-morado en todas las sombras. Fotos sin vidrio 185740 (ISO 731) y 185817 (ISO 2427), halo 1 contra 0: lejos de las luces +5,1 → +2,2 de rojo, en zonas oscuras +11,7 → +5,3; lo que queda es halo real de bordes medio claros. El resplandor cálido de la farola no cambia. Probé antes recortar los niveles gruesos de la pirámide: no cambió nada y lo deshice | — |
| *Color a 1/16 en zonas planas, a 1/4 en bordes de color* | mejora | El color de cada píxel sale del nivel 1/16 de la pirámide donde su cromaticidad coincide con la del nivel 1/4 (diferencia relativa < 0,06–0,18); en bordes de color reales se queda el 1/4. Una lectura de textura más | En las esquinas, la corrección de sombreado (hasta ~5×) dejaba el ruido de color a 1/4 como manchas amarillentas de 10–30 px, que la película no tiene (foto de prueba 191618, pared con grano y halo apagados: ruido de color en la esquina 9,3 → 3,0, a escala de mancha 4,8 → 2,7). Con solo el nivel 1/16 la línea amarilla de la calle (111142) salía desteñida; con la mezcla queda tan saturada como antes. GPU ≈ 52 ms por foto | Color por píxel con eliminación de ruido real (p. ej. filtro guiado o NLM) |
| *Exposición: la de la cámara, no un fotómetro propio* | ajuste | `gain` fijo = 1,85 (la ganancia típica de día) en vez de medir la media geométrica de la escena → 0,18 | De noche el fotómetro propio medía el cielo negro y subía hasta 12× (+2,7 EV sobre lo que eligió la cámara): farola, cielo y edificios iluminados quemados, fotos inservibles (lo notó Alejo en la votación 2b). Ahora la noche se ve de noche, como en el JPEG del teléfono; de día casi no cambia (antes 1,6–2,0). Fotos 202437, 202440, 202422, 111142 | Exposición calibrada por teléfono (y compensación manual en la UI) |
| *Matriz de color según la luz de la escena* | mejora | `dng2bayer.py`: la matriz XYZ→cámara se interpola entre ColorMatrix1 (D65) y ColorMatrix2 (iluminante A) en 1/CCT, con la CCT sacada de AsShotNeutral (procedimiento DNG); antes siempre la de D65 | Bajo bombillos (sala 202422, ~3016 K, peso D65 0,09) el piso de madera pasó de rosado a beige; los árboles bajo farolas LED (~3800–4000 K) casi no cambian. De día (111142, ~4936 K, peso D65 0,75) cambia poco | — (es la calibración exacta del DNG) |
| *Sin recorte de colores negativos antes de la película* | mejora | `demosaic.comp`: la escena en sRGB lineal ya no se recorta en 0; los negativos llegan a la matriz de capas y `finish.comp` recorta la exposición de cada capa (como ya hacía) | Los colores saturados (hojas con LED, piso naranja con bombillos) quedan fuera de sRGB con un canal negativo: 26–39 % de los píxeles iluminados perdían su azul (202422, 202440, 202450). Ahora el piso sale naranja como en la realidad (igual que el JPEG del teléfono). Los árboles seguían amarillos: otra causa (ver la fila siguiente) | — |
| *Matriz de capas ajustada con reflectancias realistas* | mejora | `bakefilm.py`: la matriz sRGB lineal → exposición de cada capa se ajusta por mínimos cuadrados (error relativo) sobre 3000 reflectancias plausibles (bandas gaussianas + bordes, en [0,01; 0,95]) bajo luces de 2700 a 7500 K; antes salía de una base RGB→espectro de curvatura mínima. Rehorneadas las 8 películas | La base vieja tenía lóbulos negativos (−0,8 a 680 nm): una hoja exponía la capa roja de más y la azul 2,5× de menos, y los verdes salían amarillo-oliva incluso de día. Hoja sintética, Portra: capa azul 0,089 → 0,163 (real 0,229), roja 0,363 → 0,324 (real 0,306). Césped con Portra a D65: (79,75,31) → (70,91,54); con Vision3 500T bajo LED 4000 K: (76,75,30) → (62,97,66), verde azulado como en las referencias reales de CineStill de noche. **Pendiente:** verificar en las fotos reales (el render se interrumpió) y que la tabla de copia siga dentro de ΔE | Espectro por píxel con una tabla de upsampling espectral (p. ej. Jakob–Hanika) en el modo Extra Pro |
