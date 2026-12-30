package org.isabet.core.plan

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.isabet.core.ui.ResultText
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** One earlier session as the results API lists it; null: not known, and then not shown. */
data class PastDrop(val at: Instant, val eye: Eye?, val drops: Int?, val closedS: Long?)

/** The list to show; [fresh]: from the server just now, else the last one kept on the phone. */
data class PastList(val drops: List<PastDrop>, val fresh: Boolean)

object PastDrops {
    /**
     * The body of GET /v1/results (results.openapi.yaml, ResultList), newest first. An item
     * without a time is left out, any other field that is missing or odd is unknown. Throws
     * when it is no such list at all.
     */
    fun parse(body: String): List<PastDrop> = Json.parseToJsonElement(body).jsonObject.getValue("items").jsonArray.mapNotNull { e ->
        val o = e as? JsonObject ?: return@mapNotNull null
        fun field(name: String) = o[name] as? JsonPrimitive
        val at = try { Instant.parse(field("started_at")?.contentOrNull.orEmpty()) } catch (_: Exception) { return@mapNotNull null }
        PastDrop(
            at,
            when (field("eye")?.contentOrNull) { "right" -> Eye.RIGHT; "left" -> Eye.LEFT; else -> null },
            field("drop_count")?.intOrNull?.takeIf { it >= 0 },
            ResultText.seconds(field("eye_closed_s")?.doubleOrNull),
        )
    }.sortedByDescending { it.at }

    data class Day(val label: String, val drops: List<PastDrop>)

    /** By the phone's day, the newest first: "Today", "Yesterday", "Monday 4 January". */
    fun days(drops: List<PastDrop>, now: ZonedDateTime): List<Day> = drops.sortedByDescending { it.at }
        .groupBy { it.at.atZone(now.zone).toLocalDate() }
        .map { (day, l) -> Day(label(day, now.toLocalDate()), l) }

    private val DATE = DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.ENGLISH)

    fun label(day: LocalDate, today: LocalDate): String = when (day) {
        today -> "Today"
        today.minusDays(1) -> "Yesterday"
        else -> DATE.format(day)
    }

    fun time(d: PastDrop, zone: ZoneId): String = PlanText.clock(d.at.atZone(zone).toLocalTime())

    /** What is known of it, a line each: "Right eye", "1 drop", "Eye closed for 10 s". */
    fun lines(d: PastDrop): List<String> = listOfNotNull(
        PlanText.eye(d.eye),
        d.drops?.let { MedicineText.count(it.toLong(), "drop") },
        d.closedS?.let { "Eye closed for $it s" },
    )
}

/** One day in This week. Its mark never says anything by colour alone. */
data class DayMark(val day: LocalDate, val mark: Mark, val done: Int, val all: Int) {
    enum class Mark {
        /** Every dose: a full circle with a check. */
        DONE,

        /** Some: half a circle. */
        PART,

        /** None, and their time is over: an empty circle with a line through it. */
        MISSED,

        /** No dose yet, or none on that day: an empty circle. */
        OPEN,
    }

    companion object {
        /** Monday to Sunday of the week [now] is in. */
        fun week(book: PlanBook, now: ZonedDateTime): List<DayMark> {
            val t = now.toLocalDateTime()
            val monday = t.toLocalDate().let { it.minusDays(it.dayOfWeek.value - 1L) }
            return (0L..6L).map { of(book.dosesOn(monday.plusDays(it), t), monday.plusDays(it)) }
        }

        fun of(doses: List<PlannedDose>, day: LocalDate): DayMark {
            val done = doses.count { it.state == DoseState.DONE }
            val missed = doses.count { it.state == DoseState.MISSED }
            val mark = when {
                doses.isEmpty() || done + missed == 0 -> Mark.OPEN
                done == doses.size -> Mark.DONE
                missed == doses.size -> Mark.MISSED
                done > 0 -> Mark.PART
                else -> Mark.OPEN // some missed, but others can still be done today
            }
            return DayMark(day, mark, done, doses.size)
        }
    }
}

/** The words of My eye care. No percent, no blame. */
object CareText {
    const val MISSED = "Check the leaflet or ask your pharmacist."

    fun done(done: Int, all: Int): String = if (all == 0) "No drops" else "$done of $all done"

    fun state(s: DoseState): String = when (s) {
        DoseState.DONE -> "Done"
        DoseState.MISSED -> "Missed"
        DoseState.DUE -> "Now"
        DoseState.LATER -> "Later"
    }

    /** A day of the week: "3 of 3 done", or "2 later" for a day to come. */
    fun day(m: DayMark, today: LocalDate): String =
        if (m.day > today && m.done == 0 && m.all > 0) "${m.all} later" else done(m.done, m.all)
}
