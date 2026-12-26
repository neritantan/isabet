package org.isabet.core.tip

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FacePairQueueTest {
    private val ms = 1_000_000L
    private fun q() = FacePairQueue<String>(100 * ms)

    @Test
    fun `a frame waits for the uc result of its time, then goes`() {
        val q = q()
        q.add("f0", 0, 5 * ms)
        assertEquals(emptyList<String>(), q.ready(5 * ms))
        q.onResult(-16 * ms) // older frame's result: not enough
        assertEquals(emptyList<String>(), q.ready(20 * ms))
        q.onResult(0) // its own frame
        assertEquals(listOf("f0"), q.ready(60 * ms))
        assertEquals(0L, q.timedOut)
    }

    @Test
    fun `a later result also releases it`() {
        val q = q()
        q.add("f0", 0, 5 * ms)
        q.onResult(17 * ms) // uc skipped the frame at 0 (mailbox), took the next
        assertEquals(listOf("f0"), q.ready(30 * ms))
    }

    @Test
    fun `uc late beyond the wait or missing - the frame goes on its own after 100 ms`() {
        val q = q()
        q.add("f0", 0, 5 * ms)
        q.add("f1", 33 * ms, 38 * ms)
        assertEquals(emptyList<String>(), q.ready(104 * ms))
        assertEquals(105 * ms, q.nextDeadlineNs())
        assertEquals(listOf("f0"), q.ready(105 * ms))
        assertEquals(listOf("f1"), q.ready(138 * ms))
        assertEquals(2L, q.timedOut)
        assertNull(q.nextDeadlineNs())
    }

    @Test
    fun `results without a tip release frames like any other`() {
        // the queue only sees result times; "no box" results come at once at 60/s
        val q = q()
        q.add("f0", 0, 3 * ms)
        q.onResult(0)
        assertEquals(listOf("f0"), q.ready(4 * ms))
    }

    @Test
    fun `out of order results never move the mark back, and frames keep their order`() {
        val q = q()
        q.add("f0", 0, 1 * ms)
        q.add("f1", 33 * ms, 34 * ms)
        q.add("f2", 66 * ms, 67 * ms)
        q.onResult(40 * ms)
        q.onResult(10 * ms) // a late older result
        assertEquals(40 * ms, q.resultsUpToNs)
        assertEquals(listOf("f0", "f1"), q.ready(50 * ms))
        q.onResult(66 * ms)
        assertEquals(listOf("f2"), q.ready(70 * ms))
    }

    @Test
    fun `a waiting head holds the frames behind it`() {
        val q = q()
        q.add("f0", 0, 0)
        q.add("f1", 33 * ms, 33 * ms)
        // nothing for f0 yet; f1 may not overtake it
        assertEquals(emptyList<String>(), q.ready(50 * ms))
        q.onResult(33 * ms)
        assertEquals(listOf("f0", "f1"), q.ready(51 * ms))
        assertEquals(2, q.maxHeld)
    }

    @Test
    fun `without models nothing waits`() {
        val q = FacePairQueue<String>(100 * ms, waiting = false)
        q.add("f0", 0, 0)
        assertEquals(listOf("f0"), q.ready(0))
        assertEquals(0L, q.timedOut)
    }

    @Test
    fun `box state per camera frame`() {
        assertEquals(BoxState.NONE_YET, BoxState.of(1000, null, false, 300, null))
        assertEquals(BoxState.NO_BOTTLE, BoxState.of(1000, 950, false, 300, 990))
        assertEquals(BoxState.USABLE, BoxState.of(1000, 700, true, 300, 990))
        assertEquals(BoxState.OLD_SISE_RUNNING, BoxState.of(1000, 699, true, 300, 900))
        assertEquals(BoxState.OLD_SISE_LATE, BoxState.of(1000, 699, true, 300, null))
        assertEquals(BoxState.OLD_SISE_LATE, BoxState.of(1000, 699, true, 300, 699)) // the run is for the box's own frame
        assertTrue(BoxState.of(1000, 1001, true, 300, null) != BoxState.USABLE) // a box from the future is not used, as BoxHolder
    }
}
