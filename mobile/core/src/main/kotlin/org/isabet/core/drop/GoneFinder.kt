package org.isabet.core.drop

import org.isabet.core.Box
import org.isabet.core.Point
import org.isabet.core.pyRound
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Settings of [GoneFinder] (Python GoneParams): version 2, frozen 2026-12-30. */
data class GoneParams(
    /** How far back strips are kept, ms. */
    val ringMs: Long = 500,
    /** Two tips this close are joined by a straight line, ms. */
    val tipGapMs: Long = 70,
    val minFps: Double = 45.0,
    /** Width of the bottle box, gives the scale, mm. */
    val bottleMm: Double = 20.0,
    /** Gone: the frames before and after a moment, ms from it; at least [each] of either. */
    val beforeFromMs: Double = -135.0,
    val beforeToMs: Double = -12.0,
    val afterFromMs: Double = 70.0,
    val afterToMs: Double = 170.0,
    val each: Int = 3,
    /** Grey levels added to the change round the tip. */
    val grey: Double = 2.0,
    /** Change under the tip / change round it must exceed this. */
    val gone: Double = 1.25,
    /** The strongest of the frames this close to a start counts. */
    val roundMs: Double = 34.0,
    /** The trace: starts are tried every quarter of this. */
    val frameMs: Double = 16.65,
    /** The frames after the start that count. */
    val fromMs: Double = 17.5,
    val toMs: Double = 175.0,
    val frames: Int = 10,
    val lenMm: Double = 60.0,
    /** Grey levels added to the noise. */
    val floor: Double = 0.5,
    /** One frame counts at most this much. */
    val cap: Double = 5.0,
    val need: Int = 3,
    /** The sum must exceed this. */
    val score: Double = 4.134564399719238,
    /** Moments this close are one drop. */
    val quietMs: Double = 500.0,
)

/** A drop that left the nozzle. Not a probability, and not "entered the eye". */
data class DropGone(
    /** Start of the first trace that was strong enough. */
    val releaseNs: Long,
    /** Change under the tip / change round it. */
    val gone: Double,
    /** Of the trace. */
    val score: Double,
)

/**
 * Finds a drop by two things at the same moment (Python drop_gone): something the
 * size of a drop was under the nozzle just before and is not there just after
 * ([GoneLook]), and at that moment something faint starts down a free-fall path.
 * What changed against both neighbour frames is added up along the path, so no single
 * frame has to stand out. No trained model.
 *
 * An alternative to [DropFinder], fed the same way: [onStrip] for every camera
 * frame, [onTip] for every filtered tip. The decisions are those of the Python
 * reference, which was frozen as version 2 with its constants.
 *
 * **What it costs.** The first check is cheap and runs on every frame. The motion
 * between frames is the costly step ([Background]); it is worked out only for frames
 * that a trace looks at, and a trace is only looked for where the first check says
 * yes. Such frames come in runs, so there is a limit: no more of them than camera
 * frames went by. What is left over waits for the next call, and the decision with
 * it: some 0.1 s at the start of a run. This changes when a drop is reported, and
 * nothing else.
 *
 * [onStrip] may be called from the camera thread while [onTip] runs on another;
 * all else belongs on one thread. [background] is called once, on that thread.
 */
class GoneFinder(val params: GoneParams = GoneParams(), background: () -> Background = ::KotlinBackground) {
    private val ring = StripRing(params.ringMs)
    private val look = GoneLook(params.grey)
    private val images = TraceImages(params.floor, background)
    private val falls = Falls(params.lenMm)
    private val light = DoubleArray(Falls.COUNT)
    private val dark = DoubleArray(Falls.COUNT)
    private val seen = IntArray(Falls.COUNT)

    private val frames = ArrayList<TraceFrame>()
    private var count = 0
    private var measured = 0 // frames before this one have their [TraceFrame.gone]
    private var decided = 0 // frames before this one are decided
    private var lastNs = Long.MIN_VALUE
    private var lastTip = Point(0.0, 0.0)
    private var heardNs = Long.MIN_VALUE // the newest frame heard of, with a tip or without
    private var quietMs = Double.NEGATIVE_INFINITY // the last moment that was a drop

    /** Frames the last call brought a tip for, and how many it worked the motion out for. */
    var framesLooked = 0
        private set
    var framesTraced = 0
        private set

    /** The camera's rate at the last [onTip], from the median time between strips; 0 when unknown. */
    var fps = 0.0
        private set

    /** Profiling only, one entry per call; null: nothing is timed. */
    var times: DropTimes? by images::times

    /** For the tests: every frame's change under the tip, and every start's trace that was looked at. */
    internal var onGone: ((tNs: Long, gone: Double) -> Unit)? = null
    internal var onTrace: ((startMs: Double, score: Double) -> Unit)? = null

    /** Every camera frame, in time order. */
    fun onStrip(s: GreyStrip) = ring.add(s)

    /**
     * Creates the background step now (loading a library takes a while), and goes
     * through everything on made-up strips: Android runs new code slowly at first,
     * and the first drop of a session should not have to wait for that.
     */
    fun prepare() {
        val step = images.prepare()
        val other = GoneFinder(params.copy(gone = -1.0, minFps = 0.0)) { step } // looks for a trace everywhere
        val grey = ByteArray(GreyStrip.WIDTH * GreyStrip.HEIGHT) { (it % 251).toByte() }
        val tip = Point(GreyStrip.WIDTH / 2.0, GreyStrip.MARGIN + SpotFinder.TIP_Y.toDouble())
        for (i in 0L until 30L) {
            val t = 1_000 * MS + i * 16 * MS
            other.onStrip(GreyStrip(t, 0, 0, GreyStrip.WIDTH, GreyStrip.HEIGHT, grey))
            if (i % 3 == 0L) other.onTip(t, tip, Box(tip.x - 30, tip.y - 100, tip.x + 30, tip.y + 8, 1.0, "bottle"))
        }
        other.flush()
        step.times = times // the other one, which is not timed, has taken it off
    }

    /** Forgets everything, e.g. when the session leaves AIMING. */
    fun reset() {
        ring.clear()
        frames.clear()
        measured = 0
        decided = 0
        lastNs = Long.MIN_VALUE
        heardNs = Long.MIN_VALUE
        quietMs = Double.NEGATIVE_INFINITY
        framesLooked = 0
        framesTraced = 0
        fps = 0.0
    }

    /**
     * A tip the safety filter let through, for the frame at [tNs], with the
     * [bottle] box it was found in (frame px). Returns the drops decided with it:
     * nearly always none.
     */
    fun onTip(tNs: Long, tip: Point, bottle: Box): List<DropGone> {
        framesLooked = 0
        framesTraced = 0
        val strips = ring.all()
        if (strips.isEmpty() || (lastNs != Long.MIN_VALUE && tNs <= lastNs)) return emptyList()
        val passed = heard(strips, tNs)
        val new = addFrames(strips, tNs, tip, bottle)
        lastNs = tNs
        lastTip = tip
        fps = rate(strips)
        if (fps >= params.minFps) judge(new, strips.last().tNs)
        return advance(tNs / 1e6, passed)
    }

    /**
     * The timer: the frame at [tNs] was looked at and has no tip. Without it a drop
     * would wait for the next tip, and there is none when the bottle leaves the
     * picture after the drop. Call it in the order of the frames, between [onTip].
     *
     * Nothing changes but the time of the report: time stands still while the next
     * tip could still add something from before [tNs]. That is while it could be
     * joined to the last one ([GoneParams.tipGapMs]), and while the last tip's frame
     * has no camera frame after it.
     */
    fun onNoTip(tNs: Long): List<DropGone> {
        framesLooked = 0
        framesTraced = 0
        if (lastNs == Long.MIN_VALUE || tNs <= lastNs) return emptyList()
        val strips = ring.all()
        val gap = tNs - lastNs
        val still = gap <= params.tipGapMs * MS || (gap <= params.ringMs * MS && strips.none { it.tNs > lastNs && it.tNs <= tNs })
        return advance((if (still) lastNs else tNs) / 1e6, heard(strips, tNs))
    }

    /** The recording is over: what is still undecided. */
    fun flush(): List<DropGone> = advance(Double.POSITIVE_INFINITY, Int.MAX_VALUE)

    /** How many camera frames went by since the last call. */
    private fun heard(strips: List<GreyStrip>, tNs: Long): Int {
        val n = strips.count { it.tNs in heardNs + 1..tNs }
        heardNs = max(heardNs, tNs)
        return n
    }

    /** One frame per waiting strip up to [tNs]; between two tips the tip moves in a straight line. */
    private fun addFrames(strips: List<GreyStrip>, tNs: Long, tip: Point, bottle: Box): Int {
        val first = lastNs == Long.MIN_VALUE
        val join = !first && tNs - lastNs <= params.tipGapMs * MS
        val middle = (bottle.y1 + bottle.y2) / 2
        val mm = params.bottleMm / max(20.0, min(bottle.x2 - bottle.x1, bottle.y2 - bottle.y1))
        var new = 0
        for (s in strips) {
            if (s.tNs > tNs || (!first && s.tNs <= lastNs)) continue
            val f = TraceFrame(count++, s.tNs)
            frames.add(f)
            new++
            if (!join && s.tNs != tNs) continue
            var x = tip.x
            var y = tip.y
            if (s.tNs != tNs) {
                val k = (s.tNs - lastNs).toDouble() / (tNs - lastNs)
                x = lastTip.x + k * (tip.x - lastTip.x)
                y = lastTip.y + k * (tip.y - lastTip.y)
            }
            val px = pyRound(x).toInt()
            val py = pyRound(y).toInt()
            f.mm = mm
            f.down = y > middle
            f.ox = px - SpotFinder.TIP_X
            f.oy = py - SpotFinder.TIP_Y
            if (f.ox - s.x0 in 0..s.width - SpotFinder.STRIP_W && f.oy - s.y0 in 0..s.height - SpotFinder.STRIP_H) f.strip = s
            if (tip.y > middle) f.near = timed(times, DropTimes.GONE) { Near.cut(s, px, py) }
            framesLooked++
        }
        return new
    }

    /** Which frames, now that the next one is there, can be compared with both neighbours. */
    private fun judge(new: Int, nowNs: Long) {
        for (i in max(1, frames.size - new - 1) until frames.size - 1) {
            val around = frames.subList(i - 1, i + 2)
            frames[i].judged = frames[i].down && around.all { it.strip != null } && nowNs - around[0].tNs <= params.ringMs * MS
        }
    }

    /** All frames up to [now] (ms) are there: what they decide, with the motion of at most [most] of them worked out. */
    private fun advance(now: Double, most: Int): List<DropGone> {
        while (measured < frames.size && frames[measured].tMs + params.afterToMs <= now) {
            val f = frames[measured++]
            f.gone = timed(times, DropTimes.GONE) { gone(f) }
            if (f.near != null) onGone?.invoke(f.tNs, f.gone)
        }
        for (i in decided until frames.size) {
            val f = frames[i]
            if (f.tMs + params.roundMs + params.afterToMs > now) break
            if (f.newest == TraceFrame.NOT_YET) f.newest = frames.last().number
        }
        val waiting = work(most)
        val out = ArrayList<DropGone>(0)
        while (decided < waiting && frames[decided].newest != TraceFrame.NOT_YET) decide(decided++, out)
        val old = min(now, frames.getOrNull(decided)?.tMs ?: now) - KEEP_MS
        while (decided > 0 && frames[0].tMs < old) {
            frames.removeAt(0)
            measured--
            decided--
        }
        times?.frameDone()
        return out
    }

    /** How much more changed under the tip than round it, from before [f] to after it; 0 when it cannot be measured. */
    private fun gone(f: TraceFrame): Double {
        val near = f.near ?: return 0.0
        val old = ArrayList<Near>()
        val late = ArrayList<Near>()
        for (g in frames) {
            val other = g.near ?: continue
            val dt = g.tMs - f.tMs
            if (dt >= params.beforeFromMs && dt <= params.beforeToMs) {
                old.add(other)
            } else if (dt >= params.afterFromMs && dt <= params.afterToMs) {
                late.add(other)
            }
        }
        if (min(old.size, late.size) < params.each) return 0.0
        return look.change(near, f.mm, old, late)
    }

    /** The [j]-th of the starts of [f], the latest first (ms). */
    private fun start(f: TraceFrame, j: Int) = f.tMs - j.toDouble() / STARTS * params.frameMs

    /** The strongest change of the frames round a start, of those measured so far. */
    private fun strongest(startMs: Double): Double {
        var v = 0.0
        for (g in frames) if (abs(g.tMs - startMs) <= params.roundMs) v = max(v, g.gone)
        return v
    }

    /** Whether the frame [f] counts in the trace from [startMs]. */
    private fun counts(f: TraceFrame, startMs: Double): Boolean {
        val dt = f.tMs - startMs
        return dt >= params.fromMs && dt < params.toMs
    }

    /**
     * Works the motion out for the frames that traces look at, the earliest start
     * first, for at most [most] frames. Returns the first start that still lacks one.
     */
    private fun work(most: Int): Int {
        var left = most
        for (i in decided until frames.size) {
            val s = frames[i]
            if (s.mm == 0.0) continue
            for (j in 0 until STARTS) {
                val t = start(s, j)
                if (strongest(t) <= params.gone) continue
                for (k in i + 1..min(i + params.frames, frames.size - 1)) {
                    val f = frames[k]
                    if (f.maps != null || !f.judged || f.number >= s.newest || !counts(f, t) || !falls.reach(s, t, f, null)) continue
                    if (left == 0) return i
                    left--
                    f.maps = trace(k)
                }
            }
        }
        return frames.size
    }

    /** The maps of frame [k], where falls that began in an undecided frame may be. */
    private fun trace(k: Int): Array<TraceMap?> {
        val f = frames[k]
        val box = Array(TraceImages.SMEAR_MM.size) { intArrayOf(Int.MAX_VALUE, Int.MAX_VALUE, 0, 0) }
        for (i in max(decided, k - params.frames) until k) {
            val s = frames[i]
            if (s.mm > 0) for (j in 0 until STARTS) start(s, j).let { if (counts(f, it)) falls.reach(s, it, f, box) }
        }
        val maps = Array(box.size) { i -> box[i].takeIf { it[2] > 0 }?.let { TraceMap(it[0], it[1], it[2], it[3]) } }
        val d = images.difference(frames[k - 1], f, frames[k + 1])
        timed(times, DropTimes.NOISE) { images.maps(d, f.mm, maps) }
        framesTraced++
        return maps
    }

    /** The starts of frame [i], in their order in time. */
    private fun decide(i: Int, out: MutableList<DropGone>) {
        val f = frames[i]
        if (f.mm == 0.0) return
        for (j in STARTS - 1 downTo 0) {
            val t = start(f, j)
            val gone = strongest(t)
            if (gone <= params.gone) continue
            val score = timed(times, DropTimes.SUM) { score(i, t) }
            onTrace?.invoke(t, score)
            if (score <= params.score) continue
            if (t - quietMs > params.quietMs) out.add(DropGone(pyRound(t * MS).toLong(), gone, score))
            quietMs = t
        }
    }

    /** The best sum along a fall that starts at [startMs] at the tip of frame [i]. */
    private fun score(i: Int, startMs: Double): Double {
        light.fill(0.0)
        dark.fill(0.0)
        seen.fill(0)
        var best = 0.0
        var n = 0
        val s = frames[i]
        for (k in i + 1..min(i + params.frames, frames.size - 1)) {
            val f = frames[k]
            if (!counts(f, startMs)) continue
            n++
            if (!f.judged || f.number >= s.newest) continue
            val maps = f.maps ?: continue // no fall is in it
            falls.find(s, startMs, f)
            val root = sqrt(n.toDouble())
            for (r in 0 until Falls.ROWS) {
                val y = falls.row[r]
                if (y < 0) continue
                val map = maps[falls.streak[r / Falls.HANG_MM.size]]
                for (c in r * Falls.BESIDE until (r + 1) * Falls.BESIDE) {
                    val x = falls.col[c]
                    if (x !in 0 until TraceImages.AREA_W) continue
                    val z = map!!.at(x, y).toDouble()
                    light[c] += min(z, params.cap)
                    dark[c] += min(-z, params.cap)
                    if (++seen[c] >= params.need) best = max(best, max(light[c], dark[c]) / root)
                }
            }
        }
        return best
    }

    private companion object {
        /** Frames this much older than any still in use are let go, ms. */
        const val KEEP_MS = 600.0
        const val STARTS = 4 // per frame
    }
}
