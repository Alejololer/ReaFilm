package dev.reafilm

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES
import android.opengl.EGL14
import android.opengl.EGLSurface
import android.opengl.GLES30.*
import android.opengl.GLSurfaceView
import android.util.Size
import android.view.Surface
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.pow

/** Approximate live film in the viewfinder: the film's curves + print LUT on the phone's processed preview
 *  (as tools/filtro.py does on its JPEG). Exposure and colour show; halo and grain only in the developed photo.
 *  ponytail: fixed gain K, measured on 9 JPEG+RAW pairs (±0.16 stops mean, 0.32 max, vs the RAW development). */
class FilmPreview(ctx: Context, private val size: Size, private val onSurface: (Surface) -> Unit) :
    GLSurfaceView(ctx), GLSurfaceView.Renderer {
    @Volatile var recipe = Recipe()
    @Volatile var luz = doubleArrayOf(1.0, 1.0, 1.0)   // light the phone measures (scene RGB)
    /** A second screen (the cover display) that shows the same picture, whole; [coverTurn] 180 if it hangs upside down. */
    @Volatile var cover: Surface? = null
    @Volatile var coverTurn = false
    @Volatile var mirror = false   // selfie: phone closed, the app itself on the cover display
    /** Gets a small upright frame of the camera, without film, about 6 times per second. Null: nothing is read. */
    @Volatile var watch: ((Bitmap) -> Unit)? = null
    private var watchProg = 0; private var watchFbo = 0; private var watchedAt = 0L
    private var coverOf: Surface? = null; private var coverEgl: EGLSurface = EGL14.EGL_NO_SURFACE
    private var vw = 0; private var vh = 0
    /** Where the camera draws. Outlives the window's surface: after a trip to another app or display the camera must be reopened on it. */
    @Volatile var camera: Surface? = null; private set
    private lateinit var st: SurfaceTexture
    private var prog = 0; private var camTex = 0; private var curveTex = 0; private var lutTex = 0
    private var film: String? = null
    private lateinit var fm: JSONObject
    private val texM = FloatArray(16)
    private val quad = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)).also { it.flip() }

    init { setEGLContextClientVersion(3); setRenderer(this); renderMode = RENDERMODE_WHEN_DIRTY }

    override fun onSurfaceCreated(gl: GL10?, c: EGLConfig?) {
        prog = link(VS, FS); watchFbo = 0
        camTex = IntArray(1).also { glGenTextures(1, it, 0) }[0]
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, camTex)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        st = SurfaceTexture(camTex).apply {
            setDefaultBufferSize(size.width, size.height)
            setOnFrameAvailableListener { requestRender() }
        }
        film = null
        onSurface(Surface(st).also { camera = it })
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) { vw = w; vh = h }

    override fun onDrawFrame(gl: GL10?) {
        st.updateTexImage(); st.getTransformMatrix(texM)   // includes the sensor's rotation
        val r = recipe
        if (r.film != film) loadFilm(r.film)
        glUseProgram(prog)
        glActiveTexture(GL_TEXTURE0); glBindTexture(GL_TEXTURE_EXTERNAL_OES, camTex); glUniform1i(loc("uCam"), 0)
        glActiveTexture(GL_TEXTURE1); glBindTexture(GL_TEXTURE_2D, curveTex); glUniform1i(loc("uCurves"), 1)
        glActiveTexture(GL_TEXTURE2); glBindTexture(GL_TEXTURE_3D, lutTex); glUniform1i(loc("uPrint"), 2)
        glUniformMatrix4fv(loc("uTex"), 1, false, texM, 0)
        val m = FloatArray(9) { fm.getJSONArray("layer_matrix").getDouble(it).toFloat() }
        glUniformMatrix3fv(loc("uLayerM"), 1, true, m, 0)
        // The preview comes already balanced to white by the phone: put the light back per layer, then the lab's correction.
        val lab = Bench.labGain(fm, r.lab, luz); val lit = Bench.layers(fm, luz); val white = Bench.layers(fm, doubleArrayOf(1.0, 1.0, 1.0))
        val g = FloatArray(3) { (lit[it] / white[it]).toFloat() * lab[it] }
        glUniform3f(loc("uLayerGain"), g[0] * 2f.pow(0.5f * r.color), g[1], g[2] * 2f.pow(-0.5f * r.color))   // as Bench.kt
        glUniform1f(loc("uGain"), K * 2f.pow(r.ev))
        glUniform2f(loc("uLogE"), fm.getDouble("log_e_min").toFloat(), fm.getDouble("log_e_max").toFloat())
        glUniform2f(loc("uLogE0"), fm.getDouble("log_e0_min").toFloat(), fm.getDouble("log_e0_max").toFloat())
        glUniformMatrix3fv(loc("uCouplers"), 1, true, FloatArray(9) { fm.getJSONArray("couplers").getDouble(it).toFloat() }, 0)
        glUniform1f(loc("uLutMax"), fm.getDouble("lut_max").toFloat())
        val a = glGetAttribLocation(prog, "aPos")
        glEnableVertexAttribArray(a)
        glVertexAttribPointer(a, 2, GL_FLOAT, false, 0, quad)
        glViewport(0, 0, vw, vh); glUniform2f(loc("uFlip"), if (mirror) -1f else 1f, 1f)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
        drawCover()
        watch?.let { f -> val now = System.nanoTime(); if (now - watchedAt > 160_000_000) { watchedAt = now; f(smallFrame()) } }
    }

    private fun smallFrame(): Bitmap {
        if (watchFbo == 0) {
            val t = IntArray(1).also { glGenTextures(1, it, 0) }[0]
            glBindTexture(GL_TEXTURE_2D, t); glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, WW, WH)
            watchFbo = IntArray(1).also { glGenFramebuffers(1, it, 0) }[0]
            glBindFramebuffer(GL_FRAMEBUFFER, watchFbo); glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, t, 0)
            watchProg = link(VS, FS_PLAIN)
        }
        glBindFramebuffer(GL_FRAMEBUFFER, watchFbo); glUseProgram(watchProg); glViewport(0, 0, WW, WH)
        glActiveTexture(GL_TEXTURE0); glBindTexture(GL_TEXTURE_EXTERNAL_OES, camTex)
        glUniform1i(glGetUniformLocation(watchProg, "uCam"), 0)
        glUniformMatrix4fv(glGetUniformLocation(watchProg, "uTex"), 1, false, texM, 0)
        glUniform2f(glGetUniformLocation(watchProg, "uFlip"), 1f, -1f)   // first row read = top of the picture
        val a = glGetAttribLocation(watchProg, "aPos")
        glEnableVertexAttribArray(a); glVertexAttribPointer(a, 2, GL_FLOAT, false, 0, quad)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
        val b = ByteBuffer.allocateDirect(WW * WH * 4).order(ByteOrder.nativeOrder())
        glReadPixels(0, 0, WW, WH, GL_RGBA, GL_UNSIGNED_BYTE, b)
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        return Bitmap.createBitmap(WW, WH, Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(b) }
    }

    fun dropCover() {
        if (coverEgl != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(EGL14.eglGetCurrentDisplay(), coverEgl)
        coverEgl = EGL14.EGL_NO_SURFACE; coverOf = null
    }

    /** Same program and textures, onto the cover display, mirrored: whoever poses sees themself as in a mirror. */
    private fun drawCover() {
        val dpy = EGL14.eglGetCurrentDisplay(); val ctx = EGL14.eglGetCurrentContext()
        val main = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
        val want = cover
        if (want !== coverOf) {
            if (coverEgl != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, coverEgl)
            coverEgl = EGL14.EGL_NO_SURFACE; coverOf = want
            if (want != null && want.isValid) {
                val id = IntArray(1); EGL14.eglQueryContext(dpy, ctx, EGL14.EGL_CONFIG_ID, id, 0)
                val cfg = arrayOfNulls<android.opengl.EGLConfig>(1)
                EGL14.eglChooseConfig(dpy, intArrayOf(EGL14.EGL_CONFIG_ID, id[0], EGL14.EGL_NONE), 0, cfg, 0, 1, IntArray(1), 0)
                coverEgl = runCatching { EGL14.eglCreateWindowSurface(dpy, cfg[0], want, intArrayOf(EGL14.EGL_NONE), 0) }.getOrNull() ?: EGL14.EGL_NO_SURFACE
            }
        }
        if (coverEgl == EGL14.EGL_NO_SURFACE || !EGL14.eglMakeCurrent(dpy, coverEgl, coverEgl, ctx)) return
        val s = IntArray(2)
        EGL14.eglQuerySurface(dpy, coverEgl, EGL14.EGL_WIDTH, s, 0); EGL14.eglQuerySurface(dpy, coverEgl, EGL14.EGL_HEIGHT, s, 1)
        EGL14.eglSwapInterval(dpy, 0)                       // never make the viewfinder wait for the other screen
        glClearColor(0f, 0f, 0f, 1f); glClear(GL_COLOR_BUFFER_BIT)
        val w = minOf(s[0], s[1] * 3 / 4); val h = w * 4 / 3  // the whole frame: what will be in the photo
        glViewport((s[0] - w) / 2, (s[1] - h) / 2, w, h)
        glUniform2f(loc("uFlip"), if (coverTurn) 1f else -1f, if (coverTurn) -1f else 1f)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
        EGL14.eglSwapBuffers(dpy, coverEgl)
        EGL14.eglMakeCurrent(dpy, main, main, ctx)
    }

    private fun loadFilm(id: String) {
        fm = JSONObject(context.assets.open("films/$id.json").bufferedReader().readText())
        val curves = fm.getJSONArray("curves"); val curves0 = fm.getJSONArray("curves0")   // rows 0 and 1: finish.comp
        val buf = ByteBuffer.allocateDirect(curves.length() * 32).order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (cv in arrayOf(curves, curves0)) for (k in 0 until curves.length()) { val row = cv.getJSONArray(k); for (c in 0 until 3) buf.put(row.getDouble(c).toFloat()); buf.put(1f) }
        buf.flip()
        if (curveTex == 0) curveTex = IntArray(1).also { glGenTextures(1, it, 0) }[0]
        glBindTexture(GL_TEXTURE_2D, curveTex)
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA16F, curves.length(), 2, 0, GL_RGBA, GL_FLOAT, buf)
        clampLinear(GL_TEXTURE_2D)
        val n = fm.getInt("lut_size")
        val lut = context.assets.open("films/$id.lut").readBytes()
        if (lutTex != 0) glDeleteTextures(1, intArrayOf(lutTex), 0)   // immutable storage: a new texture per film
        lutTex = IntArray(1).also { glGenTextures(1, it, 0) }[0]
        glBindTexture(GL_TEXTURE_3D, lutTex)
        glTexStorage3D(GL_TEXTURE_3D, 1, GL_RGBA8, n, n, n)
        glPixelStorei(GL_UNPACK_ALIGNMENT, 1)
        glTexSubImage3D(GL_TEXTURE_3D, 0, 0, 0, 0, n, n, n, GL_RGBA, GL_UNSIGNED_BYTE,
            ByteBuffer.allocateDirect(lut.size).put(lut).also { it.flip() })
        clampLinear(GL_TEXTURE_3D)
        film = id
    }

    private fun clampLinear(t: Int) {
        glTexParameteri(t, GL_TEXTURE_MIN_FILTER, GL_LINEAR); glTexParameteri(t, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        for (p in intArrayOf(GL_TEXTURE_WRAP_S, GL_TEXTURE_WRAP_T, GL_TEXTURE_WRAP_R)) glTexParameteri(t, p, GL_CLAMP_TO_EDGE)
    }

    private fun loc(n: String) = glGetUniformLocation(prog, n)

    private fun link(vs: String, fs: String): Int {
        fun sh(type: Int, src: String) = glCreateShader(type).also {
            glShaderSource(it, src); glCompileShader(it)
            val ok = IntArray(1); glGetShaderiv(it, GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { glGetShaderInfoLog(it) }
        }
        return glCreateProgram().also { glAttachShader(it, sh(GL_VERTEX_SHADER, vs)); glAttachShader(it, sh(GL_FRAGMENT_SHADER, fs)); glLinkProgram(it) }
    }

    companion object {
        const val K = 1.08f   // phone preview (linearised sRGB) -> scene-linear, median of 9 JPEG+RAW pairs
        private const val VS = """#version 300 es
in vec2 aPos; uniform mat4 uTex; uniform vec2 uFlip; out vec2 vUv;
void main() { vUv = (uTex * vec4(aPos * 0.5 + 0.5, 0.0, 1.0)).xy; gl_Position = vec4(aPos * uFlip, 0.0, 1.0); }"""
        private const val WW = 480; private const val WH = 640
        private const val FS_PLAIN = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
uniform samplerExternalOES uCam; in vec2 vUv; out vec4 o;
void main() { o = vec4(texture(uCam, vUv).rgb, 1.0); }"""
        private const val FS = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform samplerExternalOES uCam;
uniform highp sampler2D uCurves;
uniform highp sampler3D uPrint;
uniform mat3 uLayerM; uniform vec3 uLayerGain; uniform float uGain; uniform vec2 uLogE; uniform float uLutMax;
uniform vec2 uLogE0; uniform mat3 uCouplers;
in vec2 vUv; out vec4 o;
vec3 curve(vec3 logE, vec2 range, float row) {   // = finish.comp
    float n = float(textureSize(uCurves, 0).x);
    vec3 t = (clamp((logE - range.x) / (range.y - range.x), 0.0, 1.0) * (n - 1.0) + 0.5) / n;
    return vec3(texture(uCurves, vec2(t.r, row)).r, texture(uCurves, vec2(t.g, row)).g, texture(uCurves, vec2(t.b, row)).b);
}
void main() {
    vec3 c = texture(uCam, vUv).rgb;
    vec3 s = mix(c / 12.92, pow((c + 0.055) / 1.055, vec3(2.4)), step(0.04045, c)) * uGain;
    vec3 e = (uLayerM * s) * uLayerGain;
    vec3 logE = log(max(e, vec3(1e-9))) / 2.302585;
    vec3 d = curve(logE - uCouplers * curve(logE, uLogE, 0.25), uLogE0, 0.75);
    float ln = float(textureSize(uPrint, 0).x);
    o = vec4(texture(uPrint, (clamp(d / uLutMax, 0.0, 1.0) * (ln - 1.0) + 0.5) / ln).rgb, 1.0);
}"""
    }
}
