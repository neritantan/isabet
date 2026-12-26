package org.isabet.core.tip

/**
 * Holds face frames until the tip result they pair with can exist. uc results
 * come out roughly in capture order, each for one camera frame (with a tip,
 * without one, or "no box"). A face frame at t is released once a result for
 * t or later has arrived: any result nearer t is in by then. Without one, it
 * is released after [maxWaitNs], and goes on without a tip. Frames leave in
 * the order they came (capture order), none is dropped, and a frame waiting
 * at the head holds the ones after it. With [waiting] false (no tip models)
 * every frame is released at once. Not thread-safe: use it from one thread.
 */
class FacePairQueue<T>(private val maxWaitNs: Long, var waiting: Boolean = true) {
    private class Item<T>(val value: T, val tNs: Long, val arrivedNs: Long)

    private val items = ArrayDeque<Item<T>>()
    /** Capture time of the newest uc result so far. */
    var resultsUpToNs = Long.MIN_VALUE
        private set
    /** Frames released by [maxWaitNs] rather than by a result. */
    var timedOut = 0L
        private set
    /** Most frames held at once. */
    var maxHeld = 0
        private set

    val size: Int get() = items.size

    /** A face frame captured at [tNs], arriving at [nowNs]; then call [ready]. */
    fun add(value: T, tNs: Long, nowNs: Long) {
        items.addLast(Item(value, tNs, nowNs))
        if (items.size > maxHeld) maxHeld = items.size
    }

    /** A uc result for the frame captured at [tNs] arrived; a late older one moves nothing back. */
    fun onResult(tNs: Long) {
        if (tNs > resultsUpToNs) resultsUpToNs = tNs
    }

    /** The frames that may go now, oldest first. */
    fun ready(nowNs: Long): List<T> {
        val out = ArrayList<T>(1)
        while (items.isNotEmpty()) {
            val h = items.first()
            val byResult = !waiting || resultsUpToNs >= h.tNs
            val byTime = nowNs - h.arrivedNs >= maxWaitNs
            if (!byResult && !byTime) break
            if (!byResult) timedOut++
            out.add(items.removeFirst().value)
        }
        return out
    }

    /** When the head frame times out (arrival time base), or null when empty. */
    fun nextDeadlineNs(): Long? = items.firstOrNull()?.let { it.arrivedNs + maxWaitNs }
}

/**
 * Where the box stood when a camera frame came in, for the share of time the
 * tip chain could run (one count per camera frame).
 */
enum class BoxState {
    /** A box from sise, young enough for uc. */
    USABLE,
    /** sise's newest result: no bottle (it drops the box). */
    NO_BOTTLE,
    /** No sise result yet. */
    NONE_YET,
    /** The box is too old, and sise is still running on a newer frame. */
    OLD_SISE_RUNNING,
    /** The box is too old, and no newer sise run is under way (started late or skipped). */
    OLD_SISE_LATE,
    ;

    companion object {
        /**
         * [boxFrameMs]: capture time of sise's newest result, null before the
         * first; [hasBox]: it found a bottle; [runningFrameMs]: the frame sise is
         * running on now, if any.
         */
        fun of(nowMs: Long, boxFrameMs: Long?, hasBox: Boolean, maxAgeMs: Long, runningFrameMs: Long?): BoxState = when {
            boxFrameMs == null -> NONE_YET
            !hasBox -> NO_BOTTLE
            nowMs - boxFrameMs in 0..maxAgeMs -> USABLE
            runningFrameMs != null && runningFrameMs > boxFrameMs -> OLD_SISE_RUNNING
            else -> OLD_SISE_LATE
        }
    }
}
