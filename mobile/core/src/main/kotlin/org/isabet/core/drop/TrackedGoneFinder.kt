package org.isabet.core.drop

import org.isabet.core.Box
import org.isabet.core.Point
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Settings of [TrackedGoneFinder] (Python TrackParams): version 3 is version 2 ([GoneParams]) and these. */
data class TrackParams(
    /** Strips and tips kept for following and checking, ms. */
    val keepMs: Double = 1500.0,
    /** A frame this much older than the newest one has had its tip, if any, ms. */
    val lateMs: Double = 150.0,
    /** The bottle followed: from here to here above the tip, and this far to both sides, mm. */
    val patchFromMm: Double = 7.0,
    val patchToMm: Double = 22.0,
    val patchSideMm: Double = 5.0,
    /** Less of it than this fits in the strip: no patch, mm. */
    val patchMinMm: Double = 2.0,
    /** The nozzle moves at most this much in one frame, mm. */
    val stepMm: Double = 3.0,
    /** Likeness of a match, at least. */
    val good: Double = 0.8,
    /** Any other peak is lower by at least this. */
    val unique: Double = 0.1,
    /** Tips this long before a gap give the tip's place on the bottle, ms. */
    val medianMs: Double = 300.0,
    /** A real tip against the followed one or the bottle: sideways and along the bottle, mm. */
    val agreeSideMm: Double = 2.0,
    val agreeAlongMm: Double = 8.0,
    /** The nozzle after against before: at most this much bigger or smaller. */
    val size: Double = 0.04,
    /** And at most this far in the picture, mm; null: no limit. */
    val stillMm: Double? = 8.0,
    /** Version 2 judges a release t from the frames t - [afterMs] ... t + [beforeMs]. */
    val beforeMs: Double = 175.0,
    val afterMs: Double = 135.0,
)

/** A drop of version 2 that version 3 did not pass on, and why. */
data class DropStopped(val releaseNs: Long, val why: String)

/**
 * Version 3 of the gone finder (Python drop_gone_track): [GoneFinder] unchanged, fed
 * through the gaps between tips by following the bottle in the strips, and its drops
 * checked. If this differs from the Python reference, this is wrong.
 *
 * - **Following:** when no tip has come for longer than version 2 joins, a patch of the
 *   bottle above the last tip is looked for from frame to frame. Every match must be good
 *   and unique; otherwise there is no tip until the next real one.
 * - **Checks:** the next real tip must be where the bottle was followed to, two real tips
 *   must not jump against the bottle, and after a release the nozzle must be found where
 *   the tip says, at the same size and not far away.
 *
 * **What it costs.** Everything runs on the drop thread; the camera only leaves its strip
 * ([offer]). What arrives waits in a row and is handled in that order, in small steps
 * (a match, a frame for version 2, a motion). A call begins no new step once the camera
 * frame's share of time ([workNs]) is used up; the next call goes on from there. This
 * changes when a drop is reported, and nothing else: each drop is judged by what was known
 * when its last frame arrived ([Moment]).
 */
class TrackedGoneFinder(
    val params: TrackParams = TrackParams(),
    val gone: GoneParams = GoneParams(),
    private val clock: () -> Long = System::nanoTime,
    private val correlation: () -> Correlation = ::KotlinCorrelation,
    /** A call begins new steps for this long per camera frame, ns. */
    private val workNs: Long = WORK_NS,
    background: () -> Background = ::KotlinBackground,
) : GoneSearch {
    private val inner = GoneFinder(gone, clock, background)
    private var made: Likeness? = null

    /** Created on the drop thread, as loading a library takes a while. */
    private val like: Likeness
        get() = made ?: Likeness(correlation()).also { made = it }

    private class RealTip(val tNs: Long, val tip: Point, val bottle: Box)
    private class NoTip(val tNs: Long)
    private object End

    /** What version 2 was given: a real tip or a followed one. */
    private class Fed(val tNs: Long, val tip: Point, val bottle: Box) {
        val tMs = tNs / 1e6
    }

    /** What was known when version 2 had all frames for a decision: the arrival it was, the newest tip and strip. */
    private class Moment(val arrival: Int, val fedNs: Long, val stripNs: Long)

    /** Drops released in this time are not passed on, if they were decided with this arrival or later. */
    private class Block(val fromMs: Double, val toMs: Double, val why: String, val arrival: Int)

    /** The bottle above a tip: where its top left corner is (frame px), and its pixels. */
    private class Patch(val left: Int, val top: Int, val grey: Piece)

    /** A stretch without real tips, being followed. */
    private class Gap(val startNs: Long, val bottle: Box, val patch: Patch?) {
        var x = patch?.left?.toDouble() ?: 0.0 // of the patch's top left corner in the frame [atNs]
        var y = patch?.top?.toDouble() ?: 0.0
        val x0 = x
        val y0 = y
        var atNs = startNs
        var dx = 0.0 // from there to the tip
        var dy = 0.0
        var failed = patch == null
        val tips = HashMap<Long, Point>() // followed
        var firstNs = NONE // the first and last of them given to version 2
        var lastNs = NONE
    }

    private val arrived = ArrayDeque<Any>() // not handled yet
    private var arrival = 0 // the one being handled
    private var handled = 0 // the last one that is done
    private var handling: Iterator<Unit>? = null
    private val decisions = ArrayDeque<Decision>() // of version 2, to be checked
    private var checking: Iterator<Unit>? = null

    private val strips = ArrayDeque<GreyStrip>()
    private val tips = ArrayDeque<RealTip>()
    private val fed = ArrayDeque<Fed>()
    private var fedNs = NONE
    private var gap: Gap? = null
    private val blocks = ArrayList<Block>()

    private var out = ArrayList<DropGone>()
    private var left = 0L // of the camera frame's share of time, ns

    override val fps get() = inner.fps
    override val framesLooked get() = inner.framesLooked
    override val framesTraced get() = inner.framesTraced
    override val motions get() = inner.motions
    override var times: DropTimes? by inner::times

    /** Frames given a followed tip, since the start. */
    var followed = 0
        private set

    /** Drops of version 2 that the last call did not pass on. */
    var stopped: List<DropStopped> = emptyList()
        private set

    /** Camera frames that wait to be handled. More than [mostWaiting]: all is forgotten and begins anew. */
    val waiting get() = arrived.count { it is GreyStrip }
    internal var mostWaiting = MOST_WAITING

    /** How often that happened. */
    var restarts = 0
        private set

    /** For the tests: every followed tip, every block, and what the check of a drop's place measured. */
    internal var onFollowed: ((tNs: Long, tip: Point) -> Unit)? = null
    internal var onBlock: ((fromNs: Long, toNs: Long, why: String) -> Unit)? = null
    internal var onSpot: ((size: Double, movedMm: Double) -> Unit)? = null

    // ---- the calls -------------------------------------------------------------------

    override val stripsAreTimer get() = true

    override fun offer(s: GreyStrip): () -> List<DropGone> = { onStrip(s) }

    /**
     * Every camera frame, in time order and in order with the tips. The camera clock: it moves
     * the following and the timer on to [TrackParams.lateMs] before it, so a drop comes in time
     * even when no tip comes again.
     */
    fun onStrip(s: GreyStrip): List<DropGone> {
        if (waiting >= mostWaiting) {
            reset()
            restarts++
        }
        left = workNs
        return arrive(s)
    }

    /** A tip the safety filter let through, for the frame at [tNs], with the [bottle] box it was found in (frame px). */
    override fun onTip(tNs: Long, tip: Point, bottle: Box): List<DropGone> = arrive(RealTip(tNs, tip, bottle))

    /** The timer: the frame at [tNs] was looked at and has no tip. In the order of the frames, between [onTip]. */
    override fun onNoTip(tNs: Long): List<DropGone> = arrive(NoTip(tNs))

    /** The recording is over: what is still undecided. Frames after the last tip had none. */
    override fun flush(): List<DropGone> {
        left = Long.MAX_VALUE / 2
        return arrive(End).also { left = 0 }
    }

    override fun reset() {
        inner.reset()
        arrived.clear()
        arrival = 0
        handled = 0
        handling = null
        decisions.clear()
        checking = null
        strips.clear()
        tips.clear()
        fed.clear()
        fedNs = NONE
        gap = null
        blocks.clear()
        view = null
        stopped = emptyList()
        left = 0
    }

    /** As [GoneFinder.prepare]: loads what has to be loaded, and goes through all of it once on made-up strips. */
    override fun prepare() {
        inner.prepare()
        val step = inner.step()
        val sums = correlation()
        made = Likeness(sums)
        val other = TrackedGoneFinder(params, gone, clock, { sums }) { step }
        val noise = java.util.Random(1)
        val scene = ByteArray((GreyStrip.WIDTH + FRAMES) * GreyStrip.HEIGHT).also(noise::nextBytes)
        val x = GreyStrip.WIDTH / 2.0
        val y = GreyStrip.MARGIN + SpotFinder.TIP_Y.toDouble()
        for (i in 0 until FRAMES) {
            val t = 1_000 * MS + i * 16 * MS
            // the picture moves by a pixel a frame; no tip in the middle
            val grey = ByteArray(GreyStrip.WIDTH * GreyStrip.HEIGHT) { scene[it / GreyStrip.WIDTH * (GreyStrip.WIDTH + FRAMES) + it % GreyStrip.WIDTH + i] }
            other.onStrip(GreyStrip(t, 0, 0, GreyStrip.WIDTH, GreyStrip.HEIGHT, grey))
            if (i % 3 == 0 && i !in FRAMES / 3..FRAMES * 2 / 3) other.onTip(t, Point(x - i, y), Box(x - i - 30, y - 100, x - i + 30, y + 8, 1.0, "bottle"))
        }
        other.flush()
        other.checkNow((1_000 + FRAMES * 8).toDouble())
        step.times = times // the other one, which is not timed, has taken it off
    }

    /** For [prepare]: the check of a drop let go at [t0] ms. */
    private fun checkNow(t0: Double) {
        val now = Moment(arrival, fedNs, strips.last().tNs)
        for (step in iterator { sameSpot(t0, now) }) Unit
    }

    // ---- the work, in steps -------------------------------------------------------------

    private fun arrive(a: Any): List<DropGone> {
        inner.newCall()
        out = ArrayList(0)
        stopped = emptyList()
        arrived.addLast(a)
        val until = clock() + left
        while (step(until) && clock() < until) Unit
        left = max(0, until - clock())
        times?.frameDone()
        return out
    }

    /**
     * Does the next step, of a drop's check first, then of what arrived, then of version 2's
     * own work, which goes on by itself until [until]. False: nothing is left to do.
     */
    private fun step(until: Long): Boolean {
        val d = decisions.firstOrNull()
        if (d != null && (d.note as Moment).arrival <= handled) {
            val c = checking ?: iterator { check(d) }.also { checking = it }
            if (c.hasNext()) {
                c.next()
            } else {
                checking = null
                decisions.removeFirst()
            }
            return true
        }
        if (handling == null && arrived.isNotEmpty()) {
            val a = arrived.removeFirst()
            arrival++
            handling = iterator { handle(a) }
        }
        handling?.let { h ->
            if (h.hasNext()) {
                h.next()
            } else {
                handling = null
                handled = arrival
            }
            return true
        }
        return decisions.addAll(inner.settle(until))
    }

    private suspend fun SequenceScope<Unit>.handle(a: Any) {
        when (a) {
            is GreyStrip -> {
                if (strips.isNotEmpty() && a.tNs <= strips.last().tNs) return
                inner.onStrip(a)
                strips.addLast(a)
                val needed = neededMs()
                while (a.tNs - strips.first().tNs > params.keepMs * MS && strips.first().tNs / 1e6 < needed) strips.removeFirst()
                noTipUntil(a.tNs - (params.lateMs * MS).toLong())
            }
            is NoTip -> noTipUntil(a.tNs)
            is RealTip -> tip(a)
            else -> {
                strips.lastOrNull()?.let { follow(it.tNs) }
                gap = null
                note()
                inner.end()
            }
        }
    }

    private suspend fun SequenceScope<Unit>.tip(a: RealTip) {
        val last = tips.lastOrNull()
        if (last != null && a.tNs <= last.tNs) return
        follow(a.tNs, check = true) // the frames before it had no tip
        val g = gap
        if (g != null) {
            if (g.lastNs != NONE && !g.failed) {
                val seen = g.tips[a.tNs]
                if (seen == null || !agree(a.tip.x - seen.x, a.tip.y - seen.y, a.bottle)) block(g.firstNs, g.lastNs, "gap: disagree")
            }
            gap = null
        } else if (last != null) {
            yield(Unit)
            if (jumped(last, a)) block(last.tNs, a.tNs, "jump")
        }
        if (a.tNs > fedNs && strips.isNotEmpty()) feed(a.tNs, a.tip, a.bottle)
        tips.addLast(a)
        while (a.tNs - tips.first().tNs > params.keepMs * MS) tips.removeFirst()
    }

    /** The frames after the last real tip, up to [tNs], have none: follow, and where that gives no tip, let version 2's time move on. */
    private suspend fun SequenceScope<Unit>.noTipUntil(tNs: Long) {
        if (tips.isEmpty() || tNs <= tips.last().tNs) return
        follow(tNs)
        if (fedNs < tNs) {
            note()
            inner.pass(tNs)
        }
    }

    private fun feed(tNs: Long, tip: Point, bottle: Box) {
        fedNs = tNs
        fed.addLast(Fed(tNs, tip, bottle))
        val needed = neededMs()
        while (tNs - fed.first().tNs > params.keepMs * MS && fed.first().tMs < needed) fed.removeFirst()
        note()
        inner.take(tNs, tip, bottle)
    }

    private fun note() {
        inner.note = Moment(arrival, fedNs, strips.lastOrNull()?.tNs ?: NONE)
    }

    /** Drops that are still to be decided or checked need nothing older than this. */
    private fun neededMs() = min(inner.waitsSinceMs, decisions.firstOrNull()?.let { it.drop.releaseNs / 1e6 } ?: Double.POSITIVE_INFINITY) - NEEDED_MS

    private suspend fun SequenceScope<Unit>.check(d: Decision) {
        val at = d.note as Moment
        val t = d.drop.releaseNs / 1e6
        val why = blocks.firstOrNull { it.arrival <= at.arrival && t >= it.fromMs && t <= it.toMs }?.why ?: sameSpot(t, at)
        if (why == null) out.add(d.drop) else stopped = stopped + DropStopped(d.drop.releaseNs, why)
    }

    /** Drops whose frames reach from [fromNs] to [toNs] do not count, but for those reported already. */
    private fun block(fromNs: Long, toNs: Long, why: String) {
        onBlock?.invoke(fromNs, toNs, why)
        val old = min(strips.lastOrNull()?.let { it.tNs / 1e6 } ?: 0.0, neededMs()) - 2 * params.keepMs
        blocks.removeAll { it.toMs <= old }
        blocks.add(Block(fromNs / 1e6 - params.beforeMs, toNs / 1e6 + params.afterMs, why, arrival))
    }

    // ---- following the bottle -------------------------------------------------------------

    private fun mm(b: Box) = gone.bottleMm / max(20.0, min(b.x2 - b.x1, b.y2 - b.y1))

    private fun samePx(mm: Double) = params.agreeSideMm / mm

    /** The strip of the frame at [tNs], if it was still held when [newestNs] was the newest. */
    private fun strip(tNs: Long, newestNs: Long = strips.last().tNs): GreyStrip? {
        if (newestNs - tNs > params.keepMs * MS) return null
        for (i in strips.indices.reversed()) {
            val s = strips[i]
            if (s.tNs == tNs) return s
            if (s.tNs < tNs) return null
        }
        return null
    }

    /**
     * The patch above the tip at ([x], [y]) in [s]. It ends a frame's step below the top of
     * the strip; null if too little of it is left, or it is flat.
     */
    private fun patch(s: GreyStrip?, x: Double, y: Double, mm: Double): Patch? {
        if (s == null) return null
        val side = rnd(params.patchSideMm / mm)
        val top = max(rnd(y - params.patchToMm / mm), s.y0 + ceil(params.stepMm / mm).toInt())
        val bottom = rnd(y - params.patchFromMm / mm)
        if (bottom - top < max(8.0, params.patchMinMm / mm)) return null
        val w = 2 * side + 1
        val h = bottom - top
        val lx = rnd(x) - side - s.x0
        val ly = top - s.y0
        if (lx < 0 || ly < 0 || lx + w > s.width || ly + h > s.height) return null
        val p = Piece(s.grey, ly * s.width + lx, s.width, w, h)
        var sum = 0L
        var squares = 0L
        for (r in 0 until h) for (c in 0 until w) {
            val g = p.px[p.off + r * p.stride + c].toInt() and 0xFF
            sum += g
            squares += g * g
        }
        val n = w.toLong() * h
        if (n * squares - sum * sum < n * n) return null // flat: a standard deviation under 1
        return Patch(lx + s.x0, top, p)
    }

    /** A part of a strip, corners in frame px: what is worked out for it serves every search inside it. */
    private class View(private val s: GreyStrip, val x1: Int, val y1: Int, private val x2: Int, private val y2: Int) {
        val grey = Piece(s.grey, (y1 - s.y0) * s.width + x1 - s.x0, s.width, x2 - x1, y2 - y1)

        fun holds(o: GreyStrip, ox1: Int, oy1: Int, ox2: Int, oy2: Int) = o === s && ox1 >= x1 && oy1 >= y1 && ox2 <= x2 && oy2 <= y2
    }

    private var view: View? = null

    /** Where [search] put its first place, frame px. */
    private var placeX = 0
    private var placeY = 0

    /**
     * Compares [part] with [s] ([like]), its top left corner placed [rx] and [ry] px round
     * ([left], [top]) as far as the strip holds it. False: it holds too little.
     */
    private fun search(s: GreyStrip, part: Piece, left: Int, top: Int, rx: Int, ry: Int): Boolean {
        val x1 = max(left - rx, s.x0)
        val y1 = max(top - ry, s.y0)
        val x2 = min(left + rx + part.w, s.x0 + s.width)
        val y2 = min(top + ry + part.h, s.y0 + s.height)
        if (x2 - x1 < part.w + 2 || y2 - y1 < part.h + 2) return false
        val v = view?.takeIf { it.holds(s, x1, y1, x2, y2) } ?: View(s, x1, y1, x2, y2).also { view = it }
        timed(times, DropTimes.MATCH) { like.of(v.grey, part, Places(x1 - v.x1, y1 - v.y1, x2 - x1 - part.w + 1, y2 - y1 - part.h + 1)) }
        placeX = x1
        placeY = y1
        return true
    }

    /**
     * Where the top left corner of [part] is in [s], looked for [r] px round ([x], [y]);
     * null if the match is weak, not unique, on the edge of the search or out of the strip.
     */
    private fun match(s: GreyStrip, part: Piece, x: Double, y: Double, r: Int, samePx: Double): Point? {
        if (!search(s, part, rnd(x), rnd(y), r, r)) return null
        val m = like
        val at = m.peak()
        val bx = at % m.w
        val by = at / m.w
        if (bx == 0 || bx == m.w - 1 || by == 0 || by == m.h - 1) return null // it may be further
        val best = m[bx, by]
        if (!(best >= params.good)) return null
        // other peaks; those closer than samePx are the same place
        for (v in 0 until m.h) for (u in 0 until m.w) {
            if (!(m[u, v] > best - params.unique)) continue
            if ((v - by) * (v - by) + (u - bx) * (u - bx) > samePx * samePx && isTop(m, u, v)) return null
        }
        val fx = top(m[bx - 1, by], best, m[bx + 1, by])
        val fy = top(m[bx, by - 1], best, m[bx, by + 1])
        return Point(placeX + bx + fx, placeY + by + fy)
    }

    /** No neighbour is higher. */
    private fun isTop(m: Likeness, x: Int, y: Int): Boolean {
        for (v in max(0, y - 1)..min(m.h - 1, y + 1)) for (u in max(0, x - 1)..min(m.w - 1, x + 1)) if (m[u, v] > m[x, y]) return false
        return true
    }

    private suspend fun SequenceScope<Unit>.start(from: RealTip): Gap {
        val mm = mm(from.bottle)
        val g = Gap(from.tNs, from.bottle, patch(strip(from.tNs), from.tip.x, from.tip.y, mm))
        val part = g.patch?.grey ?: return g
        g.dx = from.tip.x - g.x
        g.dy = from.tip.y - g.y
        // the tip's place on the bottle: the median of the tips just before
        val r = ceil(params.stepMm / mm).toInt() * 3
        val dx = arrayListOf(0.0)
        val dy = arrayListOf(0.0)
        for (q in tips) {
            if (q === from || from.tNs - q.tNs > params.medianMs * MS) continue
            val s = strip(q.tNs) ?: continue
            yield(Unit)
            val at = match(s, part, q.tip.x - g.dx, q.tip.y - g.dy, r, samePx(mm)) ?: continue
            dx.add(q.tip.x - at.x - g.dx)
            dy.add(q.tip.y - at.y - g.dy)
        }
        g.dx += median(dx)
        g.dy += median(dy)
        return g
    }

    /**
     * Follows the nozzle in every frame after the last real tip, up to [limitNs], and gives
     * version 2 the tips. With [check] the frame at [limitNs] has a real tip: it is only looked for.
     */
    private suspend fun SequenceScope<Unit>.follow(limitNs: Long, check: Boolean = false) {
        val from = tips.lastOrNull() ?: return
        var g = gap
        if (g == null) {
            if (limitNs - from.tNs <= gone.tipGapMs * MS) return // the next tip may still be joined to the last one
            g = start(from)
            gap = g
        }
        val part = g.patch?.grey
        if (g.failed || part == null) return
        val mm = mm(g.bottle)
        val r = ceil(params.stepMm / mm).toInt()
        val newest = strips.last().tNs
        for (s in strips.filter { it.tNs > g.atNs && it.tNs <= limitNs && newest - it.tNs <= params.keepMs * MS }) {
            yield(Unit)
            val at = match(s, part, g.x, g.y, r, samePx(mm))
            if (at == null) {
                g.failed = true
                if (g.lastNs != NONE) block(s.tNs, g.lastNs, "gap: lost")
                return
            }
            g.x = at.x
            g.y = at.y
            g.atNs = s.tNs
            val tip = Point(at.x + g.dx, at.y + g.dy)
            g.tips[s.tNs] = tip
            onFollowed?.invoke(s.tNs, tip)
            if (check && s.tNs == limitNs) return
            if (s.tNs > fedNs) {
                val b = g.bottle
                val sx = at.x - g.x0
                val sy = at.y - g.y0
                followed++
                if (g.firstNs == NONE) g.firstNs = s.tNs
                g.lastNs = s.tNs
                yield(Unit)
                feed(s.tNs, tip, Box(b.x1 + sx, b.y1 + sy, b.x2 + sx, b.y2 + sy, b.score, b.cls))
            }
        }
    }

    /** ([dx], [dy]) px apart is the same place on the bottle. */
    private fun agree(dx: Double, dy: Double, bottle: Box): Boolean {
        val mm = mm(bottle)
        return abs(dx) * mm <= params.agreeSideMm && abs(dy) * mm <= params.agreeAlongMm
    }

    /** The tip moved against the bottle between two real tips (unknown: no). */
    private fun jumped(a: RealTip, b: RealTip): Boolean {
        if (b.tNs - a.tNs > gone.tipGapMs * MS) return false // not joined
        val mm = mm(a.bottle)
        if (strips.isEmpty()) return false
        val sa = strip(a.tNs) ?: return false
        val sb = strip(b.tNs) ?: return false
        val p = patch(sa, a.tip.x, a.tip.y, mm) ?: return false
        val frames = max(1.0, (b.tNs - a.tNs) / (1e3 / 60 * MS))
        val r = ceil(params.stepMm / mm * frames).toInt()
        val at = match(sb, p.grey, p.left.toDouble(), p.top.toDouble(), r, samePx(mm)) ?: return false
        return !agree(b.tip.x - a.tip.x - (at.x - p.left), b.tip.y - a.tip.y - (at.y - p.top), a.bottle)
    }

    // ---- before and after: the same spot, the same size --------------------------------------

    /**
     * In version 2's after frames for a release at [t0] ms, the nozzle patch of every before
     * frame is found clearly, where the tip says; the median over all of them is the same size
     * and not far away. Returns why not, or null. By the tips and strips of the moment [at].
     */
    private suspend fun SequenceScope<Unit>.sameSpot(t0: Double, at: Moment): String? {
        val known = fed.filter { it.tNs <= at.fedNs && at.fedNs - it.tNs <= params.keepMs * MS }
        val before = known.filter { it.tMs - t0 >= gone.beforeFromMs && it.tMs - t0 <= gone.beforeToMs }
        val after = known.filter { it.tMs - t0 >= gone.afterFromMs && it.tMs - t0 <= gone.afterToMs }
        if (before.isEmpty() || after.isEmpty()) return "same spot: no tips"
        val sizes = ArrayList<Double>()
        val moved = ArrayList<Double>()
        for (ref in before) {
            val mm = mm(ref.bottle)
            val p = patch(strip(ref.tNs, at.stripNs), ref.tip.x, ref.tip.y, mm) ?: continue // it cannot be one to compare with
            val scaled = ks.map { resize(p.grey, it) }
            for (k in after) {
                val s = strip(k.tNs, at.stripNs) ?: return "same spot: no frame"
                compare(ref, p, scaled, k, s, mm, sizes, moved)?.let { return it }
            }
        }
        if (sizes.isEmpty()) return "same spot: no patch"
        val size = median(sizes)
        val far = median(moved)
        onSpot?.invoke(size, far)
        if (abs(size - 1.0) > params.size) return "size %.2f".format(java.util.Locale.ROOT, size)
        if (params.stillMm != null && far > params.stillMm) return "moving %.0f mm".format(java.util.Locale.ROOT, far)
        return null
    }

    /** The sizes tried. */
    private val ks = List(2 * SIZES + 1) { 1 + params.size * (it - SIZES) / 2 }
    private val q = DoubleArray(ks.size)
    private val tipX = DoubleArray(ks.size)
    private val tipY = DoubleArray(ks.size)

    /** The patch [p] of [ref] in the strip [s] of [k]: adds its size and how far it moved, or returns what is wrong. */
    private suspend fun SequenceScope<Unit>.compare(
        ref: Fed, p: Patch, scaled: List<Piece>, k: Fed, s: GreyStrip, mm: Double, sizes: MutableList<Double>, moved: MutableList<Double>,
    ): String? {
        val rx = ceil(params.agreeSideMm / mm).toInt()
        val ry = ceil(params.agreeAlongMm / mm).toInt()
        // the patch grows round the tip
        val left = IntArray(ks.size) { rnd(k.tip.x - (ref.tip.x - p.left) * ks[it]) }
        val top = IntArray(ks.size) { rnd(k.tip.y - (ref.tip.y - p.top) * ks[it]) }
        // one view for all sizes, as far as the strip holds it
        val x1 = max(left.min() - rx, s.x0)
        val y1 = max(top.min() - ry, s.y0)
        val x2 = min(ks.indices.maxOf { left[it] + scaled[it].w } + rx, s.x0 + s.width)
        val y2 = min(ks.indices.maxOf { top[it] + scaled[it].h } + ry, s.y0 + s.height)
        if (x2 > x1 && y2 > y1) view = View(s, x1, y1, x2, y2)
        for ((i, f) in ks.withIndex()) {
            yield(Unit)
            if (!search(s, scaled[i], left[i], top[i], rx, ry)) return "same spot: out of strip"
            val m = like
            val best = m.peak()
            val bx = best % m.w
            val by = best / m.w
            q[i] = if (bx == 0 || bx == m.w - 1 || by == 0 || by == m.h - 1) -1.0 else m[bx, by]
            // where this puts the tip of the before frame
            tipX[i] = placeX + bx + (ref.tip.x - p.left) * f
            tipY[i] = placeY + by + (ref.tip.y - p.top) * f
        }
        var i = 0
        for (j in 1 until q.size) if (q[j] > q[i]) i = j
        if (!(q[i] >= params.good)) return "same spot: weak"
        val d = if (i > 0 && i < q.size - 1) top(q[i - 1], q[i], q[i + 1]) else 0.0
        sizes.add(ks[i] + d * params.size / 2)
        val ex = tipX[i] - ref.tip.x
        val ey = tipY[i] - ref.tip.y
        moved.add(sqrt(ex * ex + ey * ey) * mm)
        return null
    }

    companion object {
        /**
         * The default for a camera frame's share: less than [GoneFinder.WORK_NS], as every
         * frame counts by itself here. The last step comes on top, some 5 ms on the phone.
         */
        const val WORK_NS = 9_000_000L

        /** 1.5 s: starting afresh is better than deciding that late, and strips take memory. */
        const val MOST_WAITING = 90

        private const val NONE = Long.MIN_VALUE

        /** Sizes tried to each side of 1, half of [TrackParams.size] apart. */
        private const val SIZES = 6

        /** How far before a release its frames begin (135 ms), and a little more. */
        private const val NEEDED_MS = 200.0

        /** Of [prepare]. */
        private const val FRAMES = 45
    }
}
