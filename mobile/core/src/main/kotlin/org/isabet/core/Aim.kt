package org.isabet.core

import kotlin.math.abs
import kotlin.math.hypot

/**
 * Tip-to-eye geometry for TIP_NOT_OVER_EYE and TIP_TOO_CLOSE (contracts README
 * "Aiming geometry", Python measures/aim.py). 2D approximation [Estimate].
 */
object Aim {
    /** (dx, gap) in mm: |tip.x - eye.x| and eye.y - tip.y; gap < 0 is a tip below the eye centre. */
    fun offsetsMm(tip: Point, eye: Point, mmPerPx: Double): Pair<Double, Double> =
        abs(tip.x - eye.x) * mmPerPx to (eye.y - tip.y) * mmPerPx

    /** Straight-line (2D Euclidean) tip-to-eye distance. */
    fun distanceMm(dxMm: Double, gapMm: Double): Double = hypot(dxMm, gapMm)

    /** TIP_TOO_CLOSE: within tipTooCloseMm of the eye centre, wherever the tip is. */
    fun tooClose(dxMm: Double, gapMm: Double, tipTooCloseMm: Double): Boolean {
        val d = distanceMm(dxMm, gapMm)
        return !d.isNaN() && d < tipTooCloseMm
    }

    /** TIP_NOT_OVER_EYE: not too close, and aside by more than the tolerance or below the eye centre. */
    fun notOverEye(dxMm: Double, gapMm: Double, toleranceMm: Double, tipTooCloseMm: Double): Boolean {
        if (dxMm.isNaN() || gapMm.isNaN()) return false
        if (tooClose(dxMm, gapMm, tipTooCloseMm)) return false
        return dxMm > toleranceMm || gapMm < 0
    }
}
