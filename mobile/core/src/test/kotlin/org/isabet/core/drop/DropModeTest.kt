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

    @Test
    fun `automatic DROPs come from the gone finder, a trial uses the one asked for`() {
        assertEquals(true, DropMode.goneRuns(trial = false, automatic = true, asked = null))
        assertEquals(false, DropMode.goneRuns(trial = false, automatic = false, asked = "gone"))
        for (automatic in listOf(false, true)) {
            assertEquals(false, DropMode.goneRuns(trial = true, automatic, asked = null))
            assertEquals(true, DropMode.goneRuns(trial = true, automatic, asked = "gone"))
            assertEquals(false, DropMode.goneRuns(trial = true, automatic, asked = "track"))
        }
    }

    @Test
    fun `version 3 runs only in a trial that asks for it`() {
        assertEquals(true, DropMode.trackRuns(trial = true, asked = "track"))
        assertEquals(false, DropMode.trackRuns(trial = false, asked = "track"))
        for (asked in listOf(null, "gone")) assertEquals(false, DropMode.trackRuns(trial = true, asked))
    }
}
