package org.isabet.app.ui

import android.content.Context
import android.text.InputFilter
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.isabet.app.R
import org.isabet.core.plan.MedicineAnswers
import org.isabet.core.plan.MedicineText
import org.isabet.core.plan.PlanEye
import org.isabet.core.plan.PlanQuestions
import org.isabet.core.plan.PlanQuestions.Step
import org.isabet.core.plan.PlanText
import java.time.DayOfWeek
import java.time.format.TextStyle
import java.util.Locale

/**
 * One question of the plan ([PlanQuestions.step]): Back, the question, its few answers and
 * Skip. An answer that is a choice goes on by itself; the others have Next. [go]: the
 * questions have moved on, show the next one; [leave]: Back on the first.
 */
class QuestionPage(ctx: Context, private val q: PlanQuestions, title: String, private val go: () -> Unit, leave: () -> Unit) : Page(ctx) {
    private fun s(id: Int) = context.getString(id)
    private val problem = Kit.text(ctx, 26f, 700).apply {
        visibility = View.GONE
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE
    }

    init {
        put(LinearLayout(ctx).also { row ->
            row.addView(Kit.quietButton(ctx, s(R.string.back)) { if (q.back()) go() else leave() }, LinearLayout.LayoutParams(-2, -2))
        })
        if (q.step == Step.TIME && q.count > 1) put(Kit.text(ctx, 28f).apply { text = s(R.string.plan_drop_of).replace("{n}", "${q.timeIndex + 1}").replace("{all}", "${q.count}") }, top = 10f)
        put(Kit.title(ctx, 40f).apply { text = title }, top = 10f)
        spring()
        when (q.step) {
            Step.NAME -> name()
            Step.EYE -> for ((label, eye) in listOf(R.string.plan_right to PlanEye.RIGHT, R.string.plan_left to PlanEye.LEFT, R.string.plan_both to PlanEye.BOTH)) {
                choice(s(label), q.eye == eye) { q.eye(eye) }
            }
            Step.DAYS -> {
                choice(s(R.string.plan_every_day), q.old != null && q.days.isEmpty()) { q.everyDay() }
                choice(s(R.string.plan_choose_days), q.days.isNotEmpty()) { q.chooseDays() }
            }
            Step.WHICH_DAYS -> days()
            Step.COUNT -> {
                val n = put(Stepper(ctx, null, s(R.string.plan_fewer), s(R.string.plan_more), { q.count(-1) }, { q.count(1) }) { q.count.toString() }, top = 10f)
                n.refresh()
                next { q.countChosen(); true }
            }
            Step.TIME -> {
                val hour = put(Stepper(ctx, s(R.string.plan_hour), s(R.string.plan_hour_earlier), s(R.string.plan_hour_later), { q.moveHour(-1) }, { q.moveHour(1) }) { "%02d".format(q.times[q.timeIndex].hour) }, top = 10f)
                val minute = put(Stepper(ctx, s(R.string.plan_minute), s(R.string.plan_minute_earlier), s(R.string.plan_minute_later), { q.moveMinute(false) }, { q.moveMinute(true) }) { "%02d".format(q.times[q.timeIndex].minute) }, top = 18f)
                hour.refresh(); minute.refresh()
                put(problem, top = 14f)
                next { q.timeChosen().also { ok -> if (!ok) say(s(R.string.plan_same_time).replace("{time}", PlanText.clock(q.times[q.timeIndex]))) } }
            }
            Step.LENGTH -> {
                for (n in PlanQuestions.LENGTHS) choice(MedicineText.count(n.toLong(), "day"), q.length == n) { q.length(n) }
                choice(s(R.string.plan_ongoing), q.old != null && q.length == null) { q.length(null) }
            }
            Step.FINISHED -> error("not a question")
        }
        put(Kit.quietButton(ctx, s(R.string.skip)) { hideKeyboard(); q.skip(); go() }, top = 12f)
    }

    private fun choice(label: String, chosen: Boolean, answer: () -> Unit) {
        put(Kit.choiceButton(context, label, chosen) { answer(); go() }, top = 12f)
    }

    /** Next; [answer] false: the question stays. */
    private fun next(answer: () -> Boolean) {
        spring()
        put(Kit.mainButton(context, s(R.string.next)) { if (answer()) { hideKeyboard(); go() } }, top = 20f)
    }

    private fun say(text: String) = Kit.set(problem, text)

    private var field: EditText? = null

    private fun name() {
        val f = EditText(context).apply {
            setText(q.name)
            hint = s(R.string.plan_name_hint)
            setTextColor(Theme.NAVY)
            setHintTextColor(HINT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 34f)
            typeface = Theme.text(context, 600)
            background = Kit.press(Theme.WHITE, Theme.NAVY, 28f, context)
            setPadding((20 * d).toInt(), (18 * d).toInt(), (20 * d).toInt(), (18 * d).toInt())
            minimumHeight = (84 * d).toInt()
            setSingleLine()
            filters = arrayOf(InputFilter.LengthFilter(MedicineAnswers.MAX_NAME))
            // the keyboard and autofill learn nothing from it
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_NEXT or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO
            isSaveEnabled = false
            setOnEditorActionListener { _, _, _ -> hideKeyboard(); q.name(text.toString()); go(); true }
        }
        field = put(f, top = 10f)
        next { q.name(f.text.toString()); true }
    }

    private fun hideKeyboard() {
        field?.let { context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(it.windowToken, 0) }
    }

    /** Seven switches, two to a row; one to a row with a large font. */
    private fun days() {
        val columns = if (resources.configuration.fontScale > 1.3f) 1 else 2
        for (row in DayOfWeek.entries.chunked(columns)) {
            val line = put(LinearLayout(context).apply { isBaselineAligned = false }, top = 10f)
            for ((i, day) in row.withIndex()) line.addView(dayButton(day), LinearLayout.LayoutParams(0, -2, 1f).apply { if (i > 0) leftMargin = (10 * d).toInt() })
            if (row.size < columns) line.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f).apply { leftMargin = (10 * d).toInt() })
        }
        put(problem, top = 14f)
        next { q.daysChosen().also { ok -> if (!ok) say(s(R.string.plan_no_day)) } }
    }

    private fun dayButton(day: DayOfWeek): TextView {
        val name = day.getDisplayName(TextStyle.FULL, Locale.ENGLISH)
        lateinit var b: TextView
        b = Kit.choiceButton(context, name, day in q.days, sp = 24f, minH = 68f) {
            q.toggle(day)
            Kit.choose(b, name, day in q.days)
        }
        (6 * d).toInt().let { b.setPadding(it, it, it, it) } // room for the check: the button keeps its size
        return b
    }

    private companion object {
        val HINT = android.graphics.Color.parseColor("#5A6091")
    }
}

/** − value +, large. [less] and [more]: what the two buttons do, for TalkBack. */
class Stepper(ctx: Context, label: String?, less: String, more: String, onLess: () -> Unit, onMore: () -> Unit, private val value: () -> String) : LinearLayout(ctx) {
    private val shown = Kit.title(ctx, 64f, center = true).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }

    init {
        orientation = VERTICAL
        val d = Theme.dp(ctx, 1f)
        if (label != null) addView(Kit.text(ctx, 26f, center = true).apply { text = label })
        val row = LinearLayout(ctx).apply { gravity = Gravity.CENTER_VERTICAL }
        fun key(sign: String, says: String, act: () -> Unit) = Kit.calmButton(ctx, sign, sp = 48f, minH = KEY_DP) { act(); refresh() }.apply {
            contentDescription = says
            setPadding(0, 0, 0, 0)
        }
        row.addView(key("−", less, onLess), LayoutParams((KEY_DP * d).toInt(), -2))
        row.addView(shown, LayoutParams(0, -2, 1f))
        row.addView(key("+", more, onMore), LayoutParams((KEY_DP * d).toInt(), -2))
        addView(row, LayoutParams(-1, -2).apply { topMargin = (6 * d).toInt() })
    }

    fun refresh() = Kit.set(shown, value())

    private companion object {
        const val KEY_DP = 92f
    }
}
