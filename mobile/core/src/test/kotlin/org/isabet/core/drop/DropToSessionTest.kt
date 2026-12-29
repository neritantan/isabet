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
 * state after every frame, [DropInbox] before the next, the real machine. The
 * camera's clock is ahead of the session's by [T0].
 */
class DropToSessionTest {
    private val machine = GuidanceMachine(GuidanceRules.from(mergeOverrides(SharedFiles.rules(), Sb.FAST)))
    private val gate = DropGate(1000)
    private val inbox = DropInbox()
    private var t = 0L

    private fun frames(ms: Long, face: Boolean = true, tip: Boolean = true) = repeat((ms / Sb.DT).toInt()) {
        val b = Sb.Builder()
        val make = { if (face) Sb.face(if (machine.state == GuidanceState.CALIBRATION) Sb.STRAIGHT else Sb.POSTURE) else NO_FACE }
        b.add(Sb.DT, make, if (tip) mapOf("tip" to Sb.tipAbove()) else emptyMap())
        val f = b.frames.single()
        val m = ScenarioRunner.measuresFrom(JsonObject(f)).copy(tMs = t)
        machine.step(m, ScenarioRunner.tipFrom(JsonObject(f)), null, inbox.take(t, machine.state))
        gate.state(T0 + t, machine.state)
        t += Sb.DT
    }

    /** A drop let go [ago] ms before now is reported now. */
    private fun camera(ago: Long) {
        if (gate.automatic(T0 + t - ago, T0 + t) != null) inbox.add(fromCamera = true)
    }

    private fun button() {
        if (gate.button(T0 + t) != null) inbox.add(fromCamera = false)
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

    @Test
    fun `the face is lost and AIMING ends before the report - the drop waits until the machine can take it`() {
        aim()
        frames(1100, face = false) // rules face_lost.tolerance_ms
        assertEquals(GuidanceState.SETUP, machine.state)
        camera(700)
        frames(300, face = false)
        assertEquals(GuidanceState.SETUP, machine.state)
        assertEquals(0, machine.result().dropCount)
        frames(200)
        assertEquals(GuidanceState.DROP, machine.state)
        frames(500)
        assertEquals(1, machine.result().dropCount)
    }

    @Test
    fun `a button press in SETUP is still passed over`() {
        aim()
        frames(1100, face = false)
        button()
        frames(300)
        assertEquals(GuidanceState.AIMING, machine.state)
        assertEquals(0, machine.result().dropCount)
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
    fun `events carry the time of the frame they go with`() {
        inbox.add(fromCamera = true)
        inbox.add(fromCamera = false)
        assertEquals(listOf(Event("DROP", 40)), inbox.take(40, GuidanceState.SETUP))
        assertEquals(listOf(Event("DROP", 80)), inbox.take(80, GuidanceState.AIMING))
        assertEquals(emptyList<Event>(), inbox.take(120, GuidanceState.AIMING))
    }

    private companion object {
        const val T0 = 5_000_000L
        val NO_FACE = mapOf("face" to JsonPrimitive(false))
    }
}
