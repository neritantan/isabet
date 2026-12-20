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
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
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
import kotlinx.serialization.json.jsonPrimitive
import org.isabet.core.GuidanceState
import org.isabet.core.MarkerSettings
import org.isabet.core.SessionResult
import org.isabet.core.SharedFiles
import java.util.ArrayDeque
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * The bare-minimum guidance app. Camera screen: the front camera at 30 fps in
 * portrait, FaceLandmarker on every frame, eye outlines, iris centres and the tip
 * box on top; each frame goes through measures, the fake-marker tip (green preset)
 * and the :core session, whose alert sounds play from shared/audio. A bottom bar,
 * clear of the system bars and the camera cutout, shows the state, the alert text
 * being spoken, fps and MediaPipe time; the DAMLA button sends DROP (space on PC).
 * At RESULT a plain text screen shows the result and "Yeniden başla" starts over.
 * Rules: rules.json with shared/rules/demo.json over it, as make demo.
 *
 * The delegate is [DEFAULT_DELEGATE] unless the launch intent says otherwise:
 * `adb shell am start -n org.isabet.app/.MainActivity --es delegate CPU`.
 */
class MainActivity : ComponentActivity() {
    private lateinit var preview: PreviewView
    private lateinit var overlay: OverlayView
    private lateinit var status: TextView
    private lateinit var camera: FrameLayout
    private lateinit var resultScreen: LinearLayout
    private lateinit var resultText: TextView
    private lateinit var player: AlertPlayer
    private val rules = SharedFiles.rules(RULES_OVERRIDE)
    private val alerts = SharedFiles.alerts()
    @Volatile private var run: GuidanceRun? = null
    private var lastState: GuidanceState? = null
    private var speaking: Pair<String, Long>? = null // alert id, ends at t_ms
    private lateinit var executor: ExecutorService
    private val sessionExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val queued = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var sessionSkipped = 0L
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
        val dropButton = Button(this).apply {
            text = "DAMLA"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 32f)
            setOnClickListener { run?.drop(); Log.i(TAG, "DAMLA pressed") }
        }
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xB3000000.toInt()) // 70% black: readable on light and dark
            addView(dropButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (96 * resources.displayMetrics.density).toInt()))
            addView(status)
        }
        camera = FrameLayout(this).also {
            it.addView(preview)
            it.addView(this.overlay)
            it.addView(bottom, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM,
            ))
        }
        resultText = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = android.graphics.Typeface.MONOSPACE
        }
        resultScreen = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            addView(resultText)
            addView(Button(context).apply {
                text = "Yeniden başla"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
                setOnClickListener { startSession() }
            })
        }
        val root = FrameLayout(this).also {
            it.addView(camera)
            it.addView(resultScreen)
        }
        // Edge to edge (targetSdk 35+): keep the status text off the system bars and the cutout.
        val pad = (12 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            status.setPadding(pad + bars.left, pad, pad + bars.right, pad + bars.bottom)
            resultScreen.setPadding(pad + bars.left, pad + bars.top, pad + bars.right, pad + bars.bottom)
            insets
        }
        setContentView(root)
        val sounds = alerts.associate { it.getValue("id").jsonPrimitive.content to it.getValue("audio").jsonPrimitive.content }
        player = AlertPlayer(this, sounds, rules.getValue("language").jsonPrimitive.content)
        volumeControlStream = android.media.AudioManager.STREAM_MUSIC // volume keys set the alert level
        startSession()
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

    /** A new session: the camera screen, a fresh state machine and alert timing. */
    private fun startSession() {
        val next = GuidanceRun(rules, alerts, player.durationsMs, MarkerSettings.preset(MARKER_PRESET))
        sessionExecutor.execute { // on the session thread, between frames
            player.stop()
            lastState = null
            speaking = null
            run = next
        }
        resultScreen.visibility = View.GONE
        camera.visibility = View.VISIBLE
        Log.i(TAG, "session start rules_override=$RULES_OVERRIDE marker=$MARKER_PRESET")
    }

    /**
     * From MediaPipe's result thread: the session runs on its own thread, so
     * MediaPipe can take the next camera frame meanwhile. If the session falls
     * two frames behind, the newest is left out (never a growing backlog).
     */
    private fun onFrame(f: FaceFrame) {
        if (queued.get() >= 2) {
            sessionSkipped++
            return
        }
        queued.incrementAndGet()
        sessionExecutor.execute {
            try {
                process(f)
            } finally {
                queued.decrementAndGet()
            }
        }
    }

    private fun process(f: FaceFrame) {
        val r = run ?: return
        val out = r.process(f)
        out.started?.let {
            player.play(it)
            speaking = it.id to it.tMs + (player.durationsMs[it.id] ?: 0)
            Log.i(TAG, "alert t=%.1f %s%s".format(it.tMs / 1000.0, it.id, it.interrupted?.let { x -> " (cut $x)" } ?: ""))
        }
        if (out.state != lastState) {
            Log.i(TAG, "state t=%.1f %s".format(out.m.tMs / 1000.0, out.state))
            lastState = out.state
        }
        Log.i(TAG, "run t=${out.m.tMs} state=${out.state} face=${out.m.face} tip=${out.tip != null} " +
            "tip_ms=%.2f mp_ms=%.2f pitch=%s dist=%s luma=%s skipped=%d session_skipped=%d box=%s".format(out.tipMs, f.mediapipeMs,
                out.m.pitchDeg?.let { "%.1f".format(it) }, out.m.distMm?.let { "%.0f".format(it) },
                out.m.faceLuma?.let { "%.0f".format(it) }, analyzer?.skipped ?: 0, sessionSkipped,
                out.tip?.let { "%.0f,%.0f,%.0f,%.0f".format(it.x1, it.y1, it.x2, it.y2) }))
        val now = SystemClock.elapsedRealtimeNanos()
        val alertText = speaking?.takeIf { out.m.tMs < it.second }?.let { r.text(it.first) } ?: "-"
        val text = synchronized(recent) {
            recent.addLast(now to f.mediapipeMs)
            while (now - recent.first().first > 1_000_000_000L) recent.removeFirst()
            val ms = recent.map { it.second }.sorted()
            "${out.state}\n$alertText\n" +
                "%s  %d fps  MediaPipe %.1f ms  tip %s".format(
                    analyzer?.delegate ?: "?", recent.size, ms[ms.size / 2], if (out.tip != null) "yes" else "no",
                )
        }
        overlay.show(f, out.tip)
        if (out.state == GuidanceState.RESULT) {
            run = null
            val res = r.result()
            Log.i(TAG, "result $res")
            status.post { showResult(res) }
        } else {
            status.post { status.text = text }
        }
    }

    private fun showResult(res: SessionResult) {
        resultText.text = buildString {
            appendLine("SONUÇ")
            appendLine()
            appendLine("eye: ${res.eye}")
            appendLine("drop_count: ${res.dropCount}")
            appendLine("eye_closed_s: ${res.eyeClosedS?.let { "%.1f".format(it) } ?: "null"}")
            appendLine("calibration_verified: ${res.calibrationVerified}")
        }
        camera.visibility = View.GONE
        resultScreen.visibility = View.VISIBLE
    }

    companion object {
        /**
         * The faster delegate on the test phone (T5, Xiaomi 2506BPN68G, 480x640):
         * MediaPipe median / p95 CPU 17.4 / 21.9 ms, GPU 21.3 / 28.1 ms. The GPU
         * does not pay off for this small model fed from CPU bitmaps.
         */
        val DEFAULT_DELEGATE = Delegate.CPU

        /** shared/rules/<name>.json over rules.json, as make demo (DEMO_ARGS). */
        const val RULES_OVERRIDE = "demo"

        /** app/src/isabet/infer/presets/<name>.json, as fake-marker:green. */
        const val MARKER_PRESET = "green"
        const val TAG = "IsabetRun"
    }

    override fun onDestroy() {
        super.onDestroy()
        run = null
        executor.execute { analyzer?.close() }
        player.release()
        executor.shutdown()
        sessionExecutor.shutdown()
    }
}
