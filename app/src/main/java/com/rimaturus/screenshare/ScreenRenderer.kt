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
 * Copia lo schermo catturato sull'encoder 16:9, intero oppure ingrandito quando un video ha bande nere ai lati.
 * A schermo fermo ridisegna l'ultima immagine, così la TV la riceve sempre (anche dopo una riconnessione).
 */
class ScreenRenderer(private val output: Surface) {
    private val thread = HandlerThread("ScreenRenderer").apply { start() }
    private val handler = Handler(thread.looper)
    private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private var context = EGL14.EGL_NO_CONTEXT
    private var window = EGL14.EGL_NO_SURFACE
    private lateinit var texture: SurfaceTexture
    lateinit var input: Surface
        private set

    private var program = 0
    private var probeFbo = 0
    private val probe = ByteBuffer.allocateDirect(COLS * ROWS * 4).order(ByteOrder.nativeOrder())
    private var nextProbe = 0L
    private val matrix = FloatArray(16)
    @Volatile private var aspect = 1f
    private val auto = AutoFill()
    @Volatile var fill = false
        private set

    /** Miniatura RGBA più recente, per i test. */
    @Volatile var lastProbe = ByteArray(0)
        private set

    init {
        val ready = CountDownLatch(1)
        handler.post { setUp(); ready.countDown() }
        ready.await()
    }

    /** Dimensione di cattura con altezza pari a quella della TV: in 16:9 i pixel sono 1:1. Da chiamare a ogni rotazione. */
    fun resize(screen: Point): Point {
        val size = Point((TV_HEIGHT * screen.x / screen.y) and 1.inv(), TV_HEIGHT)
        aspect = size.x / size.y.toFloat()
        // subito, non sul thread di disegno: Android la legge quando si ridimensiona il display virtuale
        texture.setDefaultBufferSize(size.x, size.y)
        return size
    }

    fun stop() {
        handler.post {
            handler.removeCallbacks(redraw)
            texture.setOnFrameAvailableListener(null)
            input.release()
            texture.release()
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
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
        val quad = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()
            .put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)).apply { position(0) }
        val pos = GLES20.glGetAttribLocation(program, "pos")
        GLES20.glEnableVertexAttribArray(pos)
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, quad)

        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, COLS, ROWS, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null,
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
            nextProbe = now + 500_000_000
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, probeFbo)
            quad(COLS, ROWS, 1f, 1f)
            probe.position(0)
            GLES20.glReadPixels(0, 0, COLS, ROWS, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, probe)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            lastProbe = ByteArray(probe.capacity()).also { probe.position(0); probe.get(it) }
            fill = auto.update(lastProbe, COLS, ROWS, aspect, TV_ASPECT)
        }

        val ratio = aspect / TV_ASPECT
        val scale = if (fill && Cast.autoFill.value) maxOf(ratio, 1f) else minOf(1f, ratio)
        quad(TV_WIDTH, TV_HEIGHT, scale, scale / ratio)
        EGLExt.eglPresentationTimeANDROID(display, window, time)
        EGL14.eglSwapBuffers(display, window)
    }

    private fun quad(width: Int, height: Int, scaleX: Float, scaleY: Float) {
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(program, "scale"), scaleX, scaleY)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private companion object {
        const val COLS = 64
        const val ROWS = 36
        const val TV_ASPECT = TV_WIDTH / TV_HEIGHT.toFloat()
        const val VERTEX = """
            attribute vec2 pos;
            uniform vec2 scale;
            uniform mat4 tex;
            varying vec2 uv;
            void main() {
                gl_Position = vec4(pos * scale, 0.0, 1.0);
                uv = (tex * vec4(pos * 0.5 + 0.5, 0.0, 1.0)).xy;
            }"""
        const val FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES image;
            varying vec2 uv;
            void main() { gl_FragColor = texture2D(image, uv); }"""
    }
}
