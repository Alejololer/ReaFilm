package dev.reafilm

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import android.view.Gravity
import android.view.OrientationEventListener
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

const val TAG = "ReaFilm"

private val BODY = Color.rgb(28, 24, 20)      // camera body
private val CREAM = Color.rgb(236, 224, 196)  // engraved labels
private val RED = Color.rgb(190, 60, 40)

/** Beta: an old-camera viewfinder that develops each shot on the phone, a film picker and a gallery.
 *  Driven by adb with extras: the GPU benchmark (`--es input synthetic --ei runs 6`) or a capture (`--es mode capture`).
 *  ponytail: one Activity, plain Views; the full old-camera UI (roll counter, presets, live tweaks) is phase 3. */
class MainActivity : Activity() {
    private var cap: Capture? = null
    private lateinit var status: TextView
    private val prefs by lazy { getSharedPreferences("reafilm", MODE_PRIVATE) }
    private val films by lazy {
        assets.list("films")!!.filter { it.endsWith(".json") }.map { it.removeSuffix(".json") }
            .map { it to JSONObject(assets.open("films/$it.json").bufferedReader().readText()) }
    }
    private var film: String
        get() = prefs.getString("film", "vision500t")!!
        set(v) = prefs.edit().putString("film", v).apply()
    private var crystal: Boolean
        get() = prefs.getBoolean("crystal", false)
        set(v) = prefs.edit().putBoolean("crystal", v).apply()
    private var deviceDeg = 0
    private val orient by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(d: Int) { if (d >= 0) deviceDeg = ((d + 45) / 90 * 90) % 360 }
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (intent.hasExtra("input") || intent.hasExtra("mode")) return runAdb()
        actionBar?.hide()
        window.statusBarColor = BODY; window.navigationBarColor = BODY
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        else showCamera()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<String>, res: IntArray) {
        if (res.firstOrNull() == PackageManager.PERMISSION_GRANTED) showCamera() else finish()
    }

    override fun onResume() { super.onResume(); orient.enable() }
    override fun onPause() { orient.disable(); super.onPause() }

    private fun label(text: String, size: Float = 15f) = TextView(this).apply {
        this.text = text; textSize = size; setTextColor(CREAM); typeface = Typeface.MONOSPACE
        letterSpacing = 0.08f; gravity = Gravity.CENTER; setPadding(28, 18, 28, 18)
    }

    private fun filmName() = films.first { it.first == film }.second.optString("nombre", film)

    private fun showCamera() {
        val c = cap ?: Capture(this).also { cap = it }
        val root = FrameLayout(this).apply { setBackgroundColor(BODY) }
        val w = resources.displayMetrics.widthPixels
        // viewfinder: inset window with a thin cream frame, like looking through an old rangefinder
        val finder = FrameLayout(this).apply {
            setPadding(6, 6, 6, 6)
            background = GradientDrawable().apply { setColor(Color.BLACK); setStroke(4, CREAM); cornerRadius = 18f }
        }
        val fw = w - 96
        val view = SurfaceView(this)
        finder.addView(view, FrameLayout.LayoutParams(fw - 12, (fw - 12) * 4 / 3))   // portrait view of the 4:3 sensor
        root.addView(finder, FrameLayout.LayoutParams(fw, (fw - 12) * 4 / 3 + 12, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            .apply { topMargin = 200 })

        // top plate: film loaded + mode
        val top = LinearLayout(this).apply { gravity = Gravity.CENTER }
        val filmBtn = label("▣ ${filmName()}").apply { setOnClickListener { pickFilm { text = "▣ ${filmName()}" } } }
        val modeBtn = label(if (crystal) "CRISTAL β" else "RÁPIDO", 12f).apply {
            setOnClickListener {
                if (!crystal) AlertDialog.Builder(this@MainActivity).setTitle("Cristal por cristal (beta)")
                    .setMessage("Simula cada cristal de plata. Tarda mucho más (puede ser un minuto o más por foto), " +
                        "calienta el teléfono y gasta batería. La diferencia con el modo rápido es mínima.")
                    .setPositiveButton("Activar") { _, _ -> crystal = true; text = "CRISTAL β" }
                    .setNegativeButton("Cancelar", null).show()
                else { crystal = false; text = "RÁPIDO" }
            }
        }
        top.addView(filmBtn); top.addView(modeBtn)
        root.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { topMargin = 90 })

        status = label("Elige película y dispara.", 13f)
        root.addView(status, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { bottomMargin = 340 })

        val shutter = View(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(RED); setStroke(14, CREAM) }
        }
        root.addView(shutter, FrameLayout.LayoutParams(190, 190, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            .apply { bottomMargin = 110 })
        val gallery = label("GALERÍA", 12f).apply { setOnClickListener { showGallery() } }
        root.addView(gallery, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END)
            .apply { bottomMargin = 160; marginEnd = 40 })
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
            shutter.isEnabled = false; shutter.alpha = 0.4f
            val f = film; val cr = crystal
            // back camera: sensor orientation + how the phone is held
            val rot = (c.sensorOrientation + deviceDeg) % 360
            status.text = if (cr) "Revelando cristal por cristal… (beta, tarda)" else "Revelando…"
            Thread {
                val name = "foto_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                report {
                    c.shoot(name)
                    val t0 = System.nanoTime()
                    Bench(this).run(name, 1, Recipe(film = f), rotation = rot, publish = true, crystal = cr)
                    // keep the RAWs (dng) for the PC; drop the engine's working copies
                    for (x in listOf("$name.u16", "$name.short.u16")) File(getExternalFilesDir(null), x).delete()
                    "Revelada con ${filmName()} en %.1f s. Mírala en la galería.".format((System.nanoTime() - t0) / 1e9)
                }
                runOnUiThread { shutter.isEnabled = true; shutter.alpha = 1f }
            }.start()
        }
    }

    private fun pickFilm(done: () -> Unit) {
        val items = films.map { (_, j) -> "${j.optString("nombre")}\n${j.optString("descripcion")}" }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Película")
            .setItems(items) { _, i -> film = films[i].first; done() }.show()
    }

    /** Developed photos: the app's own entries in Pictures/ReaFilm (no storage permission needed for those). */
    private fun photos(): List<Uri> {
        val base = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val out = ArrayList<Uri>()
        contentResolver.query(base, arrayOf(MediaStore.Images.Media._ID), "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?",
            arrayOf("Pictures/ReaFilm%"), "${MediaStore.Images.Media.DATE_ADDED} DESC")?.use {
            while (it.moveToNext()) out += ContentUris.withAppendedId(base, it.getLong(0))
        }
        return out
    }

    private fun showGallery() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(BODY) }
        val bar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, 80, 0, 0) }
        bar.addView(label("‹ CÁMARA").apply { setOnClickListener { showCamera() } })
        bar.addView(label("Fotos reveladas", 13f))
        root.addView(bar)
        val list = photos()
        val cols = 3; val side = resources.displayMetrics.widthPixels / cols
        val grid = GridLayout(this).apply { columnCount = cols }
        for (uri in list) {
            val iv = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP; setPadding(3, 3, 3, 3)
                setOnClickListener { showPhoto(uri) }
            }
            grid.addView(iv, GridLayout.LayoutParams().apply { width = side; height = side })
            Thread {
                val b = runCatching { contentResolver.loadThumbnail(uri, Size(side, side), null) }.getOrNull()
                runOnUiThread { iv.setImageBitmap(b) }
            }.start()
        }
        val scroll = ScrollView(this).apply { addView(grid) }
        root.addView(if (list.isEmpty()) label("Aún no hay fotos.") else scroll, LinearLayout.LayoutParams(-1, -1))
        setContentView(root)
    }

    private fun showPhoto(uri: Uri) {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val iv = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        root.addView(iv, FrameLayout.LayoutParams(-1, -1))
        val bar = LinearLayout(this).apply { gravity = Gravity.CENTER }
        bar.addView(label("‹ GALERÍA").apply { setOnClickListener { showGallery() } })
        bar.addView(label("COMPARTIR").apply {
            setOnClickListener {
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("image/jpeg")
                    .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Compartir"))
            }
        })
        root.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { bottomMargin = 80 })
        setContentView(root)
        Thread {   // half size is plenty for the screen and stays well under the canvas limit
            val b = contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = 2 })
            }
            runOnUiThread { iv.setImageBitmap(b) }
        }.start()
    }

    @Deprecated("Activity back")
    override fun onBackPressed() {
        if (::status.isInitialized && status.parent == null) showCamera() else super.onBackPressed()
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
                else Bench(this).run(name, runs, Recipe(intent.getStringExtra("film") ?: "portra400",
                    intent.getFloatExtra("ev", 0f), intent.getFloatExtra("color", 0f), halo,
                    intent.getFloatExtra("halosize", 1f), intent.getFloatExtra("grain", 1f)),
                    crystal = intent.getBooleanExtra("crystal", false))
            } catch (t: Throwable) {
                Log.e(TAG, "fallo", t); "ERROR: $t"
            }
            report.lines().forEach { Log.i(TAG, it) }
            runOnUiThread { tv.text = report }
        }.start()
    }
}
