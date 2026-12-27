package org.isabet.core.ui

import kotlin.math.ceil
import kotlin.math.floor

/** The countdown ring and the preparation drops, from the state machine's real time. */
object Progress {
    /** Preparation: how many of [n] drops are full for calibration progress [p] (0..1). */
    fun drops(p: Double, n: Int = 5): Int = floor(p.coerceIn(0.0, 1.0) * n + 1e-9).toInt().coerceIn(0, n)

    /** The digit: whole seconds left, rounded up (10 at the start, 1 in the last second). */
    fun secondsLeft(elapsedMs: Long, totalMs: Long): Int =
        ceil((totalMs - elapsedMs).coerceAtLeast(0) / 1000.0).toInt()

    /**
     * Arcs still solid of [arcs]: each stands for a tenth of the time (one
     * second each for 10 s); the elapsed ones turn white.
     */
    fun arcsLeft(elapsedMs: Long, totalMs: Long, arcs: Int = 10): Int {
        if (totalMs <= 0) return 0
        val left = (totalMs - elapsedMs).coerceIn(0, totalMs)
        return ceil(left * arcs / totalMs.toDouble() - 1e-9).toInt().coerceIn(0, arcs)
    }
}
