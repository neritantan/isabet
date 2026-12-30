package org.isabet.core.plan

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.format.TextStyle
import java.util.Locale

/** What the Today screen shows. */
sealed interface Today {
    /** No medicine in the plan: the app as it is without one. */
    data object NoPlan : Today

    /** A dose's time has come, [lateMin] whole minutes ago. */
    data class Due(val planned: PlannedDose, val lateMin: Long) : Today

    /** The next dose is still today's: in [leftMin] minutes; [progress]: of the wait for it, 0..1. */
    data class Waiting(val planned: PlannedDose, val leftMin: Long, val progress: Float) : Today

    /** Nothing (more) today. [end]: why; [next]: the next dose, on another day, if there is one. */
    data class Over(val end: End, val next: PlannedDose?) : Today

    enum class End { ALL_DONE, SOME_MISSED, NO_DOSES }

    companion object {
        /** A dose on the next day counts as "today's" when it is this near: 00:10 at 23:50. */
        const val NEAR_MIN = 60L

        fun of(book: PlanBook, now: ZonedDateTime): Today {
            if (book.current.isEmpty()) return NoPlan
            val t = now.toLocalDateTime()
            val day = t.toLocalDate()
            // the latest first: that is the one the clock (and the reminder) means now
            val due = listOf(day, day.minusDays(1)).flatMap { book.dosesOn(it, t) }.filter { it.state == DoseState.DUE }
            due.maxOfOrNull { it.dose.at }?.let { at ->
                val d = due.first { it.dose.at == at }
                return Due(d, minutes(at.on(now), now.toInstant()).coerceAtLeast(0))
            }
            val today = book.dosesOn(day, t)
            val next = book.firstAfter(t)
            if (next != null) {
                val left = minutesUp(now.toInstant(), next.dose.at.on(now))
                if (next.dose.at.toLocalDate() == day || left <= NEAR_MIN) return Waiting(next, left, progress(book, next.dose, now))
            }
            val end = when {
                today.isEmpty() -> End.NO_DOSES
                today.any { it.state == DoseState.MISSED } -> End.SOME_MISSED
                else -> End.ALL_DONE
            }
            return Over(end, next)
        }

        /** The dose that a session started now is for: the due one, or the next one of today done early. */
        fun Today.dose(): PlannedDose? = when (this) {
            is Due -> planned
            is Waiting -> planned
            is Over, NoPlan -> null
        }

        /** Since the last moment that began this wait: a drop, a dose's time, or the plan itself. */
        private fun progress(book: PlanBook, next: Dose, now: ZonedDateTime): Float {
            val t = now.toLocalDateTime()
            val end = next.at.on(now)
            val begins = listOf(t.toLocalDate(), t.toLocalDate().minusDays(1)).flatMap { book.dosesOn(it, t) }
                .map { it.dose.at }.filter { it <= t }.map { it.on(now) } +
                listOfNotNull(book.lastDrop, book.medicines.filter { it.id == next.medicine && it.until == null }.maxOfOrNull { it.from }?.on(now))
            val begin = begins.filter { it <= now.toInstant() }.maxOrNull() ?: return 0f
            val all = Duration.between(begin, end).toMillis()
            return if (all <= 0) 1f else (Duration.between(begin, now.toInstant()).toMillis().toFloat() / all).coerceIn(0f, 1f)
        }

        /** The moment of a wall time; one the clock skips in spring moves on by the hour it skips. */
        internal fun LocalDateTime.on(now: ZonedDateTime): Instant = atZone(now.zone).toInstant()

        private fun minutes(a: Instant, b: Instant) = Duration.between(a, b).toMinutes()
        private fun minutesUp(a: Instant, b: Instant) = (Duration.between(a, b).seconds + 59) / 60
    }
}

/** The plan's English sentences and numbers: minutes, never seconds. */
object PlanText {
    fun clock(t: LocalTime): String = "%02d:%02d".format(Locale.ROOT, t.hour, t.minute)

    /** "2 h 15 min", "2 h", "15 min". */
    fun span(min: Long): String {
        val h = min / 60
        val m = min % 60
        return listOfNotNull("$h h".takeIf { h > 0 }, "$m min".takeIf { m > 0 || h == 0L }).joinToString(" ")
    }

    fun due(lateMin: Long): String? = if (lateMin < 1) null else "Due ${span(lateMin)} ago"

    fun eye(e: Eye?): String? = when (e) {
        Eye.RIGHT -> "Right eye"
        Eye.LEFT -> "Left eye"
        null -> null
    }

    /** "Right eye, 21:00", or only the time. */
    fun eyeAndTime(d: Dose): String = listOfNotNull(eye(d.eye), clock(d.at.toLocalTime())).joinToString(", ")

    /** "21:00", "tomorrow 09:00", "Thursday 09:00". */
    fun time(at: LocalDateTime, today: LocalDate): String = listOfNotNull(day(at.toLocalDate(), today), clock(at.toLocalTime())).joinToString(" ")

    private fun day(d: LocalDate, today: LocalDate): String? = when (d) {
        today -> null
        today.plusDays(1) -> "tomorrow"
        else -> d.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH)
    }

    /** "3 h ago"; null when the clock was set back since. */
    fun ago(then: Instant, now: Instant): String? {
        val min = Duration.between(then, now).toMinutes()
        return when {
            now < then -> null
            min < 1 -> "just now"
            min < 60 -> "$min min ago"
            min < 24 * 60 -> "${min / 60} h ago"
            min < 48 * 60 -> "1 day ago"
            else -> "${min / (24 * 60)} days ago"
        }
    }

    /** After a drop: "Next: 21:00", "Next: Left eye, now", "Next: tomorrow 09:00"; null: nothing more is planned. */
    fun next(t: Today, today: LocalDate): String? = when (t) {
        is Today.Due -> listOfNotNull(eye(t.planned.dose.eye), "now").joinToString(", ")
        is Today.Waiting -> time(t.planned.dose.at, today)
        is Today.Over -> t.next?.let { time(it.dose.at, today) }
        Today.NoPlan -> null
    }?.let { "Next: $it" }

    /** Before a session that is not asked for yet. */
    fun early(next: Dose?, lastDrop: Instant?, now: ZonedDateTime): String = listOfNotNull(
        next?.let { d ->
            val today = now.toLocalDate()
            val day = day(d.at.toLocalDate(), today)?.let { if (d.at.toLocalDate() == today.plusDays(1)) it else "on $it" }
            "Your next drop is ${listOfNotNull(day, "at", clock(d.at.toLocalTime())).joinToString(" ")}."
        },
        lastDrop?.let { ago(it, now.toInstant()) }?.let { "Last drop: $it." },
        "Start now?",
    ).joinToString(" ")
}
