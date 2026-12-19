package org.isabet.core

/** Millimetre/pixel scale, distance and focal length (Python measures/scale.py, contracts README). */
object Scale {
    /** iris_mm / iris_px; null if unknown or <= 0. */
    fun mmPerPx(irisPx: Double?, irisMm: Double): Double? =
        if (positive(irisPx) && positive(irisMm)) irisMm / irisPx!! else null

    /** Distance to the camera: f_px * iris_mm / iris_px; null if f is unknown. */
    fun distanceMm(irisPx: Double?, irisMm: Double, fPx: Double?): Double? =
        if (positive(irisPx) && positive(irisMm) && positive(fPx)) fPx!! * irisMm / irisPx!! else null

    /**
     * f for a frame of width x height (contracts README "Focal length"):
     * focal_px x max(width, height) / focal_px_long_edge. f does not change with
     * rotation, and a resized frame has f x the resize factor; e.g. 1360.7
     * measured on 1920 is about 453.6 for a 480 x 640 analysis frame.
     */
    fun focalForFrame(focalPx: Double?, focalLongEdgePx: Double, width: Int, height: Int): Double? =
        if (positive(focalPx) && positive(focalLongEdgePx) && width > 0 && height > 0) {
            focalPx!! * maxOf(width, height) / focalLongEdgePx
        } else {
            null
        }

    /** Guidance scale: mm_per_px_calib x face_width_calib / face_width [Estimate]; null if any is unknown. */
    fun scaledMmPerPx(mmPerPxCalib: Double?, faceWidthCalib: Double?, faceWidth: Double?): Double? =
        if (positive(mmPerPxCalib) && positive(faceWidthCalib) && positive(faceWidth)) {
            mmPerPxCalib!! * faceWidthCalib!! / faceWidth!!
        } else {
            null
        }
}
