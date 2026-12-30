package org.isabet.core.ui

import org.isabet.core.Box
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VisionStateTest {
    private val ms = 1_000_000L
    private val state = VisionState(step = 2)
    private val seen = VisionState.Seen()
    private fun at(tMs: Long): VisionState.Seen = seen.also { state.read(tMs * ms, it) }

    private fun tip(tMs: Long, x: Double, y: Double) =
        state.tips(Box(x - 2, y - 2, x + 2, y + 2, 0.88, "tip"), Box(x - 20, y - 100, x + 20, y, 0.94, "bottle"), tMs * ms, 360, 640)

    @Test
    fun `places are shares of the picture and the tip has camera pixels`() {
        tip(100, 90.0, 320.0)
        val s = at(150)
        assertTrue(s.tip && s.bottle)
        assertEquals(listOf(88f / 360, 318f / 640, 92f / 360, 322f / 640), s.tipBox.take(4))
        assertEquals(180 to 640, s.tipPxX to s.tipPxY)
        assertEquals(0.88f, s.tipBox[4])
        assertEquals(0.94f, s.bottleBox[4])
    }

    @Test
    fun `nothing older than 300 ms is given out`() {
        tip(100, 90.0, 320.0)
        state.face(FloatArray(956) { 0.5f }, 0.9f, 0.8f, 17.6, 100 * ms)
        at(400).let { assertTrue(it.tip && it.bottle && it.face); assertEquals(478, it.n); assertEquals(18, it.toEyeMm) }
        at(401).let { assertFalse(it.tip || it.bottle || it.face); assertEquals(0, it.n); assertEquals(-1, it.toEyeMm) }
        // results without a tip or bottle do not keep the old ones alive
        state.tips(null, null, 390 * ms, 360, 640)
        state.face(null, Float.NaN, Float.NaN, null, 390 * ms)
        at(401).let { assertFalse(it.tip || it.bottle || it.face) }
    }

    @Test
    fun `a drop is shown for 2 s where the tip was when it was let go`() {
        for (t in 0L..1000L step 40) tip(t, 100.0 + t / 10.0, 300.0)
        state.drop(500 * ms, 1100 * ms)
        val s = at(1200)
        assertTrue(s.dropFound && s.dropShown && s.dropPlaced)
        assertEquals(600, s.dropMs)
        assertEquals(150.0f / 360, s.dropX, 2.5f / 360)
        assertTrue(at(3100).dropShown)
        at(3101).let { assertFalse(it.dropShown); assertTrue(it.dropFound) }
        state.newSession()
        assertFalse(at(3102).dropFound)
    }

    @Test
    fun `without a tip near the release the drop has no place`() {
        tip(0, 100.0, 300.0)
        state.drop(700 * ms, 1300 * ms)
        assertTrue(at(1300).dropShown)
        assertFalse(at(1300).dropPlaced)
    }

    @Test
    fun `frames per second from the camera's clock`() {
        for (i in 0..70) state.frame(i * 1_000_000_000L / 60)
        assertEquals(60, at(1200).fps)
        for (i in 1..80) state.frame(1_166_666_666L + i * 1_000_000_000L / 30)
        assertTrue(at(3800).fps in 29..31, "${seen.fps}")
    }
}

class FaceLinesTest {
    @Test
    fun `outline, eyebrows and lips are lines between points of the mesh`() {
        val l = VisionState.FACE_LINES
        assertEquals(2 * (36 + 16 + 40), l.size)
        assertTrue(l.all { it in 0 until 468 })
        assertEquals(l.size / 2, l.toList().chunked(2).map { it.toSet() }.toSet().size, "no line twice")
    }
}

class AppearTest {
    @Test
    fun `it plays once, also when the thing goes and comes back`() {
        val a = Appear(500)
        assertEquals(0f, a.at(1_000_000_000, false))
        assertEquals(0f, a.at(2_000_000_000, true))
        assertTrue(a.at(2_250_000_000, true) in 0.5f..0.99f)
        assertEquals(1f, a.at(2_500_000_000, true))
        assertEquals(1f, a.at(3_000_000_000, false))
        assertEquals(1f, a.at(4_000_000_000, true))
        a.reset()
        assertEquals(0f, a.at(5_000_000_000, true))
    }
}

class CharLineTest {
    @Test
    fun `it writes what a string would`() {
        val l = CharLine(24)
        assertEquals("tip 412, 655", l.clear().add("tip ").add(412).add(", ").add(655).toString())
        for (v in listOf(0, 7, 10, 99, 100, 12_345, -40, Int.MAX_VALUE, Int.MIN_VALUE)) assertEquals("$v", l.clear().add(v).toString())
        assertEquals("93%", l.clear().percent(0.934f).toString())
        assertEquals("100%", l.clear().percent(1.2f).toString())
        assertEquals("", l.clear().percent(Float.NaN).toString())
        assertEquals("a".repeat(24), l.clear().add("a".repeat(30)).toString())
    }
}
