package org.isabet.core.tip

import org.isabet.core.Box
import org.isabet.core.Point
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** The tip safety filter on synthetic tip streams (capture times in ns). */
class TipFilterTest {
    // A bottle 200 px tall, its tip at the top: one bottle side = 200 px.
    private val bottle = Box(400.0, 600.0, 460.0, 800.0, 0.9, "bottle")
    private fun tip(x: Double = 430.0, y: Double = 610.0) = Tip(Box(x - 5, y - 5, x + 5, y + 5, 0.5, "tip"))
    private fun ns(ms: Double) = (ms * 1e6).toLong()

    /** Feeds a tip every 1000 / fps ms; returns the time (ms) of the first one let through. */
    private fun firstAccepted(f: TipFilter, fps: Int, from: Double = 0.0, make: (Int) -> Tip? = { tip() }): Double? {
        val dt = 1000.0 / fps
        for (i in 0 until fps) {
            val t = from + i * dt
            if (f.offer(ns(t), make(i), bottle) != null) return t - from
        }
        return null
    }

    @ParameterizedTest
    @ValueSource(ints = [30, 60, 120])
    fun `a steady tip goes through after the window, at any frame rate`(fps: Int) {
        val delay = firstAccepted(TipFilter(), fps)
        println("[tip filter] first tip after %.1f ms at %d fps".format(delay, fps))
        assertNotNull(delay)
        // the window is time, not frames: 100 ms, plus at most one frame interval
        assertTrue(delay!! >= 100.0 && delay < 100.0 + 1000.0 / fps + 0.01, "$delay ms at $fps fps")
    }

    @Test
    fun `once through, a tracked tip has no lag`() {
        val f = TipFilter()
        val t0 = firstAccepted(f, 60)!!
        // the hand moves at 1 bottle side per second: every tip goes through as given
        for (i in 1..30) {
            val dx = i * 200.0 / 60
            val t = tip(430.0 + dx, 610.0)
            val b = Box(bottle.x1 + dx, bottle.y1, bottle.x2 + dx, bottle.y2, 0.9, "bottle")
            assertEquals(t, f.offer(ns(t0 + i * 1000.0 / 60), t, b), "frame $i")
        }
    }

    @Test
    fun `a single wrong tip is never shown and the run starts again`() {
        val f = TipFilter()
        val t0 = firstAccepted(f, 60)!! + 1000.0 / 60
        // one frame with the tip at the other end of the bottle: a jump
        assertNull(f.offer(ns(t0), tip(430.0, 790.0), bottle))
        assertEquals("jump", f.lastReason)
        // back to the true tip: again a jump, then settling for the window
        val again = firstAccepted(f, 60, from = t0 + 1000.0 / 60)
        assertTrue(again!! >= 100.0, "$again")
    }

    @Test
    fun `flickering wrong tips never get through`() {
        val f = TipFilter()
        // the detector alternates between two places 0.9 sides apart
        val shown = (0 until 120).count { i ->
            val t = if (i % 2 == 0) tip(430.0, 610.0) else tip(430.0, 790.0)
            f.offer(ns(i * 1000.0 / 60), t, bottle) != null
        }
        assertEquals(0, shown)
    }

    @Test
    fun `small jitter is not a jump`() {
        val f = TipFilter()
        val delay = firstAccepted(f, 60) { i -> tip(430.0 + (if (i % 2 == 0) 6.0 else -6.0), 610.0) } // 0.06 sides
        assertNotNull(delay)
    }

    @Test
    fun `a tip outside its bottle box is refused`() {
        val f = TipFilter()
        assertNull(firstAccepted(f, 60) { tip(430.0, 560.0) }) // 0.2 sides above the box
        assertEquals("outside bottle", f.lastReason)
        assertNotNull(firstAccepted(TipFilter(), 60) { tip(430.0, 590.0) }) // within the 0.1 margin
    }

    @Test
    fun `one missed frame keeps the run, a longer gap starts it again`() {
        val f = TipFilter()
        val t0 = firstAccepted(f, 30)!!
        assertNull(f.offer(ns(t0 + 33.3), null, bottle)) // no tip: nothing shown
        assertNotNull(f.offer(ns(t0 + 66.7), tip(), bottle)) // one 30 fps frame missed: still through
        assertNull(f.offer(ns(t0 + 66.7 + 80), tip(), bottle)) // 80 ms gap: settling again
        assertEquals("settling", f.lastReason)
    }

    @Test
    fun `at least 3 tips must cover the window`() {
        // 30 fps with one frame missed: 3 tips span 100 ms and go through
        val f = TipFilter()
        assertNull(f.offer(ns(0.0), tip(), bottle))
        assertNull(f.offer(ns(66.7), tip(), bottle)) // 33.3 missed
        assertNotNull(f.offer(ns(100.0), tip(), bottle))
        // with a longer gap allowed, 2 tips can span the window: too few
        val g = TipFilter(TipFilterSettings(maxGapMs = 120))
        assertNull(g.offer(ns(0.0), tip(), bottle))
        assertNull(g.offer(ns(110.0), tip(), bottle))
        assertEquals("too few", g.lastReason)
        assertNotNull(g.offer(ns(140.0), tip(), bottle))
    }

    @Test
    fun `the acquire delay is from the tip appearing to the first tip let through`() {
        val f = TipFilter()
        val a = AcquireDelay(f.s.maxGapMs)
        val delays = ArrayList<Double>()
        val dt = 1000.0 / 30
        fun feed(t: Double, tp: Tip?) {
            val out = f.offer(ns(t), tp, bottle)
            a.offer(ns(t), tp != null, out != null)?.let(delays::add)
        }
        for (i in 0 until 5) feed(i * dt, null) // nothing yet
        for (i in 5 until 30) feed(i * dt, tip()) // appears at 166.7
        for (i in 30 until 40) feed(i * dt, null) // gone for 333 ms
        for (i in 40 until 60) feed(i * dt, tip()) // appears again
        assertEquals(2, delays.size, "$delays")
        delays.forEach { assertEquals(100.0, it, 0.01) } // 3 frame steps at 30 fps
    }

    @Test
    fun `no bottle box, no tip`() {
        val f = TipFilter()
        val t0 = firstAccepted(f, 60)!!
        assertNull(f.offer(ns(t0 + 16.7), tip(), null))
    }

    @Test
    fun `the eye gate needs a face, a scale and a tip near an eye`() {
        val eyes = listOf(Point(300.0, 400.0), Point(500.0, 400.0))
        val mm = 0.25 // mm per px: 60 mm = 240 px
        assertTrue(EyeGate.allows(Point(500.0, 200.0), eyes, mm, 60.0)) // 200 px = 50 mm above the left eye
        assertFalse(EyeGate.allows(Point(500.0, 100.0), eyes, mm, 60.0)) // 75 mm
        assertFalse(EyeGate.allows(Point(500.0, 300.0), emptyList(), mm, 60.0)) // no face
        assertFalse(EyeGate.allows(Point(500.0, 300.0), eyes, null, 60.0)) // no scale
    }
}
