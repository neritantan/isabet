package org.isabet.core.drop

/** When the app runs the drop finder at all; the camera side and the tip side must agree. */
object DropMode {
    /**
     * The finder gets strips and tips in trial mode (log only) or when the camera
     * may send DROP itself ([automatic]); otherwise DROP comes from the button only.
     */
    fun finderRuns(trial: Boolean, automatic: Boolean): Boolean = trial || automatic

    /**
     * Which finder it is: [TraceFinder] (true) or [DropFinder]. In trial mode the
     * one [asked] for (`--es drop_finder trace`); for automatic DROPs the trace finder.
     */
    fun traceRuns(trial: Boolean, automatic: Boolean, asked: String?): Boolean = if (trial) asked == "trace" else automatic
}
