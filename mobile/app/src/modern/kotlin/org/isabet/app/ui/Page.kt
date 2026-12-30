package org.isabet.app.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * A screen around the session. Everything, buttons too, is in one column: with room to
 * spare the [spring] pushes the buttons down, with a large system font the column grows and
 * scrolls, so nothing is ever cut or covered. Full system font scale.
 */
open class Page(ctx: Context) : ScrollView(ctx) {
    protected val d = Theme.dp(ctx, 1f)
    protected val column = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

    init {
        setBackgroundColor(Theme.LAVENDER)
        isFillViewport = true
        val side = (SIDE_DP * d).toInt()
        column.setPadding(side, 0, side, 0)
        addView(column, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        setInsets(0, 0, 0, 0)
    }

    fun setInsets(top: Int, bottom: Int, left: Int, right: Int) {
        val edge = (12 * d).toInt()
        setPadding(left, maxOf((44 * d).toInt(), top + edge), right, bottom + edge)
    }

    /** Adds [v] with [top] dp above it; [w] and [h] in dp, null: as wide as the page, as high as it needs. */
    protected fun <T : View> put(v: T, top: Float = 0f, w: Float? = null, h: Float? = null, to: LinearLayout = column): T {
        to.addView(v, LinearLayout.LayoutParams(w?.let { (it * d).toInt() } ?: -1, h?.let { (it * d).toInt() } ?: -2).apply {
            topMargin = (top * d).toInt()
            gravity = Gravity.CENTER_HORIZONTAL
        })
        return v
    }

    /** Takes the room that is left. */
    protected fun spring() {
        column.addView(View(context), LinearLayout.LayoutParams(1, 0, 1f))
    }

    companion object {
        const val SIDE_DP = 16f
    }
}

/** The parts of a [Page], in the session's colours and type. */
object Kit {
    /** At least this high (and wide): a hand that trembles, an eye that sees badly. */
    const val MIN_BUTTON_DP = 64f

    fun text(ctx: Context, sp: Float, weight: Int = 600, center: Boolean = false, lh: Float = 1.25f): TextView = TextView(ctx).apply {
        setTextColor(Theme.NAVY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        typeface = Theme.text(ctx, weight)
        includeFontPadding = false
        setLineHeight((textSize * lh).toInt())
        gravity = if (center) Gravity.CENTER else Gravity.START
    }

    /** A page's or a card's heading, for TalkBack too. */
    fun title(ctx: Context, sp: Float, center: Boolean = false): TextView = text(ctx, sp, 700, center, 1.15f).apply { isAccessibilityHeading = true }

    /** The one thing to do here: navy. */
    fun mainButton(ctx: Context, label: String, sp: Float = 36f, minH: Float = 104f, onClick: () -> Unit): TextView =
        button(ctx, label, sp, minH, Theme.WHITE, 700, press(Theme.NAVY, 0, 44f, ctx), onClick)

    /** Another choice: white with a navy edge. */
    fun calmButton(ctx: Context, label: String, sp: Float = 28f, minH: Float = 76f, onClick: () -> Unit): TextView =
        button(ctx, label, sp, minH, Theme.NAVY, 700, press(Theme.WHITE, Theme.NAVY, 36f, ctx), onClick)

    /** Back and Skip: words only, but as large to the finger as any other. */
    fun quietButton(ctx: Context, label: String, sp: Float = 26f, onClick: () -> Unit): TextView =
        button(ctx, label, sp, MIN_BUTTON_DP, Theme.NAVY, 600, press(Color.TRANSPARENT, 0, 32f, ctx), onClick).apply { paintFlags = paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG }

    /** One of a few answers; the [chosen] one is blue with a check, and TalkBack says so. */
    fun choiceButton(ctx: Context, label: String, chosen: Boolean, sp: Float = 34f, minH: Float = 88f, onClick: () -> Unit): TextView =
        button(ctx, label, sp, minH, Theme.NAVY, 700, press(Theme.WHITE, Theme.NAVY, 36f, ctx), onClick).also { choose(it, label, chosen) }

    fun choose(b: TextView, label: String, chosen: Boolean) {
        b.background = press(if (chosen) Theme.HIGHLIGHT else Theme.WHITE, Theme.NAVY, 36f, b.context)
        b.text = if (chosen) "✓\u00A0$label" else label
        b.contentDescription = if (chosen) "$label, ${b.context.getString(org.isabet.app.R.string.chosen)}" else label
    }

    /** A white card with lines of text; the whole card is the button. */
    fun card(ctx: Context, onClick: (() -> Unit)?): LinearLayout = LinearLayout(ctx).apply {
        val d = Theme.dp(ctx, 1f)
        orientation = LinearLayout.VERTICAL
        setPadding((22 * d).toInt(), (20 * d).toInt(), (22 * d).toInt(), (20 * d).toInt())
        minimumHeight = (MIN_BUTTON_DP * d).toInt()
        background = press(Theme.WHITE, 0, 32f, ctx)
        if (onClick != null) asButton(this, onClick)
    }

    private fun button(ctx: Context, label: String, sp: Float, minH: Float, color: Int, weight: Int, bg: Drawable, onClick: () -> Unit) =
        text(ctx, sp, weight, center = true, lh = 1.15f).apply {
            text = label
            setTextColor(color)
            background = bg
            val d = Theme.dp(ctx, 1f)
            minimumHeight = (minH * d).toInt()
            setPadding((18 * d).toInt(), (12 * d).toInt(), (18 * d).toInt(), (12 * d).toInt())
            asButton(this, onClick)
        }

    /** A filled shape that shows the press; [edge] 0: no edge. */
    fun press(fill: Int, edge: Int, radius: Float, ctx: Context): Drawable {
        val d = Theme.dp(ctx, 1f)
        fun shape(color: Int) = GradientDrawable().apply { setColor(color); cornerRadius = radius * d }
        val ripple = if (fill == Theme.NAVY) 0x40FFFFFF else 0x2623295E
        return RippleDrawable(ColorStateList.valueOf(ripple), shape(fill).apply { if (edge != 0) setStroke((4 * d).toInt(), edge) }, shape(Color.WHITE))
    }

    /** A tap does [onClick], and TalkBack says "button". Never a long press or a swipe. */
    fun asButton(v: View, onClick: () -> Unit) {
        v.setOnClickListener { onClick() }
        v.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Button::class.java.name
            }
        }
    }

    /** Sets the text only if it is new: a refresh then says nothing twice in TalkBack. */
    fun set(v: TextView, s: String?) {
        v.visibility = if (s == null) View.GONE else View.VISIBLE
        val t = s?.let(::together)
        if (t != null && v.text.toString() != t) v.text = t
    }

    /** Keeps "3 h ago" and "Right eye, 21:00" on one line where they fit on one. */
    fun together(s: String): String = s
        .replace(Regex("(\\d) (h|min|days?)\\b"), "$1\u00A0$2").replace(Regex("\\b(h|min|days?) (ago|\\d)"), "$1\u00A0$2")
        .replace(Regex("(Right|Left) eye, "), "$1\u00A0eye,\u00A0").replace(Regex("(day|tomorrow) (\\d\\d:)"), "$1\u00A0$2")
}

/** One question with two answers; [main] is the large one: what does no harm if it is pressed by mistake. */
class AskPage(ctx: Context, question: String, main: String, other: String, onMain: () -> Unit, onOther: () -> Unit) : Page(ctx) {
    init {
        spring()
        // each sentence on its own line
        put(Kit.title(ctx, 38f).apply { text = Kit.together(question).replace(". ", ".\n"); setLineHeight((textSize * 1.3f).toInt()) })
        spring()
        put(Kit.mainButton(ctx, main, onClick = onMain), top = 24f)
        put(Kit.calmButton(ctx, other, sp = 32f, minH = 88f, onClick = onOther), top = 14f)
    }
}
