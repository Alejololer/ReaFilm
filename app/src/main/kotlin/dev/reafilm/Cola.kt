package dev.reafilm

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore

/** The darkroom queue: shots wait here and are developed one by one, whatever screen is up. Lives as long as the process;
 *  each waiting shot is marked in its recipe file ("pendiente"), so what was left undone is picked up at the next start. */
object Cola {
    private val ui = Handler(Looper.getMainLooper())
    private val develop = Executors.newSingleThreadExecutor()
    /** RAW frames are written to disk here, in order. */
    val save = Executors.newSingleThreadExecutor()
    /** Shots held in memory before they reach the disk (~75 MB each): one being written, one just taken. */
    val slots = Semaphore(2)
    /** Shots pressed and not yet on disk. */
    val taking = java.util.concurrent.atomic.AtomicInteger()
    private val waiting = LinkedHashSet<String>()
    @Volatile var current: String? = null; private set
    /** Main thread: something entered (false) or left (true: a photo may be ready) the queue. */
    var onChange: ((Boolean) -> Unit)? = null
    private var lastTime = 0L

    fun names(): List<String> = synchronized(waiting) { waiting.toList() }

    /** Names have one-second resolution: shots taken faster take the following seconds. */
    @Synchronized fun newName(dir: File): String {
        lastTime = maxOf(System.currentTimeMillis() / 1000, lastTime + 1)
        while (true) {
            val n = "foto_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(lastTime * 1000))
            if (!File(dir, "$n.recipe.json").exists()) return n
            lastTime++
        }
    }

    fun add(name: String) { synchronized(waiting) { waiting += name }; changed(false) }
    fun drop(name: String) { synchronized(waiting) { waiting -= name }; changed(true) }
    private fun changed(done: Boolean) = ui.post { onChange?.invoke(done) }
    fun say(ctx: Context, t: String) = ui.post { Toast.makeText(ctx.applicationContext, t, Toast.LENGTH_LONG).show() }

    /** Shots a closed app left undeveloped. */
    fun resume(ctx: Context) {
        val dir = ctx.getExternalFilesDir(null)!!; val known = names().toSet()
        Thread {
            dir.listFiles { f -> f.name.endsWith(".recipe.json") }!!.sortedBy { it.name }.forEach { f ->
                val n = f.name.removeSuffix(".recipe.json")
                if (n !in known && runCatching { JSONObject(f.readText()).has("pendiente") }.getOrDefault(false) && names().none { it == n }) { add(n); develop(ctx, n) }
            }
        }.start()
    }

    /** Develops [name] as its recipe file says, after those before it. */
    fun develop(ctx: Context, name: String) {
        val app = ctx.applicationContext; val dir = app.getExternalFilesDir(null)!!
        develop.execute {
            android.os.Process.setThreadPriority(5)   // behind the viewfinder and the shots, still on the fast cores
            while (taking.get() > 0) Thread.sleep(50)   // shots first: developing at the same time slows them down
            current = name; changed(false)
            val f = File(dir, "$name.recipe.json")
            try {
                val j = JSONObject(f.readText()); val md = j.optString("pendiente", "rapido"); val tries = j.optInt("intentos")
                if (tries >= 2) {   // it already failed, or took the app down with it, twice
                    j.remove("pendiente"); f.writeText(j.toString()); error("no se pudo revelar; su archivo original sigue en el teléfono")
                }
                f.writeText(j.put("intentos", tries + 1).toString())
                val r = Recipe.fromJson(j); val rot = j.optInt("rotation", 90); val prefs = app.getSharedPreferences("reafilm", Context.MODE_PRIVATE)
                val t0 = System.nanoTime()
                val sent = md == "pc" && !j.has("sobre") && try { onPc(app, PcLink(prefs), name, r, rot, true); true }   // the PC gets DNGs: one exposure each
                    catch (e: Exception) { Log.w(TAG, "PC", e); say(app, "La PC no respondió: se revela en el teléfono."); false }
                if (!sent) Bench(app).run(name, 1, r, rotation = rot, publish = true, crystal = md == "cristal")
                j.remove("pendiente"); j.remove("intentos"); f.writeText(j.toString())
                Log.i(TAG, "Revelada $name con ${r.film} en %.1f s; quedan ${names().size - 1}".format((System.nanoTime() - t0) / 1e9))
                if (prefs.getBoolean("rawOut", false)) Bench.exportRaw(app, dir, name)
            } catch (t: Throwable) { Log.e(TAG, "revelar $name", t); say(app, "Una foto falló: ${t.message}") }
            current = null; drop(name)
            // keep the RAWs (dng) for the PC, and the engine's working copies of the last KEEP shots to re-adjust
            val busy = names().toSet()
            dir.listFiles { x -> x.name.matches(Regex("foto_\\d{8}_\\d{6}\\.u16")) }!!.filter { it.name.removeSuffix(".u16") !in busy }
                .sortedByDescending { it.name }.drop(KEEP).forEach { x -> x.delete(); File(dir, x.name.replace(".u16", ".short.u16")).delete() }
        }
    }

    fun onPc(ctx: Context, pc: PcLink, name: String, r: Recipe, rot: Int, exact: Boolean): Uri {
        val jpg = pc.develop(ctx.getExternalFilesDir(null)!!, name, r, rot, exact)
        return Bench.publish(ctx, name, "${r.film}_pc${if (exact) "_extrapro" else ""}") { it.write(jpg) }
    }
}
