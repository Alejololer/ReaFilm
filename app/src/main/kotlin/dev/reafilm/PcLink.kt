package dev.reafilm

import android.content.SharedPreferences
import android.net.Uri
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** The PC that develops photos for the phone (tools/servidor.py). Paired once by QR or USB; blocking calls. */
class PcLink(private val prefs: SharedPreferences) {
    val host: String? get() = prefs.getString("pc", null)

    fun pair(p: Pair<String, String>) = prefs.edit().putString("pc", p.first).putString("pc_token", p.second).apply()
    fun forget() = prefs.edit().remove("pc").remove("pc_token").apply()

    private fun open(path: String, readMs: Int) = (URL("http://${host ?: throw IOException("sin PC conectada")}$path").openConnection() as HttpURLConnection).apply {
        connectTimeout = 4000; readTimeout = readMs
        setRequestProperty("X-Token", prefs.getString("pc_token", ""))
    }

    private fun answer(c: HttpURLConnection): ByteArray = try {
        if (c.responseCode == 200) c.inputStream.use { it.readBytes() }
        else throw IOException(c.errorStream?.use { it.readBytes().decodeToString() } ?: "la PC respondió ${c.responseCode}")
    } finally { c.disconnect() }

    /** The PC's name, or throws. */
    fun ping() = answer(open("/ping", 60_000)).decodeToString()

    /** Sends the RAW pair of [name] and the recipe; returns the developed JPEG, upright. [exact]: Extra Pro. */
    fun develop(dir: File, name: String, recipe: Recipe, rotation: Int, exact: Boolean): ByteArray {
        val files = listOf(File(dir, "$name.dng"), File(dir, "${name}_short.dng")).filter { it.exists() }
        val c = open("/render", 300_000)
        c.requestMethod = "POST"; c.doOutput = true
        c.setFixedLengthStreamingMode(files.sumOf { it.length() })
        c.setRequestProperty("X-Receta", recipe.toJson().put("rotation", rotation).put("exacto", exact).toString())
        c.setRequestProperty("X-Corta", (files.getOrNull(1)?.length() ?: 0).toString())
        c.outputStream.use { o -> files.forEach { f -> f.inputStream().use { it.copyTo(o, 1 shl 16) } } }
        return answer(c)
    }

    companion object {
        /** reafilm://pc?h=<ip:port>&t=<token>. Any web page can open this link, so only home-network addresses pass
         *  and the app still asks before pairing: photos must never go to a stranger's server. */
        fun parse(u: Uri?): Pair<String, String>? {
            if (u?.scheme != "reafilm" || u.host != "pc") return null
            val h = u.getQueryParameter("h") ?: return null; val t = u.getQueryParameter("t") ?: return null
            return if (isLocal(h) && Regex("[\\w-]{16,64}").matches(t)) h to t else null
        }
        fun isLocal(h: String): Boolean {
            val g = Regex("(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3}):(\\d{2,5})").matchEntire(h)?.groupValues?.drop(1)?.map { it.toInt() } ?: return false
            if (g.take(4).any { it > 255 } || g[4] > 65535) return false
            val (a, b) = g
            return a == 10 || (a == 192 && b == 168) || (a == 172 && b in 16..31) || (a == 127 && b == 0)
        }
    }
}
