package org.isabet.core.tip

import org.isabet.core.Box
import org.isabet.core.Point
import kotlin.math.hypot
import kotlin.math.max

/**
 * Settings of the tip safety filter ([TipFilter], [EyeGate]). A wrong tip is
 * worse than no tip: on the final test some attempts showed the tip in a wrong
 * place. These settings sit on top of the frozen models, crop and thresholds
 * and change none of them. Lengths are in bottle-box sides, so they hold at any
 * distance from the camera.
 */
data class TipFilterSettings(
    /** A tip is used only after this long of consistent tips, by capture times, ms. */
    val windowMs: Long = 100,
    /**
     * ...and at least this many tips covering that time, the oldest at or before
     * its start. A steady tip gives 4 at 30 fps and 7 at 60 fps; 3 still lets one
     * missed frame at 30 fps through. With the default window and gap, 3 always
     * holds; it binds only when [windowMs] or [maxGapMs] are changed.
     */
    val minSamples: Int = 3,
    /** Longer than this without a tip breaks the run (one missed frame at 30 fps does not), ms. */
    val maxGapMs: Long = 70,
    /** Every tip in the window is within this of the newest, in bottle sides. */
    val maxSpreadSides: Double = 0.25,
    /** Faster than this between two tips is an implausible jump, bottle sides per second... */
    val maxSpeedSidesPerS: Double = 3.0,
    /** ...unless the step is under this (detector jitter), in bottle sides. */
    val jitterSides: Double = 0.1,
    /** The tip must lie inside the bottle box grown by this on each side, in bottle sides. */
    val bottleMarginSides: Double = 0.1,
    /**
     * No aiming guidance from a tip farther than this from the nearest eye
     * centre, mm. 100 (was 60, changed after the final test): a tip this rule
     * drops reaches the state machine as "no tip", so with 60 the app said
     * BOTTLE_NOT_VISIBLE while the bottle approached. Correctly aimed tips on a
     * PC video were at 35 mm median, 42 mm p95.
     */
    val eyeMaxDistanceMm: Double = 100.0,
)

/**
 * Lets a tip through only once it has been consistent for a short time: tips
 * one after another (no gap longer than [TipFilterSettings.maxGapMs]) for at
 * least [TipFilterSettings.windowMs] by capture timestamps (never frame
 * counts), all close to the newest, with no implausible jump between two of
 * them, each inside its bottle box. A jump or a tip outside its box starts
 * the run again from that tip. The tip let through is the newest one as is (no
 * smoothing), so a tracked tip has no lag; the delay is only to the first
 * tip of a run ([TipFilterSettings.windowMs]). Results in capture order, from
 * one thread.
 */
class TipFilter(val s: TipFilterSettings = TipFilterSettings()) {
    private class Sample(val tNs: Long, val p: Point, val side: Double)

    private val run = ArrayDeque<Sample>()

    /** Why the last tip was held back (for logs); "" when it went through or there was none. */
    var lastReason: String = ""
        private set

    /** The tip to use for the frame at [tNs] (its uc result [tip] with the [bottle] box used), or null. */
    fun offer(tNs: Long, tip: Tip?, bottle: Box?): Tip? {
        lastReason = ""
        val last = run.lastOrNull()
        if (last != null && tNs <= last.tNs) return null.also { lastReason = "out of order" }
        if (last != null && tNs - last.tNs > s.maxGapMs * MS) run.clear()
        if (tip == null || bottle == null) return null // a gap: the run waits up to maxGapMs
        val side = max(bottle.x2 - bottle.x1, bottle.y2 - bottle.y1)
        val p = Point(tip.x, tip.y)
        val m = s.bottleMarginSides * side
        if (p.x < bottle.x1 - m || p.x > bottle.x2 + m || p.y < bottle.y1 - m || p.y > bottle.y2 + m) {
            run.clear()
            return null.also { lastReason = "outside bottle" }
        }
        run.lastOrNull()?.let { prev ->
            val step = hypot(p.x - prev.p.x, p.y - prev.p.y) / side
            val speed = step / ((tNs - prev.tNs) / 1e9)
            if (step > s.jitterSides && speed > s.maxSpeedSidesPerS) {
                run.clear()
                lastReason = "jump"
            }
        }
        run.addLast(Sample(tNs, p, side))
        // keep just enough to cover the window: the oldest sample at or before tNs - window
        while (run.size > 1 && tNs - run[1].tNs >= s.windowMs * MS) run.removeFirst()
        val span = tNs - run.first().tNs
        val spread = run.maxOf { hypot(it.p.x - p.x, it.p.y - p.y) / side }
        return when {
            lastReason.isNotEmpty() -> null
            span < s.windowMs * MS -> null.also { lastReason = "settling" }
            run.size < s.minSamples -> null.also { lastReason = "too few" }
            spread > s.maxSpreadSides -> null.also { lastReason = "spread" }
            else -> tip
        }
    }

    fun reset() = run.clear()

    private companion object {
        const val MS = 1_000_000L
    }
}

/**
 * No aiming guidance from a tip far from the eyes: the tip is used only within
 * [TipFilterSettings.eyeMaxDistanceMm] of the nearest eye centre, by this
 * frame's scale. Without a face or a scale there is no tip (never a guess).
 */
object EyeGate {
    fun allows(tip: Point, eyes: List<Point>, mmPerPx: Double?, maxMm: Double): Boolean =
        distanceMm(tip, eyes, mmPerPx)?.let { it <= maxMm } ?: false

    /** The tip's distance to the nearer eye, mm; null without eyes or scale. */
    fun distanceMm(tip: Point, eyes: List<Point>, mmPerPx: Double?): Double? {
        if (eyes.isEmpty() || mmPerPx == null || !mmPerPx.isFinite() || mmPerPx <= 0) return null
        return eyes.minOf { hypot(tip.x - it.x, tip.y - it.y) } * mmPerPx
    }
}

/**
 * For the phone measurements: how long after the tip appears the filter first
 * lets it through. A tip "appears" at the first raw tip after more than
 * [maxGapMs] without one (the filter's own gap); the delay is that tip's
 * capture time to the first tip let through. Results in capture order.
 */
class AcquireDelay(private val maxGapMs: Long) {
    private var startNs = Long.MIN_VALUE
    private var lastRawNs = Long.MIN_VALUE
    private var showing = false

    /** One uc result: a raw tip or not, and whether the filter let it through. Returns a finished delay, ms. */
    fun offer(tNs: Long, raw: Boolean, passed: Boolean): Double? {
        if (raw) {
            if (!showing && (startNs == Long.MIN_VALUE || tNs - lastRawNs > maxGapMs * 1_000_000)) startNs = tNs
            lastRawNs = tNs
        }
        if (!passed) {
            if (showing && !raw) startNs = Long.MIN_VALUE
            showing = false
            return null
        }
        if (showing) return null
        showing = true
        return if (startNs == Long.MIN_VALUE) null else (tNs - startNs) / 1e6
    }
}
