package org.isabet.core.ui

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * The dial in the DAMLA button (view box 320 x 168, ring at (160, 84), r 66):
 * where the drop goes for the tip's offset from the target eye.
 */
object Dial {
    const val W = 320.0
    const val H = 168.0
    const val CX = 160.0
    const val CY = 84.0
    const val R = 66.0

    /** Half the drop's size in the view box (the not-aligned drop is 54 x 59). */
    private const val DROP_HALF_W = 30.0
    private const val DROP_HALF_H = 36.0

    /**
     * The drop's centre for a tip [dxMm] sideways from the eye, in the MIRRORED
     * preview (the same side as the bottle in the picture: the image's signed
     * dx with its sign flipped), and [gapMm] above it (eye.y - tip.y). Only
     * the sideways error and a tip below the eye move it: being above the eye
     * is right. At the tolerance it sits on the ring; clamped into the box.
     */
    fun drop(dxMirroredMm: Double, gapMm: Double, toleranceMm: Double): Pair<Double, Double> {
        val k = R / toleranceMm.coerceAtLeast(1e-6)
        val x = CX + dxMirroredMm * k
        val y = CY + (if (gapMm < 0) -gapMm * k else 0.0)
        return x.coerceIn(DROP_HALF_W, W - DROP_HALF_W) to y.coerceIn(DROP_HALF_H, H - DROP_HALF_H)
    }

    /** The arrow from the drop to the centre, in 45° steps: 0 right, 2 down, 4 left, 6 up; null at the centre. */
    fun direction8(x: Double, y: Double): Int? {
        val dx = CX - x
        val dy = CY - y
        if (hypot(dx, dy) < 1e-6) return null
        val a = atan2(dy, dx) // y down
        return (((a / (PI / 4)).roundToInt() % 8) + 8) % 8
    }

    /** Smoothing towards the new drop position: exponential, [alpha] of the way per redraw. */
    fun smooth(prev: Pair<Double, Double>?, next: Pair<Double, Double>, alpha: Double = 0.5): Pair<Double, Double> =
        prev?.let { (px, py) -> (px + (next.first - px) * alpha) to (py + (next.second - py) * alpha) } ?: next
}
