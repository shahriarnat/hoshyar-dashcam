package com.phanoos.hoshyardashcam.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.ceil

/** A part of the picture; 0..1 from the left and from the top. */
data class Area(val left: Float, val top: Float, val right: Float, val bottom: Float)

/**
 * Takes the pictures of a video decoder ([input]), writes lines of text on them and hands them to a
 * video encoder ([output] is its input surface). All calls must come from one thread.
 */
internal class FramePainter(output: Surface, private val width: Int, private val height: Int, private val hide: Area? = null) {
    private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private var context = EGL14.EGL_NO_CONTEXT
    private var window = EGL14.EGL_NO_SURFACE
    private val thread = HandlerThread("frames").apply { start() }
    private val lock = Object()
    private var frameReady = false

    private val videoTexture: Int
    private val textTexture: Int
    private val videoProgram: Int
    private val textProgram: Int
    private val hideProgram: Int
    private val frames: SurfaceTexture

    /** Where the decoder has to draw. */
    val input: Surface

    private val transform = FloatArray(16)
    private var text: List<String> = emptyList()
    private var textQuad: FloatBuffer? = null

    init {
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "EGL" }
        val wanted = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(display, wanted, 0, configs, 0, 1, count, 0) && count[0] > 0) { "EGL config" }
        context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        window = EGL14.eglCreateWindowSurface(display, configs[0], output, intArrayOf(EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(display, window, window, context)) { "EGL surface" }

        val ids = IntArray(2)
        GLES20.glGenTextures(2, ids, 0)
        videoTexture = ids[0]
        textTexture = ids[1]
        for ((target, id) in listOf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES to videoTexture, GLES20.GL_TEXTURE_2D to textTexture)) {
            GLES20.glBindTexture(target, id)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        }
        videoProgram = program("#extension GL_OES_EGL_image_external : require\n", "samplerExternalOES")
        textProgram = program("", "sampler2D")
        hideProgram = if (hide == null) 0 else program("#extension GL_OES_EGL_image_external : require\n", "samplerExternalOES", MOSAIC)
        frames = SurfaceTexture(videoTexture)
        frames.setOnFrameAvailableListener({
            synchronized(lock) { frameReady = true; lock.notifyAll() }
        }, Handler(thread.looper))
        input = Surface(frames)
    }

    /** Waits for the picture the decoder has just released, writes [lines] on it and sends it to the encoder. */
    fun paint(lines: List<String>, timeUs: Long) {
        synchronized(lock) {
            val end = System.nanoTime() + 5_000_000_000
            while (!frameReady) {
                val left = (end - System.nanoTime()) / 1_000_000
                if (left <= 0) throw IOException("no picture from the decoder")
                lock.wait(left)
            }
            frameReady = false
        }
        frames.updateTexImage()
        frames.getTransformMatrix(transform)

        GLES20.glViewport(0, 0, width, height)
        GLES20.glDisable(GLES20.GL_BLEND)
        draw(videoProgram, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, videoTexture, FULL, transform)
        hide?.let { a ->
            // Few and large squares, however small or large the part is: nothing can be read in there.
            val cell = maxOf((a.right - a.left) * width, (a.bottom - a.top) * height) / 8
            GLES20.glUseProgram(hideProgram)
            GLES20.glUniform2f(GLES20.glGetUniformLocation(hideProgram, "cell"), cell / width, cell / height)
            GLES20.glUniform2f(GLES20.glGetUniformLocation(hideProgram, "zero"), a.left, 1 - a.top)
            val l = a.left * 2 - 1
            val r = a.right * 2 - 1
            val t = 1 - a.top * 2
            val b = 1 - a.bottom * 2
            draw(
                hideProgram, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, videoTexture,
                buffer(l, b, a.left, 1 - a.bottom, r, b, a.right, 1 - a.bottom, l, t, a.left, 1 - a.top, r, t, a.right, 1 - a.top), transform,
            )
        }
        if (lines != text) {
            text = lines
            textQuad = upload(lines)
        }
        textQuad?.let {
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            draw(textProgram, GLES20.GL_TEXTURE_2D, textTexture, it, IDENTITY)
        }
        EGLExt.eglPresentationTimeANDROID(display, window, timeUs * 1000)
        if (!EGL14.eglSwapBuffers(display, window)) throw IOException("encoder surface")
    }

    /**
     * Draws the text into the texture. The result is the place on the picture: the middle of the top, as
     * cameras write their own text at the bottom and the player shows the speed at the top left.
     */
    private fun upload(lines: List<String>): FloatBuffer? {
        if (lines.isEmpty()) return null
        val size = minOf(width, height) * .042f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = size
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            fontFeatureSettings = "tnum" // digits of one width: the box does not twitch every second
        }
        val pad = size * .5f
        val lineHeight = size * 1.3f
        val w = ceil(lines.maxOf { paint.measureText(it) } + 2 * pad).toInt().coerceAtMost(width)
        val h = ceil(lines.size * lineHeight + pad).toInt().coerceAtMost(height)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(bmp).apply {
            drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), pad, pad, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(140, 0, 0, 0) })
            lines.forEachIndexed { i, line -> drawText(line, pad, pad * .5f + size + i * lineHeight, paint) }
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textTexture)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
        bmp.recycle()
        val margin = height * .03f
        val left = -w.toFloat() / width
        val top = 1 - margin / height * 2
        val right = -left
        val bottom = top - h * 2f / height
        // Bitmaps start at the top, OpenGL at the bottom: turn the text over.
        return buffer(left, bottom, 0f, 1f, right, bottom, 1f, 1f, left, top, 0f, 0f, right, top, 1f, 0f)
    }

    private fun draw(program: Int, target: Int, texture: Int, quad: FloatBuffer, matrix: FloatArray) {
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(target, texture)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "m"), 1, false, matrix, 0)
        val pos = GLES20.glGetAttribLocation(program, "pos")
        val uv = GLES20.glGetAttribLocation(program, "uv")
        quad.position(0)
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 16, quad)
        quad.position(2)
        GLES20.glVertexAttribPointer(uv, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(pos)
        GLES20.glEnableVertexAttribArray(uv)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        val error = GLES20.glGetError()
        if (error != GLES20.GL_NO_ERROR) throw IOException("OpenGL $error")
    }

    private fun program(header: String, sampler: String, mosaic: String? = null): Int {
        fun shader(type: Int, code: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, code)
            GLES20.glCompileShader(s)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "shader: " + GLES20.glGetShaderInfoLog(s) }
            return s
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, if (mosaic != null) "attribute vec4 pos; attribute vec4 uv; varying vec2 v; void main() { gl_Position = pos; v = uv.xy; }"
            else "uniform mat4 m; attribute vec4 pos; attribute vec4 uv; varying vec2 v; void main() { gl_Position = pos; v = (m * uv).xy; }"))
        GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, if (mosaic != null) header + PRECISION + "varying vec2 v; uniform $sampler t; " + mosaic else header + "precision mediump float; varying vec2 v; uniform $sampler t; void main() { gl_FragColor = texture2D(t, v); }"))
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "program: " + GLES20.glGetProgramInfoLog(p) }
        return p
    }

    fun release() {
        input.release()
        frames.release()
        thread.quitSafely()
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display, window)
        EGL14.eglDestroyContext(display, context)
        EGL14.eglReleaseThread()
    }

    private companion object {
        const val EGL_RECORDABLE_ANDROID = 0x3142

        const val PRECISION = "#ifdef GL_FRAGMENT_PRECISION_HIGH\nprecision highp float;\n#else\nprecision mediump float;\n#endif\n"

        /** Each square gets the average color of 6 x 6 points in it. */
        const val MOSAIC = "uniform mat4 m; uniform vec2 cell; uniform vec2 zero; void main() { " +
            "vec2 corner = zero + floor((v - zero) / cell) * cell; vec4 sum = vec4(0.0); " +
            "for (int i = 0; i < 6; i++) for (int j = 0; j < 6; j++) { " +
            "vec2 p = clamp(corner + (vec2(float(i), float(j)) + 0.5) / 6.0 * cell, 0.0, 1.0); " +
            "sum += texture2D(t, (m * vec4(p, 0.0, 1.0)).xy); } gl_FragColor = sum / 36.0; }"
        val IDENTITY = FloatArray(16) { if (it % 5 == 0) 1f else 0f }

        /** x, y, u, v of each corner */
        fun buffer(vararg v: Float): FloatBuffer =
            ByteBuffer.allocateDirect(v.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(v); position(0) }

        val FULL = buffer(-1f, -1f, 0f, 0f, 1f, -1f, 1f, 0f, -1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f)
    }
}
