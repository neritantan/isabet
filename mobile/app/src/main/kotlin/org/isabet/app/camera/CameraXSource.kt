package org.isabet.app.camera

import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.SessionConfig
import androidx.camera.core.AspectRatio
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * CameraX backend: ImageAnalysis on the front camera, RGBA, turned upright by
 * CameraX (setOutputImageRotationEnabled), copied once into a pooled buffer so
 * the camera can go on while MediaPipe and the crop model still hold the frame.
 *
 * The frame rate is asked for with SessionConfig's frame-rate range; if CameraX
 * refuses it, with CONTROL_AE_TARGET_FPS_RANGE through Camera2 interop (the
 * camera may then clamp it). Which way worked is in [SourceInfo.detail].
 * [preview], if given, gets the camera picture too (the app; the bench has none).
 */
class CameraXSource(
    private val context: Context,
    private val owner: LifecycleOwner,
    private val req: CameraRequest,
    private val preview: Preview.SurfaceProvider? = null,
    private val poolSize: Int = 6,
) : FrameSource {
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "camerax-analysis") }
    private var provider: ProcessCameraProvider? = null
    private var pool: FramePool? = null
    private var sink: FrameSink? = null
    private var seq = 0L
    @Volatile private var stopped = false

    override fun start(sink: FrameSink) {
        this.sink = sink
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                bind(future.get(), sink)
            } catch (e: Exception) {
                sink.onError("CameraX bind failed: ${e.message}", e)
            }
        }, ContextCompat.getMainExecutor(context))
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun bind(p: ProcessCameraProvider, sink: FrameSink) {
        provider = p
        val range = Range(req.fps, req.fps)
        val ratio = if (req.streamLong * 3 == req.streamShort * 4) AspectRatio.RATIO_4_3 else AspectRatio.RATIO_16_9
        val selector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy(ratio, AspectRatioStrategy.FALLBACK_RULE_AUTO))
            .setResolutionStrategy(
                ResolutionStrategy(Size(req.streamLong, req.streamShort), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER),
            )
            .build()
        val capture = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                sink.onCapture(CaptureStats(
                    result.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0,
                    result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                    result.get(CaptureResult.SENSOR_SENSITIVITY),
                    result.get(CaptureResult.SENSOR_FRAME_DURATION),
                ))
            }
        }

        fun analysis(interopRange: Range<Int>?): ImageAnalysis = ImageAnalysis.Builder()
            .setResolutionSelector(selector)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .setOutputImageRotationEnabled(true)
            .also { b ->
                val ext = Camera2Interop.Extender(b).setSessionCaptureCallback(capture)
                if (interopRange != null) ext.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, interopRange)
            }
            .build()
            .also { it.setAnalyzer(executor, ::analyze) }

        fun previewCase(): Preview? = preview?.let { sp ->
            Preview.Builder().setResolutionSelector(selector).build().also { it.surfaceProvider = sp }
        }

        val front = CameraSelector.DEFAULT_FRONT_CAMERA
        p.unbindAll()
        val cameraInfo = p.getCameraInfo(front)
        val supported = cameraInfo.supportedFrameRateRanges
        var detail: String
        val a: ImageAnalysis
        try {
            a = analysis(null)
            val cases = listOfNotNull(previewCase(), a)
            val cfg = SessionConfig(useCases = cases, frameRateRange = range)
            val ok = cameraInfo.getSupportedFrameRateRanges(cfg)
            p.bindToLifecycle(owner, front, cfg)
            detail = "via=SessionConfig supported_for_session=$ok supported=$supported"
        } catch (e: Exception) {
            Log.w(TAG, "SessionConfig frame rate $range refused: ${e.message}; trying Camera2 interop")
            p.unbindAll()
            val b = analysis(range)
            // A refused SessionConfig stays registered on the owner, and plain use
            // cases are then refused: bind through a SessionConfig without a range.
            p.bindToLifecycle(owner, front, SessionConfig(useCases = listOfNotNull(previewCase(), b)))
            detail = "via=Camera2Interop(AE_TARGET_FPS_RANGE=$range) sessionconfig_error=${e.javaClass.simpleName} supported=$supported"
            started(b, sink, detail)
            return
        }
        started(a, sink, detail)
    }

    private fun started(a: ImageAnalysis, sink: FrameSink, detail: String) {
        val res = a.resolutionInfo
        val stream = res?.resolution ?: Size(0, 0)
        val rot = res?.rotationDegrees ?: 0
        val frame = if (rot % 180 == 0) stream else Size(stream.height, stream.width)
        sink.onStarted(SourceInfo("camerax", "normal", req.fps, stream, frame, rot, detail))
    }

    private fun analyze(proxy: ImageProxy) {
        proxy.use {
            if (stopped) return
            val t0 = SystemClock.elapsedRealtimeNanos()
            val w = proxy.width
            val h = proxy.height
            val pl = pool?.takeIf { it.width == w && it.height == h } ?: FramePool(w, h, poolSize).also { pool = it }
            val f = pl.take()
            val ts = proxy.imageInfo.timestamp
            if (f == null) {
                sink?.onSourceDrop(ts)
                return
            }
            copyRgba(proxy, f)
            val t1 = SystemClock.elapsedRealtimeNanos()
            f.tNs = ts
            f.readyNs = t1
            f.fetchMs = (t1 - t0) / 1e6
            f.seq = seq++
            sink?.onFrame(f)
        }
    }

    override fun stop() {
        stopped = true
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            // Already on the main thread (e.g. onDestroy): unbind here. Posting to the
            // main thread and waiting for it from the main thread would only time out.
            provider?.unbindAll()
        } else {
            val done = CountDownLatch(1)
            ContextCompat.getMainExecutor(context).execute {
                provider?.unbindAll()
                done.countDown()
            }
            done.await(2, TimeUnit.SECONDS)
        }
        executor.shutdown()
        executor.awaitTermination(2, TimeUnit.SECONDS)
    }

    companion object {
        const val TAG = "IsabetCamX"

        /** RGBA plane -> packed pool buffer: one bulk copy, or row by row when padded. */
        fun copyRgba(proxy: ImageProxy, f: CameraFrame) {
            val plane = proxy.planes[0]
            val src = plane.buffer.duplicate().also { it.rewind() }
            val row = proxy.width * 4
            val dst = f.buffer
            dst.clear()
            if (plane.rowStride == row && plane.pixelStride == 4) {
                src.limit(minOf(src.capacity(), row * proxy.height))
                dst.put(src)
            } else {
                for (y in 0 until proxy.height) {
                    src.limit(y * plane.rowStride + row)
                    src.position(y * plane.rowStride)
                    dst.put(src)
                }
            }
            dst.rewind()
        }
    }
}
