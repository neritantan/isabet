package org.isabet.core.drop

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.sqrt

/** One camera frame up to the newest tip (Python drop_gone._Frame). */
internal class TraceFrame(val number: Int, val tNs: Long) {
    val tMs = tNs / 1e6
    var mm = 0.0 // mm per px; 0: the tip is not known
    var ox = 0 // search strip origin in the frame, px
    var oy = 0
    var down = false // the tip is in the lower half of the bottle box
    var strip: GreyStrip? = null // null: no tip, or the search strip is cut off
    var judged = false // can be compared with both neighbours

    var near: Near? = null // null: the tip is not known or does not point down
    var gone = 0.0 // see [GoneFinder.gone]
    var maps: Array<TraceMap?>? = null // see [GoneFinder.trace], once worked out

    /** When its starts were due: the newest frame, which had no next one yet to be judged by. */
    var newest = NOT_YET

    companion object {
        const val NOT_YET = Int.MAX_VALUE
    }
}

/** What is new in one frame, for one length of streak, inside a window of the area: row by row. */
internal class TraceMap(val x0: Int, val y0: Int, val x1: Int, val y1: Int) {
    val v = FloatArray((x1 - x0) * (y1 - y0))

    fun at(x: Int, y: Int) = v[(y - y0) * (x1 - x0) + x - x0]
}

/**
 * The image steps of [GoneFinder] (Python GoneFinder._new): what is in a frame
 * and in neither neighbour, smoothed over a streak, in units of the noise round
 * it. Coordinates are those of the area ([AREA_W] x [AREA_H] px, the search strip
 * from ([AREA_X], [AREA_Y]) on). Keeps its buffers; use from one thread.
 */
internal class TraceImages(private val floor: Double, private val background: () -> Background) {
    private var made: Background? = null
    private val a = Grey(SpotFinder.STRIP_W, FLOW_H)
    private val before = Grey(SpotFinder.STRIP_W, FLOW_H)
    private val after = Grey(SpotFinder.STRIP_W, FLOW_H)

    // sums of a frame's difference: across, then down each column, mirrored at the edges
    private val across = IntArray(AREA_W * AREA_H)
    private var down = IntArray(0)
    private val level = Grey(AREA_W, AREA_H)
    private val noise = Grey(AREA_W, AREA_H)
    private val soft = FloatArray(AREA_W * AREA_H)
    private var median: WideMedian? = null

    /** Profiling only; null: nothing is timed. */
    var times: DropTimes? = null
        set(v) {
            field = v
            made?.times = v
        }

    fun prepare(): Background = made ?: background().also {
        it.times = times
        made = it
    }

    /** What differs from both neighbours on the same side, the smaller of the two; the costly step. */
    fun difference(prev: TraceFrame, cur: TraceFrame, next: TraceFrame): IntArray {
        val b = prepare()
        val s = cur.strip!!
        b.frame(s, cur.ox - s.x0, cur.oy - s.y0, AREA, a)
        for ((r, out) in listOf(prev to before, next to after)) {
            val q = r.strip!!
            b.neighbour(q, r.ox - q.x0, r.oy - q.y0, r.ox - cur.ox, r.oy - cur.oy, out)
        }
        return IntArray(AREA_W * AREA_H) { i ->
            val o = (i / AREA_W + AREA_Y) * SpotFinder.STRIP_W + i % AREA_W + AREA_X
            val d1 = a.v[o] - before.v[o]
            val d2 = a.v[o] - after.v[o]
            if (d1 > 0 && d2 > 0) min(d1, d2) else if (d1 < 0 && d2 < 0) max(d1, d2) else 0
        }
    }

    /** The maps of one frame: for each window its own length of streak ([SMEAR_MM]); null where none is wanted. */
    fun maps(difference: IntArray, mm: Double, windows: Array<TraceMap?>) {
        fun px(length: Double) = max(3, round(length / mm).toInt())
        val wide = px(3.0)
        val reach = px(SMEAR_MM.last()) // rows added above and below
        sumUp(difference, wide, reach)
        val r = min(255, 2 * round(7.5 / mm).toInt() + 1) / 2
        val m = median?.takeIf { it.r == r } ?: WideMedian(AREA_W, r).also { median = it }
        for ((i, w) in windows.withIndex()) if (w != null) map(w, m, wide, px(SMEAR_MM[i]), reach)
    }

    /** cv2.blur of the difference as sums: [down] at row y holds, per column, the sum of the rows before y. */
    private fun sumUp(d: IntArray, wide: Int, reach: Int) {
        val rows = AREA_H + 2 * reach
        if (down.size < (rows + 1) * AREA_W) down = IntArray((rows + 1) * AREA_W)
        for (y in 0 until AREA_H) {
            val o = y * AREA_W
            var s = 0
            for (i in 0 until wide) s += d[o + mirror(i - wide / 2, AREA_W)]
            for (x in 0 until AREA_W) {
                across[o + x] = s
                s += d[o + mirror(x - wide / 2 + wide, AREA_W)] - d[o + mirror(x - wide / 2, AREA_W)]
            }
        }
        down.fill(0, 0, AREA_W)
        for (y in 0 until rows) {
            val from = mirror(y - reach, AREA_H) * AREA_W
            val o = y * AREA_W
            for (x in 0 until AREA_W) down[o + AREA_W + x] = down[o + x] + across[from + x]
        }
    }

    private fun map(w: TraceMap, m: WideMedian, wide: Int, tall: Int, reach: Int) {
        // the smoothed difference wherever the median of the window looks
        val x0 = max(0, w.x0 - m.r)
        val x1 = min(AREA_W, w.x1 + m.r)
        val scale = 1.0 / (wide * tall)
        for (y in max(0, w.y0 - m.r) until min(AREA_H, w.y1 + m.r)) {
            val top = (y + reach - tall / 2) * AREA_W
            val end = top + tall * AREA_W
            for (x in x0 until x1) {
                val s = ((down[end + x] - down[top + x]) * scale).toFloat()
                soft[y * AREA_W + x] = s
                level.v[y * AREA_W + x] = min(255, round(abs(s) * 16).toInt())
            }
        }
        m.run(level, w.x0, w.x1, w.y0, w.y1, noise)
        val least = (floor * floor).toFloat()
        var i = 0
        for (y in w.y0 until w.y1) for (o in y * AREA_W + w.x0 until y * AREA_W + w.x1) {
            val b = noise.v[o] * NOISE
            w.v[i++] = soft[o] / sqrt(b * b + least)
        }
    }

    companion object {
        const val AREA_X = SpotFinder.TIP_X - 40
        const val AREA_Y = SpotFinder.TIP_Y - 16
        const val AREA_W = 81
        const val AREA_H = 236

        /** Rows of the search strip the motion is taken from. */
        const val FLOW_H = AREA_Y + AREA_H + 24
        private val AREA = Area(SpotFinder.STRIP_W, FLOW_H, AREA_X, AREA_X + AREA_W, AREA_Y, AREA_Y + AREA_H)

        /** Lengths of streak: a faster drop leaves a longer one. */
        val SMEAR_MM = doubleArrayOf(4.5, 6.0, 8.0, 10.5, 13.5)

        /** From the median size of 16 levels per grey level to a standard deviation. */
        private const val NOISE = (1.4826 / 16).toFloat()
    }
}

/** Index [i] mirrored into 0..<n at the first and last one, which are not repeated (BORDER_REFLECT_101). */
private fun mirror(i: Int, n: Int): Int {
    if (i in 0 until n) return i
    val p = 2 * (n - 1)
    val k = Math.floorMod(i, p)
    return if (k < n) k else p - k
}
