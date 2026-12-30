package org.isabet.core.drop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class FinderLoadTest {
    private val load = FinderLoad()

    @Test
    fun `a frame's time is all work until the next frame`() {
        assertEquals("frames=0 p95_ms=- skipped_tips=0", load.line())
        load.add(5_000_000) // before the first strip: no frame to add it to
        for (i in 1..100) {
            load.frame()
            load.add(1_000_000)
            if (i > 94) load.add(9_050_000) // six frames of 10.05 ms
        }
        load.skippedTip()
        assertEquals("frames=100 p95_ms=10.1 skipped_tips=1", load.line())
    }

    @Test
    fun `it starts again with a session and holds very long frames`() {
        load.frame()
        load.add(3_000_000_000)
        assertEquals("frames=1 p95_ms=200.0 skipped_tips=0", load.line())
        load.reset()
        assertEquals("frames=0 p95_ms=- skipped_tips=0", load.line())
    }
}
