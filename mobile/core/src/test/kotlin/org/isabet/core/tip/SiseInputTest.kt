package org.isabet.core.tip

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SiseInputTest {
    @Test
    fun `portrait 9 16 frames take the 640x384 sise`() {
        assertTrue(SiseInput.fits(384, 640, 720, 1280))
        assertTrue(SiseInput.fits(384, 640, 1080, 1920))
    }

    @Test
    fun `other frames need the square sise`() {
        for ((w, h) in listOf(1280 to 720, 480 to 640, 1080 to 1440, 720 to 1600, 1088 to 1920, 0 to 0)) {
            assertFalse(SiseInput.fits(384, 640, w, h), "${w}x$h")
        }
    }

    @Test
    fun `the square sise fits any frame`() {
        for ((w, h) in listOf(720 to 1280, 1280 to 720, 480 to 640)) assertTrue(SiseInput.fits(640, 640, w, h))
    }
}
