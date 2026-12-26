package org.isabet.core.tip

import org.isabet.core.Box
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class TipPlaceCheckTest {
    private fun tip(x: Double, y: Double) = Tip(Box(x - 2, y - 2, x + 2, y + 2, 0.9, "tip"))
    private val ms = 1_000_000L

    @Test
    fun `tips are checked against the fresh box of the same moment`() {
        val c = TipPlaceCheck(17 * ms, 0.1)
        c.onTip(100 * ms, tip(150.0, 150.0)) // on the bottle
        c.onTip(110 * ms, tip(400.0, 150.0)) // where the bottle was, not where it is
        c.onTip(300 * ms, tip(150.0, 150.0)) // too far in time from the box below
        val box = Box(100.0, 100.0, 200.0, 300.0, 0.9, "bottle")
        assertEquals(1 to 1, c.onBox(105 * ms, box))
        assertEquals(0 to 0, c.onBox(105 * ms, box)) // each tip counted once
        assertEquals(1 to 0, c.onBox(290 * ms, box))
    }

    @Test
    fun `the margin is a share of the box's longer side`() {
        val c = TipPlaceCheck(17 * ms, 0.1)
        val box = Box(100.0, 100.0, 200.0, 300.0, 0.9, "bottle") // longer side 200 -> 20 px
        c.onTip(0, tip(219.0, 200.0))
        c.onTip(0, tip(221.0, 200.0))
        assertEquals(1 to 1, c.onBox(0, box))
    }
}
