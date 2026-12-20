package org.isabet.app.camera

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import android.media.Image
import android.media.ImageReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch

/**
 * Reads camera frames through the GPU: the camera writes into a SurfaceTexture
 * (a preview-type surface, the only kind a constrained high-speed session takes),
 * each frame is drawn upright (turned by [rotation], never mirrored) and scaled
 * into an RGBA framebuffer, then read back into a pooled [CameraFrame].
 *
 * Readback: [pbo] false -> glReadPixels straight into the pool buffer (the GL
 * thread waits for the GPU); true -> into one of two pixel buffer objects, and
 * the frame before is mapped and copied out (no wait, one frame later).
 *
 * Runs on its own GL thread; [onFrame] is called there.
 */
class GlFrameReader(
    private val streamW: Int,
    private val streamH: Int,
    private val rotation: Int,
    val outW: Int,
    val outH: Int,
    private val pbo: Boolean,
    poolSize: Int,
    private val onFrame: (CameraFrame) -> Unit,
    private val onDrop: (Long) -> Unit,
    /**
     * False: the camera writes into our SurfaceTexture. True: frames come as
     * [android.media.Image]s from an ImageReader ([onImageAvailable], on [handler]),
     * whose HardwareBuffers are bound to the texture through an EGLImage.
     */
    private val images: Boolean = false,
) {
    private val thread = HandlerThread("gl-reader").also { it.start() }
    /** The GL thread; ImageReader listeners for [images] mode run here. */
    val handler = Handler(thread.looper)
    private var importer: HwBufferImporter? = null
    private val pool = FramePool(outW, outH, poolSize)
    private lateinit var display: EGLDisplay
    private lateinit var context: EGLContext
    private lateinit var eglSurface: EGLSurface
    private lateinit var texture: SurfaceTexture
    private lateinit var surface: Surface
    private var program = 0
    private var oesTex = 0
    private var fbo = 0
    private var fboTex = 0
    private val pbos = IntArray(2)
    private var pboPending: Pending? = null
    private var aPos = 0
    private var aTex = 0
    private var uMatrix = 0
    private val texMatrix = FloatArray(16)
    private var seq = 0L
    @Volatile private var stopped = false

    /** Frames the camera signalled, and frames whose timestamp did not move (already latched). */
    @Volatile var signalled = 0L
        private set
    @Volatile var repeats = 0L
        private set
    private var lastTs = -1L

    private class Pending(val tNs: Long, val startNs: Long, val readMs: Double, val index: Int, val image: Image?)

    /** Sets up EGL (and the SurfaceTexture); returns the surface for the camera, null in [images] mode. */
    fun start(): Surface? {
        val ready = CountDownLatch(1)
        handler.post {
            setup()
            ready.countDown()
        }
        ready.await()
        return if (images) null else surface
    }

    private fun setup() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2)
        check(EGL14.eglInitialize(display, v, 0, v, 1)) { "eglInitialize" }
        val attrs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        check(EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, n, 0) && n[0] > 0) { "eglChooseConfig" }
        context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        eglSurface = EGL14.eglCreatePbufferSurface(display, configs[0], intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) { "eglMakeCurrent" }

        program = linkProgram(VERTEX, FRAGMENT)
        aPos = GLES30.glGetAttribLocation(program, "aPos")
        aTex = GLES30.glGetAttribLocation(program, "aTex")
        uMatrix = GLES30.glGetUniformLocation(program, "uTexMatrix")

        val t = IntArray(1)
        GLES30.glGenTextures(1, t, 0)
        oesTex = t[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        GLES30.glGenTextures(1, t, 0)
        fboTex = t[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, fboTex)
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGBA8, outW, outH)
        GLES30.glGenFramebuffers(1, t, 0)
        fbo = t[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, fboTex, 0)
        check(GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE) { "framebuffer" }

        if (pbo) {
            GLES30.glGenBuffers(2, pbos, 0)
            for (b in pbos) {
                GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, b)
                GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, outW * outH * 4, null, GLES30.GL_STREAM_READ)
            }
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        }
        GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 4)

        if (images) {
            importer = HwBufferImporter()
            // An EGLImage texture's t = 0 is the buffer's first (top) row; the quad's
            // texture coordinates assume SurfaceTexture's bottom-up convention.
            android.opengl.Matrix.setIdentityM(texMatrix, 0)
            texMatrix[5] = -1f
            texMatrix[13] = 1f
            return
        }
        texture = SurfaceTexture(oesTex)
        texture.setDefaultBufferSize(streamW, streamH)
        texture.setOnFrameAvailableListener({ onAvailable() }, handler)
        surface = Surface(texture)
    }

    private fun onAvailable() {
        if (stopped) return
        signalled++
        val t0 = SystemClock.elapsedRealtimeNanos()
        texture.updateTexImage()
        val ts = texture.timestamp
        if (ts == lastTs) {
            repeats++
            return
        }
        lastTs = ts
        texture.getTransformMatrix(texMatrix)
        render(ts, t0, null)
    }

    /**
     * ImageReader listener for [images] mode (set it with [handler]). A high-speed
     * camera delivers its frames in batches (4 at once at 120 fps) and the reader
     * merges the callbacks, so every waiting image is taken, oldest first.
     */
    fun onImageAvailable(reader: ImageReader) {
        while (!stopped) {
            val img = try {
                reader.acquireNextImage()
            } catch (e: IllegalStateException) {
                null // all images held: the camera waits; it shows as a gap
            } ?: return
            renderImage(img)
        }
    }

    /** Hands one acquired image to the GL thread (from any thread). */
    fun submitImage(img: Image) {
        if (!handler.post { renderImage(img) }) img.close()
    }

    private fun renderImage(img: Image) {
        if (stopped) {
            img.close()
            return
        }
        signalled++
        val t0 = SystemClock.elapsedRealtimeNanos()
        val hb = img.hardwareBuffer
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        val ok = hb != null && importer!!.bind(hb)
        hb?.close()
        if (!ok) {
            onDrop(img.timestamp)
            img.close()
            return
        }
        render(img.timestamp, t0, img)
    }

    /** Number of EGLImages made (one per camera buffer). */
    val importedBuffers: Int get() = importer?.count ?: 0

    /** Draws the bound frame and reads it back; [image] (if any) is closed once the GPU is done with it. */
    private fun render(ts: Long, t0: Long, image: Image?) {
        draw()
        if (!pbo) {
            val f = pool.take()
            if (f == null) {
                GLES30.glFinish()
                image?.close()
                onDrop(ts)
                return
            }
            GLES30.glReadPixels(0, 0, outW, outH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, f.buffer)
            image?.close() // glReadPixels into client memory has waited for the GPU
            f.buffer.rewind()
            val t1 = SystemClock.elapsedRealtimeNanos()
            emit(f, ts, t0, t1)
            return
        }
        // PBO: start this frame's readback, then copy out the one before.
        val index = (seq % 2).toInt()
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pbos[index])
        GLES30.glReadPixels(0, 0, outW, outH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, 0)
        val issued = SystemClock.elapsedRealtimeNanos()
        val before = pboPending
        pboPending = Pending(ts, t0, (issued - t0) / 1e6, index, image)
        seq++
        if (before != null) copyOut(before)
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
    }

    private fun copyOut(p: Pending) {
        val f = pool.take()
        if (f == null) {
            GLES30.glFinish()
            p.image?.close()
            onDrop(p.tNs)
            return
        }
        val c0 = SystemClock.elapsedRealtimeNanos()
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pbos[p.index])
        val mapped = GLES30.glMapBufferRange(GLES30.GL_PIXEL_PACK_BUFFER, 0, outW * outH * 4, GLES30.GL_MAP_READ_BIT) as ByteBuffer
        f.buffer.clear()
        f.buffer.put(mapped.order(ByteOrder.nativeOrder()))
        f.buffer.rewind()
        GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
        p.image?.close() // its readback is complete, so the GPU is done with the buffer
        val c1 = SystemClock.elapsedRealtimeNanos()
        // Fetch time = this frame's draw + readback issue + the later map/copy (not the wait between).
        f.tNs = p.tNs
        f.readyNs = c1
        f.fetchMs = p.readMs + (c1 - c0) / 1e6
        f.seq = seq - 2
        onFrame(f)
    }

    private fun emit(f: CameraFrame, ts: Long, t0: Long, t1: Long) {
        f.tNs = ts
        f.readyNs = t1
        f.fetchMs = (t1 - t0) / 1e6
        f.seq = seq++
        onFrame(f)
    }

    private fun draw() {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glViewport(0, 0, outW, outH)
        GLES30.glUseProgram(program)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES30.glUniformMatrix4fv(uMatrix, 1, false, texMatrix, 0)
        quad.position(0)
        GLES30.glVertexAttribPointer(aPos, 2, GLES30.GL_FLOAT, false, 16, quad)
        GLES30.glEnableVertexAttribArray(aPos)
        quad.position(2)
        GLES30.glVertexAttribPointer(aTex, 2, GLES30.GL_FLOAT, false, 16, quad)
        GLES30.glEnableVertexAttribArray(aTex)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
    }

    /**
     * Corners: NDC position and the camera texture coordinate shown there.
     * Readback row 0 is NDC y = -1, which we make the image's top row, so output
     * (u, v) with v down maps to NDC (2u - 1, 2v - 1). The upright pixel (u, v)
     * comes from sensor-image pixel (sx, sy) (y down), turned by [rotation]
     * clockwise; the texture coordinate is (sx, 1 - sy) before SurfaceTexture's
     * transform matrix.
     */
    private val quad: FloatBuffer = run {
        val corners = listOf(0f to 0f, 1f to 0f, 0f to 1f, 1f to 1f)
        val data = FloatArray(16)
        corners.forEachIndexed { k, (u, v) ->
            val (sx, sy) = when (rotation) {
                90 -> v to 1 - u
                180 -> 1 - u to 1 - v
                270 -> 1 - v to u
                else -> u to v
            }
            data[4 * k] = 2 * u - 1
            data[4 * k + 1] = 2 * v - 1
            data[4 * k + 2] = sx
            data[4 * k + 3] = 1 - sy
        }
        ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().put(data).also { it.position(0) }
    }

    fun stop() {
        stopped = true
        val done = CountDownLatch(1)
        handler.post {
            pboPending?.image?.close()
            pboPending = null
            importer?.release()
            if (!images) {
                texture.setOnFrameAvailableListener(null)
                surface.release()
                texture.release()
            }
            if (pbo) GLES30.glDeleteBuffers(2, pbos, 0)
            GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
            GLES30.glDeleteTextures(2, intArrayOf(oesTex, fboTex), 0)
            GLES30.glDeleteProgram(program)
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, eglSurface)
            EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
            done.countDown()
        }
        done.await()
        thread.quitSafely()
    }

    companion object {
        private const val EGL_OPENGL_ES3_BIT = 0x40

        private const val VERTEX = """#version 300 es
in vec4 aPos;
in vec4 aTex;
uniform mat4 uTexMatrix;
out vec2 vTex;
void main() {
    gl_Position = aPos;
    vTex = (uTexMatrix * vec4(aTex.xy, 0.0, 1.0)).xy;
}"""

        private const val FRAGMENT = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
uniform samplerExternalOES uTex;
in vec2 vTex;
out vec4 color;
void main() {
    color = texture(uTex, vTex);
}"""

        private fun compile(type: Int, src: String): Int {
            val s = GLES30.glCreateShader(type)
            GLES30.glShaderSource(s, src)
            GLES30.glCompileShader(s)
            val ok = IntArray(1)
            GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "shader: " + GLES30.glGetShaderInfoLog(s) }
            return s
        }

        private fun linkProgram(vs: String, fs: String): Int {
            val p = GLES30.glCreateProgram()
            GLES30.glAttachShader(p, compile(GLES30.GL_VERTEX_SHADER, vs))
            GLES30.glAttachShader(p, compile(GLES30.GL_FRAGMENT_SHADER, fs))
            GLES30.glLinkProgram(p)
            val ok = IntArray(1)
            GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
            check(ok[0] != 0) { "link: " + GLES30.glGetProgramInfoLog(p) }
            return p
        }
    }
}
