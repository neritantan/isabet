package org.isabet.app.ui

import android.content.Context
import android.graphics.Canvas
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.View
import org.isabet.core.ui.Warnings

/**
 * The message block (122 dp): one warning, left-aligned and vertically
 * centred, or "Hizada" over "Damlatabilirsin". Font scale capped (camera
 * screens); a text that still does not fit is made smaller until it does.
 */
class MessageView(ctx: Context) : View(ctx) {
    private var text: String? = null
    private var aligned = false
    private val main = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply { color = Theme.NAVY }
    private val sub = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply { color = Theme.NAVY }
    private var layouts: List<StaticLayout> = emptyList()

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO // the clip says it (spec 7)
    }

    /** A warning text (from alerts.json), or none. */
    fun showText(t: String?) {
        if (t == text && !aligned) return
        text = t
        aligned = false
        relayout()
    }

    private var alignedText: Pair<String, String?> = "" to null

    /** "Hizada" over "Damlatabilirsin", in the screen's language; or a large title alone. */
    fun showAligned(title: String, sub: String? = null) {
        if (aligned && alignedText == title to sub) return
        alignedText = title to sub
        aligned = true
        text = null
        relayout()
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) = relayout()

    private fun layout(t: String, p: TextPaint, w: Int, spacing: Float): StaticLayout =
        StaticLayout.Builder.obtain(t, 0, t.length, p, w).setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(Theme.lineAdd(p, spacing), 1f).setIncludePad(false).setBreakStrategy(Layout.BREAK_STRATEGY_BALANCED).build()

    private fun relayout() {
        val w = width - paddingLeft - paddingRight
        if (w <= 0) return
        val c = context
        layouts = if (aligned) {
            main.typeface = Theme.text(c, 700)
            sub.typeface = Theme.text(c, 600)
            var k = 1f
            var ls: List<StaticLayout>
            do {
                main.textSize = Theme.sp(c, 58f) * k
                sub.textSize = Theme.sp(c, 33f) * k
                ls = listOfNotNull(layout(alignedText.first, main, w, 1.0f), alignedText.second?.let { layout(it, sub, w, 1.22f) })
                k -= 0.05f
            } while ((ls.sumOf { it.height } > height || ls[0].lineCount > 1) && k > 0.5f)
            ls
        } else {
            val t = text ?: ""
            main.typeface = Theme.text(c, 600)
            var size = Theme.sp(c, Warnings.textSp(t))
            var l: StaticLayout
            do {
                main.textSize = size
                l = layout(t, main, w, 1.22f)
                size *= 0.95f
            } while (l.height > height && size > Theme.sp(c, 16f, null))
            listOf(l)
        }
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val total = layouts.sumOf { it.height }
        c.save()
        c.translate(paddingLeft.toFloat(), (height - total) / 2f)
        for (l in layouts) {
            l.draw(c)
            c.translate(0f, l.height.toFloat())
        }
        c.restore()
    }
}
