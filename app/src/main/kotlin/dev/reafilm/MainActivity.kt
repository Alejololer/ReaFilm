package dev.reafilm

import android.Manifest
import android.animation.ObjectAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaActionSound
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.SurfaceHolder
import android.view.SurfaceView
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
private val AMBER = Color.rgb(240, 170, 60)   // counter digits, sliders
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
            .sortedBy { BOX.keys.indexOf(it) }   // real stocks first, then the experiments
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
    private val camWork = Executors.newSingleThreadExecutor()   // camera opened and closed in order
    private var deviceDeg = 0
    private var onCamera = false
    /** Set while the camera screen is up: take a photo (after the self-timer), and advance the film. */
    private var shoot: (() -> Unit)? = null
    private var windOn: (() -> Unit)? = null
    /** Half-folded: 0 flat, 1 table (viewfinder above the fold), 2 waist-level (viewfinder below it, looking down). */
    private var fold = 0
    private var onFold: ((Int) -> Unit)? = null
    private var onAngle: ((Float) -> Unit)? = null
    private var waist: Boolean
        get() = prefs.getBoolean("waist", false)
        set(v) = prefs.edit().putBoolean("waist", v).apply()
    private val wind = Wind { windOn?.invoke() }
    private val hinge by lazy { Hinge(this) { a ->
        wind.angle(a); onAngle?.invoke(a)
        // only phones that fold across (Flip); with some slack so the layout doesn't flicker around the limit
        val m = resources.displayMetrics
        val half = m.heightPixels > 1.8 * m.widthPixels && a > 50 && a < if (fold > 0) 155f else 140f
        val f = if (!half) 0 else if (waist) 2 else 1
        if (f != fold) { fold = f; onFold?.invoke(f) }
    } }
    private var coverState: (() -> Unit)? = null
    /** An open palm to the camera starts a 3 s countdown; only while the cover display is in use. */
    private var palmShoot: (() -> Unit)? = null
    private val palmOf = lazy { Palm(applicationContext) { runOnUiThread { palmShoot?.invoke() } } }
    private var coverOk = false
    private val cover by lazy { Cover(this) { ok, _ -> coverOk = ok; coverState?.invoke() } }
    private val click by lazy { MediaActionSound().apply { load(MediaActionSound.SHUTTER_CLICK) } }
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

    override fun onResume() { super.onResume(); orient.enable(); hinge.start() }
    override fun onPause() { orient.disable(); hinge.stop(); cover.end(); super.onPause() }

    /** Volume keys are the shutter, as on any camera. */
    override fun onKeyDown(code: Int, e: KeyEvent): Boolean {
        if ((code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_VOLUME_UP) && onCamera && shoot != null) {
            if (e.repeatCount == 0) shoot?.invoke()
            return true
        }
        return super.onKeyDown(code, e)
    }

    private fun label(text: String, size: Float = 15f, color: Int = CREAM) = TextView(this).apply {
        this.text = text; textSize = size; setTextColor(color); typeface = Typeface.MONOSPACE
        letterSpacing = 0.06f; gravity = Gravity.CENTER; setPadding(12.dp, 10.dp, 12.dp, 10.dp)
    }

    private fun plate(radius: Int = 10, color: Int = PLATE) = GradientDrawable().apply { setColor(color); cornerRadius = radius.dp.toFloat() }

    /** Every screen: body colour, drawn clear of the status and gesture bars (edge-to-edge on Android 15+). */
    private fun screen(v: View) {
        if (!onCamera) { shoot = null; palmShoot = null; onAngle = null; windOn = null; onFold = null; coverState = null; cover.end() }
        v.setBackgroundColor(BODY); v.fitsSystemWindows = true; setContentView(v)
    }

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
            val head = LinearLayout(this).apply { setPadding(12.dp, 12.dp, 12.dp, 0) }
            head.addView(text(name, 14f), LinearLayout.LayoutParams(0, -2, 1f))
            val value = text("", 14f, AMBER); head.addView(value)
            val sb = SeekBar(this).apply { max = steps; progressTintList = ColorStateList.valueOf(AMBER); thumbTintList = ColorStateList.valueOf(CREAM); contentDescription = name }
            fun show(v: Float) { value.text = fmt.format(v) }
            loads += { x -> get(x).let { sb.progress = ((it - lo) / (hi - lo) * steps).roundToInt(); show(it) } }
            sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) {
                    if (!user) return
                    val v = lo + (hi - lo) * p / steps; r = set(r, v); show(v); onChange(r)
                }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) = onRelease(r)
            })
            box.addView(head); box.addView(sb, LinearLayout.LayoutParams(-1, 36.dp))
        }
        val lab = FrameLayout(this); val labText = text("", 12f, DIM).apply { setPadding(12.dp, 6.dp, 12.dp, 0) }
        loads += { x ->
            lab.removeAllViews()
            lab.addView(segments(listOf("Automático", "Día", "Noche"), Recipe.LABS.indexOf(x.lab)) { i ->
                r = r.copy(lab = Recipe.LABS[i]); loads.forEach { it(r) }; onChange(r); onRelease(r)
            })
            labText.text = when (x.lab) {
                "dia" -> "Equilibra para sol: con bombillos sale naranja."
                "noche" -> "Equilibra para bombillos: de día sale azul."
                else -> seen?.let { "Midió $it." } ?: "Equilibra para la luz que mide el teléfono." }
        }
        box.addView(text("Laboratorio", 14f).apply { setPadding(12.dp, 10.dp, 12.dp, 6.dp) })
        box.addView(lab, LinearLayout.LayoutParams(-1, -2).apply { setMargins(12.dp, 0, 12.dp, 0) }); box.addView(labText)
        row("Exposición", -2f, 2f, { it.ev }, { x, v -> x.copy(ev = v) }, "%+.1f")
        row("Color: azul a rojo", -1f, 1f, { it.color }, { x, v -> x.copy(color = v) }, "%+.2f")
        row("Halo", 0f, 2f, { it.halo }, { x, v -> x.copy(halo = v) }, "%.2f")
        row("Tamaño del halo", 0.5f, 2f, { it.haloSize }, { x, v -> x.copy(haloSize = v) }, "×%.2f")
        row("Grano", 0f, 2f, { it.grain }, { x, v -> x.copy(grain = v) }, "%.2f")
        loads.forEach { it(r) }
        box.addView(text("Restablecer", 14f, DIM).apply { gravity = Gravity.CENTER; setPadding(12.dp, 16.dp, 12.dp, 16.dp) }.apply {
            setOnClickListener { r = Recipe(r.film); loads.forEach { it(r) }; onChange(r); onRelease(r) }
        })
        return box
    }

    private fun myPresets() = JSONArray(prefs.getString("presets", "[]"))

    private fun savePreset(done: () -> Unit) {
        val input = EditText(this).apply { hint = "Nombre"; setSingleLine() }
        val box = FrameLayout(this).apply { setPadding(20.dp, 8.dp, 20.dp, 0); addView(input) }
        AlertDialog.Builder(this).setTitle("Guardar preset").setView(box).setPositiveButton("Guardar") { _, _ ->
            val n = input.text.toString().ifBlank { filmName() }
            prefs.edit().putString("presets", myPresets().put(recipe.toJson().put("nombre", n)).toString()).apply(); done()
        }.setNegativeButton("Cancelar", null).show()
    }

    private fun deletePreset(i: Int, done: () -> Unit) {
        val mine = myPresets()
        AlertDialog.Builder(this).setMessage("¿Borrar el preset \"${mine.getJSONObject(i).getString("nombre")}\"?").setPositiveButton("Borrar") { _, _ ->
            mine.remove(i); prefs.edit().putString("presets", mine.toString()).apply(); done()
        }.setNegativeButton("Cancelar", null).show()
    }

    /** What a recipe changes from the plain film, in words. */
    private fun changes(r: Recipe): String {
        val d = Recipe(r.film); val out = ArrayList<String>()
        if (r.ev != d.ev) out += "exposición %+.1f".format(r.ev)
        if (r.color != d.color) out += if (r.color > 0) "más cálido" else "más frío"
        if (r.halo != d.halo || r.haloSize != d.haloSize) out += if (r.halo * r.haloSize > d.halo * d.haloSize) "más halo" else "menos halo"
        if (r.grain != d.grain) out += if (r.grain > d.grain) "más grano" else "menos grano"
        if (r.lab != d.lab) out += "laboratorio " + if (r.lab == "dia") "de día" else "de noche"
        return if (out.isEmpty()) "sin cambios" else out.joinToString(", ")
    }

    private fun example(film: String, night: Boolean) =
        runCatching { assets.open("ejemplos/${film}_${if (night) "noche" else "dia"}.jpg").use { BitmapFactory.decodeStream(it) } }.getOrNull()

    /** Reading text: the monospace face stays for the camera's own engravings. */
    private fun text(t: String, size: Float, color: Int = CREAM) = TextView(this).apply { text = t; textSize = size; setTextColor(color) }

    /** One choice out of a few, all in view. */
    private fun segments(names: List<String>, sel: Int, pick: (Int) -> Unit) = LinearLayout(this).apply {
        background = plate(10, Color.BLACK); setPadding(3.dp, 3.dp, 3.dp, 3.dp)
        names.forEachIndexed { i, n ->
            addView(text(n, 14f, if (i == sel) BODY else CREAM).apply {
                gravity = Gravity.CENTER; setPadding(4.dp, 11.dp, 4.dp, 11.dp); isSelected = i == sel
                if (i == sel) background = plate(8, CREAM)
                setOnClickListener { if (i != sel) pick(i) }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
    }

    // ---------------------------------------------------------------- Cámara

    /** The app itself is on a Z Flip's cover display (closed phone). */
    @Suppress("DEPRECATION") private fun isCover() = windowManager.defaultDisplay.displayId != 0 &&
        resources.displayMetrics.run { heightPixels < widthPixels * 1.5f }
    private var wasCover = false

    /** Closing or opening the phone may move the running app to the other display without restarting it. */
    override fun onConfigurationChanged(c: android.content.res.Configuration) {
        super.onConfigurationChanged(c); if (onCamera && isCover() != wasCover) showCamera()
    }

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
        val counter = label("", 12f).apply { background = plate(6, Color.BLACK); setTextColor(AMBER) }
        fun showCounter() { counter.text = "%02d".format(maxOf(ROLL - roll, 0)) + "\nRESTAN" }
        showCounter()
        top.addView(counter, LinearLayout.LayoutParams(-2, -2).apply { marginStart = 8.dp })
        top.addView(label("⚙", 22f).apply { contentDescription = "Ajustes"; setOnClickListener { showSettings() } })
        col.addView(top)

        // viewfinder: the live film preview at 3:4 inside a cream frame, with frame lines
        val finderArea = FrameLayout(this).apply { setPadding(16.dp, 4.dp, 16.dp, 4.dp) }
        val finder = Aspect34(this).apply {
            setPadding(3.dp, 3.dp, 3.dp, 3.dp)
            background = GradientDrawable().apply { setColor(Color.BLACK); setStroke(2.dp, CREAM); cornerRadius = 10.dp.toFloat() }
        }
        val view = FilmPreview(this, c.previewSize) { s -> camWork.execute { report { c.close(); c.open(s); null } } }
        view.recipe = recipe
        c.onLight = { view.luz = it }
        finder.addView(view, FrameLayout.LayoutParams(-1, -1))
        finder.addView(FrameLines(this), FrameLayout.LayoutParams(-1, -1))
        status = label(if (roll >= ROLL) "Rollo lleno: rebobina en Ajustes" else "", 11f).apply {
            setBackgroundColor(Color.argb(140, 0, 0, 0)); visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        }
        finder.addView(status, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        val count = label("", 90f).apply { setShadowLayer(12f, 0f, 0f, Color.BLACK) }   // self-timer
        finder.addView(count, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        finderArea.addView(finder, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        col.addView(finderArea, LinearLayout.LayoutParams(-1, 0, 1f))

        // bottom: last photo, shutter, advance lever
        val bottom = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(24.dp, 12.dp, 24.dp, 20.dp) }
        val thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP; background = plate(8); clipToOutline = true
            contentDescription = "Fotos reveladas"; setOnClickListener { showGallery() }
        }
        fun loadThumb() = Thread {
            val b = photos().firstOrNull()?.let { runCatching { contentResolver.loadThumbnail(it, Size(160, 160), null) }.getOrNull() }
            runOnUiThread { thumb.setImageBitmap(b) }
        }.start()
        loadThumb()
        bottom.addView(thumb, LinearLayout.LayoutParams(56.dp, 56.dp))
        val shutter = View(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(RED); setStroke(6.dp, CREAM) }
            contentDescription = "Disparar"
        }
        fun small(t: String) = label(t, 11f).apply { setPadding(2.dp, 14.dp, 2.dp, 14.dp) }
        val timer = small("")
        fun showTimer() { val s = prefs.getInt("timer", 0); timer.text = if (s == 0) "TIEMPO\nNO" else "TIEMPO\n$s s"; timer.setTextColor(if (s == 0) DIM else CREAM) }
        timer.setOnClickListener { prefs.edit().putInt("timer", when (prefs.getInt("timer", 0)) { 0 -> 3; 3 -> 10; else -> 0 }).apply(); showTimer() }
        showTimer()
        bottom.addView(timer, LinearLayout.LayoutParams(0, -2, 1f))
        bottom.addView(shutter, LinearLayout.LayoutParams(84.dp, 84.dp))
        val outside = small("").apply { contentDescription = "Mostrar el visor en la pantalla externa" }
        bottom.addView(outside, LinearLayout.LayoutParams(0, -2, 1f))
        val lever = View(this).apply { background = plate(4, CREAM); pivotX = 0f }
        val leverBox = FrameLayout(this)
        leverBox.addView(lever, FrameLayout.LayoutParams(48.dp, 10.dp, Gravity.CENTER_VERTICAL or Gravity.START))
        bottom.addView(leverBox, LinearLayout.LayoutParams(56.dp, 56.dp))
        col.addView(bottom)

        // Closed (Z Flip): the app itself runs on the small cover display and the back camera looks at whoever holds it.
        val selfie = isCover(); wasCover = selfie
        // Cover display (Z Flip): whoever poses sees the viewfinder, the countdown and then the developed photo.
        var coverText: TextView? = null; var coverPhoto: ImageView? = null
        fun coverView(ctx: Context) = FrameLayout(ctx).apply {
            setBackgroundColor(Color.BLACK)
            view.coverTurn = prefs.getBoolean("coverTurn", false)
            val content = FrameLayout(ctx).apply { rotation = if (view.coverTurn) 180f else 0f }
            addView(SurfaceView(ctx).apply { holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(h: SurfaceHolder) {}
                override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) { view.cover = h.surface }
                override fun surfaceDestroyed(h: SurfaceHolder) {   // let go of it on the GL thread before it dies
                    view.cover = null; val done = java.util.concurrent.CountDownLatch(1)
                    view.queueEvent { view.dropCover(); done.countDown() }; done.await(300, java.util.concurrent.TimeUnit.MILLISECONDS)
                }
            }) })
            coverPhoto = ImageView(ctx).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setBackgroundColor(Color.BLACK); visibility = View.GONE }
            content.addView(coverPhoto)
            coverText = TextView(ctx).apply { textSize = 90f; setTextColor(CREAM); typeface = Typeface.MONOSPACE; gravity = Gravity.CENTER; setShadowLayer(12f, 0f, 0f, Color.BLACK) }
            content.addView(coverText, FrameLayout.LayoutParams(-1, -1))
            content.addView(TextView(ctx).apply { text = "✋\n3 s"; textSize = 11f; setTextColor(CREAM); typeface = Typeface.MONOSPACE; setPadding(8.dp, 8.dp, 8.dp, 8.dp) },
                FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.CENTER_VERTICAL))
            addView(content)
            setOnClickListener { shoot?.invoke() }
            setOnLongClickListener {   // in case it hangs upside down
                view.coverTurn = !view.coverTurn; prefs.edit().putBoolean("coverTurn", view.coverTurn).apply()
                content.rotation = if (view.coverTurn) 180f else 0f; true
            }
        }
        coverState = {
            outside.visibility = if (selfie) View.GONE else if (coverOk || cover.active) View.VISIBLE else View.INVISIBLE
            outside.setTextColor(if (cover.active) CREAM else DIM); outside.text = if (cover.active) "FUERA\nSÍ" else "FUERA\nNO"
            view.watch = if (cover.active || selfie) { b -> palmOf.value.see(b) } else null   // a wave at the main screen does nothing
            if (!cover.active && !selfie) { coverText = null; coverPhoto = null }
        }
        outside.setOnClickListener { if (cover.active) cover.end() else cover.start(::coverView) }
        coverState?.invoke()

        // Half-folded (Z Flip): one half is the viewfinder, the other the controls. The viewfinder is never taken out of
        // the column (its surface would die and the camera restart): the rest moves around it.
        var hideSheet = {}
        var lastPhoto: ImageView? = null
        fun loadLast() { val iv = lastPhoto ?: return; Thread {
            val b = photos().firstOrNull()?.let { runCatching { contentResolver.loadThumbnail(it, Size(1000, 1000), null) }.getOrNull() }
            runOnUiThread { iv.setImageBitmap(b) } }.start() }
        val gap = FrameLayout(this)   // table: the live controls; waist-level: the last photo, large
        val swap = label("", 12f).apply { background = plate(); setOnClickListener { waist = !waist; fold = if (waist) 2 else 1; onFold?.invoke(fold) } }
        onFold = { f ->
            listOf(top, bottom, gap, swap).forEach { (it.parent as? LinearLayout)?.removeView(it) }
            gap.removeAllViews(); hideSheet()
            val half = resources.displayMetrics.heightPixels / 2 - (root.rootWindowInsets?.systemWindowInsetTop ?: 0)
            val lp = finderArea.layoutParams as LinearLayout.LayoutParams
            lp.height = if (f == 1) half else 0; lp.weight = if (f == 1) 0f else 1f; finderArea.layoutParams = lp
            swap.text = if (f == 1) "⇅  VISOR DE CINTURA" else "⇅  VISOR ARRIBA"
            when (f) {
                0 -> { col.addView(top, 0); col.addView(bottom) }
                1 -> {
                    gap.addView(ScrollView(this).apply { isVerticalFadingEdgeEnabled = true; setFadingEdgeLength(40.dp); addView(controls(recipe, null, { r -> recipe = r; view.recipe = r }, {})) })
                    col.addView(top); col.addView(gap, LinearLayout.LayoutParams(-1, 0, 1f))
                    col.addView(swap, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = 8.dp }); col.addView(bottom)
                }
                else -> {
                    val big = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setPadding(0, 8.dp, 0, 0); contentDescription = "Última foto"; setOnClickListener { showGallery() } }
                    gap.addView(big); lastPhoto = big; loadLast()
                    // top plate and swap button fill the upper half; the viewfinder starts at the fold
                    col.addView(gap, 0); col.addView(top, 1); col.addView(swap, 2, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL }); col.addView(bottom)
                    fun h(v: View) = v.run { measure(View.MeasureSpec.makeMeasureSpec(resources.displayMetrics.widthPixels, View.MeasureSpec.AT_MOST), 0); measuredHeight }
                    gap.layoutParams = LinearLayout.LayoutParams(-1, maxOf(half - h(top) - h(swap), 0))
                }
            }
        }
        if (selfie) {   // viewfinder as tall as it fits, mirrored; controls at its sides; a tap on the picture shoots
            onFold = null; onAngle = { a -> view.mirror = a > 20 }   // closed, the camera already delivers a mirrored picture
            listOf(top, finderArea, bottom).forEach { col.removeView(it) }; top.removeAllViews(); bottom.removeAllViews()
            col.orientation = LinearLayout.HORIZONTAL; finderArea.setPadding(0, 4.dp, 0, 4.dp)
            fun side(vararg v: View) = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; v.forEach { addView(it) }
                col.addView(this, LinearLayout.LayoutParams(0, -1, 1f))
            }
            rollChip.textSize = 9f; rollChip.letterSpacing = 0f; rollChip.setPadding(1.dp, 14.dp, 1.dp, 14.dp); rollChip.gravity = Gravity.CENTER
            thumb.layoutParams = LinearLayout.LayoutParams(44.dp, 44.dp).apply { topMargin = 16.dp }
            shutter.layoutParams = LinearLayout.LayoutParams(52.dp, 52.dp)
            for (v in listOf(rollChip, timer)) v.layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(4.dp, 0, 4.dp, 8.dp) }
            side(rollChip, timer, small("✋ 3 s").apply { setTextColor(DIM); contentDescription = "Muestra la palma para empezar una cuenta de 3 segundos" })
            col.addView(finderArea, LinearLayout.LayoutParams(-2, -1))
            side(shutter, thumb)
            coverPhoto = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setBackgroundColor(Color.BLACK); visibility = View.GONE }
            finder.addView(coverPhoto, FrameLayout.LayoutParams(-1, -1))
            finder.setOnClickListener { shoot?.invoke() }
        } else if (fold > 0) root.post { onFold?.invoke(fold) }

        // Rollos: a sheet over the lower part of the camera; the viewfinder above it follows the controls live
        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; isClickable = true; visibility = View.GONE; setPadding(12.dp, 10.dp, 12.dp, 0)
            background = GradientDrawable().apply { setColor(BODY); setStroke(1.dp, PLATE); val r = 18.dp.toFloat(); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f) }
        }
        root.addView(sheet, FrameLayout.LayoutParams(-1, (resources.displayMetrics.heightPixels * 0.6).toInt(), Gravity.BOTTOM))
        var tab = 0; var night = false
        hideSheet = { sheet.visibility = View.GONE }
        fun load(r: Recipe) { recipe = r; showChip(); view.recipe = r }
        fun fillSheet() {
            sheet.removeAllViews()
            val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            head.addView(segments(listOf("Rollos", "Presets", "Ajustes"), tab) { tab = it; fillSheet() }, LinearLayout.LayoutParams(0, -2, 1f))
            head.addView(text("✕", 20f).apply {
                gravity = Gravity.CENTER; contentDescription = "Cerrar"
                setOnClickListener { if (fold > 0) onFold?.invoke(fold) else sheet.visibility = View.GONE }
            }, LinearLayout.LayoutParams(48.dp, 48.dp))
            sheet.addView(head)
            val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 10.dp, 0, 28.dp) }
            fun edge(on: Boolean) = plate(12).apply { if (on) setStroke(2.dp, AMBER) }
            when (tab) {
                0 -> {
                    val cards = ArrayList<Pair<String, View>>()
                    val pics = ArrayList<Pair<String, ImageView>>()
                    val which = FrameLayout(this)
                    fun showWhich() {
                        which.removeAllViews()
                        which.addView(segments(listOf("Ejemplo de día", "Ejemplo de noche"), if (night) 1 else 0) { night = it == 1; showWhich() })
                        pics.forEach { (id, iv) -> iv.setImageBitmap(example(id, night)) }
                    }
                    list.addView(which)
                    for (two in films.chunked(2)) {
                        val line = LinearLayout(this)
                        two.forEachIndexed { k, (id, j) ->
                            val (boxColor, day, dark) = BOX[id] ?: Triple(DIM, 2, 2)
                            val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(6.dp, 6.dp, 6.dp, 10.dp); background = edge(id == recipe.film) }
                            val pic = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = plate(8); clipToOutline = true }
                            pics += id to pic; card.addView(pic, LinearLayout.LayoutParams(-1, 132.dp))
                            val name = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(4.dp, 8.dp, 4.dp, 2.dp) }
                            name.addView(View(this).apply { background = plate(3, boxColor) }, LinearLayout.LayoutParams(10.dp, 16.dp).apply { marginEnd = 8.dp })
                            name.addView(text(j.optString("nombre", id), 15f).apply { typeface = Typeface.DEFAULT_BOLD })
                            card.addView(name)
                            card.addView(text(j.optString("descripcion"), 12f, DIM).apply { setPadding(4.dp, 0, 4.dp, 6.dp) }, LinearLayout.LayoutParams(-1, 0, 1f))
                            fun stars(n: Int) = "★".repeat(n) + "☆".repeat(3 - n)
                            card.addView(text("Día ${stars(day)}   Noche ${stars(dark)}", 11f, DIM).apply { setPadding(4.dp, 0, 4.dp, 0) })
                            card.setOnClickListener { load(recipe.copy(film = id)); cards.forEach { (c, v) -> v.background = edge(c == id) } }
                            cards += id to card
                            line.addView(card, LinearLayout.LayoutParams(0, -1, 1f).apply { topMargin = 10.dp; if (k == 1) marginStart = 10.dp })
                        }
                        if (two.size == 1) line.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = 10.dp })
                        list.addView(line)
                    }
                    showWhich()
                }
                1 -> {
                    fun item(title: String, r: Recipe, delete: (() -> Unit)?) {
                        val line = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(8.dp, 8.dp, 8.dp, 8.dp); background = edge(r == recipe) }
                        line.addView(ImageView(this).apply {
                            setImageBitmap(example(r.film, (BOX[r.film]?.third ?: 0) > (BOX[r.film]?.second ?: 0))); scaleType = ImageView.ScaleType.CENTER_CROP; background = plate(8); clipToOutline = true
                        }, LinearLayout.LayoutParams(52.dp, 52.dp).apply { marginEnd = 12.dp })
                        val words = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                        words.addView(text(title, 15f).apply { typeface = Typeface.DEFAULT_BOLD })
                        words.addView(text("${filmName(r.film)} · ${changes(r)}", 12f, DIM))
                        line.addView(words, LinearLayout.LayoutParams(0, -2, 1f))
                        if (delete != null) line.addView(text("✕", 16f, DIM).apply { gravity = Gravity.CENTER; contentDescription = "Borrar $title"; setOnClickListener { delete() } }, LinearLayout.LayoutParams(44.dp, 44.dp))
                        line.setOnClickListener { load(r); fillSheet() }
                        list.addView(line, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 8.dp })
                    }
                    fun section(t: String) = list.addView(text(t, 12f, DIM).apply { setPadding(4.dp, 4.dp, 4.dp, 8.dp) })
                    val mine = myPresets()
                    if (mine.length() > 0) section("Míos")
                    for (i in 0 until mine.length()) mine.getJSONObject(i).let { item(it.getString("nombre"), Recipe.fromJson(it)) { deletePreset(i, ::fillSheet) } }
                    section("De fábrica")
                    FACTORY.forEach { (n, r) -> item(n.substringAfter(" · "), r, null) }
                }
                else -> list.addView(controls(recipe, null, { r -> recipe = r; view.recipe = r }, {}))
            }
            sheet.addView(ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(list) }, LinearLayout.LayoutParams(-1, 0, 1f))
            if (tab > 0) sheet.addView(text(if (tab == 1) "Guardar los ajustes actuales" else "Guardar como preset", 15f, BODY).apply {
                gravity = Gravity.CENTER; background = plate(12, CREAM); setPadding(8.dp, 13.dp, 8.dp, 13.dp); setOnClickListener { savePreset { tab = 1; fillSheet() } }
            }, LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 8.dp, 0, 14.dp) })
        }
        rollChip.setOnClickListener { if (selfie) {   // no room for the sheet: next film
            recipe = recipe.copy(film = films[(films.indexOfFirst { it.first == recipe.film } + 1) % films.size].first)
            showChip(); rollChip.text = filmName(); view.recipe = recipe
        } else if (sheet.visibility == View.VISIBLE) sheet.visibility = View.GONE else { fillSheet(); sheet.visibility = View.VISIBLE } }
        if (selfie) rollChip.text = filmName()
        screen(root)

        view.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) { view.camera?.let { s -> camWork.execute { report { c.close(); c.open(s); null } } } }   // back again
            override fun surfaceChanged(holder: SurfaceHolder, f: Int, width: Int, height: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) { camWork.execute { c.close() } }
        })
        var wound = true; var last: String? = null   // the shot on the frame now behind the lens
        windOn = {
            if (!wound) {
                wound = true; status.visibility = View.GONE; shutter.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                ObjectAnimator.ofFloat(lever, "rotation", -35f, 0f).setDuration(350).start()
            }
        }
        leverBox.contentDescription = "Pasar la foto"; leverBox.setOnClickListener { windOn?.invoke() }
        fun fire() {
            val under = if (wound) null else last   // film not advanced: a double exposure, as in a camera without a lock
            click.play(MediaActionSound.SHUTTER_CLICK); shutter.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            ObjectAnimator.ofFloat(lever, "rotation", 0f, -35f).setDuration(250).start()   // lever: frame in use
            val rc = recipe; val md = mode; val cr = md == "cristal"
            var rot = (c.sensorOrientation + deviceDeg) % 360   // back camera: sensor orientation + how the phone is held
            status.visibility = View.VISIBLE
            status.text = when (md) { "cristal" -> "Revelando cristal por cristal… (beta, tarda)"; "pc" -> "Revelando en la PC…"; else -> "Revelando…" }
            Thread {
                val name = "foto_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                report {
                    c.shoot(name); if (c.mirrored) rot = (360 - rot) % 360   // it looks back at the holder, like a front camera: turns the other way
                    if (under != null) c.overlay(under, name); last = name
                    val t0 = System.nanoTime()
                    File(dir, "$name.recipe.json").writeText(rc.toJson().put("rotation", rot).apply { if (under != null) put("sobre", under) }.toString())
                    var where = ""
                    val sent = md == "pc" && under == null && try { onPc(name, rc, rot, true); where = " en la PC"; true }
                        catch (e: Exception) { Log.w(TAG, "PC", e); where = " en el teléfono (la PC no respondió)"; false }
                    if (!sent) Bench(this).run(name, 1, rc, rotation = rot, publish = true, crystal = cr)
                    if (prefs.getBoolean("rawOut", false)) Bench.exportRaw(this, dir, name)
                    // keep the RAWs (dng) for the PC, and the engine's working copies of the last KEEP shots to re-adjust
                    dir.listFiles { f -> f.name.matches(Regex("foto_\\d{8}_\\d{6}\\.u16")) }!!.sortedByDescending { it.name }
                        .drop(KEEP).forEach { f -> f.delete(); File(dir, f.name.replace(".u16", ".short.u16")).delete() }
                    (if (under != null) "Doble exposición revelada" else "Revelada") + " con ${filmName(rc.film)}$where en %.1f s".format((System.nanoTime() - t0) / 1e9)
                }
                runOnUiThread {
                    shutter.isEnabled = true; if (under == null) roll += 1; showCounter(); loadThumb(); loadLast()
                    wound = false
                    if (!prefs.getBoolean("manualWind", false)) windOn?.invoke().also { status.visibility = View.VISIBLE }   // advanced: ready
                    else status.text = "${status.text}\nPasa la foto (palanca${if (hinge.exists) " o bisagra" else ""}), o dispara encima: doble exposición"
                }
                coverPhoto?.let { iv ->   // show them the result for a moment
                    val b = photos().firstOrNull()?.let { runCatching { contentResolver.loadThumbnail(it, Size(1000, 1000), null) }.getOrNull() }
                    runOnUiThread { if (b != null) { iv.setImageBitmap(b); iv.visibility = View.VISIBLE; iv.postDelayed({ iv.visibility = View.GONE }, 4000) } }
                }
            }.start()
        }
        fun tick(s: Int) {
            if (shoot == null || !view.isAttachedToWindow) return   // left the camera meanwhile
            val t = if (s > 0) "$s" else ""
            count.text = t; coverText?.text = t
            if (s == 0) return fire()
            shutter.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            count.postDelayed({ tick(s - 1) }, 1000)
        }
        fun start(s: Int) {
            if (shutter.isEnabled) {
                shutter.isEnabled = false; sheet.visibility = View.GONE; coverPhoto?.visibility = View.GONE; tick(s)
            }
        }
        shoot = { start(prefs.getInt("timer", 0)) }
        palmShoot = { if (cover.active || selfie) start(3) }
        shutter.setOnClickListener { shoot?.invoke() }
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

        section("CÁMARA")
        fun toggle(key: String, t: String, on: () -> Unit = {}) {
            fun txt() = "$t: " + if (prefs.getBoolean(key, false)) "SÍ" else "NO"
            item(txt()) { tv -> prefs.edit().putBoolean(key, !prefs.getBoolean(key, false)).apply(); tv.text = txt(); if (prefs.getBoolean(key, false)) on() }
        }
        toggle("manualWind", "Pasar la foto a mano, con la palanca" + (if (hinge.exists) " o doblando el teléfono" else "") + ". Si no la pasas, dispara encima (doble exposición)")

        section("RAW")
        toggle("rawOut", "Guardar el RAW de cada foto en Descargas/ReaFilm (~50 MB)")
        item("Copiar a Descargas los RAW que ya tomé…") { exportAll() }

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
            "Perfiles de película: spektrafilm (A. Volpato), CC BY-SA 4.0. Detección de la palma: MediaPipe, de Google, Apache 2.0.\n" +
            "Datos de grano: hojas técnicas de Kodak.", 12f, DIM))
        screen(ScrollView(this).apply { addView(col) })
    }

    /** Every RAW in the app's own folder (deleted with the app) copied to Download/ReaFilm. */
    private fun exportAll() {
        val names = dir.listFiles { f -> f.name.matches(Regex("foto_\\d{8}_\\d{6}\\.dng")) }!!.map { it.name.removeSuffix(".dng") }.sorted()
        if (names.isEmpty()) return toast("No hay fotos RAW en el teléfono.")
        val gb = dir.listFiles { f -> f.name.endsWith(".dng") }!!.sumOf { it.length() } / 1e9; val free = dir.usableSpace / 1e9
        AlertDialog.Builder(this).setTitle("Copiar ${names.size} fotos RAW").setMessage("Hasta %.1f GB en Descargas/ReaFilm (hay %.0f GB libres). Las que ya estén ahí se saltan.".format(gb, free))
            .setNegativeButton("Cancelar", null).setPositiveButton("Copiar") { _, _ ->
                batchStop = false
                val d = AlertDialog.Builder(this).setTitle("Copiando RAW").setMessage("0 de ${names.size}").setCancelable(false)
                    .setNegativeButton("Detener") { _, _ -> batchStop = true }.show()
                Thread {
                    var n = 0
                    val msg = try {
                        for (x in names) { if (batchStop || isDestroyed) break; Bench.exportRaw(this, dir, x); n++; runOnUiThread { d.setMessage("$n de ${names.size}") } }
                        "$n fotos RAW en Descargas/ReaFilm."
                    } catch (e: Exception) { Log.w(TAG, "RAW", e); "Se copiaron $n. Falló la siguiente: ${e.message}" }
                    runOnUiThread { if (!isDestroyed) { d.dismiss(); toast(msg) } }
                }.start()
            }.show()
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
        // the PC gets DNGs, one exposure each: double exposures stay on the phone
        val (doubles, names) = dir.listFiles { f -> f.name.matches(Regex("foto_\\d{8}_\\d{6}\\.dng")) }!!.map { it.name.removeSuffix(".dng") }.sortedDescending()
            .partition { n -> File(dir, "$n.recipe.json").let { it.exists() && JSONObject(it.readText()).has("sobre") } }
        if (names.isEmpty()) return toast("No hay fotos RAW en el teléfono.")
        if (doubles.isNotEmpty()) toast("Las dobles exposiciones (${doubles.size}) solo se revelan en el teléfono.")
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
                val sobre = saved?.optString("sobre")?.ifEmpty { null }
                val x = r; val md = if (sobre != null && mode == "pc") "rapido" else mode   // the PC gets DNGs: one exposure each
                val cr = md == "cristal"
                status.text = when (md) { "cristal" -> "Guardando cristal por cristal… (beta, tarda)"; "pc" -> "Revelando en la PC…"; else -> "Guardando…" }
                worker.execute {
                    report {
                        val u = if (md == "pc") onPc(name, x, rot, true)
                            else Bench(this@MainActivity).run { run(name, 1, x, rotation = rot, publish = true, crystal = cr); published!! }
                        File(dir, "$name.recipe.json").writeText(x.toJson().put("rotation", rot).apply { if (sobre != null) put("sobre", sobre) }.toString())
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

    override fun onDestroy() { if (!intent.hasExtra("input") && !intent.hasExtra("mode")) cover.release(); if (palmOf.isInitialized()) palmOf.value.release(); cap?.let { c -> camWork.execute { c.release() } }; camWork.shutdown(); worker.shutdown(); super.onDestroy() }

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
