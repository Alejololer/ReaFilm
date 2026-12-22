# ReaFilm contra la película real (21-12-2026)

Pregunta: ¿cada película de ReaFilm se parece a la película de verdad que imita? La IA solo mide; **el veredicto es de Alejo** (columna vacía al final).

## Ojo antes de leer los números

- **Las referencias son escaneos de laboratorio**, cada uno con su escáner y su edición. ReaFilm simula una **copia en papel** (Kodak Endura). Una diferencia de contraste, de negros o de saturación puede venir de escaneo contra copia, no de la película.
- **Fotos reales y nuestras son escenas distintas.** Por eso, en las fotos publicadas se da el rango entre autores y se dice si caemos **dentro o fuera**, no si "es igual".
- De día solo tenemos fotos **nubladas**; la mayoría de referencias de día son con sol.

## 1. Misma escena, sin escaneo: ReaFilm contra spektrafilm

spektrafilm es el modelo espectral completo del que salen nuestros datos de película. Revelé con los dos motores la misma carta de colores (24 parches, luz de día D65 y bombillo A) y dos fotos tuyas (día 140725 y noche 202450), sin grano ni halo y con el mismo papel. Diferencia de color ΔE2000: menos de 1 no se ve, 2–3 se nota lado a lado, más de 5 se ve claro.

| Película | Escena | ΔE tal cual (mediana / p95) | Gris medio L\* nuestro / spektrafilm | ΔE con el mismo brillo y gris | Saturación nuestra / spektrafilm |
|---|---|---|---|---|---|
| Retrato 400 (Portra 400) | carta, día | 7,8 / 12,0 | 54,7 / 48,8 | 5,5 / 11,0 | 0,76× |
| | carta, bombillo | 8,9 / 13,2 | 51,3 / 44,0 | 6,7 / 13,1 | 1,06× |
| | foto día / noche | 7,0 / 6,5 | — | — | — |
| Oro 200 (Gold 200) | carta, día | 7,3 / 12,3 | 54,7 / 48,8 | 5,2 / 9,2 | 0,71× |
| | carta, bombillo | 7,8 / 12,8 | 50,8 / 44,5 | 6,9 / 13,4 | 1,04× |
| | foto día / noche | 7,1 / 6,6 | — | — | — |
| Tungsteno 800 (Vision3 500T / CineStill) | carta, día | 16,9 / 24,8 | 57,1 / 48,8 | 9,1 / 17,8 | 0,69× |
| | carta, bombillo | 19,0 / 26,4 | 53,6 / 43,5 | 9,4 / 16,0 | 0,99× |
| | foto día / noche | 15,1 / 12,9 | — | — | — |

Qué dicen estos números:
- **Brillo:** imprimimos el gris medio ~6 L\* más claro que spektrafilm. Es la elección de exposición de la copia, no la película; se corrige con un número.
- **Balance de gris:** spektrafilm equilibra todas las películas para luz de día. Nosotros equilibramos Tungsteno 800 para bombillo, a propósito (así se ve CineStill real: neutra de noche, azul de día). Eso explica la mayor parte del ΔE de Tungsteno.
- **Actualización (21-12, acopladores entre capas):** la saturación contra spektrafilm pasó de 0,70 a 1,02 (Retrato 400, día), de 0,61 a 0,87 (Tungsteno 800, bombillo) y de 0,72 a 1,08 (Tungsteno 800, día). La tabla de arriba y los dos puntos que siguen son de antes de ese arreglo.
- **Lo que queda después de igualar brillo y gris** (ΔE 5–7; 9 en Tungsteno) es color de verdad. Lo más claro: **de día salimos ~25–30 % menos saturados que spektrafilm**; con bombillo, igual. Los parches que más se alejan son verde (14), magenta (17) y cian (18).
- **¿Cuál tiene razón?** Esto no lo dice. Retrato 400 real es una película poco saturada, y nuestra saturación cae dentro del rango de los escaneos reales (tabla 2). Es una pista para revisar la matriz de capas con luz de día, no un error confirmado.

## 2. Fotos publicadas, escenas distintas

Medido en las fotos completas, reducidas a 1200 px. **Croma:** saturación mediana. **Tinte de grises:** a\* (+ magenta / − verde) y b\* (+ amarillo / − azul) en zonas claras y casi neutras (nubes, paredes, asfalto iluminado). **Negro:** L\* del 1 % más oscuro. **Quemado:** % de píxeles al blanco.

| Película | Fuente | Croma | Tinte a\* | Tinte b\* | Negro L\* | Quemado % | ¿Dentro del rango real? |
|---|---|---|---|---|---|---|---|
| Portra 400 | 6 fotos reales (emulsive) | 3,0–23,1 | 0,3–4,9 | −2,3–3,6 | 0,8–4,1 | 0 | — |
| Retrato 400 | 3 fotos tuyas de día | 3,0–8,8 | 0,1–2,2 | −1,2–6,5 | **6,0–9,4** | 0–1,4 | Croma y tinte sí. **Negros más lavados.** Quemado apenas por encima |
| CineStill 800T | 13 fotos reales (35mmc, emulsive) | 2,6–21,1 | −1,6–4,9 | −6,9–6,0 | 0,6–11,2 | 0–0,3 | — |
| Tungsteno 800 | 4 fotos tuyas de noche | 6,8–10,4 | **−6,5–−3,5** | −6,9–4,0 | 5,7–6,2 | 0 | Croma, b\* y negro sí. **Grises de noche más verdes que cualquier referencia** |

Medidas de antes que siguen valiendo (ver [CAMBIOS.md](CAMBIOS.md)):
- **Halo de CineStill:** rojo menos verde alrededor de las farolas, +36 a +79 niveles en las referencias reales. Nuestro halo se calibró al principio contra eso (×7, rodilla 2×); desde el 21-12 usa el valor físico y la energía de las luces recortadas (sección 2b).
- **Grano:** sale de la granularidad RMS de las hojas técnicas de Kodak. Es la parte más medible y la que menos depende del escaneo.

## 2b. El único par público RAW + película de la misma escena (21-12)

**¿Existe un estudio con RAW descargable y la película de la misma escena?** Casi no:
- **EPFL, [arXiv 2411.15967](https://arxiv.org/abs/2411.15967)** ("CNNs for Style Transfer of Digital to Film Photography"): 41 pares Sony A7 + Nikon F3 con **CineStill 800T**, mismo trípode. Dicen que publican el dataset, pero en su repositorio ([sillystill](https://github.com/mikasenghaas/sillystill)) el enlace dice "aún no disponible". Solo hay **un par** en el repo: `table_cafe_digital.ARW` + `table_cafe_film.JPG` (32 MB, sin licencia: queda solo local en `samples/pares/`, nunca en el repo ni en el APK).
- [DigitalFilm_dataset](https://huggingface.co/datasets/Richards-Sheehy-sudo/DigitalFilm_dataset) (Hugging Face): fotos de película **sin pareja** y sin RAW (para CycleGAN). No sirve.
- Para Portra, Gold, Phoenix, Purple, Redscale y B/N no hay pares públicos.

**Resultado con el par (Tungsteno 800 contra CineStill 800T real, mismo brillo):**
- **Actualización (21-12): arreglado.** Sin ×7 ni umbral y con la energía real de las luces recortadas, el halo en los bordes con sol de este par bajó de +16,5 a **+3,7 niveles** (+0,3 lejos), y las farolas siguen en +26 a +41. Lo que sigue, hasta el final de la sección, describe el motor anterior.
- **Halo: falla clara (motor anterior).** Con sol, nuestro revelado pone bandas naranjas gruesas alrededor de todo borde iluminado (mesa, sillas), con una línea oscura entre el objeto y el resplandor. La película real **no muestra halo visible** en esos mismos bordes. Medido como rojo menos verde junto a los bordes brillantes, contra el mismo revelado con halo 0: **+16,5 niveles** nuestro.
- **Color:** no se puede comparar con este par. El laboratorio equilibró el escaneo (CineStill de día sale azul sin corrección y este escaneo es cálido), y los autores solo igualaron el brillo.

**Intento de arreglo (umbral del halo, la rodilla 2×), sin éxito.** Medido igual de día (par) y de noche (farolas de 202450, 185740, 185817), halo agregado contra halo 0:

| Variante | Bordes con sol (debería ser ~0) | Anillo de farolas (hoy +26…+27, queremos que quede) | Tinte lejos de las luces |
|---|---|---|---|
| Actual (fuerza 1, rodilla 2×) | +16,5 | +26,2…+27,2 | +0,3…+1,7 |
| Rodilla 4× | +8,2 | +9,7…+13,7 | ≤ +0,2 |
| Rodilla 8× | +2,9 | +1,5…+6,6 | 0 |
| Rodilla 16× | +0,5 | 0…+2,5 | 0 |
| Fuerza 0,5 | +12,2 | +18,7…+20,8 | ≤ +1,0 |

El halo del sol y el de las farolas bajan juntos (siempre ~0,6 a 1): ningún umbral ni fuerza separa uno del otro. **Causa:** el ×7 se calibró con farolas que el RAW del teléfono recorta (10 bits); al perder cuánto más brillan realmente, la farola y una mesa al sol se ven parecidas al motor. **Arreglo de verdad (más grande, no ahora):** recuperar la energía real de las luces recortadas (más disparos cortos en el bracket, o reconstruir el núcleo recortado) y volver a la fuerza física sin ×7. Mientras tanto, con sol, bajar el control Halo en Tungsteno 800 y Fénix 200.

## 3. Películas sin referencia todavía

Hay que bajar fotos reales (3–5 por película, de autores distintos). Fuentes encontradas:

| Nuestra película | Película real | Qué dicen las reseñas | Fuentes |
|---|---|---|---|
| Oro 200 | Kodak Gold 200 | Cálida, mejor con sol; aguanta nublado e interiores | [Amateur Photographer](https://amateurphotographer.com/review/kodak-gold-200-review-a-truly-classic-35mm-film/), [Analog.cafe](https://analog.cafe/r/kodak-gold-film-review-chsw), [Cultured Kiwi](https://www.culturedkiwi.com/?p=8964) |
| Fénix 200 | Harman Phoenix 200 | Sin capa antihalo, poco rango. **Una reseña dice que su halo es amarillo, no rojo; nuestra ficha dice "halos rojos". Hay que verlo en las fotos.** | [35mmc](https://www.35mmc.com/01/12/2023/news-harman-photo-introduces-phoenix-iso-200-colour-film-made-from-scratch-in-the-uk), [Substack de Raufan](https://notmegapixels.substack.com/p/take-and-test-on-harmans-phoenix-de5) |
| Púrpura | LomoChrome Purple | Verdes → morados, sobre todo con sol; con nublado el follaje queda oscuro y turbio (coincide con nuestra ficha) | [Richard Haw](https://richardhaw.com/2022/12/03/review-lomography-lomochrome-purple-100-400/), [Casual Photophile](https://casualphotophile.com/2022/06/13/lomography-lomochrome-purple-review/), [schneidan](https://schneidan.com/?p=6591) |
| Redscale | Lomography Redscale XR | Rojo-naranja-amarillo; con más exposición, más normal y amarillo | [Phoblographer](https://www.thephoblographer.com/?p=118602), [Unique Photo](https://www.uniquephoto.com/photoinsider/lomography-redscale-xr-film-review), [35mmc noche](https://35mmc.com/30/01/2025/lomography-redscale-xr-at-night-how-to-create-a-gloomy-cinematic-look) |
| B/N filtro rojo | B/N pancromática + filtro rojo 25 | Cielo azul casi negro solo con cielo despejado; con bruma el efecto baja | [35mmc, Delta 100 + R25](https://www.35mmc.com/?p=50093), [PetaPixel, SFX](https://petapixel.com/2026/10/02/ilford-sfx-is-a-superpanchromatic-film-that-works-wonders-with-a-red-filter/) |
| Azul imposible | ninguna (inventada) | No hay contra qué comparar | — |

## 4. Veredicto de Alejo

Primero a ciegas (filtro / ReaFilm / película real, recortes comparables), después lado a lado con los criterios de [PLAN.md](PLAN.md) (color, grises, sombras, luces, grano, halo, niebla).

| Película | ¿Cuál era la real? | ¿Se parece? | Qué la delata |
|---|---|---|---|
| Retrato 400 | | | |
| Tungsteno 800 | | | |
| Oro 200 | | | |
| Fénix 200 | | | |
| Púrpura | | | |
| Redscale | | | |
| B/N filtro rojo | | | |
