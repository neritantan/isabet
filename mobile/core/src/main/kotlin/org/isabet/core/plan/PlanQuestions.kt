package org.isabet.core.plan

import org.isabet.core.ui.Spoken
import java.time.DayOfWeek
import java.time.LocalTime

/**
 * The questions for one medicine, one at a time; [old]: its answers so far, for a change.
 * Skip takes what is shown, or leaves the answer out: no name, no eye, every day, once a
 * day, the suggested time, ongoing. A new medicine is only saved if something was answered.
 */
class PlanQuestions(val old: MedicineAnswers? = null) {
    enum class Step { NAME, EYE, DAYS, WHICH_DAYS, COUNT, TIME, LENGTH, FINISHED }

    var step = Step.NAME
        private set

    var name: String = old?.name.orEmpty()
    var eye: PlanEye = old?.eye ?: PlanEye.NOT_SAID
        private set

    /** Empty: every day. */
    var days: Set<DayOfWeek> = old?.days.orEmpty()
        private set
    var times: List<LocalTime> = old?.times ?: suggested(1)
        private set
    var length: Int? = old?.length
        private set

    /** Which of [times] is asked for, from 0. */
    var timeIndex = 0
        private set
    private var answered = old != null

    val count: Int get() = times.size
    val spoken: Spoken get() = when (step) {
        Step.NAME -> Spoken.PLAN_NAME
        Step.EYE -> Spoken.PLAN_EYE
        Step.DAYS -> Spoken.PLAN_DAYS
        Step.WHICH_DAYS -> Spoken.PLAN_WHICH_DAYS
        Step.COUNT -> Spoken.PLAN_COUNT
        Step.TIME -> if (timeIndex == 0) Spoken.PLAN_FIRST_TIME else Spoken.PLAN_NEXT_TIME
        Step.LENGTH -> Spoken.PLAN_LENGTH
        Step.FINISHED -> Spoken.PLAN_ANOTHER
    }

    /** The answers, once finished; null: nothing was answered, so there is nothing to save. */
    val answers: MedicineAnswers? get() = if (answered) MedicineAnswers(name, eye, days, times, length).tidy() else null

    fun name(s: String) {
        name = s
        if (s.isNotBlank()) answered = true
        step = Step.EYE
    }

    fun eye(e: PlanEye) {
        eye = e
        answered = true
        step = Step.DAYS
    }

    fun everyDay() {
        days = emptySet()
        answered = true
        step = Step.COUNT
    }

    fun chooseDays() {
        step = Step.WHICH_DAYS
    }

    fun toggle(d: DayOfWeek) {
        days = if (d in days) days - d else days + d
    }

    /** False: no day is chosen, the question stays. */
    fun daysChosen(): Boolean {
        if (days.isEmpty()) return false
        answered = true
        step = Step.COUNT
        return true
    }

    /** One more or one less a day; the times are then suggested anew. */
    fun count(by: Int) {
        val n = (count + by).coerceIn(1, MAX_COUNT)
        if (n != count) times = suggested(n)
    }

    fun countChosen() {
        answered = true
        timeIndex = 0
        step = Step.TIME
    }

    fun moveHour(by: Int) = setTime { LocalTime.of(Math.floorMod(it.hour + by, 24), it.minute) }

    /** To the next (or last) five minutes, within the hour. */
    fun moveMinute(up: Boolean) = setTime {
        val step = if (up) it.minute / MINUTE_STEP + 1 else (it.minute + MINUTE_STEP - 1) / MINUTE_STEP - 1
        LocalTime.of(it.hour, Math.floorMod(step * MINUTE_STEP, 60))
    }

    private fun setTime(f: (LocalTime) -> LocalTime) {
        times = times.toMutableList().also { it[timeIndex] = f(it[timeIndex]) }
    }

    /** False: another drop already has this time, the question stays. */
    fun timeChosen(): Boolean {
        if (times[timeIndex] in times.take(timeIndex)) return false
        answered = true
        if (timeIndex < times.lastIndex) timeIndex++ else step = Step.LENGTH
        return true
    }

    fun length(days: Int?) {
        length = days
        answered = true
        step = Step.FINISHED
    }

    fun skip() {
        when (step) {
            Step.NAME -> step = Step.EYE
            Step.EYE -> step = Step.DAYS
            Step.DAYS, Step.WHICH_DAYS -> {
                if (old == null) days = emptySet() else if (step == Step.WHICH_DAYS) days = old.days
                step = Step.COUNT
            }
            Step.COUNT -> {
                timeIndex = 0
                step = Step.TIME
            }
            Step.TIME -> {
                if (times[timeIndex] in times.take(timeIndex)) times = times.toMutableList().also { it.removeAt(timeIndex) } else timeIndex++
                if (timeIndex > times.lastIndex) {
                    timeIndex = times.lastIndex
                    step = Step.LENGTH
                }
            }
            Step.LENGTH -> step = Step.FINISHED
            Step.FINISHED -> {}
        }
    }

    /** To the question before; false: this was the first. */
    fun back(): Boolean {
        step = when (step) {
            Step.NAME -> return false
            Step.EYE -> Step.NAME
            Step.DAYS -> Step.EYE
            Step.WHICH_DAYS, Step.COUNT -> Step.DAYS
            Step.TIME -> if (timeIndex > 0) { timeIndex--; Step.TIME } else Step.COUNT
            Step.LENGTH, Step.FINISHED -> { timeIndex = times.lastIndex; Step.TIME }
        }
        return true
    }

    companion object {
        const val MAX_COUNT = 8
        const val MINUTE_STEP = 5
        val LENGTHS = listOf(7, 14, 30)

        /** Evenly from 09:00 to 21:00, on half hours. */
        fun suggested(n: Int): List<LocalTime> =
            if (n == 1) listOf(LocalTime.of(9, 0))
            else (0 until n).map { LocalTime.of(9, 0).plusMinutes(Math.round(it * 24.0 / (n - 1)) * 30) }
    }
}
