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
import android.widget.HorizontalScrollView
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
const val KEEP = 5        // photos that keep their RAW working copy (~50 MB each) and can be re-adjusted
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
    private var back: (() -> Unit)? = null   // where the back gesture goes; null: to the camera
    private var galleryAt = 0               // the gallery's scroll, kept while a photo is open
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
        offerPair(intent); Cola.resume(this)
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

    private fun onPc(name: String, r: Recipe, rot: Int, exact: Boolean) = Cola.onPc(this, pc, name, r, rot, exact)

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
        back = null; Cola.onChange = null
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

    /** Opens it in turn with shots and closings. Just after another app (or our last run) let go of it, the first try may fail. */
    private fun openCamera(c: Capture, s: android.view.Surface) = camWork.execute { report {
        for (k in 2 downTo 0) try { c.close(); c.open(s); break } catch (e: Exception) { if (k == 0 || !s.isValid) throw e; Log.w(TAG, "abrir cámara, otra vez: ${e.message}"); Thread.sleep(500) }
        Log.i(TAG, "cámara abierta"); null
    } }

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
        val view = FilmPreview(this, c.previewSize) { s -> openCamera(c, s) }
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
        val blink = View(this).apply { setBackgroundColor(Color.BLACK); alpha = 0f }   // the shutter closing for an instant
        finder.addView(blink, FrameLayout.LayoutParams(-1, -1))
        finderArea.addView(finder, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        col.addView(finderArea, LinearLayout.LayoutParams(-1, 0, 1f))

        // bottom: last photo, shutter, advance lever
        val bottom = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(24.dp, 12.dp, 24.dp, 20.dp) }
        val pic = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = plate(10); clipToOutline = true }
        val badge = text("", 12f, BODY).apply { gravity = Gravity.CENTER; typeface = Typeface.DEFAULT_BOLD; background = plate(11, AMBER); minWidth = 22.dp; setPadding(5.dp, 0, 5.dp, 0) }
        val thumb = FrameLayout(this).apply {   // the last developed photo, and how many are waiting
            addView(pic, FrameLayout.LayoutParams(-1, -1).apply { setMargins(0, 6.dp, 6.dp, 0) })
            addView(badge, FrameLayout.LayoutParams(-2, 22.dp, Gravity.TOP or Gravity.END)); setOnClickListener { galleryAt = 0; showGallery() }
        }
        fun loadThumb(pop: Boolean) = thumbs.execute {
            val b = photos().firstOrNull()?.let { thumbOf(it.uri) }
            runOnUiThread { pic.setImageBitmap(b); if (pop) { pic.scaleX = 0.8f; pic.scaleY = 0.8f; pic.animate().scaleX(1f).scaleY(1f).setDuration(220).start() } }
        }
        fun showQueue() {
            val n = Cola.names().size; badge.text = "$n"; badge.visibility = if (n > 0) View.VISIBLE else View.GONE
            thumb.contentDescription = "Fotos" + if (n > 0) ", $n por revelar" else ""
        }
        loadThumb(false); showQueue()
        bottom.addView(thumb, LinearLayout.LayoutParams(62.dp, 62.dp))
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
        // Cover display (Z Flip): whoever poses sees the viewfinder and the countdown.
        var coverText: TextView? = null; var coverBlink: View? = null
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
            coverBlink = View(ctx).apply { setBackgroundColor(Color.BLACK); alpha = 0f }
            content.addView(coverBlink, FrameLayout.LayoutParams(-1, -1))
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
            if (!cover.active && !selfie) { coverText = null; coverBlink = null }
        }
        outside.setOnClickListener { if (cover.active) cover.end() else cover.start(::coverView) }
        coverState?.invoke()

        // Half-folded (Z Flip): one half is the viewfinder, the other the controls. The viewfinder is never taken out of
        // the column (its surface would die and the camera restart): the rest moves around it.
        var hideSheet = {}
        val gap = FrameLayout(this)   // the live controls
        val swap = label("", 12f).apply { background = plate(); setOnClickListener { waist = !waist; fold = if (waist) 2 else 1; onFold?.invoke(fold) } }
        onFold = { f ->
            listOf(top, bottom, gap, swap).forEach { (it.parent as? LinearLayout)?.removeView(it) }
            gap.removeAllViews(); hideSheet()
            val half = resources.displayMetrics.heightPixels / 2 - (root.rootWindowInsets?.systemWindowInsetTop ?: 0)
            val lp = finderArea.layoutParams as LinearLayout.LayoutParams
            lp.height = if (f == 1) half else 0; lp.weight = if (f == 1) 0f else 1f; finderArea.layoutParams = lp
            swap.text = if (f == 1) "⇅  VISOR DE CINTURA" else "⇅  VISOR ARRIBA"
            if (f > 0) gap.addView(ScrollView(this).apply { isVerticalFadingEdgeEnabled = true; setFadingEdgeLength(40.dp); addView(controls(recipe, null, { r -> recipe = r; view.recipe = r }, {})) })
            val mid = LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL; setMargins(0, 8.dp, 0, 4.dp) }
            when (f) {
                0 -> { col.addView(top, 0); col.addView(bottom) }
                1 -> { col.addView(top); col.addView(gap, LinearLayout.LayoutParams(-1, 0, 1f)); col.addView(swap, mid); col.addView(bottom) }
                else -> {   // the upper half holds the top plate and the controls; the viewfinder starts at the fold
                    col.addView(top, 0); col.addView(gap, 1); col.addView(swap, 2, mid); col.addView(bottom)
                    fun h(v: View) = v.run { measure(View.MeasureSpec.makeMeasureSpec(resources.displayMetrics.widthPixels, View.MeasureSpec.AT_MOST), 0); measuredHeight }
                    gap.layoutParams = LinearLayout.LayoutParams(-1, maxOf(half - h(top) - h(swap) - 12.dp, 0))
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
            thumb.layoutParams = LinearLayout.LayoutParams(52.dp, 52.dp).apply { topMargin = 16.dp }
            shutter.layoutParams = LinearLayout.LayoutParams(52.dp, 52.dp)
            for (v in listOf(rollChip, timer)) v.layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(4.dp, 0, 4.dp, 8.dp) }
            side(rollChip, timer, small("✋ 3 s").apply { setTextColor(DIM); contentDescription = "Muestra la palma para empezar una cuenta de 3 segundos" })
            col.addView(finderArea, LinearLayout.LayoutParams(-2, -1))
            side(shutter, thumb)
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
            override fun surfaceCreated(holder: SurfaceHolder) { view.camera?.let { s -> openCamera(c, s) } }   // back again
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
        /** Takes the shot and returns: writing and developing happen behind, in [Cola]. The next one can follow at once. */
        fun fire() {
            if (dir.usableSpace < 1_000_000_000) return toast("Queda menos de 1 GB libre: no hay espacio para más RAW.")
            val under = if (wound) null else last   // film not advanced: a double exposure, as in a camera without a lock
            val hand = prefs.getBoolean("manualWind", false); val rc = recipe; val md = mode
            val turned = (c.sensorOrientation + deviceDeg) % 360   // back camera: sensor orientation + how the phone is held
            val name = Cola.newName(dir); last = name; Cola.add(name)
            click.play(MediaActionSound.SHUTTER_CLICK); shutter.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            for (v in listOfNotNull(blink, coverBlink)) { v.alpha = 1f; v.animate().alpha(0f).setDuration(180).start() }
            if (under == null) roll += 1; showCounter()
            if (hand) {
                wound = false; ObjectAnimator.ofFloat(lever, "rotation", 0f, -35f).setDuration(250).start()
                status.text = "Pasa la foto (palanca${if (hinge.exists) " o bisagra" else ""}), o dispara encima: doble exposición"; status.visibility = View.VISIBLE
            } else {
                wound = true; ObjectAnimator.ofFloat(lever, "rotation", 0f, -35f, 0f).setDuration(350).start()
                if (roll >= ROLL) { status.text = "Rollo lleno: rebobina en Ajustes"; status.visibility = View.VISIBLE } else status.visibility = View.GONE
            }
            val app = applicationContext; Cola.taking.incrementAndGet()
            camWork.execute {
                val t0 = System.nanoTime(); Cola.slots.acquireUninterruptibly()
                val shot = try { c.grab() } catch (t: Throwable) {
                    Log.e(TAG, "disparo", t); Cola.slots.release(); Cola.taking.decrementAndGet(); Cola.drop(name); Cola.say(app, "No se pudo tomar la foto: ${t.message}"); return@execute
                }
                val t1 = System.nanoTime()
                Cola.save.execute {
                    android.os.Process.setThreadPriority(-8)   // the next shot waits for this
                    try {
                        c.save(name, shot)
                        val rot = if (shot.mirrored) (360 - turned) % 360 else turned   // it looks back at the holder, like a front camera: turns the other way
                        if (under != null) c.overlay(under, name)
                        File(app.getExternalFilesDir(null), "$name.recipe.json").writeText(
                            rc.toJson().put("rotation", rot).put("pendiente", md).apply { if (under != null) put("sobre", under) }.toString())
                        Log.i(TAG, "Tomada $name: captura %.2f s, disco %.2f s".format((t1 - t0) / 1e9, (System.nanoTime() - t1) / 1e9))
                        Cola.develop(app, name)
                    } catch (t: Throwable) { Log.e(TAG, "guardar $name", t); Cola.drop(name); Cola.say(app, "No se pudo guardar la foto: ${t.message}") }
                    finally { Cola.slots.release(); Cola.taking.decrementAndGet() }
                }
            }
        }
        fun tick(s: Int) {
            if (shoot == null || !view.isAttachedToWindow) return   // left the camera meanwhile
            val t = if (s > 0) "$s" else ""
            count.text = t; coverText?.text = t
            if (s == 0) { shutter.isEnabled = true; return fire() }
            shutter.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            count.postDelayed({ tick(s - 1) }, 1000)
        }
        fun start(s: Int) {
            if (shutter.isEnabled) {
                shutter.isEnabled = false; sheet.visibility = View.GONE; tick(s)   // enabled again when the countdown ends
            }
        }
        shoot = { start(prefs.getInt("timer", 0)) }
        palmShoot = { if (cover.active || selfie) start(3) }
        shutter.setOnClickListener { shoot?.invoke() }
        Cola.onChange = { done -> showQueue(); if (done) loadThumb(true) }
    }

    /** Every film as a small card, side by side. */
    private fun filmStrip(sel: String, night: Boolean, pick: (String) -> Unit): View {
        val line = LinearLayout(this).apply { setPadding(12.dp, 0, 12.dp, 0) }
        val cards = ArrayList<Pair<String, View>>()
        fun mark(id: String) = cards.forEach { (f, v) -> v.background = plate(10).apply { if (f == id) setStroke(2.dp, AMBER) } }
        for ((id, _) in films) {
            val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(5.dp, 5.dp, 5.dp, 5.dp); setOnClickListener { mark(id); pick(id) } }
            card.addView(ImageView(this).apply { setImageBitmap(example(id, night)); scaleType = ImageView.ScaleType.CENTER_CROP; background = plate(7); clipToOutline = true }, LinearLayout.LayoutParams(-1, 52.dp))
            card.addView(text(filmName(id), 12f).apply { gravity = Gravity.CENTER; maxLines = 1; setPadding(0, 4.dp, 0, 0) }, LinearLayout.LayoutParams(-1, -2))
            cards += id to card; line.addView(card, LinearLayout.LayoutParams(104.dp, -2).apply { marginEnd = 8.dp })
        }
        mark(sel)
        return HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false; addView(line)
            post { cards.firstOrNull { it.first == sel }?.second?.let { scrollTo(maxOf(it.left - 12.dp, 0), 0) } }
        }
    }

    // ---------------------------------------------------------------- Ajustes

    private fun showSettings() {
        onCamera = false
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(16.dp, 8.dp, 16.dp, 16.dp) }
        col.addView(bar("Ajustes") { showCamera() }.first)
        fun section(t: String) = col.addView(text(t.lowercase().replaceFirstChar { it.uppercase() }.replace("Raw", "RAW").replace("Pc", "PC"), 13f, DIM).apply { setPadding(4.dp, 20.dp, 4.dp, 4.dp) })
        fun item(t: String, click: (TextView) -> Unit) = col.addView(text(t, 15f).apply {
            background = plate(12); setPadding(14.dp, 13.dp, 14.dp, 13.dp); setOnClickListener { click(this) }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 6.dp })

        section("REVELADO")
        val modes = listOf("rapido" to "Rápido", "cristal" to "Cristal por cristal en el teléfono (beta)", "pc" to "Extra Pro en la PC")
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
            fun txt() = "$t: " + if (prefs.getBoolean(key, false)) "sí" else "no"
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
        if (mine.length() == 0) col.addView(text("Aún no hay. Se guardan desde el rollo cargado, en la pestaña Presets.", 13f, DIM).apply { setPadding(4.dp, 4.dp, 4.dp, 4.dp) })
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


    /** A developed photo. Its file name says when it was taken and how: ReaFilm_<date>_<time>_<film>[_cristal|_pc|_pc_extrapro].jpg */
    private inner class Photo(val uri: Uri, file: String) {
        private val m = Regex("ReaFilm_(\\d{8})_(\\d{6})_?([^.]*)").find(file)
        val shot = m?.let { "foto_${it.groupValues[1]}_${it.groupValues[2]}" }   // its RAW and recipe, if still there
        private val how = m?.groupValues?.get(3).orEmpty()
        val film = films.firstOrNull { how.startsWith(it.first) }?.let { filmName(it.first) } ?: "ReaFilm"
        val extra = when { how.contains("_cristal") -> "Cristal por cristal"; how.contains("_pc_extrapro") -> "Extra Pro"; how.contains("_pc") -> "Revelada en la PC"; else -> "" }
        private val date = m?.let { runCatching { SimpleDateFormat("yyyyMMddHHmmss", Locale.US).parse(it.groupValues[1] + it.groupValues[2]) }.getOrNull() }
        val time = date?.let { SimpleDateFormat("HH:mm", Locale.US).format(it) } ?: ""
        val day = date?.let {
            val f = SimpleDateFormat("yyyyMMdd", Locale.US); val now = System.currentTimeMillis()
            when (f.format(it)) { f.format(Date(now)) -> "Hoy"; f.format(Date(now - 86_400_000)) -> "Ayer"; else -> SimpleDateFormat("d 'de' MMMM", Locale("es")).format(it) }
        } ?: "Otras"
    }

    /** The app's own entries in Pictures/ReaFilm, newest first (no storage permission needed for those). */
    private fun photos(): List<Photo> {
        val base = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val out = ArrayList<Photo>()
        contentResolver.query(base, arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME), "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?",
            arrayOf("Pictures/ReaFilm%"), "${MediaStore.Images.Media.DATE_ADDED} DESC, ${MediaStore.Images.Media._ID} DESC")?.use {
            while (it.moveToNext()) out += Photo(ContentUris.withAppendedId(base, it.getLong(0)), it.getString(1))
        }
        return out
    }

    private val thumbs = Executors.newFixedThreadPool(3)
    private val thumbCache = android.util.LruCache<Uri, Bitmap>(150)   // ~360 px each, 0.5 MB
    private fun thumbOf(u: Uri): Bitmap? = thumbCache.get(u)
        ?: runCatching { contentResolver.loadThumbnail(u, Size(360, 360), null) }.getOrNull()?.also { thumbCache.put(u, it) }

    /** Title bar: back arrow, title, small line under it. Returns the bar and that line. */
    private fun bar(title: String, vararg right: View, onBack: () -> Unit): Pair<LinearLayout, TextView> {
        val bar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(4.dp, 4.dp, 12.dp, 4.dp) }
        bar.addView(text("‹", 30f).apply { gravity = Gravity.CENTER; setPadding(0, 0, 0, 4.dp); contentDescription = "Volver"; setOnClickListener { onBack() } }, LinearLayout.LayoutParams(48.dp, 48.dp))
        val words = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val sub = text("", 12f, DIM).apply { visibility = View.GONE }
        words.addView(text(title, 18f).apply { typeface = Typeface.DEFAULT_BOLD; tag = "title" }); words.addView(sub)
        bar.addView(words, LinearLayout.LayoutParams(0, -2, 1f)); right.forEach { bar.addView(it) }
        return bar to sub
    }

    private fun button(t: String, main: Boolean = false, click: () -> Unit) = text(t, 14f, if (main) BODY else CREAM).apply {
        gravity = Gravity.CENTER; background = plate(12, if (main) CREAM else PLATE); setPadding(if (main) 10.dp else 6.dp, 13.dp, if (main) 10.dp else 6.dp, 13.dp); maxLines = 1; setOnClickListener { click() }
    }

    private fun showGallery() {
        onCamera = false
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val (bar, sub) = bar("Fotos", button("Revelar en PC") { batch() }.apply { setPadding(14.dp, 11.dp, 14.dp, 11.dp) }) { showCamera() }
        root.addView(bar)
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(10.dp, 0, 10.dp, 24.dp) }
        val scroll = ScrollView(this).apply { addView(list); isVerticalScrollBarEnabled = false; setOnScrollChangeListener { _, _, y, _, _ -> galleryAt = y } }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val side = (resources.displayMetrics.widthPixels - 20.dp) / 3
        fun section(t: String) = GridLayout(this).also { g ->
            g.columnCount = 3; list.addView(text(t, 14f, DIM).apply { setPadding(4.dp, 14.dp, 4.dp, 8.dp) }); list.addView(g)
        }
        fun tile(g: GridLayout, v: View) = g.addView(v, GridLayout.LayoutParams().apply { width = side - 4.dp; height = side - 4.dp; setMargins(2.dp, 2.dp, 2.dp, 2.dp) })
        fun square() = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; background = plate(8); clipToOutline = true }
        fun fill() {
            val y = galleryAt; list.removeAllViews()
            val waiting = Cola.names(); val all = photos()
            sub.visibility = View.VISIBLE
            sub.text = "${all.size} ${if (all.size == 1) "revelada" else "reveladas"}" + if (waiting.isNotEmpty()) " · ${waiting.size} en cola" else ""
            if (waiting.isNotEmpty()) {
                val g = section("Por revelar")
                for (n in waiting) {
                    val box = FrameLayout(this); val iv = square().apply { alpha = 0.35f }
                    box.addView(iv, FrameLayout.LayoutParams(-1, -1))
                    box.addView(text(if (n == Cola.current) "Revelando…" else "En cola", 13f).apply { gravity = Gravity.CENTER }, FrameLayout.LayoutParams(-1, -1))
                    tile(g, box)
                    thumbs.execute {   // the phone's own picture stands in
                        val b = runCatching { BitmapFactory.decodeFile(File(dir, "$n.jpg").path, BitmapFactory.Options().apply { inSampleSize = 8 }) }.getOrNull()
                            ?.let { b -> Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(rotationOf(n).toFloat()) }, true) }
                        runOnUiThread { iv.setImageBitmap(b) }
                    }
                }
            }
            for ((day, some) in all.groupBy { it.day }) {
                val g = section(day)
                for (p in some) {
                    val iv = square().apply { contentDescription = "${p.film}, ${p.day}, ${p.time}"; setOnClickListener { showPhoto(p.uri) } }
                    tile(g, iv)
                    val ready = thumbCache.get(p.uri)
                    if (ready != null) iv.setImageBitmap(ready) else thumbs.execute { val b = thumbOf(p.uri); runOnUiThread { iv.setImageBitmap(b) } }
                }
            }
            if (all.isEmpty() && waiting.isEmpty()) list.addView(text("Aún no hay fotos. Las que tomes aparecen aquí cuando terminan de revelarse.", 15f, DIM).apply { gravity = Gravity.CENTER; setPadding(24.dp, 120.dp, 24.dp, 0) })
            scroll.post { scroll.scrollTo(0, y) }
        }
        screen(root); fill()
        Cola.onChange = { fill() }
    }

    private fun decodeHalf(open: () -> java.io.InputStream?) =
        open()?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = 2 }) }

    /** One photo, large. Swipe for the next; hold it (or tap Antes) to see the phone's own picture of the same shot. */
    private fun showPhoto(uri: Uri) {
        onCamera = false
        val all = photos(); var at = all.indexOfFirst { it.uri == uri }
        if (at < 0) return showGallery()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val (bar, sub) = bar("") { showGallery() }
        val title = bar.findViewWithTag<TextView>("title"); sub.visibility = View.VISIBLE
        root.addView(bar)
        val stage = FrameLayout(this).apply { clipChildren = true }
        val iv = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        stage.addView(iv, FrameLayout.LayoutParams(-1, -1))
        val tag = text("Antes: cámara del teléfono", 13f).apply { background = plate(14, Color.argb(190, 0, 0, 0)); setPadding(14.dp, 7.dp, 14.dp, 7.dp); visibility = View.GONE }
        stage.addView(tag, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = 12.dp })
        root.addView(stage, LinearLayout.LayoutParams(-1, 0, 1f))
        val actions = LinearLayout(this).apply { setPadding(10.dp, 10.dp, 10.dp, 14.dp) }
        root.addView(actions)
        var after: Bitmap? = null; var before: Bitmap? = null; var showing = false
        val beforeBtn = button("Antes") {}
        fun show(old: Boolean) {
            showing = old && before != null
            iv.setImageBitmap(if (showing) before else after); tag.visibility = if (showing) View.VISIBLE else View.GONE; beforeBtn.text = if (showing) "Después" else "Antes"
        }
        beforeBtn.setOnClickListener { show(!showing) }
        fun load() {
            val p = all[at]; before = null; after = thumbCache.get(p.uri); show(false)
            title.text = p.film
            sub.text = listOf(p.day, p.time, p.extra, "${at + 1} de ${all.size}").filter { it.isNotEmpty() }.joinToString(" · ")
            iv.contentDescription = "Foto con ${p.film}, ${p.day}, ${p.time}"
            actions.removeAllViews()
            fun add(v: View) = actions.addView(v, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(4.dp, 0, 4.dp, 0) })
            val raw = p.shot?.let { File(dir, "$it.jpg") }?.takeIf { it.exists() }
            if (p.shot != null && File(dir, "${p.shot}.u16").exists() && p.shot !in Cola.names()) add(button("Ajustar", true) { showAdjust(p.shot, p.uri) })
            if (raw != null) { beforeBtn.alpha = 0.4f; add(beforeBtn) }
            add(button("Compartir") {
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("image/jpeg")
                    .putExtra(Intent.EXTRA_STREAM, p.uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Compartir"))
            })
            add(button("Borrar") {
                AlertDialog.Builder(this).setMessage("¿Borrar esta foto? No se puede deshacer.\n\nSu RAW, si aún está en el teléfono, no se toca.").setPositiveButton("Borrar") { _, _ ->
                    val ok = runCatching { contentResolver.delete(p.uri, null, null) > 0 }.getOrDefault(false)
                    if (!ok) toast("Android no deja a la app borrar esta foto. Bórrala desde la galería del teléfono.")
                    else all.getOrNull(at + 1).let { it ?: all.getOrNull(at - 1) }?.let { showPhoto(it.uri) } ?: showGallery()
                }.setNegativeButton("Cancelar", null).show()
            })
            thumbs.execute {   // half size is plenty for the screen and stays well under the canvas limit
                val a = runCatching { decodeHalf { contentResolver.openInputStream(p.uri) } }.getOrNull()
                runOnUiThread { if (all[at] === p && a != null) { after = a; if (!showing) iv.setImageBitmap(a) } }
                val b = raw?.let { f -> runCatching { decodeHalf { f.inputStream() } }.getOrNull() }
                    ?.let { b -> Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(rotationOf(p.shot).toFloat()) }, true) }
                runOnUiThread { if (all[at] === p && b != null) { before = b; beforeBtn.alpha = 1f } }
            }
        }
        fun go(d: Int) {   // d: +1 next (older), -1 previous
            val w = stage.width.toFloat()
            iv.animate().translationX(-d * w).setDuration(140).withEndAction { at += d; load(); iv.translationX = d * w; iv.animate().translationX(0f).setDuration(160).start() }.start()
        }
        var x0 = 0f; var moved = false
        val hold = Runnable { show(true) }
        stage.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { x0 = e.x; moved = false; stage.postDelayed(hold, 300) }
                MotionEvent.ACTION_MOVE -> {
                    val d = e.x - x0
                    if (!moved && !showing && kotlin.math.abs(d) > 12.dp) { moved = true; stage.removeCallbacks(hold) }
                    if (moved) iv.translationX = if ((d < 0 && at < all.size - 1) || (d > 0 && at > 0)) d else d / 4   // resists at the ends
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    stage.removeCallbacks(hold); val d = e.x - x0
                    if (!moved) show(false)
                    else if (e.actionMasked == MotionEvent.ACTION_UP && d < -56.dp && at < all.size - 1) go(1)
                    else if (e.actionMasked == MotionEvent.ACTION_UP && d > 56.dp && at > 0) go(-1)
                    else iv.animate().translationX(0f).setDuration(160).start()
                }
            }
            true
        }
        screen(root); root.setBackgroundColor(Color.BLACK); back = { showGallery() }; load()
    }

    /** Exact re-development of a taken photo from its RAW working copy, with the same engine. */
    private fun showAdjust(name: String, uri: Uri) {
        onCamera = false
        val saved = File(dir, "$name.recipe.json").takeIf { it.exists() }?.let { JSONObject(it.readText()) }
        var r = saved?.let { Recipe.fromJson(it) } ?: recipe
        val rot = saved?.optInt("rotation", 90) ?: 90
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun save() {
            val sobre = saved?.optString("sobre")?.ifEmpty { null }
            val x = r; val md = if (sobre != null && mode == "pc") "rapido" else mode   // the PC gets DNGs: one exposure each
            val cr = md == "cristal"
            status.text = when (md) { "cristal" -> "Guardando cristal por cristal, tarda un minuto o más…"; "pc" -> "Revelando en la PC…"; else -> "Guardando…" }
            worker.execute {
                report {
                    val u = if (md == "pc") onPc(name, x, rot, true)
                        else Bench(this@MainActivity).run { run(name, 1, x, rotation = rot, publish = true, crystal = cr); published!! }
                    File(dir, "$name.recipe.json").writeText(x.toJson().put("rotation", rot).apply { if (sobre != null) put("sobre", sobre) }.toString())
                    runOnUiThread { toast("Guardada como foto nueva."); showPhoto(u) }
                    null
                }
            }
        }
        val (bar, sub) = bar("Ajustar", button("Guardar copia", true) { save() }) { showPhoto(uri) }
        status = sub.apply { text = "Se revela de nuevo desde el RAW"; visibility = View.VISIBLE }
        root.addView(bar)
        val iv = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        root.addView(iv, LinearLayout.LayoutParams(-1, 0, 1f).apply { setMargins(0, 4.dp, 0, 8.dp) })
        val pending = AtomicReference<Recipe?>()
        fun redevelop(x: Recipe) {
            pending.set(x); runOnUiThread { status.text = "Revelando…" }
            worker.execute {
                val job = pending.getAndSet(null) ?: return@execute   // only the latest request
                report {
                    Bench(this).run(name, 1, job, rotation = rot)
                    val b = decodeHalf { File(dir, "$name.out.jpg").inputStream() }
                    runOnUiThread { iv.setImageBitmap(b) }; "Así queda, con grano y halo"
                }
            }
        }
        root.addView(filmStrip(r.film, light(name)?.startsWith("noche") == true) { r = r.copy(film = it); redevelop(r) })
        root.addView(ScrollView(this).apply { isVerticalFadingEdgeEnabled = true; setFadingEdgeLength(32.dp); addView(controls(r, light(name), { x -> r = x.copy(film = r.film) }, { x -> r = x.copy(film = r.film); redevelop(r) })) },
            LinearLayout.LayoutParams(-1, (resources.displayMetrics.heightPixels * 0.34).toInt()))
        screen(root); back = { showPhoto(uri) }
        thumbs.execute { val b = runCatching { decodeHalf { contentResolver.openInputStream(uri) } }.getOrNull(); runOnUiThread { iv.setImageBitmap(b) } }
    }

    @Deprecated("Activity back")
    override fun onBackPressed() {
        back?.invoke() ?: if (!onCamera) showCamera() else super.onBackPressed()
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
