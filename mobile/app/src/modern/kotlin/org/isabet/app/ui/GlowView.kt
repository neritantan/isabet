package org.isabet.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.view.View

/**
 * A bright green glow from the four edges of the phone's screen, fading inwards, while
 * the tip trips no aim rule. It lies over everything and takes no touches.
 *
 * Cheap: the four gradients are made once per size, and [on] only moves the view's
 * opacity, so nothing is drawn again. It does not pulse; AimDisplay's hold keeps a
 * trembling hand from switching it.
 */
class GlowView(ctx: Context) : View(ctx) {
    private val depth = Theme.dp(ctx, DEPTH_DP)
    private val paints = Array(4) { Paint().apply { isDither = true } }

    init {
        alpha = 0f
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    var on = false
        set(v) {
            if (field == v) return
            field = v
            animate().alpha(if (v) 1f else 0f).setDuration(FADE_MS)
        }

    /** The opacity goes into the paints: no layer of the whole screen. */
    override fun hasOverlappingRendering() = false

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        // strong at the very edge, then softly out
        val at = FloatArray(STEPS + 1) { it / STEPS.toFloat() }
        val colors = IntArray(STEPS + 1) { i ->
            val left = 1 - at[i]
            Color.argb((255 * EDGE_ALPHA * left * left * left).toInt(), Color.red(Theme.GLOW), Color.green(Theme.GLOW), Color.blue(Theme.GLOW))
        }
        fun edge(x0: Float, y0: Float, x1: Float, y1: Float) = LinearGradient(x0, y0, x1, y1, colors, at, Shader.TileMode.CLAMP)
        paints[0].shader = edge(0f, 0f, depth, 0f)
        paints[1].shader = edge(w.toFloat(), 0f, w - depth, 0f)
        paints[2].shader = edge(0f, 0f, 0f, depth)
        paints[3].shader = edge(0f, h.toFloat(), 0f, h - depth)
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        c.drawRect(0f, 0f, depth, h, paints[0])
        c.drawRect(w - depth, 0f, w, h, paints[1])
        c.drawRect(0f, 0f, w, depth, paints[2])
        c.drawRect(0f, h - depth, w, h, paints[3])
    }

    companion object {
        const val FADE_MS = 200L
        private const val DEPTH_DP = 72f
        private const val EDGE_ALPHA = 0.95f
        private const val STEPS = 12
    }
}
