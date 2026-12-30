package org.isabet.app.ui

import android.content.Context
import android.graphics.Canvas
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import org.isabet.app.R
import org.isabet.core.plan.CareText
import org.isabet.core.plan.DayMark
import org.isabet.core.plan.DoseState
import org.isabet.core.plan.MedicineText
import org.isabet.core.plan.PastDrops
import org.isabet.core.plan.PastList
import org.isabet.core.plan.PlanBook
import org.isabet.core.plan.PlanText
import org.isabet.core.plan.PlannedDose
import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.format.TextStyle
import java.util.Locale

/** What the cards of My eye care open. */
enum class CareTopic { TODAY, MEDICINES, PAST, WEEK }

/** My eye care: four cards under each other; the whole card is the button of its topic. */
class CarePage(ctx: Context, book: PlanBook, now: ZonedDateTime, onRead: () -> Unit, onGuide: () -> Unit, onOpen: (CareTopic) -> Unit) : Page(ctx) {
    private val read = Kit.calmButton(ctx, ctx.getString(R.string.care_read), onClick = onRead)
    private val guide = Kit.calmButton(ctx, ctx.getString(R.string.care_guide), onClick = onGuide)
    private val last = Kit.text(ctx, 26f)
    private val zone = now.zone
    private val at = now

    init {
        fun s(id: Int) = ctx.getString(id)
        val t = now.toLocalDateTime()
        put(Kit.title(ctx, 44f).apply { text = s(R.string.care) }, top = 8f)
        put(read, top = 14f)

        val doses = book.dosesOn(t.toLocalDate(), t)
        val done = doses.count { it.state == DoseState.DONE }
        val today = card(R.string.care_today) { onOpen(CareTopic.TODAY) }
        put(Kit.text(ctx, 28f).apply { text = CareText.done(done, doses.size) }, top = 6f, to = today)
        if (doses.isNotEmpty()) put(DropsView(ctx, done, doses.size, 30f), top = 12f, to = today)

        val medicines = card(R.string.medicines) { onOpen(CareTopic.MEDICINES) }
        if (book.current.isEmpty()) put(Kit.text(ctx, 26f).apply { text = s(R.string.medicines_none) }, top = 6f, to = medicines)
        for (m in book.current.take(SHOWN)) {
            put(Kit.text(ctx, 28f, 700).apply { text = MedicineText.name(m.answers) }, top = 10f, to = medicines)
            put(Kit.text(ctx, 26f).apply { text = listOfNotNull(MedicineText.eye(m.answers.eye), MedicineText.times(m.answers)).joinToString(", ") }, top = 4f, to = medicines)
            MedicineText.left(book, m, t)?.let { l -> put(Kit.text(ctx, 26f).apply { text = l }, top = 4f, to = medicines) }
        }
        (book.current.size - SHOWN).takeIf { it > 0 }?.let { n -> put(Kit.text(ctx, 26f).apply { text = s(R.string.care_more).replace("{n}", "$n") }, top = 10f, to = medicines) }

        val past = card(R.string.past) { onOpen(CareTopic.PAST) }
        put(last, top = 6f, to = past)

        val week = card(R.string.week) { onOpen(CareTopic.WEEK) }
        put(WeekRow(ctx, DayMark.week(book, now), t.toLocalDate()), top = 14f, to = week)
        put(guide, top = 18f)
    }

    private fun card(title: Int, open: () -> Unit): LinearLayout = put(Kit.card(context, open), top = 14f).also {
        put(Kit.title(context, 32f).apply { text = context.getString(title) }, to = it)
    }

    /** The last drop's day and time, from the list as far as it is known; [asking]: its answer is on the way. */
    fun show(list: PastList, asking: Boolean) {
        val d = list.drops.firstOrNull()
        last.text = if (d == null) context.getString(noDrops(list, asking)) else
            Kit.together(listOfNotNull("${PastDrops.label(d.at.atZone(zone).toLocalDate(), at.toLocalDate())} ${PastDrops.time(d, zone)}", PlanText.eye(d.eye)?.lowercase()).joinToString(", "))
    }

    /** [can] null: not known yet, its place is kept; false: this phone cannot read, no button. */
    fun showRead(can: Boolean?, reading: Boolean) {
        read.visibility = when (can) { true -> View.VISIBLE; null -> View.INVISIBLE; false -> View.GONE }
        Kit.set(read, context.getString(if (reading) R.string.care_read_stop else R.string.care_read).takeIf { can == true } ?: return)
    }

    /** What the page says, from top to bottom, without its two buttons. */
    fun words(): List<String> {
        fun of(v: View): List<String> = when {
            v === read || v === guide || v.visibility != View.VISIBLE -> emptyList()
            v.contentDescription != null -> listOf(v.contentDescription.toString())
            v is TextView -> listOf(v.text.toString().replace('\u00A0', ' '))
            v is ViewGroup -> (0 until v.childCount).flatMap { of(v.getChildAt(it)) }
            else -> emptyList()
        }
        return of(column).filter { it.isNotBlank() }
    }

    private companion object {
        const val SHOWN = 2
    }
}

/** Why there is no drop to show. */
private fun noDrops(l: PastList, asking: Boolean) = when {
    asking -> R.string.past_asking
    l.fresh -> R.string.past_none
    else -> R.string.past_unknown
}

/** A topic full screen: its title, its content and a large Back. */
abstract class TopicPage(ctx: Context, title: Int) : Page(ctx) {
    init {
        put(Kit.title(ctx, 44f).apply { text = ctx.getString(title) }, top = 8f)
    }

    protected fun back(onBack: () -> Unit) {
        spring()
        put(Kit.mainButton(context, context.getString(R.string.back), minH = 96f, onClick = onBack), top = 24f)
    }

    /** What to do about a missed dose: this sentence only. */
    protected fun missed() {
        put(Kit.text(context, 26f).apply { text = CareText.MISSED }, top = 20f)
    }

    /** An icon and two lines side by side, in a white card. */
    protected fun row(icon: View, first: String, second: String) {
        val card = put(Kit.card(context, null).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }, top = 10f)
        card.addView(icon, LinearLayout.LayoutParams((52 * d).toInt(), (52 * d).toInt()).apply { rightMargin = (18 * d).toInt() })
        val words = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        put(Kit.text(context, 30f, 700).apply { text = Kit.together(first) }, to = words)
        put(Kit.text(context, 26f).apply { text = second }, top = 4f, to = words)
        card.addView(words, LinearLayout.LayoutParams(0, -2, 1f))
        card.isScreenReaderFocusable = true // read as one
    }
}

/** Today's doses, one under the other. */
class TodayDosesPage(ctx: Context, doses: List<PlannedDose>, onBack: () -> Unit) : TopicPage(ctx, R.string.care_today) {
    init {
        val done = doses.count { it.state == DoseState.DONE }
        put(Kit.text(ctx, 34f, 700).apply { text = CareText.done(done, doses.size) }, top = 12f)
        if (doses.isNotEmpty()) put(DropsView(ctx, done, doses.size, 44f), top = 14f)
        for (p in doses) row(MarkView(ctx, when (p.state) {
            DoseState.DONE -> DayMark.Mark.DONE
            DoseState.MISSED -> DayMark.Mark.MISSED
            else -> DayMark.Mark.OPEN
        }), listOfNotNull(PlanText.clock(p.dose.at.toLocalTime()), PlanText.eye(p.dose.eye)).joinToString("  "), listOfNotNull(CareText.state(p.state), p.name).joinToString(" – "))
        if (doses.any { it.state == DoseState.MISSED }) missed()
        back(onBack)
    }
}

/** The week's seven days in words, with the same marks as on the card. */
class WeekPage(ctx: Context, week: List<DayMark>, today: LocalDate, onBack: () -> Unit) : TopicPage(ctx, R.string.week) {
    init {
        for (m in week) {
            val name = m.day.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH)
            row(MarkView(ctx, m.mark), if (m.day == today) ctx.getString(R.string.week_today).replace("{day}", name) else name, CareText.day(m, today))
        }
        if (week.any { it.mark == DayMark.Mark.MISSED || it.mark == DayMark.Mark.PART && it.day < today }) missed()
        back(onBack)
    }
}

/** Past drops from the cloud, by day; without a connection the list as it last was. */
class PastPage(ctx: Context, private val now: ZonedDateTime, onBack: () -> Unit) : TopicPage(ctx, R.string.past) {
    private val list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

    init {
        put(list, top = 4f)
        back(onBack)
    }

    /** [asking]: the server's answer is still on its way. */
    fun show(l: PastList, asking: Boolean) {
        list.removeAllViews()
        fun line(id: Int) = put(Kit.text(context, 26f).apply { text = context.getString(id) }, top = 12f, to = list)
        if (!l.fresh && !asking && l.drops.isNotEmpty()) line(R.string.past_kept)
        if (l.drops.isEmpty()) line(noDrops(l, asking))
        for (day in PastDrops.days(l.drops, now)) {
            put(Kit.title(context, 32f).apply { text = day.label }, top = 24f, to = list)
            for (drop in day.drops) {
                val card = put(Kit.card(context, null), top = 10f, to = list)
                put(Kit.text(context, 32f, 700).apply { text = PastDrops.time(drop, now.zone) }, to = card)
                for (s in PastDrops.lines(drop)) put(Kit.text(context, 26f).apply { text = s }, top = 4f, to = card)
                card.isScreenReaderFocusable = true
            }
        }
    }
}

/** [all] drops in a row (or more rows), the first [done] full. Decorative: the words say it too. */
class DropsView(ctx: Context, private val done: Int, private val all: Int, widthDp: Float) : View(ctx) {
    private val d = Theme.dp(ctx, 1f)
    private val w = widthDp * d
    private val h = w * 64 / 50
    private val gap = w * 0.35f

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun perRow(width: Int) = ((width + gap) / (w + gap)).toInt().coerceAtLeast(1)

    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val width = MeasureSpec.getSize(wSpec)
        val rows = (all + perRow(width) - 1) / perRow(width)
        setMeasuredDimension(width, (rows * h + (rows - 1) * gap).toInt())
    }

    override fun onDraw(c: Canvas) {
        val n = perRow(width)
        for (i in 0 until all) (if (i < done) Drawings.DROP_FULL else Drawings.DROP_EMPTY).draw(c, (i % n) * (w + gap), (i / n) * (h + gap), w, h)
    }
}

/** One day's or dose's mark: its shape says it, not its colour. */
class MarkView(ctx: Context, mark: DayMark.Mark) : View(ctx) {
    private val drawing = Drawings.mark(mark)

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onDraw(c: Canvas) = drawing.draw(c, 0f, 0f, width.toFloat(), height.toFloat())
}

/** Seven marks with their day's first letter; today's is on blue. TalkBack reads the days out. */
class WeekRow(ctx: Context, week: List<DayMark>, today: LocalDate) : LinearLayout(ctx) {
    init {
        val d = Theme.dp(ctx, 1f)
        isBaselineAligned = false
        for (m in week) {
            val cell = LinearLayout(ctx).apply { orientation = VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
            cell.addView(MarkView(ctx, m.mark), LayoutParams((36 * d).toInt(), (36 * d).toInt()))
            cell.addView(Kit.text(ctx, 20f, if (m.day == today) 800 else 600, center = true).apply {
                text = m.day.dayOfWeek.getDisplayName(TextStyle.NARROW, Locale.ENGLISH)
                if (m.day == today) background = Kit.press(Theme.HIGHLIGHT, 0, 12f, ctx)
                setPadding((8 * d).toInt(), (3 * d).toInt(), (8 * d).toInt(), (3 * d).toInt())
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LayoutParams(-2, -2).apply { topMargin = (6 * d).toInt() })
            addView(cell, LayoutParams(0, -2, 1f))
        }
        contentDescription = week.joinToString(". ") { "${it.day.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH)}: ${CareText.day(it, today)}" }
    }
}
