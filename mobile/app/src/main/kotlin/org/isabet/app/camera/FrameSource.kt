package org.isabet.app.camera

import android.util.Size
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * One camera frame, the same from every backend: upright (turned by the camera's
 * rotation, never mirrored), RGBA 8888, rows packed (stride = width * 4).
 *
 * Time is the sensor timestamp ([tNs], start of exposure). On this phone the
 * front camera's timestamp source is REALTIME, i.e. the same clock as
 * SystemClock.elapsedRealtimeNanos(), so [tNs] can be compared with it.
 *
 * The pixels live in a pooled buffer: every holder calls [retain] before
 * passing the frame on and [release] when done; the last release gives the
 * buffer back to the pool.
 */
class CameraFrame internal constructor(
    private val pool: FramePool,
    val buffer: ByteBuffer,
    val width: Int,
    val height: Int,
) {
    /** Sensor timestamp, ns (REALTIME clock). */
    var tNs: Long = 0
        internal set
    /** When our code had the pixels (elapsedRealtimeNanos). */
    var readyNs: Long = 0
        internal set
    /** Time spent getting the pixels into [buffer] (GPU readback or copy), ms. */
    var fetchMs: Double = 0.0
        internal set
    /** Frame number from the source, from 0, for logs only (timing uses [tNs]). */
    var seq: Long = 0
        internal set

    private val refs = AtomicInteger(0)

    internal fun acquire() {
        refs.set(1)
    }

    fun retain(): CameraFrame {
        refs.incrementAndGet()
        return this
    }

    fun release() {
        if (refs.decrementAndGet() == 0) pool.giveBack(this)
    }
}

/** A fixed set of frame buffers; when all are in use, the source drops the frame. */
class FramePool(val width: Int, val height: Int, count: Int) {
    private val free = ArrayBlockingQueue<CameraFrame>(count)

    init {
        repeat(count) {
            val buf = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())
            free.add(CameraFrame(this, buf, width, height))
        }
    }

    /** A free frame with one reference, or null when every buffer is still held. */
    fun take(): CameraFrame? = free.poll()?.also { it.acquire(); it.buffer.clear() }

    internal fun giveBack(f: CameraFrame) {
        free.offer(f)
    }
}

/** What a source really got from the camera, once it is running. */
data class SourceInfo(
    val backend: String,
    val mode: String,
    /** Requested frame rate. */
    val requestedFps: Int,
    /** Size of the camera stream (sensor orientation). */
    val streamSize: Size,
    /** Size of the frames we deliver (upright). */
    val frameSize: Size,
    val rotationDegrees: Int,
    val detail: String = "",
)

/** Per capture metadata from the camera (exposure, ISO, frame duration). */
data class CaptureStats(val tNs: Long, val exposureNs: Long?, val iso: Int?, val frameDurationNs: Long?)

/** Callbacks of a running source; called on the source's own thread. */
interface FrameSink {
    fun onStarted(info: SourceInfo)
    fun onFrame(frame: CameraFrame)
    /** The source dropped a frame before delivery (no free buffer). */
    fun onSourceDrop(tNs: Long) {}
    fun onCapture(stats: CaptureStats) {}
    /** A frame on an experimental second output (Camera2Source aux), by timestamp. */
    fun onAux(tNs: Long) {}
    fun onError(message: String, e: Throwable? = null)
}

/**
 * A camera backend. MediaPipe, :core and the models only see [CameraFrame]s,
 * so CameraX and Camera2 are interchangeable.
 */
interface FrameSource {
    fun start(sink: FrameSink)
    /** Stops the camera; returns when the camera device is closed. */
    fun stop()
}

/** How to open the camera: backend, mode and frame rate. */
data class CameraRequest(
    val backend: Backend,
    val fps: Int,
    /** Wanted stream size, long edge x short edge (sensor orientation). */
    val streamLong: Int = 1280,
    val streamShort: Int = 720,
    /** Delivered frames are scaled by this (1.0 = stream size); Camera2 (GPU) only. */
    val outScale: Double = 1.0,
) {
    enum class Backend { CAMERAX, CAMERA2, CAMERA2_HIGH_SPEED }

    val label: String get() = "${backend.name.lowercase()}@$fps"
}
