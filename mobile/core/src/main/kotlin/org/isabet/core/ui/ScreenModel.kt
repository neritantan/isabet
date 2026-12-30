package org.isabet.core.ui

import org.isabet.core.GuidanceState

/** Which of the guidance screens shows (docs/android-ui.md, section 5). */
enum class Screen { PREPARE, PLACE, AIM, COUNTDOWN, TIME_UP, RESULT }

/**
 * Everything the modern screen draws for one moment, decided from the state
 * machine's own output: no thresholds or rules of its own beyond the display
 * hold ([AimDisplay]).
 */
data class ScreenModel(
    val screen: Screen,
    /** The alert whose alerts.json text the message block shows, or null (aligned: the screen's own "Squeeze one drop"). */
    val messageId: String?,
    val backdrop: Backdrop,
    /** The panel's (or, aiming with the face lost, the button's) warning icon. */
    val icon: WarningIcon? = null,
    val look: AimLook = AimLook.NEUTRAL,
    /** Preparation: full drops of five. */
    val drops: Int = 0,
    /** Preparation and face lost: the face oval is dashed. */
    val ovalDashed: Boolean = false,
    /**
     * The target eye ('l' / 'r', MediaPipe's side), which has the dashed ring, or null: in
     * aiming, and while the bottle that was aimed is out of the picture. Known from the
     * bottle's own place, so null before the first aim. Never depends on [look].
     */
    val targetEye: Char? = null,
    val secondsLeft: Int = 0,
    val arcsLeft: Int = 0,
    /** The dial's drop in its view box, or null (neutral, face lost). */
    val dial: Pair<Double, Double>? = null,
    /** The camera arrow towards the eye (Dial.direction8 steps), or null. */
    val arrow: Int? = null,
    /** Not aligned: where the bottle has to go, for the text of TIP_NOT_OVER_EYE. */
    val move: TipMove? = null,
    /** The camera found the drop: the check and "Drop detected" until the eye has to close. */
    val dropSeen: Boolean = false,
)

/** One session frame's facts for [ScreenBuilder]. */
data class FrameFacts(
    val tMs: Long,
    val state: GuidanceState,
    val conditions: List<String>,
    /** The alert that started on this frame. */
    val started: String?,
    /** The clip playing now. */
    val voice: String?,
    val face: Boolean,
    /** Calibration progress, 0..1. */
    val calibration: Double,
    /** Time in EYE_CLOSED so far, or null. */
    val eyeClosedMs: Long?,
    val closeEyeMs: Long,
    /** This frame's tip that reached the guidance, through GuidanceMachine.aimInfo, or null. */
    val aim: Aim?,
    /** The target eye and the mm scale are valid on this frame. */
    val eyeAndScale: Boolean,
    /** The eye nearest the last tip (the machine's aim side), or null. */
    val aimSide: Char?,
    val toleranceMm: Double,
    /** The drop of this DROP state was found by the camera, not only by the button. */
    val cameraDrop: Boolean = false,
) {
    /** [dxMm]: image coordinates (tip - eye, unmirrored); [gapMm]: eye.y - tip.y. */
    data class Aim(val side: Char, val dxMm: Double, val gapMm: Double, val cause: String?)
}

/** Builds the [ScreenModel] frame by frame (one per session; not thread-safe). */
class ScreenBuilder(holdMs: Long = AimDisplay.HOLD_MS) {
    private val aim = AimDisplay(holdMs)
    private val picker = MessagePicker()
    private var lastAim: FrameFacts.Aim? = null
    private var lastAimAt = Long.MIN_VALUE
    private var dial: Pair<Double, Double>? = null
    private val move = MoveDisplay(holdMs)

    fun update(f: FrameFacts): ScreenModel {
        val shown = picker.update(f.state, f.started, f.conditions, f.voice)
        if (f.aim != null) {
            lastAim = f.aim
            lastAimAt = f.tMs
        }
        val fresh = lastAim != null && f.tMs - lastAimAt <= AimDisplay.FRESH_TIP_MS
        val a = lastAim?.takeIf { fresh }
        val look = aim.update(AimInput(f.tMs, f.state == GuidanceState.AIMING, f.face, f.eyeAndScale && fresh, fresh, a?.cause, f.voice))
        return when (f.state) {
            GuidanceState.CALIBRATION -> ScreenModel(
                Screen.PREPARE, shown ?: "LOOK_STRAIGHT", Warnings.backdrop(shown),
                icon = shown?.let { Warnings.ICON[it] }, drops = Progress.drops(f.calibration), ovalDashed = shown != null,
            )
            GuidanceState.SETUP, GuidanceState.SECOND_DRUG_WAIT -> {
                val id = shown
                ScreenModel(
                    Screen.PLACE, id, Warnings.backdrop(id), icon = id?.let { Warnings.ICON[it] },
                    ovalDashed = id == "FACE_NOT_VISIBLE",
                    targetEye = if (id == "BOTTLE_NOT_VISIBLE") f.aimSide else null,
                )
            }
            GuidanceState.AIMING -> aimModel(look, a, f, shown)
            GuidanceState.DROP -> ScreenModel(
                Screen.COUNTDOWN, shown, if (f.cameraDrop) Backdrop.MINT else Backdrop.LAVENDER, icon = WarningIcon.CLOSE_EYE,
                secondsLeft = Progress.secondsLeft(0, f.closeEyeMs), arcsLeft = 10, dropSeen = f.cameraDrop,
            )
            GuidanceState.EYE_CLOSED -> {
                val el = f.eyeClosedMs ?: 0
                val squeeze = "DONT_SQUEEZE_EYE" in f.conditions || f.voice == "DONT_SQUEEZE_EYE"
                ScreenModel(
                    Screen.COUNTDOWN, if (squeeze) "DONT_SQUEEZE_EYE" else "CLOSE_EYE_GENTLY", Backdrop.LAVENDER,
                    icon = if (squeeze) WarningIcon.DO_NOT_SQUEEZE else WarningIcon.CLOSE_EYE,
                    secondsLeft = Progress.secondsLeft(el, f.closeEyeMs), arcsLeft = Progress.arcsLeft(el, f.closeEyeMs),
                )
            }
            GuidanceState.RESULT -> ScreenModel(Screen.TIME_UP, "TIME_UP", Backdrop.MINT, icon = WarningIcon.TIME_UP)
        }
    }

    private fun aimModel(look: AimLook, a: FrameFacts.Aim?, f: FrameFacts, shown: String?): ScreenModel {
        val side = a?.side ?: f.aimSide
        if (look != AimLook.NOT_ALIGNED) move.clear()
        return when (look) {
            AimLook.ALIGNED -> {
                dial = null
                ScreenModel(Screen.AIM, null, Backdrop.LAVENDER, look = look, targetEye = side)
            }
            AimLook.TOO_CLOSE -> {
                dial = null
                ScreenModel(Screen.AIM, "TIP_TOO_CLOSE", Backdrop.PEACH, look = look, targetEye = side, arrow = 6)
            }
            AimLook.NOT_ALIGNED -> {
                // the dial and the arrow in the MIRRORED picture: the bottle's side on screen
                val next = a?.let { Dial.drop(-it.dxMm, it.gapMm, f.toleranceMm) } ?: dial
                val d = next?.let { Dial.smooth(dial, it) }
                dial = d
                // the arrow says the same as the text and the voice: a tip below and beside the eye goes up first
                val to = move.update(f.tMs, a?.let { TipMove.of(it.cause, it.dxMm) })
                val dir = d?.let { to?.arrow ?: Dial.direction8(it.first, it.second) }
                ScreenModel(Screen.AIM, "TIP_NOT_OVER_EYE", Backdrop.LAVENDER, look = look, targetEye = side, dial = d, arrow = dir, move = to)
            }
            AimLook.FACE_LOST -> {
                dial = null
                ScreenModel(Screen.AIM, "FACE_NOT_VISIBLE", Backdrop.LAVENDER, icon = WarningIcon.FACE_MISSING, look = look, ovalDashed = true)
            }
            AimLook.NEUTRAL -> {
                dial = null
                val id = shown?.takeIf { it !in AimDisplay.CONTRADICTING }
                ScreenModel(Screen.AIM, id, Backdrop.LAVENDER, look = look, targetEye = side)
            }
        }
    }
}
