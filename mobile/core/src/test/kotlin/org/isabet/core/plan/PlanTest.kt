package org.isabet.core.plan

import org.isabet.core.EnteredEye
import org.isabet.core.SessionResult
import org.isabet.core.plan.Today.Companion.dose
import org.isabet.core.ui.Spoken
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/** Made-up plans; Istanbul has no summer time, Berlin has. */
internal val IST: ZoneId = ZoneId.of("Europe/Istanbul")
internal val BERLIN: ZoneId = ZoneId.of("Europe/Berlin")

internal fun at(s: String): LocalDateTime = LocalDateTime.parse(s)
internal fun times(vararg h: String) = h.map(LocalTime::parse)
internal fun PlanBook.today(s: String, zone: ZoneId = IST) = Today.of(this, at(s).atZone(zone))
internal fun moment(s: String, zone: ZoneId = IST): Instant = at(s).atZone(zone).toInstant()

class PlanTest {
    /** Wednesday 2027-01-06, 08:00: the plan begins. */
    private val start = at("2027-01-06T08:00")
    private val three = MedicineAnswers(eye = PlanEye.RIGHT, times = times("09:00", "15:00", "21:00"))
    private val book = PlanBook().add(three, start, "a")

    private fun PlanBook.states(day: String, now: String) = dosesOn(LocalDate.parse(day), at(now)).map { it.state }
    private fun PlanBook.done(s: String, eye: Eye? = Eye.RIGHT, id: String = "a") = markDone(Dose(id, eye, at(s)), moment(s))

    @Test
    fun `without a medicine there is no plan`() {
        assertEquals(Today.NoPlan, PlanBook().today("2027-01-06T09:00"))
        assertEquals(Today.NoPlan, book.remove("a", start).today("2027-01-06T09:00"))
        assertNull(PlanBook().today("2027-01-06T09:00").dose())
    }

    @Test
    fun `before, at and after a dose's time`() {
        val w = book.today("2027-01-06T08:30") as Today.Waiting
        assertEquals(30, w.leftMin)
        assertEquals(0.5f, w.progress, 0.01f)
        assertEquals(at("2027-01-06T09:00"), w.dose()!!.dose.at)
        assertEquals(1, (book.today("2027-01-06T08:59:59") as Today.Waiting).leftMin)
        assertEquals(0, (book.today("2027-01-06T09:00") as Today.Due).lateMin)
        assertEquals(0, (book.today("2027-01-06T09:00:59") as Today.Due).lateMin)
        assertEquals(25, (book.today("2027-01-06T09:25") as Today.Due).lateMin)
        assertEquals(Eye.RIGHT, book.today("2027-01-06T09:25").dose()!!.dose.eye)
    }

    @Test
    fun `a dose is missed when the next one's time comes, not before`() {
        assertEquals(listOf(DoseState.DUE, DoseState.LATER, DoseState.LATER), book.states("2027-01-06", "2027-01-06T14:59"))
        assertEquals(listOf(DoseState.MISSED, DoseState.DUE, DoseState.LATER), book.states("2027-01-06", "2027-01-06T15:00"))
        assertEquals(at("2027-01-06T15:00"), book.today("2027-01-06T15:00").dose()!!.dose.at)
        // another medicine's dose does not end it
        val two = book.add(MedicineAnswers(eye = PlanEye.LEFT, times = times("09:30")), start, "b")
        assertEquals(listOf(DoseState.DUE, DoseState.DUE), two.states("2027-01-06", "2027-01-06T09:30").take(2))
    }

    @Test
    fun `midnight - last evening's dose stays due until the next one, then the new day begins`() {
        val b = book.done("2027-01-06T09:00").done("2027-01-06T15:00")
        val night = b.today("2027-01-07T00:30") as Today.Due
        assertEquals(at("2027-01-06T21:00") to 210L, night.planned.dose.at to night.lateMin)
        assertEquals(at("2027-01-07T09:00"), b.today("2027-01-07T09:00").dose()!!.dose.at)
        assertEquals(listOf(DoseState.DONE, DoseState.DONE, DoseState.MISSED), b.states("2027-01-06", "2027-01-07T09:00"))

        val all = b.done("2027-01-06T21:00")
        val over = all.today("2027-01-06T23:30") as Today.Over
        assertEquals(Today.End.ALL_DONE to at("2027-01-07T09:00"), over.end to over.next!!.dose.at)
        assertNull(over.dose())
        assertEquals(9 * 60L, (all.today("2027-01-07T00:00") as Today.Waiting).leftMin)
    }

    @Test
    fun `a dose just after midnight can be done just before it`() {
        val b = PlanBook().add(MedicineAnswers(eye = PlanEye.LEFT, times = times("00:10")), at("2027-01-06T12:00"), "a")
        assertEquals(Today.End.NO_DOSES, (b.today("2027-01-06T22:00") as Today.Over).end)
        assertEquals(20, (b.today("2027-01-06T23:50") as Today.Waiting).leftMin)
        val done = b.markDone(b.today("2027-01-06T23:50").dose()!!.dose, moment("2027-01-06T23:50"))
        assertEquals(listOf(DoseState.DONE), done.states("2027-01-07", "2027-01-07T00:10"))
    }

    @Test
    fun `only the chosen days`() {
        val b = PlanBook().add(MedicineAnswers(eye = PlanEye.RIGHT, days = setOf(DayOfWeek.MONDAY, DayOfWeek.THURSDAY), times = times("09:00")), start, "a")
        val wed = b.today("2027-01-06T12:00") as Today.Over
        assertEquals(Today.End.NO_DOSES to at("2027-01-07T09:00"), wed.end to wed.next!!.dose.at)
        val thu = b.done("2027-01-07T09:00").today("2027-01-07T10:00") as Today.Over
        assertEquals("Monday 09:00", PlanText.time(thu.next!!.dose.at, LocalDate.parse("2027-01-07")))
        // nobody did Thursday's: due for a day, not until Monday
        assertTrue(b.today("2027-01-08T08:59") is Today.Due)
        assertTrue(b.today("2027-01-08T09:00") is Today.Over)
        assertEquals(listOf(DoseState.MISSED), b.states("2027-01-07", "2027-01-08T09:00"))
        // all seven chosen is every day
        assertEquals(emptySet<DayOfWeek>(), MedicineAnswers(days = DayOfWeek.entries.toSet(), times = times("09:00")).tidy().days)
    }

    @Test
    fun `the last day of a plan, and one without an end`() {
        val week = PlanBook().add(three.copy(length = 7), start, "a")
        assertEquals(LocalDate.parse("2027-01-12"), week.current.single().lastDay)
        assertEquals(3, week.states("2027-01-12", "2027-01-12T08:00").size)
        assertEquals(0, week.states("2027-01-13", "2027-01-13T08:00").size)
        val last = week.done("2027-01-12T21:00").today("2027-01-12T21:05") as Today.Over
        assertNull(last.next)
        assertEquals(Today.Over(Today.End.NO_DOSES, null), week.done("2027-01-12T21:00").today("2027-01-13T12:00"))
        // the last dose of all, not done: due for a day, then missed
        assertTrue(week.today("2027-01-13T20:59") is Today.Due)
        assertTrue(week.today("2027-01-13T21:00") is Today.Over)

        assertEquals(3, book.states("2037-01-12", "2037-01-12T08:00").size)
        assertNull(book.current.single().lastDay)
    }

    @Test
    fun `a plan made in the evening begins the next day, and its days count from there`() {
        val b = PlanBook().add(three.copy(length = 7), at("2027-01-06T22:00"), "a")
        assertEquals(LocalDate.parse("2027-01-07") to LocalDate.parse("2027-01-13"), b.current.single().let { it.firstDay to it.lastDay })
        assertEquals(emptyList<DoseState>(), b.states("2027-01-06", "2027-01-06T22:00")) // nothing missed before it began
        // made in the afternoon: the morning's dose was never asked for
        assertEquals(listOf(DoseState.LATER), PlanBook().add(three, at("2027-01-06T15:30"), "a").states("2027-01-06", "2027-01-06T15:31"))
        // the minute it is made counts
        assertTrue(PlanBook().add(three, at("2027-01-06T09:00:40"), "a").today("2027-01-06T09:00:41") is Today.Due)
    }

    @Test
    fun `both eyes are two drops, the right one first`() {
        val b = PlanBook().add(three.copy(eye = PlanEye.BOTH), start, "a")
        assertEquals(6, b.states("2027-01-06", "2027-01-06T08:00").size)
        assertEquals(Eye.RIGHT, b.today("2027-01-06T09:01").dose()!!.dose.eye)
        val one = b.done("2027-01-06T09:00")
        assertEquals(Eye.LEFT, one.today("2027-01-06T09:02").dose()!!.dose.eye)
        assertTrue(one.done("2027-01-06T09:00", Eye.LEFT).today("2027-01-06T09:03") is Today.Waiting)
    }

    @Test
    fun `done early, the dose is done and nothing is due at its time`() {
        val b = book.done("2027-01-06T09:00").done("2027-01-06T15:00")
        val early = b.today("2027-01-06T19:00").dose()!!.dose
        assertEquals(at("2027-01-06T21:00"), early.at)
        val done = b.markDone(early, moment("2027-01-06T19:00"))
        for (t in listOf("2027-01-06T19:01", "2027-01-06T21:00", "2027-01-06T23:59")) assertEquals(Today.End.ALL_DONE, (done.today(t) as Today.Over).end)
        assertEquals(at("2027-01-07T09:00"), done.today("2027-01-07T08:00").dose()!!.dose.at)
    }

    @Test
    fun `two medicines due - the one whose time came last is first, and both come up`() {
        val b = book.add(MedicineAnswers(eye = PlanEye.LEFT, times = times("09:30")), start, "b")
        val first = b.today("2027-01-06T09:40").dose()!!.dose
        assertEquals("b", first.medicine)
        assertEquals("a", b.markDone(first, moment("2027-01-06T09:41")).today("2027-01-06T09:42").dose()!!.dose.medicine)
    }

    @Test
    fun `summer time - a wall time stays, and the minutes to it are real ones`() {
        val b = PlanBook().add(MedicineAnswers(eye = PlanEye.RIGHT, times = times("02:30", "09:00")), at("2027-03-27T12:00"), "a")
        // on 2027-03-28 Berlin goes from 02:00 to 03:00
        assertEquals(8 * 60L, (b.done("2027-03-28T02:30").today("2027-03-28T00:00", BERLIN) as Today.Waiting).leftMin)
        // 02:30 does not exist: it comes at 03:30, once
        assertEquals(120 + 30, (b.today("2027-03-28T00:00", BERLIN) as Today.Waiting).leftMin)
        assertTrue(b.today("2027-03-28T03:30", BERLIN) is Today.Due)
        assertEquals(at("2027-03-28T02:30"), b.today("2027-03-28T03:30", BERLIN).dose()!!.dose.at)
        // the hour that comes twice in autumn: done once, it stays done
        val autumn = PlanBook().add(MedicineAnswers(times = times("02:30")), at("2027-10-30T12:00"), "a").done("2027-10-31T02:30", null)
        val twice = ZonedDateTime.ofLocal(at("2027-10-31T02:30"), BERLIN, java.time.ZoneOffset.ofHours(1))
        assertTrue(Today.of(autumn, twice) is Today.Over)
    }

    @Test
    fun `another time zone or a clock set back does not undo a dose`() {
        val b = book.done("2027-01-06T09:00")
        // from Istanbul to Berlin (two hours back): the next one is at 15:00 there
        assertEquals(at("2027-01-06T15:00"), b.today("2027-01-06T08:00", BERLIN).dose()!!.dose.at)
        assertTrue(b.dropAt(moment("2027-01-06T09:00")).today("2027-01-06T08:30") is Today.Waiting)
        assertNull(PlanText.ago(moment("2027-01-06T09:00"), moment("2027-01-06T08:30")))
    }

    @Test
    fun `a change is for the future, the days before keep their plan`() {
        val b = book.copy().done("2027-01-06T09:00")
        val changed = b.change("a", three.copy(times = times("10:00", "20:00")), at("2027-01-07T12:00"))
        assertEquals(1, changed.current.size)
        assertEquals(3, changed.states("2027-01-06", "2027-01-08T00:00").size)
        assertEquals(listOf(at("2027-01-07T09:00"), at("2027-01-07T20:00")), changed.dosesOn(LocalDate.parse("2027-01-07"), at("2027-01-07T12:00")).map { it.dose.at })
        // done early before the change: still done after it
        val early = book.done("2027-01-06T21:00").change("a", three.copy(times = times("08:00", "21:00")), at("2027-01-06T19:00"))
        assertEquals(DoseState.DONE, early.dosesOn(LocalDate.parse("2027-01-06"), at("2027-01-06T19:01")).last().state)
        // the days used of a length stay used, a new length begins again
        val week = PlanBook().add(three.copy(length = 7), start, "a")
        val now = at("2027-01-09T12:00")
        assertEquals(LocalDate.parse("2027-01-12"), week.change("a", three.copy(length = 7, times = times("08:00")), now).current.single().lastDay)
        assertEquals(LocalDate.parse("2027-01-22"), week.change("a", three.copy(length = 14), now).current.single().lastDay)
        // the name alone changes nothing else
        assertEquals(1, week.change("a", three.copy(length = 7, name = "Blue bottle"), now).medicines.size)
    }

    @Test
    fun `a removed medicine leaves nothing due, forgets its name and keeps what was done`() {
        val b = PlanBook().add(three.copy(name = "Blue bottle"), start, "a").done("2027-01-06T09:00")
        val r = b.remove("a", at("2027-01-07T10:00"))
        assertEquals(emptyList<Medicine>(), r.current)
        assertTrue("Blue" !in PlanJson.write(r))
        assertEquals(listOf(DoseState.DONE, DoseState.MISSED, DoseState.MISSED), r.states("2027-01-06", "2027-01-08T00:00"))
        assertEquals(emptyList<DoseState>(), r.states("2027-01-07", "2027-01-08T00:00")) // 09:00 was still due when it was removed
    }

    @Test
    fun `old versions and doses are forgotten after a month`() {
        val b = book.done("2027-01-06T09:00").change("a", three.copy(times = times("10:00")), at("2027-01-07T12:00"))
        assertEquals(b, b.pruned(at("2027-02-01T00:00")))
        val later = b.pruned(at("2027-03-01T00:00"))
        assertEquals(1 to 0, later.medicines.size to later.done.size)
    }

    @Test
    fun `what comes next after a drop`() {
        val b = PlanBook().add(three.copy(eye = PlanEye.BOTH, times = times("09:00", "21:00"), length = 1), start, "a")
        fun next(b: PlanBook, now: String) = PlanText.next(b.today(now), at(now).toLocalDate())
        val one = b.done("2027-01-06T09:00")
        assertEquals("Next: Left eye, now", next(one, "2027-01-06T09:02"))
        val two = one.done("2027-01-06T09:00", Eye.LEFT)
        assertEquals("Next: 21:00", next(two, "2027-01-06T09:04"))
        assertNull(next(two.done("2027-01-06T21:00").done("2027-01-06T21:00", Eye.LEFT), "2027-01-06T21:05"))
        assertEquals("Next: tomorrow 09:00", next(book.done("2027-01-06T21:00"), "2027-01-06T21:05"))
        assertNull(next(PlanBook(), "2027-01-06T21:05"))
    }

    @Test
    fun `the voice names the drops and the eye it knows, no more`() {
        assertEquals(listOf(Spoken.WELL_DONE_1_RIGHT, Spoken.WELL_DONE_2_LEFT, Spoken.WELL_DONE_3, Spoken.WELL_DONE, Spoken.WELL_DONE),
            listOf(1 to Eye.RIGHT, 2 to Eye.LEFT, 3 to null, 4 to Eye.LEFT, 0 to null).map { (n, e) -> Spoken.wellDone(n, e) })
    }

    @Test
    fun `the words`() {
        assertEquals(listOf("0 min", "1 min", "1 h", "2 h 15 min"), listOf(0L, 1L, 60L, 135L).map(PlanText::span))
        assertNull(PlanText.due(0))
        assertEquals("Due 25 min ago", PlanText.due(25))
        val d = Dose("a", Eye.RIGHT, at("2027-01-06T21:00"))
        assertEquals("Right eye, 21:00", PlanText.eyeAndTime(d))
        assertEquals("21:00", PlanText.eyeAndTime(d.copy(eye = null)))
        val now = at("2027-01-06T18:30").atZone(IST)
        assertEquals("Your next drop is at 21:00. Last drop: 3 h ago. Start now?", PlanText.early(d, moment("2027-01-06T15:10"), now))
        assertEquals("Your next drop is tomorrow at 09:00. Start now?", PlanText.early(d.copy(at = at("2027-01-07T09:00")), null, now))
        assertEquals("Your next drop is on Monday at 09:00. Start now?", PlanText.early(d.copy(at = at("2027-01-11T09:00")), null, now))
        assertEquals("Start now?", PlanText.early(null, null, now))
        assertEquals("tomorrow 09:00", PlanText.time(at("2027-01-07T09:00"), now.toLocalDate()))
        assertEquals(listOf("just now", "59 min ago", "3 h ago", "1 day ago", "3 days ago"), listOf(0L, 59, 239, 24 * 60, 3 * 24 * 60).map {
            PlanText.ago(now.toInstant().minusSeconds(it * 60), now.toInstant())
        })
    }

    @Test
    fun `a session's drop is the dose's only over the eye the plan names`() {
        fun r(eye: String, drops: Int = 1) = SessionResult(eye, EnteredEye(null, "unsure"), null, drops, 9.0, false, true)
        val right = Dose("a", Eye.RIGHT, at("2027-01-06T21:00"))
        assertEquals(AfterSession.DONE, AfterSession.of(r("right"), right))
        assertEquals(AfterSession.DONE, AfterSession.of(r("right", 2), right))
        for (x in listOf(r("left"), r("unknown"), r("right", 0))) assertEquals(AfterSession.ASK, AfterSession.of(x, right))
        for (e in listOf("left", "right", "unknown")) assertEquals(AfterSession.DONE, AfterSession.of(r(e), right.copy(eye = null)), "the plan names no eye")
        assertEquals(AfterSession.NO_DOSE, AfterSession.of(r("right"), null))
    }
}
