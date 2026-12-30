package org.isabet.core.plan

import org.isabet.core.plan.DayMark.Mark
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate

class PastDropsTest {
    private fun body(vararg items: String) = """{"items": [${items.joinToString()}]}"""

    @Test
    fun `what is not known is not shown`() {
        val l = PastDrops.parse(body(
            """{"started_at": "2027-01-06T18:00:00Z", "eye": "right", "drop_count": 1, "eye_closed_s": 9.6, "calibration_verified": true}""",
            """{"started_at": "2027-01-06T17:00:00Z", "eye": "unknown", "drop_count": 2, "eye_closed_s": null}""",
            """{"started_at": "2027-01-06T16:00:00Z"}""",
            """{"started_at": "2027-01-06T15:00:00Z", "eye": "third", "drop_count": -1, "eye_closed_s": "long", "new": {"field": []}}""",
            """{"eye": "left", "drop_count": 1}""", """{"started_at": "yesterday"}""", "7", "null",
        ))
        assertEquals(listOf(listOf("Right eye", "1 drop", "Eye closed for 10 s"), listOf("2 drops"), emptyList(), emptyList()), l.map(PastDrops::lines))
        assertTrue(PastDrops.parse(body()).isEmpty())
        for (bad in listOf("", "[]", "{}", """{"items": null}""")) assertThrows(Exception::class.java) { PastDrops.parse(bad) }
    }

    @Test
    fun `grouped by the phone's day, the newest first`() {
        val l = PastDrops.parse(body(*listOf("2027-01-05T20:59:00Z", "2027-01-05T21:01:00Z", "2027-01-06T06:00:00Z", "2027-01-04T06:00:00Z").map { """{"started_at": "$it"}""" }.toTypedArray()))
        val now = at("2027-01-06T12:00").atZone(IST) // three hours ahead of the server's times
        val days = PastDrops.days(l, now)
        assertEquals(listOf("Today", "Yesterday", "Monday 4 January"), days.map { it.label })
        assertEquals(listOf(listOf("09:00", "00:01"), listOf("23:59"), listOf("09:00")), days.map { d -> d.drops.map { PastDrops.time(it, IST) } })
        assertTrue(PastDrops.days(emptyList(), now).isEmpty())
    }
}

class WeekTest {
    private val book = PlanBook().add(MedicineAnswers(eye = PlanEye.RIGHT, times = times("09:00", "15:00", "21:00")), at("2027-01-05T08:00"), "a")
    private fun PlanBook.done(vararg s: String) = s.fold(this) { b, t -> b.markDone(Dose("a", Eye.RIGHT, at(t)), moment(t)) }
    private fun PlanBook.week(now: String) = DayMark.week(this, at(now).atZone(IST))

    @Test
    fun `Monday to Sunday, each day with its own mark`() {
        val b = book.done("2027-01-05T09:00", "2027-01-05T15:00", "2027-01-05T21:00", "2027-01-06T09:00", "2027-01-08T09:00")
        val w = b.week("2027-01-08T10:00")
        assertEquals(LocalDate.parse("2027-01-04") to LocalDate.parse("2027-01-10"), w.first().day to w.last().day)
        assertEquals(listOf(Mark.OPEN, Mark.DONE, Mark.PART, Mark.MISSED, Mark.PART, Mark.OPEN, Mark.OPEN), w.map { it.mark })
        assertEquals(listOf("No drops", "3 of 3 done", "1 of 3 done", "0 of 3 done", "1 of 3 done", "3 later", "3 later"), w.map { CareText.day(it, LocalDate.parse("2027-01-08")) })
        // on Sunday it is still this week, on Monday a new one
        assertEquals(w.first().day, b.week("2027-01-10T23:59").first().day)
        assertEquals(LocalDate.parse("2027-01-11"), b.week("2027-01-11T00:00").first().day)
    }

    @Test
    fun `today is not missed while a dose can still be done`() {
        assertEquals(Mark.OPEN, book.week("2027-01-06T09:30")[2].mark)
        assertEquals(Mark.OPEN, book.week("2027-01-06T15:30")[2].mark) // the first one missed, the second due
        assertEquals(Mark.PART, book.done("2027-01-06T15:00").week("2027-01-06T15:30")[2].mark)
        // the evening's dose is due until the morning
        assertEquals(Mark.OPEN, book.week("2027-01-07T08:59")[2].mark)
        assertEquals(Mark.MISSED, book.week("2027-01-07T09:00")[2].mark)
        assertTrue(PlanBook().week("2027-01-07T09:00").all { it.mark == Mark.OPEN && it.all == 0 })
    }
}
