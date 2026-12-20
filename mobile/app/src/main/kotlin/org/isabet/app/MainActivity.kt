package org.isabet.app

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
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
import androidx.camera.view.PreviewView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.mediapipe.tasks.core.Delegate
import kotlinx.serialization.json.jsonPrimitive
import org.isabet.app.camera.AdaptiveSource
import org.isabet.app.camera.CameraFrame
import org.isabet.app.camera.CameraRequest
import org.isabet.app.camera.CameraXSource
import org.isabet.app.camera.FaceResult
import org.isabet.app.camera.FramePipeline
import org.isabet.app.camera.FrameSink
import org.isabet.app.camera.FrameSource
import org.isabet.app.camera.PipelineListener
import org.isabet.app.camera.SourceInfo
import org.isabet.core.GuidanceState
import org.isabet.core.MarkerSettings
import org.isabet.core.SessionResult
import org.isabet.core.SharedFiles
import java.util.ArrayDeque
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * The bare-minimum guidance app. Camera screen: the front camera in portrait at
 * the highest rate that really delivers (60 fps, else 30; measured from frame
 * timestamps, [AdaptiveSource]), FaceLandmarker at ~30 Hz whatever the camera
 * rate ([FramePipeline]), eye outlines, iris centres and the tip box on top; each
 * MediaPipe frame goes through measures, the fake-marker tip (green preset)
 * and the :core session, whose alert sounds play from shared/audio. A bottom bar,
 * clear of the system bars and the camera cutout, shows the state, the alert text
 * being spoken, fps and MediaPipe time; the DAMLA button sends DROP (space on PC).
 * At RESULT a plain text screen shows the result and "Yeniden başla" starts over.
 * Rules: rules.json with shared/rules/demo.json over it, as make demo.
 *
 * The delegate is [DEFAULT_DELEGATE] unless the launch intent says otherwise:
 * `adb shell am start -n org.isabet.app/.MainActivity --es delegate CPU`.
 * Camera rates to try, in order: `--es fps 60,30` (default [DEFAULT_FPS]);
 * `--es fps 30` is the 30 fps mode, same code.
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
    private val sessionExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val queued = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var sessionSkipped = 0L
    private var source: FrameSource? = null
    private var pipeline: FramePipeline? = null
    @Volatile private var cameraMode = "?"
    private var rowScratch: IntArray? = null // MediaPipe thread only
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
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            askCamera.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startCamera() {
        val preferred = intent.getStringExtra("delegate")?.let { Delegate.valueOf(it.uppercase()) } ?: DEFAULT_DELEGATE
        val rates = intent.getStringExtra("fps")?.split(",")?.map { it.trim().toInt() } ?: DEFAULT_FPS
        val p = FramePipeline(
            this, preferred, 0, MEDIAPIPE_HZ, null,
            object : PipelineListener {
                override fun onFace(r: FaceResult) = onFrame(faceFrame(r))
            },
            tuning = FramePipeline.Tuning(hint = true),
        )
        pipeline = p
        val src = AdaptiveSource(
            rates.map { CameraRequest(CameraRequest.Backend.CAMERAX, it) },
            make = { req -> CameraXSource(this, this, req, preview.surfaceProvider) },
            onChosen = { req, fps ->
                cameraMode = "${req.label} (%s fps)".format(if (fps.isNaN()) "last" else "%.1f".format(fps))
                Log.i(TAG, "camera $cameraMode")
            },
        )
        source = src
        src.start(object : FrameSink {
            override fun onStarted(info: SourceInfo) {
                Log.i(TAG, "camera started $info")
            }

            override fun onFrame(frame: CameraFrame) = p.submit(frame)

            override fun onError(message: String, e: Throwable?) {
                Log.e(TAG, message, e)
            }
        })
    }

    /**
     * MediaPipe's result as the session's [FaceFrame] (on the MediaPipe thread,
     * while the frame's pixels are still held): landmarks, blendshapes, the
     * transformation matrix (MediaPipe gives it column-major) and the pixels as
     * ARGB ints for the fake marker and face luma.
     */
    private fun faceFrame(r: FaceResult): FaceFrame {
        val t0 = SystemClock.elapsedRealtimeNanos()
        val f = r.frame
        val res = r.result
        val points = res.faceLandmarks().firstOrNull()?.let { lms ->
            FloatArray(lms.size * 2).also { a -> lms.forEachIndexed { i, q -> a[2 * i] = q.x(); a[2 * i + 1] = q.y() } }
        }
        val shapes = res.faceBlendshapes().orElse(null)?.firstOrNull()?.associate { it.categoryName() to it.score().toDouble() }
        val matrix = res.facialTransformationMatrixes().orElse(null)?.firstOrNull()
            ?.let { m -> Array(4) { row -> DoubleArray(4) { c -> m[c * 4 + row].toDouble() } } }
        // The session sees every SESSION_STEP-th pixel: the fake marker's cost grows
        // with the pixel count (54 ms at 720x1280, Android bench). Landmarks are
        // 0..1, so measures follow the smaller size. RGBA bytes read as
        // little-endian ints are ABGR; R and B are swapped for ARGB.
        val st = SESSION_STEP
        val w = f.width / st
        val h = f.height / st
        val ints = f.buffer.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN).also { it.rewind() }.asIntBuffer()
        val row = rowScratch?.takeIf { it.size == f.width } ?: IntArray(f.width).also { rowScratch = it }
        val argb = IntArray(w * h)
        for (y in 0 until h) {
            ints.position(y * st * f.width)
            ints.get(row)
            val o = y * w
            for (x in 0 until w) {
                val v = row[x * st]
                argb[o + x] = (v and 0xFF00FF00.toInt()) or ((v and 0xFF) shl 16) or ((v ushr 16) and 0xFF)
            }
        }
        val prepMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6
        return FaceFrame(w, h, points, prepMs, r.mpMs, f.tNs / 1_000_000, shapes, matrix, argb)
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

    private fun sessionMs(t0: Long) = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6

    private fun process(f: FaceFrame) {
        val r = run ?: return
        val t0 = SystemClock.elapsedRealtimeNanos()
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
            "prep_ms=%.2f session_ms=%.2f draw_ms=%.2f ".format(f.prepMs, sessionMs(t0), overlay.lastDrawMs) +
            "tip_ms=%.2f mp_ms=%.2f pitch=%s dist=%s luma=%s skipped=%d session_skipped=%d box=%s".format(out.tipMs, f.mediapipeMs,
                out.m.pitchDeg?.let { "%.1f".format(it) }, out.m.distMm?.let { "%.0f".format(it) },
                out.m.faceLuma?.let { "%.0f".format(it) }, 0, sessionSkipped,
                out.tip?.let { "%.0f,%.0f,%.0f,%.0f".format(it.x1, it.y1, it.x2, it.y2) }))
        val now = SystemClock.elapsedRealtimeNanos()
        val alertText = speaking?.takeIf { out.m.tMs < it.second }?.let { r.text(it.first) } ?: "-"
        val text = synchronized(recent) {
            recent.addLast(now to f.mediapipeMs)
            while (now - recent.first().first > 1_000_000_000L) recent.removeFirst()
            val ms = recent.map { it.second }.sorted()
            "${out.state}\n$alertText\n" +
                "%s  %s  MP %d Hz %.1f ms  tip %s".format(
                    pipeline?.delegate ?: "?", cameraMode, recent.size, ms[ms.size / 2], if (out.tip != null) "yes" else "no",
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
         * The faster delegate on the test phone (Xiaomi 2506BPN68G, 720x1280 RGBA
         * buffer, no Bitmap): MediaPipe median CPU 10.8 ms back-to-back / 18.4 ms
         * live at 60 fps, GPU 21.7 / 22.0 ms (Android bench, docs/notes).
         */
        val DEFAULT_DELEGATE = Delegate.CPU

        /**
         * Camera rates tried in order. On the test phone CameraX delivers 60 fps
         * (unadvertised, via the AE target range) and the pipeline keeps up there;
         * at 120 it does not (Android bench). 30 is the fallback.
         */
        val DEFAULT_FPS = listOf(60, 30)

        /** The session's frame is the camera frame subsampled by this (720x1280 -> 360x640). */
        const val SESSION_STEP = 2

        /** MediaPipe rate, whatever the camera rate. */
        const val MEDIAPIPE_HZ = 30.0

        /** shared/rules/<name>.json over rules.json, as make demo (DEMO_ARGS). */
        const val RULES_OVERRIDE = "demo"

        /** app/src/isabet/infer/presets/<name>.json, as fake-marker:green. */
        const val MARKER_PRESET = "green"
        const val TAG = "IsabetRun"
    }

    override fun onDestroy() {
        super.onDestroy()
        run = null
        source?.stop()
        pipeline?.close()
        player.release()
        sessionExecutor.shutdown()
    }
}
