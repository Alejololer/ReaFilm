package dev.reafilm

import android.app.Activity
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Log
import android.view.View
import java.lang.reflect.Proxy

/** Hinge angle of a folding phone (0 closed, 180 flat). Nothing happens on phones without the sensor. */
class Hinge(ctx: Context, private val onAngle: (Float) -> Unit) : SensorEventListener {
    private val sm = ctx.getSystemService(SensorManager::class.java)
    private val s: Sensor? = sm.getDefaultSensor(36)   // Sensor.TYPE_HINGE_ANGLE, API 30
    val exists get() = s != null
    fun start() { s?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) } }
    fun stop() = sm.unregisterListener(this)
    override fun onSensorChanged(e: SensorEvent) = onAngle(e.values[0])
    override fun onAccuracyChanged(s: Sensor?, a: Int) {}
}

/** The gesture that advances the film: fold a bit (25°) and open again (20°). */
class Wind(private val onWind: () -> Unit) {
    private var hi = 0f; private var lo = 0f; private var down = false
    fun angle(a: Float) {
        if (!down) { hi = maxOf(hi, a); if (a < hi - 25) { down = true; lo = a } }
        else { lo = minOf(lo, a); if (a > lo + 20) { down = false; hi = a; onWind() } }
    }
}

/** Dual screen: a view on the cover display while the app runs inside (Galaxy Z Flip and other phones whose system
 *  has androidx.window.extensions with rear display presentation).
 *  ponytail: reflection on the library that ships in the phone, instead of adding androidx.window for four calls. */
class Cover(private val act: Activity, private val onState: (available: Boolean, active: Boolean) -> Unit) {
    private val area: Any? = runCatching {
        val ext = Class.forName("androidx.window.extensions.WindowExtensionsProvider").getMethod("getWindowExtensions").invoke(null)!!
        ext.javaClass.getMethod("getWindowAreaComponent").invoke(ext)
    }.onFailure { Log.i(TAG, "sin pantalla externa: $it") }.getOrNull()
    private val iface = runCatching { Class.forName("androidx.window.extensions.area.WindowAreaComponent") }.getOrNull()
    private val consumer = runCatching { Class.forName("androidx.window.extensions.core.util.function.Consumer") }.getOrNull()
    private val ui = android.os.Handler(android.os.Looper.getMainLooper())
    private var available = false
    private var view: ((Context) -> View)? = null
    var active = false; private set

    private fun listen(f: (Any?) -> Unit): Any = Proxy.newProxyInstance(consumer!!.classLoader, arrayOf(consumer)) { p, m, a ->
        when (m.name) {
            "accept" -> { ui.post { runCatching   /* always later: the system may call back while this is being built */ { f(a[0]) }.onFailure { Log.w(TAG, "pantalla externa", it) } }; null }
            "hashCode" -> System.identityHashCode(p); "equals" -> p === a[0]; else -> "ReaFilm"
        }
    }

    private val status = consumer?.let { listen { st ->
        val v = st!!.javaClass.getMethod("getWindowAreaStatus").apply { isAccessible = true }.invoke(st) as Int
        available = v >= 2; Log.i(TAG, "pantalla externa: estado $v"); onState(available, active)   // 2 available, 3 active
    } }

    init {
        if (area != null && status != null) runCatching {
            iface!!.getMethod("addRearDisplayPresentationStatusListener", consumer).invoke(area, status)
        }.onFailure { Log.i(TAG, "sin doble pantalla: $it") }
    }

    /** Lights the cover display with the view [make] builds (the system may ask the user first). */
    fun start(make: (Context) -> View) {
        if (!available || active) return
        view = make
        runCatching {
            iface!!.getMethod("startRearDisplayPresentationSession", Activity::class.java, consumer).invoke(area, act, listen { s ->
                Log.i(TAG, "pantalla externa: sesión $s")
                if (s == 0) { active = false; view = null }   // 0 ended, 1 started, 2 content visible
                else if (!active) {
                    val p = iface.getMethod("getRearDisplayPresentation").invoke(area)!!
                    val pi = Class.forName("androidx.window.extensions.area.ExtensionWindowAreaPresentation")
                    val ctx = pi.getMethod("getPresentationContext").invoke(p) as Context
                    active = true   // before showing it: that calls back here
                    pi.getMethod("setPresentationView", View::class.java).invoke(p, view!!(ctx))
                }
                onState(available, active)
            })
        }.onFailure { Log.w(TAG, "pantalla externa", it); view = null }
    }

    fun end() {
        if (view == null) return
        runCatching { iface!!.getMethod("endRearDisplayPresentationSession").invoke(area) }.onFailure { Log.w(TAG, "pantalla externa", it) }
    }

    fun release() {
        end()
        if (area != null && status != null) runCatching { iface!!.getMethod("removeRearDisplayPresentationStatusListener", consumer).invoke(area, status) }
    }
}
