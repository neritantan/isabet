package org.isabet.core.drop

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * The falls tried from one start, and where they are in a later frame. A fall is one
 * of [SCALES] (the mm scale is uncertain) x [HANG_MM] (the height it starts from) x
 * [SIDE_MM] x [SLOPES], in this order. Only the pixels that can count are asked for:
 * inside the area of [TraceImages], and not more than [lenMm] under the tip. Below
 * that a fall is over, since it only moves down.
 *
 * Keeps its buffers; use from one thread.
 */
internal class Falls(private val lenMm: Double) {
    /** Index into [TraceImages.SMEAR_MM], per scale: a faster drop leaves a longer streak. */
    val streak = IntArray(SCALES.size)

    /** The row of the area, per scale and height; -1: the fall does not count here. */
    val row = IntArray(ROWS)

    /** The column of the area, per fall; it may lie outside. */
    val col = IntArray(COUNT)

    /** Where the falls that began at [startMs] at the tip of [start] are in [f]. */
    fun find(start: TraceFrame, startMs: Double, f: TraceFrame) {
        val s = (f.tMs - startMs) / 1e3
        var i = 0
        for (k in SCALES.indices) {
            streak[k] = streak(s, k)
            for (y0 in HANG_MM) {
                row[i] = row(start, s, y0, k, f)
                val y = down(s, y0, k)
                val j = i++ * BESIDE
                for (a in SIDE_MM.indices) for (b in SLOPES.indices) {
                    col[j + a * SLOPES.size + b] = col(start, SIDE_MM[a] + SLOPES[b] * (y - y0 / SCALES[k]), f)
                }
            }
        }
    }

    /**
     * Widens the windows [of] each length of streak (x0, y0, x1, y1) to the pixels
     * [find] would give; false when there are none.
     */
    fun reach(start: TraceFrame, startMs: Double, f: TraceFrame, of: Array<IntArray>?): Boolean {
        val s = (f.tMs - startMs) / 1e3
        var any = false
        for (k in SCALES.indices) for (y0 in HANG_MM) {
            val r = row(start, s, y0, k, f)
            if (r < 0) continue
            // the outermost falls: far to one side and leaning that way
            val lean = SLOPES.last() * (down(s, y0, k) - y0 / SCALES[k])
            val c0 = max(0, col(start, SIDE_MM.first() - lean, f))
            val c1 = min(TraceImages.AREA_W - 1, col(start, SIDE_MM.last() + lean, f))
            if (c0 > c1) continue
            any = true
            val b = of?.get(streak(s, k)) ?: return true
            b[0] = min(b[0], c0)
            b[1] = min(b[1], r)
            b[2] = max(b[2], c1 + 1)
            b[3] = max(b[3], r + 1)
        }
        return any
    }

    /** How far under the tip, mm, [s] seconds after the start. */
    private fun down(s: Double, y0: Double, k: Int) = (y0 + SpotFinder.G_MM_S2 / 2 * (s * s)) / SCALES[k]

    private fun row(start: TraceFrame, s: Double, y0: Double, k: Int, f: TraceFrame): Int {
        val y = down(s, y0, k)
        if (y > lenMm) return -1
        val r = Math.rint(start.oy + SpotFinder.TIP_Y + y / start.mm - f.oy - TraceImages.AREA_Y)
        return if (r >= 0 && r < TraceImages.AREA_H) r.toInt() else -1
    }

    private fun col(start: TraceFrame, x: Double, f: TraceFrame) =
        Math.rint(start.ox + SpotFinder.TIP_X + x / start.mm - f.ox - TraceImages.AREA_X).toInt()

    /** The nearest of the lengths to what a drop that fast covers in 10 ms. */
    private fun streak(s: Double, k: Int): Int {
        val long = 3 + SpotFinder.G_MM_S2 * s / SCALES[k] * 0.010
        return TraceImages.SMEAR_MM.indices.minBy { abs(ln(long / TraceImages.SMEAR_MM[it])) }
    }

    companion object {
        val SCALES = doubleArrayOf(0.9, 1.0, 1.1)
        val HANG_MM = doubleArrayOf(2.0, 3.0, 4.0, 5.0, 6.0)
        val SIDE_MM = doubleArrayOf(-2.0, -1.0, 0.0, 1.0, 2.0)
        val SLOPES = doubleArrayOf(-0.08, 0.0, 0.08)

        /** Falls that share a row, rows, and all falls. */
        val BESIDE = SIDE_MM.size * SLOPES.size
        val ROWS = SCALES.size * HANG_MM.size
        val COUNT = ROWS * BESIDE
    }
}
