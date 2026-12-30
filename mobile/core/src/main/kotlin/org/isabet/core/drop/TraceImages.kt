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

    // once a trace has looked at it, see [GoneFinder.look]
    var sides: List<Side> = emptyList() // against the frame before and the one after
    var maps: Array<TraceMap?>? = null
    var sees = 0..0 // the rows of the sides that the maps depend on
    var sure = false // the maps are the values, and not only bounds

    /** When its starts were due: the newest frame, which had no next one yet to be judged by. */
    var newest = NOT_YET

    /** What [GoneFinder.note] was at that time. */
    var note: Any? = null

    companion object {
        const val NOT_YET = Int.MAX_VALUE
    }
}

/**
 * What is in a frame and not in one neighbour: frame less neighbour, per pixel of the
 * area. [UNKNOWN] where only the motion between the two can tell.
 */
internal class Side {
    val d = ShortArray(TraceImages.AREA_W * TraceImages.AREA_H)

    /** Rows with an unknown pixel. */
    val open = BooleanArray(TraceImages.AREA_H)

    fun open(rows: IntRange) = rows.any { open[it] }

    companion object {
        const val UNKNOWN: Short = 999
    }
}

/**
 * What is new in one frame, for one length of streak, inside a window of the area, row
 * by row: how much lighter it is at most, and how much darker at most. Once nothing is
 * unknown these are the same number with opposite signs.
 */
internal class TraceMap(val x0: Int, val y0: Int, val x1: Int, val y1: Int) {
    val light = FloatArray((x1 - x0) * (y1 - y0))
    val dark = FloatArray((x1 - x0) * (y1 - y0))

    fun index(x: Int, y: Int) = (y - y0) * (x1 - x0) + x - x0
}

/**
 * The image steps of [GoneFinder] (Python GoneFinder._new): what is in a frame
 * and in neither neighbour, smoothed over a streak, in units of the noise round
 * it. Coordinates are those of the area ([AREA_W] x [AREA_H] px, the search strip
 * from ([AREA_X], [AREA_Y]) on). Keeps its buffers; use from one thread.
 *
 * The motion between two frames is the costly part, and most pixels do not need it:
 * [Background] uses it only where the wide surroundings changed by more than a grey
 * level, and that is cheap to see ([still]). For the other pixels [maps] first gives
 * bounds, which hold whatever the motion is. [moved] makes a side complete.
 */
internal class TraceImages(private val floor: Double, private val background: () -> Background) {
    private var made: Background? = null
    private val a = Grey(SpotFinder.STRIP_W, FLOW_H)
    private val c = Grey(SpotFinder.STRIP_W, FLOW_H)
    private val columns = IntArray(AREA_W + 2 * Background.REACH)
    private val smoothed = Array(3) { Grey(SpotFinder.STRIP_W, FLOW_H) }
    private val smoothedOf = arrayOfNulls<TraceFrame>(3)

    // the least and the most a pixel can differ from both neighbours, and their sums (see [sumUp])
    private val least = IntArray(AREA_W * AREA_H)
    private val most = IntArray(AREA_W * AREA_H)
    private val across = IntArray(AREA_W * AREA_H)
    private var leastDown = IntArray(0)
    private var mostDown = IntArray(0)
    private val level = Grey(AREA_W, AREA_H)
    private val noise = Grey(AREA_W, AREA_H)
    private val softLeast = FloatArray(AREA_W * AREA_H)
    private val softMost = FloatArray(AREA_W * AREA_H)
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

    /**
     * [f] against the frame before and the one after as far as it is certain without
     * the motion, in the rows it is looked at ([TraceFrame.sees]): where the median
     * change in the 41 x 41 px round a pixel is a grey level at most, that is where more
     * than half of them changed no more than that, [Background] takes the neighbour as
     * it is.
     */
    fun still(before: TraceFrame, f: TraceFrame, after: TraceFrame): List<Side> = timed(times, DropTimes.STILL) {
        listOf(before, after).map { o ->
            val a = smooth(f)
            Images.shift(smooth(o), o.ox - f.ox, o.oy - f.oy, c)
            still(a, c, f.sees)
        }
    }

    private fun still(a: Grey, c: Grey, rows: IntRange): Side {
        val side = Side()
        val r = Background.REACH
        columns.fill(0)
        for (y in rows.first - r until rows.first + r) count(a, c, y, 1)
        for (y in rows) {
            count(a, c, y + r, 1)
            var n = 0
            for (x in 0 until 2 * r) n += columns[x]
            val from = (AREA_Y + y) * a.w + AREA_X
            for (x in 0 until AREA_W) {
                n += columns[x + 2 * r]
                val known = n > (2 * r + 1) * (2 * r + 1) / 2
                side.d[y * AREA_W + x] = if (known) (a.v[from + x] - c.v[from + x]).toShort() else Side.UNKNOWN
                if (!known) side.open[y] = true
                n -= columns[x]
            }
            count(a, c, y - r, -1)
        }
        return side
    }

    /** The smoothed search strip of [f]. The last three are kept: the next frame looked at needs two of them again. */
    private fun smooth(f: TraceFrame): Grey {
        val i = f.number % smoothed.size
        val out = smoothed[i]
        if (smoothedOf[i] !== f) f.strip!!.let { Images.smooth(it.grey, (f.oy - it.y0) * it.width + f.ox - it.x0, it.width, out) }
        smoothedOf[i] = f
        return out
    }

    /** Adds the pixels of row [y] of the area that changed by a grey level at most to the [columns], [by] each; the edge is repeated. */
    private fun count(a: Grey, c: Grey, y: Int, by: Int) {
        val from = (AREA_Y + y).coerceIn(0, a.h - 1) * a.w + AREA_X - Background.REACH
        for (x in columns.indices) columns[x] += by and ((abs(a.v[from + x] - c.v[from + x]) - 2) shr 31)
    }

    /** Fills in the rows of [side] that [still] left open, with the motion from [f] to its neighbour [o]; the costly step. */
    fun moved(f: TraceFrame, o: TraceFrame, side: Side) {
        val y0 = f.sees.first { side.open[it] } / ROWS_STEP * ROWS_STEP
        val y1 = min(AREA_H, (f.sees.last { side.open[it] } / ROWS_STEP + 1) * ROWS_STEP)
        val s = f.strip!!
        val q = o.strip!!
        val step = prepare()
        step.frame(s, f.ox - s.x0, f.oy - s.y0, Area(a.w, a.h, AREA_X, AREA_X + AREA_W, AREA_Y + y0, AREA_Y + y1), a)
        step.neighbour(q, o.ox - q.x0, o.oy - q.y0, o.ox - f.ox, o.oy - f.oy, c)
        for (y in y0 until y1) if (side.open[y]) {
            val from = (AREA_Y + y) * a.w + AREA_X
            for (x in 0 until AREA_W) if (side.d[y * AREA_W + x] == Side.UNKNOWN) side.d[y * AREA_W + x] = (a.v[from + x] - c.v[from + x]).toShort()
            side.open[y] = false
        }
    }

    /** The rows of the area that the maps of [f] depend on: more than any pixel of a window sees. */
    fun sees(f: TraceFrame): IntRange {
        val all = f.maps!!.indices.mapNotNull { i ->
            f.maps!![i]?.let { w ->
                val by = noiseReach(f.mm) + px(SMEAR_MM[i], f.mm)
                w.y0 - by until w.y1 + by
            }
        }
        return max(0, all.minOf { it.first })..min(AREA_H - 1, all.maxOf { it.last })
    }

    /**
     * Fills in the maps of [f] from its two sides: for each window its own length of
     * streak ([SMEAR_MM]); null where none is wanted. The values when it is
     * [TraceFrame.sure], and bounds until then.
     */
    fun maps(f: TraceFrame) = timed(times, DropTimes.NOISE) {
        val wide = px(3.0, f.mm)
        val reach = px(SMEAR_MM.last(), f.mm) // rows added above and below
        val r = noiseReach(f.mm)
        val m = median?.takeIf { it.r == r } ?: WideMedian(AREA_W, r).also { median = it }
        bounds(f.sides[0].d, f.sides[1].d)
        mostDown = sumUp(most, wide, reach, mostDown)
        if (!f.sure) leastDown = sumUp(least, wide, reach, leastDown)
        for ((i, w) in f.maps!!.withIndex()) if (w != null) map(w, m, wide, px(SMEAR_MM[i], f.mm), reach, f.sure)
    }

    private fun px(length: Double, mm: Double) = max(3, round(length / mm).toInt())

    /** The noise is the median of a square, this far to each side. */
    private fun noiseReach(mm: Double) = min(255, 2 * round(7.5 / mm).toInt() + 1) / 2

    /** What differs from both neighbours on the same side, the smaller of the two: between [least] and [most]. */
    private fun bounds(p: ShortArray, q: ShortArray) {
        for (i in p.indices) {
            val d1 = p[i].toInt()
            val d2 = q[i].toInt()
            val open = Side.UNKNOWN.toInt()
            if (d1 != open && d2 != open) {
                val v = if (d1 > 0 && d2 > 0) min(d1, d2) else if (d1 < 0 && d2 < 0) max(d1, d2) else 0
                least[i] = v
                most[i] = v
            } else {
                val known = d1 != open || d2 != open
                val d = if (d1 != open) d1 else d2
                least[i] = if (known) min(d, 0) else -255
                most[i] = if (known) max(d, 0) else 255
            }
        }
    }

    /** cv2.blur of [d] as sums: the result at row y holds, per column, the sum of the rows before y, mirrored at the edges. */
    private fun sumUp(d: IntArray, wide: Int, reach: Int, buffer: IntArray): IntArray {
        val rows = AREA_H + 2 * reach
        val down = if (buffer.size < (rows + 1) * AREA_W) IntArray((rows + 1) * AREA_W) else buffer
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
        return down
    }

    /** Bounds only when not [sure]: the noise is then taken as low as it can be, and a value on the other side of 0 as 0. */
    private fun map(w: TraceMap, m: WideMedian, wide: Int, tall: Int, reach: Int, sure: Boolean) {
        // the smoothed difference wherever the median of the window looks
        val x0 = max(0, w.x0 - m.r)
        val x1 = min(AREA_W, w.x1 + m.r)
        val scale = 1.0 / (wide * tall)
        val low = if (sure) softMost else softLeast
        for (y in max(0, w.y0 - m.r) until min(AREA_H, w.y1 + m.r)) {
            val top = (y + reach - tall / 2) * AREA_W
            val end = top + tall * AREA_W
            val o = y * AREA_W
            for (x in x0 until x1) softMost[o + x] = ((mostDown[end + x] - mostDown[top + x]) * scale).toFloat()
            if (!sure) for (x in x0 until x1) softLeast[o + x] = ((leastDown[end + x] - leastDown[top + x]) * scale).toFloat()
            for (x in o + x0 until o + x1) level.v[x] = min(255, round(max(0f, max(low[x], -softMost[x])) * 16).toInt())
        }
        m.run(level, w.x0, w.x1, w.y0, w.y1, noise)
        val still = (floor * floor).toFloat()
        val zero = if (sure) Float.NEGATIVE_INFINITY else 0f
        var i = 0
        for (y in w.y0 until w.y1) for (o in y * AREA_W + w.x0 until y * AREA_W + w.x1) {
            val b = noise.v[o] * NOISE
            val by = sqrt(b * b + still)
            w.light[i] = max(softMost[o], zero) / by
            w.dark[i++] = max(-low[o], zero) / by
        }
    }

    companion object {
        const val AREA_X = SpotFinder.TIP_X - 40
        const val AREA_Y = SpotFinder.TIP_Y - 16
        const val AREA_W = 81
        const val AREA_H = 236

        /** Rows of the search strip the motion is taken from. */
        const val FLOW_H = AREA_Y + AREA_H + 24

        /** The rows [moved] asks for start and end at a multiple of this: a few dozen areas and not thousands. */
        private const val ROWS_STEP = 32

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
