package org.isabet.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Preview
import com.google.mediapipe.tasks.core.Delegate
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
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
import org.isabet.core.AimInfo
import org.isabet.core.Box
import org.isabet.core.Point
import org.isabet.core.drop.DropFinder
import org.isabet.core.drop.DropGate
import org.isabet.core.drop.DropGone
import org.isabet.core.drop.DropMode
import org.isabet.core.drop.DropTrial
import org.isabet.core.drop.DropWorker
import org.isabet.core.drop.FinderLoad
import org.isabet.core.drop.GoneFinder
import org.isabet.core.drop.GoneSearch
import org.isabet.core.drop.GreyStrip
import org.isabet.core.drop.TrackedGoneFinder
import org.isabet.core.tip.RgbaImage
import org.isabet.core.tip.Tip
import org.isabet.core.tip.TipFilter
import org.isabet.core.tip.TipFilterSettings
import org.isabet.core.tip.TipTrack
import org.isabet.core.tip.BoxState
import org.isabet.core.tip.FacePairQueue
import org.isabet.core.GuidanceState
import org.isabet.core.SessionResult
import org.isabet.core.UploadStatus
import org.isabet.core.ResultUpload
import org.isabet.core.SharedFiles
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * The guidance session, shared by both apps (flavors "classic" and "modern";
 * each has its own screen, a MainActivity subclassing this). Here: the front camera in portrait at
 * the highest rate that really delivers (60 fps, else 30; measured from frame
 * timestamps, [AdaptiveSource]), FaceLandmarker at ~30 Hz whatever the camera
 * rate ([FramePipeline]) and the real-bottle tip models ([TipPipeline]: sise at
 * ~10 Hz, uc on every frame it keeps up with). Each MediaPipe frame goes through measures,
 * the tip of the same moment ([TipTrack], at most one MediaPipe period apart;
 * else no tip) and the :core session, whose alert sounds play from shared/audio.
 * The session never aims with an old eye position (it only has this frame's)
 * and says so after rules' face_lost tolerance. DAMLA ([pressDrop]) sends DROP
 * (space on PC). At RESULT the result goes to the cloud ([ResultUploader]).
 * Rules: rules.json with shared/rules/demo.json over it, as make demo; its
 * language only where the flavor asks for it ([demoLanguage]).
 *
 * The delegate is [DEFAULT_DELEGATE] unless the launch intent says otherwise:
 * `adb shell am start -n org.isabet.app/.MainActivity --es delegate CPU`.
 * Camera rates to try, in order: `--es fps 60,30` (default [DEFAULT_FPS]);
 * `--es fps 30` is the 30 fps mode, same code.
 * Tip: the real-bottle models only (staged by the build; without them the
 * screen says so and there is no tip). No green ring, not even as a fallback.
 * `--ei sise_threads 2 --ei uc_threads 2 --es ms_bind none|high|mid` for MindSpore.
 */
abstract class GuidanceActivity : ComponentActivity() {
    // ---- what a flavor's screen provides (src/classic, src/modern) ----

    /** Builds the screen (called once in onCreate, before the camera starts). */
    protected abstract fun createUi(): View

    /** Where the camera preview goes (a PreviewView of the screen). */
    protected abstract val previewSurface: Preview.SurfaceProvider

    /** Main thread canvas time of the screen's last frame, ms (run log draw_ms). */
    protected open val drawMs: Double get() = 0.0

    /** Start a session at once (classic), or wait for the screen to call [startSession] (modern). */
    protected open val autoStartSession: Boolean get() = true

    /** Try the results kept from before as this opens; modern does it on its home screen, so not during a session. */
    protected open val retriesUploadsAtStart: Boolean get() = true

    /** Take the language of demo.json (modern), or keep rules.json's (classic). Read while the class is built: a constant. */
    protected open val demoLanguage: Boolean get() = false

    /** Further clips of shared/audio/<language>: name -> file. None: every alert plays its own sound (classic). */
    protected open val moreClips: Map<String, String> get() = emptyMap()

    /** Session thread: the clip that alert [id] plays, its own or one of [moreClips]. */
    protected open fun clipFor(id: String, aim: AimInfo?): String = id

    /** Session thread: the CAMERA found a drop and it counted; the next frame carries the DROP. */
    protected open fun onCameraDrop(releaseNs: Long, reportedNs: Long) {}

    /** Vision mode was on in this session; null: this screen has none, and no line about the drop finder is logged. */
    protected open val visionUsed: Boolean? get() = null

    /** Camera thread: a camera frame arrived (for redrawing what goes stale). */
    protected open fun onCameraFrameUi(tNs: Long) {}

    /** uc thread: the filtered tip and the bottle of the frame at [tNs], session pixels ([w] x [h]). */
    protected open fun onTipUi(safe: Box?, bottle: Box?, tNs: Long, w: Int, h: Int) {}

    /** Session thread: one frame went through the session (also the RESULT frame, before [onSessionResult]). */
    protected abstract fun onSessionFrame(f: FaceFrame, run: GuidanceRun, out: GuidanceRun.Out)

    /** Session thread: the session ended with [res]; the run is over. The upload starts right after. */
    protected abstract fun onSessionResult(res: SessionResult, run: GuidanceRun)

    /** Main thread: the cloud's answer for the last result (DISABLED without a key). */
    protected abstract fun onUpload(status: UploadStatus)

    protected lateinit var player: AlertPlayer
        private set
    protected val rules = if (demoLanguage) SharedFiles.rules(RULES_OVERRIDE) else SharedFiles.rulesInOwnLanguage(RULES_OVERRIDE)

    /** When the current session started (result.json started_at). */
    @Volatile private var sessionStartedAt: java.time.Instant = java.time.Instant.now()

    /** The 640 x 384 sise runs (result.json models; set when the tip models load). */
    @Volatile private var sise384 = false
    protected val alerts = SharedFiles.alerts()
    @Volatile private var run: GuidanceRun? = null
    private var lastState: GuidanceState? = null
    @Volatile private var speaking: Pair<String, Long>? = null // alert id, ends at t_ms

    /** The alert clip playing at session time [tMs], or null. */
    protected fun voiceAt(tMs: Long): String? = speaking?.takeIf { tMs < it.second }?.first
    /** The session thread: pairing queue, state machine, alerts; never blocks. */
    private val sessionExecutor: java.util.concurrent.ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    /** Face frames waiting for their uc result (session thread only). */
    private val pairQueue = FacePairQueue<FaceFrame>(PAIR_MAX_WAIT_NS)
    /** The time a drain is scheduled for (session thread only). */
    private var drainAtNs = Long.MIN_VALUE
    private var source: FrameSource? = null
    protected var pipeline: FramePipeline? = null
        private set
    @Volatile protected var cameraMode = "?"
        private set
    private var rowScratch: IntArray? = null // MediaPipe thread only
    /** Camera frame size (upright), from the frames. */
    @Volatile private var frameW = 720
    @Volatile private var frameH = 1280
    @Volatile private var tips: TipPipeline? = null
    private val tipTrack = TipTrack()
    private val tipFilterSettings: TipFilterSettings by lazy { filterSettings() }
    /** uc thread only. */
    private val tipFilter by lazy { TipFilter(tipFilterSettings) }
    private lateinit var stats: TipStats

    // ---- the falling drop (:core drop), the same for both flavors ----
    /** Its image step runs on OpenCV, or in Kotlin when the library does not load. */
    private val finder = DropFinder(background = OpenCvBackground::orKotlin)
    /**
     * The second way to find drops runs instead of [finder]: in trial mode with
     * `--es drop_finder gone` (version 2) or `track` (version 3), where it only writes
     * to the log, and version 3 to send DROP once [AUTOMATIC_DROP] is on. Null when
     * neither runs. Asked for on the drop thread or in [DropWorker.here] only.
     */
    private val goneFinder: GoneSearch? by lazy {
        val trial = dropTrial != null
        val asked = intent.getStringExtra("drop_finder")
        when {
            DropMode.trackRuns(trial, AUTOMATIC_DROP, asked) -> TrackedGoneFinder(correlation = OpenCvCorrelation::orKotlin, background = OpenCvBackground::orKotlin).also { Log.i(DROP_TAG, "drop_finder track: it runs") }
            DropMode.goneRuns(trial, asked) -> GoneFinder(background = OpenCvBackground::orKotlin).also { Log.i(DROP_TAG, "drop_finder gone: it runs") }
            else -> null
        }
    }
    /** Drop thread: the work with camera frames since the last tip, for the timing line. */
    private val frameWork = FrameWork()
    private class FrameWork {
        var frames = 0
        var ns = 0L
        var traced = 0
        var motions = 0

        fun add(ns: Long, traced: Int, motions: Int) {
            frames++
            this.ns += ns
            this.traced += traced
            this.motions += motions
        }

        fun clear() {
            frames = 0
            ns = 0
            traced = 0
            motions = 0
        }
    }

    /** A filtered tip on its way to the finder; [tNs] is the tip's own frame. */
    private class DropTip(val tNs: Long, val tip: Point, val bottle: Box)

    /** The finder's time per camera frame and its skipped tips, for one line at the end of a session. */
    private val finderLoad = FinderLoad()

    /** The one thread for the finder. An error there turns automatic detection off for the session; the button stays. */
    private val dropWorker = DropWorker<DropTip>(
        DROP_MAX_WAITING,
        work = ::lookForDrop,
        reset = { goneFinder?.reset() ?: finder.reset() },
        skipped = { finderLoad.skippedTip(); stripRecorder?.skipped(it.tNs, it.tip, it.bottle) },
        failed = { Log.e(DROP_TAG, "drop finder failed: automatic detection is off for this session", it) },
    )
    /** Camera and button share it, so one drop counts once (session thread only). */
    private val dropGate = DropGate(rules.getValue("drop").jsonObject.getValue("window_ms").jsonPrimitive.long)
    /** `--ez drop_trial true`: only log what the finder and the button report, send no DROP. */
    /** Trial mode with `--ez drop_record true`: what the finder is given, to a file (see [StripRecorder]). */
    private val stripRecorder: StripRecorder? by lazy {
        if (dropTrial == null || !intent.getBooleanExtra("drop_record", false)) return@lazy null
        val name = "strips_" + java.time.LocalDateTime.now().toString().replace(':', '-').substringBefore('.') + ".bin"
        StripRecorder(java.io.File(getExternalFilesDir("drop_strips"), name)).also { Log.i(DROP_TAG, "strip recording to ${it.file}") }
    }
    private val dropTrial: DropTrial? by lazy {
        if (intent.getBooleanExtra("drop_trial", false)) DropTrial { Log.i(DROP_TAG, it) } else null
    }
    /** Whether strips are cut and tips handed on at all: the one place both sides ask. */
    private val finderOn: Boolean by lazy { DropMode.finderRuns(dropTrial != null, AUTOMATIC_DROP) }
    /** uc's newest tip before the safety filter, camera pixels. */
    @Volatile private var rawTip: Point? = null
    /** Eye centres of the last session frame, camera pixels (trial log only). */
    @Volatile private var eyes: List<Point> = emptyList()
    /** The session is in AIMING (written on the session thread). */
    @Volatile private var aiming = false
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
    @Volatile protected var tipProblem = ""
        private set

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera() else finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // the cloud client: takes a pushed settings file, retries kept results; off without a key
        if (retriesUploadsAtStart) ResultUploader.get(this).start()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        stats = TipStats(this, tipFilterSettings.maxGapMs)
        val sounds = alerts.associate { it.getValue("id").jsonPrimitive.content to it.getValue("audio").jsonPrimitive.content }
        player = AlertPlayer(this, sounds + moreClips, rules.getValue("language").jsonPrimitive.content)
        setContentView(createUi())
        getSystemService(android.hardware.SensorManager::class.java)?.let { sm ->
            sm.getDefaultSensor(android.hardware.Sensor.TYPE_GRAVITY)?.let {
                sm.registerListener(gravityListener, it, android.hardware.SensorManager.SENSOR_DELAY_UI)
            } ?: Log.w(TAG, "no gravity sensor: roll_deg will be NaN")
        }
        volumeControlStream = android.media.AudioManager.STREAM_MUSIC // volume keys set the alert level
        // loads OpenCV on the drop thread, before the first drop
        if (dropTrial != null || AUTOMATIC_DROP) dropWorker.run { goneFinder?.prepare() ?: finder.prepare() }
        if (autoStartSession) startSession()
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
            make = { req -> CameraXSource(this, this, req, previewSurface, poolSize = 8) },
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
                onCameraFrameUi(frame.tNs)
                val tip = rawTip
                if (finderOn && dropWorker.working && aiming && tip != null) dropWorker.here { // copies, so before the frame is handed on
                    val strip = GreyStrip.cut(RgbaImage(frame.buffer, frame.width, frame.height), tip, frame.tNs)
                    giveStrip(strip, gravity)
                }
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
                    r.tip?.let { rawTip = Point(it.x, it.y) }
                    findDrop(r, safe)
                    tipTrack.add(TipTrack.Entry(r.tNs, safe, r.bottle))
                    post { pairQueue.onResult(r.tNs); drain() } // after the add: a released face finds it
                    // the frame size the session sees (FaceFrame), as the landmarks
                    onTipUi(safe?.box?.let(::scaled), r.bottle?.let(::scaled), r.tNs,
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

    /** A new session: a fresh state machine and alert timing (the screen shows its own first step). */
    protected fun startSession() {
        val next = GuidanceRun(
            rules, alerts, player.durationsMs, tipFilterSettings.eyeMaxDistanceMm, ::clipFor,
        )
        sessionExecutor.execute { // on the session thread, between frames
            player.stop()
            lastState = null
            speaking = null
            dropGate.reset()
            setAiming(false)
            dropWorker.newSession()
            dropWorker.run { finderLoad.reset() }
            sessionStartedAt = java.time.Instant.now()
            run = next
        }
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
        eyes = listOfNotNull(out.m.eyeL, out.m.eyeR).map { Point(it.x * st, it.y * st) }
        dropGate.state(f.tMs, out.state)
        setAiming(out.state == GuidanceState.AIMING)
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
            val clip = out.clip ?: it.id
            player.play(it, clip)
            speaking = it.id to it.tMs + (player.durationsMs[clip] ?: 0)
            Log.i(TAG, "alert t=%.1f %s%s%s".format(it.tMs / 1000.0, it.id, if (clip == it.id) "" else " clip=$clip", it.interrupted?.let { x -> " (cut $x)" } ?: ""))
        }
        if (out.state != lastState) {
            Log.i(TAG, "state t=%.1f %s".format(out.m.tMs / 1000.0, out.state))
            lastState = out.state
        }
        Log.i(TAG, "run t=${out.m.tMs} state=${out.state} face=${out.m.face} tip=${out.tip != null} " +
            "prep_ms=%.2f session_ms=%.2f draw_ms=%.2f ".format(f.prepMs, sessionMs(t0), drawMs) +
            "tip_ms=%.2f mp_ms=%.2f pitch=%s dist=%s luma=%s pair_wait_ms=%.0f box=%s".format(out.tipMs, f.mediapipeMs,
                out.m.pitchDeg?.let { "%.1f".format(it) }, out.m.distMm?.let { "%.0f".format(it) },
                out.m.faceLuma?.let { "%.0f".format(it) }, (SystemClock.elapsedRealtimeNanos() - f.tNs) / 1e6,
                out.tip?.let { "%.0f,%.0f,%.0f,%.0f".format(it.x1, it.y1, it.x2, it.y2) }))
        onSessionFrame(f, r, out)
        if (out.state == GuidanceState.RESULT) {
            run = null
            val res = r.result()
            Log.i(TAG, "result $res")
            // the finder's cost in normal use; it only works while aiming, so all of it is in by now
            visionUsed?.let { Log.i(DROP_TAG, "drop finder: ${finderLoad.line()} working=${dropWorker.working} vision_mode=${if (it) "yes" else "no"}") }
            onSessionResult(res, r) // the screen first: the upload's answer comes after it
            upload(res, sessionStartedAt)
        }
    }

    /** The user pressed DAMLA: a DROP event for the next frame, unless the camera just reported the same drop. */
    protected fun pressDrop() {
        val now = SystemClock.elapsedRealtimeNanos()
        Log.i(TAG, "DAMLA pressed")
        dropTrial?.let { return it.button(now) }
        post {
            val r = run ?: return@post
            if (dropGate.button(now / 1_000_000) != null) r.drop()
        }
    }

    /** Session thread. The finder starts empty each time AIMING begins. */
    private fun setAiming(on: Boolean) {
        if (on == aiming) return
        aiming = on
        // a drop is decided some 0.3 s after it fell: what is still open is decided before all is forgotten
        if (!on) dropWorker.run { goneFinder?.let { report(it.flush()) } }
        dropWorker.reset()
    }

    /** Camera thread: it only leaves the strip. What a finder does with it, if anything, runs on the drop thread. */
    private fun giveStrip(strip: GreyStrip, g: FloatArray) {
        val f = goneFinder
        if (f == null) finder.onStrip(strip)
        val work = f?.offer(strip)
        if (work == null) {
            stripRecorder?.strip(strip, g)
            return
        }
        val taken = dropWorker.beside(skipped = { stripRecorder?.strip(strip, g) }) {
            stripRecorder?.strip(strip, g) // here, so that the file has the finder's order of strips and tips
            finderLoad.frame()
            val t0 = System.nanoTime()
            val drops = work()
            val ns = System.nanoTime() - t0
            finderLoad.add(ns)
            frameWork.add(ns, f.framesTraced, f.motions)
            report(drops)
        }
        if (!taken) Log.w(DROP_TAG, "drop thread behind, queue emptied")
    }

    /** uc thread: hands a filtered tip to the drop thread, or the news that the frame has none. */
    private fun findDrop(r: TipRun, safe: Tip?) {
        val bottle = r.bottle
        // The finder runs only in trial mode for now (Enes decides when it may send DROP).
        if (!finderOn) return
        if (!aiming) return
        if (safe == null || bottle == null) {
            dropWorker.run { goneFinder?.let { f -> if (!f.stripsAreTimer) report(f.onNoTip(r.tNs)) } }
            return
        }
        if (!dropWorker.offer(DropTip(r.tNs, Point(safe.x, safe.y), bottle))) {
            Log.w(DROP_TAG, "drop thread behind, queue emptied")
        }
    }

    /** Drop thread. */
    private fun lookForDrop(t: DropTip) {
        val t0 = System.nanoTime()
        stripRecorder?.tip(t.tNs, t.tip, t.bottle)
        goneFinder?.let { f ->
            val drops = f.onTip(t.tNs, t.tip, t.bottle)
            finderLoad.add(System.nanoTime() - t0)
            val w = frameWork
            val frames = if (f.stripsAreTimer) w.frames else f.framesLooked
            dropTrial?.timing(SystemClock.elapsedRealtimeNanos(), f.fps, frames, (w.ns + System.nanoTime() - t0) / 1e6, w.traced + f.framesTraced, w.motions + f.motions)
            w.clear()
            return report(drops)
        }
        val fall = finder.onTip(t.tNs, t.tip, t.bottle)
        val now = SystemClock.elapsedRealtimeNanos()
        val trial = dropTrial
        trial?.timing(now, finder.fps, finder.framesLooked, (System.nanoTime() - t0) / 1e6)
        when {
            fall == null -> {}
            trial != null -> trial.found(now, fall, eyes)
            AUTOMATIC_DROP -> sendDrop(fall.releaseNs, now)
            else -> {}
        }
    }

    /** Drop thread: what [goneFinder] found, to the log in trial mode; else a DROP each, if [AUTOMATIC_DROP]. */
    private fun report(drops: List<DropGone>) {
        val now = SystemClock.elapsedRealtimeNanos()
        val trial = dropTrial
        for (d in drops) {
            if (trial != null) trial.gone(now, d) else if (AUTOMATIC_DROP) sendDrop(d.releaseNs, now)
        }
    }

    /** A drop the camera saw, let go at [releaseNs]: a DROP event if it was in AIMING and is not known yet. */
    private fun sendDrop(releaseNs: Long, nowNs: Long) = post {
        val r = run ?: return@post
        val counts = dropGate.automatic(releaseNs / 1_000_000, nowNs / 1_000_000) != null
        Log.i(DROP_TAG, "automatic drop: release_ms=%.1f reported_ms=%.1f %s".format(releaseNs / 1e6, nowNs / 1e6, if (counts) "DROP sent" else "not counted: known already or not in AIMING"))
        if (counts) {
            r.drop()
            onCameraDrop(releaseNs, nowNs)
        }
    }

    /**
     * Sends the result to the cloud in the background (off without a key).
     * The outcome goes to [onUpload] on the main thread.
     */
    private fun upload(res: SessionResult, startedAt: java.time.Instant) {
        try {
            ResultUploader.get(this).send(
                res, startedAt, rules.getValue("rules_version").jsonPrimitive.content,
                ResultUpload.androidModels(sise384),
            ) { s ->
                Log.i(TAG, "upload $s started_at=$startedAt at=${java.time.Instant.now()}")
                onUpload(s)
            }
        } catch (e: Exception) { // never let the upload touch the session or the screen
            Log.w(TAG, "upload not started: ${e.javaClass.simpleName}")
        }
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
        const val DROP_TAG = "IsabetDrop"

        /**
         * Whether a fall the camera finds sends DROP. On: outside trial mode version 3
         * finds the drop and sends DROP; the DAMLA button stays as a backup, and
         * [DropGate] counts a press and a camera report on the same drop once. Trial
         * mode (`--ez drop_trial true`) still only logs and sends nothing. Turned on by
         * Enes after exam3 (20/20, 0 false alarms) and the live trial on the phone.
         */
        const val AUTOMATIC_DROP = true

        /** This many tips waiting for the drop thread (~40 ms apart): it is behind. */
        const val DROP_MAX_WAITING = 3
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
            dropWorker.close() // after uc and the session, which give it work
            if (dropTrial != null) stripRecorder?.close()
            pl.release() // after the session thread, which plays the alerts
            Log.i(TAG, "onDestroy: models and threads closed in ${SystemClock.elapsedRealtime() - c0} ms")
        }, "isabet-close").start()
    }
}
