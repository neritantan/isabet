package org.isabet.app.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.media.ImageWriter
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Camera2 backend on the front camera, frames read through the GPU
 * ([GlFrameReader]). Two modes:
 * - [CameraRequest.Backend.CAMERA2]: a regular session with
 *   CONTROL_AE_TARGET_FPS_RANGE = [fps, fps] (the camera may clamp it);
 * - [CameraRequest.Backend.CAMERA2_HIGH_SPEED]: a constrained high-speed session
 *   (SESSION_HIGH_SPEED, burst requests), at a size and range the camera lists
 *   for high-speed video.
 * The delivered rate is measured from the frame timestamps, never assumed.
 */
class Camera2Source(
    context: Context,
    private val req: CameraRequest,
    private val pbo: Boolean = true,
    private val poolSize: Int = 6,
    /**
     * Experiment: a second output that looks like a video encoder to the camera
     * ("private": PRIVATE + VIDEO_ENCODE; "yuv": YUV_420_888 + VIDEO_ENCODE +
     * CPU_READ), whose frame timestamps are reported through [FrameSink.onAux].
     * In a high-speed session preview only gets one request per batch.
     * "forward": the camera writes only into a video-encoder-type ImageReader
     * (PRIVATE, VIDEO_ENCODE + GPU_SAMPLED_IMAGE) and each image is handed on,
     * without a copy, by an ImageWriter into the GL reader's SurfaceTexture:
     * every high-speed frame reaches the GPU path, not just one per batch.
     * (Measured: the ImageReader loses each forwarded buffer for good; the
     * camera stalls after ~56 frames. Kept for the record, not usable.)
     * "eglimage": the camera writes only into that video-encoder-type ImageReader;
     * each image's HardwareBuffer is bound to the GL texture through an EGLImage
     * (JNI, no copy) and read back like the SurfaceTexture frames.
     */
    private val aux: String = "none",
    /** Experiment: add a dummy preview output (texture-usage ImageReader, images dropped at once). */
    private val dummyPreview: Boolean = false,
    /** ImageReader size for the eglimage/forward outputs. */
    private val readerImages: Int = 16,
) : FrameSource {
    private val manager = context.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("camera2").also { it.start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: GlFrameReader? = null
    private var auxReader: ImageReader? = null
    private var imageWriter: ImageWriter? = null
    private var dummyReader: ImageReader? = null
    private val auxThread = HandlerThread("camera2-aux").also { it.start() }
    private val closed = CountDownLatch(1)

    override fun start(sink: FrameSink) {
        handler.post {
            try {
                open(sink)
            } catch (e: Exception) {
                sink.onError("Camera2 open failed: ${e.message}", e)
            }
        }
    }

    /** The front camera's id and characteristics. */
    private fun front(): Pair<String, CameraCharacteristics> = manager.cameraIdList
        .map { it to manager.getCameraCharacteristics(it) }
        .first { it.second.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT }

    @SuppressLint("MissingPermission") // the activity has asked for CAMERA before starting a source
    private fun open(sink: FrameSink) {
        val (id, ch) = front()
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val highSpeed = req.backend == CameraRequest.Backend.CAMERA2_HIGH_SPEED
        val want = Size(req.streamLong, req.streamShort)
        val sizes = if (highSpeed) map.highSpeedVideoSizes.toList() else map.getOutputSizes(android.graphics.SurfaceTexture::class.java).toList()
        val size = sizes.firstOrNull { it == want }
            ?: sizes.minBy { kotlin.math.abs(it.width * it.height - want.width * want.height) }
        val range = Range(req.fps, req.fps)
        val detail = StringBuilder()
        if (highSpeed) {
            val ranges = map.getHighSpeedVideoFpsRangesFor(size).toList()
            detail.append("hs_ranges_for_size=$ranges ")
            require(range in ranges) { "high-speed range $range not offered at $size (offered $ranges)" }
        } else {
            val ranges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList()
            detail.append("ae_ranges=$ranges ")
            val minDur = map.getOutputMinFrameDuration(android.graphics.SurfaceTexture::class.java, size)
            detail.append("min_frame_duration_fps=${if (minDur > 0) (1e9 / minDur).roundToInt() else -1} ")
        }
        val rotation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val streamLong = maxOf(size.width, size.height)
        val streamShort = minOf(size.width, size.height)
        val upright = if (rotation % 180 == 0) Size(streamLong, streamShort) else Size(streamShort, streamLong)
        val out = Size((upright.width * req.outScale).roundToInt() / 2 * 2, (upright.height * req.outScale).roundToInt() / 2 * 2)
        // A camera preview stream already carries the sensor rotation in its buffer
        // transform (SurfaceTexture's matrix applies it), and on the front camera a
        // horizontal mirror too (MIRROR_MODE_AUTO). The mirror is switched off below,
        // so the shader adds no rotation of its own: checked against CameraX's
        // upright, unmirrored frames on the test phone (tools/android_bench_report.py).
        // Forwarded video-type buffers carry no rotation transform: the shader turns them.
        val forward = aux == "forward" || aux == "eglimage"
        val r = GlFrameReader(
            size.width, size.height, if (forward) rotation else 0, out.width, out.height, pbo, poolSize,
            onFrame = sink::onFrame, onDrop = sink::onSourceDrop, images = aux == "eglimage",
        )
        reader = r
        val surface = r.start() // null in eglimage mode
        detail.append("readback=${if (pbo) "pbo" else "sync"} camera_id=$id")
        var writer: ImageWriter? = null
        val dummySurface = if (dummyPreview) {
            ImageReader.newInstance(size.width, size.height, ImageFormat.PRIVATE, 4, HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE).let { d ->
                dummyReader = d
                d.setOnImageAvailableListener({ rd ->
                    while (true) {
                        val img = try { rd.acquireNextImage() } catch (e: IllegalStateException) { null } ?: break
                        img.close()
                    }
                }, Handler(auxThread.looper))
                detail.append(" dummy_preview")
                d.surface
            }
        } else {
            null
        }
        val auxSurface = when (aux) {
            // 16 images: the camera dequeues a whole high-speed batch (4) at once, and
            // the GL path still holds 1-2; with 8, only 2 of every 4 frames got a buffer.
            "forward", "eglimage" -> ImageReader.newInstance(size.width, size.height, ImageFormat.PRIVATE, readerImages,
                HardwareBuffer.USAGE_VIDEO_ENCODE or HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE)
            "private" -> ImageReader.newInstance(size.width, size.height, ImageFormat.PRIVATE, 8, HardwareBuffer.USAGE_VIDEO_ENCODE)
            "private_gpu" -> ImageReader.newInstance(size.width, size.height, ImageFormat.PRIVATE, 8,
                HardwareBuffer.USAGE_VIDEO_ENCODE or HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE)
            "yuv" -> ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 8,
                HardwareBuffer.USAGE_VIDEO_ENCODE or HardwareBuffer.USAGE_CPU_READ_OFTEN)
            else -> null
        }?.let { ir ->
            auxReader = ir
            detail.append(" aux=$aux")
            if (aux == "eglimage") {
                // Acquire on our own thread (arrivals counted there), render on the GL thread.
                ir.setOnImageAvailableListener({ rd ->
                    while (true) {
                        val img = try { rd.acquireNextImage() } catch (e: IllegalStateException) { null } ?: break
                        sink.onAux(img.timestamp)
                        r.submitImage(img)
                    }
                }, Handler(auxThread.looper))
            } else if (forward) {
                val w = ImageWriter.newInstance(surface!!, 8, ImageFormat.PRIVATE)
                writer = w
                imageWriter = w
                ir.setOnImageAvailableListener({ rd ->
                    val img = rd.acquireNextImage() ?: return@setOnImageAvailableListener
                    sink.onAux(img.timestamp)
                    try {
                        w.queueInputImage(img) // attaches the buffer; the writer closes img
                    } catch (e: Exception) {
                        img.close()
                        Log.w(TAG, "forward failed", e)
                    }
                }, Handler(auxThread.looper))
            } else {
                ir.setOnImageAvailableListener({ rd ->
                    while (true) {
                        val img = try { rd.acquireNextImage() } catch (e: IllegalStateException) { null } ?: break
                        img.use { sink.onAux(it.timestamp) }
                    }
                }, Handler(auxThread.looper))
            }
            ir.surface
        }

        manager.openCamera(id, executor, object : CameraDevice.StateCallback() {
            override fun onOpened(cam: CameraDevice) {
                device = cam
                val capture = object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(s: CameraCaptureSession, rq: CaptureRequest, result: TotalCaptureResult) {
                        sink.onCapture(CaptureStats(
                            result.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0,
                            result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                            result.get(CaptureResult.SENSOR_SENSITIVITY),
                            result.get(CaptureResult.SENSOR_FRAME_DURATION),
                        ))
                    }
                }
                val cfg = SessionConfiguration(
                    if (highSpeed) SessionConfiguration.SESSION_HIGH_SPEED else SessionConfiguration.SESSION_REGULAR,
                    (if (forward) emptyList() else listOf(OutputConfiguration(surface!!).also {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            it.mirrorMode = OutputConfiguration.MIRROR_MODE_NONE
                        } else {
                            Log.w(TAG, "API < 33: front camera frames may come mirrored")
                        }
                    })) + listOfNotNull(auxSurface?.let {
                        OutputConfiguration(it).also { oc ->
                            // Video-encoder outputs default to CLOCK_MONOTONIC timestamps;
                            // keep the sensor's (REALTIME) clock like every other frame.
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                oc.timestampBase = OutputConfiguration.TIMESTAMP_BASE_SENSOR
                            }
                        }
                    }) + listOfNotNull(dummySurface?.let { OutputConfiguration(it) }),
                    executor,
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            session = s
                            try {
                                val b = cam.createCaptureRequest(if (highSpeed) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW)
                                if (!forward) b.addTarget(surface!!)
                                auxSurface?.let { b.addTarget(it) }
                                dummySurface?.let { b.addTarget(it) }
                                b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
                                b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                                if (highSpeed) {
                                    val hs = s as CameraConstrainedHighSpeedCaptureSession
                                    val burst = hs.createHighSpeedRequestList(b.build())
                                    hs.setRepeatingBurstRequests(burst, executor, capture)
                                    detail.append(" burst=${burst.size}")
                                } else {
                                    s.setSingleRepeatingRequest(b.build(), executor, capture)
                                }
                                sink.onStarted(SourceInfo(
                                    if (highSpeed) "camera2-hs" else "camera2",
                                    if (highSpeed) "high_speed" else "normal",
                                    req.fps, size, out, rotation, detail.toString(),
                                ))
                            } catch (e: Exception) {
                                sink.onError("Camera2 request failed: ${e.message}", e)
                            }
                        }

                        override fun onConfigureFailed(s: CameraCaptureSession) {
                            sink.onError("Camera2 session configure failed (${if (highSpeed) "high-speed" else "regular"} $size $range)")
                        }
                    },
                )
                try {
                    cam.createCaptureSession(cfg)
                } catch (e: Exception) {
                    sink.onError("createCaptureSession: ${e.message}", e)
                }
            }

            override fun onDisconnected(cam: CameraDevice) {
                cam.close()
            }

            override fun onError(cam: CameraDevice, error: Int) {
                sink.onError("camera device error $error")
                cam.close()
            }

            override fun onClosed(cam: CameraDevice) {
                closed.countDown()
            }
        })
    }

    /** Frames the GL reader was signalled, and how many of those it found already latched. */
    fun readerCounts(): Pair<Long, Long> = reader?.let { it.signalled to it.repeats } ?: (0L to 0L)

    /** EGLImages made in eglimage mode (= distinct camera buffers seen), read before [stop]. */
    @Volatile var importedBuffers = 0
        private set

    override fun stop() {
        importedBuffers = reader?.importedBuffers ?: 0
        val done = CountDownLatch(1)
        handler.post {
            try {
                session?.stopRepeating()
            } catch (e: Exception) {
                Log.w(TAG, "stopRepeating", e)
            }
            session?.close()
            device?.close() ?: closed.countDown()
            done.countDown()
        }
        done.await(2, TimeUnit.SECONDS)
        if (!closed.await(3, TimeUnit.SECONDS)) Log.w(TAG, "camera did not report closed within 3 s")
        auxReader?.close()
        dummyReader?.close()
        imageWriter?.close()
        reader?.stop()
        auxThread.quitSafely()
        thread.quitSafely()
    }

    companion object {
        const val TAG = "IsabetCam2"
    }
}
