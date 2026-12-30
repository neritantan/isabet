package org.isabet.core.ui

import org.isabet.core.EnteredEye
import org.isabet.core.GuidanceState
import org.isabet.core.SessionResult
import org.isabet.core.SharedFiles
import org.isabet.core.UploadStatus
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue

class AimDisplayTest {
    private fun i(t: Long, cause: String? = null, tip: Boolean = true, aiming: Boolean = true, face: Boolean = true,
                  eye: Boolean = true, voice: String? = null) = AimInput(t, aiming, face, eye, tip, cause, voice)

    @Test fun noTipIsNeutralNeverNotAligned() {
        val d = AimDisplay()
        for (t in 0L..2000L step 33) assertEquals(AimLook.NEUTRAL, d.update(i(t, tip = false)))
    }

    @Test fun alignedOnlyAfterTheHold() {
        val d = AimDisplay()
        assertEquals(AimLook.NEUTRAL, d.update(i(0)))
        assertEquals(AimLook.NEUTRAL, d.update(i(300)))
        assertEquals(AimLook.ALIGNED, d.update(i(350)))
    }

    @Test fun notAlignedWaitsTooCloseIsAtOnce() {
        val d = AimDisplay()
        d.update(i(0, "dx"))
        assertEquals(AimLook.NEUTRAL, d.update(i(200, "dx")))
        assertEquals(AimLook.NOT_ALIGNED, d.update(i(400, "dx")))
        assertEquals(AimLook.TOO_CLOSE, d.update(i(433, "too_close")))
    }

    @Test fun leavingAlignedWaitsAMomentTooCloseDoesNot() {
        val d = AimDisplay()
        d.update(i(0)); d.update(i(400))
        assertEquals(AimLook.ALIGNED, d.update(i(433, "below")))
        // the time since the last aligned frame counts, whatever comes instead
        assertEquals(AimLook.ALIGNED, d.update(i(600, tip = false)))
        assertEquals(AimLook.NOT_ALIGNED, d.update(i(683, "below")))
        d.update(i(700)); d.update(i(1050))
        assertEquals(AimLook.ALIGNED, d.look)
        assertEquals(AimLook.TOO_CLOSE, d.update(i(1083, "too_close")))
        d.update(i(1100)); d.update(i(1450))
        assertEquals(AimLook.ALIGNED, d.look)
        assertEquals(AimLook.NEUTRAL, d.update(i(1483, aiming = false)))
    }

    @Test fun neverAlignedWhileAContradictingVoicePlays() {
        val d = AimDisplay()
        for (t in 0L..2000L step 33) assertTrue(d.update(i(t, voice = "TIP_NOT_OVER_EYE")) != AimLook.ALIGNED)
        for (t in 2033L..4000L step 33) assertTrue(d.update(i(t, voice = "TIP_TOO_CLOSE")) != AimLook.ALIGNED)
        // and an aligned screen drops at once when such a clip starts
        val e = AimDisplay()
        e.update(i(0)); e.update(i(400))
        assertTrue(e.update(i(433, voice = "TIP_NOT_OVER_EYE")) != AimLook.ALIGNED)
    }

    @Test fun neverAlignedWhileAnyWarningPlays() {
        val d = AimDisplay()
        for (t in 0L..2000L step 33) assertTrue(d.update(i(t, voice = "HOLD_PHONE_STEADY")) != AimLook.ALIGNED)
        assertEquals(AimLook.ALIGNED, d.update(i(2400)).let { d.update(i(2800)) })
    }

    @Test fun neverAlignedWithoutValidEyeOrScaleOrOutsideAiming() {
        val d = AimDisplay()
        for (t in 0L..2000L step 33) assertEquals(AimLook.NEUTRAL, d.update(i(t, eye = false)))
        val e = AimDisplay()
        for (t in 0L..2000L step 33) assertEquals(AimLook.NEUTRAL, e.update(i(t, aiming = false)))
    }

    @Test fun faceLostShowsAfterTheHold() {
        val d = AimDisplay()
        d.update(i(0, face = false))
        assertEquals(AimLook.FACE_LOST, d.update(i(400, face = false)))
    }
}

class WarningsTest {
    @Test fun everyMappedIdIsInAlertsJsonWithATurkishText() {
        val byId = SharedFiles.alerts().associateBy { it.getValue("id").jsonPrimitive.content }
        for (id in Warnings.ICON.keys) assertTrue(id in byId, id)
        assertEquals(WarningIcon.values().toSet(), Warnings.ICON.values.toSet())
    }

    @Test fun longTextsGetTheSmallerSize() {
        assertEquals(32f, Warnings.textSp("x".repeat(48)))
        assertEquals(28f, Warnings.textSp("x".repeat(49)))
    }
}

class MessagePickerTest {
    @Test fun keepsTheStartedAlertWhileItHoldsOrPlays() {
        val p = MessagePicker()
        assertEquals("TOO_FAR", p.update(GuidanceState.AIMING, "TOO_FAR", listOf("TOO_FAR"), "TOO_FAR"))
        assertEquals("TOO_FAR", p.update(GuidanceState.AIMING, null, emptyList(), "TOO_FAR"))
        assertNull(p.update(GuidanceState.AIMING, null, emptyList(), null))
        p.update(GuidanceState.AIMING, "TOO_FAR", listOf("TOO_FAR"), null)
        assertNull(p.update(GuidanceState.DROP, null, listOf("TOO_FAR"), null))
    }
}

class ResultTextTest {
    private fun r(eye: String = "right", drops: Int = 1, s: Double? = 9.6, d: String = "unsure") =
        SessionResult(eye, EnteredEye(null, d), null, drops, s, false, true)

    /** The Turkish language file's templates, filled as the screen does. */
    private fun text(r: SessionResult): String {
        val f = ResultText.facts(r)
        val v = mapOf(
            "eye" to when (f.eye) { 'r' -> "Sağ"; 'l' -> "Sol"; else -> "" },
            "drops" to "${f.drops} damla", "seconds" to "${f.seconds} saniye",
        )
        return ResultText.sentences(f).joinToString(" ") { s ->
            val t = when (s) {
                ResultText.Sentence.DROPS_EYE -> "{eye} gözüne {drops} damlattın."
                ResultText.Sentence.DROPS -> "{drops} damlattın."
                ResultText.Sentence.CLOSED -> "Gözün {seconds} kapalı kaldı."
            }
            Template.fill(t, v).joinToString("") { it.text }
        }
    }

    @Test fun fullSentenceRoundsSeconds() {
        assertEquals("Sağ gözüne 1 damla damlattın. Gözün 10 saniye kapalı kaldı.", text(r()))
        assertEquals("Sol gözüne 2 damla damlattın. Gözün 8 saniye kapalı kaldı.", text(r("left", 2, 8.4)))
    }

    @Test fun unknownPartsAreLeftOut() {
        assertEquals("1 damla damlattın. Gözün 10 saniye kapalı kaldı.", text(r("unknown")))
        assertEquals("Sağ gözüne 1 damla damlattın.", text(r(s = null)))
        assertEquals("Sağ gözüne 1 damla damlattın.", text(r(s = Double.NaN)))
        assertEquals("", text(r(drops = 0, s = null)))
        assertNull(ResultText.circledEye(r("unknown")))
    }

    @Test fun templateHighlightsTheData() {
        val segs = Template.fill("{eye} gözüne {drops} damlattın.", mapOf("eye" to "Sağ", "drops" to "1 damla"))
        assertEquals(listOf(Segment("Sağ", true), Segment(" gözüne "), Segment("1 damla", true), Segment(" damlattın.")), segs)
    }

    @Test fun unsureSaysTheAppCannotTellYet() {
        assertEquals(listOf(ResultText.Line.CANNOT_TELL_YET), ResultText.answerLines(ResultText.Answer.UNSURE, judged = false))
        assertEquals(ResultText.Answer.UNSURE, ResultText.answer(r()))
    }

    @Test fun cloudLines() {
        assertNull(ResultText.cloud(null))
        assertNull(ResultText.cloud(UploadStatus.DISABLED))
        assertEquals(ResultText.Cloud.SAVED, ResultText.cloud(UploadStatus.SAVED))
        assertEquals(ResultText.Cloud.QUEUED, ResultText.cloud(UploadStatus.QUEUED))
        assertEquals(ResultText.Cloud.REJECTED, ResultText.cloud(UploadStatus.REJECTED))
    }
}

class ProgressTest {
    @Test fun countdownFollowsTime() {
        assertEquals(10, Progress.secondsLeft(0, 10_000))
        assertEquals(10, Progress.secondsLeft(999, 10_000))
        assertEquals(9, Progress.secondsLeft(1000, 10_000))
        assertEquals(1, Progress.secondsLeft(9_500, 10_000))
        assertEquals(0, Progress.secondsLeft(12_000, 10_000))
        assertEquals(10, Progress.arcsLeft(0, 10_000))
        assertEquals(9, Progress.arcsLeft(1000, 10_000))
        assertEquals(0, Progress.arcsLeft(10_000, 10_000))
    }

    @Test fun drops() {
        assertEquals(0, Progress.drops(0.0))
        assertEquals(2, Progress.drops(0.45))
        assertEquals(5, Progress.drops(1.0))
    }
}

class DialTest {
    @Test fun centreAtZeroRingAtTolerance() {
        assertEquals(Dial.CX to Dial.CY, Dial.drop(0.0, 20.0, 8.0))
        assertEquals(Dial.CX + Dial.R to Dial.CY, Dial.drop(8.0, 5.0, 8.0))
        val (x, _) = Dial.drop(100.0, 0.0, 8.0)
        assertTrue(x <= Dial.W)
    }

    @Test fun arrowPointsToTheCentre() {
        assertEquals(4, Dial.direction8(Dial.CX + 50, Dial.CY)) // drop on the right: arrow left
        assertEquals(6, Dial.direction8(Dial.CX, Dial.CY + 40)) // below: up
        assertNull(Dial.direction8(Dial.CX, Dial.CY))
    }
}

class CropTest {
    @Test fun centredUnlessTheTipIsCutOff() {
        // preview 1000 high, block 600: centre top 200
        assertEquals(200.0, Crop.top(1000.0, 600.0, null, null, 20.0))
        assertEquals(200.0, Crop.top(1000.0, 600.0, 500.0, 300.0, 20.0))
        assertEquals(80.0, Crop.top(1000.0, 600.0, 500.0, 100.0, 20.0)) // moved up to show the tip
        assertEquals(0.0, Crop.top(1000.0, 600.0, 300.0, -50.0, 20.0)) // as far as possible
        assertEquals(120.0, Crop.top(1000.0, 600.0, 700.0, 50.0, 20.0)) // the eye stays in
    }
}

class ScreenBuilderTest {
    private fun f(
        t: Long, state: GuidanceState = GuidanceState.AIMING, aim: FrameFacts.Aim? = null, voice: String? = null,
        started: String? = null, conditions: List<String> = emptyList(), face: Boolean = true, cal: Double = 0.0,
        closed: Long? = null,
    ) = FrameFacts(t, state, conditions, started, voice, face, cal, closed, 10_000, aim, true, 'r', 8.0)

    private val over = FrameFacts.Aim('r', 0.5, 20.0, null)
    private val beside = FrameFacts.Aim('r', 12.0, 20.0, "dx")

    @Test fun neverAlignedWithoutAFreshTip() {
        val b = ScreenBuilder()
        b.update(f(0, aim = over)); b.update(f(400, aim = over))
        assertEquals(AimLook.ALIGNED, b.update(f(433, aim = over)).look)
        // the tip stops reaching the guidance: the glow goes 250 ms after it is no longer fresh
        assertEquals(AimLook.ALIGNED, b.update(f(500)).look)
        assertEquals(AimLook.ALIGNED, b.update(f(540)).look)
        val m = b.update(f(790))
        assertEquals(AimLook.NEUTRAL, m.look)
        assertNull(m.dial)
        assertTrue(m.messageId != "TIP_NOT_OVER_EYE")
    }

    @Test fun notAlignedDialIsOnTheBottlesSideOfTheMirroredPicture() {
        val b = ScreenBuilder()
        var m = b.update(f(0, aim = beside))
        for (t in 33L..500L step 33) m = b.update(f(t, aim = beside))
        assertEquals(AimLook.NOT_ALIGNED, m.look)
        assertEquals("TIP_NOT_OVER_EYE", m.messageId)
        // tip at +12 mm image x: on the left of the mirrored picture, arrow to the right
        assertTrue(m.dial!!.first < Dial.CX)
        assertEquals(0, m.arrow)
    }

    @Test fun countdownFromTheMachinesTime() {
        val b = ScreenBuilder()
        val m = b.update(f(0, GuidanceState.EYE_CLOSED, closed = 3_200))
        assertEquals(Screen.COUNTDOWN, m.screen)
        assertEquals(7, m.secondsLeft)
        assertEquals(7, m.arcsLeft)
        val s = b.update(f(33, GuidanceState.EYE_CLOSED, closed = 3_233, conditions = listOf("DONT_SQUEEZE_EYE")))
        assertEquals("DONT_SQUEEZE_EYE", s.messageId)
        assertEquals(WarningIcon.DO_NOT_SQUEEZE, s.icon)
    }

    @Test fun preparationShowsRealProgressAndIssues() {
        val b = ScreenBuilder()
        assertEquals(2, b.update(f(0, GuidanceState.CALIBRATION, cal = 0.5)).drops)
        val m = b.update(f(33, GuidanceState.CALIBRATION, cal = 0.5, started = "TOO_FAR", conditions = listOf("TOO_FAR")))
        assertEquals("TOO_FAR", m.messageId)
        assertTrue(m.ovalDashed)
        assertEquals(WarningIcon.TOO_FAR_FROM_CAMERA, m.icon)
        assertEquals(2, m.drops)
    }

    @Test fun resultFirstShowsTimeUp() {
        val m = ScreenBuilder().update(f(0, GuidanceState.RESULT, voice = "TIME_UP"))
        assertEquals(Screen.TIME_UP, m.screen)
        assertEquals(Backdrop.MINT, m.backdrop)
    }
}
