package org.isabet.core.plan

import org.isabet.core.SessionResult

/** What a session means for the dose it was started for. */
enum class AfterSession {
    /** The camera or the button counted a drop, over the eye the plan names. */
    DONE,

    /** No drop, another eye, or an eye that is not known: only the user can say. */
    ASK,

    /** It was not for a dose. */
    NO_DOSE;

    companion object {
        fun eye(r: SessionResult): Eye? = when (r.eye) {
            "right" -> Eye.RIGHT
            "left" -> Eye.LEFT
            else -> null
        }

        fun of(r: SessionResult, dose: Dose?): AfterSession = when {
            dose == null -> NO_DOSE
            r.dropCount > 0 && (dose.eye == null || dose.eye == eye(r)) -> DONE
            else -> ASK
        }
    }
}
