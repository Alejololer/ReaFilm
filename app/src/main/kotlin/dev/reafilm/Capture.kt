package dev.reafilm

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ExifInterface
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import android.view.SurfaceHolder
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit.SECONDS

/** Main back camera with RAW. Each shot is a 2-frame RAW burst: the auto-exposed frame plus a frame 4 EV shorter
 *  (`<name>_short.dng`) that keeps lamps and sky unclipped, for the halation. The auto-exposed frame also yields the
 *  phone's own processed JPEG (`<name>.jpg`), the input a filter app would get: Phase 2b compares against it. Blocking calls: use a worker thread.
 *  adb (no UI): adb shell am start -n dev.reafilm/.MainActivity --es mode capture */
class Capture(private val ctx: Context) {
    private val dir = ctx.getExternalFilesDir(null)!!
    private val cm = ctx.getSystemService(CameraManager::class.java)
    val id: String = cm.cameraIdList.first { id ->
        val c = cm.getCameraCharacteristics(id)
        c.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_BACK &&
            c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)!!
                .contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)
    }
    private val ch = cm.getCameraCharacteristics(id)
    private val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
    private val rawSize = map.getOutputSizes(ImageFormat.RAW_SENSOR).maxBy { it.width * it.height }

    /** 4:3 preview, at most 1440 wide (sensor orientation, i.e. landscape). */
    val previewSize: Size = map.getOutputSizes(SurfaceHolder::class.java)
        .filter { it.width * 3 == it.height * 4 && it.width <= 1440 }.maxBy { it.width }

    private val thread = HandlerThread("cam").apply { start() }
    private val h = Handler(thread.looper)
    private val exec = Executor { h.post(it) }
    private val raw = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 3)
    private val images = ArrayBlockingQueue<Image>(3)
    private val jpegSize = map.getOutputSizes(ImageFormat.JPEG).maxBy { it.width * it.height }
    private val jpeg = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 2)
    private val jpegs = ArrayBlockingQueue<Image>(2)
    private var yuv: ImageReader? = null
    private var cam: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    @Volatile private var last: TotalCaptureResult? = null   // latest preview result: the auto-exposure values

    init {
        raw.setOnImageAvailableListener({ it.acquireNextImage()?.let(images::offer) }, h)
        jpeg.setOnImageAvailableListener({ it.acquireNextImage()?.let(jpegs::offer) }, h)
    }

    /** Opens the camera and starts the preview on [preview] (or on a dummy reader when driven by adb). */
    fun open(preview: Surface?) {
        val target = preview ?: ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 4).also {
            it.setOnImageAvailableListener({ r -> r.acquireLatestImage()?.close() }, h); yuv = it
        }.surface
        val camQ = ArrayBlockingQueue<Any>(1)
        cm.openCamera(id, exec, object : CameraDevice.StateCallback() {
            override fun onOpened(c: CameraDevice) { camQ.offer(c) }
            override fun onDisconnected(c: CameraDevice) { c.close(); camQ.offer("desconectada") }
            override fun onError(c: CameraDevice, e: Int) { c.close(); camQ.offer("error $e") }
        })
        val c = camQ.poll(5, SECONDS) as? CameraDevice ?: error("no se pudo abrir la cámara")
        cam = c
        val sessQ = ArrayBlockingQueue<Any>(1)
        c.createCaptureSession(SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            listOf(OutputConfiguration(raw.surface), OutputConfiguration(jpeg.surface), OutputConfiguration(target)), exec,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) { sessQ.offer(s) }
                override fun onConfigureFailed(s: CameraCaptureSession) { sessQ.offer("sesión RAW+JPEG+preview no soportada") }
            }))
        val s = sessQ.poll(5, SECONDS) as? CameraCaptureSession ?: error("sin sesión")
        session = s
        val req = c.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(target)
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }
        s.setRepeatingRequest(req.build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) { last = res }
        }, h)
    }

    /** Takes the 2-frame burst and writes `<name>.dng` + `<name>_short.dng`. Returns a short report. */
    fun shoot(name: String): String {
        val c = cam ?: error("cámara cerrada")
        val s = session ?: error("cámara cerrada")
        val ae = last ?: error("la exposición automática aún no arranca")
        val exp = ae.get(CaptureResult.SENSOR_EXPOSURE_TIME)!!
        val iso = ae.get(CaptureResult.SENSOR_SENSITIVITY)!!
        val minExp = ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)!!.lower

        val normal = c.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(raw.surface); addTarget(jpeg.surface)
            set(CaptureRequest.JPEG_QUALITY, 95.toByte())   // no JPEG_ORIENTATION: same sensor orientation as the RAW
        }
        // ponytail: fixed -4 EV; a night scene with bare bulbs may want -6 EV (adaptive bracket if halos still clip)
        val short = c.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(raw.surface)
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            set(CaptureRequest.SENSOR_EXPOSURE_TIME, maxOf(exp / 16, minExp))
            set(CaptureRequest.SENSOR_SENSITIVITY, iso)
        }
        images.clear(); jpegs.clear()
        val results = ArrayBlockingQueue<TotalCaptureResult>(2)
        s.captureBurst(listOf(normal.build(), short.build()), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) { results.offer(res) }
        }, h)
        val res = List(2) { results.poll(5, SECONDS) ?: error("sin resultado de captura") }
        val imgs = List(2) { images.poll(5, SECONDS) ?: error("sin imagen RAW") }
        val report = StringBuilder("cámara $id  RAW_SENSOR ${rawSize.width}x${rawSize.height}\n")
        jpegs.poll(5, SECONDS)?.let { j ->
            val b = j.planes[0].buffer; val bytes = ByteArray(b.remaining()).also(b::get); j.close()
            File(dir, "$name.jpg").writeBytes(bytes)
            report.appendLine("$name.jpg: JPEG del teléfono ${jpegSize.width}x${jpegSize.height}")
        } ?: report.appendLine("sin JPEG del teléfono")
        for ((k, suffix) in listOf("", "_short").withIndex()) {
            val r = res.first { it.get(CaptureResult.SENSOR_TIMESTAMP) == imgs[k].timestamp }
            val out = File(dir, "$name$suffix.dng")
            out.outputStream().use { o ->
                DngCreator(ch, r).setOrientation(orientation()).writeImage(o, imgs[k])
            }
            imgs[k].close()
            report.appendLine("${out.name}: ${r.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.div(1e6)} ms  ISO ${r.get(CaptureResult.SENSOR_SENSITIVITY)}")
        }
        return report.toString().also { File(dir, "$name.report.txt").writeText(it) }
    }

    /** Phone held upright (the app is portrait-only). */
    private fun orientation() = when (ch.get(CameraCharacteristics.SENSOR_ORIENTATION)) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    fun close() {
        runCatching { session?.close() }
        runCatching { cam?.close() }
        session = null; cam = null
        yuv?.close(); yuv = null
    }

    fun release() { close(); raw.close(); jpeg.close(); thread.quitSafely() }

    /** adb mode: open without a preview, let auto-exposure settle, shoot. */
    fun run(name: String = "capture"): String = try {
        open(null); Thread.sleep(1500); shoot(name)
    } finally { release() }
}
