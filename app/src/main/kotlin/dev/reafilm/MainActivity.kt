package dev.reafilm

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

const val TAG = "ReaFilm"

/** Opened from the launcher: a minimal RAW camera (viewfinder + shutter).
 *  Driven by adb with extras: the GPU benchmark (`--es input synthetic --ei runs 6`) or a capture (`--es mode capture`).
 *  ponytail: bare test camera; the old-camera UI is phase 3. */
class MainActivity : Activity() {
    private var cap: Capture? = null
    private lateinit var status: TextView

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (intent.hasExtra("input") || intent.hasExtra("mode")) return runAdb()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        else showCamera()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<String>, res: IntArray) {
        if (res.firstOrNull() == PackageManager.PERMISSION_GRANTED) showCamera() else finish()
    }

    private fun showCamera() {
        actionBar?.hide()
        val c = Capture(this).also { cap = it }
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val w = resources.displayMetrics.widthPixels
        val view = SurfaceView(this)
        // portrait view of a landscape 4:3 sensor stream -> 3:4
        root.addView(view, FrameLayout.LayoutParams(w, w * 4 / 3, Gravity.TOP).apply { topMargin = 120 })
        status = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 14f; setPadding(48, 0, 48, 0); gravity = Gravity.CENTER
            text = "Toca el disparador. Guarda RAW normal + RAW -4 EV."
        }
        root.addView(status, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { bottomMargin = 360 })
        val shutter = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(Color.WHITE); setStroke(12, Color.GRAY)
            }
        }
        root.addView(shutter, FrameLayout.LayoutParams(200, 200, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            .apply { bottomMargin = 120 })
        setContentView(root)

        view.holder.setFixedSize(c.previewSize.width, c.previewSize.height)
        view.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                Thread { report { c.open(holder.surface); null } }.start()
            }
            override fun surfaceChanged(holder: SurfaceHolder, f: Int, width: Int, height: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) { c.close() }
        })
        shutter.setOnClickListener {
            shutter.isEnabled = false; shutter.alpha = 0.4f; status.text = "Revelando RAW…"
            Thread {
                val name = "foto_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                report { c.shoot(name) }
                runOnUiThread { shutter.isEnabled = true; shutter.alpha = 1f }
            }.start()
        }
    }

    /** Runs [block] and shows its text (or the error) in the status line. */
    private fun report(block: () -> String?) {
        val msg = try { block() } catch (t: Throwable) { Log.e(TAG, "fallo", t); "ERROR: ${t.message}" }
        if (msg != null) { Log.i(TAG, msg); runOnUiThread { status.text = msg } }
    }

    override fun onDestroy() { cap?.release(); super.onDestroy() }

    private fun runAdb() {
        val tv = TextView(this).apply { textSize = 12f; setPadding(32, 120, 32, 32); text = "Revelando…" }
        setContentView(tv)
        val name = intent.getStringExtra("input") ?: "synthetic"
        val runs = intent.getIntExtra("runs", 6)
        val halo = intent.getFloatExtra("halo", 1f)
        Thread {
            val report = try {
                if (intent.getStringExtra("mode") == "capture") Capture(this).run()
                else Bench(this).run(name, runs, halo, intent.getFloatExtra("grain", 1f), intent.getStringExtra("film") ?: "portra400")
            } catch (t: Throwable) {
                Log.e(TAG, "fallo", t); "ERROR: $t"
            }
            report.lines().forEach { Log.i(TAG, it) }
            runOnUiThread { tv.text = report }
        }.start()
    }
}
