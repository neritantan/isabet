package org.isabet.core.ui

import org.isabet.core.GuidanceState

/** What the voice says around calibration: shared/audio/<language>/<clip>.wav, text in clips.json there. */
enum class CalibrationLine(val clip: String) {
    START("calibration_start"),
    DONE("calibration_done"),
}

/**
 * When the two calibration sentences are said. They are not alerts and the alert manager
 * does not know them, so they never hold one back: an alert that starts cuts them (the
 * caller stops the sound).
 *
 * - [CalibrationLine.START]: at the first moment of calibration without an alert or a
 *   reason for one (its words need a face that looks at the camera). Cut, it is said once
 *   more, but not begun late in calibration.
 * - [CalibrationLine.DONE]: as calibration ends, once. The head is still upright then, so
 *   TILT_HEAD_BACK usually comes 0.3 s later and cuts it in the silence after "Good."
 *   (CalibrationVoiceTest holds the clip to that). No second try: until the bottle is
 *   seen the alerts leave no pause that is long enough.
 *
 * One per session; not thread-safe.
 */
class CalibrationVoice(private val lengthMs: Map<CalibrationLine, Long>) {
    private var step: GuidanceState? = null
    private var startsLeft = 0
    private var startUntil: Long? = null

    /**
     * One frame; returns the sentence to start now, or null. [conditions]: the alert
     * conditions that hold; [progress]: calibration's, 0..1; [voice]: the alert playing now.
     */
    fun update(tMs: Long, state: GuidanceState, conditions: List<String>, progress: Double, voice: String?): CalibrationLine? {
        val before = step
        step = state
        if (state != GuidanceState.CALIBRATION) {
            return CalibrationLine.DONE.takeIf { before == GuidanceState.CALIBRATION && state == GuidanceState.SETUP && voice == null }
        }
        if (before == null) startsLeft = START_TRIES
        startUntil?.let {
            if (tMs >= it) startsLeft = 0 // heard to its end
            if (tMs >= it || voice != null) startUntil = null
        }
        if (startsLeft == 0 || startUntil != null || voice != null || conditions.isNotEmpty() || progress > START_MAX_PROGRESS) return null
        startsLeft--
        startUntil = tMs + (lengthMs[CalibrationLine.START] ?: 0L)
        return CalibrationLine.START
    }

    companion object {
        const val START_TRIES = 2

        /** Later than this in calibration "this takes a few seconds" is no use any more. */
        const val START_MAX_PROGRESS = 0.5
    }
}
