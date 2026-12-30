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
 * When the short "klink" plays: as the glow of [AimLook.ALIGNED] begins, once. Never
 * while a warning plays, and not sooner than [gapMs] after the last one: a glow that
 * begins earlier than that is silent.
 */
class GlowCue(private val gapMs: Long = GAP_MS) {
    private var glowing = false
    private var last: Long? = null

    /** One frame; true: play it now. [voice]: the alert clip playing now, or null. */
    fun update(tMs: Long, look: AimLook, voice: String?): Boolean {
        val begins = look == AimLook.ALIGNED && !glowing
        glowing = look == AimLook.ALIGNED
        if (!begins || voice != null || last?.let { tMs - it < gapMs } == true) return false
        last = tMs
        return true
    }

    companion object {
        const val GAP_MS = 3000L
    }
}
