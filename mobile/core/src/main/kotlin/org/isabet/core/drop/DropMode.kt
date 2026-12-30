package org.isabet.core.drop

/** When the app runs the drop finder at all; the camera side and the tip side must agree. */
object DropMode {
    /**
     * The finder gets strips and tips in trial mode (log only) or when the camera
     * may send DROP itself ([automatic]); otherwise DROP comes from the button only.
     */
    fun finderRuns(trial: Boolean, automatic: Boolean): Boolean = trial || automatic

    /**
     * Which finder it is: [GoneFinder] (true) or [DropFinder]. In trial mode the one
     * [asked] for (`--es drop_finder gone`); for automatic DROPs the gone finder.
     */
    fun goneRuns(trial: Boolean, automatic: Boolean, asked: String?): Boolean = if (trial) asked == "gone" else automatic

    /** Version 3 of the gone finder ([TrackedGoneFinder]): only in trial mode, with `--es drop_finder track`. */
    fun trackRuns(trial: Boolean, asked: String?): Boolean = trial && asked == "track"
}
