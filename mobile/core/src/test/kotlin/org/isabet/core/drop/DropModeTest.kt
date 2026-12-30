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
    fun `automatic DROPs come from the trace finder, a trial uses the one asked for`() {
        assertEquals(true, DropMode.traceRuns(trial = false, automatic = true, asked = null))
        assertEquals(false, DropMode.traceRuns(trial = false, automatic = false, asked = "trace"))
        for (automatic in listOf(false, true)) {
            assertEquals(false, DropMode.traceRuns(trial = true, automatic, asked = null))
            assertEquals(true, DropMode.traceRuns(trial = true, automatic, asked = "trace"))
        }
    }
}
