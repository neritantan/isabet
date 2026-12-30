package org.isabet.core

import kotlinx.serialization.json.jsonPrimitive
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

    @Test
    fun `the demo speaks English in the modern app and the classic one keeps Turkish`() {
        fun language(r: kotlinx.serialization.json.JsonObject) = r.getValue("language").jsonPrimitive.content
        assertEquals("en", language(SharedFiles.rules("demo")))
        assertEquals("tr", language(SharedFiles.rulesInOwnLanguage("demo")))
        assertEquals(GuidanceRules.from(SharedFiles.rules("demo")), GuidanceRules.from(SharedFiles.rulesInOwnLanguage("demo")))
    }
}
