package org.isabet.core.ui

import org.isabet.core.GuidanceState

/**
 * Where the bottle has to go when TIP_NOT_OVER_EYE holds: the user's OWN left and
 * right. [clip]: its sound, shared/audio/<language>/<clip>.wav, with the text in
 * clips.json there. [arrow]: the same on the mirrored screen, where the user's left is
 * on the left, in Dial.direction8's steps.
 */
enum class TipMove(val clip: String, val arrow: Int) {
    LEFT("tip_not_over_eye_left", 4),
    RIGHT("tip_not_over_eye_right", 0),
    UP("tip_not_over_eye_up", 6);

    companion object {
        /**
         * [cause] and [dxMm] as in GuidanceMachine.aimInfo: dx is tip - eye in the
         * camera's picture, which is not mirrored. The user faces the camera, so the
         * picture's right is the user's left: with dx > 0 the bottle is on the user's
         * left and has to go right. A tip below the eye goes up first.
         */
        fun of(cause: String?, dxMm: Double): TipMove? = when (cause) {
            "below" -> UP
            "dx" -> if (dxMm > 0) RIGHT else LEFT
            else -> null
        }

        /** The clip alert [id] plays: for TIP_NOT_OVER_EYE the direction's, where the language has it; else its own. */
        fun clipFor(id: String, cause: String?, dxMm: Double, clips: Set<String>): String =
            (if (id == "TIP_NOT_OVER_EYE") of(cause, dxMm)?.clip?.takeIf { it in clips } else null) ?: id
    }
}

/** The direction on the screen: a new one has to hold for [holdMs], so the text does not flicker. */
class MoveDisplay(private val holdMs: Long = AimDisplay.HOLD_MS) {
    private var shown: TipMove? = null
    private var candidate: TipMove? = null
    private var since = 0L

    fun update(tMs: Long, move: TipMove?): TipMove? {
        if (move == null || shown == null || move == shown) {
            if (move != null) shown = move
            candidate = null
            return shown
        }
        if (candidate != move) {
            candidate = move
            since = tMs
        }
        if (tMs - since >= holdMs) {
            shown = move
            candidate = null
        }
        return shown
    }

    fun clear() {
        shown = null
        candidate = null
    }
}

/**
 * When the sound for "aligned" plays (ding, "Hold still. Squeeze one drop.", a
 * short vibration) and when it has to stop. It follows the screen's
 * [AimLook.ALIGNED], so it waits for the same hold and never starts while a
 * warning plays.
 *
 * - Once each time the tip comes into line, at the earliest [repeatMs] after the
 *   last one. In line again sooner than that, it waits for the time to pass and
 *   then plays if the tip is still there.
 * - It must not ask for a drop once the tip is out of line: it stops after
 *   [leaveMs] out of line, and at once when the tip is too close, when the face
 *   is lost or when aiming is over (a drop fell).
 */
class AlignedCue(private val repeatMs: Long = REPEAT_MS, private val leaveMs: Long = AimDisplay.HOLD_MS) {
    enum class Do { PLAY, STOP }

    private var due = false
    private var was = false
    private var last: Long? = null
    private var playing = false
    private var outSince: Long? = null

    fun update(tMs: Long, state: GuidanceState, look: AimLook): Do? {
        val aligned = state == GuidanceState.AIMING && look == AimLook.ALIGNED
        if (aligned && !was) due = true
        was = aligned
        if (aligned) {
            outSince = null
            if (!due || last?.let { tMs - it < repeatMs } == true) return null
            due = false
            last = tMs
            playing = true
            return Do.PLAY
        }
        due = false
        if (!playing) return null
        val since = outSince ?: tMs.also { outSince = it }
        val now = state != GuidanceState.AIMING || look == AimLook.TOO_CLOSE || look == AimLook.FACE_LOST
        if (!now && tMs - since < leaveMs) return null
        playing = false
        outSince = null
        return Do.STOP
    }

    companion object {
        const val REPEAT_MS = 6000L
    }
}
