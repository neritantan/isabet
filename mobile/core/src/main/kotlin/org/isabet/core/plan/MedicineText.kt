package org.isabet.core.plan

import java.time.LocalDateTime
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale

/** How My medicines describes one medicine, in English. */
object MedicineText {
    const val NO_NAME = "Eye drops"

    fun name(a: MedicineAnswers): String = a.name ?: NO_NAME

    fun eye(e: PlanEye): String? = when (e) {
        PlanEye.RIGHT -> "Right eye"
        PlanEye.LEFT -> "Left eye"
        PlanEye.BOTH -> "Both eyes"
        PlanEye.NOT_SAID -> null
    }

    fun times(a: MedicineAnswers): String = a.times.joinToString(", ") { PlanText.clock(it) }

    fun days(a: MedicineAnswers): String =
        if (a.days.isEmpty()) "Every day" else a.days.sorted().joinToString(", ") { it.getDisplayName(TextStyle.SHORT, Locale.ENGLISH) }

    /** "9 days, 27 drops left" for a plan with an end, "Finished" after it; null: ongoing. */
    fun left(book: PlanBook, m: Medicine, now: LocalDateTime): String? {
        val last = m.lastDay ?: return null
        val today = now.toLocalDate()
        // from yesterday: its last dose may still be due
        val open = generateSequence(today.minusDays(1)) { it.plusDays(1) }.takeWhile { it <= last }
            .flatMap { book.dosesOn(it, now) }.filter { it.dose.medicine == m.id && (it.state == DoseState.LATER || it.state == DoseState.DUE) }.toList()
        if (open.isEmpty()) return "Finished"
        val days = ChronoUnit.DAYS.between(maxOf(open.first().dose.at.toLocalDate(), today), last).coerceAtLeast(0) + 1
        return "${count(days, "day")}, ${count(open.size.toLong(), "drop")} left"
    }

    /** Before it is taken out. */
    fun removeQuestion(a: MedicineAnswers): String = "Remove ${a.name ?: "this medicine"} from your plan?"

    fun count(n: Long, what: String): String = if (n == 1L) "1 $what" else "$n ${what}s"
}
