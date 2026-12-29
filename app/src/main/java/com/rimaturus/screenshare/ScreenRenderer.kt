package com.rimaturus.screenshare

import android.graphics.Point
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLExt
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch

/**
 * Copia lo schermo catturato sull'encoder 16:9, intero oppure ingrandito sul video: in orizzontale togliendo le bande
 * nere ai lati ([AutoFill]), in verticale ritagliando il riquadro del video ([VideoFinder]).
 * A schermo fermo ridisegna l'ultima immagine, così la TV la riceve sempre (anche dopo una riconnessione).
 */
class ScreenRenderer(private val output: Surface) {
    private val thread = HandlerThread("ScreenRenderer").apply { start() }
    private val handler = Handler(thread.looper)
    private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private var context = EGL14.EGL_NO_CONTEXT
    private var config: android.opengl.EGLConfig? = null
    private var window = EGL14.EGL_NO_SURFACE
    private lateinit var texture: SurfaceTexture
    lateinit var input: Surface
        private set

    private var program = 0
    private var probeFbo = 0
    private val probe = ByteBuffer.allocateDirect(TALL_COLS * TALL_ROWS * 4).order(ByteOrder.nativeOrder())
    private var nextProbe = 0L
    private val matrix = FloatArray(16)
    @Volatile private var aspect = 1f
    private val auto = AutoFill()
    private var finder: VideoFinder? = null

    /** Parte dello schermo da mostrare: x, y (dal basso), larghezza, altezza, da 0 a 1. */
    @Volatile var crop = FULL
        private set
    @Volatile var fill = false
        private set

    /** Miniatura RGBA più recente, per i test. */
    @Volatile var lastProbe = ByteArray(0)
        private set

    private var preview = EGL14.EGL_NO_SURFACE
    private var previewSize = Point(1, 1)

    init { onRenderThread { setUp() } }

    private fun onRenderThread(block: () -> Unit) {
        val done = CountDownLatch(1)
        if (handler.post { try { block() } finally { done.countDown() } }) done.await()
    }

    /** Copia sul telefono di quello che vede la TV, senza ingrandimento; null per toglierla (attende che sia libera). */
    fun setPreview(surface: Surface?, width: Int = 1, height: Int = 1) = onRenderThread {
        if (preview != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, preview)
        preview = surface?.let { EGL14.eglCreateWindowSurface(display, config, it, intArrayOf(EGL14.EGL_NONE), 0) } ?: EGL14.EGL_NO_SURFACE
        previewSize = Point(width, height)
        if (surface != null) draw(System.nanoTime())
    }

    /** Manda subito un'immagine (nera) anche se non è ancora arrivato niente da mostrare. */
    fun kick() { handler.post(redraw) }

    /** Da chiamare all'inizio e a ogni rotazione. Si cattura a piena risoluzione, così un video ingrandito resta nitido. */
    fun resize(size: Point) {
        aspect = size.x / size.y.toFloat()
        // subito, non sul thread di disegno: Android la legge quando si ridimensiona il display virtuale
        texture.setDefaultBufferSize(size.x, size.y)
        handler.post { finder = null; crop = FULL; nextProbe = 0 }
    }

    fun stop() {
        handler.post {
            handler.removeCallbacks(redraw)
            texture.setOnFrameAvailableListener(null)
            input.release()
            texture.release()
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (preview != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, preview)
            EGL14.eglDestroySurface(display, window)
            EGL14.eglDestroyContext(display, context)
        }
        thread.quitSafely()
        thread.join(1000)
    }

    private fun setUp() {
        EGL14.eglInitialize(display, IntArray(1), 0, IntArray(1), 0)
        val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
        EGL14.eglChooseConfig(
            display,
            intArrayOf(
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGLExt.EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE,
            ),
            0, configs, 0, 1, IntArray(1), 0,
        )
        config = configs[0]
        context = EGL14.eglCreateContext(
            display, configs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0,
        )
        window = EGL14.eglCreateWindowSurface(display, configs[0], output, intArrayOf(EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(display, window, window, context)) { "EGL ${EGL14.eglGetError()}" }

        program = GLES20.glCreateProgram()
        for ((type, source) in listOf(GLES20.GL_VERTEX_SHADER to VERTEX, GLES20.GL_FRAGMENT_SHADER to FRAGMENT)) {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            GLES20.glAttachShader(program, shader)
        }
        GLES20.glLinkProgram(program)
        GLES20.glUseProgram(program)
        val corners = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()
            .put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)).apply { position(0) }
        // copiati nella memoria della GPU: OpenGL non tiene vivo un buffer Java, il GC lo libererebbe
        val buffer = IntArray(1)
        GLES20.glGenBuffers(1, buffer, 0)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, buffer[0])
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, 32, corners, GLES20.GL_STATIC_DRAW)
        val pos = GLES20.glGetAttribLocation(program, "pos")
        GLES20.glEnableVertexAttribArray(pos)
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, 0)

        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, TALL_COLS, TALL_ROWS, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null,
        )
        val fbo = IntArray(1)
        GLES20.glGenFramebuffers(1, fbo, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0])
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, ids[0], 0,
        )
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        probeFbo = fbo[0]

        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, ids[0])
        for (filter in intArrayOf(GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_TEXTURE_MAG_FILTER))
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, filter, GLES20.GL_LINEAR)
        for (wrap in intArrayOf(GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_TEXTURE_WRAP_T))
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, wrap, GLES20.GL_CLAMP_TO_EDGE)
        texture = SurfaceTexture(ids[0]).apply { setOnFrameAvailableListener({ it.updateTexImage(); draw(it.timestamp) }, handler) }
        input = Surface(texture)
    }

    private val redraw = Runnable { draw(System.nanoTime()) }

    private fun draw(time: Long) {
        handler.removeCallbacks(redraw)
        handler.postDelayed(redraw, 250)
        texture.getTransformMatrix(matrix)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "tex"), 1, false, matrix, 0)

        val now = System.nanoTime()
        if (now >= nextProbe) {
            nextProbe = now + 250_000_000
            crop = if (aspect < TV_ASPECT) findVideo() else trimSides()
        }

        val shown = if (Cast.autoFill.value) crop else FULL
        show(shown, TV_WIDTH, TV_HEIGHT)
        EGLExt.eglPresentationTimeANDROID(display, window, time)
        EGL14.eglSwapBuffers(display, window)

        if (preview == EGL14.EGL_NO_SURFACE || !EGL14.eglMakeCurrent(display, preview, preview, context)) return
        EGL14.eglSwapInterval(display, 0) // l'anteprima non deve rallentare la TV
        show(FULL, previewSize.x, previewSize.y)
        EGL14.eglSwapBuffers(display, preview)
        EGL14.eglMakeCurrent(display, window, window, context)
    }

    /** Disegna la parte [shown] dello schermo, intera e centrata, su un'immagine di [width]x[height]. */
    private fun show(shown: FloatArray, width: Int, height: Int) {
        val ratio = aspect * shown[2] / shown[3] / (width / height.toFloat())
        val scaleX = minOf(1f, ratio)
        val scaleY = minOf(1f, 1 / ratio)
        // media 2x2 quando si rimpicciolisce, per non far sfarfallare i testi
        val stepX = shown[2] / (width * scaleX) / 4
        val stepY = shown[3] / (height * scaleY) / 4
        quad(width, height, scaleX, scaleY, shown, stepX, stepY)
    }

    private fun trimSides(): FloatArray {
        fill = auto.update(sample(COLS, ROWS), COLS, ROWS, aspect, TV_ASPECT)
        val width = TV_ASPECT / aspect
        return if (fill) floatArrayOf((1 - width) / 2, 0f, width, 1f) else FULL
    }

    private fun findVideo(): FloatArray {
        val finder = finder ?: VideoFinder(TALL_COLS, TALL_ROWS, aspect).also { finder = it }
        val had = finder.region
        val r = finder.update(sample(TALL_COLS, TALL_ROWS))
        if (r != had) Cast.log("video nello schermo verticale: ${r ?: "nessuno"}")
        if (r == null) return FULL
        // un punto in meno per lato: niente filo di sfondo attorno al video
        val side = if (r.left > 0) 1 else 0
        return floatArrayOf(
            (r.left + side) / TALL_COLS.toFloat(), (r.top + 1) / TALL_ROWS.toFloat(),
            (r.right - r.left - 2 * side) / TALL_COLS.toFloat(), (r.bottom - r.top - 2) / TALL_ROWS.toFloat(),
        )
    }

    private fun sample(cols: Int, rows: Int): ByteArray {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, probeFbo)
        quad(cols, rows, 1f, 1f, FULL, 0f, 0f)
        probe.position(0)
        GLES20.glReadPixels(0, 0, cols, rows, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, probe)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        return ByteArray(cols * rows * 4).also { probe.position(0); probe.get(it); lastProbe = it }
    }

    private fun quad(width: Int, height: Int, scaleX: Float, scaleY: Float, part: FloatArray, stepX: Float, stepY: Float) {
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(program, "scale"), scaleX, scaleY)
        GLES20.glUniform4fv(GLES20.glGetUniformLocation(program, "part"), 1, part, 0)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(program, "tap"), stepX, stepY)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private companion object {
        const val COLS = 64
        const val ROWS = 36
        const val TALL_COLS = 180
        const val TALL_ROWS = 780
        val FULL = floatArrayOf(0f, 0f, 1f, 1f)
        const val TV_ASPECT = TV_WIDTH / TV_HEIGHT.toFloat()
        const val VERTEX = """
            attribute vec2 pos;
            uniform vec2 scale;
            uniform vec4 part;
            varying vec2 uv;
            void main() {
                gl_Position = vec4(pos * scale, 0.0, 1.0);
                uv = part.xy + (pos * 0.5 + 0.5) * part.zw;
            }"""
        const val FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            uniform samplerExternalOES image;
            uniform mat4 tex;
            uniform vec2 tap;
            varying vec2 uv;
            vec4 at(vec2 p) { return texture2D(image, (tex * vec4(p, 0.0, 1.0)).xy); }
            void main() {
                gl_FragColor = 0.25 * (at(uv + tap) + at(uv - tap)
                    + at(uv + vec2(tap.x, -tap.y)) + at(uv + vec2(-tap.x, tap.y)));
            }"""
    }
}
