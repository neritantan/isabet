package org.isabet.core.plan

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZonedDateTime

/**
 * When the phone reminds of a dose: at its time, and once more [AGAIN] later if it is still
 * not done; then no more. Worked out from the plan each time, nothing is remembered: a dose
 * that is done early has no reminder left. Doses at the same time share one.
 */
object Reminders {
    val AGAIN: Duration = Duration.ofMinutes(15)

    /** The first reminder after [after], as the plan and the clock are at [now]; null: none in the next days. */
    fun next(book: PlanBook, now: ZonedDateTime, after: Instant = now.toInstant()): Instant? {
        val today = after.atZone(now.zone).toLocalDate()
        fun later(n: Long) = of(book, today.plusDays(n), now).map { it.first }.filter { it > after }
        // from yesterday, and always with the day after: a dose just before midnight has its second one on the next day
        for (n in -1L..PlanBook.LOOK_AHEAD_DAYS) {
            val times = later(n)
            if (times.isNotEmpty()) return (times + later(n + 1)).min()
        }
        return null
    }

    /** Whether the [reminder] that goes off now, perhaps late, still has a dose to remind of. */
    fun isDue(book: PlanBook, reminder: Instant, now: ZonedDateTime): Boolean {
        val day = reminder.atZone(now.zone).toLocalDate()
        return (of(book, day, now) + of(book, day.minusDays(1), now)).any { (t, state) -> t == reminder && state == DoseState.DUE }
    }

    private fun of(book: PlanBook, day: LocalDate, now: ZonedDateTime): List<Pair<Instant, DoseState>> =
        book.dosesOn(day, now.toLocalDateTime()).filter { it.state == DoseState.LATER || it.state == DoseState.DUE }.flatMap {
            val at = it.dose.at.atZone(now.zone).toInstant()
            listOf(at to it.state, at.plus(AGAIN) to it.state)
        }
}
