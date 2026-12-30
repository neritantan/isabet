package org.isabet.core

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The face is lost while aiming (head tilted far back, ANDROID.md section 10)
 * while the tip is still seen: no aiming advice from an old eye position, then
 * "face not visible" after rules' face_lost tolerance, and aiming again once the
 * face is back.
 */
class FaceLostTest {
    private val rules = SharedFiles.rules()
    private val toleranceMs = rules.obj("face_lost").num("tolerance_ms").toLong()

    @Test
    fun `no aiming advice without this frame's face`() {
        val aside = Sb.tipAbove(asideMm = 20.0) // clearly not over the eye
        val b = Sb.Builder().calibrate().waitForBottle().aim(1000, aside)
        val lostAt = b.t
        b.add(2000, { mapOf("face" to JsonPrimitive(false)) }, mapOf("tip" to aside))
        val backAt = b.t
        b.add(1000, { Sb.face() }, mapOf("tip" to aside))
        val sc = Sb.build("face_lost_aiming", emptyMap(), b)

        val merged = mergeOverrides(rules, sc.getValue("rules_overrides").jsonObject)
        val machine = GuidanceMachine(GuidanceRules.from(merged), false, false, true)
        val steps = sc.getValue("frames").jsonArray.map { it.jsonObject }.map { f ->
            machine.step(ScenarioRunner.measuresFrom(f), ScenarioRunner.tipFrom(f), null, emptyList())
        }
        fun at(t: Long) = steps.first { it.tMs == t }

        assertTrue("TIP_NOT_OVER_EYE" in at(lostAt - Sb.DT).conditions, "aiming advice before the loss (not vacuous)")
        for (s in steps.filter { it.tMs in lostAt until backAt }) {
            assertTrue(s.conditions.none { it.startsWith("TIP_") }, "t=${s.tMs}: ${s.conditions} without a face")
            if (s.tMs - lostAt < toleranceMs) {
                assertEquals(GuidanceState.AIMING, s.state, "t=${s.tMs}: still aiming within the tolerance, silently")
                assertTrue(s.conditions.isEmpty(), "t=${s.tMs}: ${s.conditions}")
            } else {
                assertTrue("FACE_NOT_VISIBLE" in s.conditions, "t=${s.tMs}: ${s.conditions} after the tolerance")
            }
        }
        val back = steps.filter { it.tMs >= backAt + Sb.DT }
        assertTrue(back.any { it.state == GuidanceState.AIMING && "TIP_NOT_OVER_EYE" in it.conditions }, "aims again with the face back")
    }

    // ---- a DROP in the SETUP that AIMING fell back to (as Python test_guidance_state) ----

    private class Run(rules: JsonObject) {
        val machine = GuidanceMachine(GuidanceRules.from(mergeOverrides(rules, Sb.FAST)))
        private var t = 0L

        fun hold(ms: Long, tip: Boolean = false, event: String? = null, make: () -> Map<String, JsonElement>) = apply {
            for (frame in Sb.Builder().add(ms, make, mapOf("tip" to if (tip) Sb.tipAbove() else null)).frames) {
                val f = JsonObject(frame)
                val events = listOfNotNull(event?.let { Event(it, t) })
                machine.step(ScenarioRunner.measuresFrom(f).copy(tMs = t), ScenarioRunner.tipFrom(f), null, events)
                t += Sb.DT
            }
        }

        fun backInSetup(tip: Boolean = true) = apply {
            hold(1200) { Sb.face(Sb.STRAIGHT) }.hold(Sb.DT, tip = true) { Sb.face() }.hold(1000, tip) { Sb.face() }.hold(1100) { NO_FACE }
            assertEquals(GuidanceState.SETUP, machine.state)
        }
    }

    @Test
    fun `a DROP counts back in SETUP, also without a face, a SQUEEZE does not`() {
        val run = Run(rules).backInSetup()
        run.hold(Sb.DT, event = "SQUEEZE") { NO_FACE }
        assertEquals(GuidanceState.SETUP, run.machine.state)
        run.hold(Sb.DT, event = "DROP") { NO_FACE }
        assertEquals(GuidanceState.DROP, run.machine.state)
        assertEquals("left" to 1, run.machine.result().let { it.eye to it.dropCount })
    }

    @Test
    fun `without a tip in AIMING the eye is unknown, whatever the DROP's frame shows`() {
        val run = Run(rules).backInSetup(tip = false).hold(Sb.DT, tip = true, event = "DROP") { Sb.face() }
        assertEquals(GuidanceState.DROP, run.machine.state)
        assertEquals("unknown", run.machine.result().eye)
    }

    @Test
    fun `the open-eye EAR is from the end of AIMING, after aiming again as always`() {
        val shut = { Sb.face(ear = 0.1) }
        val late = Run(rules).backInSetup().hold(1000, make = shut).hold(Sb.DT, event = "DROP", make = shut)
        assertEquals(Sb.OPEN_EAR, late.machine.earBaseline!!.earL)
        val again = Run(rules).backInSetup().hold(1000, make = shut).hold(Sb.DT, tip = true, make = shut)
        assertEquals(GuidanceState.AIMING, again.machine.state)
        again.hold(Sb.DT, tip = true, event = "DROP", make = shut)
        assertEquals(0.1, again.machine.earBaseline!!.earL)
    }

    private companion object {
        val NO_FACE = mapOf<String, JsonElement>("face" to JsonPrimitive(false))
    }
}
