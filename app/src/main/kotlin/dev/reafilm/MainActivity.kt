package dev.reafilm

import android.Manifest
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

/** A built-in preset, in plain words: film box colour, when it works best, what it does. */
private class Box(val color: Int, val best: String, val text: String)
private val BOX = mapOf(
    "portra400" to Box(Color.rgb(214, 150, 60), "Mejor de día", "Colores naturales y suaves, piel cálida."),
    "vision500t" to Box(Color.rgb(60, 110, 170), "Mejor de noche", "Hecha para la noche: resplandor rojo alrededor de las luces."),
    "gold200" to Box(Color.rgb(222, 180, 40), "Mejor de día", "Cálida y amarilla, como un álbum familiar."),
    "fenix200" to Box(Color.rgb(200, 70, 50), "Mejor de noche", "Textura gruesa y mucho resplandor rojo en las luces."),
    "purpura" to Box(Color.rgb(130, 70, 160), "Mejor de día", "Lo verde sale morado y lo azul, verde. Se nota más con plantas."),
    "redscale" to Box(Color.rgb(170, 40, 30), "Mejor de día", "Todo en rojo, naranja y amarillo."),
    "bn_rojo" to Box(Color.rgb(120, 120, 120), "Mejor de día", "Blanco y negro: cielo casi negro, nubes y piel claras."),
    "azul" to Box(Color.rgb(40, 80, 200), "Día y noche", "Todo azulado; de noche las luces brillan en azul."),
)

/** "Mezclar dos fotos" (a double exposure). [first] waits in [Cola], undeveloped, until the second one or a cancel. */
private object Mix {
    var on = false
    var first: String? = null
}

/** Behind small controls that go over the picture. */
private val GLASS = Color.argb(150, 20, 17, 14)

/** One light setting: name, what it does. Same order as [Recipe.LABS]. */
private val LIGHTS = listOf(
    "Automática" to "Recomendada. El teléfono mide la luz de cada foto y los colores salen naturales.",
    "Siempre de día" to "Natural con sol. Con bombillos, todo sale naranja.",
    "Siempre de noche" to "Natural con bombillos. De día, todo sale azul.",
)

/** Camera work, one thing at a time for the whole app: a closed phone may create the activity twice in a row, and the old one
 *  must not take the camera back from the new one. */
private val camWork = Executors.newSingleThreadExecutor()   // camera opened and closed in order

/** Keeps its child at 3:4 (portrait view of the 4:3 sensor), as large as fits, or [fill]ing the space and cut by it. */
private class Aspect34(ctx: Context, private val fill: Boolean) : FrameLayout(ctx) {
    override fun onMeasure(w: Int, h: Int) {
        val aw = MeasureSpec.getSize(w); val ah = MeasureSpec.getSize(h)
        val cw = if (fill) maxOf(aw, ah * 3 / 4) else minOf(aw, ah * 3 / 4); val ch = cw * 4 / 3
        super.onMeasure(MeasureSpec.makeMeasureSpec(cw, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(ch, MeasureSpec.EXACTLY))
    }
}

/** Rangefinder frame lines: corner brackets where the photo ends (its edges), and a centre mark. */
private class FrameLines(ctx: Context) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(170, 236, 224, 196); strokeWidth = 3f; style = Paint.Style.STROKE }
    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat(); val i = w * 0.02f; val l = w * 0.07f
        for ((x, sx) in listOf(i to 1, w - i to -1)) for ((y, sy) in listOf(i to 1, h - i to -1)) {
            c.drawLine(x, y, x + sx * l, y, p); c.drawLine(x, y, x, y + sy * l, p)
        }
        val m = w * 0.025f
        c.drawLine(w / 2 - m, h / 2, w / 2 + m, h / 2, p); c.drawLine(w / 2, h / 2 - m, w / 2, h / 2 + m, p)
    }
}

/** An old-camera viewfinder that develops each shot on the phone: cámara, presets under it, ajustes, galería.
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
    /** The look and the light setting for the next shot. */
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
    private val dir by lazy { getExternalFilesDir(null)!! }
    private val worker = Executors.newSingleThreadExecutor()   // one EGL context at a time for re-developing
    private var deviceDeg = 0
    private var onCamera = false
    private var back: (() -> Unit)? = null   // where the back gesture goes; null: to the camera
    private var galleryAt = 0               // the gallery's scroll, kept while a photo is open
    private var needsCamera = false         // the "allow the camera" screen is up
    /** Set while the camera screen is up: take a photo (after the self-timer), or stop the countdown. */
    private var shoot: (() -> Unit)? = null
    /** Half-folded: 0 flat, 1 table (viewfinder above the fold), 2 waist-level (viewfinder below it, looking down). */
    private var fold = 0
    private var onFold: ((Int) -> Unit)? = null
    private var onAngle: ((Float) -> Unit)? = null
    private var waist: Boolean
        get() = prefs.getBoolean("waist", false)
        set(v) = prefs.edit().putBoolean("waist", v).apply()
    private val hinge by lazy { Hinge(this) { a ->
        onAngle?.invoke(a)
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
            askCamera()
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
            .setMessage("${if (cable) "Por cable USB" else "Dirección: ${p.first}"}\n\nReaFilm le enviará las fotos que pidas revelar ahí. " +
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
        if (res.firstOrNull() == PackageManager.PERMISSION_GRANTED) return showCamera()
        val ask = shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)   // false: Android will not ask again
        message("ReaFilm necesita la cámara", "Sin ese permiso no puede tomar fotos. Las fotos no se suben a internet.", if (ask) "Dar permiso" else "Abrir los permisos") {
            if (ask) askCamera() else startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
        needsCamera = true
    }

    private fun askCamera() = requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)

    override fun onResume() {
        super.onResume(); orient.enable(); hinge.start()
        if (needsCamera && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) showCamera()
    }
    override fun onPause() { orient.disable(); hinge.stop(); cover.end(); super.onPause() }

    /** Volume keys are the shutter, as on any camera. */
    override fun onKeyDown(code: Int, e: KeyEvent): Boolean {
        if ((code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_VOLUME_UP) && onCamera && shoot != null) {
            if (e.repeatCount == 0) shoot?.invoke()
            return true
        }
        return super.onKeyDown(code, e)
    }

    private fun plate(radius: Int = 10, color: Int = PLATE) = GradientDrawable().apply { setColor(color); cornerRadius = radius.dp.toFloat() }

    /** Every screen: body colour, drawn clear of the status and gesture bars (edge-to-edge on Android 15+). */
    private fun screen(v: View) {
        back = null; Cola.onChange = null; needsCamera = false
        if (!onCamera) { shoot = null; palmShoot = null; onAngle = null; onFold = null; coverState = null; cover.end() }
        v.setBackgroundColor(BODY); v.fitsSystemWindows = true; setContentView(v)
    }

    /** A screen that only explains something, with at most one way on. */
    private fun message(title: String, body: String, action: String? = null, click: () -> Unit = {}) {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(32.dp, 24.dp, 32.dp, 24.dp) }
        col.addView(text(title, 22f).apply { typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER })
        col.addView(text(body, 16f, DIM).apply { gravity = Gravity.CENTER; setPadding(0, 12.dp, 0, 24.dp) })
        if (action != null) col.addView(button(action, true, click), LinearLayout.LayoutParams(-1, -2))
        screen(ScrollView(this).apply { isFillViewport = true; addView(col) })
    }

    private fun filmName(id: String = recipe.film) = films.firstOrNull { it.first == id }?.second?.optString("nombre", id) ?: id

    /** What the lab saw, from the photo's own metadata: "noche, luz cálida". */
    private fun light(name: String) = runCatching {
        val j = JSONObject(File(dir, "$name.json").readText()); val k = j.getInt("luz_k")
        val scene = when { !j.has("ev100") -> ""; j.getDouble("ev100") >= 10 -> "día, "; j.getDouble("ev100") < 4.5 -> "noche, "; else -> "interior o atardecer, " }
        scene + "luz " + when { k < 3600 -> "cálida"; k < 4600 -> "algo cálida"; k < 6200 -> "de día"; else -> "fría" }
    }.getOrNull()

    // ---------------------------------------------------------------- Presets y Personalizado

    private fun myPresets() = JSONArray(prefs.getString("presets", "[]"))
    private fun putPresets(a: JSONArray) = prefs.edit().putString("presets", a.toString()).apply()

    /** The same look, whatever the light setting (that one is not part of a look). */
    private fun same(a: Recipe, b: Recipe) = a.copy(lab = "auto") == b.copy(lab = "auto")

    /** The preset [r] is exactly equal to, the user's own first. Null: it has been tuned, "Personalizado". */
    private fun presetName(r: Recipe): String? {
        val mine = myPresets()
        for (i in 0 until mine.length()) mine.getJSONObject(i).let { if (same(Recipe.fromJson(it), r)) return it.getString("nombre") }
        return if (same(r, Recipe(r.film))) filmName(r.film) else null
    }

    private fun lookName(r: Recipe) = presetName(r) ?: "Personalizado"

    /** Asks for a preset's name; one already taken gets a number. */
    private fun askName(title: String, now: String, taken: List<String>, done: (String) -> Unit) {
        val input = EditText(this).apply { setText(now); setSelectAllOnFocus(true); setSingleLine(); inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES; contentDescription = "Nombre del preset" }
        val box = FrameLayout(this).apply { setPadding(20.dp, 8.dp, 20.dp, 0); addView(input) }
        val d = AlertDialog.Builder(this).setTitle(title).setView(box).setPositiveButton("Guardar") { _, _ ->
            val n = input.text.toString().trim().ifEmpty { now }
            done(if (n !in taken) n else generateSequence(2) { it + 1 }.map { "$n $it" }.first { it !in taken })
        }.setNegativeButton("Cancelar", null).create()
        d.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE); d.show(); input.requestFocus()
    }

    private fun taken(but: Int = -1) = films.map { filmName(it.first) } + myPresets().let { a -> (0 until a.length()).filter { it != but }.map { a.getJSONObject(it).getString("nombre") } }

    private fun editPreset(i: Int, done: () -> Unit) {
        val mine = myPresets(); val n = mine.getJSONObject(i).getString("nombre")
        AlertDialog.Builder(this).setTitle(n).setItems(arrayOf("Cambiar nombre", "Borrar")) { _, k ->
            if (k == 0) askName("Cambiar nombre", n, taken(i)) { mine.getJSONObject(i).put("nombre", it); putPresets(mine); done() }
            else AlertDialog.Builder(this).setMessage("¿Borrar el preset \"$n\"? Tus fotos no cambian.").setPositiveButton("Borrar") { _, _ ->
                mine.remove(i); putPresets(mine); done()
            }.setNegativeButton("Cancelar", null).show()
        }.show()
    }

    /** What a recipe changes from the plain film, in words. */
    private fun changes(r: Recipe): String {
        val d = Recipe(r.film); val out = arrayListOf(filmName(r.film))
        if (r.ev != d.ev) out += if (r.ev > 0) "más claro" else "más oscuro"
        if (r.color != d.color) out += if (r.color > 0) "más cálido" else "más frío"
        if (r.halo != d.halo || r.haloSize != d.haloSize) out += if (r.halo * r.haloSize > d.halo * d.haloSize) "más resplandor" else "menos resplandor"
        if (r.grain != d.grain) out += if (r.grain > d.grain) "más textura" else "menos textura"
        return out.joinToString(", ")
    }

    private val examples = HashMap<String, Bitmap?>()
    private fun example(film: String, night: Boolean) = "${film}_${if (night) "noche" else "dia"}".let { n ->
        examples.getOrPut(n) { runCatching { assets.open("ejemplos/$n.jpg").use { BitmapFactory.decodeStream(it) } }.getOrNull() }
    }

    private fun picture(b: Bitmap?, radius: Int = 8) = ImageView(this).apply { setImageBitmap(b); scaleType = ImageView.ScaleType.CENTER_CROP; background = plate(radius); clipToOutline = true }

    private fun edge(on: Boolean) = plate(12).apply { if (on) setStroke(2.dp, AMBER) }

    /** The one way to choose a look, on the camera and when re-developing a photo: the presets as cards, and Personalizado
     *  (any film, five sliders, save it as a preset). [set] gets every move; its flag is true when the finger lifts.
     *  [corner]: a button at the top right. [short]: presets only, for the tiny cover display. */
    private fun looks(get: () -> Recipe, corner: View, short: Boolean = false, set: (Recipe, Boolean) -> Unit): LinearLayout {
        var tab = if (short || presetName(get()) != null) 0 else 1
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; isClickable = true; setPadding(12.dp, 10.dp, 12.dp, 0) }
        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }; val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val tabs = FrameLayout(this)
        head.addView(tabs, LinearLayout.LayoutParams(0, -2, 1f)); head.addView(corner, LinearLayout.LayoutParams(-2, 48.dp).apply { marginStart = 10.dp })
        box.addView(head); box.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        fun fill() {
            tabs.removeAllViews(); body.removeAllViews()
            tabs.addView(if (short) text("Presets", 18f).apply { typeface = Typeface.DEFAULT_BOLD } else segments(listOf("Presets", "Personalizado"), tab) { tab = it; fill() })
            val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 4.dp, 0, 20.dp) }
            val scroll = ScrollView(this).apply { isVerticalFadingEdgeEnabled = true; setFadingEdgeLength(24.dp); addView(list) }
            body.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
            if (tab == 0) {
                val on = presetCards(list, get(), { fill(); set(get(), true) }) { x -> set(if (x.lab == "auto") x.copy(lab = get().lab) else x, true) }   // the light is a setting, not part of a look
                if (on != null) scroll.post { scroll.scrollTo(0, maxOf((on.parent as View).top - 40.dp, 0)) }
                return
            }
            val save = button("Guardar como preset", true) {
                askName("Guardar como preset", "Mi ${filmName(get().film)}", taken()) { n ->
                    putPresets(myPresets().put(get().copy(lab = "auto").toJson().put("nombre", n))); tab = 0; fill(); set(get(), true)
                }
            }
            val reset = button("Quitar cambios") {}
            fun buttons() {
                for ((b, on) in listOf(reset to !same(get(), Recipe(get().film)), save to (presetName(get()) == null))) { b.isEnabled = on; b.alpha = if (on) 1f else 0.4f }
            }
            list.addView(text("Película", 15f).apply { setPadding(4.dp, 10.dp, 4.dp, 8.dp) })
            list.addView(filmStrip(get().film) { set(get().copy(film = it), true); buttons() })
            val load = sliders(list, get) { x, end -> set(x, end); buttons() }
            reset.setOnClickListener { set(Recipe(get().film, lab = get().lab), true); load(); buttons() }
            list.addView(text("El resplandor y la textura no se ven en el visor de la cámara: aparecen en la foto revelada.", 13f, DIM).apply { setPadding(4.dp, 16.dp, 4.dp, 0) })
            val foot = LinearLayout(this).apply { isBaselineAligned = false; setPadding(0, 8.dp, 0, 12.dp) }
            foot.addView(reset, LinearLayout.LayoutParams(0, -1, 1f).apply { marginEnd = 8.dp }); foot.addView(save, LinearLayout.LayoutParams(0, -1, 1.3f))
            buttons(); body.addView(foot)
        }
        fill(); return box
    }

    /** The user's presets and the built-in ones, as cards. Returns the card of the look in use, if any. */
    private fun presetCards(list: LinearLayout, now: Recipe, refill: () -> Unit, pick: (Recipe) -> Unit): View? {
        val cards = ArrayList<Pair<Recipe, View>>(); val mine = myPresets()
        fun mark(r: Recipe) = cards.forEach { (x, v) -> same(x, r).let { v.background = edge(it); v.isSelected = it } }
        fun section(t: String, n: Int, card: (Int) -> View) {
            if (mine.length() > 0) list.addView(text(t, 14f, DIM).apply { setPadding(4.dp, 12.dp, 4.dp, 0) })
            val cols = (resources.displayMetrics.run { widthPixels / density } / 190).toInt().coerceIn(2, 4)
            for (row in (0 until n).chunked(cols)) list.addView(LinearLayout(this).apply {
                for (k in 0 until cols) addView(row.getOrNull(k)?.let(card) ?: View(this@MainActivity), LinearLayout.LayoutParams(0, -1, 1f).apply { topMargin = 10.dp; if (k > 0) marginStart = 10.dp })
            })
        }
        fun card(r: Recipe, name: String, about: String, own: Int?) = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(6.dp, 6.dp, 6.dp, 10.dp)
            val b = BOX[r.film]
            val pics = LinearLayout(context)   // the same place by day and by night
            pics.addView(picture(example(r.film, false)), LinearLayout.LayoutParams(0, -1, 1f).apply { marginEnd = 3.dp })
            pics.addView(picture(example(r.film, true)), LinearLayout.LayoutParams(0, -1, 1f)); addView(pics, LinearLayout.LayoutParams(-1, 108.dp))
            val line = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(4.dp, if (own == null) 8.dp else 0, 0, 2.dp) }
            line.addView(View(context).apply { background = plate(3, b?.color ?: DIM) }, LinearLayout.LayoutParams(10.dp, 16.dp).apply { marginEnd = 8.dp })
            line.addView(text(name, 15f).apply { typeface = Typeface.DEFAULT_BOLD; maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(0, -2, 1f))
            if (own != null) line.addView(icon(R.drawable.ic_more).apply { setPadding(12.dp, 12.dp, 12.dp, 12.dp); contentDescription = "Cambiar nombre o borrar $name"; setOnClickListener { editPreset(own, refill) } }, LinearLayout.LayoutParams(48.dp, 48.dp))
            addView(line); addView(text(about, 13f, DIM).apply { setPadding(4.dp, 0, 4.dp, 0) })
            if (own == null && b != null) addView(text(b.best, 13f, AMBER).apply { setPadding(4.dp, 4.dp, 4.dp, 0) })
            setOnClickListener { mark(r); pick(r) }; cards += r to this
        }
        if (mine.length() > 0) section("Tus presets", mine.length()) { i ->
            val j = mine.getJSONObject(i); val r = Recipe.fromJson(j)
            card(r, j.getString("nombre"), changes(r) + if (r.lab == "auto") "" else ". Luz: ${LIGHTS[Recipe.LABS.indexOf(r.lab)].first.lowercase()}", i)
        }
        section("Incluidos", films.size) { i -> val id = films[i].first; card(Recipe(id), filmName(id), BOX[id]?.text ?: "", null) }
        mark(now); return cards.firstOrNull { it.second.isSelected }?.second
    }

    /** The five sliders, in plain words. Returns what shows the recipe again after it changed elsewhere. */
    private fun sliders(list: LinearLayout, get: () -> Recipe, set: (Recipe, Boolean) -> Unit): () -> Unit {
        val loads = ArrayList<() -> Unit>()
        fun row(name: String, what: String, lo: Float, hi: Float, steps: Int, of: (Recipe) -> Float, with: (Recipe, Float) -> Recipe, fmt: (Float) -> String) {
            val head = LinearLayout(this).apply { setPadding(4.dp, 16.dp, 4.dp, 0) }
            head.addView(text(name, 15f), LinearLayout.LayoutParams(0, -2, 1f)); val value = text("", 15f, AMBER); head.addView(value)
            val sb = SeekBar(this).apply { max = steps; progressTintList = ColorStateList.valueOf(AMBER); thumbTintList = ColorStateList.valueOf(CREAM); contentDescription = "$name: $what" }
            loads += { of(get()).let { sb.progress = ((it - lo) / (hi - lo) * steps).roundToInt(); value.text = fmt(it) } }
            sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) {
                    if (!user) return
                    val v = lo + (hi - lo) * p / steps; value.text = fmt(v); set(with(get(), v), false)
                }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) = set(get(), true)
            })
            list.addView(head); list.addView(text(what, 13f, DIM).apply { setPadding(4.dp, 0, 4.dp, 0) }); list.addView(sb, LinearLayout.LayoutParams(-1, 48.dp))
        }
        fun percent(v: Float) = "${(v * 100).roundToInt()} %"
        fun signed(v: Float, unit: String) = if (v == 0f) "normal" else "%+.${if (unit.isEmpty()) 1 else 0}f$unit".format(v)
        row("Brillo", "Más oscura o más clara", -2f, 2f, 40, { it.ev }, { x, v -> x.copy(ev = v) }) { signed(it, "") }
        row("Color", "Más fría (azul) o más cálida (roja)", -1f, 1f, 40, { it.color }, { x, v -> x.copy(color = v) }) { signed(it * 100, " %%") }
        row("Resplandor", "La luz que se riega alrededor de lámparas y reflejos", 0f, 2f, 40, { it.halo }, { x, v -> x.copy(halo = v) }, ::percent)
        row("Tamaño del resplandor", "Qué tan lejos llega esa luz", 0.5f, 2f, 30, { it.haloSize }, { x, v -> x.copy(haloSize = v) }, ::percent)   // 30 steps: 100 % is one of them
        row("Textura", "Los puntitos de la película (grano)", 0f, 2f, 40, { it.grain }, { x, v -> x.copy(grain = v) }, ::percent)
        return { loads.forEach { it() } }.also { it() }
    }

    /** Every film as a small card, side by side. */
    private fun filmStrip(sel: String, pick: (String) -> Unit): View {
        val line = LinearLayout(this); val cards = ArrayList<Pair<String, View>>()
        fun mark(id: String) = cards.forEach { (f, v) -> v.background = edge(f == id); v.isSelected = f == id }
        for ((id, _) in films) {
            val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(5.dp, 5.dp, 5.dp, 6.dp); setOnClickListener { mark(id); pick(id) } }
            card.addView(picture(example(id, BOX[id]?.best == "Mejor de noche")), LinearLayout.LayoutParams(-1, 60.dp))
            card.addView(text(filmName(id), 13f).apply { gravity = Gravity.CENTER; maxLines = 2; setPadding(0, 5.dp, 0, 0) }, LinearLayout.LayoutParams(-1, -2))
            cards += id to card; line.addView(card, LinearLayout.LayoutParams(112.dp, -1).apply { marginEnd = 8.dp })
        }
        mark(sel)
        return HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false; addView(line)
            post { cards.firstOrNull { it.first == sel }?.second?.let { scrollTo(maxOf(it.left - 40.dp, 0), 0) } }
        }
    }

    /** One choice out of a few, each with what it does. */
    private fun choose(title: String, options: List<Pair<String, String>>, sel: Int, pick: (Int) -> Unit) {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(16.dp, 12.dp, 16.dp, 0) }
        val d = AlertDialog.Builder(this).setTitle(title).setView(ScrollView(this).apply { addView(col) }).setNegativeButton("Cancelar", null).create()
        options.forEachIndexed { i, (name, what) -> col.addView(row(name, what).apply {
            background = edge(i == sel); isSelected = i == sel; setOnClickListener { d.dismiss(); pick(i) }
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 8.dp }) }
        d.show()
    }

    /** A line of settings: title, what it does, and at its right [end] (a switch, a value). */
    private fun row(name: String, what: String, end: View? = null) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL; setPadding(16.dp, 12.dp, 16.dp, 12.dp); minimumHeight = 56.dp; background = plate(12)
        val words = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        words.addView(text(name, 16f)); if (what.isNotEmpty()) words.addView(text(what, 13f, DIM).apply { setPadding(0, 2.dp, 0, 0) })
        addView(words, LinearLayout.LayoutParams(0, -2, 1f)); if (end != null) addView(end, LinearLayout.LayoutParams(-2, -2).apply { marginStart = 12.dp })
    }

    private fun icon(res: Int, color: Int = CREAM) = ImageView(this).apply { setImageResource(res); imageTintList = ColorStateList.valueOf(color) }

    /** A camera control: round button, its name under it (not [named]: small, to go over the picture). On: amber, with [set]'s short value in place of the icon if there is one. */
    private inner class Tool(res: Int, name: String, private val named: Boolean = true) : LinearLayout(this) {
        private val ic = icon(res); private val value = text("", 15f, BODY).apply { gravity = Gravity.CENTER; typeface = Typeface.DEFAULT_BOLD }
        private val circle = FrameLayout(context).apply { (if (named) 24.dp else 20.dp).let { addView(ic, FrameLayout.LayoutParams(it, it, Gravity.CENTER)) }; addView(value, FrameLayout.LayoutParams(-1, -1)) }
        val words = text(name, 12f).apply { gravity = Gravity.CENTER; setPadding(0, 4.dp, 0, 0); maxLines = 2 }
        init {
            orientation = VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; if (named) minimumWidth = 56.dp
            if (named) { addView(circle, LayoutParams(48.dp, 48.dp)); addView(words, LayoutParams(-2, -2)) }
            else addView(circle, LayoutParams(36.dp, 36.dp).apply { setMargins(6.dp, 6.dp, 6.dp, 6.dp) })
            set(false, null)
        }
        fun set(on: Boolean, state: String?, short: String = "") {
            circle.background = plate(24, if (on) AMBER else if (named) PLATE else GLASS); ic.imageTintList = ColorStateList.valueOf(if (on) BODY else CREAM)
            value.text = short; ic.visibility = if (short.isEmpty()) VISIBLE else GONE
            contentDescription = words.text.toString() + if (state == null) "" else ": $state"
        }
    }

    private fun text(t: String, size: Float, color: Int = CREAM) = TextView(this).apply { text = t; textSize = size; setTextColor(color) }

    /** Shrinks the text rather than breaking a word, on narrow phones or with large letters. */
    private fun TextView.whole() = apply { if (' ' !in text) maxLines = 1; setAutoSizeTextTypeUniformWithConfiguration(10, 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP) }

    /** The viewfinder's (or photo's) part of the height next to a sheet of weight 1: less on short phones. */
    private fun photoShare() = if (resources.displayMetrics.run { heightPixels / density } < 760) 0.6f else 0.85f

    /** One choice out of a few, all in view. */
    private fun segments(names: List<String>, sel: Int, pick: (Int) -> Unit) = LinearLayout(this).apply {
        isBaselineAligned = false; background = plate(10, Color.BLACK); setPadding(3.dp, 3.dp, 3.dp, 3.dp)
        names.forEachIndexed { i, n ->
            addView(text(n, 14f, if (i == sel) BODY else CREAM).apply {
                gravity = Gravity.CENTER; setPadding(6.dp, 0, 6.dp, 0); isSelected = i == sel; whole()
                if (i == sel) background = plate(8, CREAM)
                setOnClickListener { if (i != sel) pick(i) }
            }, LinearLayout.LayoutParams(0, 44.dp, n.length + 4f))
        }
    }

    // ---------------------------------------------------------------- Cámara

    /** The app itself is on a Z Flip's cover display (closed phone). */
    @Suppress("DEPRECATION") private fun isCover() = windowManager.defaultDisplay.displayId != 0 &&
        resources.displayMetrics.run { heightPixels < widthPixels * 1.5f }
    private var wasCover = false

    /** Moved or started on the cover display, the app keeps the inner screen's density, and the system may also scale its window:
     *  measure in the real size of the display in use, so the controls neither shrink nor overflow. */
    @Suppress("DEPRECATION") private fun realDensity(cover: Boolean) {
        val now = resources.displayMetrics; val d = windowManager.defaultDisplay
        val real = android.util.DisplayMetrics().also { d.getMetrics(it) }
        val scale = if (cover) minOf(now.widthPixels, now.heightPixels) / minOf(d.mode.physicalWidth, d.mode.physicalHeight).toFloat() else 1f
        val dpi = (real.densityDpi * scale).roundToInt()
        if ((cover || wasCover) && dpi != now.densityDpi) resources.updateConfiguration(android.content.res.Configuration(resources.configuration).apply { densityDpi = dpi }, now)
    }

    /** Closing or opening the phone may move the running app to the other display without restarting it. */
    override fun onConfigurationChanged(c: android.content.res.Configuration) {
        super.onConfigurationChanged(c); if (onCamera && isCover() != wasCover) showCamera()
    }

    /** Opens it in turn with shots and closings. Just after another app (or our last run) let go of it, the first try may fail. */
    private fun openCamera(c: Capture, s: android.view.Surface) = camWork.execute { report {
        if (isDestroyed || isFinishing) return@report null
        for (k in 2 downTo 0) try { c.close(); c.open(s); break } catch (e: Exception) { if (isDestroyed) return@report null; if (k == 0 || !s.isValid) throw e; Log.w(TAG, "abrir cámara, otra vez: ${e.message}"); Thread.sleep(500) }
        Log.i(TAG, "cámara abierta"); null
    } }

    private fun showCamera() {
        val c = cap ?: try { Capture(this).also { cap = it } } catch (e: Exception) {   // no back camera with RAW
            Log.e(TAG, "sin RAW", e)
            return message("Este teléfono no es compatible", "ReaFilm trabaja con los datos sin procesar de la cámara (RAW), y este teléfono no deja que las apps los usen.")
        }
        onCamera = true
        val root = FrameLayout(this)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(col, FrameLayout.LayoutParams(-1, -1))
        // Closed (Z Flip): the app itself runs on the small cover display and the back camera looks at whoever holds it.
        val selfie = isCover(); realDensity(selfie); wasCover = selfie

        // the look in use: opens the presets
        val chip = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(8.dp, 8.dp, 12.dp, 8.dp) }
        val chipPic = picture(null)
        val chipName = text("", 17f).apply { typeface = Typeface.DEFAULT_BOLD; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        val chipSub = text("", 13f).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
        chip.addView(chipPic, LinearLayout.LayoutParams(44.dp, 44.dp).apply { marginEnd = 12.dp })
        chip.addView(LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(chipName); addView(chipSub) }, LinearLayout.LayoutParams(0, -2, 1f))
        if (selfie) { chip.setPadding(6.dp, 6.dp, 6.dp, 6.dp); chip.removeViewAt(1); chipPic.layoutParams = LinearLayout.LayoutParams(36.dp, 36.dp) }   // over the picture: only the example
        else chip.addView(text("Cambiar", 14f, AMBER).apply { setPadding(8.dp, 0, 0, 0) })
        fun showChip() {
            val r = recipe; val name = presetName(r); val color = BOX[r.film]?.color ?: DIM
            chipName.text = name ?: "Personalizado"; chipSub.text = if (name == filmName(r.film)) "Preset" else changes(r)
            chipPic.setImageBitmap(example(r.film, BOX[r.film]?.best == "Mejor de noche"))
            if (!selfie) chip.background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, null).apply { setColors(intArrayOf(color, PLATE, PLATE), floatArrayOf(0f, 0.25f, 1f)); cornerRadius = 12.dp.toFloat() }
            chip.contentDescription = "${chipName.text}, ${chipSub.text}. Cambiar el preset"
        }

        // viewfinder: the live film preview at 3:4 inside a cream frame, with frame lines
        val finderArea = FrameLayout(this).apply { setPadding(8.dp, 4.dp, 8.dp, 4.dp) }
        val finder = Aspect34(this, selfie).apply {
            if (selfie) return@apply
            setPadding(3.dp, 3.dp, 3.dp, 3.dp)
            background = GradientDrawable().apply { setColor(Color.BLACK); setStroke(2.dp, CREAM); cornerRadius = 10.dp.toFloat() }
        }
        val view = FilmPreview(this, c.previewSize) { s -> openCamera(c, s) }
        view.recipe = recipe
        c.onLight = { view.luz = it }
        finder.addView(view, FrameLayout.LayoutParams(-1, -1))
        val ghost = ImageView(this).apply { alpha = 0.4f; scaleType = ImageView.ScaleType.CENTER_CROP }   // Mix: the first photo, over the second
        finder.addView(ghost, FrameLayout.LayoutParams(-1, -1))
        if (!selfie) finder.addView(FrameLines(this), FrameLayout.LayoutParams(-1, -1))
        val count = text("", 90f).apply { gravity = Gravity.CENTER; setShadowLayer(12f, 0f, 0f, Color.BLACK) }   // self-timer
        finder.addView(count, FrameLayout.LayoutParams(-1, -1))
        val blink = View(this).apply { setBackgroundColor(Color.BLACK); alpha = 0f }   // the shutter closing for an instant
        finder.addView(blink, FrameLayout.LayoutParams(-1, -1))
        finderArea.addView(finder, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        // what is going on now, over the foot of the viewfinder, and the way out of it
        val news = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = plate(8, Color.argb(215, 20, 17, 14)) }
        status = text("", 13f).apply { setPadding(12.dp, 8.dp, 12.dp, 8.dp); visibility = View.GONE }; news.addView(status)   // errors
        val noteTitle = text("", 15f).apply { typeface = Typeface.DEFAULT_BOLD }; val noteSub = text("", 13f)
        val noteEnd = text("", 14f, AMBER).apply { typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; setPadding(12.dp, 0, 12.dp, 0); minimumHeight = 48.dp }
        val note = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(12.dp, 4.dp, 0, 8.dp)
            addView(LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL; minimumHeight = 32.dp; addView(noteTitle, LinearLayout.LayoutParams(0, -2, 1f)); addView(noteEnd) })
            addView(noteSub.apply { setPadding(0, 0, 12.dp, 0) })
        }
        news.addView(note)
        if (selfie) noteTitle.layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginEnd = 12.dp }   // as small as its words
        else finder.addView(news, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(6.dp, 6.dp, 6.dp, 6.dp) })

        var counting = 0   // seconds left; 0: no countdown
        var brief: Pair<String, String>? = null   // a message that goes away by itself
        val mix = Tool(R.drawable.ic_mix, "Mezclar\ndos fotos", !selfie)
        lateinit var showNote: () -> Unit
        val unbrief = Runnable { brief = null; showNote() }
        fun say(title: String, sub: String) { brief = title to sub; showNote(); note.removeCallbacks(unbrief); note.postDelayed(unbrief, 6000) }
        /** A first photo that will have no second: develops as any other, once it is on disk. */
        fun alone(name: String) { val app = applicationContext; Cola.save.execute { if (File(dir, "$name.recipe.json").exists()) Cola.develop(app, name) } }
        fun showGhost() {
            val n = Mix.first; if (n == null || selfie) return ghost.setImageBitmap(null)   // closed phone: the viewfinder is mirrored, the photo is not
            thumbs.execute { val b = phonePicture(n, c.sensorOrientation); runOnUiThread { if (Mix.first == n && b != null) ghost.setImageBitmap(b) } }
        }
        fun showMix() {
            mix.set(Mix.on, if (!Mix.on) "desactivado" else if (Mix.first == null) "falta la primera foto" else "falta la segunda foto"); showGhost(); showNote()
        }
        fun stopMix() {
            Mix.on = false; Mix.first?.let { camWork.execute { alone(it) } /* after its own capture */; say("Mezcla cancelada", "La primera foto se guarda sola, como cualquier otra.") }
            Mix.first = null; showMix()
        }
        mix.setOnClickListener { if (Mix.on) stopMix() else { Mix.on = true; note.removeCallbacks(unbrief); brief = null; showMix() } }
        showNote = {
            fun put(title: String, sub: String, end: String = "", click: () -> Unit = {}) {
                noteTitle.text = title; noteSub.text = sub; noteSub.visibility = if (sub.isEmpty() || selfie) View.GONE else View.VISIBLE
                noteEnd.text = end; noteEnd.visibility = if (end.isEmpty()) View.GONE else View.VISIBLE; noteEnd.setOnClickListener { click() }; note.visibility = View.VISIBLE
            }
            val b = brief; val lab = recipe.lab
            when {
                counting > 0 -> put("Foto en $counting s", if (Mix.first != null) "Es la segunda de la mezcla." else "", "Cancelar") { if (counting > 0) shoot?.invoke() }
                b != null -> put(b.first, b.second)
                Mix.on && Mix.first == null -> put("Toma la primera foto", "Tomas dos fotos y salen juntas en una sola, una encima de la otra (doble exposición).", "Cancelar", ::stopMix)
                Mix.on -> put("Ahora la segunda", "Se mezcla con la primera${if (selfie) "" else ", que ves transparente"}. Quedan en una sola foto.", "Cancelar", ::stopMix)
                lab != "auto" -> put("Luz: ${LIGHTS[Recipe.LABS.indexOf(lab)].first.lowercase()}", LIGHTS[Recipe.LABS.indexOf(lab)].second, if (selfie) "Quitar" else "Volver a\nautomática") { recipe = recipe.copy(lab = "auto"); view.recipe = recipe; showNote() }
                else -> note.visibility = View.GONE
            }
        }

        // the round controls
        val timer = Tool(R.drawable.ic_timer, "Temporizador", !selfie)
        fun showTimer() { val s = prefs.getInt("timer", 0); timer.set(s > 0, if (s == 0) "desactivado" else "$s segundos", if (s == 0) "" else "$s s") }
        timer.setOnClickListener { prefs.edit().putInt("timer", when (prefs.getInt("timer", 0)) { 0 -> 3; 3 -> 10; else -> 0 }).apply(); showTimer() }
        showTimer()
        val outside = Tool(R.drawable.ic_cover, "Pantalla\nexterna")
        val swap = Tool(R.drawable.ic_swap, "").apply { setOnClickListener { waist = !waist; fold = if (waist) 2 else 1; onFold?.invoke(fold) } }
        val settings = Tool(R.drawable.ic_settings, "Ajustes").apply { setOnClickListener { showSettings() } }
        val top = LinearLayout(this).apply { setPadding(8.dp, 8.dp, 8.dp, 8.dp) }
        for (t in listOf(mix, outside, swap, settings)) top.addView(t, LinearLayout.LayoutParams(0, -2, 1f))

        // bottom: last photos, shutter, timer
        val pic = picture(null, 10)
        val badge = text("", 12f, BODY).apply { gravity = Gravity.CENTER; typeface = Typeface.DEFAULT_BOLD; background = plate(11, AMBER); minWidth = 22.dp; setPadding(5.dp, 0, 5.dp, 0) }
        val thumbBox = FrameLayout(this).apply {   // the last developed photo, and how many are waiting
            addView(pic, FrameLayout.LayoutParams(-1, -1).apply { if (selfie) setMargins(6.dp, 6.dp, 6.dp, 6.dp) else setMargins(0, 6.dp, 6.dp, 0) })
            addView(badge, FrameLayout.LayoutParams(-2, 22.dp, Gravity.TOP or Gravity.END))
        }
        val thumb = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setOnClickListener { galleryAt = 0; showGallery() }
            val side = if (selfie) 48.dp else 62.dp
            addView(thumbBox, LinearLayout.LayoutParams(side, side)); if (!selfie) addView(text("Fotos", 12f).apply { gravity = Gravity.CENTER; setPadding(0, 4.dp, 0, 0) })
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
        val shutter = View(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(RED); setStroke(6.dp, CREAM) }
            contentDescription = "Tomar foto"
        }
        val bottom = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(8.dp, 8.dp, 8.dp, 20.dp) }
        bottom.addView(thumb, LinearLayout.LayoutParams(0, -2, 1f)); bottom.addView(shutter, LinearLayout.LayoutParams(84.dp, 84.dp)); bottom.addView(timer, LinearLayout.LayoutParams(0, -2, 1f))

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
            coverText = TextView(ctx).apply { textSize = 90f; setTextColor(CREAM); gravity = Gravity.CENTER; setShadowLayer(12f, 0f, 0f, Color.BLACK) }
            content.addView(coverText, FrameLayout.LayoutParams(-1, -1))
            val help = TextView(ctx).apply {
                text = "✋ Muestra la palma o toca aquí para tomar la foto.\n¿Se ve al revés? Mantén el dedo en la pantalla."; textSize = 14f; setTextColor(CREAM); gravity = Gravity.CENTER
                setPadding(12.dp, 10.dp, 12.dp, 10.dp); setBackgroundColor(Color.argb(200, 20, 17, 14))
            }
            content.addView(help, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_VERTICAL))
            val hint = TextView(ctx).apply { text = "✋\n3 s"; textSize = 15f; setTextColor(CREAM); gravity = Gravity.CENTER; setPadding(8.dp, 8.dp, 8.dp, 8.dp); visibility = View.GONE }
            content.addView(hint, FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.CENTER_VERTICAL))
            help.postDelayed({ help.visibility = View.GONE; hint.visibility = View.VISIBLE }, 7000)
            addView(content)
            setOnClickListener { if (counting == 0) shoot?.invoke() }
            setOnLongClickListener {   // in case it hangs upside down
                view.coverTurn = !view.coverTurn; prefs.edit().putBoolean("coverTurn", view.coverTurn).apply()
                content.rotation = if (view.coverTurn) 180f else 0f; true
            }
        }
        coverState = {
            outside.visibility = if (!selfie && (coverOk || cover.active)) View.VISIBLE else View.GONE
            outside.set(cover.active, if (cover.active) "encendida" else "apagada")
            view.watch = if (cover.active || selfie) { b -> palmOf.value.see(b) } else null   // a wave at the main screen does nothing
            if (!cover.active && !selfie) { coverText = null; coverBlink = null }
        }
        outside.setOnClickListener {
            if (cover.active) cover.end() else { cover.start(::coverView); say("Pantalla externa encendida", "Quien posa se ve ahí, y toma la foto con la palma abierta.") }
        }
        coverState?.invoke()

        // the presets: a sheet in place of the controls; the viewfinder shrinks to stay whole and follows the sliders live
        var sheet: LinearLayout? = null
        /** Half-folded (Z Flip): one half is the viewfinder, the other the controls. The viewfinder is never taken out of the
         *  column (its surface would die and the camera restart): the rest moves around it. */
        fun arrange(f: Int) {
            for (i in col.childCount - 1 downTo 0) if (col.getChildAt(i) !== finderArea) col.removeViewAt(i)
            (top.parent as? LinearLayout)?.removeAllViews()
            val half = resources.displayMetrics.heightPixels / 2 - (root.rootWindowInsets?.systemWindowInsetTop ?: 0)
            finderArea.layoutParams = if (f == 1) LinearLayout.LayoutParams(-1, half) else LinearLayout.LayoutParams(-1, 0, if (sheet == null) 1f else photoShare())
            swap.visibility = if (f > 0) View.VISIBLE else View.GONE
            swap.words.text = if (f == 1) "Visor\nabajo" else "Visor\narriba"; swap.set(false, null)
            fun space() = View(this).apply { layoutParams = LinearLayout.LayoutParams(1, 0, 1f) }
            val chipAt = LinearLayout.LayoutParams(-1, -2).apply { setMargins(12.dp, 4.dp, 12.dp, 4.dp) }
            val s = sheet
            if (f == 2) {   // looking down: the viewfinder starts at the fold
                val hood = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }; col.addView(hood, 0, LinearLayout.LayoutParams(-1, half))
                if (s != null) hood.addView(s, LinearLayout.LayoutParams(-1, -1)) else { hood.addView(top); hood.addView(space()); hood.addView(chip, chipAt) }
                col.addView(bottom)
            } else if (s != null) col.addView(s, LinearLayout.LayoutParams(-1, 0, 1f))
            else {
                if (f == 0) col.addView(top, 0) else { col.addView(top); col.addView(space()) }
                col.addView(chip, chipAt); if (f == 1) col.addView(space()); col.addView(bottom)
            }
        }
        fun closeSheet() {
            val s = sheet ?: return
            sheet = null; back = null; (s.parent as android.view.ViewGroup).removeView(s); if (!selfie) arrange(fold)
        }
        fun openSheet() {
            sheet = looks({ recipe }, button("Listo") { closeSheet() }.apply { setPadding(16.dp, 0, 16.dp, 0) }, selfie) { r, _ ->
                recipe = r; view.recipe = r; showChip(); showNote(); if (selfie) { closeSheet(); say("${chipName.text}", "") }
            }
            back = ::closeSheet
            if (selfie) root.addView(sheet!!.apply { setBackgroundColor(BODY) }, FrameLayout.LayoutParams(-1, -1)) else arrange(fold)
        }
        chip.setOnClickListener { openSheet() }
        if (!selfie) finder.setOnClickListener { closeSheet() }
        onFold = { f -> arrange(f) }
        if (selfie) {   // the picture fills the display, mirrored, and a tap on it shoots; the rest is small and goes over it
            // ponytail: filling hides part of the photo above and below (the photo keeps it): 8 % each with the whole display, 17 % while
            // Samsung cuts the app above the lenses. Its own ⤢ button gives the rest; neither the window nor the theme's cutout mode does (Flip 7)
            onFold = null; onAngle = { a -> view.mirror = a > 20 }   // closed, the camera already delivers a mirrored picture
            top.removeAllViews(); bottom.removeAllViews()
            finderArea.setPadding(0, 0, 0, 0); col.addView(finderArea, LinearLayout.LayoutParams(-1, -1))
            val strip = LinearLayout(this).apply { gravity = Gravity.CENTER; for (v in listOf(chip, mix, timer, thumb)) addView(v, LinearLayout.LayoutParams(-2, -2)) }
            root.addView(strip); root.addView(news)
            col.setOnApplyWindowInsetsListener { _, insets ->   // the controls go beside the lenses, the messages at the opposite edge
                val cut = insets.displayCutout; val up = cut != null && !cut.boundingRectTop.isEmpty; val hole = cut?.run { if (up) boundingRectTop else boundingRectBottom } ?: android.graphics.Rect()
                val w = resources.displayMetrics.widthPixels; val left = hole.isEmpty || hole.left > w - hole.right   // the wider side
                val edge = if (up) Gravity.TOP else Gravity.BOTTOM; val far = if (up) Gravity.BOTTOM else Gravity.TOP
                strip.layoutParams = FrameLayout.LayoutParams(if (hole.isEmpty) -1 else if (left) hole.left else w - hole.right, maxOf(hole.height(), 60.dp), edge or if (left) Gravity.START else Gravity.END)
                news.layoutParams = FrameLayout.LayoutParams(-2, -2, far or Gravity.CENTER_HORIZONTAL).apply { setMargins(12.dp, 10.dp, 12.dp, 10.dp) }; insets
            }
            say("Toca la imagen o muestra la palma ✋", "")
            finder.setOnClickListener { shoot?.invoke() }
        } else { col.addView(finderArea); arrange(fold); if (fold > 0) root.post { onFold?.invoke(fold) } }   // again once the insets are known
        showChip(); showMix()
        screen(root)
        if (selfie) root.fitsSystemWindows = false

        view.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) { view.camera?.let { s -> openCamera(c, s) } }   // back again
            override fun surfaceChanged(holder: SurfaceHolder, f: Int, width: Int, height: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) { camWork.execute { c.close() } }
        })
        /** Takes the shot and returns: writing and developing happen behind, in [Cola]. The next one can follow at once. */
        fun fire() {
            if (dir.usableSpace < 1_000_000_000) return toast("Queda menos de 1 GB libre en el teléfono: no hay espacio para más fotos.")
            val under = Mix.first; val opens = Mix.on && under == null   // second and first photo of a mix
            val rc = recipe; val md = mode
            val turned = (c.sensorOrientation + deviceDeg) % 360   // back camera: sensor orientation + how the phone is held
            val name = Cola.newName(dir); Cola.add(name)
            click.play(MediaActionSound.SHUTTER_CLICK); shutter.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            for (v in listOfNotNull(blink, coverBlink)) { v.alpha = 1f; v.animate().alpha(0f).setDuration(180).start() }
            status.visibility = View.GONE
            if (opens) Mix.first = name else if (under != null) { Mix.on = false; Mix.first = null; say("Listo", "Las dos fotos salen juntas en una sola.") }
            showMix()
            val app = applicationContext; Cola.taking.incrementAndGet()
            fun lost(t: Throwable, what: String) {
                Log.e(TAG, what, t); Cola.drop(name); Cola.say(app, "$what: ${t.message}")
                if (under != null) alone(under)
                runOnUiThread { if (Mix.first == name) { Mix.first = null; showMix() } }
            }
            camWork.execute {
                val t0 = System.nanoTime(); Cola.slots.acquireUninterruptibly()
                val shot = try { c.grab() } catch (t: Throwable) { Cola.slots.release(); Cola.taking.decrementAndGet(); lost(t, "No se pudo tomar la foto"); return@execute }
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
                        if (under != null) {   // it is in the mix: not a photo of its own
                            val f = File(app.getExternalFilesDir(null), "$under.recipe.json"); val j = JSONObject(f.readText()); j.remove("pendiente"); f.writeText(j.toString()); Cola.drop(under)
                        }
                        if (opens) runOnUiThread { showGhost() }   // waits for the second one, or for a cancel
                        else Cola.develop(app, name)
                    } catch (t: Throwable) { lost(t, "No se pudo guardar la foto") }
                    finally { Cola.slots.release(); Cola.taking.decrementAndGet() }
                }
            }
        }
        var run = 0   // which countdown is on: a cancelled one stops
        fun tick(s: Int, n: Int) {
            if (n != run || shoot == null || !view.isAttachedToWindow) return   // cancelled, or left the camera meanwhile
            counting = s; val t = if (s > 0) "$s" else ""
            count.text = t; coverText?.text = t; shutter.contentDescription = if (s > 0) "Cancelar la cuenta" else "Tomar foto"; showNote()
            if (s == 0) return fire()
            shutter.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            count.postDelayed({ tick(s - 1, n) }, 1000)
        }
        fun start(s: Int) { closeSheet(); tick(s, ++run) }
        shoot = {
            if (counting == 0) start(prefs.getInt("timer", 0))
            else { run++; counting = 0; count.text = ""; coverText?.text = ""; shutter.contentDescription = "Tomar foto"; showNote() }
        }
        palmShoot = { if (counting == 0 && (cover.active || selfie)) start(3) }
        shutter.setOnClickListener { shoot?.invoke() }
        Cola.onChange = { done -> showQueue(); if (done) loadThumb(true) }
    }

    // ---------------------------------------------------------------- Ajustes

    private fun showSettings() {
        onCamera = false
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(bar("Ajustes") { showCamera() }.first)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(16.dp, 0, 16.dp, 32.dp) }
        root.addView(ScrollView(this).apply { addView(col) }, LinearLayout.LayoutParams(-1, 0, 1f))
        fun section(t: String) = col.addView(text(t, 14f, AMBER).apply { setPadding(4.dp, 20.dp, 4.dp, 0) })
        fun item(name: String, what: String, end: View? = null, click: () -> Unit) = col.addView(row(name, what, end).apply { setOnClickListener { click() } },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = 8.dp })

        section("Cómo salen las fotos")
        val lab = Recipe.LABS.indexOf(recipe.lab)
        item("Tipo de luz: ${LIGHTS[lab].first.lowercase()}", LIGHTS[lab].second) {
            choose("Tipo de luz", LIGHTS, lab) { recipe = recipe.copy(lab = Recipe.LABS[it]); showSettings() }
        }
        val modes = listOf("rapido", "cristal", "pc"); val m = modes.indexOf(mode)
        val names = listOf("Rápido" to "Recomendado. La foto está lista en segundos.",
            "Cristal por cristal (beta)" to "Imita cada punto de la película. Tarda un minuto o más por foto, calienta el teléfono y gasta batería. La diferencia es mínima.",
            "Extra Pro en la PC" to "Tu computadora hace el trabajo con la máxima calidad. Si no responde, se usa el teléfono.")
        item("Revelado: ${names[m].first.replaceFirstChar { it.lowercase() }}", names[m].second) {
            choose("Revelado", names, m) { if (modes[it] == "pc" && pc.host == null) howToPair() else { mode = modes[it]; showSettings() } }
        }

        section("Archivos originales")
        val sw = android.widget.Switch(this).apply {
            isChecked = prefs.getBoolean("rawOut", false); isClickable = false; isFocusable = false
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            thumbTintList = ColorStateList(states, intArrayOf(AMBER, DIM)); trackTintList = ColorStateList(states, intArrayOf(AMBER, DIM)); contentDescription = "Guardar también el original"
        }
        item("Guardar también el original", "Además de la foto, guarda en Descargas/ReaFilm el archivo sin revelar (RAW), útil para editar en la computadora. Unos 50 MB por foto.", sw) {
            sw.isChecked = !sw.isChecked; prefs.edit().putBoolean("rawOut", sw.isChecked).apply()
        }
        item("Copiar los originales anteriores", "Pone en Descargas/ReaFilm los archivos sin revelar de las fotos que ya tomaste.") { exportAll() }

        section("Tu computadora")
        if (pc.host == null) item("Conectar con tu PC", "Opcional: tu computadora puede revelar las fotos por el teléfono.") { howToPair() }
        else item("PC conectada", (if (pc.host!!.startsWith("127.")) "Por cable USB" else "Por Wi-Fi, ${pc.host}") + ". Toca para probarla u olvidarla.") {
            AlertDialog.Builder(this).setTitle("Tu PC").setItems(arrayOf("Probar la conexión", "Olvidar esta PC")) { _, i ->
                if (i == 0) testPc() else { pc.forget(); if (mode == "pc") mode = "rapido"; showSettings() }
            }.show()
        }

        section("Acerca de")
        val logo = ImageView(this).apply { setImageResource(R.drawable.ic_logo); background = plate(14, CREAM); setPadding(8.dp, 8.dp, 8.dp, 8.dp); layoutParams = LinearLayout.LayoutParams(64.dp, 64.dp) }
        val about = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(4.dp, 12.dp, 4.dp, 0) }
        about.addView(logo); about.addView(text("ReaFilm imita cómo la película de verdad capta la luz, y revela cada foto en tu teléfono.", 14f).apply { setPadding(14.dp, 0, 0, 0) }, LinearLayout.LayoutParams(0, -2, 1f))
        col.addView(about)
        col.addView(text("Perfiles de película: spektrafilm (A. Volpato), CC BY-SA 4.0. Detección de la palma: MediaPipe, de Google, Apache 2.0. Datos de grano: hojas técnicas de Kodak.", 12f, DIM).apply { setPadding(4.dp, 12.dp, 4.dp, 0) })
        screen(root)
    }

    /** Every RAW in the app's own folder (deleted with the app) copied to Download/ReaFilm. */
    private fun exportAll() {
        val names = dir.listFiles { f -> f.name.matches(Regex("foto_\\d{8}_\\d{6}\\.dng")) }!!.map { it.name.removeSuffix(".dng") }.sorted()
        if (names.isEmpty()) return toast("No hay archivos originales en el teléfono.")
        val gb = dir.listFiles { f -> f.name.endsWith(".dng") }!!.sumOf { it.length() } / 1e9; val free = dir.usableSpace / 1e9
        AlertDialog.Builder(this).setTitle("Copiar ${names.size} originales").setMessage("Hasta %.1f GB en Descargas/ReaFilm (hay %.0f GB libres). Las que ya estén ahí se saltan.".format(gb, free))
            .setNegativeButton("Cancelar", null).setPositiveButton("Copiar") { _, _ ->
                batchStop = false
                val d = AlertDialog.Builder(this).setTitle("Copiando originales").setMessage("0 de ${names.size}").setCancelable(false)
                    .setNegativeButton("Detener") { _, _ -> batchStop = true }.show()
                Thread {
                    var n = 0
                    val msg = try {
                        for (x in names) { if (batchStop || isDestroyed) break; Bench.exportRaw(this, dir, x); n++; runOnUiThread { d.setMessage("$n de ${names.size}") } }
                        "$n originales en Descargas/ReaFilm."
                    } catch (e: Exception) { Log.w(TAG, "RAW", e); "Se copiaron $n. Falló la siguiente: ${e.message}" }
                    runOnUiThread { if (!isDestroyed) { d.dismiss(); toast(msg) } }
                }.start()
            }.show()
    }

    private fun howToPair() {
        AlertDialog.Builder(this).setTitle("Conectar con tu PC").setMessage("1. En la PC, abre ReaFilm-PC.\n" +
            "2. Con el teléfono en el mismo Wi-Fi, escanea el código QR con la cámara normal del teléfono.\n" +
            "3. Toca CONECTAR LA APP.\n\nLas fotos van directo de tu teléfono a tu PC, sin pasar por internet.")
            .setPositiveButton("Entendido", null).show()
    }

    // ---------------------------------------------------------------- Galería

    /** Every shot that still has its RAW, developed on the PC with the look in use, one after another. */
    private fun batch() {
        if (pc.host == null) return howToPair()
        // the PC gets DNGs, one exposure each: mixes stay on the phone, and so does a first photo that only exists inside its mix
        val raws = dir.listFiles { f -> f.name.matches(Regex("foto_\\d{8}_\\d{6}\\.dng")) }!!.map { it.name.removeSuffix(".dng") }.sortedDescending()
        val mixes = raws.associateWith { n -> runCatching { JSONObject(File(dir, "$n.recipe.json").readText()).optString("sobre") }.getOrDefault("") }.filterValues { it.isNotEmpty() }
        val inside = mixes.values.toSet() - photos().mapNotNull { it.shot }.toSet()
        val names = raws - mixes.keys - inside
        if (names.isEmpty()) return toast("No hay fotos que revelar en la PC.")
        if (mixes.isNotEmpty()) toast("Las fotos mezcladas (${mixes.size}) solo se revelan en el teléfono.")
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
                    AlertDialog.Builder(this).setMessage("$ok reveladas con ${lookName(r)}" + if (fail > 0) ", $fail con error.$why" else ".")
                        .setPositiveButton("OK", null).show()
                }
            }.start()
        }
        AlertDialog.Builder(this).setTitle("Revelar en la PC con ${lookName(r)}")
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
        gravity = Gravity.CENTER; background = plate(12, if (main) CREAM else PLATE); setPadding(6.dp, 6.dp, 6.dp, 6.dp); minHeight = 48.dp; maxLines = 2; whole(); setOnClickListener { click() }
    }

    private fun showGallery() {
        onCamera = false
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val onPc = if (pc.host == null) emptyArray<View>() else arrayOf(button("Revelar en la PC") { batch() }.apply { setPadding(14.dp, 0, 14.dp, 0) })
        val (bar, sub) = bar("Fotos", *onPc) { showCamera() }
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
                    box.addView(text(when (n) { Cola.current -> "Revelando…"; Mix.first -> "Falta la segunda"; else -> "En cola" }, 13f).apply { gravity = Gravity.CENTER; setPadding(6.dp, 0, 6.dp, 0) }, FrameLayout.LayoutParams(-1, -1))
                    tile(g, box)
                    thumbs.execute {   // the phone's own picture stands in
                        val b = phonePicture(n, rotationOf(n), 8)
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

    /** The phone's own picture of a shot, upright. */
    private fun phonePicture(name: String, rot: Int, every: Int = 2) = runCatching {
        BitmapFactory.decodeFile(File(dir, "$name.jpg").path, BitmapFactory.Options().apply { inSampleSize = every })
            ?.let { b -> Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(rot.toFloat()) }, true) }
    }.getOrNull()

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
        val actions = LinearLayout(this).apply { isBaselineAligned = false; setPadding(10.dp, 10.dp, 10.dp, 14.dp) }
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
            fun add(v: TextView) = actions.addView(v, LinearLayout.LayoutParams(0, 48.dp, v.text.length + 4f).apply { setMargins(4.dp, 0, 4.dp, 0) })
            val raw = p.shot?.let { File(dir, "$it.jpg") }?.takeIf { it.exists() }
            val can = p.shot != null && File(dir, "${p.shot}.u16").exists() && p.shot !in Cola.names()
            add(button("Ajustar", can) { if (can) showAdjust(p.shot!!, p.uri) else toast("Solo se pueden ajustar las $KEEP fotos más recientes.") }.apply { if (!can) alpha = 0.5f })
            if (raw != null) { beforeBtn.alpha = 0.4f; add(beforeBtn) }
            add(button("Compartir") {
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("image/jpeg")
                    .putExtra(Intent.EXTRA_STREAM, p.uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Compartir"))
            })
            add(button("Borrar") {
                AlertDialog.Builder(this).setMessage("¿Borrar esta foto? No se puede deshacer.\n\nEl archivo original sin revelar, si aún está en ReaFilm, se queda.").setPositiveButton("Borrar") { _, _ ->
                    val ok = runCatching { contentResolver.delete(p.uri, null, null) > 0 }.getOrDefault(false)
                    if (!ok) toast("Android no deja a la app borrar esta foto. Bórrala desde la galería del teléfono.")
                    else all.getOrNull(at + 1).let { it ?: all.getOrNull(at - 1) }?.let { showPhoto(it.uri) } ?: showGallery()
                }.setNegativeButton("Cancelar", null).show()
            })
            thumbs.execute {   // half size is plenty for the screen and stays well under the canvas limit
                val a = runCatching { decodeHalf { contentResolver.openInputStream(p.uri) } }.getOrNull()
                runOnUiThread { if (all[at] === p && a != null) { after = a; if (!showing) iv.setImageBitmap(a) } }
                val b = raw?.let { phonePicture(p.shot, rotationOf(p.shot)) }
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
            status.text = when (md) { "cristal" -> "Guardando, tarda un minuto o más…"; "pc" -> "Revelando en la PC…"; else -> "Guardando…" }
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
        val (bar, sub) = bar("Ajustar", button("Guardar copia", true) { save() }.apply { setPadding(14.dp, 0, 14.dp, 0) }) { showPhoto(uri) }
        status = sub.apply { text = "La foto original no cambia"; visibility = View.VISIBLE }
        root.addView(bar)
        val iv = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        root.addView(iv, LinearLayout.LayoutParams(-1, 0, photoShare()).apply { setMargins(0, 4.dp, 0, 8.dp) })
        var shown = r   // what the picture is being developed with
        val pending = AtomicReference<Recipe?>()
        fun redevelop(x: Recipe) {
            shown = x; pending.set(x); runOnUiThread { status.text = "Revelando…" }
            worker.execute {
                val job = pending.getAndSet(null) ?: return@execute   // only the latest request
                report {
                    Bench(this).run(name, 1, job, rotation = rot)
                    val b = decodeHalf { File(dir, "$name.out.jpg").inputStream() }
                    runOnUiThread { iv.setImageBitmap(b) }; "Así queda la foto"
                }
            }
        }
        val seen = light(name); val lamp = button("Luz") {}
        fun showLamp() { val on = r.lab != "auto"; lamp.background = plate(12, if (on) AMBER else PLATE); lamp.setTextColor(if (on) BODY else CREAM); lamp.contentDescription = "Tipo de luz: ${LIGHTS[Recipe.LABS.indexOf(r.lab)].first}" }
        lamp.setPadding(14.dp, 0, 14.dp, 0); showLamp()
        lamp.setOnClickListener {
            val lights = if (seen == null) LIGHTS else listOf(LIGHTS[0].first to "Recomendada. En esta foto midió: $seen.") + LIGHTS.drop(1)
            choose("Tipo de luz", lights, Recipe.LABS.indexOf(r.lab)) { r = r.copy(lab = Recipe.LABS[it]); showLamp(); redevelop(r) }
        }
        root.addView(looks({ r }, lamp) { x, end -> val new = x != shown; r = x; showLamp(); if (end && new) redevelop(x) }, LinearLayout.LayoutParams(-1, 0, 1f))
        screen(root); back = { showPhoto(uri) }
        thumbs.execute { val b = runCatching { decodeHalf { contentResolver.openInputStream(uri) } }.getOrNull(); runOnUiThread { iv.setImageBitmap(b) } }
    }

    @Deprecated("Activity back")
    override fun onBackPressed() {
        back?.invoke() ?: if (!onCamera) showCamera() else super.onBackPressed()
    }

    /** Runs [block] and shows its text (or the error) in the status line. */
    private fun report(block: () -> String?) {
        val msg = try { block() } catch (t: Throwable) { Log.e(TAG, "fallo", t); "Algo falló: ${t.message}" }
        if (msg != null) { Log.i(TAG, msg); runOnUiThread { status.text = msg; status.visibility = View.VISIBLE } }
    }

    override fun onDestroy() { if (!intent.hasExtra("input") && !intent.hasExtra("mode")) cover.release(); if (palmOf.isInitialized()) palmOf.value.release(); cap?.let { c -> camWork.execute { c.release() } }; worker.shutdown(); super.onDestroy() }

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
