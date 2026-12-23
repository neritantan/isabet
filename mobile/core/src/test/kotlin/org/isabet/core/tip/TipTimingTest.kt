package org.isabet.core.tip

import org.isabet.core.Box
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.junit.jupiter.api.Test

/** Timing rules of the tip chain, by capture timestamps (no model, no data). */
class TipTimingTest {
    private val box = Box(10.0, 20.0, 30.0, 40.0, 0.9, "bottle")

    @Test
    fun `the box holder follows capture times, not arrival order`() {
        val h = BoxHolder(170)
        assertNull(h.get(1000))
        h.onSise(1000, box)
        assertNotNull(h.get(1170)) // 170 included
        assertNull(h.get(1171))
        assertNull(h.get(999)) // a frame older than the box: not used
        h.onSise(1100, null) // newer "no bottle": dropped at once
        assertNull(h.get(1120))
        h.onSise(1050, box) // a late result for an older frame changes nothing
        assertNull(h.get(1120))
        h.onSise(1200, box)
        assertEquals(box, h.get(1210))
    }

    @ParameterizedTest
    @ValueSource(ints = [30, 60, 120])
    fun `sise runs at about 10 Hz at any camera rate`(fps: Int) {
        val gate = RateGate(10.0)
        val dt = 1_000_000_000L / fps
        var taken = 0
        for (i in 0 until fps * 10) { // 10 s, with a little jitter
            val t = i * dt + (if (i % 3 == 0) dt / 10 else 0)
            if (gate.due(t)) {
                gate.take(t)
                taken++
            }
        }
        assertTrue(taken in 95..105, "$taken runs in 10 s at $fps fps")
    }

    @Test
    fun `a busy sise worker does not shift the schedule to frame counts`() {
        val gate = RateGate(10.0)
        val dt = 1_000_000_000L / 60
        val takenAt = ArrayList<Long>()
        for (i in 0 until 600) {
            val t = i * dt
            // the worker is busy for the 2 frames after each run
            val busy = takenAt.isNotEmpty() && t - takenAt.last() < 3 * dt
            if (gate.due(t) && !busy) {
                gate.take(t)
                takenAt.add(t)
            }
        }
        val gaps = takenAt.zipWithNext { a, b -> (b - a) / 1e6 }
        assertTrue(gaps.all { it in 90.0..110.0 }, "gaps ms ${gaps.distinct()}")
    }

    @Test
    fun `a tip is paired only with a face of the same moment`() {
        val track = TipTrack()
        val tip = Tip(Box(1.0, 1.0, 3.0, 3.0, 0.5, "tip"))
        track.add(TipTrack.Entry(1_000_000_000, tip, box))
        track.add(TipTrack.Entry(1_016_000_000, null, box)) // next frame: no tip
        track.add(TipTrack.Entry(1_008_000_000, tip, box)) // late, older: goes in its place
        assertEquals(1_016_000_000, track.latest()!!.tNs)
        assertEquals(tip, track.nearest(1_005_000_000, 33_000_000)!!.tip)
        assertNull(track.nearest(1_020_000_000, 33_000_000)!!.tip) // nearest says "no tip"
        assertNull(track.nearest(1_200_000_000, 33_000_000)) // nothing near: no tip at all
    }
}
