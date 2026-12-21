package dev.reafilm

import android.Manifest
import android.animation.ObjectAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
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
private val PLATE = Color.rgb(44, 38, 32)     // raised plates, cards
private val CREAM = Color.rgb(236, 224, 196)  // engraved labels
private val DIM = Color.rgb(160, 150, 130)
private val RED = Color.rgb(190, 60, 40)
private const val KEEP = 5        // photos that keep their RAW working copy (~50 MB each) and can be re-adjusted
private const val ROLL = 36

/** Factory presets: film + the 5 controls. */
private val FACTORY = listOf(
    "Retrato 400 · Natural" to Recipe("portra400"),
    "Retrato 400 · Cálido" to Recipe("portra400", ev = 0.3f, color = 0.4f),
    "Tungsteno 800 · Noche neón" to Recipe("vision500t", halo = 1.3f, grain = 1.1f),
    "Tungsteno 800 · Halo soñado" to Recipe("vision500t", halo = 1.8f, haloSize = 1.6f),
    "Tungsteno 800 · Noche americana" to Recipe("vision500t", ev = -0.7f, lab = "noche"),
    "Retrato 400 · Bombillo dorado" to Recipe("portra400", lab = "dia"),
    "Oro 200 · Verano" to Recipe("gold200", ev = 0.5f, color = 0.3f, grain = 1.2f),
)

/** Film box colour and Día / Noche stars (from each film's description: "mejor con sol", "de noche neutra"…). */
private val BOX = mapOf(
    "portra400" to Triple(Color.rgb(214, 150, 60), 3, 2), "vision500t" to Triple(Color.rgb(60, 110, 170), 2, 3),
    "gold200" to Triple(Color.rgb(222, 180, 40), 3, 1), "fenix200" to Triple(Color.rgb(200, 70, 50), 2, 3),
    "purpura" to Triple(Color.rgb(130, 70, 160), 3, 1), "redscale" to Triple(Color.rgb(170, 40, 30), 3, 1),
    "bn_rojo" to Triple(Color.rgb(120, 120, 120), 3, 1), "azul" to Triple(Color.rgb(40, 80, 200), 2, 2),
)

/** Keeps its child at 3:4 (portrait view of the 4:3 sensor), as large as fits. */
private class Aspect34(ctx: Context) : FrameLayout(ctx) {
    override fun onMeasure(w: Int, h: Int) {
        val aw = MeasureSpec.getSize(w); val ah = MeasureSpec.getSize(h)
        val cw = minOf(aw, ah * 3 / 4); val ch = cw * 4 / 3
        super.onMeasure(MeasureSpec.makeMeasureSpec(cw, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(ch, MeasureSpec.EXACTLY))
    }
}

/** Rangefinder frame lines: corner brackets and a centre mark. */
private class FrameLines(ctx: Context) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(170, 236, 224, 196); strokeWidth = 3f; style = Paint.Style.STROKE }
    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat(); val i = w * 0.08f; val l = w * 0.09f
        for ((x, sx) in listOf(i to 1, w - i to -1)) for ((y, sy) in listOf(i to 1, h - i to -1)) {
            c.drawLine(x, y, x + sx * l, y, p); c.drawLine(x, y, x, y + sy * l, p)
        }
        val m = w * 0.025f
        c.drawLine(w / 2 - m, h / 2, w / 2 + m, h / 2, p); c.drawLine(w / 2, h / 2 - m, w / 2, h / 2 + m, p)
    }
}

/** An old-camera viewfinder that develops each shot on the phone: Cámara, a Rollos sheet over it, Ajustes, galería.
 *  Driven by adb with extras: the GPU benchmark (`--es input synthetic --ei runs 6`) or a capture (`--es mode capture`).
 *  ponytail: one Activity, plain Views (PLAN said Compose; Views avoid new dependencies and the layout is small). */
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
    /** How each shot is developed: rapido, cristal (Extra Pro on the phone), pc (Extra Pro on the PC). */
    private var mode: String
        get() = prefs.getString("mode", null) ?: if (prefs.getBoolean("crystal", false)) "cristal" else "rapido"
        set(v) = prefs.edit().putString("mode", v).apply()
    private val pc by lazy { PcLink(prefs) }
    @Volatile private var batchStop = false
    private var roll: Int
        get() = prefs.getInt("roll", 0)
        set(v) = prefs.edit().putInt("roll", v).apply()
    private val dir by lazy { getExternalFilesDir(null)!! }
    private val worker = Executors.newSingleThreadExecutor()   // one EGL context at a time for re-developing
    private var deviceDeg = 0
    private var onCamera = false
    private val orient by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(d: Int) { if (d >= 0) deviceDeg = ((d + 45) / 90 * 90) % 360 }
        }
    }
    private val Int.dp get() = (this * resources.displayMetrics.density).roundToInt()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (intent.hasExtra("input") || intent.hasExtra("mode")) return runAdb()
        actionBar?.hide()
        // Android 16+ no longer calls onBackPressed by itself
        if (android.os.Build.VERSION.SDK_INT >= 33)
            onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT) { onBackPressed() }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        else showCamera()
        offerPair(intent)
    }

    override fun onNewIntent(i: Intent) { super.onNewIntent(i); offerPair(i) }

    /** The PC's QR (or its USB cable) opened the app with a reafilm:// link. */
    private fun offerPair(i: Intent) {
        if (i.data == null) return
        val p = PcLink.parse(i.data); i.data = null
        if (p == null) { AlertDialog.Builder(this).setMessage("Ese código no es de una PC de tu red.").setPositiveButton("OK", null).show(); return }
        val cable = p.first.startsWith("127.")
        AlertDialog.Builder(this).setTitle("¿Conectar con esta PC?")
            .setMessage("${if (cable) "Por cable USB" else "Dirección: ${p.first}"}\n\nReaFilm le enviará las fotos RAW que pidas revelar ahí. " +
                "Acepta solo si acabas de abrir ReaFilm en tu PC.")
            .setPositiveButton("Conectar") { _, _ -> pc.pair(p); testPc() }.setNegativeButton("Cancelar", null).show()
    }

    private fun toast(t: String) = runOnUiThread { Toast.makeText(this, t, Toast.LENGTH_LONG).show() }

    private fun testPc() = Thread {
        toast(try { "Conectada: ${pc.ping()}" } catch (e: Exception) { "No responde la PC: ${e.message}" })
    }.start()

    /** Rotation saved with the shot (90 = phone upright). */
    private fun rotationOf(name: String) = File(dir, "$name.recipe.json").takeIf { it.exists() }?.let { JSONObject(it.readText()).optInt("rotation", 90) } ?: 90

    private fun onPc(name: String, r: Recipe, rot: Int, exact: Boolean): Uri {
        val jpg = pc.develop(dir, name, r, rot, exact)
        return Bench.publish(this, name, "${r.film}_pc${if (exact) "_extrapro" else ""}") { it.write(jpg) }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<String>, res: IntArray) {
        if (res.firstOrNull() == PackageManager.PERMISSION_GRANTED) showCamera() else finish()
    }

    override fun onResume() { super.onResume(); orient.enable() }
    override fun onPause() { orient.disable(); super.onPause() }

    private fun label(text: String, size: Float = 15f, color: Int = CREAM) = TextView(this).apply {
        this.text = text; textSize = size; setTextColor(color); typeface = Typeface.MONOSPACE
        letterSpacing = 0.06f; gravity = Gravity.CENTER; setPadding(12.dp, 10.dp, 12.dp, 10.dp)
    }

    private fun plate(radius: Int = 10, color: Int = PLATE) = GradientDrawable().apply { setColor(color); cornerRadius = radius.dp.toFloat() }

    /** Every screen: body colour, drawn clear of the status and gesture bars (edge-to-edge on Android 15+). */
    private fun screen(v: View) { v.setBackgroundColor(BODY); v.fitsSystemWindows = true; setContentView(v) }

    private fun filmName(id: String = recipe.film) = films.firstOrNull { it.first == id }?.second?.optString("nombre", id) ?: id

    /** What the lab saw, from the photo's own metadata: "noche, luz cálida ~3000 K". */
    private fun light(name: String) = runCatching {
        val j = JSONObject(File(dir, "$name.json").readText()); val k = j.getInt("luz_k")
        val scene = when { !j.has("ev100") -> ""; j.getDouble("ev100") >= 10 -> "día, "; j.getDouble("ev100") < 4.5 -> "noche, "; else -> "interior o atardecer, " }
        scene + "luz " + when { k < 3600 -> "cálida"; k < 4600 -> "algo cálida"; k < 6200 -> "de día"; else -> "fría" } + " ~${(k + 50) / 100 * 100} K"
    }.getOrNull()

    /** The lab setting and the 5 controls. [seen]: what Auto measured. [onChange] on every move (live viewfinder), [onRelease] when the finger lifts (re-develop). */
    private fun controls(start: Recipe, seen: String?, onChange: (Recipe) -> Unit, onRelease: (Recipe) -> Unit): LinearLayout {
        var r = start
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(8.dp, 0, 8.dp, 4.dp) }
        val loads = ArrayList<(Recipe) -> Unit>()
        fun row(name: String, lo: Float, hi: Float, get: (Recipe) -> Float, set: (Recipe, Float) -> Recipe, fmt: String) {
            val steps = 40
            val txt = label("", 12f).apply { gravity = Gravity.START; setPadding(8.dp, 8.dp, 8.dp, 0) }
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
            box.addView(txt); box.addView(sb, LinearLayout.LayoutParams(-1, 36.dp))
        }
        val lab = label("", 12f).apply { gravity = Gravity.START; background = plate(8, BODY) }
        loads += { x -> lab.text = "LABORATORIO  ⟳  " + when (x.lab) {
            "dia" -> "DÍA\nequilibra para sol; con bombillos sale naranja"
            "noche" -> "NOCHE\nequilibra para bombillos; de día sale azul"
            else -> "AUTOMÁTICO\n" + (seen ?: "equilibra para la luz que mide el teléfono") } }
        lab.setOnClickListener {
            r = r.copy(lab = Recipe.LABS[(Recipe.LABS.indexOf(r.lab) + 1) % 3]); loads.forEach { it(r) }; onChange(r); onRelease(r)
        }
        box.addView(lab, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 6.dp })
        row("EXPOSICIÓN", -2f, 2f, { it.ev }, { x, v -> x.copy(ev = v) }, "%+.1f")
        row("COLOR  azul ⟷ rojo", -1f, 1f, { it.color }, { x, v -> x.copy(color = v) }, "%+.2f")
        row("HALO", 0f, 2f, { it.halo }, { x, v -> x.copy(halo = v) }, "%.2f")
        row("TAMAÑO DEL HALO", 0.5f, 2f, { it.haloSize }, { x, v -> x.copy(haloSize = v) }, "×%.2f")
        row("GRANO  fino ⟷ grueso", 0f, 2f, { it.grain }, { x, v -> x.copy(grain = v) }, "%.2f")
        loads.forEach { it(r) }
        box.addView(label("RESTABLECER · como la película real", 12f, DIM).apply {
            setOnClickListener { r = Recipe(r.film); loads.forEach { it(r) }; onChange(r); onRelease(r) }
        })
        return box
    }

    private fun myPresets() = JSONArray(prefs.getString("presets", "[]"))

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

    // ---------------------------------------------------------------- Cámara

    private fun showCamera() {
        val c = cap ?: try { Capture(this).also { cap = it } } catch (e: Exception) {   // no back camera with RAW
            Log.e(TAG, "sin RAW", e)
            return screen(label("Este teléfono no deja a las apps usar el RAW de la cámara, y ReaFilm revela desde el RAW.\n\n" +
                "Por ahora no puede funcionar aquí.", 15f))
        }
        onCamera = true
        val root = FrameLayout(this)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(col, FrameLayout.LayoutParams(-1, -1))

        // top plate: loaded roll (opens Rollos), frames left, settings
        val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(12.dp, 8.dp, 12.dp, 8.dp) }
        val rollChip = label("", 14f).apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL }
        fun showChip() {
            rollChip.text = "▣  ${filmName()}"
            rollChip.background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(BOX[recipe.film]?.first ?: DIM, PLATE, PLATE)).apply { cornerRadius = 8.dp.toFloat() }
        }
        showChip()
        top.addView(rollChip, LinearLayout.LayoutParams(0, -2, 1f))
        val counter = label("", 12f).apply { background = plate(6, Color.BLACK); setTextColor(Color.rgb(240, 170, 60)) }
        fun showCounter() { counter.text = "%02d".format(maxOf(ROLL - roll, 0)) + "\nRESTAN" }
        showCounter()
        top.addView(counter, LinearLayout.LayoutParams(-2, -2).apply { marginStart = 8.dp })
        top.addView(label("⚙", 22f).apply { setOnClickListener { showSettings() } })
        col.addView(top)

        // viewfinder: the live film preview at 3:4 inside a cream frame, with frame lines
        val finderArea = FrameLayout(this).apply { setPadding(16.dp, 4.dp, 16.dp, 4.dp) }
        val finder = Aspect34(this).apply {
            setPadding(3.dp, 3.dp, 3.dp, 3.dp)
            background = GradientDrawable().apply { setColor(Color.BLACK); setStroke(2.dp, CREAM); cornerRadius = 10.dp.toFloat() }
        }
        val view = FilmPreview(this, c.previewSize) { s -> Thread { report { c.open(s); null } }.start() }
        view.recipe = recipe
        c.onLight = { view.luz = it }
        finder.addView(view, FrameLayout.LayoutParams(-1, -1))
        finder.addView(FrameLines(this), FrameLayout.LayoutParams(-1, -1))
        status = label(if (roll >= ROLL) "Rollo lleno: rebobina en Ajustes" else "", 11f).apply {
            setBackgroundColor(Color.argb(140, 0, 0, 0)); visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        }
        finder.addView(status, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        finderArea.addView(finder, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        col.addView(finderArea, LinearLayout.LayoutParams(-1, 0, 1f))

        // bottom: last photo, shutter, advance lever
        val bottom = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(24.dp, 12.dp, 24.dp, 20.dp) }
        val thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP; background = plate(8); clipToOutline = true
            setOnClickListener { showGallery() }
        }
        fun loadThumb() = Thread {
            val b = photos().firstOrNull()?.let { runCatching { contentResolver.loadThumbnail(it, Size(160, 160), null) }.getOrNull() }
            runOnUiThread { thumb.setImageBitmap(b) }
        }.start()
        loadThumb()
        bottom.addView(thumb, LinearLayout.LayoutParams(56.dp, 56.dp))
        val shutter = View(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(RED); setStroke(6.dp, CREAM) }
        }
        bottom.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        bottom.addView(shutter, LinearLayout.LayoutParams(84.dp, 84.dp))
        bottom.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        val lever = View(this).apply { background = plate(4, CREAM); pivotX = 0f }
        val leverBox = FrameLayout(this)
        leverBox.addView(lever, FrameLayout.LayoutParams(48.dp, 10.dp, Gravity.CENTER_VERTICAL or Gravity.START))
        bottom.addView(leverBox, LinearLayout.LayoutParams(56.dp, 56.dp))
        col.addView(bottom)

        // Rollos: a sheet over the lower part of the camera; the viewfinder above it follows the controls live
        val sheet = ScrollView(this).apply { background = plate(16, Color.argb(240, 28, 24, 20)); visibility = View.GONE }
        root.addView(sheet, FrameLayout.LayoutParams(-1, (resources.displayMetrics.heightPixels * 0.58).toInt(), Gravity.BOTTOM))
        fun fillSheet() {
            val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(12.dp, 4.dp, 12.dp, 24.dp) }
            val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            head.addView(label("ROLLOS", 14f).apply { gravity = Gravity.START }, LinearLayout.LayoutParams(0, -2, 1f))
            head.addView(label("PRESETS", 12f).apply {
                background = plate(); setOnClickListener { pickPreset { showChip(); view.recipe = recipe; fillSheet() } }
            })
            head.addView(label("✕", 18f).apply { setOnClickListener { sheet.visibility = View.GONE } })
            list.addView(head)
            for ((id, j) in films.sortedByDescending { it.first == recipe.film }) {   // loaded roll first
                val (boxColor, day, night) = BOX[id] ?: Triple(DIM, 2, 2)
                val active = id == recipe.film
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL; setPadding(14.dp, 10.dp, 14.dp, 10.dp)
                    background = GradientDrawable().apply {
                        setColor(PLATE); cornerRadius = 10.dp.toFloat(); if (active) setStroke(2.dp, CREAM)
                    }
                }
                val title = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
                title.addView(View(this).apply { background = plate(3, boxColor) }, LinearLayout.LayoutParams(8.dp, 28.dp))
                title.addView(label(j.optString("nombre", id), 15f).apply { gravity = Gravity.START; typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD) },
                    LinearLayout.LayoutParams(0, -2, 1f))
                title.addView(label("DÍA ${"★".repeat(day)}${"☆".repeat(3 - day)}\nNOCHE ${"★".repeat(night)}${"☆".repeat(3 - night)}", 10f, DIM))
                card.addView(title)
                card.addView(label(j.optString("descripcion"), 12f, DIM).apply { gravity = Gravity.START; setPadding(16.dp, 0, 4.dp, 4.dp) })
                val ejemplos = LinearLayout(this)   // the same day and night street scene developed with this film
                for (s in listOf("dia", "noche")) runCatching { assets.open("ejemplos/${id}_$s.jpg").use { BitmapFactory.decodeStream(it) } }.getOrNull()?.let {
                    ejemplos.addView(ImageView(this).apply { setImageBitmap(it); scaleType = ImageView.ScaleType.CENTER_CROP },
                        LinearLayout.LayoutParams(0, 120.dp, 1f).apply { setMargins(2.dp, 4.dp, 2.dp, 4.dp) })
                }
                card.addView(ejemplos)
                if (active) card.addView(controls(recipe, null, { r -> recipe = r; view.recipe = r }, {}))
                else card.setOnClickListener { recipe = recipe.copy(film = id); showChip(); view.recipe = recipe; fillSheet() }
                list.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 8.dp })
            }
            list.addView(label("Visor aproximado: la película se ve en vivo con la exposición y el color (±⅓ de paso). " +
                "El halo y el grano solo aparecen en la foto revelada.", 11f, DIM))
            sheet.removeAllViews(); sheet.addView(list)
        }
        rollChip.setOnClickListener { if (sheet.visibility == View.VISIBLE) sheet.visibility = View.GONE else { fillSheet(); sheet.visibility = View.VISIBLE } }
        screen(root)

        view.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {}
            override fun surfaceChanged(holder: SurfaceHolder, f: Int, width: Int, height: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) { c.close() }
        })
        shutter.setOnClickListener {
            shutter.isEnabled = false; sheet.visibility = View.GONE
            ObjectAnimator.ofFloat(lever, "rotation", 0f, -35f).setDuration(250).start()   // lever: frame in use
            val rc = recipe; val md = mode; val cr = md == "cristal"
            val rot = (c.sensorOrientation + deviceDeg) % 360   // back camera: sensor orientation + how the phone is held
            status.visibility = View.VISIBLE
            status.text = when (md) { "cristal" -> "Revelando cristal por cristal… (beta, tarda)"; "pc" -> "Revelando en la PC…"; else -> "Revelando…" }
            Thread {
                val name = "foto_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                report {
                    c.shoot(name)
                    val t0 = System.nanoTime()
                    File(dir, "$name.recipe.json").writeText(rc.toJson().put("rotation", rot).toString())
                    var where = ""
                    val sent = md == "pc" && try { onPc(name, rc, rot, true); where = " en la PC"; true }
                        catch (e: Exception) { Log.w(TAG, "PC", e); where = " en el teléfono (la PC no respondió)"; false }
                    if (!sent) Bench(this).run(name, 1, rc, rotation = rot, publish = true, crystal = cr)
                    // keep the RAWs (dng) for the PC, and the engine's working copies of the last KEEP shots to re-adjust
                    dir.listFiles { f -> f.name.matches(Regex("foto_\\d{8}_\\d{6}\\.u16")) }!!.sortedByDescending { it.name }
                        .drop(KEEP).forEach { f -> f.delete(); File(dir, f.name.replace(".u16", ".short.u16")).delete() }
                    "Revelada con ${filmName(rc.film)}$where en %.1f s".format((System.nanoTime() - t0) / 1e9)
                }
                runOnUiThread {
                    shutter.isEnabled = true; roll += 1; showCounter(); loadThumb()
                    ObjectAnimator.ofFloat(lever, "rotation", -35f, 0f).setDuration(350).start()   // advanced: ready
                }
            }.start()
        }
    }

    private fun pickFilm(done: (String) -> Unit) {
        val items = films.map { (_, j) -> "${j.optString("nombre")}\n${j.optString("descripcion")}" }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Película").setItems(items) { _, i -> done(films[i].first) }.show()
    }

    // ---------------------------------------------------------------- Ajustes

    private fun showSettings() {
        onCamera = false
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(16.dp, 8.dp, 16.dp, 16.dp) }
        col.addView(label("‹ CÁMARA", 14f).apply { gravity = Gravity.START; setOnClickListener { showCamera() } })
        fun section(t: String) = col.addView(label(t, 12f, DIM).apply { gravity = Gravity.START; setPadding(4.dp, 20.dp, 4.dp, 4.dp) })
        fun item(t: String, click: (TextView) -> Unit) = col.addView(label(t, 14f).apply {
            gravity = Gravity.START; background = plate(); setOnClickListener { click(this) }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 6.dp })

        section("REVELADO")
        val modes = listOf("rapido" to "RÁPIDO", "cristal" to "CRISTAL POR CRISTAL β en el teléfono", "pc" to "EXTRA PRO en la PC")
        fun modeText() = "Modo: " + modes.first { it.first == mode }.second
        item(modeText()) { tv ->
            AlertDialog.Builder(this).setTitle("Cómo revelar").setItems(modes.map { it.second }.toTypedArray()) { _, i ->
                val m = modes[i].first
                fun put() { mode = m; tv.text = modeText() }
                when {
                    m == "cristal" -> AlertDialog.Builder(this).setTitle("Cristal por cristal (beta)")
                        .setMessage("Simula cada cristal de plata. Tarda mucho más (un minuto o más por foto), calienta el teléfono " +
                            "y gasta batería. La diferencia con el modo rápido es mínima.")
                        .setPositiveButton("Activar") { _, _ -> put() }.setNegativeButton("Cancelar", null).show()
                    m == "pc" && pc.host == null -> howToPair()
                    else -> put()
                }
            }.show()
        }

        section("PC")
        if (pc.host == null) item("Conectar con mi PC…") { howToPair() }
        else item("Conectada: ${pc.host!!.let { if (it.startsWith("127.")) "cable USB" else it }}") {
            AlertDialog.Builder(this).setTitle("PC").setItems(arrayOf("Probar la conexión", "Olvidar esta PC")) { _, i ->
                if (i == 0) testPc() else { pc.forget(); if (mode == "pc") mode = "rapido"; showSettings() }
            }.show()
        }

        section("ROLLO")
        item("Rebobinar y cargar un rollo nuevo (${maxOf(ROLL - roll, 0)} de $ROLL restantes)") { tv ->
            AlertDialog.Builder(this).setMessage("¿Rebobinar y cargar un rollo nuevo de $ROLL fotos?")
                .setPositiveButton("Rebobinar") { _, _ -> roll = 0; tv.text = "Rollo nuevo cargado ($ROLL fotos)" }
                .setNegativeButton("Cancelar", null).show()
        }

        section("MIS PRESETS")
        val mine = myPresets()
        if (mine.length() == 0) col.addView(label("Aún no hay. Guárdalos desde Rollos → PRESETS.", 12f, DIM).apply { gravity = Gravity.START })
        for (i in 0 until mine.length()) {
            val n = mine.getJSONObject(i).getString("nombre")
            item("★ $n   ·   ${filmName(mine.getJSONObject(i).optString("film"))}") {
                AlertDialog.Builder(this).setMessage("¿Borrar el preset \"$n\"?").setPositiveButton("Borrar") { _, _ ->
                    mine.remove(i); prefs.edit().putString("presets", mine.toString()).apply(); showSettings()
                }.setNegativeButton("Cancelar", null).show()
            }
        }

        section("ACERCA DE")
        col.addView(ImageView(this).apply { setImageResource(R.drawable.ic_logo); background = plate(18, CREAM); setPadding(10.dp, 10.dp, 10.dp, 10.dp) }, LinearLayout.LayoutParams(96.dp, 96.dp).apply {
            gravity = Gravity.CENTER_HORIZONTAL; topMargin = 8.dp
        })
        col.addView(label("ReaFilm · simulación física de película, revelada en el teléfono desde el RAW.\n\n" +
            "Perfiles de película: spektrafilm (A. Volpato), CC BY-SA 4.0.\n" +
            "Datos de grano: hojas técnicas de Kodak.", 12f, DIM))
        screen(ScrollView(this).apply { addView(col) })
    }

    private fun howToPair() {
        AlertDialog.Builder(this).setTitle("Conectar con mi PC").setMessage("1. En la PC, abre ReaFilm-PC.\n" +
            "2. Con el teléfono en el mismo Wi-Fi, escanea el código QR con la cámara normal del teléfono.\n" +
            "3. Toca CONECTAR LA APP.\n\nLas fotos van directo de tu teléfono a tu PC, sin pasar por internet.")
            .setPositiveButton("Entendido", null).show()
    }

    // ---------------------------------------------------------------- Galería

    /** Every shot that still has its RAW, developed on the PC with the loaded roll, one after another. */
    private fun batch() {
        if (pc.host == null) return howToPair()
        val names = dir.listFiles { f -> f.name.matches(Regex("foto_\\d{8}_\\d{6}\\.dng")) }!!.map { it.name.removeSuffix(".dng") }.sortedDescending()
        if (names.isEmpty()) return toast("No hay fotos RAW en el teléfono.")
        val picked = BooleanArray(names.size) { true }
        val labels = names.map { it.substring(11, 13) + "/" + it.substring(9, 11) + "  " + it.substring(14, 16) + ":" + it.substring(16, 18) }.toTypedArray()
        val r = recipe
        fun go(exact: Boolean) {
            val list = names.filterIndexed { i, _ -> picked[i] }
            if (list.isEmpty()) return
            batchStop = false
            val d = AlertDialog.Builder(this).setTitle("Revelando en la PC").setMessage("0 de ${list.size}").setCancelable(false)
                .setNegativeButton("Detener") { _, _ -> batchStop = true }.show()
            Thread {
                var ok = 0; var fail = 0; var why = ""
                for (n in list) {
                    if (batchStop || isDestroyed) break
                    try { onPc(n, r, rotationOf(n), exact); ok++ } catch (e: Exception) {
                        Log.w(TAG, "lote $n", e); fail++; why = "\n${e.message}"
                        if (ok == 0 && fail == 2) break   // the PC is gone: don't wait out the whole list
                    }
                    runOnUiThread { d.setMessage("${ok + fail} de ${list.size}" + if (fail > 0) "  ·  $fail con error" else "") }
                }
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    d.dismiss(); showGallery()
                    AlertDialog.Builder(this).setMessage("$ok reveladas con ${filmName(r.film)}" + if (fail > 0) ", $fail con error.$why" else ".")
                        .setPositiveButton("OK", null).show()
                }
            }.start()
        }
        AlertDialog.Builder(this).setTitle("Revelar en la PC con ${filmName(r.film)}")
            .setMultiChoiceItems(labels, picked) { _, i, on -> picked[i] = on }
            .setPositiveButton("Rápido") { _, _ -> go(false) }.setNeutralButton("Extra Pro") { _, _ -> go(true) }
            .setNegativeButton("Cancelar", null).show()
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
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val bar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(8.dp, 4.dp, 8.dp, 4.dp) }
        bar.addView(label("‹ CÁMARA", 14f).apply { setOnClickListener { showCamera() } })
        bar.addView(label("Fotos reveladas", 13f, DIM), LinearLayout.LayoutParams(0, -2, 1f))
        bar.addView(label("LOTE EN PC", 12f).apply { background = plate(); setOnClickListener { batch() } })
        root.addView(bar)
        val list = photos()
        val cols = 3; val side = resources.displayMetrics.widthPixels / cols
        val grid = GridLayout(this).apply { columnCount = cols }
        for (uri in list) {
            val iv = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP; setPadding(2.dp, 2.dp, 2.dp, 2.dp)
                setOnClickListener { showPhoto(uri) }
            }
            grid.addView(iv, GridLayout.LayoutParams().apply { width = side; height = side })
            Thread {
                val b = runCatching { contentResolver.loadThumbnail(uri, Size(side, side), null) }.getOrNull()
                runOnUiThread { iv.setImageBitmap(b) }
            }.start()
        }
        root.addView(if (list.isEmpty()) label("Aún no hay fotos.", 13f, DIM) else ScrollView(this).apply { addView(grid) },
            LinearLayout.LayoutParams(-1, -1))
        screen(root)
    }

    /** foto_<fecha_hora> from the gallery entry's file name (ReaFilm_<fecha_hora>_<film>.jpg). */
    private fun shotName(uri: Uri) = contentResolver.query(uri, arrayOf(MediaStore.Images.Media.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) Regex("ReaFilm_(\\d{8}_\\d{6})").find(it.getString(0))?.let { m -> "foto_" + m.groupValues[1] } else null
    }

    private fun decodeHalf(open: () -> java.io.InputStream?) =
        open()?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = 2 }) }

    private fun showPhoto(uri: Uri) {
        onCamera = false
        val name = shotName(uri)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val iv = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setBackgroundColor(Color.BLACK) }
        root.addView(iv, LinearLayout.LayoutParams(-1, 0, 1f))
        // before / after: hold to see the phone's own photo of the same shot
        val phoneJpg = name?.let { File(dir, "$it.jpg") }?.takeIf { it.exists() }
        val hint = label(if (phoneJpg != null) "Mantén pulsada la foto: antes (cámara del teléfono) / después" else "", 11f, DIM)
        root.addView(hint)
        val bar = LinearLayout(this).apply { gravity = Gravity.CENTER; setPadding(0, 4.dp, 0, 12.dp) }
        bar.addView(label("‹ GALERÍA", 13f).apply { setOnClickListener { showGallery() } })
        bar.addView(label("COMPARTIR", 13f).apply {
            setOnClickListener {
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("image/jpeg")
                    .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Compartir"))
            }
        })
        if (name != null && File(dir, "$name.u16").exists()) bar.addView(label("AJUSTAR", 13f).apply { background = plate(); setOnClickListener { showAdjust(name, uri) } })
        root.addView(bar)
        screen(root)
        Thread {   // half size is plenty for the screen and stays well under the canvas limit
            val after = decodeHalf { contentResolver.openInputStream(uri) }
            val before = phoneJpg?.let { f ->
                val rot = rotationOf(name!!)
                decodeHalf { f.inputStream() }?.let { b -> Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(rot.toFloat()) }, true) }
            }
            runOnUiThread {
                iv.setImageBitmap(after)
                if (before != null) iv.setOnTouchListener { _, e ->
                    when (e.action) {
                        MotionEvent.ACTION_DOWN -> { iv.setImageBitmap(before); hint.text = "ANTES · cámara del teléfono" }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { iv.setImageBitmap(after); hint.text = "DESPUÉS · ReaFilm" }
                    }
                    true
                }
            }
        }.start()
    }

    /** Exact re-development of a taken photo from its RAW working copy, with the same engine. */
    private fun showAdjust(name: String, uri: Uri) {
        onCamera = false
        val saved = File(dir, "$name.recipe.json").takeIf { it.exists() }?.let { JSONObject(it.readText()) }
        var r = saved?.let { Recipe.fromJson(it) } ?: recipe
        val rot = saved?.optInt("rotation", 90) ?: 90
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val iv = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setBackgroundColor(Color.BLACK) }
        root.addView(iv, LinearLayout.LayoutParams(-1, 0, 1f))
        status = label("Exacto: al soltar un control se revela de nuevo desde el RAW, con grano y halo (≈1 s). " +
            "GUARDAR crea una foto nueva en la galería.", 11f, DIM).apply { minLines = 3 }   // fixed height: the photo doesn't jump
        root.addView(status)
        val pending = AtomicReference<Recipe?>()
        fun redevelop(x: Recipe) {
            pending.set(x); runOnUiThread { status.text = "Revelando…" }
            worker.execute {
                val job = pending.getAndSet(null) ?: return@execute   // only the latest request
                report {
                    Bench(this).run(name, 1, job, rotation = rot)
                    val b = decodeHalf { File(dir, "$name.out.jpg").inputStream() }
                    runOnUiThread { iv.setImageBitmap(b) }; "Listo."
                }
            }
        }
        val film = label("▣  ${filmName(r.film)}", 13f).apply { background = plate() }
        film.setOnClickListener { pickFilm { r = r.copy(film = it); film.text = "▣  ${filmName(it)}"; redevelop(r) } }
        root.addView(film, LinearLayout.LayoutParams(-1, -2).apply { setMargins(16.dp, 4.dp, 16.dp, 0) })
        root.addView(ScrollView(this).apply { addView(controls(r, light(name), { x -> r = x }, { x -> r = x; redevelop(x) })) },
            LinearLayout.LayoutParams(-1, (resources.displayMetrics.heightPixels * 0.36).toInt()))
        val bar = LinearLayout(this).apply { gravity = Gravity.CENTER; setPadding(0, 4.dp, 0, 12.dp) }
        bar.addView(label("‹ VOLVER", 13f).apply { setOnClickListener { showPhoto(uri) } })
        bar.addView(label("GUARDAR", 13f).apply {
            background = plate()
            setOnClickListener {
                val x = r; val md = mode; val cr = md == "cristal"
                status.text = when (md) { "cristal" -> "Guardando cristal por cristal… (beta, tarda)"; "pc" -> "Revelando en la PC…"; else -> "Guardando…" }
                worker.execute {
                    report {
                        val u = if (md == "pc") onPc(name, x, rot, true)
                            else Bench(this@MainActivity).run { run(name, 1, x, rotation = rot, publish = true, crystal = cr); published!! }
                        File(dir, "$name.recipe.json").writeText(x.toJson().put("rotation", rot).toString())
                        runOnUiThread { showPhoto(u) }
                        "Guardada en la galería."
                    }
                }
            }
        })
        root.addView(bar)
        screen(root)
        Thread { val b = decodeHalf { contentResolver.openInputStream(uri) }; runOnUiThread { iv.setImageBitmap(b) } }.start()
    }

    @Deprecated("Activity back")
    override fun onBackPressed() {
        if (!onCamera) showCamera() else super.onBackPressed()
    }

    /** Runs [block] and shows its text (or the error) in the status line. */
    private fun report(block: () -> String?) {
        val msg = try { block() } catch (t: Throwable) { Log.e(TAG, "fallo", t); "ERROR: ${t.message}" }
        if (msg != null) { Log.i(TAG, msg); runOnUiThread { status.text = msg; status.visibility = View.VISIBLE } }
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
                    intent.getFloatExtra("halosize", 1f), intent.getFloatExtra("grain", 1f), intent.getStringExtra("lab") ?: "auto"),
                    crystal = intent.getBooleanExtra("crystal", false))
            } catch (t: Throwable) {
                Log.e(TAG, "fallo", t); "ERROR: $t"
            }
            report.lines().forEach { Log.i(TAG, it) }
            runOnUiThread { tv.text = report }
        }.start()
    }
}
