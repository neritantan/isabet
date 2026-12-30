package org.isabet.core.plan

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.DayOfWeek
import java.time.ZoneId

class RemindersTest {
    private val twice = MedicineAnswers(eye = PlanEye.RIGHT, times = times("09:00", "21:00"))
    private val book = PlanBook().add(twice, at("2027-01-05T08:00"), "a")

    private fun PlanBook.done(s: String, eye: Eye = Eye.RIGHT) = markDone(Dose("a", eye, at(s)), moment(s))
    private fun PlanBook.next(now: String, zone: ZoneId = IST) = Reminders.next(this, at(now).atZone(zone))?.atZone(zone)?.toLocalDateTime()?.toString()
    private fun PlanBook.isDue(reminder: String, now: String = reminder) = Reminders.isDue(this, at(reminder).atZone(IST).toInstant(), at(now).atZone(IST))

    /** Every reminder from [now] on for [n] times, each shown one asked for as it goes off. */
    private fun PlanBook.run(now: String, n: Int): List<String> = generateSequence(next(now)) { next(it) }.take(n).toList()

    @Test
    fun `at its time, once more after 15 minutes, then no more`() {
        assertEquals(listOf("2027-01-05T09:00", "2027-01-05T09:15", "2027-01-05T21:00", "2027-01-05T21:15", "2027-01-06T09:00"), book.run("2027-01-05T08:00", 5))
        assertTrue(book.isDue("2027-01-05T09:00") && book.isDue("2027-01-05T09:15"))
        assertFalse(book.isDue("2027-01-05T09:30")) // never one
        assertTrue(book.isDue("2027-01-05T09:00", now = "2027-01-05T09:40")) // the phone was asleep: late, but still due
        assertFalse(book.isDue("2027-01-05T09:00", now = "2027-01-05T21:00")) // too late: missed
    }

    @Test
    fun `done, early or between the two - no reminder is left`() {
        assertEquals("2027-01-05T21:00", book.done("2027-01-05T09:00").next("2027-01-05T08:10"))
        assertEquals("2027-01-05T21:00", book.done("2027-01-05T09:00").next("2027-01-05T09:05"))
        assertFalse(book.done("2027-01-05T09:00").isDue("2027-01-05T09:15")) // the alarm that was already set
    }

    @Test
    fun `both eyes at one time share a reminder, and one open eye keeps the second`() {
        val both = PlanBook().add(twice.copy(eye = PlanEye.BOTH), at("2027-01-05T08:00"), "a")
        assertEquals(listOf("2027-01-05T09:00", "2027-01-05T09:15", "2027-01-05T21:00"), both.run("2027-01-05T08:00", 3))
        assertTrue(both.done("2027-01-05T09:00").isDue("2027-01-05T09:15"))
        assertFalse(both.done("2027-01-05T09:00").done("2027-01-05T09:00", Eye.LEFT).isDue("2027-01-05T09:15"))
    }

    @Test
    fun `around midnight`() {
        // one medicine: at 00:00 the dose of 23:50 is missed, so it has no second reminder
        val late = PlanBook().add(twice.copy(times = times("00:00", "23:50")), at("2027-01-05T08:00"), "a")
        assertEquals(listOf("2027-01-05T23:50", "2027-01-06T00:00", "2027-01-06T00:15", "2027-01-06T23:50"), late.run("2027-01-05T08:00", 4))
        // two medicines: each has both
        val two = PlanBook().add(twice.copy(times = times("23:50")), at("2027-01-05T08:00"), "a").add(twice.copy(times = times("00:00")), at("2027-01-05T08:00"), "b")
        assertEquals(listOf("2027-01-05T23:50", "2027-01-06T00:00", "2027-01-06T00:05", "2027-01-06T00:15", "2027-01-06T23:50"), two.run("2027-01-05T08:00", 5))
        val last = PlanBook().add(twice.copy(times = times("23:50"), length = 1), at("2027-01-05T08:00"), "a")
        assertEquals(listOf("2027-01-05T23:50", "2027-01-06T00:05"), last.run("2027-01-05T08:00", 5))
        assertTrue(last.isDue("2027-01-06T00:05"))
    }

    @Test
    fun `chosen days, the last day, ongoing, a removed medicine, no plan`() {
        val sundays = PlanBook().add(twice.copy(days = setOf(DayOfWeek.SUNDAY), times = times("09:00")), at("2027-01-04T08:00"), "a")
        assertEquals("2027-01-10T09:00", sundays.next("2027-01-04T08:00"))
        val week = PlanBook().add(twice.copy(length = 7), at("2027-01-05T08:00"), "a")
        assertEquals("2027-01-11T21:15", week.next("2027-01-11T21:00"))
        assertNull(week.next("2027-01-11T21:15"))
        assertEquals("2029-01-05T09:00", book.next("2029-01-05T08:00"))
        assertNull(book.remove("a", at("2027-01-05T08:30")).next("2027-01-05T08:30"))
        assertFalse(book.remove("a", at("2027-01-05T09:05")).isDue("2027-01-05T09:15"))
        assertNull(PlanBook().next("2027-01-05T08:00"))
    }

    @Test
    fun `the phone's clock or its zone is changed`() {
        // set back over a reminder: it comes again; forward: the ones in between are left out
        assertEquals("2027-01-05T09:00", book.next("2027-01-05T08:59"))
        assertEquals("2027-01-05T21:00", book.next("2027-01-05T09:20"))
        // 09:00 on the wall wherever the phone is
        assertEquals("2027-01-05T09:00", book.next("2027-01-05T08:00", BERLIN))
        // Berlin, 28 March 2027: 02:30 does not exist, and the reminder comes an hour later
        val night = PlanBook().add(twice.copy(times = times("02:30")), at("2027-03-27T08:00"), "a")
        assertEquals("2027-03-28T03:30", night.next("2027-03-28T01:00", BERLIN))
    }
}
