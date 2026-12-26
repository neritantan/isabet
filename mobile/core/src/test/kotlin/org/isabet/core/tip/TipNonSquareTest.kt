package org.isabet.core.tip

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.random.Random

/** sise with a non-square input (384 wide x 640 high: the 640 letterbox with its grey side bands cut). */
class TipNonSquareTest {
    private val spec = TipSpec(0.25, 0.25, 0.25, 320, 114, 170, 10.0)

    private fun frame(w: Int, h: Int): RgbaImage {
        val b = java.nio.ByteBuffer.allocateDirect(w * h * 4)
        b.put(ByteArray(w * h * 4).also { Random(5).nextBytes(it) }).rewind()
        return RgbaImage(b, w, h)
    }

    @Test
    fun `a portrait frame fills 384 x 640 with thin side bands`() {
        val lb = Letterbox(720, 1280, inW = 384, inH = 640)
        assertEquals(0.5, lb.scale)
        assertEquals(360, lb.newW)
        assertEquals(640, lb.newH)
        assertEquals(12, lb.left)
        assertEquals(0, lb.top)
        val sq = Letterbox(720, 1280)
        assertEquals(140, sq.left) // the square one: 128 more grey columns on each side
    }

    @Test
    fun `its pixels are the square letterbox's, 128 columns to the left`() {
        val img = frame(720, 1280)
        val lb = Letterbox(720, 1280, 384, 640)
        val sq = Letterbox(720, 1280)
        val a = FloatArray(3 * 384 * 640)
        val b = FloatArray(3 * 640 * 640)
        lb.fill(img, a, 114)
        sq.fill(img, b, 114)
        val grey = 114 / 255f
        for (c in 0 until 3) for (y in 0 until 640) for (x in 0 until 384) {
            val v = a[c * 384 * 640 + y * 384 + x]
            val want = b[c * 640 * 640 + y * 640 + x + 128]
            assertEquals(want.toRawBits(), v.toRawBits(), "c=$c y=$y x=$x")
            if (x < 12 || x >= 372) assertEquals(grey, v)
        }
    }

    @Test
    fun `boxes map back to the same frame pixels`() {
        val lb = Letterbox(720, 1280, 384, 640)
        val sq = Letterbox(720, 1280)
        val d = Det(100.0, 200.0, 160.0, 330.0, 0.9, 0)
        val shifted = Det(d.x1 + 128, d.y1, d.x2 + 128, d.y2, d.score, 0)
        assertEquals(sq.toFrame(shifted), lb.toFrame(d))
    }

    @Test
    fun `the chain reads a 5040-candidate raw output (640 x 384 heads)`() {
        val n = 80 * 48 + 40 * 24 + 20 * 12
        assertEquals(5040, n)
        var seen = 0
        val sise = ModelRun { input ->
            seen = input.size
            FloatArray(5 * n).also { o ->
                val i = 4321 // one bottle at (cx 192, cy 320), 60 x 130, score 0.8
                o[i] = 192f; o[n + i] = 320f; o[2 * n + i] = 60f; o[3 * n + i] = 130f; o[4 * n + i] = 0.8f
            }
        }
        val chain = TipChain(spec, sise, null, siseW = 384, siseH = 640)
        val box = chain.bottle(frame(720, 1280))
        assertNotNull(box)
        box!!
        assertEquals(3 * 384 * 640, seen)
        // (192 - 12) / 0.5 = 360, 320 / 0.5 = 640; 60 x 130 -> 120 x 260
        assertEquals(300.0, box.x1, 1e-9)
        assertEquals(420.0, box.x2, 1e-9)
        assertEquals(510.0, box.y1, 1e-9)
        assertEquals(770.0, box.y2, 1e-9)
        assertTrue(box.score > 0.79)
    }
}
