# ReaFilm

App Android que revela fotos RAW como si fueran película: halo, grano de nubes de tinte, curvas de cada capa y copia en papel, simulados en la GPU del teléfono (unos 60 ms de GPU por foto de 12 MP). Es un prototipo personal.

- **Presets:** 8 películas incluidas y los tuyos. En **Personalizado** eliges cualquier película y mueves 5 controles. La luz (automática, de día o de noche) está en Ajustes.
- **Disparo seguido:** unas 2,5 fotos por segundo en un Z Flip 7; una cola las revela de una en una y sigue donde quedó si se cierra la app.
- **Ajustar después:** las últimas 5 fotos se vuelven a revelar desde el RAW.
- **Cristal por cristal (beta):** simula cada cristal de plata; más de un minuto por foto.
- **Galaxy Z Flip:** visor y cuenta atrás en la pantalla externa; modo mesa y visor de cintura a medio doblar; selfie con el teléfono cerrado. Con la pantalla externa en uso, mostrar la palma inicia una cuenta de 3 segundos.
- **Mezclar dos fotos** en una sola (doble exposición), temporizador, disparo con el volumen y copia de los RAW a Descargas.
- **Revelar en la PC:** por Wi-Fi o cable, de una en una o por lotes, sin pasar por internet.

## Instalar

Android 10 o superior, con una cámara trasera que entregue RAW a las apps. Probada solo en un Galaxy Z Flip 7.

Descarga el APK desde [Releases](https://github.com/Alejololer/ReaFilm/releases/latest) y ábrelo en el teléfono; Android pedirá permiso para instalar apps de esa fuente. Para compilarlo tú:

```powershell
.\gradlew.bat :app:assembleRelease
```

El APK queda en `app\build\outputs\apk\release\app-release.apk`.

## Revelar en la PC

Windows, Python 3.11 y una GPU con OpenGL 4.3.

```powershell
py -3.11 -m venv .venv
```
```powershell
.\.venv\Scripts\python.exe -m pip install -r tools\requirements.txt
```

Abre `ReaFilm-PC.bat`, escanea el QR con la cámara normal del teléfono y toca **CONECTAR LA APP**. Con depuración USB, basta con conectar el cable antes de abrirlo. La conexión es HTTP con un código secreto, pensada para la red de tu casa.

## Cómo está hecho

Los shaders de `app/src/main/assets/shaders` son los mismos en el teléfono y en la PC. [PLAN.md](PLAN.md) explica el diseño, [CAMBIOS.md](CAMBIOS.md) registra cada ajuste de imagen con su medición y [COMPARACION.md](COMPARACION.md) lo compara con película real y con spektrafilm, incluido lo que todavía falla.

## Privacidad

La app pide cámara y red (la red, solo para tu PC). La detección de la palma corre en el teléfono y no guarda nada; MediaPipe envía estadísticas de uso a Google por defecto y aquí ese código está excluido (`app/src/main/kotlin/sinTelemetria`).

## Licencia y créditos

Código bajo [GPL-3.0](LICENSE).

Detección de la palma: [MediaPipe](https://github.com/google-ai-edge/mediapipe) y LiteRT, de Google, Apache 2.0.

Perfiles de película: [spektrafilm](https://github.com/andreavolpato/spektrafilm), de Andrea Volpato, CC BY-SA 4.0. Los datos horneados en `app/src/main/assets/films` derivan de ellos y conservan esa licencia.
