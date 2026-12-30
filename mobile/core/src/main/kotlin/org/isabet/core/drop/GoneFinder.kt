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

/** A drop with the [GoneFinder.note] of the call that brought the last frame it needed. */
internal class Decision(val drop: DropGone, val note: Any?)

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
 * **What it costs.** The first check is cheap and runs on every frame; a trace is only
 * looked for where it says yes. The costly step is the motion between two frames
 * ([Background]), so it comes last. A look at a frame shows the most it can add to a
 * trace whatever the motion is ([TraceImages]), and the motion is worked out only while
 * that is still enough for a drop, first for the frame that adds most.
 *
 * Such work comes in bursts. A call begins no new step after [WORK_NS] on the [clock]
 * per camera frame that went by; the rest waits for the next call, and the decision with
 * it. This changes when a drop is reported, and nothing else.
 *
 * [onStrip] may be called from the camera thread while [onTip] runs on another;
 * all else belongs on one thread. [background] is called once, on that thread.
 */
class GoneFinder(
    val params: GoneParams = GoneParams(),
    private val clock: () -> Long = System::nanoTime,
    background: () -> Background = ::KotlinBackground,
) : GoneSearch {
    private val ring = StripRing(params.ringMs)
    private val look = GoneLook(params.grey)
    private val images = TraceImages(params.floor, background)
    private val falls = Falls(params.lenMm)
    private val light = DoubleArray(Falls.COUNT)
    private val dark = DoubleArray(Falls.COUNT)
    private val seen = IntArray(Falls.COUNT)

    // the fall behind the last [score]: which one, whether it is a darker trace, and the last frame that counts
    private var bestFall = 0
    private var bestDark = false
    private var bestEnd = 0

    private val frames = ArrayList<TraceFrame>()
    private var count = 0
    private var measured = 0 // frames before this one have their [TraceFrame.gone]
    private var decided = 0 // frames before this one are decided
    private var lastNs = Long.MIN_VALUE
    private var lastTip = Point(0.0, 0.0)
    private var nowMs = Double.NEGATIVE_INFINITY // all frames up to here are there
    private var heardNs = Long.MIN_VALUE // the newest frame heard of, with a tip or without
    private var quietMs = Double.NEGATIVE_INFINITY // the last moment that was a drop

    /** Frames the last call brought a tip for. */
    override var framesLooked = 0
        private set

    /** Frames of traces the last call looked at, and motions between two frames it worked out for them. */
    override var framesTraced = 0
        private set
    override var motions = 0
        private set

    /** The camera's rate at the last [onTip], from the median time between strips; 0 when unknown. */
    override var fps = 0.0
        private set

    /** Profiling only, one entry per call; null: nothing is timed. */
    override var times: DropTimes? by images::times

    /**
     * For the tests: every frame's change under the tip, and every start's trace that was
     * looked at. Its score when that is above the limit, else the most it can be.
     */
    internal var onGone: ((tNs: Long, gone: Double) -> Unit)? = null
    internal var onTrace: ((startMs: Double, score: Double) -> Unit)? = null

    /** Kept with the frames that get decidable now, and handed back with their drops ([TrackedGoneFinder]). */
    internal var note: Any? = null

    /** When the oldest frame is from that has all it needs and is not decided yet, ms. */
    internal val waitsSinceMs: Double
        get() = frames.getOrNull(decided)?.takeIf { it.newest != TraceFrame.NOT_YET }?.tMs ?: Double.POSITIVE_INFINITY

    /** Every camera frame, in time order. */
    fun onStrip(s: GreyStrip) = ring.add(s)

    override val stripsAreTimer get() = false

    override fun offer(s: GreyStrip): (() -> List<DropGone>)? {
        onStrip(s)
        return null
    }

    /** The background step, created if it was not yet. */
    internal fun step(): Background = images.prepare()

    /**
     * Creates the background step now (loading a library takes a while), and goes
     * through everything on made-up strips: Android runs new code slowly at first,
     * and the first drop of a session should not have to wait for that.
     */
    override fun prepare() {
        val step = images.prepare()
        val other = GoneFinder(params.copy(gone = -1.0, minFps = 0.0), clock) { step } // looks for a trace everywhere
        // no two frames alike, or the motion would never be needed
        val greys = List(2) { k -> ByteArray(GreyStrip.WIDTH * GreyStrip.HEIGHT) { (it * (k + 1) % 251).toByte() } }
        val tip = Point(GreyStrip.WIDTH / 2.0, GreyStrip.MARGIN + SpotFinder.TIP_Y.toDouble())
        for (i in 0L until 16L) {
            val t = 1_000 * MS + i * 16 * MS
            other.onStrip(GreyStrip(t, 0, 0, GreyStrip.WIDTH, GreyStrip.HEIGHT, greys[(i % 2).toInt()]))
            if (i % 3 == 0L) other.onTip(t, tip, Box(tip.x - 30, tip.y - 100, tip.x + 30, tip.y + 8, 1.0, "bottle"))
        }
        other.flush()
        step.times = times // the other one, which is not timed, has taken it off
    }

    /** Forgets everything, e.g. when the session leaves AIMING. */
    override fun reset() {
        ring.clear()
        frames.clear()
        measured = 0
        decided = 0
        lastNs = Long.MIN_VALUE
        nowMs = Double.NEGATIVE_INFINITY
        heardNs = Long.MIN_VALUE
        quietMs = Double.NEGATIVE_INFINITY
        note = null
        newCall()
        fps = 0.0
    }

    /**
     * A tip the safety filter let through, for the frame at [tNs], with the
     * [bottle] box it was found in (frame px). Returns the drops decided with it:
     * nearly always none.
     */
    override fun onTip(tNs: Long, tip: Point, bottle: Box): List<DropGone> {
        newCall()
        val start = clock()
        if (!take(tNs, tip, bottle)) return emptyList()
        return settle(start + min(MOST_FRAMES, heard(tNs)) * WORK_NS).map { it.drop }
    }

    /** A new call from outside: its frames and steps count from here. */
    internal fun newCall() {
        framesLooked = 0
        framesTraced = 0
        motions = 0
    }

    /** What [onTip] does at once, without the traces: those wait for [settle]. False: the tip is no use. */
    internal fun take(tNs: Long, tip: Point, bottle: Box): Boolean {
        val strips = ring.all()
        if (strips.isEmpty() || (lastNs != Long.MIN_VALUE && tNs <= lastNs)) return false
        val new = addFrames(strips, tNs, tip, bottle)
        lastNs = tNs
        lastTip = tip
        fps = rate(strips)
        if (fps >= params.minFps) judge(new, strips.last().tNs)
        time(tNs / 1e6)
        return true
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
    override fun onNoTip(tNs: Long): List<DropGone> {
        newCall()
        val start = clock()
        if (!pass(tNs)) return emptyList()
        return settle(start + min(MOST_FRAMES, heard(tNs)) * WORK_NS).map { it.drop }
    }

    /** What [onNoTip] does at once. False: nothing, no tip has come before it. */
    internal fun pass(tNs: Long): Boolean {
        if (lastNs == Long.MIN_VALUE || tNs <= lastNs) return false
        val gap = tNs - lastNs
        val still = gap <= params.tipGapMs * MS || (gap <= params.ringMs * MS && ring.all().none { it.tNs > lastNs && it.tNs <= tNs })
        time((if (still) lastNs else tNs) / 1e6)
        return true
    }

    /** The recording is over: what is still undecided. */
    override fun flush(): List<DropGone> {
        end()
        return settle(Long.MAX_VALUE).map { it.drop }
    }

    /** No more frames will come. */
    internal fun end() = time(Double.POSITIVE_INFINITY)

    /** How many camera frames went by since the last call. */
    private fun heard(tNs: Long): Int {
        val n = ring.all().count { it.tNs in heardNs + 1..tNs }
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

    /** All frames up to [now] (ms) are there: the first check on those that have their neighbours, and which ones can be decided. */
    private fun time(now: Double) {
        nowMs = now
        while (measured < frames.size && frames[measured].tMs + params.afterToMs <= now) {
            val f = frames[measured++]
            f.gone = timed(times, DropTimes.GONE) { gone(f) }
            if (f.near != null) onGone?.invoke(f.tNs, f.gone)
        }
        for (i in decided until frames.size) {
            val f = frames[i]
            if (f.tMs + params.roundMs + params.afterToMs > now) break
            if (f.newest == TraceFrame.NOT_YET) {
                f.newest = frames.last().number
                f.note = note
            }
        }
    }

    /** What the frames decide, as far as [time] went. Begins no step of the work after [until] on the [clock]. */
    internal fun settle(until: Long): List<Decision> {
        val waiting = work(until)
        val out = ArrayList<Decision>(0)
        while (decided < waiting && frames[decided].newest != TraceFrame.NOT_YET) decide(decided++, out)
        val old = min(nowMs, frames.getOrNull(decided)?.tMs ?: nowMs) - KEEP_MS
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

    /**
     * The strongest change of the frames round a start, of those measured so far. For a start
     * in [s], those that were there when it was due: a tip that came late may add frames since.
     */
    private fun strongest(startMs: Double, s: TraceFrame? = null): Double {
        val newest = s?.newest ?: TraceFrame.NOT_YET
        var v = 0.0
        for (g in frames) if (abs(g.tMs - startMs) <= params.roundMs && g.number <= newest) v = max(v, g.gone)
        return v
    }

    /** Whether the trace from [startMs] is needed, or may be once the frames round it are measured. */
    private fun wanted(startMs: Double): Boolean {
        val next = frames.getOrNull(measured)
        return (next != null && next.tMs - startMs <= params.roundMs) || strongest(startMs) > params.gone
    }

    /** Whether the frame [f] is at a time that the trace from [startMs] looks at. */
    private fun inTime(f: TraceFrame, startMs: Double): Boolean {
        val dt = f.tMs - startMs
        return dt >= params.fromMs && dt < params.toMs
    }

    /** Whether it can also be judged, by what was known when the start in frame [s] was due. */
    private fun counts(s: TraceFrame, startMs: Double, f: TraceFrame) = inTime(f, startMs) && f.judged && f.number < s.newest

    /**
     * Does what the traces of all starts need to be decided, the earliest first: a look
     * at each of its frames, and as long as they could add up to a drop, the motion
     * behind the one that adds most. Begins no step after [until], but does one at
     * least. Returns the first start that still lacks something.
     */
    private fun work(until: Long): Int {
        fun over() = framesTraced + motions > 0 && clock() >= until
        for (i in decided until frames.size) {
            val s = frames[i]
            if (s.mm == 0.0) continue
            for (j in 0 until STARTS) {
                val t = start(s, j)
                if (strongest(t, s) <= params.gone) continue
                for (k in i + 1..min(i + params.frames, frames.size - 1)) {
                    val f = frames[k]
                    if (f.maps != null || !counts(s, t, f) || !falls.reach(s, t, f, null)) continue
                    if (over()) return i
                    look(k)
                }
                while (timed(times, DropTimes.SUM) { score(i, t) } > params.score) {
                    val k = doubtful(i, t)
                    if (k < 0) break
                    if (over()) return i
                    move(k)
                }
            }
        }
        return frames.size
    }

    /** What frame [k] shows as far as it is certain without the motion, where falls that began in an undecided frame may be. */
    private fun look(k: Int) {
        val f = frames[k]
        val box = Array(TraceImages.SMEAR_MM.size) { intArrayOf(Int.MAX_VALUE, Int.MAX_VALUE, 0, 0) }
        for (i in max(decided, k - params.frames) until k) {
            val s = frames[i]
            if (s.mm > 0) for (j in 0 until STARTS) start(s, j).let { if (inTime(f, it) && wanted(it)) falls.reach(s, it, f, box) }
        }
        f.maps = Array(box.size) { i -> box[i].takeIf { it[2] > 0 }?.let { TraceMap(it[0], it[1], it[2], it[3]) } }
        f.sees = images.sees(f)
        f.sides = images.still(frames[k - 1], f, frames[k + 1])
        fill(f)
        framesTraced++
    }

    /** The same with the motion from frame [k] to a neighbour, the one before it first. */
    private fun move(k: Int) {
        val f = frames[k]
        val i = f.sides.indexOfFirst { it.open(f.sees) }
        images.moved(f, frames[k - 1 + 2 * i], f.sides[i])
        fill(f)
        motions++
    }

    private fun fill(f: TraceFrame) {
        f.sure = f.sides.none { it.open(f.sees) }
        images.maps(f)
    }

    /** The starts of frame [i], in their order in time. */
    private fun decide(i: Int, out: MutableList<Decision>) {
        val f = frames[i]
        if (f.mm == 0.0) return
        for (j in STARTS - 1 downTo 0) {
            val t = start(f, j)
            val gone = strongest(t, f)
            if (gone <= params.gone) continue
            val score = timed(times, DropTimes.SUM) { score(i, t) }
            onTrace?.invoke(t, score)
            if (score <= params.score) continue
            if (t - quietMs > params.quietMs) out.add(Decision(DropGone(pyRound(t * MS).toLong(), gone, score), f.note))
            quietMs = t
        }
    }

    /**
     * The best sum along a fall that starts at [startMs] at the tip of frame [i]. While
     * a frame that takes part is [doubtful], the most it can be.
     */
    private fun score(i: Int, startMs: Double): Double {
        light.fill(0.0)
        dark.fill(0.0)
        seen.fill(0)
        var best = 0.0
        bestEnd = i
        var n = 0
        val s = frames[i]
        for (k in i + 1..min(i + params.frames, frames.size - 1)) {
            val f = frames[k]
            if (inTime(f, startMs)) n++
            if (!counts(s, startMs, f)) continue
            val maps = f.maps ?: continue // no fall is in it
            falls.find(s, startMs, f)
            val root = sqrt(n.toDouble())
            for (r in 0 until Falls.ROWS) {
                val y = falls.row[r]
                if (y < 0) continue
                val map = maps[falls.streak[r / Falls.HANG_MM.size]]!!
                for (c in r * Falls.BESIDE until (r + 1) * Falls.BESIDE) {
                    val x = falls.col[c]
                    if (x !in 0 until TraceImages.AREA_W) continue
                    val o = map.index(x, y)
                    light[c] += min(map.light[o].toDouble(), params.cap)
                    dark[c] += min(map.dark[o].toDouble(), params.cap)
                    if (++seen[c] < params.need) continue
                    val v = max(light[c], dark[c]) / root
                    if (v > best) {
                        best = v
                        bestFall = c
                        bestDark = dark[c] > light[c]
                        bestEnd = k
                    }
                }
            }
        }
        return best
    }

    /**
     * Of the frames behind the last [score] (of the same start), the one that adds most
     * and is not yet sure; -1: there is none, and the score is final. No other fall can
     * then have a better one, since theirs are at least as high as they will be.
     */
    private fun doubtful(i: Int, startMs: Double): Int {
        val s = frames[i]
        val r = bestFall / Falls.BESIDE
        var most = -1f
        var found = -1
        for (k in i + 1..bestEnd) {
            val f = frames[k]
            val maps = f.maps
            if (maps == null || f.sure || !counts(s, startMs, f)) continue
            falls.find(s, startMs, f)
            val x = falls.col[bestFall]
            if (falls.row[r] < 0 || x !in 0 until TraceImages.AREA_W) continue
            val map = maps[falls.streak[r / Falls.HANG_MM.size]]!!
            val v = (if (bestDark) map.dark else map.light)[map.index(x, falls.row[r])]
            if (min(v, params.cap.toFloat()) > most) {
                most = min(v, params.cap.toFloat())
                found = k
            }
        }
        return found
    }

    private companion object {
        /** Frames this much older than any still in use are let go, ms. */
        const val KEEP_MS = 600.0
        const val STARTS = 4 // per frame

        /**
         * A call begins new steps for this long per camera frame that went by, ns: the
         * last one may take it past that, and the target is 16 ms per frame. After a gap
         * so many frames count at most, or the next tips would have to wait too long.
         */
        const val WORK_NS = 12_000_000L
        const val MOST_FRAMES = 4
    }
}
