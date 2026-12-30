package org.isabet.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.RectF
import android.view.View
import android.widget.TextView
import org.isabet.app.R
import org.isabet.core.plan.Eye
import org.isabet.core.plan.PlanText
import org.isabet.core.plan.PlannedDose
import org.isabet.core.plan.Today
import java.time.LocalDate

/** Today without a plan: the opening screen as it was, and the way to a plan. */
class WelcomePage(ctx: Context, texts: UiTexts, onStart: () -> Unit, onPlan: () -> Unit) : Page(ctx) {
    init {
        spring()
        put(IconView(ctx).apply { drawing = Drawings.OPENING_DROP }, w = 133f, h = 165f)
        put(Kit.title(ctx, 60f, center = true).apply { text = texts.s(R.string.app_name) }, top = 20f)
        put(Kit.text(ctx, 30f, center = true).apply { text = texts.s(R.string.ui_opening) }, top = 20f)
        spring()
        put(Kit.mainButton(ctx, texts.s(R.string.ui_start), sp = 60f, minH = 170f, onClick = onStart), top = 20f)
        put(Kit.calmButton(ctx, ctx.getString(R.string.plan_add), onClick = onPlan), top = 12f)
    }
}

/**
 * Today with a plan: a dose whose time has come, the wait for the next one, or a finished
 * day. Whole minutes only. [onStart]: at once, for a due dose; [onEarly]: before its time.
 */
class TodayPage(ctx: Context, private val onStart: () -> Unit, private val onEarly: () -> Unit) : Page(ctx) {
    private enum class Kind { DUE, WAITING, OVER }

    private var kind: Kind? = null
    private lateinit var headline: TextView
    private lateinit var line: TextView
    private var time: TextView? = null
    private var name: TextView? = null
    private var face: FaceView? = null
    private var ring: WaitView? = null
    private var icon: IconView? = null

    private fun s(id: Int) = context.getString(id)

    fun show(t: Today, today: LocalDate) {
        when (t) {
            is Today.Due -> {
                build(Kind.DUE)
                Kit.set(headline, PlanText.due(t.lateMin) ?: s(R.string.today_now))
                face!!.show(t.planned.dose.eye)
                Kit.set(line, PlanText.eye(t.planned.dose.eye))
                Kit.set(time!!, PlanText.clock(t.planned.dose.at.toLocalTime()))
                Kit.set(name!!, t.planned.name)
            }
            is Today.Waiting -> {
                build(Kind.WAITING)
                ring!!.progress = t.progress
                Kit.set(headline, PlanText.span(t.leftMin))
                Kit.set(line, s(R.string.today_next).replace("{dose}", next(t.planned, today)))
                Kit.set(name!!, t.planned.name)
            }
            is Today.Over -> {
                build(Kind.OVER)
                icon!!.drawing = if (t.end == Today.End.ALL_DONE) Drawings.DISC_CHECK else Drawings.CLOCK
                Kit.set(headline, s(when (t.end) {
                    Today.End.ALL_DONE -> R.string.today_all_done
                    Today.End.SOME_MISSED -> R.string.today_some_missed
                    Today.End.NO_DOSES -> R.string.today_no_doses
                }))
                Kit.set(line, t.next?.let { s(R.string.today_then).replace("{time}", PlanText.time(it.dose.at, today)) })
            }
            Today.NoPlan -> error("the opening screen")
        }
    }

    private fun next(p: PlannedDose, today: LocalDate) = listOfNotNull(PlanText.eye(p.dose.eye), PlanText.time(p.dose.at, today)).joinToString(", ")

    /** The views of this kind of day, once: a refresh only changes their texts. */
    private fun build(k: Kind) {
        if (k == kind) return
        kind = k
        column.removeAllViews()
        scrollTo(0, 0)
        val ctx = context
        time = null; name = null; face = null; ring = null; icon = null
        when (k) {
            Kind.DUE -> {
                headline = put(Kit.title(ctx, 44f, center = true), top = 12f)
                spring()
                face = put(FaceView(ctx), top = 16f, w = 250f, h = 191f)
                line = put(Kit.text(ctx, 42f, 700, center = true), top = 18f)
                time = put(Kit.text(ctx, 42f, 700, center = true), top = 4f)
                name = put(Kit.text(ctx, 28f, center = true), top = 10f)
                spring()
                put(Kit.mainButton(ctx, s(R.string.today_start), sp = 60f, minH = 170f, onClick = onStart), top = 20f)
            }
            Kind.WAITING -> {
                spring()
                ring = put(WaitView(ctx), top = 8f, w = 250f, h = 250f)
                headline = put(Kit.title(ctx, 56f, center = true), top = 24f)
                line = put(Kit.text(ctx, 32f, center = true), top = 14f)
                name = put(Kit.text(ctx, 28f, center = true), top = 8f)
                spring()
                put(Kit.calmButton(ctx, s(R.string.today_early), onClick = onEarly), top = 20f)
            }
            Kind.OVER -> {
                spring()
                icon = put(IconView(ctx), w = 170f, h = 170f)
                headline = put(Kit.title(ctx, 48f, center = true), top = 28f)
                line = put(Kit.text(ctx, 32f, center = true), top = 16f)
                spring()
                put(Kit.calmButton(ctx, s(R.string.today_early), onClick = onEarly), top = 20f)
            }
        }
    }
}

/** 'r' and 'l' as the drawing knows them: the user's own, as in a mirror. */
fun FaceView.show(e: Eye?) {
    eye = when (e) { Eye.RIGHT -> 'r'; Eye.LEFT -> 'l'; null -> null }
    invalidate()
}

/** A clock in a ring that fills until the next dose. Decorative: the text says the time. */
class WaitView(ctx: Context) : View(ctx) {
    private val d = Theme.dp(ctx, 1f)
    private val track = Theme.stroke(20 * d, Theme.WHITE)
    private val fill = Theme.stroke(20 * d, Theme.NAVY)
    private val box = RectF()

    var progress = 0f
        set(v) {
            if (field == v) return
            field = v
            invalidate()
        }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val r = minOf(w, h) / 2 - 10 * d
        box.set(w / 2 - r, h / 2 - r, w / 2 + r, h / 2 + r)
        c.drawOval(box, track)
        if (progress > 0) c.drawArc(box, -90f, 360 * progress, false, fill)
        val s = r * 1.15f
        Drawings.CLOCK.draw(c, w / 2 - s / 2, h / 2 - s / 2, s, s)
    }
}
