package org.isabet.core.plan

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.temporal.ChronoUnit

/** The user's own right or left eye. */
enum class Eye { RIGHT, LEFT }

/** Which eye a medicine is for; [eyes]: one dose each, in this order. NOT_SAID: the question was skipped. */
enum class PlanEye(val eyes: List<Eye?>) {
    RIGHT(listOf(Eye.RIGHT)),
    LEFT(listOf(Eye.LEFT)),
    BOTH(listOf(Eye.RIGHT, Eye.LEFT)),
    NOT_SAID(listOf(null)),
}

/** What the plan's questions ask for. [days] empty: every day; [length] in days, null: ongoing. */
data class MedicineAnswers(
    val name: String? = null,
    val eye: PlanEye = PlanEye.NOT_SAID,
    val days: Set<DayOfWeek> = emptySet(),
    val times: List<LocalTime>,
    val length: Int? = null,
) {
    init {
        require(times.isNotEmpty() && (length == null || length > 0))
    }

    /** One way to write each plan: no blank name, no seven chosen days, times in order. */
    fun tidy() = copy(
        name = name?.trim()?.take(MAX_NAME)?.ifEmpty { null },
        days = if (days.size == 7) emptySet() else days,
        times = times.map { it.withSecond(0).withNano(0) }.distinct().sorted(),
    )

    /** For logs: never the name. */
    override fun toString() = "MedicineAnswers($eye, ${times.size} a day)"

    companion object {
        const val MAX_NAME = 60
    }
}

/**
 * A medicine as it was asked for from [from] on. A change ends this version ([until]) and
 * begins another one with the same [id], so past days keep the plan they had. Dates and
 * times are the phone's own wall clock: 09:00 stays 09:00 in another time zone.
 */
data class Medicine(
    val id: String,
    val answers: MedicineAnswers,
    /** The first day of [MedicineAnswers.length]. */
    val firstDay: LocalDate,
    /** Doses from this moment on belong to this version, ... */
    val from: LocalDateTime,
    /** ... and before this one; null: still in use. */
    val until: LocalDateTime? = null,
    /** Taken out of the plan (else a newer version follows [until]). */
    val removed: Boolean = false,
) {
    /** The last day with doses, or null: ongoing. */
    val lastDay: LocalDate? get() = answers.length?.let { firstDay.plusDays(it - 1L) }

    fun dosesOn(day: LocalDate): List<Dose> {
        if (day < firstDay || lastDay?.let { day > it } == true) return emptyList()
        if (answers.days.isNotEmpty() && day.dayOfWeek !in answers.days) return emptyList()
        return answers.times.map { day.atTime(it) }.filter { it >= from && (until == null || it < until) }
            .flatMap { at -> answers.eye.eyes.map { Dose(id, it, at) } }
    }
}

/** One drop that the plan asks for. */
data class Dose(val medicine: String, val eye: Eye?, val at: LocalDateTime)

enum class DoseState {
    DONE,

    /** Not done, and the medicine's next dose has come, or a day has passed. */
    MISSED,

    /** Its time has come. */
    DUE,
    LATER,
}

/** A dose with its [state] now; [name]: the medicine's, if it has one. */
data class PlannedDose(val dose: Dose, val state: DoseState, val name: String?) {
    /** For logs: never the name. */
    override fun toString() = "PlannedDose($dose, $state)"
}

/**
 * The whole plan: medicines, doses done, the last drop. Immutable; every change gives a
 * new one. It lives on the phone only ([PlanStore]) and is never sent anywhere.
 */
data class PlanBook(
    val medicines: List<Medicine> = emptyList(),
    /** When each done dose was done. */
    val done: Map<Dose, Instant> = emptyMap(),
    /** The last drop of any session, planned or not. */
    val lastDrop: Instant? = null,
) {
    /** The medicines in use, in the order they were added; also those whose last day is over. */
    val current: List<Medicine> get() = medicines.filter { it.until == null }

    /** From this minute on: a time that is now is the first dose. */
    fun add(answers: MedicineAnswers, now: LocalDateTime, id: String = newId()): PlanBook {
        val a = answers.tidy()
        val from = now.truncatedTo(ChronoUnit.MINUTES)
        return copy(medicines = medicines + Medicine(id, a, firstDay(a, from), from))
    }

    /**
     * New answers for a medicine from [now] on. The days already used of its length stay
     * used, unless the length is what changed: then it begins again.
     */
    fun change(id: String, answers: MedicineAnswers, now: LocalDateTime): PlanBook {
        val i = medicines.indexOfFirst { it.id == id && it.until == null }
        if (i < 0) return this
        val old = medicines[i]
        val a = answers.tidy()
        if (a == old.answers) return this
        if (a.copy(name = null) == old.answers.copy(name = null)) return copy(medicines = medicines.replaced(i, old.copy(answers = a)))
        val from = now.truncatedTo(ChronoUnit.MINUTES)
        val next = Medicine(id, a, if (a.length == old.answers.length && a.length != null) old.firstDay else firstDay(a, from), from)
        return copy(medicines = medicines.replaced(i, next) + old.copy(until = from, answers = old.answers.copy(name = null)))
    }

    /** Takes a medicine out of the plan; its name is erased, what was done with it stays. */
    fun remove(id: String, now: LocalDateTime): PlanBook = copy(
        medicines = medicines.map { m ->
            if (m.id != id) m else m.copy(until = m.until ?: now, removed = true, answers = m.answers.copy(name = null))
        },
    )

    fun markDone(dose: Dose, at: Instant): PlanBook = copy(done = done + (dose to at))

    fun dropAt(at: Instant): PlanBook = copy(lastDrop = at)

    /** Forgets what no screen shows any more. */
    fun pruned(now: LocalDateTime): PlanBook {
        val limit = now.minusDays(KEEP_DAYS)
        return copy(
            medicines = medicines.filter { it.until == null || it.until > limit },
            done = done.filterKeys { it.at > limit },
        )
    }

    /** The plan's doses of [day], by time; those of a removed medicine only if they were over before that. */
    fun dosesOn(day: LocalDate, now: LocalDateTime): List<PlannedDose> = medicines
        .flatMap { m -> m.dosesOn(day).map { m to it } }
        .map { (m, d) -> PlannedDose(d, state(d, if (m.removed) m.until!! else now), nameOf(m.id)) to m.removed }
        .filter { (p, removed) -> !removed || p.state == DoseState.DONE || p.state == DoseState.MISSED }
        .map { it.first }
        .sortedBy { it.dose.at } // stable: medicines in their order, the right eye first

    /** The first dose after [now], done or not, whatever the day; null: none in the next days. */
    fun firstAfter(now: LocalDateTime, open: Boolean = true): PlannedDose? = (0L..LOOK_AHEAD_DAYS).firstNotNullOfOrNull { n ->
        dosesOn(now.toLocalDate().plusDays(n), now).firstOrNull { it.dose.at > now && (!open || it.state == DoseState.LATER) }
    }

    private fun nameOf(id: String) = medicines.firstOrNull { it.id == id && it.until == null }?.answers?.name

    private fun state(d: Dose, now: LocalDateTime): DoseState = when {
        d in done -> DoseState.DONE
        d.at > now -> DoseState.LATER
        now >= d.at.plusHours(DUE_HOURS) || nextOf(d)?.let { it <= now } == true -> DoseState.MISSED
        else -> DoseState.DUE
    }

    /** When the same medicine is asked for again, within [DUE_HOURS]. */
    private fun nextOf(d: Dose): LocalDateTime? = (0L..1L).flatMap { n ->
        medicines.filter { it.id == d.medicine }.flatMap { m -> m.dosesOn(d.at.toLocalDate().plusDays(n)) }
    }.map { it.at }.filter { it > d.at }.minOrNull()

    private fun firstDay(a: MedicineAnswers, now: LocalDateTime): LocalDate = (0L..7L).map { now.toLocalDate().plusDays(it) }
        .first { day -> (a.days.isEmpty() || day.dayOfWeek in a.days) && a.times.any { day.atTime(it) >= now } }

    private fun <T> List<T>.replaced(i: Int, v: T) = toMutableList().also { it[i] = v }

    companion object {
        /** A dose that nobody did and that no later one follows is over after this long. */
        const val DUE_HOURS = 24L
        const val KEEP_DAYS = 30L

        /** Chosen days: at most a week without a dose. */
        const val LOOK_AHEAD_DAYS = 8L

        fun newId(): String = java.util.UUID.randomUUID().toString()
    }
}
