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
import android.view.View
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

const val TAG = "ReaFilm"

private val BODY = Color.rgb(28, 24, 20)      // camera body
private val CREAM = Color.rgb(236, 224, 196)  // engraved labels
private val RED = Color.rgb(190, 60, 40)
private const val KEEP = 5        // photos that keep their RAW working copy (~50 MB each) and can be re-adjusted
private const val ROLL = 36

/** Factory presets: film + the 5 controls. */
private val FACTORY = listOf(
    "Retrato 400 · Natural" to Recipe("portra400"),
    "Retrato 400 · Cálido" to Recipe("portra400", ev = 0.3f, color = 0.4f),
    "Tungsteno 800 · Noche neón" to Recipe("vision500t", halo = 1.3f, grain = 1.1f),
    "Tungsteno 800 · Halo soñado" to Recipe("vision500t", halo = 1.8f, haloSize = 1.6f),
    "Oro 200 · Verano" to Recipe("gold200", ev = 0.5f, color = 0.3f, grain = 1.2f),
)

/** Beta: an old-camera viewfinder that develops each shot on the phone, a film picker and a gallery.
 *  Driven by adb with extras: the GPU benchmark (`--es input synthetic --ei runs 6`) or a capture (`--es mode capture`).
 *  ponytail: one Activity, plain Views. */
class MainActivity : Activity() {
    private var cap: Capture? = null
    private lateinit var status: TextView
    private val prefs by lazy { getSharedPreferences("reafilm", MODE_PRIVATE) }
    private val films by lazy {
        assets.list("films")!!.filter { it.endsWith(".json") }.map { it.removeSuffix(".json") }
            .map { it to JSONObject(assets.open("films/$it.json").bufferedReader().readText()) }
    }
    /** The loaded film + the 5 controls, used for the next shot. */
    private var recipe: Recipe
        get() = prefs.getString("recipe", null)?.let { Recipe.fromJson(JSONObject(it)) }
            ?: Recipe(prefs.getString("film", "vision500t")!!)
        set(v) = prefs.edit().putString("recipe", v.toJson().toString()).apply()
    private var roll: Int
        get() = prefs.getInt("roll", 0)
        set(v) = prefs.edit().putInt("roll", v).apply()
    private val dir by lazy { getExternalFilesDir(null)!! }
    private val worker = Executors.newSingleThreadExecutor()   // one EGL context at a time for re-developing
    private var crystal: Boolean
        get() = prefs.getBoolean("crystal", false)
        set(v) = prefs.edit().putBoolean("crystal", v).apply()
    private var deviceDeg = 0
    private var onCamera = false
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

    private fun filmName(id: String = recipe.film) = films.firstOrNull { it.first == id }?.second?.optString("nombre", id) ?: id

    /** The 5 controls. [onChange] on every move (live viewfinder), [onRelease] when the finger lifts (re-develop). */
    private fun controls(start: Recipe, onChange: (Recipe) -> Unit, onRelease: (Recipe) -> Unit): LinearLayout {
        var r = start
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(36, 4, 36, 4) }
        val loads = ArrayList<(Recipe) -> Unit>()
        fun row(name: String, lo: Float, hi: Float, get: (Recipe) -> Float, set: (Recipe, Float) -> Recipe, fmt: String) {
            val steps = 40
            val txt = label("", 11f).apply { gravity = Gravity.START; setPadding(0, 4, 0, 0) }
            val sb = SeekBar(this).apply { max = steps }
            fun show(v: Float) { txt.text = "$name   ${fmt.format(v)}" }
            loads += { x -> get(x).let { sb.progress = ((it - lo) / (hi - lo) * steps).roundToInt(); show(it) } }
            sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) {
                    if (!user) return
                    val v = lo + (hi - lo) * p / steps; r = set(r, v); show(v); onChange(r)
                }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) = onRelease(r)
            })
            box.addView(txt); box.addView(sb)
        }
        row("EXPOSICIÓN", -2f, 2f, { it.ev }, { x, v -> x.copy(ev = v) }, "%+.1f")
        row("COLOR  azul ⟷ rojo", -1f, 1f, { it.color }, { x, v -> x.copy(color = v) }, "%+.2f")
        row("HALO", 0f, 2f, { it.halo }, { x, v -> x.copy(halo = v) }, "%.2f")
        row("TAMAÑO DEL HALO", 0.5f, 2f, { it.haloSize }, { x, v -> x.copy(haloSize = v) }, "×%.2f")
        row("GRANO  fino ⟷ grueso", 0f, 2f, { it.grain }, { x, v -> x.copy(grain = v) }, "%.2f")
        loads.forEach { it(r) }
        box.addView(label("RESTABLECER (como la película real)", 11f).apply {
            setOnClickListener { r = Recipe(r.film); loads.forEach { it(r) }; onChange(r); onRelease(r) }
        })
        return box
    }

    private fun myPresets() = org.json.JSONArray(prefs.getString("presets", "[]"))

    /** Factory presets, then the user's own; the last item saves the current settings as a new one. */
    private fun pickPreset(done: () -> Unit) {
        val mine = myPresets()
        val names = FACTORY.map { it.first } + (0 until mine.length()).map { "★ " + mine.getJSONObject(it).getString("nombre") } +
            "＋ Guardar los ajustes actuales…"
        AlertDialog.Builder(this).setTitle("Presets").setItems(names.toTypedArray()) { _, i ->
            when {
                i < FACTORY.size -> { recipe = FACTORY[i].second; done() }
                i < FACTORY.size + mine.length() -> { recipe = Recipe.fromJson(mine.getJSONObject(i - FACTORY.size)); done() }
                else -> {
                    val input = EditText(this).apply { hint = "Nombre del preset" }
                    AlertDialog.Builder(this).setTitle("Guardar como rollo").setView(input)
                        .setPositiveButton("Guardar") { _, _ ->
                            val n = input.text.toString().ifBlank { filmName() }
                            prefs.edit().putString("presets", mine.put(recipe.toJson().put("nombre", n)).toString()).apply()
                        }.setNegativeButton("Cancelar", null).show()
                }
            }
        }.show()
    }

    private fun showCamera() {
        val c = cap ?: Capture(this).also { cap = it }
        onCamera = true
        val root = FrameLayout(this).apply { setBackgroundColor(BODY) }
        val w = resources.displayMetrics.widthPixels
        // viewfinder: inset window with a thin cream frame, like looking through an old rangefinder
        val finder = FrameLayout(this).apply {
            setPadding(6, 6, 6, 6)
            background = GradientDrawable().apply { setColor(Color.BLACK); setStroke(4, CREAM); cornerRadius = 18f }
        }
        val fw = w - 96
        val view = FilmPreview(this, c.previewSize) { s -> Thread { report { c.open(s); null } }.start() }
        view.recipe = recipe
        finder.addView(view, FrameLayout.LayoutParams(fw - 12, (fw - 12) * 4 / 3))   // portrait view of the 4:3 sensor
        root.addView(finder, FrameLayout.LayoutParams(fw, (fw - 12) * 4 / 3 + 12, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            .apply { topMargin = 200 })

        // top plate: film loaded + mode
        val top = LinearLayout(this).apply { gravity = Gravity.CENTER }
        val filmBtn = label("▣ ${filmName()}").apply {
            setOnClickListener { pickFilm(recipe.film) { recipe = recipe.copy(film = it); text = "▣ ${filmName()}"; view.recipe = recipe } }
        }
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

        // settings panel over the lower viewfinder: the viewfinder follows exposure and colour live
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.argb(215, 28, 24, 20)); visibility = View.GONE
        }
        fun fillPanel() {
            panel.removeAllViews()
            panel.addView(label("Visor aproximado: exposición y color en vivo (±⅓ de paso). Halo y grano solo se ven en la foto revelada.", 10f))
            panel.addView(controls(recipe, { r -> recipe = r; view.recipe = r }, {}))
            panel.addView(label("LISTO", 12f).apply { setOnClickListener { panel.visibility = View.GONE } })
        }
        root.addView(panel, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { bottomMargin = 320 })

        val plate = LinearLayout(this).apply { gravity = Gravity.CENTER }
        val rollLbl = label("", 12f)
        fun showRoll() { rollLbl.text = if (roll >= ROLL) "ROLLO LLENO" else "FOTO ${roll + 1}/$ROLL" }
        showRoll()
        rollLbl.setOnLongClickListener {
            AlertDialog.Builder(this).setMessage("¿Rebobinar y cargar un rollo nuevo?")
                .setPositiveButton("Rebobinar") { _, _ -> roll = 0; showRoll() }.setNegativeButton("Cancelar", null).show(); true
        }
        plate.addView(rollLbl)
        plate.addView(label("PRESETS", 12f).apply {
            setOnClickListener { pickPreset { filmBtn.text = "▣ ${filmName()}"; view.recipe = recipe; fillPanel() } }
        })
        plate.addView(label("AJUSTES", 12f).apply {
            setOnClickListener { if (panel.visibility == View.VISIBLE) panel.visibility = View.GONE else { fillPanel(); panel.visibility = View.VISIBLE } }
        })
        root.addView(plate, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { topMargin = 150 })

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

        view.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {}
            override fun surfaceChanged(holder: SurfaceHolder, f: Int, width: Int, height: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) { c.close() }
        })
        shutter.setOnClickListener {
            shutter.isEnabled = false; shutter.alpha = 0.4f
            val rc = recipe; val cr = crystal
            panel.visibility = View.GONE
            // back camera: sensor orientation + how the phone is held
            val rot = (c.sensorOrientation + deviceDeg) % 360
            status.text = if (cr) "Revelando cristal por cristal… (beta, tarda)" else "Revelando…"
            Thread {
                val name = "foto_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                report {
                    c.shoot(name)
                    val t0 = System.nanoTime()
                    Bench(this).run(name, 1, rc, rotation = rot, publish = true, crystal = cr)
                    File(dir, "$name.recipe.json").writeText(rc.toJson().put("rotation", rot).toString())
                    // keep the RAWs (dng) for the PC, and the engine's working copies of the last KEEP shots to re-adjust
                    dir.listFiles { f -> f.name.matches(Regex("foto_\\d{8}_\\d{6}\\.u16")) }!!.sortedByDescending { it.name }
                        .drop(KEEP).forEach { f -> f.delete(); File(dir, f.name.replace(".u16", ".short.u16")).delete() }
                    "Revelada con ${filmName(rc.film)} en %.1f s. Mírala en la galería.".format((System.nanoTime() - t0) / 1e9)
                }
                runOnUiThread { shutter.isEnabled = true; shutter.alpha = 1f; roll += 1; showRoll() }
            }.start()
        }
    }

    private fun pickFilm(@Suppress("UNUSED_PARAMETER") current: String, done: (String) -> Unit) {
        val items = films.map { (_, j) -> "${j.optString("nombre")}\n${j.optString("descripcion")}" }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Película")
            .setItems(items) { _, i -> done(films[i].first) }.show()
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
        onCamera = false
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
        onCamera = false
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
        val name = contentResolver.query(uri, arrayOf(MediaStore.Images.Media.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) Regex("ReaFilm_(\\d{8}_\\d{6})").find(it.getString(0))?.let { m -> "foto_" + m.groupValues[1] } else null
        }
        if (name != null && File(dir, "$name.u16").exists()) bar.addView(label("AJUSTAR").apply { setOnClickListener { showAdjust(name, uri) } })
        else bar.addView(label("(solo las últimas $KEEP fotos se ajustan)", 10f))
        root.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { bottomMargin = 80 })
        setContentView(root)
        Thread {   // half size is plenty for the screen and stays well under the canvas limit
            val b = contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = 2 })
            }
            runOnUiThread { iv.setImageBitmap(b) }
        }.start()
    }

    /** Exact re-development of a taken photo from its RAW working copy, with the same engine. */
    private fun showAdjust(name: String, uri: Uri) {
        onCamera = false
        val saved = File(dir, "$name.recipe.json").takeIf { it.exists() }?.let { JSONObject(it.readText()) }
        var r = saved?.let { Recipe.fromJson(it) } ?: recipe
        val rot = saved?.optInt("rotation", 90) ?: 90
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(BODY) }
        val iv = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setBackgroundColor(Color.BLACK) }
        root.addView(iv, LinearLayout.LayoutParams(-1, 0, 1f))
        status = label("Exacto: al soltar se revela de nuevo desde el RAW, con grano y halo (≈1 s, modo rápido). " +
            "GUARDAR crea una foto nueva en la galería.", 10f)
        root.addView(status)
        val pending = AtomicReference<Recipe?>()
        fun load(src: () -> java.io.InputStream?) {
            val b = src()?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = 2 }) }
            runOnUiThread { iv.setImageBitmap(b) }
        }
        fun redevelop(x: Recipe) {
            pending.set(x); runOnUiThread { status.text = "Revelando…" }
            worker.execute {
                val job = pending.getAndSet(null) ?: return@execute   // only the latest request
                report { Bench(this).run(name, 1, job, rotation = rot); load { File(dir, "$name.out.jpg").inputStream() }; "Listo." }
            }
        }
        val film = label("▣ ${filmName(r.film)}", 12f)
        film.setOnClickListener { pickFilm(r.film) { r = r.copy(film = it); film.text = "▣ ${filmName(it)}"; redevelop(r) } }
        root.addView(film)
        root.addView(ScrollView(this).apply { addView(controls(r, { x -> r = x }, { x -> r = x; redevelop(x) })) },
            LinearLayout.LayoutParams(-1, (resources.displayMetrics.heightPixels * 0.42).toInt()))
        val bar = LinearLayout(this).apply { gravity = Gravity.CENTER }
        bar.addView(label("‹ VOLVER").apply { setOnClickListener { showPhoto(uri) } })
        bar.addView(label("GUARDAR").apply {
            setOnClickListener {
                val x = r; val cr = crystal
                status.text = if (cr) "Guardando cristal por cristal… (beta, tarda)" else "Guardando…"
                worker.execute {
                    report {
                        val b = Bench(this@MainActivity); b.run(name, 1, x, rotation = rot, publish = true, crystal = cr)
                        File(dir, "$name.recipe.json").writeText(x.toJson().put("rotation", rot).toString())
                        b.published?.let { u -> runOnUiThread { showPhoto(u) } }
                        "Guardada en la galería."
                    }
                }
            }
        })
        root.addView(bar, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 60 })
        setContentView(root)
        Thread { load { contentResolver.openInputStream(uri) } }.start()
    }

    @Deprecated("Activity back")
    override fun onBackPressed() {
        if (!onCamera) showCamera() else super.onBackPressed()
    }

    /** Runs [block] and shows its text (or the error) in the status line. */
    private fun report(block: () -> String?) {
        val msg = try { block() } catch (t: Throwable) { Log.e(TAG, "fallo", t); "ERROR: ${t.message}" }
        if (msg != null) { Log.i(TAG, msg); runOnUiThread { status.text = msg } }
    }

    override fun onDestroy() { cap?.release(); worker.shutdown(); super.onDestroy() }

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
