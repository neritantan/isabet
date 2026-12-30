package org.isabet.app.ui

import android.content.Context
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Typeface
import org.isabet.core.ui.Backdrop

/** Colours, type and sizes of the modern screen (docs/android-ui.md, sections 2-4). */
object Theme {
    val NAVY = Color.parseColor("#23295E")
    val LAVENDER = Color.parseColor("#DDE3FB")
    val MINT = Color.parseColor("#CDEFDF")
    val PEACH = Color.parseColor("#FCE6D2")
    const val WHITE = Color.WHITE
    val HIGHLIGHT = Color.parseColor("#B9CFF7")
    val MINT_BRIGHT = Color.parseColor("#C6F0DB")
    val MINT_RING = Color.parseColor("#8FD9B6")
    val PEACH_BRIGHT = Color.parseColor("#FFDDBC")
    val DIAL_BLUE = Color.parseColor("#4450A8")
    val DIAL_FILL = Color.parseColor("#E4E8FB")
    val DROP_BLUE = Color.parseColor("#A9C8F3")

    /** The camera's edge while aligned, and while the tip is too close: strong enough to see beside a face. */
    val EDGE_GREEN = Color.parseColor("#2DBE7E")
    val EDGE_ORANGE = Color.parseColor("#F5892B")

    /** The camera block's background while the first frame comes (the design's camera grey). */
    val CAMERA_BG = Color.parseColor("#D5DEE8")

    fun backdrop(b: Backdrop): Int = when (b) {
        Backdrop.LAVENDER -> LAVENDER
        Backdrop.MINT -> MINT
        Backdrop.PEACH -> PEACH
    }

    /** On the camera and countdown screens the system font scale is capped at this (spec section 3). */
    const val CAMERA_FONT_SCALE_MAX = 1.1f

    private val cache = HashMap<String, Typeface>()

    /** Atkinson Hyperlegible Next at [weight] (the bundled variable font). */
    fun text(ctx: Context, weight: Int): Typeface = face(ctx, "fonts/AtkinsonHyperlegibleNext-wght.ttf", weight)

    /** Nunito at [weight], for digits only. */
    fun digits(ctx: Context, weight: Int = 800): Typeface = face(ctx, "fonts/Nunito-wght.ttf", weight)

    private fun face(ctx: Context, path: String, weight: Int): Typeface = synchronized(cache) {
        cache.getOrPut("$path@$weight") {
            Typeface.Builder(ctx.assets, path).setFontVariationSettings("'wght' $weight").setWeight(weight).build()
        }
    }

    /**
     * StaticLayout spacing for a line height of [lh] x the text size (CSS
     * line-height): the font's own line box is replaced, not multiplied.
     */
    fun lineAdd(p: Paint, lh: Float): Float = p.textSize * lh - (p.fontMetrics.descent - p.fontMetrics.ascent)

    fun dp(ctx: Context, v: Float): Float = v * ctx.resources.displayMetrics.density

    /** [sp] in px with the system font scale, capped at [max] (null: not capped). */
    fun sp(ctx: Context, sp: Float, max: Float? = CAMERA_FONT_SCALE_MAX): Float {
        val dm = ctx.resources.displayMetrics
        val scale = ctx.resources.configuration.fontScale.let { if (max == null) it else minOf(it, max) }
        return sp * dm.density * scale
    }

    fun stroke(widthPx: Float, color: Int, dash: FloatArray? = null): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = widthPx
        this.color = color
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        if (dash != null) pathEffect = DashPathEffect(dash, 0f)
    }

    fun fill(color: Int): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        this.color = color
    }
}
