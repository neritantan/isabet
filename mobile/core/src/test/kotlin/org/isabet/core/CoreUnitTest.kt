package org.isabet.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Pieces the scenarios rely on, checked on their own (Sadik's notes for the port). */
class CoreUnitTest {
    @Test
    fun `p90 interpolates linearly like numpy`() {
        assertNull(p90OrNull(emptyList()))
        assertEquals(0.4, p90OrNull(listOf(0.4)))
        // numpy.percentile([1, 2, 3, 4], 90) == 3.7
        assertEquals(3.7, p90OrNull(listOf(4.0, 1.0, 3.0, 2.0))!!, 1e-12)
        // 11 values 0..10: exactly the 10th order statistic, 9
        assertEquals(9.0, p90OrNull((0..10).map { it.toDouble() })!!, 1e-12)
    }

    @Test
    fun `rounding is Python's round half to even`() {
        assertEquals(2.0, pyRound(2.5))
        assertEquals(4.0, pyRound(3.5))
        assertEquals(0.2, pyRound(0.25, 1)) // 0.25 is exact: tie, to even
        assertEquals(0.3, pyRound(0.35, 1)) // 0.35 is a little below: down
    }

    @Test
    fun `tip too close is the 2D distance wherever the tip is`() {
        assertTrue(Aim.tooClose(0.0, -5.0, 10.0)) // just below the eye centre
        assertFalse(Aim.tooClose(90.0, -60.0, 10.0)) // far aside and below (live trial)
        assertTrue(Aim.notOverEye(90.0, -60.0, 5.0, 10.0))
        assertFalse(Aim.notOverEye(0.0, -5.0, 5.0, 10.0)) // too close instead
        assertTrue(Aim.notOverEye(0.0, -12.0, 5.0, 10.0)) // below, not too close
        assertFalse(Aim.notOverEye(4.0, 30.0, 5.0, 10.0)) // over the eye
    }

    @Test
    fun `focal length follows the long edge`() {
        // 1360.7 measured on 1920 x 1080: 453.6 for the 480 x 640 analysis frame.
        assertEquals(1360.7 * 640 / 1920, Scale.focalForFrame(1360.7, 1920.0, 480, 640)!!, 1e-9)
        assertEquals(1360.7, Scale.focalForFrame(1360.7, 1920.0, 1080, 1920)!!, 1e-9)
        assertNull(Scale.focalForFrame(null, 1920.0, 480, 640))
    }

    @Test
    fun `squeeze threshold is capped`() {
        val m = GuidanceMachine(GuidanceRules.from(SharedFiles.rules()))
        assertEquals(0.5, m.squeezeThreshold('l')) // no baseline: squint_score_min
    }
}
