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

/** When the glow begins and ends, and its klink. */
class GlowCueTest {
    /** The screen's own hold, 30 frames a second: the times of the klink, and when the glow switches. */
    private fun run(untilMs: Long, voice: (Long) -> String? = { null }, cause: (Long) -> String?): Pair<List<Long>, List<Long>> {
        val d = AimDisplay()
        val cue = GlowCue()
        val klinks = ArrayList<Long>()
        val switches = ArrayList<Long>()
        var on = false
        for (t in 0L..untilMs step 33) {
            val look = d.update(AimInput(t, true, true, true, true, cause(t), voice(t)))
            if (cue.update(t, look, voice(t))) klinks += t
            if ((look == AimLook.ALIGNED) != on) { on = !on; switches += t }
        }
        return klinks to switches
    }

    @Test
    fun `one klink as the glow begins, and the glow stays`() {
        assertEquals(listOf(363L) to listOf(363L), run(20_000) { null })
    }

    @Test
    fun `a hand trembling at the border does not switch the glow`() {
        // 0.2 s out of line in every 0.5 s, from 1 s on: it stays on
        assertEquals(listOf(363L) to listOf(363L), run(20_000) { t -> if (t > 1000 && t % 500 < 200) "dx" else null })
        // the same tremble without ever being in line for 350 ms: it stays off
        assertEquals(emptyList<Long>() to emptyList<Long>(), run(20_000) { t -> if (t % 500 < 200) "dx" else null })
    }

    @Test
    fun `out of line it ends before the voice says where to go`() {
        val (_, switches) = run(3000) { t -> if (t >= 1000) "dx" else null }
        assertEquals(2, switches.size)
        assertTrue(switches[1] in 1200..1299, "$switches")
    }

    @Test
    fun `klinks are 3 seconds apart, a glow that begins sooner is silent`() {
        // in line for 1 s, out for 0.6 s
        val (klinks, switches) = run(20_000) { t -> if (t % 1600 >= 1000) "dx" else null }
        assertTrue(switches.size > 20)
        assertTrue(klinks.size >= 4)
        assertTrue(klinks.zipWithNext { a, b -> b - a }.all { it >= 3000 }, "$klinks")
        assertTrue(klinks.all { it in switches }, "only as a glow begins")
    }

    @Test
    fun `no klink while a warning plays`() {
        assertEquals(emptyList<Long>() to emptyList<Long>(), run(3000, voice = { "TIP_NOT_OVER_EYE" }) { null })
        assertTrue(!GlowCue().update(0, AimLook.ALIGNED, "TIP_NOT_OVER_EYE"))
        val (klinks, _) = run(5000, voice = { if (it < 2000) "TIP_NOT_OVER_EYE" else null }) { null }
        assertEquals(1, klinks.size)
        assertTrue(klinks[0] >= 2350)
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
    fun `English has a text and a sound for each direction, both ends of calibration and each screen's sentence`() {
        val clips = Json.parseToJsonElement(audio.resolve("en/clips.json").readText()).jsonObject
        assertEquals((TipMove.entries.map { it.clip } + CalibrationLine.entries.map { it.clip } + Spoken.entries.map { it.clip }).toSet(), clips.keys)
        for (name in clips.keys) assertTrue(ms("en/$name.wav") in 500..10_000, name)
    }

    @Test
    fun `the ding for a drop is over before close your eye gently can start`() {
        assertTrue(ms("ding.wav") < GuidanceRules.from(SharedFiles.rules("demo")).dropWindowMs)
    }

    @Test
    fun `the klink is shorter than 200 ms`() {
        assertTrue(ms("klink.wav") in 100..199)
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

/** Aligned: no sign on the screen that the place is right, only the glow (and "Squeeze one drop"); the ring is the same. */
class AlignedClaimsNothingTest {
    private fun f(t: Long, cause: String?) = FrameFacts(
        t, GuidanceState.AIMING, emptyList(), null, null, true, 1.0, null, 10_000, FrameFacts.Aim('r', if (cause == null) 0.5 else 12.0, 20.0, cause), true, 'r', 8.0,
    )

    @Test
    fun `no alert text, the same background, no dial and no arrow`() {
        val b = ScreenBuilder()
        for (t in 0L..400L step 33) b.update(f(t, "dx"))
        val before = b.update(f(420, "dx"))
        for (t in 450L..900L step 33) b.update(f(t, null))
        val m = b.update(f(930, null))
        assertEquals(AimLook.ALIGNED, m.look)
        assertNull(m.messageId)
        assertNull(m.dial)
        assertNull(m.arrow)
        assertNull(m.icon)
        assertEquals(before.backdrop, m.backdrop)
        assertEquals('r', before.targetEye) // the dashed ring: around the same eye
        assertEquals(before.targetEye, m.targetEye)
    }

    @Test
    fun `the ring stays on the eye while the bottle is out of the picture, not on a lost face`() {
        fun setup(id: String) = FrameFacts(0, GuidanceState.SETUP, listOf(id), id, id, true, 1.0, null, 10_000, null, true, 'l', 8.0)
        assertEquals('l', ScreenBuilder().update(setup("BOTTLE_NOT_VISIBLE")).targetEye)
        assertNull(ScreenBuilder().update(setup("FACE_NOT_VISIBLE")).targetEye)
        assertNull(ScreenBuilder().update(setup("BOTTLE_NOT_VISIBLE").copy(aimSide = null)).targetEye)
    }
}
