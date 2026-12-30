package org.isabet.core

import kotlin.math.abs
import kotlin.math.hypot

/** Guidance states (Python guidance/state.py State). */
enum class GuidanceState { CALIBRATION, SETUP, AIMING, DROP, EYE_CLOSED, RESULT, SECOND_DRUG_WAIT }

/** The state after a frame, the conditions holding on it and the cues raised on it. */
data class Step(val tMs: Long, val state: GuidanceState, val conditions: List<String> = emptyList(), val cues: List<String> = emptyList())

data class EnteredEye(val p: Double?, val decision: String) // decision: yes | no | unsure

/** The guidance part of result.json (session_result.schema.json). */
data class SessionResult(
    val eye: String, // left | right | unknown
    val enteredEye: EnteredEye,
    val tipContact: Boolean?,
    val dropCount: Int,
    val eyeClosedS: Double?, // null: could not be measured
    val secondDrugEnabled: Boolean,
    val completed: Boolean,
    val calibrationVerified: Boolean = false,
)

/** Calibration part (a), looking straight; null: not measured. */
data class CalibBaseline(
    val pitchDeg: Double?,
    val irisPx: Double?,
    val mmPerPx: Double?,
    val faceWidthPx: Double?,
    val squintLP90: Double? = null,
    val squintRP90: Double? = null,
)

/** Calibration part (b): open-eye EAR in the drop posture. */
data class EarBaseline(val earL: Double, val earR: Double) {
    fun closedThreshold(side: Char, closedRatio: Double): Double = (if (side == 'l') earL else earR) * closedRatio
}

private class Calibration(var tiltedSince: Long? = null) {
    var ms = 0L
    var prevT: Long? = null
    val pitch = mutableListOf<Double>()
    val iris = mutableListOf<Double>()
    val mmPerPx = mutableListOf<Double>()
    val faceWidth = mutableListOf<Double>()
    val squintL = mutableListOf<Double>()
    val squintR = mutableListOf<Double>()
}

private class Usable(
    val t: Long,
    val pitch: Double?,
    val iris: Double?,
    val mm: Double?,
    val fw: Double?,
    val sqL: Double?,
    val sqR: Double?,
)

/**
 * The guidance state machine, a port of Python guidance/state.py GuidanceMachine
 * (contracts README "Guidance"). Pure logic: the only clock is FrameMeasures.tMs
 * and every value comes from rules.json. The same frames give the same states,
 * alert requests and result as Python; the shared/ scenarios check that.
 *
 * Safety: no alert asks for another drop of the same medicine; SECOND_DRUG_WAIT
 * is entered only with secondDrugEnabled and an entered-eye decision "yes";
 * TILT_HEAD_BACK is never raised on an unverified calibration baseline.
 *
 * A DROP moves AIMING to DROP, and also the SETUP that follows a face lost in
 * AIMING: the drop may have been let go before, or reported late. In the first
 * SETUP of a session, before any AIMING, it is ignored.
 *
 * `mirrored` as run.json video.mirrored: null makes the result eye unknown.
 * `eventsAvailable`: an event detector runs, so no TIP_CONTACT means false.
 */
class GuidanceMachine(
    private val r: GuidanceRules,
    val secondDrugEnabled: Boolean = false,
    private val mirrored: Boolean? = false,
    private val eventsAvailable: Boolean = true,
) {
    var state = GuidanceState.CALIBRATION
        private set
    var baseline: CalibBaseline? = null
        private set
    var earBaseline: EarBaseline? = null
        private set
    var calibrationVerified = false
        private set

    private var cal = Calibration()
    private var calStart: Long? = null // first frame, for calibration.timeout_s
    private val calAny = ArrayDeque<Usable>() // every usable calibration frame, for the timeout
    private val earWindow = ArrayDeque<Triple<Long, Double, Double>>() // (t, ear_l, ear_r) in the drop posture
    private var t: Long? = null
    private var faceLostSince: Long? = null
    private var aimSide: Char? = null // eye nearest the tip in AIMING
    private var side: Char? = null // treated eye, fixed on entering DROP
    private var backInSetup = false // AIMING was left for SETUP: a DROP counts there
    private var aimEar: EarBaseline? = null // as it was on leaving AIMING
    private var enteredAt = 0L
    private val dropPs = mutableListOf<Double>()
    private var dropCount = 0
    private var tipContact = false
    private var enteredEye: EnteredEye? = null
    private var closedMs = 0L
    private var prevClosed = false
    private var closedMeasurable = true
    private var eyeClosedS: Double? = null
    private var completed = false
    private var finished = false

    private class Out(val conditions: List<String> = emptyList(), val cues: List<String> = emptyList())

    fun step(m: FrameMeasures, tip: Box? = null, pDrop: Double? = null, events: List<Event> = emptyList()): Step {
        val tm = m.tMs
        t?.let { require(tm >= it) { "t_ms went back: $tm < $it" } }
        val dt = t?.let { tm - it } ?: 0L
        t = tm
        for (e in events) {
            if (e.kind == "TIP_CONTACT" && (state == GuidanceState.AIMING || state == GuidanceState.DROP)) tipContact = true
        }
        val out = when (state) {
            GuidanceState.CALIBRATION -> calibration(m)
            GuidanceState.SETUP -> setup(m, tip, pDrop, events)
            GuidanceState.AIMING -> aiming(m, tip, pDrop, events, dt)
            GuidanceState.DROP -> drop(m, pDrop, events)
            GuidanceState.EYE_CLOSED -> eyeClosed(m, dt)
            GuidanceState.RESULT -> result(m)
            GuidanceState.SECOND_DRUG_WAIT -> secondDrugWait(m)
        }
        return Step(tm, state, out.conditions, out.cues)
    }

    /** For the screen: calibration's face time so far, 0..1 (1 once it is accepted). Read-only. */
    fun calibrationProgress(): Double =
        if (state != GuidanceState.CALIBRATION) 1.0 else (cal.ms / r.calibrationMs).coerceIn(0.0, 1.0)

    /** For the screen: time since EYE_CLOSED began, ms, at [tMs]; null in any other state. Read-only. */
    fun eyeClosedElapsedMs(tMs: Long): Long? = if (state == GuidanceState.EYE_CLOSED) tMs - enteredAt else null

    /** For the screen: how long the eye stays closed (rules timers close_eye), ms. */
    val closeEyeMs: Long get() = r.closeEyeMs.toLong()

    /** For the screen: the eye nearest the last tip in AIMING (null before one). Read-only. */
    val targetSide: Char? get() = aimSide

    /** For the screen: the aim tolerance (rules aim.tip_over_eye_tolerance_mm). */
    val tipOverEyeToleranceMm: Double get() = r.tipOverEyeToleranceMm

    fun result(): SessionResult {
        val eye = if (mirrored == null || side == null) "unknown" else if (side == 'l') "left" else "right"
        return SessionResult(
            eye = eye,
            enteredEye = enteredEye ?: EnteredEye(null, "unsure"),
            tipContact = if (eventsAvailable || tipContact) tipContact else null,
            dropCount = dropCount,
            eyeClosedS = eyeClosedS,
            secondDrugEnabled = secondDrugEnabled,
            completed = completed,
            calibrationVerified = calibrationVerified,
        )
    }

    // ---- calibration-relative measures ----

    /** pitch_deg minus the pitch baseline; null if either is unknown. */
    fun relativePitch(m: FrameMeasures): Double? {
        val b = baseline ?: return null
        if (!finite(b.pitchDeg) || !finite(m.pitchDeg)) return null
        return m.pitchDeg!! - b.pitchDeg!!
    }

    /** mm_per_px_calib x face_width_calib / face_width; null before calibration or without a face width. */
    fun calibratedMmPerPx(m: FrameMeasures): Double? {
        val b = baseline ?: return null
        return Scale.scaledMmPerPx(b.mmPerPx, b.faceWidthPx, m.faceWidthPx)
    }

    /** The calibrated scale; else the frame's own mm_per_px. */
    fun guidanceMmPerPx(m: FrameMeasures): Double? =
        calibratedMmPerPx(m) ?: m.mmPerPx?.takeIf { finite(it) }

    private fun collectEar(m: FrameMeasures) {
        val rel = relativePitch(m)
        if (!(m.face && finite(m.earL) && finite(m.earR) && rel != null)) return
        if (rel < r.pitchMinDeg || rel > r.pitchMaxDeg) return
        earWindow.addLast(Triple(m.tMs, m.earL!!, m.earR!!))
        while (earWindow.isNotEmpty() && earWindow.first().first < m.tMs - r.earWindowMs) earWindow.removeFirst()
    }

    private fun windowEar(): EarBaseline? =
        if (earWindow.isEmpty()) null else EarBaseline(median(earWindow.map { it.second }), median(earWindow.map { it.third }))

    // ---- checks ----

    private fun visibility(m: FrameMeasures): MutableList<String> {
        if (!m.face) return mutableListOf("FACE_NOT_VISIBLE")
        val out = mutableListOf<String>()
        if (m.eyeL == null || m.eyeR == null) out.add("EYE_NOT_VISIBLE")
        if (finite(m.faceLuma) && m.faceLuma!! < r.minLuma) out.add("LOW_LIGHT")
        return out
    }

    private fun setupChecks(m: FrameMeasures): List<String> {
        val out = visibility(m)
        if (!m.face) return out
        if (finite(m.distMm)) {
            if (m.distMm!! < r.distMinMm) out.add("TOO_CLOSE") else if (m.distMm > r.distMaxMm) out.add("TOO_FAR")
        }
        val rel = relativePitch(m)
        if (rel != null) {
            // Safety: an unverified baseline may already hold the person's tilt;
            // never ask them to tilt further on it.
            if (rel < r.pitchMinDeg) {
                if (calibrationVerified) out.add("TILT_HEAD_BACK")
            } else if (rel > r.pitchMaxDeg) {
                out.add("HEAD_TILTED_TOO_FAR")
            }
        }
        return out
    }

    // ---- states ----

    /** Raw pitch off the straight-look reference; unknown pitch is not checked. */
    private fun notStraight(pitch: Double?): Boolean =
        finite(pitch) && abs(pitch!! - r.straightPitchDeg) > r.straightPitchToleranceDeg

    private fun accept(
        pitch: List<Double>, iris: List<Double>, mm: List<Double>, fw: List<Double>,
        sqL: List<Double>, sqR: List<Double>, verified: Boolean,
    ) {
        baseline = CalibBaseline(
            pitchDeg = medianOrNull(pitch),
            irisPx = medianOrNull(iris),
            mmPerPx = medianOrNull(mm),
            faceWidthPx = medianOrNull(fw),
            squintLP90 = p90OrNull(sqL),
            squintRP90 = p90OrNull(sqR),
        )
        calibrationVerified = verified
        state = GuidanceState.SETUP
    }

    private fun calibration(m: FrameMeasures): Out {
        val issues = visibility(m)
        val usable = m.face && m.eyeL != null && m.eyeR != null
        if (calStart == null) calStart = m.tMs
        if (usable) calAny.addLast(Usable(m.tMs, m.pitchDeg, m.irisPx, m.mmPerPx, m.faceWidthPx, m.squintScoreL, m.squintScoreR))
        while (calAny.isNotEmpty() && calAny.first().t <= m.tMs - r.calibrationMs) calAny.removeFirst()
        if (m.tMs - calStart!! >= r.calibrationTimeoutMs && calAny.isNotEmpty()) {
            // Timed out: accept the last duration_s as it is, not verified.
            fun col(f: (Usable) -> Double?) = calAny.mapNotNull(f).filter { it.isFinite() }
            accept(col { it.pitch }, col { it.iris }, col { it.mm }, col { it.fw }, col { it.sqL }, col { it.sqR }, verified = false)
            return Out()
        }
        val c = cal
        if (usable && notStraight(m.pitchDeg)) {
            // Left out of the baseline and of the time sum; a run of them lasting
            // reset_after_ms restarts calibration.
            if (c.tiltedSince == null) c.tiltedSince = m.tMs
            c.prevT = null
            if (m.tMs - c.tiltedSince!! >= r.calibrationResetAfterMs) cal = Calibration(tiltedSince = c.tiltedSince)
            return Out(issues + "LOOK_STRAIGHT")
        }
        c.tiltedSince = null // any other frame ends the run
        if (usable) {
            c.prevT?.let { c.ms += m.tMs - it }
            c.prevT = m.tMs
            for ((values, v) in listOf(
                c.pitch to m.pitchDeg, c.iris to m.irisPx, c.mmPerPx to m.mmPerPx,
                c.faceWidth to m.faceWidthPx, c.squintL to m.squintScoreL, c.squintR to m.squintScoreR,
            )) {
                if (finite(v)) values.add(v!!)
            }
        } else {
            c.prevT = null // only continuous face-visible time counts
        }
        if (c.ms >= r.calibrationMs) {
            accept(c.pitch, c.iris, c.mmPerPx, c.faceWidth, c.squintL, c.squintR, verified = true)
            return Out()
        }
        return Out(issues)
    }

    private fun setup(m: FrameMeasures, tip: Box?, pDrop: Double?, events: List<Event>): Out {
        // Not the EAR of this SETUP: after a drop the eye may be closing.
        if (backInSetup && events.any { it.kind == "DROP" }) return enterDrop(m, pDrop, events, aimEar)
        collectEar(m)
        val issues = setupChecks(m)
        if (issues.isNotEmpty()) return Out(issues)
        if (tip == null) return Out(listOf("BOTTLE_NOT_VISIBLE"))
        state = GuidanceState.AIMING
        faceLostSince = null
        aimSide = null
        return Out()
    }

    /**
     * For logging: the aim geometry [aiming] would use for this frame and tip
     * (the same eye and scale), and which rule it would trip. Null without a
     * face, a tip or a scale. Signed dx: tip.x - eye.x in image pixels (frame
     * x to the right), in mm; gap: eye.y - tip.y, mm (below the eye < 0).
     */
    fun aimInfo(m: FrameMeasures, tip: Box?): AimInfo? {
        val (side, eye) = nearestEye(m, tip) ?: return null
        val scale = guidanceMmPerPx(m) ?: return null
        val c = tip!!.centre
        val (dx, gap) = Aim.offsetsMm(c, eye, scale)
        val cause = when {
            Aim.tooClose(dx, gap, r.tipTooCloseMm) -> "too_close"
            !Aim.notOverEye(dx, gap, r.tipOverEyeToleranceMm, r.tipTooCloseMm) -> null
            gap < 0 -> "below"
            else -> "dx"
        }
        return AimInfo(side, (c.x - eye.x) * scale, gap, Aim.distanceMm(dx, gap), eye, scale, cause)
    }

    /** (side, eye centre) nearest the tip centre, or null; ties: left first. */
    private fun nearestEye(m: FrameMeasures, tip: Box?): Pair<Char, Point>? {
        if (!m.face || tip == null) return null
        val c = tip.centre
        val eyes = listOfNotNull(m.eyeL?.let { 'l' to it }, m.eyeR?.let { 'r' to it })
        return eyes.minByOrNull { (_, e) -> hypot(c.x - e.x, c.y - e.y) }
    }

    private fun aiming(m: FrameMeasures, tip: Box?, pDrop: Double?, events: List<Event>, dt: Long): Out {
        val nearest = nearestEye(m, tip)
        if (nearest != null) aimSide = nearest.first
        collectEar(m)
        if (events.any { it.kind == "SQUEEZE" || it.kind == "DROP" }) return enterDrop(m, pDrop, events, windowEar())
        if (!m.face) {
            if (faceLostSince == null) faceLostSince = m.tMs
            if (m.tMs - faceLostSince!! >= r.faceLostToleranceMs) {
                state = GuidanceState.SETUP
                backInSetup = true
                aimEar = windowEar()
                return Out(setupChecks(m))
            }
            return Out()
        }
        faceLostSince = null
        val scale = guidanceMmPerPx(m)
        if (nearest == null || scale == null) return Out()
        val (dx, gap) = Aim.offsetsMm(tip!!.centre, nearest.second, scale)
        return when {
            Aim.tooClose(dx, gap, r.tipTooCloseMm) -> Out(listOf("TIP_TOO_CLOSE"))
            Aim.notOverEye(dx, gap, r.tipOverEyeToleranceMm, r.tipTooCloseMm) -> Out(listOf("TIP_NOT_OVER_EYE"))
            else -> Out()
        }
    }

    private fun enterDrop(m: FrameMeasures, pDrop: Double?, events: List<Event>, ear: EarBaseline?): Out {
        side = aimSide
        earBaseline = ear
        state = GuidanceState.DROP
        enteredAt = m.tMs
        dropPs.clear()
        return drop(m, pDrop, events)
    }

    private fun drop(m: FrameMeasures, pDrop: Double?, events: List<Event>): Out {
        for (e in events) {
            if (e.kind == "DROP") {
                dropCount += 1
                if (finite(e.p)) dropPs.add(e.p!!)
            }
        }
        if (finite(pDrop)) dropPs.add(pDrop!!)
        if (m.tMs - enteredAt < r.dropWindowMs) return Out()
        enteredEye = decide()
        state = GuidanceState.EYE_CLOSED
        enteredAt = m.tMs
        closedMs = 0
        prevClosed = false
        closedMeasurable = true
        return eyeClosed(m, 0, entering = true)
    }

    /** p = highest probability seen in the window; unknown p is unsure (as Python). */
    private fun decide(): EnteredEye {
        if (dropPs.isEmpty()) return EnteredEye(null, "unsure")
        val p = dropPs.max()
        return when {
            p >= r.pYesMin -> EnteredEye(p, "yes")
            p <= r.pNoMax -> EnteredEye(p, "no")
            else -> EnteredEye(p, "unsure")
        }
    }

    /** EAR and side of the treated eye; without one, the more closed eye. */
    private fun eyeEar(m: FrameMeasures): Pair<Double?, Char?> = when (side) {
        'l' -> m.earL to 'l'
        'r' -> m.earR to 'r'
        else -> listOf(m.earL to 'l', m.earR to 'r')
            .filter { finite(it.first) }
            .minByOrNull { it.first!! } ?: (null to null)
    }

    /**
     * min(the eye's calibration squint p90 + squeeze.margin, squeeze.max_threshold);
     * without that p90, squeeze.squint_score_min.
     */
    fun squeezeThreshold(side: Char): Double {
        val b = baseline
        val p90 = if (b == null) null else if (side == 'l') b.squintLP90 else b.squintRP90
        return if (p90 == null) r.squintScoreMin else minOf(p90 + r.squeezeMargin, r.squeezeMaxThreshold)
    }

    /** The treated eye's squint at or above its threshold; without a treated eye, either eye's. */
    private fun squeezing(m: FrameMeasures): Boolean {
        val sides = if (side == 'l' || side == 'r') listOf(side!!) else listOf('l', 'r')
        return sides.any { s ->
            val sq = if (s == 'l') m.squintScoreL else m.squintScoreR
            finite(sq) && sq!! >= squeezeThreshold(s)
        }
    }

    private fun eyeClosed(m: FrameMeasures, dt: Long, entering: Boolean = false): Out {
        if (prevClosed && !entering) closedMs += dt
        val conditions = mutableListOf<String>()
        var closed = false
        if (!m.face) {
            closedMeasurable = false
        } else {
            val (ear, s) = eyeEar(m)
            val b = earBaseline
            if (finite(ear) && b != null && s != null) {
                closed = ear!! < b.closedThreshold(s, r.closedRatio)
            } else {
                closedMeasurable = false // no EAR, or no drop-posture EAR baseline
            }
            if (squeezing(m)) conditions.add("DONT_SQUEEZE_EYE")
        }
        prevClosed = closed
        val cues = if (entering) listOf("CLOSE_EYE_GENTLY") else emptyList()
        if (m.tMs - enteredAt >= r.closeEyeMs) {
            eyeClosedS = if (closedMeasurable) pyRound(closedMs / 1000.0, 1) else null
            completed = true
            state = GuidanceState.RESULT
            return Out(emptyList(), cues + "TIME_UP")
        }
        return Out(conditions, cues)
    }

    private fun result(m: FrameMeasures): Out {
        val decision = enteredEye?.decision ?: "unsure"
        if (secondDrugEnabled && decision == "yes" && !finished) {
            state = GuidanceState.SECOND_DRUG_WAIT
            enteredAt = m.tMs
            return Out(emptyList(), listOf("WAIT_SECOND_DRUG"))
        }
        return Out()
    }

    private fun secondDrugWait(m: FrameMeasures): Out {
        if (finished) return Out()
        if (m.tMs - enteredAt >= r.secondDrugWaitMs) {
            finished = true
            return Out(emptyList(), listOf("SECOND_DRUG_READY"))
        }
        return Out()
    }
}

/** [GuidanceMachine.aimInfo]: signed dx and gap in mm, the eye used, the scale, the tripped rule (null: none). */
data class AimInfo(
    val side: Char,
    val dxMm: Double,
    val gapMm: Double,
    val distMm: Double,
    val eye: Point,
    val mmPerPx: Double,
    val cause: String?,
)
