package org.isabet.core.drop

import org.isabet.core.Box
import org.isabet.core.Point
import org.isabet.core.pyRound
import org.isabet.core.tip.RgbaImage
import java.nio.Buffer
import kotlin.math.max
import kotlin.math.min

/**
 * A grey piece of one upright camera frame: [grey] holds [width] x [height]
 * bytes, row by row; its top left corner is ([x0], [y0]) in the frame (it may
 * lie outside it). [tNs] is the frame's sensor timestamp. Not to be changed
 * after it was given to [DropFinder.onStrip].
 */
class GreyStrip(val tNs: Long, val x0: Int, val y0: Int, val width: Int, val height: Int, val grey: ByteArray) {
    init {
        require(grey.size == width * height) { "${grey.size} bytes for ${width}x$height" }
    }

    companion object {
        /** Room around the search strip for the hand to move while the tip result is on its way, px. */
        const val MARGIN = 60
        const val WIDTH = SpotFinder.STRIP_W + 2 * MARGIN
        const val HEIGHT = SpotFinder.STRIP_H + 2 * MARGIN

        /**
         * The strip to keep for a frame: [WIDTH] x [HEIGHT] round the newest known
         * tip (frame px), 80 + 60 px to each side, 30 + 60 px above it, the rest
         * below. Outside the frame the nearest frame pixel is repeated. Grey as
         * OpenCV's BGR2GRAY. Copies, so the frame can be released afterwards.
         */
        fun cut(img: RgbaImage, tip: Point, tNs: Long): GreyStrip {
            val x0 = pyRound(tip.x).toInt() - SpotFinder.TIP_X - MARGIN
            val y0 = pyRound(tip.y).toInt() - SpotFinder.TIP_Y - MARGIN
            val out = ByteArray(WIDTH * HEIGHT)
            // the part inside the frame (at least its nearest row and column)
            val a = x0.coerceIn(0, img.width - 1)
            val b = (x0 + WIDTH - 1).coerceIn(0, img.width - 1)
            val row = ByteArray((b - a + 1) * 4)
            val src = img.buf.duplicate()
            val seek: Buffer = src // Buffer.position: ByteBuffer's own is missing on older Android
            for (y in 0 until HEIGHT) {
                val fy = (y0 + y).coerceIn(0, img.height - 1)
                seek.position((fy * img.width + a) * 4)
                src.get(row)
                val o = y * WIDTH
                for (x in 0 until WIDTH) {
                    val i = ((x0 + x).coerceIn(a, b) - a) * 4
                    val r = row[i].toInt() and 0xFF
                    val g = row[i + 1].toInt() and 0xFF
                    val bl = row[i + 2].toInt() and 0xFF
                    out[o + x] = ((r * 9798 + g * 19235 + bl * 3735 + 16384) shr 15).toByte()
                }
            }
            return GreyStrip(tNs, x0, y0, WIDTH, HEIGHT, out)
        }
    }
}

/** Settings of [DropFinder] (Python FinderParams). */
data class FinderParams(
    /** How far back strips are kept, ms. */
    val ringMs: Long = 500,
    /** Two tips this close are joined by a straight line, ms. */
    val tipGapMs: Long = 70,
    /** One report per fall, ms. */
    val quietMs: Long = 500,
    /** Automatic detection is off below this frame rate (30 fps: button only). */
    val minFps: Double = 45.0,
    val fall: FallParams = FallParams(),
)

/** A fall seen under the tip. Not a probability, and not "entered the eye". */
data class DropFound(
    /** Fitted start of the fall. */
    val releaseNs: Long,
    /** Frames of the first and last spot. */
    val firstNs: Long,
    val lastNs: Long,
    val spots: Int,
    val fitMm: Double,
    /** The tip that completed it, frame px. */
    val tip: Point,
    val mmPerPx: Double,
    val fps: Double,
)

/**
 * The last [ringMs] of strips. The camera thread adds, the drop thread reads.
 */
internal class StripRing(private val ringMs: Long) {
    private val items = ArrayDeque<GreyStrip>()

    @Synchronized
    fun add(s: GreyStrip) {
        val last = items.lastOrNull()
        if (last != null && s.tNs <= last.tNs) return
        while (items.isNotEmpty() && s.tNs - items.first().tNs > ringMs * MS) items.removeFirst()
        items.addLast(s)
    }

    @Synchronized
    fun all(): List<GreyStrip> = items.toList()

    @Synchronized
    fun clear() = items.clear()
}

/**
 * Looks back for a falling drop when a tip arrives (Python drop_finder). The
 * camera leaves one grey strip per frame ([onStrip]); the tip of the same moment
 * comes ~100 ms later ([onTip]), and only then are the frames up to it looked
 * at. Works from timestamps only, never from frame counts.
 *
 * [onStrip] may be called from the camera thread while [onTip] runs on another;
 * [onTip], [reset] and [prepare] belong on one thread, and take a few ms per frame.
 *
 * [background] makes the image step that takes nearly all the time; it is called
 * once, on that thread. The default is the Kotlin code.
 */
class DropFinder(val params: FinderParams = FinderParams(), background: () -> Background = ::KotlinBackground) {
    private val ring = StripRing(params.ringMs)
    private val rows = ArrayList<Row>()
    private val spotFinder = SpotFinder(params.fall, background)
    private val fallFit = FallFit(params.fall)
    private var lastNs = Long.MIN_VALUE
    private var lastTip = Point(0.0, 0.0)
    private var quietNs = Long.MIN_VALUE

    /** Frames looked at by the last [onTip]. */
    var framesLooked = 0
        private set

    /** The camera's rate at the last [onTip], from the median time between strips; 0 when unknown. */
    var fps = 0.0
        private set

    /** Profiling only (step times per frame looked at); null: nothing is timed. */
    var times: DropTimes?
        get() = spotFinder.times
        set(v) {
            spotFinder.times = v
        }

    /** Every camera frame, in time order. */
    fun onStrip(s: GreyStrip) = ring.add(s)

    /** Creates the background step now (loading a library takes a while), not at the first tip. */
    fun prepare() {
        spotFinder.prepare()
    }

    /** Forgets everything, e.g. when the session leaves AIMING. */
    fun reset() {
        ring.clear()
        rows.clear()
        lastNs = Long.MIN_VALUE
        quietNs = Long.MIN_VALUE
        framesLooked = 0
        fps = 0.0
    }

    /**
     * A tip the safety filter let through, for the frame at [tNs], with the
     * [bottle] box it was found in (frame px). Returns the fall this tip
     * completed, if any. [eye] is not used by the decision (kept for a later
     * rule).
     */
    @Suppress("UNUSED_PARAMETER")
    fun onTip(tNs: Long, tip: Point, bottle: Box, eye: Point? = null): DropFound? {
        framesLooked = 0
        val strips = ring.all()
        if (strips.isEmpty() || (lastNs != Long.MIN_VALUE && tNs <= lastNs)) return null
        val now = strips.last().tNs
        val mm = params.fall.bottleMm / max(20.0, min(bottle.x2 - bottle.x1, bottle.y2 - bottle.y1))
        val new = addRows(strips, tNs, tip, bottle, mm)
        lastNs = tNs
        lastTip = tip
        while (rows.isNotEmpty() && now - rows[0].tNs > params.ringMs * MS) rows.removeAt(0)
        fps = rate(strips)
        if (fps < params.minFps) return null
        for (i in max(1, rows.size - new - 1) until rows.size - 1) {
            val r = rows[i]
            if (!r.down || (i - 1..i + 1).any { rows[it].strip == null }) continue
            r.spots = spotFinder.find(r, rows[i - 1], rows[i + 1])
            framesLooked++
        }
        val f0 = System.nanoTime()
        val found = fallFit.falls(rows)
        times?.fits?.add(System.nanoTime() - f0)
        if (found.isEmpty()) return null
        val best = found.maxBy { it.n } // the first of the longest
        val end = rows[found.maxOf { it.last }].tNs
        val quiet = quietNs
        quietNs = max(end, quiet)
        if (quiet != Long.MIN_VALUE && end - quiet <= params.quietMs * MS) return null
        return DropFound(
            pyRound(best.releaseMs * MS).toLong(), rows[best.first].tNs, rows[best.last].tNs,
            best.n, best.fitMm, tip, mm, fps,
        )
    }

    /** The spots of the frames held now, by timestamp (for the tests). */
    internal fun spotsByFrame(): Map<Long, List<Spot>> = rows.filter { it.spots.isNotEmpty() }.associate { it.tNs to it.spots }

    /** One row per waiting frame up to [tNs]; between two tips the tip moves in a straight line. */
    private fun addRows(strips: List<GreyStrip>, tNs: Long, tip: Point, bottle: Box, mm: Double): Int {
        val first = lastNs == Long.MIN_VALUE
        val join = !first && tNs - lastNs <= params.tipGapMs * MS
        var new = 0
        for (s in strips) {
            if (s.tNs > tNs || (!first && s.tNs <= lastNs)) continue
            val row = Row(s.tNs)
            if (join || s.tNs == tNs) {
                var x = tip.x
                var y = tip.y
                if (s.tNs != tNs) {
                    val f = (s.tNs - lastNs).toDouble() / (tNs - lastNs)
                    x = lastTip.x + f * (tip.x - lastTip.x)
                    y = lastTip.y + f * (tip.y - lastTip.y)
                }
                row.mm = mm
                row.down = y > (bottle.y1 + bottle.y2) / 2
                row.ox = pyRound(x).toInt() - SpotFinder.TIP_X
                row.oy = pyRound(y).toInt() - SpotFinder.TIP_Y
                val inside = row.ox - s.x0 in 0..s.width - SpotFinder.STRIP_W && row.oy - s.y0 in 0..s.height - SpotFinder.STRIP_H
                if (inside) row.strip = s
            }
            rows.add(row)
            new++
        }
        return new
    }
}

/** The camera's rate from the median time between strips; 0 when unknown. */
internal fun rate(strips: List<GreyStrip>): Double {
    if (strips.size < 2) return 0.0
    val d = LongArray(strips.size - 1) { strips[it + 1].tNs - strips[it].tNs }
    d.sort()
    return 1e9 / ((d[(d.size - 1) / 2] + d[d.size / 2]) / 2.0)
}

internal const val MS = 1_000_000L // ns
