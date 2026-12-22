package dev.reafilm

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.gesturerecognizer.GestureRecognizer
import com.google.mediapipe.tasks.vision.gesturerecognizer.GestureRecognizer.GestureRecognizerOptions
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.hypot

/** An open palm held still for about half a second calls [onPalm] (on a worker thread), once until the hand goes away.
 *  MediaPipe Gesture Recognizer, on the phone, on small frames that are never stored. */
class Palm(private val ctx: Context, private val onPalm: () -> Unit) {
    private val exec = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)
    private var rec: GestureRecognizer? = null
    private var broken = false; private var timed = false
    private val hold = Hold()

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
        val res = r.recognize(BitmapImageBuilder(b).build())
        if (!timed) { timed = true; Log.i(TAG, "palma: ${SystemClock.elapsedRealtime() - t0} ms por cuadro") }
        val i = res.gestures().indexOfFirst { g -> g.firstOrNull()?.let { it.categoryName() == "Open_Palm" && it.score() > 0.6f } == true }
        val p = if (i < 0) null else res.landmarks()[i][9].let { it.x() to it.y() }   // base of the middle finger
        if (hold.step(p)) { Log.i(TAG, "palma: sí"); onPalm() }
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
