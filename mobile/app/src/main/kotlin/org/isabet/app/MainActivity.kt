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
import org.isabet.app.camera.SiseRun
import org.isabet.app.camera.SourceInfo
import org.isabet.app.camera.TipListener
import org.isabet.app.camera.TipPipeline
import org.isabet.app.camera.TipRun
import org.isabet.app.camera.MsModel
import org.isabet.core.Box
import org.isabet.core.tip.TipFilter
import org.isabet.core.tip.TipFilterSettings
import org.isabet.core.tip.TipTrack
import org.isabet.core.tip.BoxState
import org.isabet.core.tip.FacePairQueue
import org.isabet.core.GuidanceState
import org.isabet.core.SessionResult
import org.isabet.core.ResultUpload
import org.isabet.core.UploadStatusText
import org.isabet.core.SharedFiles
import java.util.ArrayDeque
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * The bare-minimum guidance app. Camera screen: the front camera in portrait at
 * the highest rate that really delivers (60 fps, else 30; measured from frame
 * timestamps, [AdaptiveSource]), FaceLandmarker at ~30 Hz whatever the camera
 * rate ([FramePipeline]) and the real-bottle tip models ([TipPipeline]: sise at
 * ~10 Hz, uc on every frame it keeps up with); eye outlines, iris centres, the
 * bottle box and the tip on top. Each MediaPipe frame goes through measures,
 * the tip of the same moment ([TipTrack], at most one MediaPipe period apart;
 * else no tip) and the :core session, whose alert sounds play from shared/audio.
 * When the face is lost, the eyes vanish from the screen and "face not visible"
 * shows after [FACE_STALE_NS]; the session never aims with an old eye position
 * (it only has this frame's) and says so after rules' face_lost tolerance. A bottom bar,
 * clear of the system bars and the camera cutout, shows the state, the alert text
 * being spoken, fps and MediaPipe time; the DAMLA button sends DROP (space on PC).
 * At RESULT a plain text screen shows the result and "Yeniden başla" starts over.
 * Rules: rules.json with shared/rules/demo.json over it, as make demo.
 *
 * The delegate is [DEFAULT_DELEGATE] unless the launch intent says otherwise:
 * `adb shell am start -n org.isabet.app/.MainActivity --es delegate CPU`.
 * Camera rates to try, in order: `--es fps 60,30` (default [DEFAULT_FPS]);
 * `--es fps 30` is the 30 fps mode, same code.
 * Tip: the real-bottle models only (staged by the build; without them the
 * screen says so and there is no tip). No green ring, not even as a fallback.
 * `--ei sise_threads 2 --ei uc_threads 2 --es ms_bind none|high|mid` for MindSpore.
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

    /** When the current session started (result.json started_at). */
    @Volatile private var sessionStartedAt: java.time.Instant = java.time.Instant.now()

    /** The 640 x 384 sise runs (result.json models; set when the tip models load). */
    @Volatile private var sise384 = false
    private val alerts = SharedFiles.alerts()
    @Volatile private var run: GuidanceRun? = null
    private var lastState: GuidanceState? = null
    private var speaking: Pair<String, Long>? = null // alert id, ends at t_ms
    /** The session thread: pairing queue, state machine, alerts; never blocks. */
    private val sessionExecutor: java.util.concurrent.ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    /** Face frames waiting for their uc result (session thread only). */
    private val pairQueue = FacePairQueue<FaceFrame>(PAIR_MAX_WAIT_NS)
    /** The time a drain is scheduled for (session thread only). */
    private var drainAtNs = Long.MIN_VALUE
    private var source: FrameSource? = null
    private var pipeline: FramePipeline? = null
    @Volatile private var cameraMode = "?"
    private var rowScratch: IntArray? = null // MediaPipe thread only
    /** Camera frame size (upright), from the frames. */
    @Volatile private var frameW = 720
    @Volatile private var frameH = 1280
    private val recent = ArrayDeque<Pair<Long, Double>>() // (result time ns, mp ms), last 1 s
    @Volatile private var tips: TipPipeline? = null
    private val tipTrack = TipTrack()
    private val tipFilterSettings: TipFilterSettings by lazy { filterSettings() }
    /** uc thread only. */
    private val tipFilter by lazy { TipFilter(tipFilterSettings) }
    private lateinit var stats: TipStats
    /** The gravity sensor, device axes (x right, y up the screen), m/s^2; NaN before the first. */
    @Volatile private var gravity = floatArrayOf(Float.NaN, Float.NaN, Float.NaN)
    private val gravityListener = object : android.hardware.SensorEventListener {
        override fun onSensorChanged(e: android.hardware.SensorEvent) {
            gravity = e.values.copyOf(3)
        }

        override fun onAccuracyChanged(s: android.hardware.Sensor?, a: Int) {}
    }

    /**
     * The phone's sideways tilt (roll about the screen normal), degrees: 0
     * upright in portrait, positive when the top leans to the phone's left
     * (gravity towards +x). Drops fall along gravity, so this is what an
     * image-vertical dx misses.
     */
    private fun rollDeg(): Double {
        val g = gravity
        return Math.toDegrees(kotlin.math.atan2(g[0].toDouble(), g[1].toDouble()))
    }

    /** Why there is no model tip ("" when the models run). */
    @Volatile private var tipProblem = ""

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera() else finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // the cloud client: takes a pushed settings file, retries kept results; off without a key
        ResultUploader.get(this).start()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        preview = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FIT_CENTER }
        overlay = OverlayView(this, FACE_STALE_NS)
        stats = TipStats(this, tipFilterSettings.maxGapMs)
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
        getSystemService(android.hardware.SensorManager::class.java)?.let { sm ->
            sm.getDefaultSensor(android.hardware.Sensor.TYPE_GRAVITY)?.let {
                sm.registerListener(gravityListener, it, android.hardware.SensorManager.SENSOR_DELAY_UI)
            } ?: Log.w(TAG, "no gravity sensor: roll_deg will be NaN")
        }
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
            this, preferred, 0, mediapipeHz, null,
            object : PipelineListener {
                override fun onFace(r: FaceResult) = onFrame(faceFrame(r))
            },
            tuning = FramePipeline.Tuning(hint = true),
        )
        pipeline = p
        Log.i(TAG, "mediapipe ${mediapipeHz} Hz delegate $preferred")
        startTips()
        val src = AdaptiveSource(
            rates.map { CameraRequest(CameraRequest.Backend.CAMERAX, it) },
            // 8 buffers: MediaPipe, sise, uc and uc's waiting frame may each hold one
            // while the camera fills the next (6 was enough without the tip models).
            make = { req -> CameraXSource(this, this, req, preview.surfaceProvider, poolSize = 8) },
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

            override fun onFrame(frame: CameraFrame) {
                stats.onFrame()
                frameW = frame.width
                frameH = frame.height
                overlay.tick(frame.tNs)
                tips?.submit(frame.retain())
                p.submit(frame)
            }

            override fun onError(message: String, e: Throwable?) {
                Log.e(TAG, message, e)
            }
        })
    }

    /**
     * The tip safety filter's settings: [TipFilterSettings] defaults, each
     * replaceable for measurements by an intent extra, e.g. `--ei tf_window_ms 150
     * --ef tf_eye_mm 50` (tf_window_ms, tf_min_samples, tf_max_gap_ms, tf_spread,
     * tf_speed, tf_jitter, tf_margin, tf_eye_mm).
     */
    private fun filterSettings(): TipFilterSettings {
        val d = TipFilterSettings()
        val x = intent
        fun l(k: String, v: Long) = if (x.hasExtra(k)) x.getIntExtra(k, v.toInt()).toLong() else v
        fun dbl(k: String, v: Double) = if (x.hasExtra(k)) x.getFloatExtra(k, v.toFloat()).toDouble() else v
        return TipFilterSettings(
            windowMs = l("tf_window_ms", d.windowMs),
            minSamples = l("tf_min_samples", d.minSamples.toLong()).toInt(),
            maxGapMs = l("tf_max_gap_ms", d.maxGapMs),
            maxSpreadSides = dbl("tf_spread", d.maxSpreadSides),
            maxSpeedSidesPerS = dbl("tf_speed", d.maxSpeedSidesPerS),
            jitterSides = dbl("tf_jitter", d.jitterSides),
            bottleMarginSides = dbl("tf_margin", d.bottleMarginSides),
            eyeMaxDistanceMm = dbl("tf_eye_mm", d.eyeMaxDistanceMm),
        ).also { Log.i(TAG, "tip filter $it") }
    }

    /** The tip models, if the build staged them; otherwise the reason goes on screen. */
    private fun device(key: String) =
        intent.getStringExtra(key)?.let { MsModel.Device.valueOf(it.uppercase()) } ?: MsModel.Device.CPU

    /** "4,5,6,7" -> [4, 5, 6, 7]; absent: null. */
    private fun cores(key: String) = intent.getStringExtra(key)?.split(",")?.map { it.trim().toInt() }

    /** MediaPipe's rate: [MEDIAPIPE_HZ], or `--ef mp_hz 20` for measurements. */
    private val mediapipeHz: Double by lazy { intent.getFloatExtra("mp_hz", MEDIAPIPE_HZ.toFloat()).toDouble() }

    private fun startTips() {
        val frozen = TipPipeline.frozen(this)
        if (frozen == null) {
            tipProblem = "tip models missing"
            Log.e(TAG, "tip models missing: build with \$ISABET_DATA/models/real_v2 present")
            return
        }
        val opts = TipPipeline.Options(
            // the 640 x 384 sise by default when the APK has it; --es sise 640: the frozen one
            sise384 = when (intent.getStringExtra("sise")) {
                "640" -> false
                "384" -> true
                else -> TipPipeline.Options().sise384 && TipPipeline.sise384Sha(this) != null
            },
            siseThreads = intent.getIntExtra("sise_threads", TipPipeline.Options().siseThreads),
            ucThreads = intent.getIntExtra("uc_threads", 2),
            bind = intent.getStringExtra("ms_bind")?.let { MsModel.Bind.valueOf(it.uppercase()) } ?: MsModel.Bind.NONE,
            siseFp16 = intent.getBooleanExtra("sise_fp16", intent.getBooleanExtra("ms_fp16", true)),
            ucFp16 = intent.getBooleanExtra("uc_fp16", intent.getBooleanExtra("ms_fp16", true)),
            siseDevice = device("sise_dev"),
            ucDevice = device("uc_dev"),
            siseCores = cores("sise_cores"),
            ucCores = cores("uc_cores"),
            maxBoxAgeMs = if (intent.hasExtra("box_age_ms")) intent.getIntExtra("box_age_ms", 0).toLong() else TipPipeline.APP_MAX_BOX_AGE_MS,
        )
        val st = SESSION_STEP.toDouble()
        fun scaled(b: Box) = Box(b.x1 / st, b.y1 / st, b.x2 / st, b.y2 / st, b.score, b.cls)
        try {
            tips = TipPipeline(this, frozen, object : TipListener {
                override fun onSise(r: SiseRun) = stats.onSise(r)

                override fun onBoxState(s: BoxState) = stats.onBoxState(s)

                override fun onTip(r: TipRun) {
                    // The safety filter: a tip only once consistent for a short time.
                    val safe = tipFilter.offer(r.tNs, r.tip, r.bottle)
                    stats.onTip(r, safe != null, tipFilter.lastReason)
                    tipTrack.add(TipTrack.Entry(r.tNs, safe, r.bottle))
                    post { pairQueue.onResult(r.tNs); drain() } // after the add: a released face finds it
                    // the frame size the session sees (FaceFrame), as the landmarks
                    overlay.showTip(safe?.box?.let(::scaled), r.bottle?.let(::scaled), r.tNs,
                        frameW / SESSION_STEP, frameH / SESSION_STEP)
                    stats.maybeLog()
                }
            }, opts)
            Log.i(TAG, "tip models loaded $opts spec=${tips!!.spec}")
            Log.i(TAG, "box age limit ${tips!!.maxBoxAgeMs} ms (app setting; FROZEN max_box_age_ms ${tips!!.spec.maxBoxAgeMs})")
            Log.i(TAG, "sise model " + if (opts.sise384) "640x384 (default; --es sise 640 for the frozen one)" else "640x640 (frozen)")
            sise384 = opts.sise384
        } catch (e: Exception) {
            tips = null
            tipProblem = "tip models failed: ${e.message}"
            Log.e(TAG, "tip models failed", e)
        } catch (e: LinkageError) {
            // A native library that does not load (UnsatisfiedLinkError) is an
            // Error, not an Exception: show it instead of closing the app.
            // A JNI abort inside MindSpore (SIGABRT) cannot be caught here.
            tips = null
            tipProblem = "tip models failed: ${e.javaClass.simpleName}: ${e.message}"
            Log.e(TAG, "tip models failed", e)
        }
    }

    /**
     * MediaPipe's result as the session's [FaceFrame] (on the MediaPipe thread,
     * while the frame's pixels are still held): landmarks, blendshapes, the
     * transformation matrix (MediaPipe gives it column-major) and the pixels as
     * ARGB ints for the face luma.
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
        // The session sees every SESSION_STEP-th pixel (only the face luma reads
        // them; the tip models get the full frame). Landmarks are 0..1, so measures
        // follow the smaller size. RGBA bytes read as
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
        stats.onFace(f.tNs, points != null, r.mpMs)
        return FaceFrame(w, h, points, prepMs, r.mpMs, f.tNs / 1_000_000, shapes, matrix, argb, tNs = f.tNs)
    }

    /** A new session: the camera screen, a fresh state machine and alert timing. */
    private fun startSession() {
        val next = GuidanceRun(
            rules, alerts, player.durationsMs, tipFilterSettings.eyeMaxDistanceMm,
        )
        sessionExecutor.execute { // on the session thread, between frames
            player.stop()
            lastState = null
            speaking = null
            sessionStartedAt = java.time.Instant.now()
            run = next
        }
        resultScreen.visibility = View.GONE
        camera.visibility = View.VISIBLE
        Log.i(TAG, "session start rules_override=$RULES_OVERRIDE tip=model")
    }

    /**
     * From MediaPipe's result thread: the session runs on its own thread, so
     * MediaPipe can take the next camera frame meanwhile. There the frame waits
     * in [pairQueue] until the uc result of its moment can be paired with it
     * (or [PAIR_MAX_WAIT_NS] passed), then goes through the session in order.
     */
    private fun onFrame(f: FaceFrame) = post {
        pairQueue.add(f, f.tNs, SystemClock.elapsedRealtimeNanos())
        drain()
    }

    /** Runs [block] on the session thread; nothing once closing. */
    private fun post(block: () -> Unit) {
        try {
            sessionExecutor.execute(block)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // closing: a last MediaPipe or uc result has no session
        }
    }

    /** Session thread: processes the frames that may go, and wakes up when the next one times out. */
    private fun drain() {
        pairQueue.waiting = tips != null // no models: nothing to wait for
        val now = SystemClock.elapsedRealtimeNanos()
        for (f in pairQueue.ready(now)) process(f)
        stats.onPairQueue(pairQueue.timedOut, pairQueue.maxHeld)
        val at = pairQueue.nextDeadlineNs() ?: return
        if (at == drainAtNs) return
        drainAtNs = at
        try {
            sessionExecutor.schedule({ drain() }, maxOf(0, at - SystemClock.elapsedRealtimeNanos()), java.util.concurrent.TimeUnit.NANOSECONDS)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
        }
    }

    private fun sessionMs(t0: Long) = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6

    private fun process(f: FaceFrame) {
        val r = run ?: return
        val t0 = SystemClock.elapsedRealtimeNanos()
        // The model tip of the same moment: the uc result whose frame is nearest
        // this MediaPipe frame, at most one MediaPipe period apart; none -> no tip.
        val paired = tipTrack.nearest(f.tNs, PAIR_MAX_SKEW_NS)
        val st = SESSION_STEP.toDouble()
        val modelTip = paired?.tip?.box?.let { b -> Box(b.x1 / st, b.y1 / st, b.x2 / st, b.y2 / st, b.score, b.cls) }
        val out = r.process(f, modelTip)
        if (r.tipFarFromEye) stats.onTipFarFromEye()
        stats.onGuidance(f.tNs, modelTip != null, out.tip != null, r.tipEyeMm)
        r.aim?.let { a ->
            // every tip that reached the guidance: the aim geometry the rules see
            val offPx = a.eye.x - f.width / 2.0
            Log.i(TAG, "aim t=%d state=%s side=%c dx_mm=%.1f gap_mm=%.1f dist_mm=%.1f eye_mm=%s roll_deg=%.1f eye_off_px=%.0f eye_off_mm=%.1f cause=%s alert=%s".format(
                out.m.tMs, out.state, a.side, a.dxMm, a.gapMm, a.distMm, r.tipEyeMm?.let { "%.1f".format(it) } ?: "-",
                rollDeg(), offPx, offPx * a.mmPerPx, a.cause ?: "-", out.started?.id ?: "-"))
        }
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
            "tip_ms=%.2f mp_ms=%.2f pitch=%s dist=%s luma=%s pair_wait_ms=%.0f box=%s".format(out.tipMs, f.mediapipeMs,
                out.m.pitchDeg?.let { "%.1f".format(it) }, out.m.distMm?.let { "%.0f".format(it) },
                out.m.faceLuma?.let { "%.0f".format(it) }, (SystemClock.elapsedRealtimeNanos() - f.tNs) / 1e6,
                out.tip?.let { "%.0f,%.0f,%.0f,%.0f".format(it.x1, it.y1, it.x2, it.y2) }))
        val now = SystemClock.elapsedRealtimeNanos()
        val alertText = speaking?.takeIf { out.m.tMs < it.second }?.let { r.text(it.first) } ?: "-"
        val text = synchronized(recent) {
            recent.addLast(now to f.mediapipeMs)
            while (now - recent.first().first > 1_000_000_000L) recent.removeFirst()
            val ms = recent.map { it.second }.sorted()
            "${out.state}\n$alertText\n" +
                "%s  %s  MP %d Hz %.1f ms  tip %s%s".format(
                    pipeline?.delegate ?: "?", cameraMode, recent.size, ms[ms.size / 2], if (out.tip != null) "yes" else "no",
                    if (tipProblem.isEmpty()) "" else "\n$tipProblem",
                )
        }
        overlay.show(f)
        if (out.state == GuidanceState.RESULT) {
            run = null
            val res = r.result()
            Log.i(TAG, "result $res")
            status.post { showResult(res) }
            upload(res, sessionStartedAt)
        } else {
            status.post { status.text = text }
        }
    }

    /**
     * Sends the result to the cloud in the background (off without a key: then
     * nothing changes on screen). The outcome is a line under the result.
     */
    private fun upload(res: SessionResult, startedAt: java.time.Instant) {
        try {
            ResultUploader.get(this).send(
                res, startedAt, rules.getValue("rules_version").jsonPrimitive.content,
                ResultUpload.androidModels(sise384),
            ) { s ->
                Log.i(TAG, "upload $s started_at=$startedAt at=${java.time.Instant.now()}")
                UploadStatusText.tr(s)?.let { line -> resultText.append("\n$line\n") }
            }
        } catch (e: Exception) { // never let the upload touch the session or the screen
            Log.w(TAG, "upload not started: ${e.javaClass.simpleName}")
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
         * GPU since the tip models run too: with sise and uc on the CPU, MediaPipe
         * on the GPU leaves them the cores. Test phone (Xiaomi 2506BPN68G), 30 s
         * of aiming each, CPU vs GPU twice: longest gap between guided tips
         * 948 / 1198 ms vs 67 / 200 ms, sise median 106 / 115 vs 98 / 100 ms,
         * MediaPipe 26-29 ms both (docs/notes/android-real-tip.md). Alone, CPU
         * was faster (10.8 vs 21.7 ms). Falls back to CPU if the GPU fails.
         */
        val DEFAULT_DELEGATE = Delegate.GPU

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

        /** One MediaPipe period: a tip and a face are paired only if their frames are this close. */
        val PAIR_MAX_SKEW_NS = (1e9 / MEDIAPIPE_HZ).toLong()

        /**
         * The longest a face frame waits for the uc result of its moment
         * (uc's result comes ~40-100 ms after the frame under load); then it
         * goes on without a tip.
         */
        const val PAIR_MAX_WAIT_NS = 100_000_000L

        /**
         * Eyes and tip leave the screen, and "face not visible" shows, when
         * their frame is this much older than the newest camera frame: three
         * MediaPipe periods, so one missed MediaPipe frame does not flash it,
         * plus the pairing wait the frame may have spent in the queue.
         */
        val FACE_STALE_NS = 3 * PAIR_MAX_SKEW_NS + PAIR_MAX_WAIT_NS

        /** shared/rules/<name>.json over rules.json, as make demo (DEMO_ARGS). */
        const val RULES_OVERRIDE = "demo"

        const val TAG = "IsabetRun"
    }

    /**
     * On the main thread only what must be: no more sessions, no sound, the
     * camera unbound (no new frames). The workers finish their current frame
     * and free their models on a background thread (each may wait up to a few
     * seconds), so closing the app never blocks the UI.
     */
    override fun onDestroy() {
        super.onDestroy()
        getSystemService(android.hardware.SensorManager::class.java)?.unregisterListener(gravityListener)
        val t0 = SystemClock.elapsedRealtime()
        run = null
        player.stop()
        source?.stop()
        source = null
        val p = pipeline
        val t = tips
        val pl = player
        pipeline = null
        tips = null
        Log.i(TAG, "onDestroy: camera stopped in ${SystemClock.elapsedRealtime() - t0} ms on the main thread")
        Thread({
            val c0 = SystemClock.elapsedRealtime()
            p?.close() // MediaPipe: its last result may still go to the session thread
            t?.close()
            sessionExecutor.shutdown()
            sessionExecutor.awaitTermination(3, java.util.concurrent.TimeUnit.SECONDS)
            pl.release() // after the session thread, which plays the alerts
            Log.i(TAG, "onDestroy: models and threads closed in ${SystemClock.elapsedRealtime() - c0} ms")
        }, "isabet-close").start()
    }
}
