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

/**
 * For tests: from a report to the state machine as the app does it. [DropGate] with the
 * state after every frame, the drops it let through as events of the next frame
 * with that frame's time, the real machine. The camera's clock is ahead of the
 * session's by [T0].
 */
open class DropSession {
    val machine = GuidanceMachine(GuidanceRules.from(mergeOverrides(SharedFiles.rules(), Sb.FAST)))
    private val gate = DropGate(1000)
    private var drops = 0 // not sent yet, as the app's GuidanceRun
    var t = 0L
        private set

    fun frames(ms: Long, face: Boolean = true, tip: Boolean = true) = repeat((ms / Sb.DT).toInt()) {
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
    fun camera(ago: Long) {
        if (gate.automatic(T0 + t - ago, T0 + t) != null) drops++
    }

    fun button() {
        if (gate.button(T0 + t) != null) drops++
    }

    fun aim() {
        frames(3000)
        assertEquals(GuidanceState.AIMING, machine.state)
    }

    /** AIMING, then no face for longer than rules face_lost.tolerance_ms. */
    fun backInSetup() {
        aim()
        frames(1100, face = false)
        assertEquals(GuidanceState.SETUP, machine.state)
    }

    companion object {
        const val T0 = 5_000_000L
        private val NO_FACE = mapOf("face" to JsonPrimitive(false))
    }
}
