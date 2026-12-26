package org.isabet.app

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.isabet.core.Box
import org.isabet.core.Event
import org.isabet.core.FakeMarker
import org.isabet.core.FrameMeasures
import org.isabet.core.GuidanceState
import org.isabet.core.MarkerSettings
import org.isabet.core.Measures
import org.isabet.core.Scale
import org.isabet.core.Session
import org.isabet.core.SessionResult
import org.isabet.core.Started
import org.isabet.core.tip.EyeGate
import org.isabet.core.tip.TipFilterSettings

/**
 * One guidance session over the analysed frames, as the PC Session.process:
 * measures -> tip -> state machine -> alert manager. The tip is the real-bottle
 * model's (given to [process], paired with this frame by the caller), or with
 * [marker] set, the fake-marker tip found here (calibrated scale), as before.
 * Frames come in order on MediaPipe's result thread; [drop] may be called from
 * the UI thread and is sent with the next frame, as space on PC.
 */
class GuidanceRun(
    private val rules: JsonObject,
    private val alerts: List<JsonObject>,
    private val durationsMs: Map<String, Long>,
    marker: MarkerSettings?,
    /** The model tip's eye-region rule ([EyeGate]); ignored with the fake marker. */
    private val eyeMaxDistanceMm: Double = TipFilterSettings().eyeMaxDistanceMm,
) {
    private val session = Session(rules, alerts, durationsMs, mirrored = false)
    private val markerSettings = marker
    private var detector: FakeMarker? = null
    private var detectorSize = 0 to 0
    private var t0: Long? = null
    private var i = 0
    @Volatile private var dropPending = false

    /** The last frame's model tip was dropped by the eye-region rule. */
    var tipFarFromEye = false
        private set

    data class Out(
        val m: FrameMeasures,
        val tip: Box?,
        val state: GuidanceState,
        val started: Started?,
        val events: List<Event>,
        val tipMs: Double,
    )

    fun drop() {
        dropPending = true
    }

    /**
     * [modelTip]: the model's tip box for this frame, in [f]'s pixels, or null
     * (no tip, or none from the same moment); ignored with the fake marker.
     */
    fun process(f: FaceFrame, modelTip: Box? = null): Out {
        val t = f.tMs - (t0 ?: f.tMs.also { t0 = it })
        val pts = f.points?.let { p -> DoubleArray(p.size) { k -> p[k].toDouble() * if (k % 2 == 0) f.width else f.height } }
        val fPx = Scale.focalForFrame(PHONE_FRONT_F_PX, PHONE_FRONT_F_LONG_EDGE_PX, f.width, f.height)
        val luma = if (pts != null && f.argb != null) Measures.faceLuma(f.argb, f.width, f.height, pts) else null
        val m = Measures.frame(t, i++, pts, f.blendshapes, f.matrix, session.irisMm, fPx, luma)
        val c0 = System.nanoTime()
        val tip = if (markerSettings == null) {
            // No aiming guidance from a tip far from this frame's eyes (or without them).
            modelTip?.takeIf { EyeGate.allows(it.centre, listOfNotNull(m.eyeL, m.eyeR), m.mmPerPx, eyeMaxDistanceMm) }
                .also { tipFarFromEye = modelTip != null && it == null }
        } else {
            if (detectorSize != (f.width to f.height)) {
                detector = FakeMarker(markerSettings.forFrame(f.width, f.height))
                detectorSize = f.width to f.height
            }
            f.argb?.let { detector!!.detect(it, f.width, f.height, pts, session.machine.calibratedMmPerPx(m)) }
        }
        val tipMs = (System.nanoTime() - c0) / 1e6
        val events = if (dropPending) {
            dropPending = false
            listOf(Event("DROP", t))
        } else {
            emptyList()
        }
        val out = session.process(m, tip, events)
        return Out(m, tip, out.step.state, out.started, events, tipMs)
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
