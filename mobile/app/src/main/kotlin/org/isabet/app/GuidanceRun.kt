package org.isabet.app

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.isabet.core.AimInfo
import org.isabet.core.Box
import org.isabet.core.Event
import org.isabet.core.FrameMeasures
import org.isabet.core.GuidanceMachine
import org.isabet.core.GuidanceState
import org.isabet.core.Measures
import org.isabet.core.Scale
import org.isabet.core.Session
import org.isabet.core.SessionResult
import org.isabet.core.Started
import org.isabet.core.tip.EyeGate
import org.isabet.core.tip.TipFilterSettings
import java.util.concurrent.atomic.AtomicInteger

/**
 * One guidance session over the analysed frames, as the PC Session.process:
 * measures -> tip -> state machine -> alert manager. The tip is the real-bottle
 * model's (given to [process], paired with this frame and filtered by the
 * caller), used only near this frame's eyes ([EyeGate]). There is no
 * fake-marker (green ring) tip in the app.
 * Frames come in order on MediaPipe's result thread; [drop] may be called from
 * the UI thread and is sent with the next frame, as space on PC.
 */
class GuidanceRun(
    private val rules: JsonObject,
    private val alerts: List<JsonObject>,
    private val durationsMs: Map<String, Long>,
    /** The model tip's eye-region rule ([EyeGate]). */
    private val eyeMaxDistanceMm: Double = TipFilterSettings().eyeMaxDistanceMm,
    /** Which clip an alert plays, from the aim on the frame where it starts; [durationsMs] has its length. */
    private val clipFor: (String, AimInfo?) -> String = { id, _ -> id },
) {
    private val session = Session(rules, alerts, durationsMs, mirrored = false, clipMs = ::startClip)

    /** This frame's measures and tip, for [startClip]. */
    private var now: Pair<FrameMeasures, Box?>? = null

    /** The clip of the alert that started last. */
    private var clip = ""

    /** The alert manager starts [id] on this frame: chooses its clip and says how long that is. */
    private fun startClip(id: String): Long {
        clip = clipFor(id, now?.let { (m, tip) -> session.machine.aimInfo(m, tip) })
        return durationsMs.getValue(clip)
    }
    private var t0: Long? = null
    private var i = 0
    private val drops = AtomicInteger() // not sent yet

    /** The last frame's model tip was dropped by the eye-region rule. */
    var tipFarFromEye = false
        private set

    /** The last frame's aim geometry for the tip that reached the guidance (null: none). */
    var aim: AimInfo? = null
        private set

    /** The last frame's model tip to the nearer eye, mm (null: no tip, eyes or scale). */
    var tipEyeMm: Double? = null
        private set

    data class Out(
        val m: FrameMeasures,
        val tip: Box?,
        val state: GuidanceState,
        val started: Started?,
        val events: List<Event>,
        val tipMs: Double,
        /** The state machine's conditions on this frame (alert ids). */
        val conditions: List<String> = emptyList(),
        /** The clip of [started]: the alert's id, or one of its own ([clipFor]). */
        val clip: String? = null,
    )

    /** The session's state machine, for the screen's read-only getters. */
    val machine: GuidanceMachine get() = session.machine

    /** A drop, from the button or the camera: a DROP with the next frame, whatever the state. */
    fun drop() {
        drops.incrementAndGet()
    }

    /**
     * [modelTip]: the model's tip box for this frame, in [f]'s pixels, or null
     * (no tip, or none from the same moment).
     */
    fun process(f: FaceFrame, modelTip: Box? = null): Out {
        val t = f.tMs - (t0 ?: f.tMs.also { t0 = it })
        val pts = f.points?.let { p -> DoubleArray(p.size) { k -> p[k].toDouble() * if (k % 2 == 0) f.width else f.height } }
        val fPx = Scale.focalForFrame(PHONE_FRONT_F_PX, PHONE_FRONT_F_LONG_EDGE_PX, f.width, f.height)
        val luma = if (pts != null && f.argb != null) Measures.faceLuma(f.argb, f.width, f.height, pts) else null
        val m = Measures.frame(t, i++, pts, f.blendshapes, f.matrix, session.irisMm, fPx, luma)
        val c0 = System.nanoTime()
        // No aiming guidance from a tip far from this frame's eyes (or without them).
        tipEyeMm = modelTip?.let { EyeGate.distanceMm(it.centre, listOfNotNull(m.eyeL, m.eyeR), m.mmPerPx) }
        val tip = modelTip?.takeIf { tipEyeMm?.let { d -> d <= eyeMaxDistanceMm } ?: false }
        tipFarFromEye = modelTip != null && tip == null
        val tipMs = (System.nanoTime() - c0) / 1e6
        // With this frame's time: a drop reported late never turns the machine's clock back.
        val events = List(drops.getAndSet(0)) { Event("DROP", t) }
        now = m to tip
        val out = session.process(m, tip, events)
        aim = tip?.let { session.machine.aimInfo(m, it) }
        return Out(m, tip, out.step.state, out.started, events, tipMs, out.step.conditions, out.started?.let { clip })
    }

    fun result(): SessionResult = session.result()

    fun text(id: String): String = alertTexts[id] ?: id

    private val alertTexts: Map<String, String> = alerts.associate {
        it.getValue("id").jsonPrimitive.content to
            it.getValue("text").jsonObject.getValue(session.language).jsonPrimitive.content
    }

    companion object {
        /**
         * Front camera of the test phone (Xiaomi 2506BPN68G), measured with a card at
         * 1920 px on the long edge (docs/feasibility/focal.md; PC live.PHONE_FRONT_F_PX).
         */
        const val PHONE_FRONT_F_PX = 1360.7
        const val PHONE_FRONT_F_LONG_EDGE_PX = 1920.0
    }
}
