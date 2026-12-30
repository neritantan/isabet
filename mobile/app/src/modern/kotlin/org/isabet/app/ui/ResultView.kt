package org.isabet.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ReplacementSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.isabet.app.R
import org.isabet.core.SessionResult
import org.isabet.core.ui.ResultText

/**
 * The result screen (docs/android-ui.md, 5.7): the calm face with the treated
 * eye circled (the right eye on the right, as in the mirrored preview), the
 * sentence from the real result, the answer card and the cloud line once the
 * cloud has answered. Full system font scale: the content scrolls, "Yeniden
 * başla" stays pinned at the bottom.
 */
class ResultView(ctx: Context, private val texts: UiTexts, onRestart: () -> Unit) : FrameLayout(ctx) {
    private val d = Theme.dp(ctx, 1f)
    private val face = FaceView(ctx)
    private val sentence = text(32f, 600, 1.36f)
    private val card = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private val question = text(27f, 600, 1.25f)
    private val answerIcon = IconView(ctx)
    private val answer = text(72f, 700, 1.05f)
    private val lines = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private val cloudRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    private val cloudIcon = IconView(ctx)
    private val cloudText = text(25f, 600, 1.2f)
    private val button = TextView(ctx)
    private val column = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private val scroll = ScrollView(ctx)

    /** Judged by a model? Not yet on Android: "unsure" then says the app cannot tell yet. */
    var judged = false

    private fun text(sp: Float, weight: Int, lh: Float) = TextView(context).apply {
        setTextColor(Theme.NAVY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        typeface = Theme.text(context, weight)
        includeFontPadding = false
        setLineHeight((sp * lh * resources.displayMetrics.scaledDensity).toInt())
    }

    init {
        setBackgroundColor(Theme.LAVENDER)
        fun lp(w: Int = LinearLayout.LayoutParams.MATCH_PARENT, h: Int = LinearLayout.LayoutParams.WRAP_CONTENT, top: Float = 0f) =
            LinearLayout.LayoutParams(w, h).apply { topMargin = (top * d).toInt() }
        column.addView(face, LinearLayout.LayoutParams((184 * d).toInt(), (140 * d).toInt()).apply { gravity = Gravity.CENTER_HORIZONTAL })
        column.addView(sentence, lp(top = 20f).apply { leftMargin = (8 * d).toInt(); rightMargin = (8 * d).toInt() })
        card.setPadding((22 * d).toInt(), (40 * d).toInt(), (22 * d).toInt(), (40 * d).toInt())
        card.addView(question)
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row.addView(answerIcon, LinearLayout.LayoutParams((62 * d).toInt(), (62 * d).toInt()).apply { rightMargin = (16 * d).toInt() })
        row.addView(answer, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(row, lp(top = 18f))
        card.addView(lines, lp(top = 18f))
        column.addView(card, lp(top = 24f))
        cloudRow.addView(cloudIcon, LinearLayout.LayoutParams((48 * d).toInt(), (36 * d).toInt()).apply { rightMargin = (14 * d).toInt() })
        cloudRow.addView(cloudText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        cloudRow.minimumHeight = (44 * d).toInt()
        column.addView(cloudRow, lp(top = 16f).apply { leftMargin = (10 * d).toInt() })
        scroll.addView(column)
        scroll.isFillViewport = true
        addView(scroll)
        button.apply {
            text = texts.s(R.string.ui_restart)
            setTextColor(Theme.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 36f)
            typeface = Theme.text(context, 700)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply { setColor(Theme.NAVY); cornerRadius = 44 * d }
            setOnClickListener { onRestart() }
        }
        addView(button)
    }

    private var insets = IntArray(4)

    fun setInsets(top: Int, bottom: Int, left: Int, right: Int) {
        insets = intArrayOf(top, bottom, left, right)
        requestLayout()
    }

    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val w = MeasureSpec.getSize(wSpec)
        val h = MeasureSpec.getSize(hSpec)
        val side = (12 * d).toInt()
        val bh = maxOf((104 * d).toInt(), button.paint.fontMetricsInt.let { it.descent - it.ascent } + (32 * d).toInt())
        val inner = w - 2 * side - insets[2] - insets[3]
        button.measure(MeasureSpec.makeMeasureSpec(inner, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(bh, MeasureSpec.EXACTLY))
        val top = maxOf((44 * d).toInt(), insets[0] + side)
        val scrollH = h - top - bh - side - insets[1] - (12 * d).toInt()
        scroll.measure(MeasureSpec.makeMeasureSpec(inner, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(scrollH.coerceAtLeast(0), MeasureSpec.EXACTLY))
        setMeasuredDimension(w, h)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val side = (12 * d).toInt()
        val x = side + insets[2]
        val top = maxOf((44 * d).toInt(), insets[0] + side)
        scroll.layout(x, top, x + scroll.measuredWidth, top + scroll.measuredHeight)
        val by = b - t - side - insets[1] - button.measuredHeight
        button.layout(x, by, x + button.measuredWidth, by + button.measuredHeight)
    }

    fun show(r: SessionResult, cloud: ResultText.Cloud?) {
        val f = ResultText.facts(r)
        face.eye = f.eye
        face.invalidate()
        val sb = SpannableStringBuilder()
        for (s in texts.sentence(f)) {
            val start = sb.length
            sb.append(s.text)
            if (s.highlight) sb.setSpan(Highlight(d), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        sentence.text = sb
        val a = ResultText.answer(r)
        card.background = GradientDrawable().apply {
            cornerRadius = 36 * d
            setColor(when (a) { ResultText.Answer.YES -> Theme.MINT; ResultText.Answer.NO -> Theme.PEACH; else -> Theme.WHITE })
        }
        question.text = texts.s(R.string.result_question)
        answer.text = texts.answer(a)
        val asp = when (a) { ResultText.Answer.YES -> 72f; ResultText.Answer.NO -> 60f; else -> 43f }
        answer.setTextSize(TypedValue.COMPLEX_UNIT_SP, asp)
        answer.setLineHeight((asp * 1.05f * resources.displayMetrics.scaledDensity).toInt())
        answerIcon.drawing = when (a) { ResultText.Answer.YES -> Drawings.ANSWER_YES; ResultText.Answer.NO -> Drawings.ANSWER_NO; else -> Drawings.ANSWER_UNSURE }
        lines.removeAllViews()
        for (line in ResultText.answerLines(a, judged)) {
            val doctor = line == ResultText.Line.ASK_DOCTOR
            lines.addView(text(if (doctor) 25f else 27f, if (doctor) 700 else 600, 1.25f).apply { text = texts.line(line) },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = if (doctor) (12 * d).toInt() else 0 })
        }
        showCloud(cloud)
        scroll.scrollTo(0, 0)
    }

    /** The cloud line, only once the answer has come; none without a key. */
    fun showCloud(c: ResultText.Cloud?) {
        cloudRow.visibility = if (c == null) View.INVISIBLE else View.VISIBLE
        if (c == null) return
        cloudText.text = texts.cloud(c)
        cloudIcon.drawing = when (c) {
            ResultText.Cloud.SAVED -> Drawings.CLOUD_SAVED
            ResultText.Cloud.QUEUED -> Drawings.CLOUD_QUEUED
            ResultText.Cloud.REJECTED -> Drawings.CLOUD_FAILED
        }
        cloudIcon.invalidate()
    }

    /** Words from the data: on the highlight colour, 12 dp corners. */
    private class Highlight(private val d: Float) : ReplacementSpan() {
        private val bg = Theme.fill(Theme.HIGHLIGHT)
        private val pad = 8 * d
        override fun getSize(p: Paint, t: CharSequence, s: Int, e: Int, fm: Paint.FontMetricsInt?): Int {
            fm?.let { p.getFontMetricsInt(it) }
            return (p.measureText(t, s, e) + 2 * pad).toInt()
        }
        override fun draw(c: Canvas, t: CharSequence, s: Int, e: Int, x: Float, top: Int, y: Int, bottom: Int, p: Paint) {
            val fm = p.fontMetrics
            c.drawRoundRect(RectF(x, y + fm.ascent - 2 * d, x + p.measureText(t, s, e) + 2 * pad, y + fm.descent + 2 * d), 12 * d, 12 * d, bg)
            c.drawText(t, s, e, x + pad, y.toFloat(), p)
        }
    }
}

/** A [Drawing] fitted into the view. Decorative. */
class IconView(ctx: Context) : View(ctx) {
    var drawing: Drawing? = null
        set(v) { field = v; invalidate() }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onDraw(c: Canvas) {
        drawing?.draw(c, 0f, 0f, width.toFloat(), height.toFloat())
    }
}

/** The calm face, view box 220 x 168, the treated eye circled ('r': on the right). */
class FaceView(ctx: Context) : View(ctx) {
    var eye: Char? = null
    private val circleR = Drawing(220f, 168f, listOf(Shape("M141 63A27 27 0 1 1 141 117A27 27 0 1 1 141 63Z", Theme.HIGHLIGHT, strokeW = 5f)))
    private val circleL = Drawing(220f, 168f, listOf(Shape("M79 63A27 27 0 1 1 79 117A27 27 0 1 1 79 63Z", Theme.HIGHLIGHT, strokeW = 5f)))
    private val base = Drawing(220f, 168f, Drawings.CALM_FACE_BASE)
    private val features = Drawing(220f, 168f, Drawings.CALM_FACE_FEATURES)

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        base.draw(c, 0f, 0f, w, h)
        when (eye) {
            'r' -> circleR.draw(c, 0f, 0f, w, h)
            'l' -> circleL.draw(c, 0f, 0f, w, h)
        }
        features.draw(c, 0f, 0f, w, h)
    }
}

/** The opening screen (5.1): the drop, the app's name, the sentence and "Başla"; with [onPlan], also the way to a medicine plan. */
class OpeningView(ctx: Context, texts: UiTexts, onPlan: (() -> Unit)? = null, onStart: () -> Unit) : LinearLayout(ctx) {
    private val d = Theme.dp(ctx, 1f)
    val start: TextView

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setBackgroundColor(Theme.LAVENDER)
        fun t(s: String, sp: Float, w: Int, lh: Float) = TextView(ctx).apply {
            text = s
            setTextColor(Theme.NAVY)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, Theme.sp(ctx, sp))
            typeface = Theme.text(ctx, w)
            setLineHeight((Theme.sp(ctx, sp) * lh).toInt())
            gravity = Gravity.CENTER
            includeFontPadding = false
        }
        addView(View(ctx), LayoutParams(1, 0, 1f))
        addView(IconView(ctx).apply { drawing = Drawings.OPENING_DROP }, LayoutParams((190 * d).toInt(), (236 * d).toInt()))
        addView(t(texts.s(R.string.app_name), 68f, 800, 1.0f), LayoutParams(-1, -2).apply { topMargin = (24 * d).toInt() })
        addView(t(texts.s(R.string.ui_opening), 32f, 600, 1.25f), LayoutParams(-1, -2).apply { topMargin = (28 * d).toInt() })
        addView(View(ctx), LayoutParams(1, 0, 1f))
        start = t(texts.s(R.string.ui_start), 64f, 700, 1.2f).apply {
            setTextColor(Theme.WHITE)
            background = GradientDrawable().apply { setColor(Theme.NAVY); cornerRadius = 48 * d }
            setOnClickListener { onStart() }
        }
        addView(start, LayoutParams(-1, ((if (onPlan == null) 224 else 170) * d).toInt()))
        if (onPlan != null) addView(Kit.calmButton(ctx, ctx.getString(R.string.plan_add), onClick = onPlan), LayoutParams(-1, -2).apply { topMargin = (12 * d).toInt() })
    }

    fun setInsets(top: Int, bottom: Int, left: Int, right: Int) {
        val side = (12 * d).toInt()
        setPadding(side + left, maxOf((44 * d).toInt(), top + side), side + right, side + bottom)
    }
}
