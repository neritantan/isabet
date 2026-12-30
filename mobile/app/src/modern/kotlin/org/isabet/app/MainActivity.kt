package org.isabet.app

import android.graphics.PointF
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.FrameLayout
import androidx.camera.core.Preview
import androidx.camera.view.PreviewView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.serialization.json.jsonPrimitive
import org.isabet.app.ui.AfterDropPage
import org.isabet.app.ui.FrameGeometry
import org.isabet.app.ui.GuidanceScreen
import org.isabet.app.ui.OpeningView
import org.isabet.app.ui.UiTexts
import org.isabet.core.AimInfo
import org.isabet.core.Box
import org.isabet.core.GuidanceState
import org.isabet.core.SessionResult
import org.isabet.core.UploadStatus
import org.isabet.core.plan.AfterSession
import org.isabet.core.plan.PlanText
import org.isabet.core.plan.Today
import org.isabet.core.ui.AimLook
import org.isabet.core.ui.Backdrop
import org.isabet.core.ui.CalibrationLine
import org.isabet.core.ui.CalibrationVoice
import org.isabet.core.ui.GlowCue
import org.isabet.core.ui.FrameFacts
import org.isabet.core.ui.ResultText
import org.isabet.core.ui.Screen
import org.isabet.core.ui.ScreenBuilder
import org.isabet.core.ui.ScreenModel
import org.isabet.core.ui.Spoken
import org.isabet.core.ui.TipMove
import org.isabet.core.ui.VisionState
import kotlin.math.hypot

/**
 * "İsabet" (flavor modern, org.isabet.app.modern): the new screen
 * (docs/android-ui.md). Opening, then preparation, placement, aiming with the
 * DAMLA button, the countdown, time up and the result. [HomeActivity] opens it for one
 * session, which then starts at once; opened by itself it waits for Start. Every frame's
 * [ScreenModel] comes from the state machine's own output ([ScreenBuilder]);
 * the screen is redrawn at most [UI_PERIOD_MS] apart, at once when what it
 * says changes. Nothing technical on screen, except in vision mode ([GuidanceScreen]).
 */
class MainActivity : GuidanceActivity() {
    private lateinit var preview: PreviewView
    private lateinit var screen: GuidanceScreen
    private lateinit var after: AfterDropPage
    private lateinit var voice: Voice
    private lateinit var opening: OpeningView
    private lateinit var texts: UiTexts

    /** What belongs to one session; the session thread's, replaced at each start. */
    private class PerSession(lineMs: Map<CalibrationLine, Long> = emptyMap()) {
        val builder = ScreenBuilder()
        val glow = GlowCue()
        val calibration = CalibrationVoice(lineMs)

        /** The camera found a drop: the next frame has the DROP. */
        var dropComing = false

        /** The drop of the DROP state now is the camera's. */
        var cameraDrop = false
    }

    @Volatile private var session = PerSession()
    private lateinit var cues: CuePlayer
    private val language get() = rules.getValue("language").jsonPrimitive.content
    private val clips by lazy { CuePlayer.clips(this, language) }
    private var lastPostedNs = 0L
    private var lastPosted: ScreenModel? = null

    /** The last tip or bottle bottom the tip models saw (session px) and when: keeps the crop on it. */
    @Volatile private var lastTipTop: Pair<Float, Long>? = null

    private var result: SessionResult? = null
    private var cloud: UploadStatus? = null
    private var resultShown = false

    /** What the models see, for vision mode. */
    private val seen = VisionState(SESSION_STEP)

    /** Vision mode was on in this session (for the log). */
    @Volatile private var visionInSession = false
    override val visionUsed: Boolean get() = visionInSession

    override val previewSurface: Preview.SurfaceProvider get() = preview.surfaceProvider
    override val autoStartSession: Boolean get() = false

    /** Opened by [HomeActivity]: one session, at once, for the dose it names. */
    private val fromHome: Boolean get() = SessionIntent.fromHome(intent)
    override val retriesUploadsAtStart: Boolean get() = !fromHome
    override val demoLanguage: Boolean get() = true
    override val moreClips: Map<String, String> get() = CuePlayer.moves(clips)

    override fun clipFor(id: String, aim: AimInfo?): String = TipMove.clipFor(id, aim?.cause, aim?.dxMm ?: 0.0, clips.keys)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!fromHome) return
        // closed by the phone and opened again: not a new session, its dose may be done already
        if (savedInstanceState == null) begin() else finish()
    }

    override fun createUi(): View {
        texts = UiTexts(this, language, alerts)
        cues = CuePlayer(this, language)
        preview = PreviewView(this).apply {
            // a TextureView: the only preview that the rounded, moved crop can clip
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
        screen = GuidanceScreen(this, preview, texts, seen, onVision = { on ->
            if (on) visionInSession = true
            android.util.Log.i(TAG, "vision mode ${if (on) "on" else "off"}")
        }) { pressDrop() }
        voice = Voice(this)
        after = AfterDropPage(this, texts).apply { visibility = View.GONE }
        opening = OpeningView(this, texts) { begin() }
        val root = FrameLayout(this).also {
            it.addView(screen)
            it.addView(after)
            it.addView(opening)
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            screen.setInsets(b.top, b.bottom, b.left, b.right)
            after.setInsets(b.top, b.bottom, b.left, b.right)
            opening.setInsets(b.top, b.bottom, b.left, b.right)
            insets
        }
        return root
    }

    /** A new session, from preparation. */
    private fun begin() {
        cues.stop()
        session = PerSession(cues.lineMs)
        seen.newSession()
        visionInSession = screen.vision
        lastPosted = null
        result = null
        cloud = null
        resultShown = false
        opening.visibility = View.GONE
        after.visibility = View.GONE
        screen.visibility = View.VISIBLE
        // until the camera's first frame
        screen.show(ScreenModel(Screen.PREPARE, "LOOK_STRAIGHT", Backdrop.LAVENDER), FrameGeometry(720, 1280, mirror = true))
        startSession()
    }

    override fun onCameraFrameUi(tNs: Long) = seen.frame(tNs)

    override fun onTipUi(safe: Box?, bottle: Box?, tNs: Long, w: Int, h: Int) {
        seen.tips(safe, bottle, tNs, w, h)
        val top = safe?.y1 ?: bottle?.y2 ?: return
        lastTipTop = top.toFloat() to tNs
    }

    override fun onCameraDrop(releaseNs: Long, reportedNs: Long) {
        session.dropComing = true
        seen.drop(releaseNs, reportedNs)
    }

    /** The sentences around calibration, and the klink as the glow begins. An alert that starts ends a sound of ours. */
    private fun cues(s: PerSession, tMs: Long, out: GuidanceRun.Out, look: AimLook, voice: String?, progress: Double) {
        if (out.started != null) cues.stop()
        if (cues.ready) s.calibration.update(tMs, out.state, out.conditions, progress, voice)?.let {
            cues.say(it)
            android.util.Log.i(TAG, "cue t=$tMs ${it.clip}")
        }
        if (s.glow.update(tMs, look, voice)) {
            cues.klink() // no vibration: it would shake the phone and its picture while the drop is awaited
            android.util.Log.i(TAG, "cue t=$tMs glow")
        }
    }

    override fun onSessionFrame(f: FaceFrame, run: GuidanceRun, out: GuidanceRun.Out) {
        val s = session
        val mc = run.machine
        fun open(blink: Double?) = if (blink == null) Float.NaN else (1 - blink).toFloat()
        seen.face(f.points, open(out.m.blinkScoreL), open(out.m.blinkScoreR), run.tipEyeMm, f.tNs)
        val t = out.m.tMs
        val a = run.aim
        val side = a?.side ?: mc.targetSide
        val eye = when (side) { 'l' -> out.m.eyeL; 'r' -> out.m.eyeR; else -> null }
        val foundNow = s.dropComing && out.state == GuidanceState.DROP
        s.dropComing = false
        s.cameraDrop = out.state == GuidanceState.DROP && (s.cameraDrop || foundNow)
        val facts = FrameFacts(
            tMs = t, state = out.state, conditions = out.conditions, started = out.started?.id, voice = voiceAt(t),
            face = out.m.face, calibration = mc.calibrationProgress(), eyeClosedMs = mc.eyeClosedElapsedMs(t),
            closeEyeMs = mc.closeEyeMs, aim = a?.let { FrameFacts.Aim(it.side, it.dxMm, it.gapMm, it.cause) },
            eyeAndScale = out.m.face && eye != null && mc.guidanceMmPerPx(out.m) != null,
            aimSide = mc.targetSide, toleranceMm = mc.tipOverEyeToleranceMm,
            cameraDrop = s.cameraDrop,
        )
        val model = s.builder.update(facts)
        cues(s, t, out, model.look, facts.voice, facts.calibration)
        if (foundNow) {
            cues.ding()
            screen.post { screen.pulse() }
            android.util.Log.i(TAG, "cue t=$t drop found")
        }
        val now = SystemClock.elapsedRealtimeNanos()
        val prev = lastPosted
        val changed = prev == null || prev.screen != model.screen || prev.look != model.look ||
            prev.messageId != model.messageId || prev.secondsLeft != model.secondsLeft || prev.drops != model.drops ||
            prev.icon != model.icon || prev.move != model.move || prev.dropSeen != model.dropSeen || out.state == GuidanceState.RESULT
        if (changed) {
            // what the screen says, for checking against the voice and the state in the run log
            android.util.Log.i(TAG, "ui t=%d state=%s screen=%s look=%s msg=%s voice=%s side=%s drops=%d secs=%d".format(
                t, out.state, model.screen, model.look, model.messageId ?: "-", facts.voice ?: "-",
                model.targetEye ?: "-", model.drops, model.secondsLeft))
        }
        if (!changed && now - lastPostedNs < UI_PERIOD_MS * 1_000_000) return
        lastPosted = model
        lastPostedNs = now
        val g = geometry(f, eye, side, out.tip, now)
        screen.post { if (!resultShown) screen.show(model, g) }
    }

    /** The target eye, its half width (eye corners) and the tip, in the session frame's px. */
    private fun geometry(f: FaceFrame, eye: org.isabet.core.Point?, side: Char?, tip: Box?, now: Long): FrameGeometry {
        val p = f.points
        var half = 0f
        if (p != null && side != null) {
            val (i, j) = if (side == 'r') 33 to 133 else 362 to 263
            if (p.size > 2 * maxOf(i, j) + 1) {
                half = hypot((p[2 * i] - p[2 * j]) * f.width, (p[2 * i + 1] - p[2 * j + 1]) * f.height) / 2
            }
        }
        val top = tip?.y1?.toFloat() ?: lastTipTop?.takeIf { now - it.second < CROP_TIP_KEEP_NS }?.first
        return FrameGeometry(
            f.width, f.height, mirror = true,
            eye = eye?.let { PointF(it.x.toFloat(), it.y.toFloat()) }, eyeHalfW = half,
            tipCentre = tip?.let { PointF(it.centre.x.toFloat(), it.centre.y.toFloat()) }, tipTop = top,
        )
    }

    override fun onSessionResult(res: SessionResult, run: GuidanceRun) {
        // "Süre doldu" stays while its clip plays, then the result
        val wait = player.durationsMs["TIME_UP"] ?: 0L
        screen.post {
            record(res)
            result = res
            screen.postDelayed({ showResult() }, wait + 300)
        }
    }

    /** Writes the drop down, and the dose it was for as done. */
    private fun record(res: SessionResult) {
        if (res.dropCount == 0) return
        val now = Plans.now().toInstant()
        val dose = SessionIntent.dose(intent)
        Plans.get(this).update { b ->
            b.dropAt(now).let { if (AfterSession.of(res, dose) == AfterSession.DONE) it.markDone(dose!!, now) else it }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cues.stop()
        cues.release()
    }

    /** What the session means for its dose ([AfterSession]), then OK back to Today. */
    private fun showResult() {
        val r = result ?: return
        resultShown = true
        after.showCloud(ResultText.cloud(cloud))
        val dose = SessionIntent.dose(intent)
        if (AfterSession.of(r, dose) == AfterSession.ASK) {
            after.ask(voice.text(Spoken.MARK_DONE), PlanText.eyeAndTime(dose!!), onYes = {
                Plans.get(this).update { it.markDone(dose, Plans.now().toInstant()) }
                showDone(counted = true, Spoken.WELL_DONE)
            }, onNo = { leave() })
            voice.say(Spoken.MARK_DONE)
        } else {
            showDone(r.dropCount > 0, if (r.dropCount > 0) Spoken.wellDone(r.dropCount, AfterSession.eye(r)) else null)
        }
        screen.visibility = View.GONE
        after.visibility = View.VISIBLE
    }

    private fun showDone(counted: Boolean, say: Spoken?) {
        val now = Plans.now()
        after.done(counted, PlanText.next(Today.of(Plans.get(this).book, now), now.toLocalDate())) { leave() }
        if (say != null) voice.say(say) else voice.stop()
    }

    /** Back to Today; opened by itself, back to its own opening screen. */
    private fun leave() {
        voice.stop()
        if (fromHome) return finish()
        after.visibility = View.GONE
        opening.visibility = View.VISIBLE
    }

    override fun onStart() {
        super.onStart()
        DoseAlarm.sessionBegins(this)
    }

    override fun onStop() {
        super.onStop()
        DoseAlarm.sessionEnds(this)
        voice.stop()
    }

    override fun onUpload(status: UploadStatus) {
        cloud = status
        if (resultShown) after.showCloud(ResultText.cloud(status))
    }

    companion object {
        /** The screen is redrawn at most this often when nothing it says changes (dial ~10 Hz). */
        const val UI_PERIOD_MS = 100L

        /** The crop follows the last bottle tip this long after it is gone. */
        const val CROP_TIP_KEEP_NS = 1_000_000_000L
    }
}
