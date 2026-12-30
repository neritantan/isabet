package org.isabet.core.drop

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.sqrt

/** The surroundings of the tip in one frame: [H] x [W] px, the tip at ([LEFT], [UP]); black where the strip ends. */
internal class Near private constructor(val v: IntArray) {
    /** Per row down to [ROWS], for x in 0..W: the sum of the pixels left of x, and of their squares. */
    val sum = IntArray(ROWS * (W + 1))
    val squares = IntArray(ROWS * (W + 1))

    init {
        for (y in 0 until ROWS) for (x in 0 until W) {
            val o = y * (W + 1) + x
            val g = v[y * W + x]
            sum[o + 1] = sum[o] + g
            squares[o + 1] = squares[o] + g * g
        }
    }

    companion object {
        const val H = 130
        const val W = 90
        const val UP = 50
        const val LEFT = 45

        /** The nozzle is looked for this far from where the tip should be, px. */
        const val SHIFT = 5

        /** The rows it may be in. */
        const val ROWS = UP + SHIFT

        /** For a tip at ([x], [y]) in the frame; null: too much of it is cut off. */
        fun cut(s: GreyStrip, x: Int, y: Int): Near? {
            val left = x - LEFT - s.x0
            val top = y - UP - s.y0
            val r0 = max(0, -top)
            val r1 = min(H, s.height - top)
            val c0 = max(0, -left)
            val c1 = min(W, s.width - left)
            if (r1 - r0 <= 100 || c1 - c0 <= 60) return null
            val v = IntArray(H * W)
            for (r in r0 until r1) {
                val from = (top + r) * s.width + left
                for (c in c0 until c1) v[r * W + c] = s.grey[from + c].toInt() and 0xFF
            }
            return Near(v)
        }
    }
}

/**
 * The first of the two things [GoneFinder] asks for (Python GoneFinder._gone): how
 * much more changed right under the tip than round it, from the frames before a
 * moment to the frames after it. The frames are laid on the nozzle first. In whole
 * numbers up to the last step, so the value is the reference's to the last digit.
 * Keeps its buffers; use from one thread.
 */
internal class GoneLook(private val grey: Double) {
    private val part = IntArray(MOST_UP * (2 * MOST_SIDE + 1))
    private val packed = IntArray((MOST_UP + 2 * Near.SHIFT) * (2 * MOST_SIDE + 1))
    private val like = DoubleArray(TRIED * TRIED)
    private var dx = IntArray(32)
    private var dy = IntArray(32)

    /**
     * For the frame [f] of [mm] mm per px: change under the tip / (largest change
     * beside and below + [grey]); 0 when a box lies outside the picture.
     */
    fun change(f: Near, mm: Double, before: List<Near>, after: List<Near>): Double {
        val up = min(MOST_UP, round(UP_MM / mm).toInt())
        val side = min(MOST_SIDE, round(SIDE_MM / mm).toInt())
        val all = before + after
        if (dx.size < all.size) {
            dx = IntArray(all.size)
            dy = IntArray(all.size)
        }
        align(f, all, up, side)
        val x = Near.LEFT + round(-median(dx, all.size)).toInt()
        val y = Near.UP + round(-median(dy, all.size)).toInt()
        val under = mean(UNDER, x, y, mm, before, after)
        if (under.isNaN()) return 0.0
        var round = 0.0
        for (box in ROUND) {
            val v = mean(box, x, y, mm, before, after)
            if (v.isNaN()) return 0.0
            round = max(round, v)
        }
        return under / (round + grey)
    }

    /**
     * How far ([dx], [dy]) the nozzle of [f] has moved in each of [all]: the part of
     * it [up] px above the tip and [side] px to both sides is looked for up to SHIFT
     * px away, by normalized cross-correlation; the first best, row by row.
     */
    private fun align(f: Near, all: List<Near>, up: Int, side: Int) {
        val w = 2 * side + 1
        val n = up * w
        for (r in 0 until up) System.arraycopy(f.v, (Near.UP - up + r) * Near.W + Near.LEFT - side, part, r * w, w)
        var partSum = 0L
        for (i in 0 until n) partSum += part[i]
        val top = Near.UP - up - Near.SHIFT
        val left = Near.LEFT - side - Near.SHIFT
        for ((k, o) in all.withIndex()) {
            for (sx in 0 until TRIED) {
                // the columns this shift looks at, without gaps: one long sum per try
                for (r in 0 until up + 2 * Near.SHIFT) System.arraycopy(o.v, (top + r) * Near.W + left + sx, packed, r * w, w)
                var sum = 0L
                var squares = 0L
                for (r in 0 until up + 2 * Near.SHIFT) {
                    val a = (top + r) * (Near.W + 1) + left + sx
                    sum += o.sum[a + w] - o.sum[a]
                    squares += o.squares[a + w] - o.squares[a]
                    if (r < up - 1) continue
                    val sy = r - up + 1
                    if (sy > 0) {
                        val b = a - up * (Near.W + 1)
                        sum -= o.sum[b + w] - o.sum[b]
                        squares -= o.squares[b + w] - o.squares[b]
                    }
                    val spread = n * squares - sum * sum
                    like[sy * TRIED + sx] =
                        if (spread > 0) (n.toLong() * dot(part, packed, sy * w, n) - sum * partSum) / sqrt(spread.toDouble()) else 0.0
                }
            }
            var best = 0
            for (i in 1 until like.size) if (like[i] > like[best]) best = i
            dx[k] = best % TRIED - Near.SHIFT
            dy[k] = best / TRIED - Near.SHIFT
        }
    }

    /** Nearly all the time goes here: a plain loop, so that the compiler can use its wide registers. */
    private fun dot(a: IntArray, b: IntArray, from: Int, n: Int): Int {
        var s = 0
        for (i in 0 until n) s += a[i] * b[from + i]
        return s
    }

    private fun median(v: IntArray, n: Int): Double {
        val s = v.copyOf(n)
        s.sort()
        return (s[(n - 1) / 2] + s[n / 2]) / 2.0
    }

    /** The mean change in [box] (mm from the tip, which is at ([x], [y])); NaN: nothing of it is in the picture. */
    private fun mean(box: DoubleArray, x: Int, y: Int, mm: Double, before: List<Near>, after: List<Near>): Double {
        val (y0, y1, x0, x1) = IntArray(4) { round(box[it] / mm).toInt() }
        val rows = min(Near.H, y + y0) until min(Near.H, y + y1 + 1)
        val cols = max(0, x + x0) until min(Near.W, max(0, x + x1 + 1))
        if (rows.isEmpty() || cols.isEmpty()) return Double.NaN
        var sum = 0L
        for (r in rows) for (c in cols) {
            var a = 0
            for (i in before.indices) a += before[i].at(c + dx[i], r + dy[i])
            var b = 0
            for (i in after.indices) b += after[i].at(c + dx[before.size + i], r + dy[before.size + i])
            sum += abs(a * after.size - b * before.size)
        }
        return sum.toDouble() / ((rows.last - rows.first + 1).toLong() * (cols.last - cols.first + 1) * before.size * after.size)
    }

    /** The edge is repeated. */
    private fun Near.at(x: Int, y: Int) = v[y.coerceIn(0, Near.H - 1) * Near.W + x.coerceIn(0, Near.W - 1)]

    private companion object {
        const val TRIED = 2 * Near.SHIFT + 1

        /** The nozzle the frames are laid on: this high above the tip, this far to each side. */
        const val UP_MM = 11.0
        const val SIDE_MM = 5.0
        const val MOST_UP = Near.UP - Near.SHIFT - 1
        const val MOST_SIDE = Near.LEFT - Near.SHIFT - 1

        /** Boxes, mm from the tip: top, bottom (down is positive), left, right. */
        val UNDER = doubleArrayOf(2.0, 4.5, -1.5, 1.5)
        val ROUND = listOf(doubleArrayOf(2.0, 4.5, -4.8, -2.5), doubleArrayOf(2.0, 4.5, 2.5, 4.8), doubleArrayOf(6.0, 8.5, -1.5, 1.5))
    }
}
