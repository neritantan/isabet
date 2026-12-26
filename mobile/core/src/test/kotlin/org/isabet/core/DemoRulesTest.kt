package org.isabet.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** shared/rules/demo.json over rules.json, as the app loads it (MainActivity.RULES_OVERRIDE). */
class DemoRulesTest {
    @Test
    fun `the demo changes only the close-eye timer and the aim tolerance`() {
        val base = GuidanceRules.from(SharedFiles.rules())
        val demo = GuidanceRules.from(SharedFiles.rules("demo"))
        assertEquals(5.0, base.tipOverEyeToleranceMm) // rules.json stays at 5
        assertEquals(8.0, demo.tipOverEyeToleranceMm)
        assertEquals(10_000.0, demo.closeEyeMs)
        assertEquals(base.copy(tipOverEyeToleranceMm = 8.0, closeEyeMs = 10_000.0), demo)
    }
}
