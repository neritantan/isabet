package org.isabet.core.drop

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.isabet.core.Event
import org.isabet.core.GuidanceMachine
import org.isabet.core.GuidanceRules
import org.isabet.core.GuidanceState
import org.isabet.core.Sb
import org.isabet.core.ScenarioRunner
import org.isabet.core.SharedFiles
import org.isabet.core.mergeOverrides
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * From a report to the state machine as the app does it: [DropGate] with the
 * state after every frame, the drops it let through as events of the next frame
 * with that frame's time, the real machine. The camera's clock is ahead of the
 * session's by [T0].
 */
class DropToSessionTest {
    private val machine = GuidanceMachine(GuidanceRules.from(mergeOverrides(SharedFiles.rules(), Sb.FAST)))
    private val gate = DropGate(1000)
    private var drops = 0 // not sent yet, as the app's GuidanceRun
    private var t = 0L

    private fun frames(ms: Long, face: Boolean = true, tip: Boolean = true) = repeat((ms / Sb.DT).toInt()) {
        val b = Sb.Builder()
        val make = { if (face) Sb.face(if (machine.state == GuidanceState.CALIBRATION) Sb.STRAIGHT else Sb.POSTURE) else NO_FACE }
        b.add(Sb.DT, make, if (tip) mapOf("tip" to Sb.tipAbove()) else emptyMap())
        val f = b.frames.single()
        val m = ScenarioRunner.measuresFrom(JsonObject(f)).copy(tMs = t)
        machine.step(m, ScenarioRunner.tipFrom(JsonObject(f)), null, List(drops) { Event("DROP", t) })
        drops = 0
        gate.state(T0 + t, machine.state)
        t += Sb.DT
    }

    /** A drop let go [ago] ms before now is reported now. */
    private fun camera(ago: Long) {
        if (gate.automatic(T0 + t - ago, T0 + t) != null) drops++
    }

    private fun button() {
        if (gate.button(T0 + t) != null) drops++
    }

    private fun aim() {
        frames(3000)
        assertEquals(GuidanceState.AIMING, machine.state)
    }

    @Test
    fun `a report 0,7 s after the drop starts the drop step, the machine's clock goes on`() {
        aim()
        camera(700)
        frames(100) // step() refuses a time that goes back
        assertEquals(GuidanceState.DROP, machine.state)
        frames(400)
        assertEquals(GuidanceState.EYE_CLOSED, machine.state)
        assertEquals(1, machine.result().dropCount)
    }

    @Test
    fun `the bottle is taken away after the drop`() {
        aim()
        frames(700, tip = false)
        camera(700)
        frames(100, tip = false)
        assertEquals(GuidanceState.DROP, machine.state)
        assertEquals("left", machine.result().eye)
    }

    /** AIMING, then no face for longer than rules face_lost.tolerance_ms. */
    private fun backInSetup() {
        aim()
        frames(1100, face = false)
        assertEquals(GuidanceState.SETUP, machine.state)
    }

    @Test
    fun `a drop let go in AIMING and reported back in SETUP counts at once, also without a face`() {
        backInSetup()
        camera(700)
        frames(100, face = false)
        assertEquals(GuidanceState.DROP, machine.state)
        frames(400, face = false)
        assertEquals(GuidanceState.EYE_CLOSED, machine.state)
        assertEquals("left" to 1, machine.result().let { it.eye to it.dropCount })
    }

    @Test
    fun `a button press back in SETUP counts too`() {
        backInSetup()
        button()
        frames(100, face = false)
        assertEquals(GuidanceState.DROP, machine.state)
        assertEquals("left" to 1, machine.result().let { it.eye to it.dropCount })
    }

    @Test
    fun `in the first SETUP neither the button nor the camera counts`() {
        for (report in listOf<DropToSessionTest.() -> Unit>({ button() }, { camera(200) })) {
            val s = DropToSessionTest()
            s.frames(2000, tip = false)
            assertEquals(GuidanceState.SETUP, s.machine.state)
            s.report()
            s.frames(300, tip = false)
            assertEquals(GuidanceState.SETUP, s.machine.state)
            s.frames(300)
            assertEquals(GuidanceState.AIMING, s.machine.state)
            assertEquals(0, s.machine.result().dropCount)
        }
    }

    @Test
    fun `a press in the first SETUP does not hide a drop let go in AIMING soon after`() {
        frames(2000, tip = false)
        assertEquals(GuidanceState.SETUP, machine.state)
        button()
        frames(700)
        assertEquals(GuidanceState.AIMING, machine.state)
        assertEquals(0, machine.result().dropCount)
        camera(300) // let go 400 ms after the press
        frames(100)
        assertEquals(GuidanceState.DROP, machine.state)
        frames(1000)
        assertEquals(1, machine.result().dropCount)
    }

    @Test
    fun `a drop let go outside AIMING does not count, whatever the state at the report`() {
        frames(1500, tip = false)
        assertEquals(GuidanceState.SETUP, machine.state)
        frames(300)
        assertEquals(GuidanceState.AIMING, machine.state)
        camera(700)
        frames(300)
        assertEquals(GuidanceState.AIMING, machine.state)
    }

    @Test
    fun `button and camera on one drop, in either order, count once`() {
        for (order in listOf("button first", "camera first")) {
            val s = DropToSessionTest()
            s.aim()
            if (order == "button first") {
                s.button()
                s.frames(500)
                s.camera(700) // let go 200 ms before the press
            } else {
                s.camera(700)
                s.frames(200)
                s.button()
            }
            s.frames(1000)
            assertEquals(1, s.machine.result().dropCount, order)
        }
    }

    @Test
    fun `button and camera on one drop back in SETUP, in either order, count once`() {
        for (order in listOf("button first", "camera first")) {
            val s = DropToSessionTest()
            s.backInSetup()
            if (order == "button first") s.button() else s.camera(700)
            s.frames(200, face = false)
            if (order == "button first") s.camera(900) else s.button()
            s.frames(1000, face = false)
            assertEquals(1, s.machine.result().dropCount, order)
        }
    }

    private companion object {
        const val T0 = 5_000_000L
        val NO_FACE = mapOf("face" to JsonPrimitive(false))
    }
}
