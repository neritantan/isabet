package org.isabet.core.drop

import org.isabet.core.Box
import org.isabet.core.Point
import org.isabet.core.pyRound
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Settings of [TraceFinder] (Python TraceParams): version 1, frozen 2026-12-30. */
data class TraceParams(
    /** How far back strips are kept, ms. */
    val ringMs: Long = 500,
    /** Two tips this close are joined by a straight line, ms. */
    val tipGapMs: Long = 70,
    val minFps: Double = 45.0,
    /** Width of the bottle box, gives the scale, mm. */
    val bottleMm: Double = 20.0,
    /** The length before: the median back to here, of at least this many frames. */
    val beforeMs: Double = 101.0,
    val beforeN: Int = 5,
    /** The length after: the median from here to here, of at least this many frames. */
    val afterFromMs: Double = 24.0,
    val afterToMs: Double = 76.0,
    val afterN: Int = 2,
    /** Before less after must exceed this: a sign. */
    val sign: Double = 1.5841312501579523,
    /** Frames this close are one sign; the strongest counts. */
    val quietMs: Double = 500.0,
    /** Round the strongest frame, where the moment it was gone is looked for; else this much after it. */
    val goneFromMs: Double = 85.0,
    val goneToMs: Double = 110.0,
    val goneMs: Double = 8.0,
    /** Where the trace may start, from the moment the drop was gone. */
    val startMs: Double = -32.825,
    val windowMs: Double = 40.0,
    /** Starts are tried every quarter of this. */
    val frameMs: Double = 16.65,
    /** The frames after the start that count. */
    val fromMs: Double = 17.5,
    val toMs: Double = 175.0,
    val frames: Int = 10,
    val lenMm: Double = 45.0,
    /** Grey levels added to the noise. */
    val floor: Double = 2.0,
    /** One frame counts at most this much. */
    val cap: Double = 10.0,
    val need: Int = 3,
    /** The sum must exceed this. */
    val score: Double = 0.9460142850875854,
)

/**
 * A hanging drop that was there and then was not. [drop] says if it fell. Not a
 * probability, and not "entered the eye".
 */
data class Sign(
    /** The moment it was gone. */
    val goneNs: Long,
    /** Start of the strongest trace round that moment. */
    val releaseNs: Long,
    /** Its length before and after, 0..4. */
    val before: Double,
    val after: Double,
    /** Of the trace. */
    val score: Double,
    val drop: Boolean,
)

/**
 * Finds a drop by two things that happen together (Python drop_trace): a drop
 * hangs from the nozzle and is gone a frame or two later ([HangModel] reads its
 * length from every frame with a known tip), and at that moment something faint
 * starts down a free-fall path. What changed against both neighbour frames is
 * added up along the path, so no single frame has to stand out.
 *
 * An alternative to [DropFinder], fed the same way: [onStrip] for every camera
 * frame, [onTip] for every filtered tip. The decisions are those of the Python
 * reference, which was frozen as version 1 with its constants and its weights.
 *
 * The trace is worked out only for the frames round a sign. A sign is over
 * [TraceParams.quietMs] after its last frame, and that time is used: every other
 * camera frame pays for one frame of the trace. This changes when the work is
 * done and nothing else.
 *
 * [onStrip] may be called from the camera thread while [onTip] runs on another;
 * all else belongs on one thread. [background] is called once, on that thread.
 */
class TraceFinder(
    private val model: HangModel,
    val params: TraceParams = TraceParams(),
    background: () -> Background = ::KotlinBackground,
) {
    /** The hanging drop in one frame. */
    private class Look(val tMs: Double, val length: Double, val down: Boolean) {
        var before = 0.0
        var after = 0.0
        val change get() = before - after
    }

    private val ring = StripRing(params.ringMs)
    private val hang = HangLook()
    private val images = TraceImages(params.floor, background)
    private val frames = ArrayList<TraceFrame>()
    private var count = 0
    private val looks = ArrayList<Look>()
    private var next = 0 // the first look without its before and after
    private var lastNs = Long.MIN_VALUE
    private var lastTip = Point(0.0, 0.0)
    private var peak: Look? = null // the strongest look of the open sign
    private var overMs = 0.0 // the last look of the open sign
    private var search: Search? = null // for the open sign's peak

    /** Frames the last [onTip] looked at, and how many of a sign's frames it worked out. */
    var framesLooked = 0
        private set
    var framesTraced = 0
        private set

    /** The camera's rate at the last [onTip], from the median time between strips; 0 when unknown. */
    var fps = 0.0
        private set

    /** Profiling only, one entry per [onTip]; null: nothing is timed. */
    var times: DropTimes? by images::times

    /** Every camera frame, in time order. */
    fun onStrip(s: GreyStrip) = ring.add(s)

    /**
     * Creates the background step now (loading a library takes a while), and goes
     * through everything once on made-up strips: Android runs new code slowly at
     * first, and the first drop of a session should not have to wait for that.
     */
    fun prepare() {
        val step = images.prepare()
        val other = TraceFinder(model, params) { step }
        val grey = ByteArray(GreyStrip.WIDTH * GreyStrip.HEIGHT) { (it % 251).toByte() }
        val tip = Point(GreyStrip.WIDTH / 2.0, GreyStrip.MARGIN + SpotFinder.TIP_Y.toDouble())
        for (i in 0L until 40L) {
            val t = 1_000 * MS + i * 16 * MS
            other.onStrip(GreyStrip(t, 0, 0, GreyStrip.WIDTH, GreyStrip.HEIGHT, grey))
            if (i % 3 == 0L) other.onTip(t, tip, Box(tip.x - 50, tip.y - 170, tip.x + 50, tip.y + 10, 1.0, "bottle"))
        }
        other.Search(other.looks[other.looks.size / 2]).sign()
        step.times = times // the other one, which is not timed, has taken it off
    }

    /** Forgets everything, e.g. when the session leaves AIMING. */
    fun reset() {
        ring.clear()
        frames.clear()
        looks.clear()
        next = 0
        lastNs = Long.MIN_VALUE
        peak = null
        search = null
        framesLooked = 0
        framesTraced = 0
        fps = 0.0
    }

    /**
     * A tip the safety filter let through, for the frame at [tNs], with the
     * [bottle] box it was found in (frame px). Returns the signs that are over
     * with it: nearly always none.
     */
    fun onTip(tNs: Long, tip: Point, bottle: Box): List<Sign> {
        framesLooked = 0
        framesTraced = 0
        val strips = ring.all()
        if (strips.isEmpty() || (lastNs != Long.MIN_VALUE && tNs <= lastNs)) return emptyList()
        val new = addFrames(strips, tNs, tip, bottle)
        lastNs = tNs
        lastTip = tip
        fps = rate(strips)
        if (fps >= params.minFps) judge(new, strips.last().tNs)
        val over = advance(tNs / 1e6)
        frames.lastOrNull()?.let { workAhead(new, it.tMs) }
        times?.frameDone()
        return over
    }

    /**
     * The timer: the frame at [tNs] was looked at and has no tip. Without it an open
     * sign would wait for the next tip, and there is none when the bottle leaves the
     * picture after the drop. Call it in the order of the frames, between [onTip].
     *
     * Nothing changes but the time of the report. While a tip could still be joined
     * to the last one ([TraceParams.tipGapMs]) it does nothing: that would add frames
     * from before [tNs]. After that, all that belongs to the time up to [tNs] is known.
     */
    fun onNoTip(tNs: Long): List<Sign> {
        framesLooked = 0
        framesTraced = 0
        if (lastNs == Long.MIN_VALUE || tNs - lastNs <= params.tipGapMs * MS) return emptyList()
        val over = advance(tNs / 1e6)
        workAhead(1, tNs / 1e6)
        times?.frameDone()
        return over
    }

    /** The recording is over: the signs still open. */
    fun flush(): List<Sign> = advance(Double.POSITIVE_INFINITY)

    /** The lengths of the frames held now, by time in ms (for the tests). */
    internal fun lengths(): Map<Double, Double> = looks.associate { it.tMs to it.length }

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
            val seen = timed(times, DropTimes.LOOK) { hang.cut(s, px, py, mm) }
            if (!seen) continue
            looks.add(Look(f.tMs, timed(times, DropTimes.NET) { model.length(hang.picture) }, tip.y > middle))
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

    /** All frames up to [now] (ms) are there: the signs that are over. */
    private fun advance(now: Double): List<Sign> {
        val out = ArrayList<Sign>(0)
        while (next < looks.size) {
            val k = looks[next]
            if (k.tMs + params.afterToMs > now) break
            next++
            if (!measure(k) || k.change <= params.sign) continue
            if (peak != null && k.tMs - overMs > params.quietMs) out.add(end())
            if (k.change > (peak?.change ?: 0.0)) {
                peak = k
                search = null
            }
            overMs = k.tMs
        }
        if (peak != null && overMs + params.quietMs + params.afterToMs <= now) out.add(end())
        letGo(now)
        return out
    }

    /** The hanging drop's length before and after [k]; false when too few frames show it. */
    private fun measure(k: Look): Boolean {
        val old = ArrayList<Double>()
        val late = ArrayList<Double>()
        for (o in looks) {
            if (!o.down) continue
            if (o.tMs >= k.tMs - params.beforeMs && o.tMs <= k.tMs) {
                old.add(o.length)
            } else if (o.tMs >= k.tMs + params.afterFromMs && o.tMs < k.tMs + params.afterToMs) {
                late.add(o.length)
            }
        }
        if (old.size < params.beforeN || late.size < params.afterN) return false
        k.before = median(old)
        k.after = median(late)
        return true
    }

    private fun median(v: ArrayList<Double>): Double {
        v.sort()
        return (v[(v.size - 1) / 2] + v[v.size / 2]) / 2
    }

    /** When the length fell through the middle, and stayed under it (ms). */
    private fun gone(k: Look): Double {
        val half = (k.before + k.after) / 2
        val near = looks.filter { it.tMs > k.tMs - params.goneFromMs && it.tMs < k.tMs + params.goneToMs }
        for (i in 1 until near.size - 1) {
            if (near[i - 1].length > half && near[i].length <= half && near[i + 1].length <= half) return (near[i - 1].tMs + near[i].tMs) / 2
        }
        return k.tMs + params.goneMs
    }

    /** The open sign is over: was there a trace? */
    private fun end(): Sign {
        val s = search ?: Search(peak!!)
        peak = null
        search = null
        return s.sign()
    }

    /**
     * Works on the open sign while it waits for its end, one frame for every two of
     * the [new] ones. Not before every frame a trace may start in is there, that is
     * up to [now] (ms): until then the moment the drop was gone may still move.
     */
    private fun workAhead(new: Int, now: Double) {
        val k = peak ?: return
        if (search == null && now >= k.tMs + params.goneToMs + params.windowMs) search = Search(k)
        val s = search ?: return
        repeat((new + 1) / 2) { if (!s.work(frames.size - 1)) return }
    }

    private fun letGo(now: Double) {
        val strongest = peak?.tMs ?: now
        val old = min(now, strongest) - KEEP_MS
        while (frames.size > 2 && frames[0].tMs < old) frames.removeAt(0)
        while (next > 0 && looks[0].tMs < old) {
            looks.removeAt(0)
            next--
        }
        // a sign that goes on: the pictures after its strongest frame's trace are let go too
        for (f in frames) if (f.tMs < now - KEEP_MS && f.tMs > strongest + KEEP_MS) f.strip = null
    }

    /** The falls that may have begun when the drop seen by [peak] was gone. */
    private inner class Search(private val peak: Look) {
        private inner class Start(val frame: TraceFrame, val tMs: Double)

        private val goneMs = gone(peak)
        private val starts = ArrayList<Start>()
        private val maps = HashMap<Int, Array<TraceMap?>>()
        private var worked = frames[0].number // frames before this number are worked out, or not needed
        private val place = Places()

        init {
            val middle = goneMs + params.startMs
            for (f in frames) for (j in 0 until STARTS) {
                val t = f.tMs - j.toDouble() / STARTS * params.frameMs
                if (f.mm > 0 && t >= middle - params.windowMs && t <= middle + params.windowMs) starts.add(Start(f, t))
            }
        }

        /** Works out one more of the first [size] frames held; false when none is left. */
        fun work(size: Int): Boolean {
            while (worked < frames[0].number + size) {
                val f = frames[worked++ - frames[0].number]
                if (!f.judged) continue
                val windows = windows(f) ?: continue
                val i = f.number - frames[0].number
                val d = f.difference ?: images.difference(frames[i - 1], f, frames[i + 1]).also { f.difference = it }
                timed(times, DropTimes.NOISE) { images.maps(d, f.mm, windows) }
                maps[f.number] = windows
                framesTraced++
                return true
            }
            return false
        }

        /** The part of [f] the falls pass through, for each length of streak; null: none does. */
        private fun windows(f: TraceFrame): Array<TraceMap?>? {
            val box = Array(TraceImages.SMEAR_MM.size) { intArrayOf(Int.MAX_VALUE, Int.MAX_VALUE, Int.MIN_VALUE, Int.MIN_VALUE) }
            for (s in starts) if (counts(s, f)) {
                place.find(s.frame, s.tMs, f)
                for (i in 0 until PATHS) {
                    val b = box[place.streak[i / (PATHS / SCALES.size)]]
                    val y = place.row[i / BESIDE]
                    val x = place.col[i]
                    if (y !in 0 until TraceImages.AREA_H || x !in 0 until TraceImages.AREA_W) continue
                    b[0] = min(b[0], x)
                    b[1] = min(b[1], y)
                    b[2] = max(b[2], x + 1)
                    b[3] = max(b[3], y + 1)
                }
            }
            if (box.all { it[2] < 0 }) return null
            return Array(box.size) { i -> box[i].takeIf { it[2] > 0 }?.let { TraceMap(it[0], it[1], it[2], it[3]) } }
        }

        /** Whether [f] is one of the frames in which a fall from [s] is looked for. */
        private fun counts(s: Start, f: TraceFrame): Boolean {
            val dt = f.tMs - s.tMs
            return f.number > s.frame.number && f.number <= s.frame.number + params.frames && dt >= params.fromMs && dt < params.toMs
        }

        fun sign(): Sign {
            while (work(frames.size)) { /* until none is left */ }
            var score = 0.0
            var release = goneMs
            for (s in starts) {
                val v = timed(times, DropTimes.SUM) { trace(s) }
                if (v > score) {
                    score = v
                    release = s.tMs
                }
            }
            return Sign(pyRound(goneMs * MS).toLong(), pyRound(release * MS).toLong(), peak.before, peak.after, score, score > params.score)
        }

        /** The best sum along a fall that starts at [s]. */
        private fun trace(s: Start): Double {
            val light = DoubleArray(PATHS)
            val dark = DoubleArray(PATHS)
            val seen = IntArray(PATHS)
            var best = 0.0
            var n = 0
            val at = s.frame.number - frames[0].number
            for (f in frames.subList(at + 1, min(at + 1 + params.frames, frames.size))) {
                if (!counts(s, f)) continue
                n++
                val root = sqrt(n.toDouble())
                val m = maps[f.number] ?: continue
                place.find(s.frame, s.tMs, f)
                for (i in 0 until PATHS) {
                    val y = place.row[i / BESIDE]
                    val x = place.col[i]
                    if (y !in 0 until TraceImages.AREA_H || x !in 0 until TraceImages.AREA_W) continue
                    val z = m[place.streak[i / (PATHS / SCALES.size)]]!!.at(x, y).toDouble()
                    light[i] += min(z, params.cap)
                    dark[i] += min(-z, params.cap)
                    seen[i]++
                    if (seen[i] >= params.need && place.mm[i / BESIDE] <= params.lenMm) best = max(best, max(light[i], dark[i]) / root)
                }
            }
            return best
        }
    }

    /**
     * Where the falls tried from one start are in a later frame. A fall is one of
     * [SCALES] (the mm scale is uncertain) x [HANG_MM] (the height it starts from)
     * x [SIDE_MM] x [SLOPES], in this order.
     */
    private class Places {
        /** Index into [TraceImages.SMEAR_MM], per scale. */
        val streak = IntArray(SCALES.size)

        /** Under the tip, mm, and the row of the area, per scale and height. */
        val mm = DoubleArray(SCALES.size * HANG_MM.size)
        val row = IntArray(mm.size)

        /** The column of the area, per fall. */
        val col = IntArray(PATHS)

        fun find(start: TraceFrame, startMs: Double, f: TraceFrame) {
            val s = (f.tMs - startMs) / 1e3
            var i = 0
            var j = 0
            for ((k, q) in SCALES.withIndex()) {
                val long = 3 + SpotFinder.G_MM_S2 * s / q * 0.010 // in 10 ms
                streak[k] = TraceImages.SMEAR_MM.indices.minBy { abs(ln(long / TraceImages.SMEAR_MM[it])) }
                for (y0 in HANG_MM) {
                    val y = (y0 + SpotFinder.G_MM_S2 / 2 * (s * s)) / q
                    mm[i] = y
                    row[i++] = Math.rint(start.oy + SpotFinder.TIP_Y + y / start.mm - f.oy - TraceImages.AREA_Y).toInt()
                    for (x0 in SIDE_MM) for (slope in SLOPES) {
                        val x = x0 + slope * (y - y0 / q)
                        col[j++] = Math.rint(start.ox + SpotFinder.TIP_X + x / start.mm - f.ox - TraceImages.AREA_X).toInt()
                    }
                }
            }
        }
    }

    private companion object {
        /** Frames this much older than any still in use are let go, ms. */
        const val KEEP_MS = 600.0
        const val STARTS = 4 // per frame
        val SCALES = doubleArrayOf(0.9, 1.0, 1.1)
        val HANG_MM = doubleArrayOf(2.0, 3.0, 4.0, 5.0, 6.0)
        val SIDE_MM = doubleArrayOf(-2.0, -1.0, 0.0, 1.0, 2.0)
        val SLOPES = doubleArrayOf(-0.08, 0.0, 0.08)
        val BESIDE = SIDE_MM.size * SLOPES.size
        val PATHS = SCALES.size * HANG_MM.size * BESIDE
    }
}
