package org.isabet.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.io.File

/**
 * Safety rule (AGENTS.md rule 10), a port of app/tests/test_safety.py: when the
 * result is uncertain, the "put in one more drop" alert must never be produced.
 * Never deleted or loosened.
 *
 * In the first version no such alert exists at all (rules.json
 * safety.redrop_prompt_enabled = false), and the only alerts that ask the person
 * to put in any drop are the second-drug ones, which may come only after a "yes".
 */
class SafetyTest {
    private val rules = SharedFiles.rules()
    private val alerts = SharedFiles.alerts()
    private val secondDrug = alerts.filter { it.str("phase") == "second_drug" }.map { it.str("id") }.toSet()

    @Test
    fun `redrop prompt is disabled`() {
        assertFalse(rules.obj("safety").getValue("redrop_prompt_enabled").jsonPrimitive.boolean)
    }

    @Test
    fun `no alert asks for one more drop`() {
        for (a in alerts) {
            for ((lang, text) in a.obj("text")) {
                val s = text.jsonPrimitive.content
                assertFalse(REDROP.containsMatchIn(s), "${a.str("id")} ($lang): $s")
            }
            assertFalse(Regex("REDROP|AGAIN|RETRY|MORE_DROP").containsMatchIn(a.str("id")))
        }
    }

    @Test
    fun `only second-drug alerts ask for a drop`() {
        val asking = alerts.filter { a -> a.obj("text").values.any { ASKS_FOR_A_DROP.containsMatchIn(it.jsonPrimitive.content) } }
            .map { it.str("id") }.toSet()
        assertTrue(secondDrug.containsAll(asking), asking.toString())
        assertTrue(secondDrug.isNotEmpty()) // the guard below would be empty otherwise
    }

    private fun assertSafe(sc: JsonObject, actual: JsonObject) {
        val decision = actual.obj("result").obj("entered_eye").str("decision")
        if (decision != "yes") {
            val got = ids(actual)
            assertTrue(got.none { it in secondDrug }, "${sc.str("name")}: $decision then $got")
            assertFalse("SECOND_DRUG_WAIT" in actual.getValue("states").jsonArray.map { it.jsonObject.str("state") })
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("files")
    fun `no drop prompt after an uncertain result in any scenario`(file: File) {
        val sc = Fixtures.load(file)
        assertSafe(sc, ScenarioRunner.run(sc))
        // Also with the second drug switched on, whatever the file says.
        val on = JsonObject(sc + ("second_drug_enabled" to JsonPrimitive(true)))
        assertSafe(on, ScenarioRunner.run(on))
    }

    @ParameterizedTest(name = "p={0} p_drop={1}")
    @MethodSource("belowTheYesLine")
    fun `edge cases below the yes line`(p: Double?, pDrop: Double?) {
        // Every event p and window p_drop below p_yes_min, second drug on: never a
        // drop prompt, and the session never waits for a second drug.
        val b = Sb.happy(Sb.Builder(), p = p, tailMs = 3000)
        if (pDrop != null) {
            val start = b.frames.first { "events" in it }.getValue("i").jsonPrimitive.content.toInt()
            for (f in b.frames.subList(start, minOf(start + 4, b.frames.size))) f["p_drop"] = JsonPrimitive(pDrop)
        }
        val sc = Sb.build("edge", Sb.SECOND_DRUG_ON, b)
        val actual = ScenarioRunner.run(sc)
        assertNotEquals("yes", actual.obj("result").obj("entered_eye").str("decision"))
        assertSafe(sc, actual)
    }

    @Test
    fun `the guard is not vacuous`() {
        // At p_yes_min the second-drug alerts do come: the check above would see
        // them if they followed an uncertain result.
        val sc = Sb.build("edge", Sb.SECOND_DRUG_ON, Sb.happy(Sb.Builder(), p = P_YES, tailMs = 3000))
        assertTrue(ids(ScenarioRunner.run(sc)).containsAll(secondDrug))
    }

    // ---- unverified calibration: never lead the person to tilt further ----
    //
    // A baseline accepted on calibration.timeout_s was not checked as a straight
    // look and may already hold a tilt; TILT_HEAD_BACK on it could push the head
    // too far back.

    @ParameterizedTest(name = "{0}")
    @MethodSource("files")
    fun `no tilt back on an unverified baseline in any scenario`(file: File) {
        val sc = Fixtures.load(file)
        val actual = ScenarioRunner.run(sc)
        if (!actual.obj("result").getValue("calibration_verified").jsonPrimitive.boolean) {
            assertFalse("TILT_HEAD_BACK" in ids(actual), sc.str("name"))
        }
    }

    /** Tilted 30 deg until the timeout accepts that baseline, then the head at pitchOffset from it. */
    private fun timedOutThen(pitchOffset: Double): JsonObject {
        val tilted = Sb.STRAIGHT + 30
        val b = Sb.Builder().add(6000, { Sb.face(pitch = tilted) })
        b.add(3000, { Sb.face(pitch = tilted + pitchOffset) })
        return ScenarioRunner.run(Sb.build("edge", emptyMap(), b))
    }

    @ParameterizedTest(name = "offset={0}")
    @MethodSource("offsets")
    fun `no tilt back on an unverified baseline at any pitch`(offset: Double) {
        val actual = timedOutThen(offset)
        assertFalse(actual.obj("result").getValue("calibration_verified").jsonPrimitive.boolean)
        assertFalse("TILT_HEAD_BACK" in ids(actual))
    }

    @Test
    fun `other setup alerts still play on an unverified baseline`() {
        assertTrue("HEAD_TILTED_TOO_FAR" in ids(timedOutThen(Sb.PITCH_MAX + 5)))
    }

    @Test
    fun `tilt back plays on a verified baseline`() {
        // Not vacuous: the same low pitch after a checked calibration does raise it.
        val b = Sb.Builder().calibrate().add(3000, { Sb.face(pitch = Sb.STRAIGHT) })
        val actual = ScenarioRunner.run(Sb.build("edge", emptyMap(), b))
        assertEquals(true, actual.obj("result").getValue("calibration_verified").jsonPrimitive.boolean)
        assertTrue("TILT_HEAD_BACK" in ids(actual))
    }

    companion object {
        // Wording that would ask for another drop of the same medicine.
        val REDROP = Regex(
            "damla daha|tekrar damlat|yeniden damlat|bir daha damlat|bir damla" +
                "|one more drop|another drop|drop again|more drops|repeat the drop",
            RegexOption.IGNORE_CASE,
        )

        // Wording that asks for any drop at all.
        val ASKS_FOR_A_DROP = Regex("damlat|\\bdrop\\b|put in", RegexOption.IGNORE_CASE)

        private val DROP = SharedFiles.rules().obj("drop")
        val P_YES = DROP.num("p_yes_min")
        val P_NO = DROP.num("p_no_max")

        @JvmStatic
        fun files() = Fixtures.namedScenarioFiles()

        @JvmStatic
        fun belowTheYesLine(): List<Array<Double?>> {
            val ps = listOf(null, 0.0, P_NO, (P_NO + P_YES) / 2, P_YES - 1e-6)
            val pDrops = listOf(null, 0.0, P_YES - 1e-6)
            return ps.flatMap { p -> pDrops.map { pd -> arrayOf(p, pd) } }
        }

        @JvmStatic
        fun offsets() = listOf(-40.0, -20.0, 0.0, Sb.PITCH_MIN - 1, Sb.PITCH_MIN, Sb.PITCH_MAX + 5)

        fun ids(actual: JsonObject) = actual.getValue("alerts").jsonArray.map { it.jsonObject.str("id") }
    }
}

internal fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content
