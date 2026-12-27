package org.isabet.core.drop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DropModeTest {
    @Test
    fun `the finder runs in trial mode or with automatic detection, else not`() {
        assertEquals(false, DropMode.finderRuns(trial = false, automatic = false))
        assertEquals(true, DropMode.finderRuns(trial = true, automatic = false))
        assertEquals(true, DropMode.finderRuns(trial = false, automatic = true))
        assertEquals(true, DropMode.finderRuns(trial = true, automatic = true))
    }
}
