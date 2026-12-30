package org.isabet.core.drop

/**
 * What the drop finder costs in normal use: its time per camera frame, and the tips it
 * had to skip, for one line in the log at the end of a session. A camera frame's time
 * is the work from its strip to the next one's, tips included, as GoneBenchActivity
 * counts it. Fixed memory: tenths of a millisecond are counted.
 */
class FinderLoad {
    private val bins = IntArray(BINS)
    private var frames = 0
    private var ns = -1L // of the open frame; -1: none
    private var skipped = 0

    /** A camera frame's work begins; the one before is complete. */
    @Synchronized
    fun frame() {
        close()
        ns = 0
    }

    /** Work for the open frame. */
    @Synchronized
    fun add(ns: Long) {
        if (this.ns >= 0) this.ns += ns
    }

    @Synchronized
    fun skippedTip() {
        skipped++
    }

    @Synchronized
    fun reset() {
        bins.fill(0)
        frames = 0
        ns = -1
        skipped = 0
    }

    private fun close() {
        if (ns < 0) return
        bins[(ns / BIN_NS).toInt().coerceIn(0, BINS - 1)]++
        frames++
        ns = -1
    }

    /** The 95th percentile, ms, rounded up to a tenth; null without frames. */
    @Synchronized
    fun p95Ms(): Double? {
        close()
        if (frames == 0) return null
        val rank = (frames * 95L + 99) / 100
        var sum = 0L
        for (i in bins.indices) {
            sum += bins[i]
            if (sum >= rank) return (i + 1) / 10.0
        }
        return null
    }

    /** "frames=1234 p95_ms=6.1 skipped_tips=0". */
    @Synchronized
    fun line(): String = "p95_ms=${p95Ms() ?: "-"} skipped_tips=$skipped".let { "frames=$frames $it" }

    private companion object {
        const val BIN_NS = 100_000L
        const val BINS = 2000 // up to 200 ms; longer ones are in the last
    }
}
