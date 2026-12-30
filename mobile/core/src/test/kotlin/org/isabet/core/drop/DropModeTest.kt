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
    fun `automatic DROPs come from version 3, whatever is asked for`() {
        for (asked in listOf(null, "gone", "track")) {
            assertEquals(true, DropMode.trackRuns(trial = false, automatic = true, asked))
            assertEquals(false, DropMode.goneRuns(trial = false, asked))
            assertEquals(false, DropMode.trackRuns(trial = false, automatic = false, asked))
        }
    }

    @Test
    fun `a trial uses the one asked for, automatic or not`() {
        for (automatic in listOf(false, true)) for (asked in listOf(null, "gone", "track")) {
            assertEquals(asked == "track", DropMode.trackRuns(trial = true, automatic, asked))
            assertEquals(asked == "gone", DropMode.goneRuns(trial = true, asked))
        }
    }
}
