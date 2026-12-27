package org.isabet.core.ui

/** What the modern aiming screen shows (docs/android-ui.md, 5.4 and the safety rules). */
enum class AimLook {
    /** No fresh tip, or no valid eye or scale: dashed ring, bottle icon, DAMLA. Not "not aligned". */
    NEUTRAL,

    /** A fresh tip trips an aim rule (beside the eye, or below it). */
    NOT_ALIGNED,

    /** A fresh tip is too close to the eye. */
    TOO_CLOSE,

    /** "Hizada": see [AimDisplay]. */
    ALIGNED,

    /** No face while aiming: the face icon in place of the dial, DAMLA kept. */
    FACE_LOST,
}

/** One frame of the aiming screen's inputs. */
data class AimInput(
    /** Session time, ms. */
    val tMs: Long,
    /** The state machine is in AIMING. */
    val aiming: Boolean,
    val face: Boolean,
    /** The target eye and the mm scale are valid on this frame. */
    val eyeAndScale: Boolean,
    /** A tip reached the guidance at most [AimDisplay.FRESH_TIP_MS] ago. */
    val freshTip: Boolean,
    /** Which aim rule that tip trips (GuidanceMachine.aimInfo cause): null, "dx", "below" or "too_close". */
    val cause: String?,
    /** The alert clip playing now, or null. */
    val voice: String?,
)

/**
 * Chooses the aiming look with a short hold against a trembling hand, under
 * the rules that keep it honest:
 *  - "Hizada" only in AIMING with a face, a valid eye and scale, a fresh tip
 *    and no aim rule tripped, held for [holdMs]; never while a warning clip
 *    is playing (in aiming every clip is one).
 *  - No tip is not "not aligned": it is [AimLook.NEUTRAL].
 *  - Too close shows at once; leaving "Hizada" is at once.
 *  - Entering "not aligned" (and the other changes) waits [holdMs].
 */
class AimDisplay(private val holdMs: Long = HOLD_MS) {
    var look: AimLook = AimLook.NEUTRAL
        private set
    private var candidate: AimLook? = null
    private var candidateSince = 0L

    fun update(i: AimInput): AimLook {
        var raw = when {
            !i.aiming -> AimLook.NEUTRAL
            !i.face -> AimLook.FACE_LOST
            !i.eyeAndScale || !i.freshTip -> AimLook.NEUTRAL
            i.cause == "too_close" -> AimLook.TOO_CLOSE
            i.cause != null -> AimLook.NOT_ALIGNED
            else -> AimLook.ALIGNED
        }
        if (raw == AimLook.ALIGNED && i.voice != null) { // every clip in aiming is a warning
            raw = if (look == AimLook.NOT_ALIGNED || look == AimLook.TOO_CLOSE) look else AimLook.NEUTRAL
        }
        if (!i.aiming) return set(AimLook.NEUTRAL)
        if (raw == look) {
            candidate = null
            return look
        }
        if (raw == AimLook.TOO_CLOSE || look == AimLook.ALIGNED) return set(raw)
        if (candidate != raw) {
            candidate = raw
            candidateSince = i.tMs
        }
        if (i.tMs - candidateSince >= holdMs) set(raw)
        return look
    }

    private fun set(l: AimLook): AimLook {
        look = l
        candidate = null
        return l
    }

    companion object {
        /** The spec's 300-400 ms. */
        const val HOLD_MS = 350L

        /** A tip counts as fresh this long after it reached the guidance (about three face frames). */
        const val FRESH_TIP_MS = 100L

        /** Aim clips: their text is not shown on a neutral screen (no fresh tip to back it). */
        val CONTRADICTING = setOf("TIP_NOT_OVER_EYE", "TIP_TOO_CLOSE")
    }
}
