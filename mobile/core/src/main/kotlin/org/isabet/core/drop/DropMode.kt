package org.isabet.core.drop

/** When the app runs the drop finder at all; the camera side and the tip side must agree. */
object DropMode {
    /**
     * The finder gets strips and tips in trial mode (log only) or when the camera
     * may send DROP itself ([automatic]); otherwise DROP comes from the button only.
     */
    fun finderRuns(trial: Boolean, automatic: Boolean): Boolean = trial || automatic

    /**
     * Version 3 of the gone finder ([TrackedGoneFinder]): the one for automatic DROPs,
     * and in trial mode when [asked] for (`--es drop_finder track`).
     */
    fun trackRuns(trial: Boolean, automatic: Boolean, asked: String?): Boolean = if (trial) asked == "track" else automatic

    /** Version 2 ([GoneFinder]): only in trial mode, with `--es drop_finder gone`. When neither runs it is [DropFinder]. */
    fun goneRuns(trial: Boolean, asked: String?): Boolean = trial && asked == "gone"
}
