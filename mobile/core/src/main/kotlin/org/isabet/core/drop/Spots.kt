package org.isabet.core.drop

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** The method's own constants (Python FallParams), measured on recordings and frozen. */
data class FallParams(
    /** Searched length under the tip, mm. */
    val lenMm: Double = 45.0,
    /** Searched half width, mm. */
    val halfMm: Double = 5.0,
    /** Width of the bottle box, gives the scale, mm. */
    val bottleMm: Double = 22.0,
    /** Grey levels above the motion-compensated background. */
    val thr: Double = 5.0,
    /** Extra threshold per grey level/px of background gradient. */
    val edge: Double = 0.35,
    /** Sideways scatter around the drop's own vertical, mm. */
    val xMm: Double = 1.5,
    /** Largest distance from the free-fall curve, mm. */
    val fitMm: Double = 1.2,
    /** Spots on the curve. */
    val need: Int = 3,
    /** Longest fall looked at, ms. */
    val spanMs: Double = 160.0,
    /** Longest time between two spots of one fall, ms. */
    val gapMs: Double = 40.0,
    /** The mm scale is uncertain, so is the apparent g (times 9810 mm/s2). */
    val gLo: Double = 0.65,
    val gHi: Double = 1.45,
    /** More spots than this in one frame: something large moves. */
    val many: Int = 8,
    /** Share of changed pixels above which a frame is not judged. */
    val busy: Double = 0.25,
)

/** A small spot present in one frame but in neither neighbour. */
data class Spot(
    /** Under and beside the tip, mm. */
    val yMm: Double,
    val xMm: Double,
    val contrast: Double,
    /** The same place in the frame, mm. */
    val frameYMm: Double,
    val frameXMm: Double,
)

/** One camera frame with a known tip; without one (or cut off) [strip] is null. */
internal class Row(val tNs: Long) {
    val tMs = tNs / 1e6
    var mm = 0.0 // mm per px
    var ox = 0 // search strip origin in the frame, px
    var oy = 0
    var down = false // the tip is in the lower half of the bottle box
    var strip: GreyStrip? = null
    var spots: List<Spot> = emptyList()
}

/**
 * Finds the spots of one frame (Python drop_fall.spots): the neighbours are
 * brought onto the frame along the smooth local motion, and what differs from
 * both of them is kept. Only the searched window is worked out in full.
 * Keeps its buffers; use from one thread.
 */
internal class SpotFinder(private val p: FallParams) {
    /** Buffers for one strip height. */
    private class Work(val h: Int) {
        val a = Grey(STRIP_W, h)
        val b = Grey(STRIP_W, h)
        val c = Grey(STRIP_W, h) // b shifted onto a
        val v = Grey(STRIP_W, h) // c moved along the flow
        val e = Grey(STRIP_W, h)
        val e0 = Grey(STRIP_W, h)
        val e1 = Grey(STRIP_W, h)
        val bg = Array(2) { Grey(STRIP_W, h) }
        val u = Plane(STRIP_W, h)
        val w = Plane(STRIP_W, h)
        val coarse = Plane(STRIP_W / 8, h / 8)
        val steady = Plane(STRIP_W / 8, h / 8)
    }

    private var work: Work? = null
    private val flow = Flow()
    private val median = WideMedian(STRIP_W)

    /** Profiling only; null: nothing is timed. */
    var times: DropTimes? = null

    fun find(cur: Row, prev: Row, next: Row): List<Spot> {
        val t = times ?: return work(cur, prev, next)
        try {
            return work(cur, prev, next)
        } finally {
            t.frameDone()
        }
    }

    private fun work(cur: Row, prev: Row, next: Row): List<Spot> {
        val t = times
        val k = cur.mm
        val h = min(p.lenMm / k, (STRIP_H - TIP_Y - 1).toDouble()).toInt()
        if (h < 15) return emptyList()
        val rows = min(STRIP_H, TIP_Y + h + 24)
        val z = work?.takeIf { it.h == rows } ?: Work(rows).also { work = it }
        val half = (p.halfMm / k).toInt()
        val x0 = max(0, TIP_X - half)
        val x1 = min(STRIP_W, TIP_X + half + 1)
        timed(t, DropTimes.SMOOTH) { smooth(cur, z.a) }
        timed(t, DropTimes.FLOW) { flow.from(z.a) }
        listOf(prev, next).forEachIndexed { i, r ->
            timed(t, DropTimes.SMOOTH) { smooth(r, z.b) }
            background(z, r.ox - cur.ox, r.oy - cur.oy, z.bg[i], max(0, x0 - 2), min(STRIP_W, x1 + 2), TIP_Y - 2, min(rows, TIP_Y + h + 2))
        }
        val w = x1 - x0
        val m = timed(t, DropTimes.THRESHOLD) { difference(z, x0, w, h) }
        val on = timed(t, DropTimes.THRESHOLD) { changed(z, m, x0, w, h) } ?: return emptyList()
        val out = timed(t, DropTimes.BLOBS) { blobs(on, m, w, h).mapNotNull { spot(it, k, cur, x0) } }
        return if (out.size <= p.many) out else emptyList()
    }

    private fun smooth(r: Row, out: Grey) {
        val s = r.strip!!
        Images.smooth(s.grey, (r.oy - s.y0) * s.width + r.ox - s.x0, s.width, out)
    }

    /**
     * z.b as it would look from z.a, for the given window. The flow is used only
     * where the wide surroundings (a median, so not the drop itself) need it: on
     * a plain wall it would otherwise follow the drop and erase it.
     */
    private fun background(z: Work, dx: Int, dy: Int, out: Grey, x0: Int, x1: Int, y0: Int, y1: Int) {
        val t = times
        val w0 = if (t != null) System.nanoTime() else 0L
        Images.shift(z.b, dx, dy, z.c)
        val f0 = if (t != null) System.nanoTime() else 0L
        flow.to(z.c, z.u, z.w)
        val f1 = if (t != null) System.nanoTime() else 0L
        t?.add(DropTimes.FLOW, f1 - f0)
        // what the medians of the window can see
        val wx0 = max(0, x0 - REACH)
        val wx1 = min(STRIP_W, x1 + REACH)
        val wy0 = max(0, y0 - REACH)
        val wy1 = min(z.h, y1 + REACH)
        for (f in listOf(z.u, z.w)) {
            Images.shrink(f, z.coarse)
            Images.median5(z.coarse, z.steady)
            Images.enlarge(z.steady, f, 1f, wx0, wx1, wy0, wy1)
        }
        for (y in wy0 until wy1) for (o in y * STRIP_W + wx0 until y * STRIP_W + wx1) {
            z.v.v[o] = Images.sample(z.c, (o - y * STRIP_W) + z.u.v[o], y + z.w.v[o])
        }
        absDiff(z.a, z.c, z.e, wx0, wx1, wy0, wy1)
        val m0 = if (t != null) System.nanoTime() else 0L
        median.run(z.e, x0, x1, y0, y1, z.e0)
        val m1 = if (t != null) System.nanoTime() else 0L
        absDiff(z.a, z.v, z.e, wx0, wx1, wy0, wy1)
        val m2 = if (t != null) System.nanoTime() else 0L
        median.run(z.e, x0, x1, y0, y1, z.e1)
        val m3 = if (t != null) System.nanoTime() else 0L
        for (y in y0 until y1) for (o in y * STRIP_W + x0 until y * STRIP_W + x1) {
            out.v[o] = if (z.e0.v[o] <= z.e1.v[o] + 1) z.c.v[o] else z.v.v[o]
        }
        if (t != null) {
            val med = (m1 - m0) + (m3 - m2)
            t.add(DropTimes.MEDIAN, med)
            t.add(DropTimes.WARP, System.nanoTime() - w0 - (f1 - f0) - med)
        }
    }

    /** How far each pixel is from both backgrounds, on the same side (else 0). */
    private fun difference(z: Work, x0: Int, w: Int, h: Int): IntArray {
        val m = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val o = (y + TIP_Y) * STRIP_W + x0 + x
            val d1 = z.a.v[o] - z.bg[0].v[o]
            val d2 = z.a.v[o] - z.bg[1].v[o]
            m[y * w + x] = if (d1 > 0 && d2 > 0) min(d1, d2) else if (d1 < 0 && d2 < 0) min(-d1, -d2) else 0
        }
        return m
    }

    /** The pixels over the threshold, or null when too much of the window changed. */
    private fun changed(z: Work, m: IntArray, x0: Int, w: Int, h: Int): BooleanArray? {
        // background gradient, one pixel wider than the window for the 3 x 3 maximum
        val gw = w + 2
        val g = FloatArray(gw * (h + 2))
        for (y in -1..h) for (x in -1..w) {
            val fy = y + TIP_Y
            val fx = x + x0
            if (fx !in 0 until STRIP_W || fy !in 0 until z.h) continue
            g[(y + 1) * gw + x + 1] = max(slope(z.bg[0], fx, fy), slope(z.bg[1], fx, fy))
        }
        val base = max(p.thr, 4 * medianOf(m))
        val edge = p.edge.toFloat()
        val on = BooleanArray(w * h)
        var count = 0
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            for (j in 0..2) for (i in 0..2) s = max(s, g[(y + j) * gw + x + i])
            if (m[y * w + x] > base + edge * s) {
                on[y * w + x] = true
                count++
            }
        }
        return if (count.toDouble() / (w * h) > p.busy) null else on
    }

    private fun slope(b: Grey, x: Int, y: Int): Float {
        val l = if (x == 0) 1 else x - 1
        val r = if (x == b.w - 1) b.w - 2 else x + 1
        val a = (if (y == 0) 1 else y - 1) * b.w
        val c = (if (y == b.h - 1) b.h - 2 else y + 1) * b.w
        val m = y * b.w
        val v = b.v
        val gx = (v[a + r] - v[a + l] + 2 * (v[m + r] - v[m + l]) + v[c + r] - v[c + l]) * 0.125
        val gy = (v[c + l] - v[a + l] + 2 * (v[c + x] - v[a + x]) + v[c + r] - v[a + r]) * 0.125
        return sqrt(gx * gx + gy * gy).toFloat()
    }

    /** Median of values 0..255; the mean of the two middle ones for an even count. */
    private fun medianOf(m: IntArray): Double {
        val n = IntArray(256)
        for (v in m) n[v]++
        fun at(k: Int): Int {
            var left = k
            var v = 0
            while (left >= n[v]) left -= n[v++]
            return v
        }
        return (at((m.size - 1) / 2) + at(m.size / 2)) / 2.0
    }

    /** Pixels joined by sides or corners. */
    private class Blob(var x0: Int, var y0: Int) {
        var x1 = x0
        var y1 = y0
        var n = 0
        var sx = 0L
        var sy = 0L
        var peak = 0
    }

    private fun blobs(on: BooleanArray, m: IntArray, w: Int, h: Int): List<Blob> {
        val out = ArrayList<Blob>()
        val open = IntArray(w * h)
        for (start in on.indices) {
            if (!on[start]) continue
            val b = Blob(start % w, start / w)
            out.add(b)
            var n = 0
            open[n++] = start
            on[start] = false
            while (n > 0) {
                val o = open[--n]
                val x = o % w
                val y = o / w
                b.n++
                b.sx += x
                b.sy += y
                b.x0 = min(b.x0, x); b.x1 = max(b.x1, x)
                b.y0 = min(b.y0, y); b.y1 = max(b.y1, y)
                for (j in max(0, y - 1)..min(h - 1, y + 1)) for (i in max(0, x - 1)..min(w - 1, x + 1)) {
                    val q = j * w + i
                    if (on[q]) {
                        on[q] = false
                        open[n++] = q
                    }
                }
            }
            for (y in b.y0..b.y1) for (x in b.x0..b.x1) b.peak = max(b.peak, m[y * w + x])
        }
        return out
    }

    /** The blob as a spot, if it has a drop's size and shape. */
    private fun spot(b: Blob, k: Double, cur: Row, x0: Int): Spot? {
        val w = (b.x1 - b.x0 + 1) * k
        val h = (b.y1 - b.y0 + 1) * k
        val cx = b.sx.toDouble() / b.n
        val cy = b.sy.toDouble() / b.n
        val y = cy * k
        val tallest = 6 + sqrt(2 * G_MM_S2 * max(y, 1.0)) * 0.034 // a faster drop leaves a longer streak
        val drop = b.n >= 5 && w in 0.7..6.5 && h >= 0.8 && h <= tallest && h >= 0.5 * w && y > 1.5
        if (!drop) return null
        return Spot(y, (cx + x0 - TIP_X) * k, b.peak.toDouble(), (cur.oy + TIP_Y + cy) * k, (cur.ox + x0 + cx) * k)
    }

    internal companion object {
        /** The search strip: [STRIP_W] wide, the tip at ([TIP_X], [TIP_Y]), upright frame px. */
        const val TIP_X = 80
        const val TIP_Y = 30
        const val STRIP_W = 160
        const val STRIP_H = 310
        const val G_MM_S2 = 9810.0
        const val REACH = 20 // half of the 41 px median
    }
}
