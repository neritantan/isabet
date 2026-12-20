package org.isabet.app

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.camera2.CaptureRequest
import android.os.Bundle
import android.os.SystemClock
import android.util.Range
import android.util.TypedValue
import android.view.Gravity
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.mediapipe.tasks.core.Delegate
import java.util.ArrayDeque
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * One screen: the front camera at 30 fps in portrait, FaceLandmarker on every frame,
 * eye outlines and iris centres on top, and a status bar at the bottom, clear of
 * the system bars and the camera cutout: the delegate in use (GPU/CPU), processed
 * fps and the MediaPipe time per frame (median of the last second).
 *
 * The delegate is [DEFAULT_DELEGATE] unless the launch intent says otherwise:
 * `adb shell am start -n org.isabet.app/.MainActivity --es delegate CPU`.
 */
class MainActivity : ComponentActivity() {
    private lateinit var preview: PreviewView
    private lateinit var overlay: OverlayView
    private lateinit var status: TextView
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
        status = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0xB3000000.toInt()) // 70% black: readable on light and dark
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = android.graphics.Typeface.MONOSPACE
        }
        val root = FrameLayout(this).also {
            it.addView(preview)
            it.addView(this.overlay)
            it.addView(status, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM,
            ))
        }
        // Edge to edge (targetSdk 35+): keep the status text off the system bars and the cutout.
        val pad = (12 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            status.setPadding(pad + bars.left, pad, pad + bars.right, pad + bars.bottom)
            insets
        }
        setContentView(root)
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
            val preferred = intent.getStringExtra("delegate")?.let { Delegate.valueOf(it.uppercase()) } ?: DEFAULT_DELEGATE
            val a = FaceAnalyzer(this, preferred, ::onFrame)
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
        val text = synchronized(recent) {
            recent.addLast(now to f.mediapipeMs)
            while (now - recent.first().first > 1_000_000_000L) recent.removeFirst()
            val ms = recent.map { it.second }.sorted()
            "%s  %d fps  %dx%d".format(analyzer?.delegate ?: "?", recent.size, f.width, f.height) +
                "\nMediaPipe %.1f ms (median 1 s)".format(ms[ms.size / 2]) +
                "\nprep %.1f ms  face %s".format(f.prepMs, if (f.points != null) "yes" else "no")
        }
        overlay.show(f)
        status.post { status.text = text }
    }

    companion object {
        /**
         * The faster delegate on the test phone (T5, Xiaomi 2506BPN68G, 480x640):
         * MediaPipe median / p95 CPU 17.4 / 21.9 ms, GPU 21.3 / 28.1 ms. The GPU
         * does not pay off for this small model fed from CPU bitmaps.
         */
        val DEFAULT_DELEGATE = Delegate.CPU
    }

    override fun onDestroy() {
        super.onDestroy()
        executor.execute { analyzer?.close() }
        executor.shutdown()
    }
}
