package org.isabet.app

import android.Manifest
import android.content.pm.PackageManager
import android.hardware.camera2.CaptureRequest
import android.os.Bundle
import android.os.SystemClock
import android.util.Range
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.util.ArrayDeque
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * One screen: the front camera at 30 fps in portrait, FaceLandmarker on every frame,
 * eye outlines and iris centres on top, and the speed: processed fps and the
 * MediaPipe time per frame (median of the last second).
 */
class MainActivity : ComponentActivity() {
    private lateinit var preview: PreviewView
    private lateinit var overlay: OverlayView
    private lateinit var executor: ExecutorService
    private var analyzer: FaceAnalyzer? = null
    private val recent = ArrayDeque<Pair<Long, Double>>() // (result time ns, mp ms), last 1 s

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera() else finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        preview = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FIT_CENTER }
        overlay = OverlayView(this)
        setContentView(FrameLayout(this).also { it.addView(preview); it.addView(this.overlay) })
        executor = Executors.newSingleThreadExecutor()
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            askCamera.launch(Manifest.permission.CAMERA)
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()
            // Preview and analysis share one aspect ratio so the overlay lines up.
            val ratio = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .build()
            val fps30 = Range(30, 30)
            val previewCase = Preview.Builder().setResolutionSelector(ratio).also {
                Camera2Interop.Extender(it).setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps30)
            }.build().also { it.surfaceProvider = preview.surfaceProvider }
            val a = FaceAnalyzer(this, ::onFrame)
            analyzer = a
            val analysisCase = ImageAnalysis.Builder()
                .setResolutionSelector(ratio)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .also {
                    Camera2Interop.Extender(it).setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps30)
                }
                .build().also { it.setAnalyzer(executor, a) }
            provider.unbindAll()
            provider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, previewCase, analysisCase)
        }, ContextCompat.getMainExecutor(this))
    }

    private fun onFrame(f: FaceFrame) {
        val now = SystemClock.elapsedRealtimeNanos()
        val status = synchronized(recent) {
            recent.addLast(now to f.mediapipeMs)
            while (now - recent.first().first > 1_000_000_000L) recent.removeFirst()
            val ms = recent.map { it.second }.sorted()
            "%d fps  %dx%d".format(recent.size, f.width, f.height) +
                "\nMediaPipe %.1f ms (median 1 s)".format(ms[ms.size / 2]) +
                "\nprep %.1f ms  face %s".format(f.prepMs, if (f.points != null) "yes" else "no")
        }
        overlay.show(f, status)
    }

    override fun onDestroy() {
        super.onDestroy()
        executor.execute { analyzer?.close() }
        executor.shutdown()
    }
}
