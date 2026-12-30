package org.isabet.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import org.isabet.app.R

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
