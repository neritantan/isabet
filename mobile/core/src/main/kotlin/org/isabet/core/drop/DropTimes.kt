package org.isabet.core.drop

/**
 * Optional step clock for profiling a finder on a phone ([DropFinder.times],
 * [GoneFinder.times]). Null by default: then nothing is timed and the finder
 * works as without it.
 * Not thread-safe; read it on the finder's thread.
 */
class DropTimes {
    /** Nanoseconds per step of the frame being worked out. */
    private val cur = LongArray(STEPS.size)

    /** One entry per frame looked at: nanoseconds per step, in [STEPS] order. */
    val frames = ArrayList<LongArray>()

    /** Nanoseconds of [FallFit] per tip. */
    val fits = ArrayList<Long>()

    /** Called by a [Background] for its own steps. */
    fun add(step: Int, ns: Long) {
        cur[step] += ns
    }

    internal fun frameDone() {
        frames.add(cur.copyOf())
        cur.fill(0)
    }

    fun clear() {
        frames.clear()
        fits.clear()
        cur.fill(0)
    }

    companion object {
        const val SMOOTH = 0
        const val FLOW = 1
        const val WARP = 2
        const val MEDIAN = 3
        const val THRESHOLD = 4
        const val BLOBS = 5

        // of GoneFinder, which also has the first four
        const val GONE = 6
        const val STILL = 7
        const val NOISE = 8
        const val SUM = 9

        /** Of [TrackedGoneFinder], which has all of [GoneFinder]'s: comparing pieces of the bottle. */
        const val MATCH = 10

        /** Step names, by index. */
        val STEPS = listOf("smooth", "flow", "warp", "median", "threshold", "blobs", "gone", "still", "noise", "sum", "match")
    }
}

/** Runs [f], adding its time to [step] of [t] when there is a clock. */
inline fun <T> timed(t: DropTimes?, step: Int, f: () -> T): T {
    if (t == null) return f()
    val t0 = System.nanoTime()
    val r = f()
    t.add(step, System.nanoTime() - t0)
    return r
}
