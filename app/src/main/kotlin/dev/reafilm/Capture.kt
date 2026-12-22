package dev.reafilm

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.util.Log
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.ln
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
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt

/** Main back camera with RAW. Each shot is a 3-frame RAW burst: the auto-exposed frame, one that only measures lamps, and a frame 4 EV shorter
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
    val sensorOrientation: Int = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
    private val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
    private val rawSize = map.getOutputSizes(ImageFormat.RAW_SENSOR).maxBy { it.width * it.height }

    /** 4:3 preview, at most 1440 wide (sensor orientation, i.e. landscape). */
    val previewSize: Size = map.getOutputSizes(SurfaceHolder::class.java)
        .filter { it.width * 3 == it.height * 4 && it.width <= 1440 }.maxBy { it.width }

    private val thread = HandlerThread("cam").apply { start() }
    private val h = Handler(thread.looper)
    private val exec = Executor { h.post(it) }
    private val raw = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 4)
    private val images = ArrayBlockingQueue<Image>(4)
    private val jpegSize = map.getOutputSizes(ImageFormat.JPEG).maxBy { it.width * it.height }
    private val jpeg = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 2)
    private val jpegs = ArrayBlockingQueue<Image>(2)
    private var yuv: ImageReader? = null
    private var cam: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    /** Scene RGB of the light the phone measures, a few times per second: for the viewfinder's lab correction. */
    @Volatile var onLight: ((DoubleArray) -> Unit)? = null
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
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                last = res
                if (res.frameNumber % 10 == 0L) onLight?.let { f -> colour(res).luz?.let(f) }
            }
        }, h)
    }

    private var burstEnd = 0L; private var settledAt = 0L
    private var settled: TotalCaptureResult? = null   // the last normal frame exposed by a rested auto-exposure
    private val SETTLE_MS = 1200L

    /** A burst in memory, not yet on disk. [mirrored]: it came mirrored and [save] put it right. */
    class Shot(val raws: MutableList<ByteArray>, val rs: List<TotalCaptureResult>, val jpeg: ByteArray?) { var mirrored = false }

    /** Both steps, for adb. */
    fun shoot(name: String) = save(name, grab())

    /** Takes the 3-frame burst. The camera is free for the next one when this returns. */
    fun grab(): Shot {
        val c = cam ?: error("cámara cerrada")
        val s = session ?: error("cámara cerrada")
        // Right after a burst the phone's auto-exposure is thrown off by our very short frames. Shots in quick succession
        // reuse the exposure of the one before, measured again (after a pause) every 3 s.
        val now = System.nanoTime(); val since = (now - burstEnd) / 1_000_000; val known = settled
        val fast = known != null && since < SETTLE_MS && now - settledAt < 3_000_000_000
        if (!fast && burstEnd != 0L && since < SETTLE_MS) Thread.sleep(SETTLE_MS - since)
        val ae = (if (fast) known else last) ?: error("la exposición automática aún no arranca")
        val exp = ae.get(CaptureResult.SENSOR_EXPOSURE_TIME)!!
        val iso = ae.get(CaptureResult.SENSOR_SENSITIVITY)!!
        val minExp = ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)!!.lower

        val normal = c.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(raw.surface); addTarget(jpeg.surface)
            if (fast) {
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp); set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            }
            set(CaptureRequest.JPEG_QUALITY, 95.toByte())   // no JPEG_ORIENTATION: same sensor orientation as the RAW
            set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
        }
        val short = c.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(raw.surface)
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            set(CaptureRequest.SENSOR_EXPOSURE_TIME, maxOf(exp / 16, minExp))
            set(CaptureRequest.SENSOR_SENSITIVITY, iso)
        }
        // Lamps clip even at -4 EV. A third frame, 1024x shorter still, measures how bright they really are (their halo
        // depends on it). By day the sensor cannot go that short: then the engine's default stands in.
        val minIso = ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)!!.lower
        val want = exp.toDouble() * iso / (16 * 1024)
        val ultra = c.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(raw.surface)
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            set(CaptureRequest.SENSOR_EXPOSURE_TIME, (want / minIso).toLong().coerceIn(minExp, maxOf(exp, minExp)))
            set(CaptureRequest.SENSOR_SENSITIVITY, minIso)
        }
        images.clear(); jpegs.clear()
        val results = ArrayBlockingQueue<TotalCaptureResult>(3)
        s.captureBurst(listOf(normal.build(), short.build(), ultra.build()), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) { results.offer(res) }
        }, h)
        val res = List(3) { results.poll(5, SECONDS) ?: error("sin resultado de captura") }
        val imgs = List(3) { images.poll(5, SECONDS) ?: error("sin imagen RAW") }
        val rs = imgs.map { img -> res.first { it.get(CaptureResult.SENSOR_TIMESTAMP) == img.timestamp } }
        burstEnd = System.nanoTime(); if (!fast) { settled = rs[0]; settledAt = burstEnd }
        val raws = imgs.map { img -> bayer(img).also { img.close() } }
        val jpg = jpegs.poll(5, SECONDS)?.let { j -> val b = j.planes[0].buffer; ByteArray(b.remaining()).also(b::get).also { j.close() } }
        return Shot(raws.toMutableList(), rs, jpg)
    }

    /** Writes `<name>.dng` + `<name>_short.dng`, the phone's JPEG and the engine's input. Returns a short report. */
    fun save(name: String, shot: Shot): String {
        val raws = shot.raws; val rs = shot.rs
        val report = StringBuilder("cámara $id  RAW_SENSOR ${rawSize.width}x${rawSize.height}\n")
        val mirrored = isMirrored(raws[0]); shot.mirrored = mirrored; if (mirrored) raws.forEach(::unmirror)
        shot.jpeg?.let { bytes ->
            File(dir, "$name.jpg").outputStream().use { o ->
                if (!mirrored) o.write(bytes) else BitmapFactory.decodeByteArray(bytes, 0, bytes.size).let { s ->
                    Bitmap.createBitmap(s, 0, 0, s.width, s.height, Matrix().apply { postScale(-1f, 1f) }, true).compress(Bitmap.CompressFormat.JPEG, 95, o) }
            }
            report.appendLine("$name.jpg: JPEG del teléfono ${jpegSize.width}x${jpegSize.height}")
        } ?: report.appendLine("sin JPEG del teléfono")
        // What tools/dng2bayer.py makes on the PC, straight from Camera2: the engine's input, so the phone develops alone.
        val meta = meta(rs[0], rs[1])
        val luces = lights(raws[1], raws[2], rs[1], rs[2], meta); raws.removeAt(2)
        // no measurement: a lamp is about as bright in every scene, so further past the clip level the darker it is
        // (dng2bayer.lights_guess, keep in step)
        meta.put("luces", luces ?: (5e4 / (2.0.pow(meta.getDouble("ev100")) * meta.getDouble("short_ratio"))).coerceIn(1.0, 1000.0))
        meta.put("luces_medidas", luces != null).put("luces_ratio", ev(rs[1]) / ev(rs[2]))
        report.appendLine("luces recortadas: ${luces?.let { "%.0f× el tope".format(it) } ?: "ninguna medible"}")
        File(dir, "$name.json").writeText(meta.toString())
        for ((k, suffix) in listOf("", ".short").withIndex()) File(dir, "$name$suffix.u16").writeBytes(raws[k])
        for ((k, suffix) in listOf("", "_short").withIndex()) {
            val r = rs[k]
            val out = File(dir, "$name$suffix.dng")
            out.outputStream().buffered(4 shl 20).use { o ->   // DngCreator writes in small pieces
                DngCreator(ch, r).setOrientation(orientation(mirrored)).apply {
                    if (luces != null) setDescription(String.format(java.util.Locale.ROOT, "ReaFilm luces=%.1f", luces))   // travels with the RAW
                }.writeByteBuffer(o, rawSize, ByteBuffer.wrap(raws[k]), 0)
            }
            report.appendLine("${out.name}: ${r.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.div(1e6)} ms  ISO ${r.get(CaptureResult.SENSOR_SENSITIVITY)}")
        }
        return report.toString().also { File(dir, "$name.report.txt").writeText(it) }
    }

    /** Double exposure: adds the light of [under] to [name]'s working copies, half and half (each shot a stop under, as one
     *  does with film). Where either frame is clipped the sum stays clipped, so the engine takes it from the short frame.
     *  The DNGs stay as shot. */
    fun overlay(under: String, name: String) {
        val white = JSONObject(File(dir, "$name.json").readText()).getDouble("white").toInt()
        for ((suffix, clip) in listOf("" to (white * 0.95).toInt(), ".short" to white)) {
            val fa = File(dir, "$under$suffix.u16"); val fb = File(dir, "$name$suffix.u16")
            if (!fa.exists() || fa.length() != fb.length()) error("no se pudo sumar la exposición anterior")
            val a = fa.readBytes(); val b = fb.readBytes()
            for (i in 0 until b.size step 2) {
                val x = (a[i].toInt() and 255) or ((a[i + 1].toInt() and 255) shl 8)
                val y = (b[i].toInt() and 255) or ((b[i + 1].toInt() and 255) shl 8)
                val s = if (x >= clip || y >= clip) maxOf(x, y) else (x + y + 1) / 2
                b[i] = s.toByte(); b[i + 1] = (s shr 8).toByte()
            }
            fb.writeBytes(b)
        }
    }

    /** RAW_SENSOR plane -> tightly packed little-endian uint16 rows. */
    private fun bayer(img: Image): ByteArray {
        val p = img.planes[0]; val b = p.buffer; val w = img.width; val h = img.height
        val out = ByteArray(w * h * 2)
        for (y in 0 until h) { b.position(y * p.rowStride); b.get(out, y * w * 2, w * 2) }
        return out
    }

    /** With a Z Flip closed, the back camera delivers its frames mirrored (seen on a Z Flip 7) but still declares the
     *  usual colour pattern: reds and blues land on green pixels. The two green sites of a cell always read alike, so
     *  if the other two do and the declared greens do not, the frame is mirrored.
     *  ponytail: assumes the columns are the reversed axis (RGGB for GRBG); reversed rows would need the JPEG to tell. */
    private fun isMirrored(a: ByteArray): Boolean {
        val w = rawSize.width; val h = rawSize.height
        val arr = ch.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
        val outerGreen = arr == 1 || arr == 2   // GRBG, GBRG: greens at 0 and 3; RGGB, BGGR: at 1 and 2
        fun px(x: Int, y: Int) = ((a[(y * w + x) * 2].toInt() and 255) or ((a[(y * w + x) * 2 + 1].toInt() and 255) shl 8)).toDouble()
        var outer = 0.0; var inner = 0.0
        for (by in 0 until 12) for (bx in 0 until 16) {
            val s = DoubleArray(4)
            for (j in 0 until 16) for (i in 0 until 16) {
                val x = (bx * w / 16 + i * w / 256) and 1.inv(); val y = (by * h / 12 + j * h / 192) and 1.inv()
                s[0] += px(x, y); s[1] += px(x + 1, y); s[2] += px(x, y + 1); s[3] += px(x + 1, y + 1)
            }
            outer += abs(ln((s[0] + 1) / (s[3] + 1))); inner += abs(ln((s[1] + 1) / (s[2] + 1)))
        }
        val greens = (if (outerGreen) outer else inner) / 192; val others = (if (outerGreen) inner else outer) / 192
        Log.i(TAG, "patrón del sensor: verdes %.3f, otros %.3f".format(greens, others))
        return greens > 0.03 && greens > 3 * others
    }

    private fun unmirror(a: ByteArray) {
        val w = rawSize.width
        for (y in 0 until rawSize.height) {
            var l = y * w * 2; var r = l + (w - 1) * 2
            while (l < r) {
                val p = a[l]; val q = a[l + 1]; a[l] = a[r]; a[l + 1] = a[r + 1]; a[r] = p; a[r + 1] = q; l += 2; r -= 2
            }
        }
    }

    private fun ev(x: TotalCaptureResult) = x.get(CaptureResult.SENSOR_EXPOSURE_TIME)!! * x.get(CaptureResult.SENSOR_SENSITIVITY)!!.toDouble()

    /** How many times brighter than the short frame's clip level its clipped lights are, on average. Sums over the whole
     *  frame, so a shaky hand between the two frames does not matter. null: nothing clipped, or the frame is not
     *  short enough to tell (daylight). */
    private fun lights(short: ByteArray, ultra: ByteArray, rs: TotalCaptureResult, ru: TotalCaptureResult, meta: JSONObject): Double? {
        val ratio = ev(rs) / ev(ru)
        if (ratio < 8) return null
        val black = meta.getJSONArray("black").getDouble(0); val white = meta.getDouble("white")
        val clip = black + 0.9 * (white - black)
        fun px(a: ByteArray, i: Int) = (a[i].toInt() and 255) or ((a[i + 1].toInt() and 255) shl 8)
        var n = 0; var sum = 0.0
        for (i in 0 until short.size step 2) {
            if (px(short, i) > clip) n++
            val u = px(ultra, i) - black
            if (u > 12) sum += u   // above the noise: at least 12 / 1023 x ratio past the clip level
        }
        return if (n < 20) null else (sum * ratio / (n * (white - black))).coerceIn(1.0, 1e5)
    }

    /** The engine's photo metadata, as tools/dng2bayer.py computes it from the DNG (keep the two in step). */
    private fun meta(r: TotalCaptureResult, short: TotalCaptureResult): JSONObject {
        val cfa = when (ch.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)) {
            0 -> intArrayOf(0, 1, 1, 2); 1 -> intArrayOf(1, 0, 2, 1); 2 -> intArrayOf(1, 2, 0, 1); else -> intArrayOf(2, 1, 1, 0)
        }
        val pat = ch.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)!!
        val black = r.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)?.map { it.toDouble() }
            ?: listOf(0 to 0, 1 to 0, 0 to 1, 1 to 1).map { (x, y) -> pat.getOffsetForIndex(x, y).toDouble() }
        val white = r.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL) ?: ch.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)!!
        val (camFromXyz, camToScene, luz, luzK) = colour(r)
        val cw = mul(camFromXyz, doubleArrayOf(0.9505, 1.0, 1.089)).let { v -> v.map { it / v.max() } }
        val j = JSONObject()
            .put("width", rawSize.width).put("height", rawSize.height)
            .put("cfa", JSONArray(cfa.toList())).put("black", JSONArray(black)).put("white", white.toDouble())
            .put("cam_to_scene", JSONArray(camToScene.toList())).put("gain", 1.85).put("frame_mm", 36.0)
            .put("clip_white", JSONArray(cw)).put("short_ratio", ev(r) / ev(short))
        luz?.let { j.put("luz_rgb", JSONArray(it.toList())) }
        luzK?.let { j.put("luz_k", it.roundToInt()) }
        // brightness of the scene (EV at ISO 100): tells night from day for the lab's label
        val ap = r.get(CaptureResult.LENS_APERTURE)?.toDouble() ?: 1.8
        j.put("ev100", log2(ap * ap / (ev(r) / 1e9 / 100)))
        // ponytail: assumes RAW size == active array, true on the Z Flip 7; crop the map if a phone differs
        r.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)?.let { m ->
            // per CFA position (x + 2y): which RGGB channel (R, G even = red row, G odd = blue row, B) sits there
            val chan = when (cfa.toList()) {
                listOf(0, 1, 1, 2) -> intArrayOf(0, 1, 2, 3); listOf(1, 0, 2, 1) -> intArrayOf(1, 0, 3, 2)
                listOf(1, 2, 0, 1) -> intArrayOf(2, 3, 0, 1); else -> intArrayOf(3, 2, 1, 0)
            }
            val maps = JSONArray()
            for (c in chan) maps.put(JSONArray(List(m.rowCount * m.columnCount) { k ->
                m.getGainFactor(c, k % m.columnCount, k / m.columnCount).toDouble() }))
            j.put("shading", JSONObject().put("w", m.columnCount).put("h", m.rowCount).put("maps", maps))
        }
        return j
    }

    /** Camera colour for the light of one frame: XYZ -> camera, camera -> scene RGB, and that light (scene RGB at
     *  luminance 1, and its temperature in K). */
    private data class Colour(val camFromXyz: DoubleArray, val camToScene: DoubleArray, val luz: DoubleArray?, val k: Double?)
    private fun colour(r: TotalCaptureResult): Colour {
        fun mat(k: CameraCharacteristics.Key<android.hardware.camera2.params.ColorSpaceTransform>) =
            ch.get(k)?.let { t -> DoubleArray(9) { t.getElement(it % 3, it / 3).toDouble() } }
        val m1 = mat(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)!!
        val m2 = mat(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)
        val neutral = r.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)?.map { it.toDouble() }?.toDoubleArray()
        var camFromXyz = m1; var k: Double? = null
        if (m2 != null && neutral != null) {   // ColorMatrix interpolated in 1/CCT for the scene light (dng2bayer.color_matrix)
            val cct = mapOf(17 to 2856.0, 21 to 6504.0, 20 to 5503.0, 23 to 5003.0, 2 to 3200.0, 3 to 2856.0, 1 to 5500.0, 22 to 7504.0)
            val c1 = cct[ch.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1)?.toInt()] ?: 6504.0
            val c2 = cct[ch.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt()] ?: 2856.0
            var t = 5000.0
            repeat(20) {
                val w = ((1 / t - 1 / c2) / (1 / c1 - 1 / c2)).coerceIn(0.0, 1.0)
                camFromXyz = DoubleArray(9) { w * m1[it] + (1 - w) * m2[it] }
                val xyz = mul(inv(camFromXyz), neutral)
                val x = xyz[0] / xyz.sum(); val y = xyz[1] / xyz.sum(); val n = (x - 0.3320) / (0.1858 - y)
                t = (449 * n * n * n + 3525 * n * n + 6823.3 * n + 5520.33).coerceIn(1500.0, 15000.0)
            }
            k = t
        }
        val xyzToSrgb = doubleArrayOf(3.2406, -1.5372, -0.4986, -0.9689, 1.8758, 0.0415, 0.0557, -0.2040, 1.0570)
        val camToScene = mmul(xyzToSrgb, inv(camFromXyz))
        val luz = neutral?.let { mul(camToScene, it) }?.let { v ->
            val y = 0.2126 * v[0] + 0.7152 * v[1] + 0.0722 * v[2]; DoubleArray(3) { i -> v[i] / y } }
        return Colour(camFromXyz, camToScene, luz, k)
    }

    /** Phone held upright (the app is portrait-only). */
    private fun orientation(mirrored: Boolean) = when (((ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0) + if (mirrored) 180 else 0) % 360) {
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

private fun mul(m: DoubleArray, v: DoubleArray) = DoubleArray(3) { i -> m[3 * i] * v[0] + m[3 * i + 1] * v[1] + m[3 * i + 2] * v[2] }
private fun mmul(a: DoubleArray, b: DoubleArray) = DoubleArray(9) { k -> (0 until 3).sumOf { a[k / 3 * 3 + it] * b[it * 3 + k % 3] } }
private fun inv(m: DoubleArray): DoubleArray {
    val (a, b, c, d, e) = m; val f = m[5]; val g = m[6]; val h = m[7]; val i = m[8]
    val det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
    return doubleArrayOf(e * i - f * h, c * h - b * i, b * f - c * e, f * g - d * i, a * i - c * g, c * d - a * f,
        d * h - e * g, b * g - a * h, a * e - b * d).map { it / det }.toDoubleArray()
}
