package org.isabet.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.io.File

/**
 * Every shared/fixtures/scenarios file through the Kotlin port: the states, the
 * alerts (ids and times) and the result must be exactly the golden `expected`
 * that the Python runner wrote (contracts README "Scenarios").
 */
class ScenarioTest {
    @Test
    fun `there are the 14 scenarios`() {
        assertTrue(Fixtures.scenarioFiles.size >= 14, Fixtures.scenarioFiles.toString())
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("files")
    fun `the Kotlin port gives exactly the expected output`(file: File) {
        val sc = Fixtures.load(file)
        val actual = ScenarioRunner.run(sc)
        val expected = sc.getValue("expected")
        assertNull(Fixtures.diff(actual, expected), "${file.name}\nactual   $actual\nexpected $expected")
    }

    @Test
    fun `the scenario builder port writes the generated frames`() {
        // tools/make_scenarios.py happy(): drop_yes_left.json frame for frame.
        val sc = Fixtures.load(File(Fixtures.shared, "fixtures/scenarios/drop_yes_left.json"))
        val built = Sb.build("drop_yes_left", emptyMap(), Sb.happy(Sb.Builder()))
        assertNull(Fixtures.diff(built.getValue("frames"), sc.getValue("frames")))
        assertNull(Fixtures.diff(built.getValue("rules_overrides"), sc.getValue("rules_overrides")))
        assertEquals(sc.getValue("sound_ms"), built.getValue("sound_ms"))
    }

    companion object {
        @JvmStatic
        fun files() = Fixtures.namedScenarioFiles()
    }
}
