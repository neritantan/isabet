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
 * centred, or a short title in large letters. Font scale capped (camera
 * screens); a text that still does not fit is made smaller until it does.
 */
class MessageView(ctx: Context) : View(ctx) {
    private var text: String? = null
    private var title = false
    private val main = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply { color = Theme.NAVY }
    private var layout: StaticLayout? = null

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO // the clip says it (spec 7)
    }

    /** A warning text (from alerts.json), or none. */
    fun showText(t: String?) {
        if (t == text && !title) return
        text = t
        title = false
        relayout()
    }

    /** One line in large letters: "Drop detected". */
    fun showTitle(t: String) {
        if (t == text && title) return
        text = t
        title = true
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
        val t = text ?: ""
        layout = if (title) {
            main.typeface = Theme.text(c, 700)
            var k = 1f
            var l: StaticLayout
            do {
                main.textSize = Theme.sp(c, 58f) * k
                l = layout(t, main, w, 1.0f)
                k -= 0.05f
            } while ((l.height > height || l.lineCount > 1) && k > 0.5f)
            l
        } else {
            main.typeface = Theme.text(c, 600)
            var size = Theme.sp(c, Warnings.textSp(t))
            var l: StaticLayout
            do {
                main.textSize = size
                l = layout(t, main, w, 1.22f)
                size *= 0.95f
            } while (l.height > height && size > Theme.sp(c, 16f, null))
            l
        }
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val l = layout ?: return
        c.save()
        c.translate(paddingLeft.toFloat(), (height - l.height) / 2f)
        l.draw(c)
        c.restore()
    }
}
