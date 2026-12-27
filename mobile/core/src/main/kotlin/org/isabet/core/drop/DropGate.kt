package org.isabet.core.drop

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.isabet.core.Event
import org.isabet.core.GuidanceState
import org.isabet.core.Point
import org.isabet.core.pyRound
import kotlin.math.abs
import kotlin.math.hypot

/**
 * One drop, one DROP event, whether the camera, the button or both report it:
 * the state machine counts every DROP it is given. The first report counts;
 * another within [windowMs] (rules.json drop.window_ms) is the same drop. The
 * camera counts only in AIMING, the button always. The event carries the time
 * of the report (the state machine's clock does not go back) and p = null: a
 * fall does not say that the drop entered the eye. Use from one thread.
 */
class DropGate(private val windowMs: Long) {
    private var lastMs: Long? = null

    fun reset() {
        lastMs = null
    }

    fun button(nowMs: Long): Event? = emit(nowMs)

    /** The camera saw a fall ([DropFinder.onTip]) while the session was in [state]. */
    fun automatic(nowMs: Long, state: GuidanceState): Event? = if (state == GuidanceState.AIMING) emit(nowMs) else null

    private fun emit(nowMs: Long): Event? {
        lastMs?.let { if (abs(nowMs - it) < windowMs) return null }
        lastMs = nowMs
        return Event("DROP", nowMs)
    }
}

/**
 * Trial mode: writes what the finder saw as JSON lines and returns nothing.
 * There is no way from here to the state machine, so the session stays in its
 * step and drops can be tried one after another. No picture is written.
 * Times are the camera's clock, ms.
 */
class DropTrial(private val write: (String) -> Unit) {
    fun found(nowNs: Long, d: DropFound, eyes: List<Point> = emptyList()) = line(
        "found", nowNs,
        "release_ms" to round(d.releaseNs / 1e6, 1),
        "spots" to d.spots,
        "fit_mm" to round(d.fitMm, 2),
        "tip_x" to round(d.tip.x, 1),
        "tip_y" to round(d.tip.y, 1),
        "tip_eye_mm" to eyes.minOfOrNull { hypot(d.tip.x - it.x, d.tip.y - it.y) }?.let { round(it * d.mmPerPx, 1) },
        "fps" to round(d.fps, 1),
    )

    fun button(nowNs: Long) = line("button", nowNs)

    /** One [DropFinder.onTip] call: how many frames it looked at and how long it took. */
    fun timing(nowNs: Long, fps: Double, frames: Int, workMs: Double) = line(
        "timing", nowNs,
        "fps" to round(fps, 1),
        "frames" to frames,
        "frame_ms" to if (frames > 0) round(workMs / frames, 2) else null,
    )

    private fun round(x: Double, digits: Int) = pyRound(x, digits)

    @Synchronized // the button comes from another thread
    private fun line(kind: String, nowNs: Long, vararg more: Pair<String, Number?>) = write(
        buildJsonObject {
            put("kind", JsonPrimitive(kind))
            put("t_ms", JsonPrimitive(round(nowNs / 1e6, 1)))
            for ((k, v) in more) put(k, if (v == null) JsonNull else JsonPrimitive(v))
        }.toString(),
    )
}
