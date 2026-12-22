package dev.reafilm

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.components.containers.Landmark
import com.google.mediapipe.tasks.vision.core.ImageProcessingOptions
import com.google.mediapipe.tasks.vision.gesturerecognizer.GestureRecognizer
import com.google.mediapipe.tasks.vision.gesturerecognizer.GestureRecognizer.GestureRecognizerOptions
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.hypot
import kotlin.math.sqrt

/** An open palm held still for about half a second calls [onPalm] (on a worker thread), once until the hand goes away.
 *  MediaPipe Gesture Recognizer, on the phone, on small frames that are never stored. */
class Palm(private val ctx: Context, private val onPalm: () -> Unit) {
    private val exec = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)
    private var rec: GestureRecognizer? = null
    private var broken = false; private var timed = false
    private val hold = Hold()
    private var turn = 0; private var other = 0   // how the hand was turned last time, and the next turn to try
    private var seen = ""

    fun see(b: Bitmap) {
        if (!busy.compareAndSet(false, true)) return   // still on the previous frame: skip this one
        runCatching { exec.execute { try { look(b) } catch (t: Throwable) { broken = true; Log.w(TAG, "palma", t) } finally { busy.set(false) } } }
            .onFailure { busy.set(false) }
    }

    private fun look(b: Bitmap) {
        if (broken) return
        val r = rec ?: GestureRecognizer.createFromOptions(ctx, GestureRecognizerOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath("modelos/gesture_recognizer.task").build())
            .setNumHands(2).build()).also { rec = it; Log.i(TAG, "palma: detector listo") }
        val t0 = SystemClock.elapsedRealtime()
        val img = BitmapImageBuilder(b).build()
        // The hand detector wants fingers roughly up, but the hand or the phone may be sideways: besides the turn that
        // worked last, each frame tries one of the others.
        other = (other + 90) % 360; if (other == turn) other = (other + 90) % 360
        var p: Pair<Float, Float>? = null; var note = "sin mano"
        for (t in intArrayOf(turn, other)) {
            val res = r.recognize(img, ImageProcessingOptions.builder().setRotationDegrees(t).build())
            if (res.landmarks().isEmpty()) continue
            val i = res.landmarks().indices.firstOrNull { k ->
                res.gestures().getOrNull(k)?.firstOrNull()?.let { it.categoryName() == "Open_Palm" && it.score() > 0.6f } == true || open(res.worldLandmarks()[k]) }
            note = if (i == null) "mano, no abierta" else "palma abierta, giro $t"
            if (i != null) { p = res.landmarks()[i][9].let { it.x() to it.y() }; turn = t; break }   // base of the middle finger
        }
        if (!timed) { timed = true; Log.i(TAG, "palma: ${SystemClock.elapsedRealtime() - t0} ms por cuadro") }
        if (note != seen) { seen = note; Log.i(TAG, "palma: $note") }
        if (hold.step(p)) { Log.i(TAG, "palma: sí"); onPalm() }
    }

    companion object {
        /** The four fingers straight and in line with the palm. In 3D, so it holds for any turn or tilt of the hand (the
         *  model's own "Open_Palm" was learnt from upright hands facing the camera). */
        fun open(w: List<Landmark>) = open(w.map { floatArrayOf(it.x(), it.y(), it.z()) }.toTypedArray())

        fun open(w: Array<FloatArray>): Boolean {
            fun cos(a: Int, b: Int, c: Int, d: Int): Float {   // between a->b and c->d
                var dot = 0f; var m = 0f; var n = 0f
                for (k in 0..2) { val u = w[b][k] - w[a][k]; val v = w[d][k] - w[c][k]; dot += u * v; m += u * u; n += v * v }
                return dot / sqrt(m * n + 1e-12f)
            }
            return intArrayOf(5, 9, 13, 17).all { m -> cos(m, m + 1, m + 1, m + 3) > 0.85f && cos(0, m, m, m + 3) > 0.7f }
        }
    }

    fun release() { exec.execute { runCatching { rec?.close() } }; exec.shutdown() }
}

/** Counts frames with the palm in the same place, so a wave or a passing hand does not fire. */
class Hold(private val frames: Int = 3, private val still: Float = 0.06f) {
    private var n = 0; private var at: Pair<Float, Float>? = null; private var gone = 2
    fun step(p: Pair<Float, Float>?): Boolean {
        if (p == null) { at = null; if (++gone >= 2) n = 0; return false }
        gone = 0
        val o = at; at = p
        if (n >= frames) return false                       // already fired: wait until the hand goes away
        n = if (o != null && hypot(p.first - o.first, p.second - o.second) < still) n + 1 else 1
        return n == frames
    }
}
