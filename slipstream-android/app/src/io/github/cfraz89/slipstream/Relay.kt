package io.github.cfraz89.slipstream

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CancellationException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeoutException

/**
 * GL copy from the display into the encoder: places the picture in the view rectangle of the
 * panel, draws the bars and cues, and redraws a still screen so the encoder keeps producing frames.
 */
class Relay(
    private val output: Surface,
    private val width: Int,
    private val height: Int,
    /** Where the display's picture goes. */
    private val display: Rect,
    /** The bars, updated through [overlay] by index. */
    private val overlays: List<Overlay>,
    fps: Int,
    private val idleRedrawMs: Long = 500L,
    private val stats: StreamStats? = null,
    /** An owner capable of disconnecting the consumer can defer cleanup after a stalled GL request. */
    private val requestTimeoutMs: Long? = null,
    /** Producer generation/readiness; may run on the decoder or relay thread, no GL or surface locks. */
    private val onContent: (Long, Boolean) -> Unit = { _, _ -> },
    /** For each frame the display draws. On the relay's thread. */
    private val onFrame: () -> Unit = {},
) {
    /** [image] is drawn at [rect], the same size. */
    class Overlay(val rect: Rect, val image: Bitmap)

    private val timestamps = RelayTimestamps(fps)
    private val viewX = display.left
    private val viewY = display.top
    private val viewWidth = display.width()
    private val viewHeight = display.height()
    /** The display with the bars. */
    private val screen = Rect(display).apply { overlays.forEach { union(it.rect) } }
    private val overlayTextures = IntArray(overlays.size)

    private companion object {
        const val VERTEX = """
attribute vec2 pos;
uniform mat4 tex;
varying vec2 uv;
void main() {
  uv = (tex * vec4(pos * 0.5 + 0.5, 0.0, 1.0)).xy;
  gl_Position = vec4(pos, 0.0, 1.0);
}
"""
        const val FRAGMENT = """
#extension GL_OES_EGL_image_external : require
precision mediump float;
uniform samplerExternalOES frame;
varying vec2 uv;
void main() { gl_FragColor = texture2D(frame, uv); }
"""
        val QUAD = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        /** Flips y: Bitmap rows run top down. */
        const val BAR_VERTEX = """
attribute vec2 pos;
varying vec2 uv;
void main() {
  uv = vec2(pos.x * 0.5 + 0.5, 0.5 - pos.y * 0.5);
  gl_Position = vec4(pos, 0.0, 1.0);
}
"""
        const val BAR_FRAGMENT = """
precision mediump float;
uniform sampler2D bar;
varying vec2 uv;
void main() { gl_FragColor = texture2D(bar, uv); }
"""
        /** The bitmap uploads premultiplied, so alpha scales every channel. */
        const val CUE_FRAGMENT = """
precision mediump float;
uniform sampler2D cue;
uniform float alpha;
varying vec2 uv;
void main() { gl_FragColor = texture2D(cue, uv) * alpha; }
"""
        const val CUE_MS = 450L
        const val CUE_FRAME_MS = 33L

        fun link(vertex: String, fragment: String): Int {
            val program = GLES20.glCreateProgram()
            GLES20.glAttachShader(program, compile(GLES20.GL_VERTEX_SHADER, vertex))
            GLES20.glAttachShader(program, compile(GLES20.GL_FRAGMENT_SHADER, fragment))
            GLES20.glLinkProgram(program)
            return program
        }

        fun compile(type: Int, source: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            return shader
        }

        fun linearTexture(target: Int) {
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        }
    }

    private val thread = HandlerThread("slipstream-relay").apply { isDaemon = true }
    private lateinit var handler: Handler
    @Volatile private var stopped = false
    private var cleanupPosted = false
    /** Stop cancels pending callers even if the GL thread is blocked in a swap. */
    private val requests = mutableSetOf<FutureTask<*>>()
    private lateinit var eglDisplay: EGLDisplay
    private lateinit var eglContext: EGLContext
    private lateinit var eglSurface: EGLSurface
    private var texture: SurfaceTexture? = null
    private var input: Surface? = null
    private var frameTexture = 0
    private var program = 0
    /** GL reads the vertices from here at every draw, so it must outlive setUp. */
    private lateinit var quad: FloatBuffer
    private val matrix = FloatArray(16)
    /** The middle of the frame that's drawn, in texture coordinates; see [crop]. */
    private val crop = FloatArray(16).also { android.opengl.Matrix.setIdentityM(it, 0) }
    private val drawn = FloatArray(16)
    private var haveFrame = false
    private val content = RelayContent(onContent)
    private var lastDrawMs = 0L
    private var pendingScreen: ((Bitmap) -> Unit)? = null
    private var barProgram = 0
    private var cueProgram = 0
    private var cueTexture = 0
    private var cueWidth = 0
    private var cueHeight = 0
    private var cueMs = CUE_MS
    /** 0 for none. */
    private var cueStartMs = 0L

    /** Returns the display's surface. */
    fun start(): Surface {
        val task = synchronized(this) {
            check(!stopped)
            thread.start()
            handler = Handler(thread.looper)
            enqueue {
                setUp()
                if (!stopped) handler.postDelayed(idleRedraw, idleRedrawMs)
                checkNotNull(input)
            }
        }
        return try {
            awaitRequest(task)
        } catch (e: TimeoutException) {
            quiesce()
            throw IllegalStateException("Relay setup timed out", e)
        } catch (e: RuntimeException) {
            // The bounded owner coordinates consumer shutdown if GL still uses its Surface.
            if (requestTimeoutMs != null) quiesce() else stop()
            throw e
        }
    }

    /** Called under the lifecycle monitor, which must never be held while waiting for GL. */
    private fun <T> enqueue(action: () -> T): FutureTask<T> {
        val task = FutureTask(action)
        check(handler.post(task)) { "Relay thread is closed" }
        requests += task
        return task
    }

    private fun <T> awaitRequest(task: FutureTask<T>): T = try {
        awaitRelayRequest(task, requestTimeoutMs)
    } finally {
        synchronized(this) { requests -= task }
    }

    private fun setUp() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY && EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            "Cannot initialize relay EGL display"
        }
        val attribs = intArrayOf(
            // Alpha for an RGBA ImageReader, which throws on RGBX buffers.
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, 1, count, 0) && count[0] > 0) {
            "No relay EGL config"
        }
        eglContext = EGL14.eglCreateContext(
            eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0,
        )
        eglSurface = EGL14.eglCreateWindowSurface(
            eglDisplay, configs[0], output, intArrayOf(EGL14.EGL_NONE), 0,
        )
        check(eglContext != EGL14.EGL_NO_CONTEXT && eglSurface != EGL14.EGL_NO_SURFACE &&
            EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) { "Cannot create relay EGL window" }

        program = link(VERTEX, FRAGMENT)
        replaceInput()

        quad = ByteBuffer.allocateDirect(QUAD.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().put(QUAD)
        quad.position(0)
        attachQuad(program)

        if (overlays.isNotEmpty()) {
            // Texture unit 1, rebound per overlay; the frame has unit 0.
            barProgram = link(BAR_VERTEX, BAR_FRAGMENT)
            GLES20.glGenTextures(overlays.size, overlayTextures, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            overlays.forEachIndexed { i, overlay ->
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTextures[i])
                linearTexture(GLES20.GL_TEXTURE_2D)
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, overlay.image, 0)
            }
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glUseProgram(barProgram)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(barProgram, "bar"), 1)
            attachQuad(barProgram)
        }

        // Texture unit 2.
        cueProgram = link(BAR_VERTEX, CUE_FRAGMENT)
        val cueTextures = IntArray(1)
        GLES20.glGenTextures(1, cueTextures, 0)
        cueTexture = cueTextures[0]
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, cueTexture)
        linearTexture(GLES20.GL_TEXTURE_2D)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glUseProgram(cueProgram)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(cueProgram, "cue"), 2)
        attachQuad(cueProgram)
        GLES20.glUseProgram(program)
    }

    /** A released producer, like a decoder, may still hold the old surface and block a new one. */
    fun newInputSurface(): Surface? = newInput(false)?.surface

    /** The returned lease retires readiness even when the decoder leaves its last picture displayed. */
    fun newInput(aaContent: Boolean): RelayInput? {
        val task = synchronized(this) {
            if (stopped) return null
            enqueue {
                if (stopped) null else {
                    val producer = replaceInput(aaContent)
                    if (stopped) null else input?.let { surface ->
                        RelayInput(surface) { content.retire(producer) }
                    }
                }
            }
        }
        return try {
            awaitRequest(task).takeUnless { stopped }
        } catch (ignored: CancellationException) {
            null
        } catch (ignored: TimeoutException) {
            Log.w("slipstream", "Relay input request timed out")
            quiesce()
            null
        }
    }

    private fun replaceInput(aaContent: Boolean = false): Long {
        // Separate each producer, even on a decoder retry. Never let a Canvas
        // notice or the previous decoder's pending buffers mark AA content ready.
        val producer = content.replace(aaContent)
        texture?.let { old ->
            old.release()
            texture = null
            input?.release()
            input = null
            GLES20.glDeleteTextures(1, intArrayOf(frameTexture), 0)
            haveFrame = false
        }
        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        frameTexture = tex[0]
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, frameTexture)
        linearTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
        val surfaceTexture = SurfaceTexture(frameTexture)
        texture = surfaceTexture
        surfaceTexture.setDefaultBufferSize(viewWidth, viewHeight)
        surfaceTexture.setOnFrameAvailableListener({ if (texture === it) draw() }, handler)
        input = Surface(surfaceTexture)
        return producer
    }

    private fun attachQuad(program: Int) {
        val pos = GLES20.glGetAttribLocation(program, "pos")
        GLES20.glEnableVertexAttribArray(pos)
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, quad)
    }

    /** Same size as the original. */
    fun overlay(index: Int, image: Bitmap) {
        handler.post {
            if (stopped || texture == null || index !in overlays.indices) return@post
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTextures[index])
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, image, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            render()
        }
    }

    /** Fades out over [ms]. */
    fun cue(badge: Bitmap, ms: Long = CUE_MS) {
        handler.post {
            if (stopped || texture == null) return@post
            GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, cueTexture)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, badge, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            cueWidth = badge.width
            cueHeight = badge.height
            cueMs = ms
            val showing = cueStartMs != 0L
            cueStartMs = SystemClock.uptimeMillis()
            if (!showing) handler.post(cueFrame)
        }
    }

    /** Drives the fade on a still screen. */
    private val cueFrame = object : Runnable {
        override fun run() {
            if (stopped || texture == null || cueStartMs == 0L) return
            render()
            if (cueStartMs != 0L) handler.postDelayed(this, CUE_FRAME_MS)
        }
    }

    private fun draw() {
        if (stopped) return
        val t = texture ?: return
        val acquiredAt = if (stats != null) System.nanoTime() else 0L
        t.updateTexImage()
        t.getTransformMatrix(matrix)
        stats?.stages?.acquired(System.nanoTime() - acquiredAt)
        haveFrame = true
        onFrame()
        render()
    }

    /** The relay is the sole source of still-screen frames. */
    private val idleRedraw = object : Runnable {
        override fun run() {
            if (stopped || texture == null) return
            // Even before the first frame: black lets the session start.
            val remaining = idleRedrawMs - (SystemClock.uptimeMillis() - lastDrawMs)
            if (remaining <= 0L) render()
            handler.postDelayed(this, if (remaining > 0L) remaining else idleRedrawMs)
        }
    }

    /** Supplies a fresh frame for a sync request even while the display is still. */
    fun redraw() {
        if (stopped || !::handler.isInitialized) return
        handler.post { if (!stopped && texture != null) render() }
    }

    /** Draws only the centre fraction of each frame, for letterboxed sources. 1, 1 for all. */
    fun crop(width: Float, height: Float) {
        handler.post {
            if (stopped) return@post
            android.opengl.Matrix.setIdentityM(crop, 0)
            android.opengl.Matrix.translateM(crop, 0, (1 - width) / 2, (1 - height) / 2, 0f)
            android.opengl.Matrix.scaleM(crop, 0, width, height, 1f)
        }
    }

    /** The next frame with the bar, before any cue, scaled by [scale]. */
    fun captureScreen(scale: Float, sink: (Bitmap) -> Unit) {
        handler.post {
            if (stopped || texture == null || !haveFrame) return@post
            pendingScreen = sink
            screenScale = scale
            render()
        }
    }

    private var screenScale = 1f

    /** Flipped: GL rows run bottom to top. */
    private fun readView(scale: Float, area: Rect): Bitmap {
        val w = area.width()
        val h = area.height()
        val pixels = ByteBuffer.allocateDirect(w * h * 4)
        GLES20.glReadPixels(area.left, height - area.bottom, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
        val raw = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        raw.copyPixelsFromBuffer(pixels)
        val flip = Matrix().apply { setScale(scale, -scale) }
        val upright = Bitmap.createBitmap(raw, 0, 0, w, h, flip, true)
        raw.recycle()
        return upright
    }

    private fun render() {
        if (stopped) return
        val renderAt = if (stats != null) System.nanoTime() else 0L
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        if (haveFrame) {
            // GL's origin is bottom left.
            GLES20.glViewport(viewX, height - viewY - viewHeight, viewWidth, viewHeight)
            android.opengl.Matrix.multiplyMM(drawn, 0, matrix, 0, crop, 0)
            GLES20.glUniformMatrix4fv(
                GLES20.glGetUniformLocation(program, "tex"), 1, false, drawn, 0,
            )
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }
        if (overlays.isNotEmpty()) {
            overlays.forEachIndexed { i, overlay ->
                val r = overlay.rect
                GLES20.glViewport(r.left, height - r.bottom, r.width(), r.height())
                GLES20.glUseProgram(barProgram)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTextures[i])
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            }
            GLES20.glUseProgram(program)
            GLES20.glViewport(viewX, height - viewY - viewHeight, viewWidth, viewHeight)
        }
        pendingScreen?.let {
            it(readView(screenScale, screen))
            pendingScreen = null
        }
        if (cueStartMs != 0L) {
            val elapsed = SystemClock.uptimeMillis() - cueStartMs
            if (elapsed >= cueMs) {
                cueStartMs = 0
            } else {
                val x = viewX + (viewWidth - cueWidth) / 2
                val top = viewY + viewHeight * 3 / 4 - cueHeight / 2
                GLES20.glViewport(x, height - top - cueHeight, cueWidth, cueHeight)
                GLES20.glEnable(GLES20.GL_BLEND)
                GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
                GLES20.glUseProgram(cueProgram)
                GLES20.glUniform1f(
                    GLES20.glGetUniformLocation(cueProgram, "alpha"),
                    1f - elapsed.toFloat() / cueMs,
                )
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GLES20.glUseProgram(program)
                GLES20.glDisable(GLES20.GL_BLEND)
                GLES20.glViewport(viewX, height - viewY - viewHeight, viewWidth, viewHeight)
            }
        }
        if (stopped) return
        // Every producer shares the same monotonic presentation clock at submission.
        val ptsNs = timestamps.next(System.nanoTime())
        val presentationOk = EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsNs)
        val submitAt = if (stats != null) System.nanoTime() else 0L
        stats?.stages?.submitting(ptsNs / 1_000L, submitAt, submitAt - renderAt, presentationOk)
        val swapAt = if (stats != null) System.nanoTime() else 0L
        val swapped = EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        stats?.stages?.swapped(ptsNs / 1_000L, System.nanoTime() - swapAt, swapped)
        lastDrawMs = SystemClock.uptimeMillis()
        content.submitted(haveFrame, swapped && !stopped)
    }

    /** No new swaps or input requests; the GL context still belongs to the relay thread. */
    @Synchronized
    internal fun quiesce() {
        if (stopped) return
        stopped = true
        requests.forEach { it.cancel(false) }
    }

    @Synchronized
    private fun requestCleanup() {
        quiesce()
        if (cleanupPosted || !::handler.isInitialized || !thread.isAlive) return
        cleanupPosted = true
        if (!handler.post {
                try {
                    handler.removeCallbacks(idleRedraw)
                    handler.removeCallbacks(cueFrame)
                    texture?.release()
                    texture = null
                    input?.release()
                    input = null
                    pendingScreen = null
                    if (::eglDisplay.isInitialized && eglDisplay != EGL14.EGL_NO_DISPLAY) {
                        EGL14.eglMakeCurrent(
                            eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT,
                        )
                        if (::eglSurface.isInitialized && eglSurface != EGL14.EGL_NO_SURFACE) {
                            EGL14.eglDestroySurface(eglDisplay, eglSurface)
                        }
                        if (::eglContext.isInitialized && eglContext != EGL14.EGL_NO_CONTEXT) {
                            EGL14.eglDestroyContext(eglDisplay, eglContext)
                        }
                        EGL14.eglTerminate(eglDisplay)
                    }
                } catch (e: RuntimeException) {
                    Log.w("slipstream", "Relay cleanup failed", e)
                } finally {
                    thread.quitSafely()
                }
            }) thread.quitSafely()
    }

    /** True only when the GL thread can no longer use the caller's Surface. */
    internal fun awaitStopped(timeoutMs: Long?): Boolean {
        requestCleanup()
        return awaitThreadExit(thread, timeoutMs)
    }

    fun stop() {
        awaitStopped(null)
    }
}

/** A producer's surface and its identity-scoped readiness retirement; Relay owns the Surface itself. */
class RelayInput internal constructor(val surface: Surface, private val onRetire: () -> Unit) {
    fun retire() = onRetire()
}
