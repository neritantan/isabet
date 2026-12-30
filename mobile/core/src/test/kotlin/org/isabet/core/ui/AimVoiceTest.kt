package org.isabet.core.ui

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.isabet.core.AlertManager
import org.isabet.core.AlertSpec
import org.isabet.core.GuidanceMachine
import org.isabet.core.GuidanceRules
import org.isabet.core.GuidanceState
import org.isabet.core.Sb
import org.isabet.core.ScenarioRunner
import org.isabet.core.SharedFiles
import org.isabet.core.Wav
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/** The user's own left and right, from the picture to the words, the arrow and the dial. */
class TipMoveTest {
    /** The camera's picture is not mirrored: the user's left eye is on its right side. */
    private val eyes = mapOf('l' to Sb.EYE_L, 'r' to Sb.EYE_R)

    /** The state machine's own aim for a tip [asideMm] to the picture's right of [eye] and [upMm] above it. */
    private fun aim(eye: Char, asideMm: Double, upMm: Double): FrameFacts.Aim {
        val b = Sb.Builder().add(Sb.DT, { Sb.face() }, mapOf("tip" to Sb.tipAbove(eyes.getValue(eye), upMm, asideMm)))
        val f = JsonObject(b.frames.single())
        val a = GuidanceMachine(GuidanceRules.from(SharedFiles.rules("demo"))).aimInfo(ScenarioRunner.measuresFrom(f), ScenarioRunner.tipFrom(f))!!
        assertEquals(eye, a.side)
        return FrameFacts.Aim(a.side, a.dxMm, a.gapMm, a.cause)
    }

    private fun screen(a: FrameFacts.Aim): ScreenModel {
        val b = ScreenBuilder()
        fun f(t: Long) = FrameFacts(t, GuidanceState.AIMING, listOf("TIP_NOT_OVER_EYE"), null, null, true, 1.0, null, 10_000, a, true, a.side, 8.0)
        b.update(f(0))
        return b.update(f(400))
    }

    @Test
    fun `the picture has the user's left eye on its right`() {
        assertTrue(Sb.EYE_L.first > Sb.EYE_R.first)
    }

    @Test
    fun `beside either eye the words and the arrow lead back to it`() {
        for (eye in eyes.keys) {
            // the bottle on the user's left (the picture's right): to the right; on the mirrored screen it is on the left
            val left = aim(eye, 15.0, 30.0)
            assertEquals(TipMove.RIGHT, TipMove.of(left.cause, left.dxMm), "$eye")
            screen(left).let { m ->
                assertEquals(TipMove.RIGHT, m.move)
                assertTrue(m.dial!!.first < Dial.CX)
                assertEquals(0, m.arrow, "$eye: the arrow points right")
            }
            val right = aim(eye, -15.0, 30.0)
            assertEquals(TipMove.LEFT, TipMove.of(right.cause, right.dxMm), "$eye")
            screen(right).let { m ->
                assertEquals(TipMove.LEFT, m.move)
                assertTrue(m.dial!!.first > Dial.CX)
                assertEquals(4, m.arrow, "$eye: the arrow points left")
            }
        }
    }

    @Test
    fun `a tip below the eye goes up, whichever side it is on`() {
        for (eye in eyes.keys) for (aside in listOf(-20.0, 0.0, 20.0)) {
            val a = aim(eye, aside, -15.0)
            assertEquals(TipMove.UP, TipMove.of(a.cause, a.dxMm), "$eye $aside")
            assertEquals(6, screen(a).arrow, "$eye $aside: the arrow points up")
        }
    }

    @Test
    fun `over the eye or too close there is no direction`() {
        for (eye in eyes.keys) {
            assertNull(aim(eye, 0.0, 30.0).let { TipMove.of(it.cause, it.dxMm) })
            assertNull(aim(eye, 0.0, 5.0).let { TipMove.of(it.cause, it.dxMm) })
        }
    }

    @Test
    fun `only TIP_NOT_OVER_EYE changes its clip, and only where the language has it`() {
        val clips = TipMove.entries.map { it.clip }.toSet()
        assertEquals("tip_not_over_eye_right", TipMove.clipFor("TIP_NOT_OVER_EYE", "dx", 12.0, clips))
        assertEquals("tip_not_over_eye_left", TipMove.clipFor("TIP_NOT_OVER_EYE", "dx", -12.0, clips))
        assertEquals("tip_not_over_eye_up", TipMove.clipFor("TIP_NOT_OVER_EYE", "below", 12.0, clips))
        assertEquals("TIP_NOT_OVER_EYE", TipMove.clipFor("TIP_NOT_OVER_EYE", null, 0.0, clips))
        assertEquals("TIP_NOT_OVER_EYE", TipMove.clipFor("TIP_NOT_OVER_EYE", "dx", 12.0, emptySet()))
        assertEquals("TIP_TOO_CLOSE", TipMove.clipFor("TIP_TOO_CLOSE", "too_close", 1.0, clips))
    }

    @Test
    fun `the text on the screen does not flicker between two directions`() {
        val d = MoveDisplay()
        assertEquals(TipMove.LEFT, d.update(0, TipMove.LEFT))
        assertEquals(TipMove.LEFT, d.update(100, TipMove.UP))
        assertEquals(TipMove.LEFT, d.update(200, TipMove.LEFT))
        assertEquals(TipMove.LEFT, d.update(300, TipMove.UP))
        assertEquals(TipMove.LEFT, d.update(600, null)) // no fresh tip
        assertEquals(TipMove.LEFT, d.update(700, TipMove.UP))
        assertEquals(TipMove.UP, d.update(1050, TipMove.UP))
    }
}

/** When the sound for "aligned" plays and stops. */
class AlignedCueTest {
    private val cue = AlignedCue()
    private fun at(t: Long, look: AimLook, state: GuidanceState = GuidanceState.AIMING) = cue.update(t, state, look)

    /** The cue behind the screen's real hold, 30 frames a second: when it plays. */
    private fun plays(untilMs: Long, cause: (Long) -> String?): List<Long> {
        val d = AimDisplay()
        return (0L..untilMs step 33).filter { t ->
            at(t, d.update(AimInput(t, true, true, true, true, cause(t), null))) == AlignedCue.Do.PLAY
        }
    }

    @Test
    fun `it waits for the same 350 ms as the screen and plays once`() {
        assertEquals(listOf(363L), plays(20_000) { null })
    }

    @Test
    fun `a shaking hand hears it at most every 6 seconds`() {
        // out of line for 0.2 s in every second
        val p = plays(20_000) { t -> if (t % 1000 < 200) "dx" else null }
        assertTrue(p.size in 3..4, "$p")
        assertTrue(p.zipWithNext { a, b -> b - a }.all { it >= 6000 }, "$p")
    }

    @Test
    fun `in line again too soon, it plays when the 6 seconds are over`() {
        assertEquals(AlignedCue.Do.PLAY, at(0, AimLook.ALIGNED))
        assertNull(at(3000, AimLook.ALIGNED))
        at(3100, AimLook.NOT_ALIGNED)
        assertNull(at(4000, AimLook.ALIGNED))
        assertNull(at(5999, AimLook.ALIGNED))
        assertEquals(AlignedCue.Do.PLAY, at(6000, AimLook.ALIGNED))
        assertNull(at(12_500, AimLook.ALIGNED)) // stays in line: said once
    }

    @Test
    fun `it stops when the tip leaves, but not for one bad frame`() {
        at(0, AimLook.ALIGNED)
        assertNull(at(500, AimLook.NOT_ALIGNED))
        assertNull(at(533, AimLook.ALIGNED))
        assertNull(at(800, AimLook.NEUTRAL))
        assertEquals(AlignedCue.Do.STOP, at(1150, AimLook.NOT_ALIGNED))
        assertNull(at(1200, AimLook.NOT_ALIGNED))
    }

    @Test
    fun `it stops at once when the tip is too close, the face is lost or a drop fell`() {
        at(0, AimLook.ALIGNED)
        assertEquals(AlignedCue.Do.STOP, at(33, AimLook.TOO_CLOSE))
        at(7000, AimLook.ALIGNED)
        assertEquals(AlignedCue.Do.STOP, at(7033, AimLook.FACE_LOST))
        at(14_000, AimLook.ALIGNED)
        assertEquals(AlignedCue.Do.STOP, at(14_033, AimLook.NEUTRAL, GuidanceState.DROP))
    }
}

/** The alert manager and clips of different lengths. */
class ClipLengthTest {
    private val rules = SharedFiles.rules("demo")
    private val specs = AlertSpec.from(SharedFiles.alerts(), rules)
    private var length = 0L
    private val manager = AlertManager(specs, specs.keys.associateWith { 9_999L }, 80) { length }

    @Test
    fun `an alert is over when its own clip is over, and the wait of 4 seconds stays`() {
        val beside = listOf("TIP_NOT_OVER_EYE")
        length = 1000
        assertNull(manager.update(0, beside))
        assertEquals("TIP_NOT_OVER_EYE", manager.update(300, beside)?.id)
        manager.update(1299, beside)
        assertEquals("TIP_NOT_OVER_EYE", manager.playing)
        length = 2300 // another direction next time
        assertNull(manager.update(1300, beside))
        assertNull(manager.playing)
        assertNull(manager.update(4299, beside))
        assertEquals("TIP_NOT_OVER_EYE", manager.update(4300, beside)?.id)
        manager.update(6599, beside)
        assertEquals("TIP_NOT_OVER_EYE", manager.playing)
        manager.update(6600, beside)
        assertNull(manager.playing)
    }

    @Test
    fun `too close cuts a direction, and close your eye waits for no cue`() {
        length = 2000
        manager.update(0, listOf("TIP_NOT_OVER_EYE"))
        manager.update(300, listOf("TIP_NOT_OVER_EYE"))
        manager.update(400, listOf("TIP_TOO_CLOSE"))
        val s = manager.update(500, listOf("TIP_TOO_CLOSE"))!!
        assertEquals("TIP_TOO_CLOSE" to "TIP_NOT_OVER_EYE", s.id to s.interrupted)
        // cues are not known to the manager: nothing playing for it, so the alert starts at once
        manager.update(3000)
        assertEquals("CLOSE_EYE_GENTLY", manager.update(3033, cues = listOf("CLOSE_EYE_GENTLY"))?.id)
    }
}

/** shared/audio: the clips that are not alerts. */
class ClipFilesTest {
    private val audio = File(System.getProperty("isabet.shared")).resolve("audio")
    private fun ms(path: String) = Wav.durationMs(audio.resolve(path).readBytes())

    @Test
    fun `English has a text and a sound for each direction and for aligned`() {
        val clips = Json.parseToJsonElement(audio.resolve("en/clips.json").readText()).jsonObject
        assertEquals(TipMove.entries.map { it.clip }.toSet() + "aligned", clips.keys)
        for (name in clips.keys) assertTrue(ms("en/$name.wav") in 500..5000, name)
    }

    @Test
    fun `the ding for a drop is over before close your eye gently can start`() {
        assertTrue(ms("ding.wav") < GuidanceRules.from(SharedFiles.rules("demo")).dropWindowMs)
    }
}

class DropSeenTest {
    private fun f(t: Long, s: GuidanceState, camera: Boolean) =
        FrameFacts(t, s, emptyList(), null, null, true, 1.0, if (s == GuidanceState.EYE_CLOSED) 0 else null, 10_000, null, true, 'r', 8.0, cameraDrop = camera)

    @Test
    fun `the check shows for the camera's drop only, until the eye has to close`() {
        val b = ScreenBuilder()
        assertTrue(b.update(f(0, GuidanceState.DROP, true)).dropSeen)
        assertTrue(!b.update(f(1000, GuidanceState.EYE_CLOSED, true)).dropSeen)
        assertTrue(!ScreenBuilder().update(f(0, GuidanceState.DROP, false)).dropSeen)
    }
}
