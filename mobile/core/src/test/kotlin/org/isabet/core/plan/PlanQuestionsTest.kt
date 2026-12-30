package org.isabet.core.plan

import org.isabet.core.plan.PlanQuestions.Step
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.DayOfWeek
import java.time.LocalTime

class PlanQuestionsTest {
    @Test
    fun `every question answered`() {
        val q = PlanQuestions()
        q.name(" Blue bottle ")
        q.eye(PlanEye.BOTH)
        q.chooseDays()
        assertTrue(!q.daysChosen()) // none yet
        q.toggle(DayOfWeek.MONDAY); q.toggle(DayOfWeek.FRIDAY); q.toggle(DayOfWeek.SUNDAY); q.toggle(DayOfWeek.SUNDAY)
        assertTrue(q.daysChosen())
        q.count(1)
        q.countChosen()
        assertEquals(times("09:00", "21:00"), q.times)
        q.moveHour(-1)
        q.moveMinute(up = true)
        assertTrue(q.timeChosen())
        assertEquals(1, q.timeIndex)
        assertTrue(q.timeChosen())
        q.length(14)
        assertEquals(Step.FINISHED, q.step)
        assertEquals(MedicineAnswers("Blue bottle", PlanEye.BOTH, setOf(DayOfWeek.MONDAY, DayOfWeek.FRIDAY), times("08:05", "21:00"), 14), q.answers)
    }

    @Test
    fun `every question skipped saves nothing, one answer is enough`() {
        val q = PlanQuestions()
        val steps = generateSequence(q.step) { q.skip(); q.step }.takeWhile { it != Step.FINISHED }.toList()
        assertEquals(listOf(Step.NAME, Step.EYE, Step.DAYS, Step.COUNT, Step.TIME, Step.LENGTH), steps)
        assertNull(q.answers)
        val one = PlanQuestions()
        one.skip()
        one.eye(PlanEye.LEFT)
        while (one.step != Step.FINISHED) one.skip()
        assertEquals(MedicineAnswers(null, PlanEye.LEFT, emptySet(), times("09:00"), null), one.answers)
    }

    @Test
    fun `back goes through every question to the first`() {
        val q = PlanQuestions()
        q.name(""); q.eye(PlanEye.RIGHT); q.everyDay(); q.count(2); q.countChosen(); q.timeChosen(); q.timeChosen(); q.timeChosen()
        assertEquals(Step.LENGTH, q.step)
        val steps = ArrayList<Step>()
        while (q.back()) steps += q.step
        assertEquals(listOf(Step.TIME, Step.TIME, Step.TIME, Step.COUNT, Step.DAYS, Step.EYE, Step.NAME), steps)
        assertEquals(3 to PlanEye.RIGHT, q.count to q.eye) // nothing is forgotten on the way
    }

    @Test
    fun `the times go round and do not repeat`() {
        val q = PlanQuestions()
        repeat(4) { q.skip() }
        repeat(10) { q.moveHour(-1) }
        assertEquals(LocalTime.of(23, 0), q.times.single())
        q.moveMinute(up = false)
        assertEquals(LocalTime.of(23, 55), q.times.single())
        q.moveMinute(up = true)
        assertEquals(LocalTime.of(23, 0), q.times.single())

        val odd = PlanQuestions(MedicineAnswers(times = times("09:07")))
        repeat(4) { odd.skip() }
        odd.moveMinute(up = true)
        assertEquals(LocalTime.of(9, 10), odd.times.single())
        val odd2 = PlanQuestions(MedicineAnswers(times = times("09:07")))
        repeat(4) { odd2.skip() }
        odd2.moveMinute(up = false)
        assertEquals(LocalTime.of(9, 5), odd2.times.single())

        val two = PlanQuestions()
        repeat(3) { two.skip() }
        two.count(1); two.countChosen(); two.timeChosen()
        repeat(12) { two.moveHour(-1) }
        assertTrue(!two.timeChosen()) // 09:00 twice
        two.skip() // then that drop is left out
        assertEquals(Step.LENGTH to times("09:00"), two.step to two.times)
    }

    @Test
    fun `from one to eight a day, spread over the day`() {
        val q = PlanQuestions()
        q.count(-1)
        assertEquals(1, q.count)
        repeat(20) { q.count(1) }
        assertEquals(PlanQuestions.MAX_COUNT, q.count)
        assertEquals(times("09:00", "15:00", "21:00"), PlanQuestions.suggested(3))
        for (n in 2..PlanQuestions.MAX_COUNT) PlanQuestions.suggested(n).let {
            assertEquals(n, it.distinct().size)
            assertEquals(times("09:00", "21:00"), listOf(it.first(), it.last()))
        }
    }

    @Test
    fun `a change shows the old answers, and skipping all of it keeps them`() {
        val old = MedicineAnswers("Blue bottle", PlanEye.LEFT, setOf(DayOfWeek.TUESDAY), times("08:00", "20:00"), 7)
        val q = PlanQuestions(old)
        while (q.step != Step.FINISHED) q.skip()
        assertEquals(old, q.answers)
        val e = PlanQuestions(old)
        e.name("Blue bottle"); e.eye(PlanEye.RIGHT)
        while (e.step != Step.FINISHED) e.skip()
        assertEquals(old.copy(eye = PlanEye.RIGHT), e.answers)
    }

    @Test
    fun `how a medicine is described`() {
        val start = at("2027-01-06T08:00")
        val a = MedicineAnswers(null, PlanEye.RIGHT, times = times("09:00", "15:00", "21:00"), length = 9)
        val b = PlanBook().add(a, start, "a")
        fun left(now: String, book: PlanBook = b) = MedicineText.left(book, book.current.single(), at(now))
        assertEquals("9 days, 27 drops left", left("2027-01-06T08:00"))
        val done = b.markDone(Dose("a", Eye.RIGHT, at("2027-01-06T09:00")), moment("2027-01-06T09:00"))
        assertEquals("9 days, 26 drops left", left("2027-01-06T09:01", done))
        assertEquals("1 day, 1 drop left", left("2027-01-14T21:00"))
        assertEquals("1 day, 1 drop left", left("2027-01-15T20:59")) // still due
        assertEquals("Finished", left("2027-01-15T21:00"))
        assertNull(MedicineText.left(PlanBook().add(a.copy(length = null), start, "a").let { it }, PlanBook().add(a.copy(length = null), start, "a").current.single(), start))
        assertEquals("18 drops", MedicineText.count(18, "drop"))
        assertEquals(listOf("Eye drops", "Right eye", "09:00, 15:00, 21:00", "Every day"), listOf(MedicineText.name(a), MedicineText.eye(a.eye), MedicineText.times(a), MedicineText.days(a)))
        assertEquals("Mon, Fri", MedicineText.days(a.copy(days = setOf(DayOfWeek.FRIDAY, DayOfWeek.MONDAY))))
        assertEquals("Remove Blue bottle from your plan?", MedicineText.removeQuestion(a.copy(name = "Blue bottle")))
        assertEquals("Remove this medicine from your plan?", MedicineText.removeQuestion(a))
    }
}
