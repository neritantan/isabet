package org.isabet.core.ui

/** The spec's warning icons (docs/android-ui.md, section 8). */
enum class WarningIcon {
    FACE_MISSING, HEAD_STRAIGHT, EYE_HIDDEN, BOTTLE_MISSING, TOO_DARK, TOO_CLOSE_TO_CAMERA, TOO_FAR_FROM_CAMERA,
    TILT_BACK, TILT_FORWARD, HOLD_STEADY, TIP_NOT_ALIGNED, TIP_TOO_CLOSE, CLOSE_EYE, DO_NOT_SQUEEZE, TIME_UP,
}

/** The screen's background colours (docs/android-ui.md, section 2). */
enum class Backdrop { LAVENDER, MINT, PEACH }

/**
 * The spec's warning names mapped to our alert ids (shared/alerts/alerts.json).
 * The texts come from alerts.json only; nothing here copies them.
 */
object Warnings {
    val ICON: Map<String, WarningIcon> = mapOf(
        "FACE_NOT_VISIBLE" to WarningIcon.FACE_MISSING,
        "LOOK_STRAIGHT" to WarningIcon.HEAD_STRAIGHT,
        "EYE_NOT_VISIBLE" to WarningIcon.EYE_HIDDEN,
        "BOTTLE_NOT_VISIBLE" to WarningIcon.BOTTLE_MISSING,
        "LOW_LIGHT" to WarningIcon.TOO_DARK,
        "TOO_CLOSE" to WarningIcon.TOO_CLOSE_TO_CAMERA,
        "TOO_FAR" to WarningIcon.TOO_FAR_FROM_CAMERA,
        "TILT_HEAD_BACK" to WarningIcon.TILT_BACK,
        "HEAD_TILTED_TOO_FAR" to WarningIcon.TILT_FORWARD,
        "HOLD_PHONE_STEADY" to WarningIcon.HOLD_STEADY,
        "TIP_NOT_OVER_EYE" to WarningIcon.TIP_NOT_ALIGNED,
        "TIP_TOO_CLOSE" to WarningIcon.TIP_TOO_CLOSE,
        "CLOSE_EYE_GENTLY" to WarningIcon.CLOSE_EYE,
        "DONT_SQUEEZE_EYE" to WarningIcon.DO_NOT_SQUEEZE,
        "TIME_UP" to WarningIcon.TIME_UP,
    )

    /** Spec: 32 sp up to 48 characters, 28 sp above. */
    fun textSp(text: String): Float = if (text.length <= 48) 32f else 28f

    fun backdrop(id: String?): Backdrop = when (id) {
        "TIP_TOO_CLOSE" -> Backdrop.PEACH
        "TIME_UP" -> Backdrop.MINT
        else -> Backdrop.LAVENDER
    }
}
