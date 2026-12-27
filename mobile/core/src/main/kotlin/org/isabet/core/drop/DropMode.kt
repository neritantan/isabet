package org.isabet.core.drop

/** When the app runs the drop finder at all; the camera side and the tip side must agree. */
object DropMode {
    /**
     * The finder gets strips and tips in trial mode (log only) or when the camera
     * may send DROP itself ([automatic]); otherwise DROP comes from the button only.
     */
    fun finderRuns(trial: Boolean, automatic: Boolean): Boolean = trial || automatic
}
