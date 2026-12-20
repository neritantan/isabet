package org.isabet.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.io.File
import javax.sound.sampled.AudioSystem
import kotlin.math.roundToLong

/** The fake-marker port on synthetic images (no camera frames in the repo). */
class FakeMarkerTest {
    private val w = 480
    private val h = 640
    private val green = MarkerSettings.preset("green")
    private val lime = rgb(150, 220, 60) // OpenCV HSV (43, 185, 220): inside the green preset

    private fun rgb(r: Int, g: Int, b: Int) = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    /** 478 face points spread over the box x 150..330, y 200..440. */
    private val face = DoubleArray(2 * Landmarks.NUM) { k -> if (k % 2 == 0) 150.0 + (k / 2 % 10) * 20 else 200.0 + (k / 2 % 13) * 20 }

    private fun image(fill: (Int, Int) -> Int?): IntArray =
        IntArray(w * h) { i -> fill(i % w, i / w) ?: rgb(40, 40, 40) }

    @Test
    fun `the preset is the green json`() {
        assertEquals(28, green.hueMin)
        assertEquals(52, green.hueMax)
        assertEquals(10.0, green.markerLengthMm)
        assertEquals(60.0 * (640.0 / 1920) * (640.0 / 1920), green.forFrame(w, h).minAreaPx, 1e-9)
    }

    @Test
    fun `hsv is OpenCV's`() {
        val fm = FakeMarker(green)
        assertEquals(Triple(60, 255, 255), fm.hsv(rgb(0, 255, 0)))
        assertEquals(Triple(0, 255, 255), fm.hsv(rgb(255, 0, 0)))
        assertEquals(Triple(120, 255, 255), fm.hsv(rgb(0, 0, 255)))
        assertEquals(Triple(43, 185, 220), fm.hsv(lime))
        assertEquals(Triple(0, 0, 0), fm.hsv(rgb(0, 0, 0)))
    }

    @Test
    fun `a band near the face is the tip`() {
        // 6 x 16 px, as the band seen from below at 480 x 640
        val img = image { x, y -> if (x in 240..245 && y in 180..195) lime else null }
        val box = FakeMarker(green.forFrame(w, h)).detect(img, w, h, face, mmPerPx = 0.83)
        assertNotNull(box)
        assertEquals(listOf(240.0, 180.0, 246.0, 196.0), listOf(box!!.x1, box.y1, box.x2, box.y2))
        assertEquals(1.0, box.score)
    }

    @Test
    fun `green far from the face, too big, or ragged is not`() {
        val fm = FakeMarker(green.forFrame(w, h))
        val far = image { x, y -> if (x in 5..10 && y in 600..615) lime else null }
        assertNull(fm.detect(far, w, h, face, 0.83)) // outside the search region
        val big = image { x, y -> if (x in 200..280 && y in 150..190) lime else null }
        assertNull(fm.detect(big, w, h, face, 0.83)) // area far above area_ratio_max
        val leaves = image { x, y -> if (x in 230..260 && y in 170..200 && (x + y) % 3 == 0) lime else null }
        assertNull(fm.detect(leaves, w, h, face, 0.83)) // speckles vanish in the opening
        assertNull(fm.detect(image { _, _ -> null }, w, h, null, 0.83)) // no face, no search
    }

    @Test
    fun `min area rect of a tilted strip`() {
        val xs = IntArray(20) { it }
        val ys = IntArray(20) { it }
        val (a, b) = FakeMarker.minAreaRect(xs, ys)
        assertEquals(19 * kotlin.math.sqrt(2.0), a, 1e-9)
        assertEquals(0.0, b, 1e-9)
    }

    @Test
    fun `wav lengths match the audio files`() {
        val folder = File(Fixtures.shared, "audio/tr")
        val wavs = folder.listFiles { f -> f.extension == "wav" }!!.sorted()
        assert(wavs.size >= 17)
        for (f in wavs) {
            val fmt = AudioSystem.getAudioFileFormat(f)
            val want = (fmt.frameLength * 1000.0 / fmt.format.frameRate).let { pyRound(it) }.roundToLong()
            assertEquals(want, Wav.durationMs(f.readBytes()), f.name)
        }
    }
}
