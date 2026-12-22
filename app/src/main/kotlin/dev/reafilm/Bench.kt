package dev.reafilm

import android.content.Context
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Matrix
import android.net.Uri
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.provider.MediaStore
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.GLES20.*
import android.opengl.GLES30.*
import android.opengl.GLES31.*
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow

/** Runs the film pipeline on the GPU over `<name>.u16` + `<name>.json` and times each pass. */
/** What the user chose for one photo: film + the 5 controls, all at "like the real film" by default.
 *  Same keys as tools/pcrender.py --receta: the PC link sends exactly this. */
data class Recipe(val film: String = "portra400", val ev: Float = 0f, val color: Float = 0f,
                  val halo: Float = 1f, val haloSize: Float = 1f, val grain: Float = 1f,
                  val lab: String = "auto") {   // auto | dia | noche: the light the lab balances for, see Bench.labGain
    fun toJson() = JSONObject().put("film", film).put("ev", ev.toDouble()).put("color", color.toDouble())
        .put("halo", halo.toDouble()).put("halo_size", haloSize.toDouble()).put("grain", grain.toDouble())
        .put("lab", lab)
    companion object {
        fun fromJson(o: JSONObject) = Recipe(o.optString("film", "portra400"), o.optDouble("ev", 0.0).toFloat(),
            o.optDouble("color", 0.0).toFloat(), o.optDouble("halo", 1.0).toFloat(),
            o.optDouble("halo_size", 1.0).toFloat(), o.optDouble("grain", 1.0).toFloat(),
            o.optString("lab").takeIf { it in LABS } ?: "auto")
        val LABS = listOf("auto", "dia", "noche")
    }
}

class Bench(private val ctx: Context) {
    private val dir = ctx.getExternalFilesDir(null)!!

    /** Set by [run] when the photo went to the phone's gallery (Pictures/ReaFilm). */
    var published: Uri? = null
    private var egl: Triple<EGLDisplay, EGLContext, EGLSurface>? = null

    /** [rotation]: degrees to turn the output upright. [publish]: save to the gallery instead of `<name>.out.jpg`.
     *  [crystal]: Extra Pro, crystal-by-crystal grain (beta: slow, tiled). */
    fun run(name: String, runs: Int, recipe: Recipe = Recipe(), rotation: Int = 0, publish: Boolean = false,
            crystal: Boolean = false): String {
        initEgl()
        gpu.lock()
        try { return develop(name, runs, recipe, rotation, publish, crystal) } finally { releaseEgl(); gpu.unlock() }
    }

    private fun develop(name: String, runs: Int, recipe: Recipe, rotation: Int, publish: Boolean, crystal: Boolean): String {
        val film = recipe.film
        val halo = recipe.halo
        val grain = recipe.grain
        val out = StringBuilder()
        val ext = glGetString(GL_EXTENSIONS) ?: ""
        out.appendLine("GL_VERSION: ${glGetString(GL_VERSION)}")
        out.appendLine("GL_RENDERER: ${glGetString(GL_RENDERER)}")
        out.appendLine("fp16 renderizable: ${"GL_EXT_color_buffer_half_float" in ext || "GL_EXT_color_buffer_float" in ext}")

        val meta = JSONObject(File(dir, "$name.json").readText())
        val w = meta.getInt("width")
        val h = meta.getInt("height")
        val raw = File(dir, "$name.u16").readBytes()
        val bayerBuf = ByteBuffer.allocateDirect(raw.size).order(ByteOrder.LITTLE_ENDIAN).put(raw).also { it.flip() }
        // Optional short-exposure bracket frame for the highlights.
        val shortRatio = meta.optDouble("short_ratio", 0.0).toFloat()
        val shortBuf = File(dir, "$name.short.u16").takeIf { shortRatio > 0f && it.exists() }?.readBytes()
            ?.let { ByteBuffer.allocateDirect(it.size).order(ByteOrder.LITTLE_ENDIAN).put(it).also { b -> b.flip() } }
        out.appendLine("imagen: ${w}x$h (${"%.1f".format(w * h / 1e6)} MP)")

        // Film parameters in physical units (µm on a 36 mm frame), converted to pixels here.
        val umPerPx = meta.optDouble("frame_mm", 36.0) * 1000.0 / w
        // Film baked by tools/bakefilm.py: layer matrix, characteristic curves, print LUT.
        val fm = JSONObject(ctx.assets.open("films/$film.json").bufferedReader().readText())
        out.appendLine("película: ${fm.getString("film")} -> ${fm.getString("paper")}")
        // ponytail: halo size 0.5-2x; past that the Gaussian weights over 7 pyramid levels get truncated
        val haloRadiusUm = fm.getDouble("halo_radius_um") * recipe.haloSize.coerceIn(0.5f, 2f)
        // Grain from the datasheet: RMS granularity is σ(density)×1000 through a 48 µm aperture (area 1810 µm²).
        // Selwyn: σ·√area is constant, and the area that averages independent noise is at least one dye cloud.
        val rmsGranularity = fm.getDouble("rms_granularity")
        val cloudUm = fm.getDouble("cloud_um")   // dye cloud Gaussian σ (~15 µm across)
        val cloudArea = maxOf(umPerPx * umPerPx, 4 * Math.PI * cloudUm * cloudUm)
        // × K_STAT: measured calibration to the datasheet at D = 1 (tools/cuna.py), keep in step with pcrender.py
        val grainSigma = (rmsGranularity / 1000 * Math.sqrt(1810.0 / cloudArea) * (10 / 9.3)).toFloat()  // in layer density
        val noiseW = noiseWeights(cloudUm / umPerPx).map { it.toFloat() }   // grain filter
        val imgW = (0..2).map { gtri(it.toDouble(), cloudUm / umPerPx).toFloat() }   // dye-cloud image blur
        out.appendLine("nubes: σ %.4f px  imgW %s  noiseW %s".format(cloudUm / umPerPx, imgW.joinToString(" ") { "%.5f".format(it) }, noiseW.joinToString(" ") { "%.5f".format(it) }))

        val pDemosaic = program("demosaic.comp")
        val pDown = program("down.comp")
        val pUp = program("up.comp")
        val pFinish = program("finish.comp")
        // finish.comp writes each layer's density; develop.comp (fast) or crystal.comp (Extra Pro) makes the print.
        val pDevelop = if (crystal) 0 else program("develop.comp")
        val pCrystal = if (crystal) program("crystal.comp") else 0

        val layerM = FloatArray(9) { fm.getJSONArray("layer_matrix").getDouble(it).toFloat() }
        val curves = fm.getJSONArray("curves"); val curves0 = fm.getJSONArray("curves0")   // rows 0 and 1: finish.comp
        val curveBuf = ByteBuffer.allocateDirect(curves.length() * 32).order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (cv in arrayOf(curves, curves0)) for (k in 0 until curves.length()) {
            val row = cv.getJSONArray(k)
            for (c in 0 until 3) curveBuf.put(row.getDouble(c).toFloat())
            curveBuf.put(1f)
        }
        curveBuf.flip()
        val texCurves = tex(curves.length(), 2, GL_RGBA16F, linear = true)
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, curves.length(), 2, GL_RGBA, GL_FLOAT, curveBuf)
        val dMax = fm.getJSONArray("d_max")
        val lutN = fm.getInt("lut_size")
        val lutBytes = ctx.assets.open("films/$film.lut").readBytes()
        val texPrint = IntArray(1).also { glGenTextures(1, it, 0) }[0]
        glBindTexture(GL_TEXTURE_3D, texPrint)
        glTexStorage3D(GL_TEXTURE_3D, 1, GL_RGBA8, lutN, lutN, lutN)
        glPixelStorei(GL_UNPACK_ALIGNMENT, 1)
        glTexSubImage3D(GL_TEXTURE_3D, 0, 0, 0, 0, lutN, lutN, lutN, GL_RGBA, GL_UNSIGNED_BYTE,
            ByteBuffer.allocateDirect(lutBytes.size).put(lutBytes).also { it.flip() })
        for (pn in intArrayOf(GL_TEXTURE_MIN_FILTER, GL_TEXTURE_MAG_FILTER)) glTexParameteri(GL_TEXTURE_3D, pn, GL_LINEAR)
        for (pn in intArrayOf(GL_TEXTURE_WRAP_S, GL_TEXTURE_WRAP_T, GL_TEXTURE_WRAP_R)) glTexParameteri(GL_TEXTURE_3D, pn, GL_CLAMP_TO_EDGE)

        val texBayer = tex(w, h, GL_R16UI, linear = false)
        val texShort = if (shortBuf != null) tex(w, h, GL_R16UI, linear = false) else tex(1, 1, GL_R16UI, linear = false)
        val texExp = tex(w, h, GL_RGBA16F, linear = true)
        val levels = 7
        val sizes = ArrayList<Pair<Int, Int>>()
        var lw = w; var lh = h
        // + MARGIN texels on each side: the halo spilling past the frame edge (down.comp), keep in step with pcrender.py
        repeat(levels) { lw = maxOf(1, (lw + 1) / 2); lh = maxOf(1, (lh + 1) / 2); sizes += (lw + 2 * MARGIN) to (lh + 2 * MARGIN) }
        val pyr = sizes.map { (a, b) -> tex(a, b, GL_RGBA16F, linear = true) }
        val acc = sizes.map { (a, b) -> tex(a, b, GL_RGBA16F, linear = true) }
        val texOut = tex(w, h, GL_RGBA8, linear = false)
        val texLayers = tex(w, h, GL_RGBA16F, linear = false)
        // Lens shading gain map, one channel per CFA position; 1x1 of ones when the photo has none.
        val sh = meta.optJSONObject("shading")
        val shW = sh?.getInt("w") ?: 1
        val shH = sh?.getInt("h") ?: 1
        val shBuf = ByteBuffer.allocateDirect(shW * shH * 16).order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (k in 0 until shW * shH) for (i in 0 until 4)
            shBuf.put(sh?.getJSONArray("maps")?.getJSONArray(i)?.getDouble(k)?.toFloat() ?: 1f)
        shBuf.flip()
        val texShading = tex(shW, shH, GL_RGBA16F, linear = true)
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, shW, shH, GL_RGBA, GL_FLOAT, shBuf)

        // Halo kernel as a sum of Gaussians: center the weights on the pyramid level whose blur ≈ radius.
        val center = ln(haloRadiusUm / umPerPx) / ln(2.0)
        val weights = (1..levels).map { i -> exp(-0.5 * ((i - center) / 0.8).let { it * it }) }
        val wSum = weights.sum()

        val cfa = meta.getJSONArray("cfa").let { a -> IntArray(4) { a.getInt(it) } }
        val black = meta.getJSONArray("black").let { a -> FloatArray(4) { a.getDouble(it).toFloat() } }
        val m = meta.getJSONArray("cam_to_scene").let { a -> FloatArray(9) { a.getDouble(it).toFloat() } }

        val times = linkedMapOf<String, MutableList<Double>>()
        fun timed(label: String, block: () -> Unit) {
            glFinish()
            val t0 = System.nanoTime()
            block()
            glFinish()
            times.getOrPut(label) { mutableListOf() } += (System.nanoTime() - t0) / 1e6
        }
        val pixels = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        val fbo = IntArray(1).also { glGenFramebuffers(1, it, 0) }[0]

        repeat(runs) { run ->
            timed("subida") {
                glPixelStorei(GL_UNPACK_ALIGNMENT, 1)
                glBindTexture(GL_TEXTURE_2D, texBayer)
                bayerBuf.rewind()
                glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RED_INTEGER, GL_UNSIGNED_SHORT, bayerBuf)
                if (shortBuf != null) {
                    glBindTexture(GL_TEXTURE_2D, texShort)
                    shortBuf.rewind()
                    glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RED_INTEGER, GL_UNSIGNED_SHORT, shortBuf)
                }
            }
            timed("demosaic") {
                glUseProgram(pDemosaic)
                sampler(pDemosaic, "uBayer", 0, texBayer)
                sampler(pDemosaic, "uShading", 1, texShading)
                sampler(pDemosaic, "uShort", 2, texShort)
                glUniform1f(loc(pDemosaic, "uShortRatio"), if (shortBuf != null) shortRatio else 0f)
                glUniform1f(loc(pDemosaic, "uLightBoost"), meta.optDouble("luces", LIGHTS).toFloat())
                glUniform4i(loc(pDemosaic, "uCfa"), cfa[0], cfa[1], cfa[2], cfa[3])
                glUniform4f(loc(pDemosaic, "uBlack"), black[0], black[1], black[2], black[3])
                glUniform1f(loc(pDemosaic, "uWhite"), meta.getDouble("white").toFloat())
                glUniformMatrix3fv(loc(pDemosaic, "uCamToScene"), 1, true, m, 0)
                glUniform1f(loc(pDemosaic, "uGain"), meta.optDouble("gain", 1.0).toFloat() * 2f.pow(recipe.ev))
                val cw = meta.optJSONArray("clip_white")
                glUniform3f(loc(pDemosaic, "uClipWhite"),
                    cw?.getDouble(0)?.toFloat() ?: 1f, cw?.getDouble(1)?.toFloat() ?: 1f, cw?.getDouble(2)?.toFloat() ?: 1f)
                image(texExp, GL_RGBA16F)
                dispatch(w, h)
            }
            timed("halo (pirámide)") {
                glUseProgram(pDown)
                for (i in 0 until levels) {
                    sampler(pDown, "uSrc", 0, if (i == 0) texExp else pyr[i - 1])
                    glUniform1f(loc(pDown, "uSrcMargin"), if (i == 0) 0f else MARGIN.toFloat())
                    image(pyr[i], GL_RGBA16F)
                    dispatch(sizes[i].first, sizes[i].second)
                }
                glUseProgram(pUp)
                for (i in levels - 1 downTo 0) {
                    sampler(pUp, "uLevel", 0, pyr[i])
                    sampler(pUp, "uCoarse", 1, if (i == levels - 1) pyr[i] else acc[i + 1])
                    glUniform1f(loc(pUp, "uWeight"), (weights[i] / wSum).toFloat())
                    glUniform1f(loc(pUp, "uHasCoarse"), if (i == levels - 1) 0f else 1f)
                    image(acc[i], GL_RGBA16F)
                    dispatch(sizes[i].first, sizes[i].second)
                }
            }
            timed("capas (color + halo + curva)") {
                glUseProgram(pFinish)
                sampler(pFinish, "uExp", 0, texExp)
                sampler(pFinish, "uHalo", 1, acc[0])
                sampler(pFinish, "uChroma", 4, pyr[1])
                sampler(pFinish, "uChroma2", 5, pyr[3])
                fun v3(key: String) = fm.getJSONArray(key).let { a -> FloatArray(3) { a.getDouble(it).toFloat() } }
                glUniform3fv(loc(pFinish, "uHaloBack"), 1, v3("halo"), 0)
                glUniform1f(loc(pFinish, "uHaloStrength"), halo)
                // colour slider -1..1 = up to half a stop more red and less blue (about a CC30 filter), or the reverse
                val lg = labGain(fm, recipe.lab, meta.optJSONArray("luz_rgb")?.let { a -> DoubleArray(3) { a.getDouble(it) } })
                glUniform3f(loc(pFinish, "uLayerGain"), lg[0] * 2f.pow(0.5f * recipe.color), lg[1], lg[2] * 2f.pow(-0.5f * recipe.color))
                glUniformMatrix3fv(loc(pFinish, "uLayerM"), 1, true, layerM, 0)
                sampler(pFinish, "uCurves", 2, texCurves)
                glUniform2f(loc(pFinish, "uLogE"), fm.getDouble("log_e_min").toFloat(), fm.getDouble("log_e_max").toFloat())
                glUniform2f(loc(pFinish, "uLogE0"), fm.getDouble("log_e0_min").toFloat(), fm.getDouble("log_e0_max").toFloat())
                glUniformMatrix3fv(loc(pFinish, "uCouplers"), 1, true, FloatArray(9) { fm.getJSONArray("couplers").getDouble(it).toFloat() }, 0)
                image(texLayers, GL_RGBA16F)
                dispatch(w, h)
            }
            fun filmUniforms(pr: Int) {   // shared by develop.comp and crystal.comp
                glUseProgram(pr)
                sampler(pr, "uE", 0, texLayers)
                glActiveTexture(GL_TEXTURE3); glBindTexture(GL_TEXTURE_3D, texPrint)
                glUniform1i(loc(pr, "uPrint"), 3)
                glUniform3f(loc(pr, "uDMax"), dMax.getDouble(0).toFloat(), dMax.getDouble(1).toFloat(), dMax.getDouble(2).toFloat())
                glUniform1f(loc(pr, "uLutMax"), fm.getDouble("lut_max").toFloat())
            }
            if (!crystal) timed("nubes + grano + copia") {
                filmUniforms(pDevelop)
                glUniform1f(loc(pDevelop, "uGrain"), grain)
                glUniform1f(loc(pDevelop, "uGrainSigma"), grainSigma)
                glUniform3f(loc(pDevelop, "uNoiseW"), noiseW[0], noiseW[1], noiseW[2])
                glUniform3f(loc(pDevelop, "uImgW"), imgW[0], imgW[1], imgW[2])
                glUniform1ui(loc(pDevelop, "uSeed"), (run + 1) * -1640531535)  // golden-ratio hash spreads the seeds
                image(texOut, GL_RGBA8)
                dispatch(w, h)
            } else timed("cristal por cristal") {
                filmUniforms(pCrystal)
                // Poisson crystals developed with probability f: matched to the datasheet at f = 1/2 (as pcrender.py)
                val s48 = rmsGranularity / 1000
                // grain slider: σ ∝ 1/√λ, so λ / g². ponytail: g ≥ 0.7, finer grain means more crystals (time ∝ λ, 2x at 0.7)
                val g2 = grain.coerceAtLeast(0.7f).let { it * it }
                val lam = FloatArray(3) { (0.5 * dMax.getDouble(it).let { d -> d * d } / (s48 * s48 * 1810) * umPerPx * umPerPx * K_CRYSTAL / g2).toFloat() }
                glUniform3f(loc(pCrystal, "uLambda"), lam[0], lam[1], lam[2])
                glUniform1f(loc(pCrystal, "uCloud"), (cloudUm / umPerPx).toFloat())
                glUniform1ui(loc(pCrystal, "uSeed"), (run + 1) * -1640531535 + 12345)
                image(texOut, GL_RGBA8)
                // one tile per dispatch, finished before the next: under the GPU watchdog
                for (ty in 0 until h step TILE) for (tx in 0 until w step TILE) {
                    glUniform2i(loc(pCrystal, "uOffset"), tx, ty)
                    glDispatchCompute(TILE / 16, TILE / 16, 1)
                    glFinish()
                }
                glMemoryBarrier(GL_ALL_BARRIER_BITS)
            }
            timed("lectura") {
                glBindFramebuffer(GL_FRAMEBUFFER, fbo)
                glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texOut, 0)
                pixels.rewind()
                glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, pixels)
                glBindFramebuffer(GL_FRAMEBUFFER, 0)
            }
        }
        val err = glGetError()
        if (err != GL_NO_ERROR) out.appendLine("GL error: 0x${Integer.toHexString(err)}")

        val t0 = System.nanoTime()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        pixels.rewind()
        bmp.copyPixelsFromBuffer(pixels)
        val upright = if (rotation % 360 == 0) bmp
            else Bitmap.createBitmap(bmp, 0, 0, w, h, Matrix().apply { postRotate(rotation.toFloat()) }, false).also { bmp.recycle() }
        if (publish) {
            published = publish(ctx, name, film + if (crystal) "_cristal" else "") { upright.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        } else File(dir, "$name.out.jpg").outputStream().use { upright.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        upright.recycle()
        val jpegMs = (System.nanoTime() - t0) / 1e6

        // Median of the runs, dropping the first (shader compile + driver warm-up).
        out.appendLine("ms por pasada (mediana de ${runs - 1}, sin la primera):")
        var gpuTotal = 0.0
        for ((label, list) in times) {
            val med = list.drop(1).sorted().let { if (it.isEmpty()) list[0] else it[it.size / 2] }
            if (label != "subida" && label != "lectura") gpuTotal += med
            out.appendLine("  %-24s %8.1f   (primera %.1f)".format(label, med, list[0]))
        }
        out.appendLine("  %-24s %8.1f".format("TOTAL GPU", gpuTotal))
        out.appendLine("  %-24s %8.1f".format("JPEG (CPU)", jpegMs))
        out.appendLine("salida: ${published ?: File(dir, "$name.out.jpg")}")
        File(dir, "$name.report.txt").writeText(out.toString())
        return out.toString()
    }

    private fun initEgl() {
        val d = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2)
        check(EGL14.eglInitialize(d, v, 0, v, 1)) { "eglInitialize" }
        val cfg = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        EGL14.eglChooseConfig(
            d, intArrayOf(EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE), 0,
            cfg, 0, 1, n, 0,
        )
        check(n[0] > 0) { "sin EGLConfig ES3" }
        val c = EGL14.eglCreateContext(d, cfg[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        val s = EGL14.eglCreatePbufferSurface(d, cfg[0], intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(d, s, s, c)) { "eglMakeCurrent" }
        egl = Triple(d, c, s)
    }

    /** Frees the context and with it every texture (~400 MB at 12 MP): a new one per photo. */
    private fun releaseEgl() {
        val (d, c, s) = egl ?: return
        EGL14.eglMakeCurrent(d, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(d, s); EGL14.eglDestroyContext(d, c)
        egl = null
    }

    private fun program(asset: String, edit: (String) -> String = { it }): Int {
        val src = HEADER + edit(ctx.assets.open("shaders/$asset").bufferedReader().readText())
        val sh = glCreateShader(GL_COMPUTE_SHADER)
        glShaderSource(sh, src)
        glCompileShader(sh)
        val ok = IntArray(1)
        glGetShaderiv(sh, GL_COMPILE_STATUS, ok, 0)
        check(ok[0] != 0) { "$asset: ${glGetShaderInfoLog(sh)}" }
        val p = glCreateProgram()
        glAttachShader(p, sh)
        glLinkProgram(p)
        glGetProgramiv(p, GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "$asset link: ${glGetProgramInfoLog(p)}" }
        return p
    }

    private fun tex(w: Int, h: Int, fmt: Int, linear: Boolean): Int {
        val id = IntArray(1).also { glGenTextures(1, it, 0) }[0]
        glBindTexture(GL_TEXTURE_2D, id)
        glTexStorage2D(GL_TEXTURE_2D, 1, fmt, w, h)
        val f = if (linear) GL_LINEAR else GL_NEAREST
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, f)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, f)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        return id
    }

    private fun loc(p: Int, name: String) = glGetUniformLocation(p, name)

    private fun sampler(p: Int, name: String, unit: Int, tex: Int) {
        glActiveTexture(GL_TEXTURE0 + unit)
        glBindTexture(GL_TEXTURE_2D, tex)
        glUniform1i(loc(p, name), unit)
    }

    private fun image(tex: Int, fmt: Int) = glBindImageTexture(0, tex, 0, false, 0, GL_WRITE_ONLY, fmt)

    private fun dispatch(w: Int, h: Int) {
        glDispatchCompute((w + 15) / 16, (h + 15) / 16, 1)
        glMemoryBarrier(GL_TEXTURE_FETCH_BARRIER_BIT or GL_SHADER_IMAGE_ACCESS_BARRIER_BIT or GL_FRAMEBUFFER_BARRIER_BIT)
    }

    companion object {
        /** A new JPEG in the phone's gallery (Pictures/ReaFilm). */
        /** One development at a time; fair, so AJUSTAR gets its turn between queued shots. */
        private val gpu = java.util.concurrent.locks.ReentrantLock(true)

        fun publish(ctx: Context, name: String, suffix: String, write: (OutputStream) -> Unit): Uri {
            val cr = ctx.contentResolver
            val uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "ReaFilm_${name.removePrefix("foto_")}_$suffix.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/ReaFilm")
            })!!
            cr.openOutputStream(uri)!!.use(write)
            return uri
        }
        /** Copies a photo's RAWs to Download/ReaFilm, where they outlive the app. False if they were already there. */
        fun exportRaw(ctx: Context, dir: File, name: String): Boolean {
            val cr = ctx.contentResolver; val base = MediaStore.Downloads.EXTERNAL_CONTENT_URI; var any = false
            for (f in listOf(File(dir, "$name.dng"), File(dir, "${name}_short.dng"))) {
                if (!f.exists()) continue
                val there = cr.query(base, arrayOf(MediaStore.MediaColumns._ID), "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.SIZE} = ?",
                    arrayOf(f.name, "Download/ReaFilm/", f.length().toString()), null)?.use { it.count > 0 } ?: false
                if (there) continue
                val uri = cr.insert(base, ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, f.name); put(MediaStore.MediaColumns.MIME_TYPE, "image/x-adobe-dng")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/ReaFilm"); put(MediaStore.MediaColumns.IS_PENDING, 1)
                }) ?: error("no se pudo escribir en Descargas")
                try {
                    cr.openOutputStream(uri)!!.use { o -> f.inputStream().use { it.copyTo(o, 1 shl 20) } }
                    cr.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                } catch (e: Exception) { cr.delete(uri, null, null); throw e }   // no half copies (phone full)
                any = true
            }
            return any
        }
        /** The lab's colour correction, as exposure per layer: brings a grey under light [luz] (scene RGB) to where the
         *  film's own light puts it. auto = the light the phone measured (null: untouched). = pcrender.lab_gain */
        fun labGain(fm: JSONObject, lab: String, luz: DoubleArray?): FloatArray {
            fun v(k: String) = fm.getJSONArray(k).let { a -> DoubleArray(3) { a.getDouble(it) } }
            val l = when (lab) { "dia" -> v("luz_dia"); "noche" -> v("luz_noche"); else -> luz } ?: return floatArrayOf(1f, 1f, 1f)
            val r = layers(fm, v("luz_ref")); val e = layers(fm, l)
            val g = DoubleArray(3) { r[it] / maxOf(e[it], 1e-4) }
            return FloatArray(3) { (g[1] * (g[it] / g[1]).coerceIn(1 / LAB_MAX, LAB_MAX)).toFloat() }
        }
        fun layers(fm: JSONObject, rgb: DoubleArray) = fm.getJSONArray("layer_matrix").let { m ->
            DoubleArray(3) { i -> (0..2).sumOf { m.getDouble(3 * i + it) * rgb[it] } } }
        const val LAB_MAX = 6.0   // = pcrender.py
        const val LIGHTS = 300.0  // = pcrender.py: clipped lights vs the clip level, when the photo has no measurement
        /** (Gaussian σ = s px ⊗ triangle [-1, 1]) at offset k: a dye cloud integrated over its crystal's cell and the
         *  pixel it lands on, the crystals' image blur in expectation (same as tools/pcrender.py gtri). */
        fun gtri(k: Double, s: Double): Double {
            val n = 400
            var acc = 0.0
            for (i in 0 until n) {
                val t = -1 + (i + 0.5) * 2 / n
                acc += (1 - Math.abs(t)) * exp(-0.5 * ((k - t) / s) * ((k - t) / s))
            }
            return acc * 2 / n / (s * Math.sqrt(2 * Math.PI))
        }
        /** Grain filter taps at |offset| 0, 1, 2: zero-phase square root of the crystals' noise correlation (gtri at
         *  σ√2), scaled so uniform noise (var 1/12) through the 5x5 without corners has variance 1. = pcrender. */
        fun noiseWeights(s: Double): DoubleArray {
            val r = DoubleArray(7) { gtri(it.toDouble(), s * Math.sqrt(2.0)) }
            val n = 64
            val sq = DoubleArray(n) { m ->
                Math.sqrt(maxOf(r[0] + 2 * (1..6).sumOf { k -> r[k] * Math.cos(2 * Math.PI * m * k / n) }, 0.0))
            }
            val w = DoubleArray(3) { j -> (0 until n).sumOf { m -> sq[m] * Math.cos(2 * Math.PI * m * j / n) } / n }
            var v = 0.0
            for (i in -2..2) for (j in -2..2) if (Math.abs(i) + Math.abs(j) < 4) v += (w[Math.abs(i)] * w[Math.abs(j)]).let { it * it }
            val k = Math.pow(12 / v, 0.25)
            return DoubleArray(3) { w[it] * k }
        }
        const val K_CRYSTAL = 0.85 * 0.85   // keep in step with tools/pcrender.py
        const val TILE = 256
        const val MARGIN = 4
        // The PC side prepends "#version 430" instead; shader bodies are shared.
        const val HEADER = "#version 310 es\nprecision highp float;\nprecision highp int;\n" +
            "precision highp sampler2D;\nprecision highp sampler3D;\nprecision highp usampler2D;\nprecision highp image2D;\n"
    }
}
