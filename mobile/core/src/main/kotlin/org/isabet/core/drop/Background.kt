package org.isabet.core.drop

import kotlin.math.max
import kotlin.math.min

/** Images of [w] x [h] px, whose results are needed only at x in x0..<x1, y in y0..<y1. */
data class Area(val w: Int, val h: Int, val x0: Int, val x1: Int, val y0: Int, val y1: Int)

/**
 * The costly image step of [DropFinder]: how the frames before and after look
 * from the frame in between, with the smooth local motion taken out (Python
 * drop_fall.background). For each frame [frame] is called once, then
 * [neighbour] for either side.
 *
 * Every implementation gives the results of the OpenCV functions the Python
 * reference calls, up to rounding. [KotlinBackground] is the default; the app
 * has one on the OpenCV library itself. Used from one thread.
 */
interface Background {
    /** Where the steps' times go (profiling); null: nothing is timed. */
    var times: DropTimes?

    /**
     * The frame in between: the area.w x area.h px of [strip] from ([x], [y]) on.
     * Writes it, smoothed, to [out], at least inside [area].
     */
    fun frame(strip: GreyStrip, x: Int, y: Int, area: Area, out: Grey)

    /**
     * A neighbour, likewise from ([x], [y]) of its [strip]; ([dx], [dy]) is its
     * origin less the frame's. Writes how it would look from the frame to [out],
     * at least inside the area given to [frame].
     */
    fun neighbour(strip: GreyStrip, x: Int, y: Int, dx: Int, dy: Int, out: Grey)

    companion object {
        /** Half of the 41 px median: what a result depends on round its pixel. */
        const val REACH = 20
    }
}

/** [Background] in plain Kotlin. Keeps its buffers. */
class KotlinBackground : Background {
    /** Buffers for one image size. */
    private class Work(val w: Int, val h: Int) {
        val a = Grey(w, h)
        val b = Grey(w, h)
        val c = Grey(w, h) // b shifted onto a
        val v = Grey(w, h) // c moved along the flow
        val e = Grey(w, h)
        val e0 = Grey(w, h)
        val e1 = Grey(w, h)
        val fu = Plane(w, h)
        val fv = Plane(w, h)
        val coarse = Plane(w / 8, h / 8)
        val steady = Plane(w / 8, h / 8)
        val median = WideMedian(w)
    }

    override var times: DropTimes? = null

    private val flow = Flow()
    private var work: Work? = null
    private lateinit var area: Area

    override fun frame(strip: GreyStrip, x: Int, y: Int, area: Area, out: Grey) {
        this.area = area
        val z = work?.takeIf { it.w == area.w && it.h == area.h } ?: Work(area.w, area.h).also { work = it }
        timed(times, DropTimes.SMOOTH) { smooth(strip, x, y, z.a) }
        timed(times, DropTimes.FLOW) { flow.from(z.a) }
        for (r in area.y0 until area.y1) z.a.v.copyInto(out.v, r * area.w + area.x0, r * area.w + area.x0, r * area.w + area.x1)
    }

    private fun smooth(s: GreyStrip, x: Int, y: Int, out: Grey) = Images.smooth(s.grey, y * s.width + x, s.width, out)

    /**
     * The flow is used only where the wide surroundings (a median, so not the
     * drop itself) need it: on a plain wall it would otherwise follow the drop
     * and erase it.
     */
    override fun neighbour(strip: GreyStrip, x: Int, y: Int, dx: Int, dy: Int, out: Grey) {
        val z = work!!
        val (w, h, x0, x1, y0, y1) = area
        val t = times
        timed(t, DropTimes.SMOOTH) { smooth(strip, x, y, z.b) }
        timed(t, DropTimes.WARP) { Images.shift(z.b, dx, dy, z.c) }
        timed(t, DropTimes.FLOW) { flow.to(z.c, z.fu, z.fv) }
        // what the medians of the window can see
        val wx0 = max(0, x0 - Background.REACH)
        val wx1 = min(w, x1 + Background.REACH)
        val wy0 = max(0, y0 - Background.REACH)
        val wy1 = min(h, y1 + Background.REACH)
        timed(t, DropTimes.WARP) {
            for (f in listOf(z.fu, z.fv)) {
                Images.shrink(f, z.coarse)
                Images.median5(z.coarse, z.steady)
                Images.enlarge(z.steady, f, 1f, wx0, wx1, wy0, wy1)
            }
            for (r in wy0 until wy1) for (o in r * w + wx0 until r * w + wx1) {
                z.v.v[o] = Images.sample(z.c, (o - r * w) + z.fu.v[o], r + z.fv.v[o])
            }
            absDiff(z.a, z.c, z.e, wx0, wx1, wy0, wy1)
        }
        timed(t, DropTimes.MEDIAN) { z.median.run(z.e, x0, x1, y0, y1, z.e0) }
        timed(t, DropTimes.WARP) { absDiff(z.a, z.v, z.e, wx0, wx1, wy0, wy1) }
        timed(t, DropTimes.MEDIAN) { z.median.run(z.e, x0, x1, y0, y1, z.e1) }
        timed(t, DropTimes.WARP) {
            for (r in y0 until y1) for (o in r * w + x0 until r * w + x1) {
                out.v[o] = if (z.e0.v[o] <= z.e1.v[o] + 1) z.c.v[o] else z.v.v[o]
            }
        }
    }
}
