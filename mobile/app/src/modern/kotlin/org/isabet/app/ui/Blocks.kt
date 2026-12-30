package org.isabet.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import org.isabet.core.ui.AimLook
import org.isabet.core.ui.Dial
import org.isabet.core.ui.Screen
import org.isabet.core.ui.ScreenModel
import org.isabet.core.ui.WarningIcon
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** A centred one-paragraph text, capped font scale. */
internal fun centred(t: String, p: TextPaint, w: Int): StaticLayout =
    StaticLayout.Builder.obtain(t, 0, t.length, p, w.coerceAtLeast(1)).setAlignment(Layout.Alignment.ALIGN_CENTER)
        .setLineSpacing(Theme.lineAdd(p, 1.2f), 1f).setIncludePad(false).build()

/**
 * The bottom block when it is not a button: a white panel (radius 48 dp) with
 * the warning icon (160 dp), the five preparation drops with "Ölçü alıyorum",
 * or an icon (112 dp) with a word (countdown, time up). Decorative: the
 * message and the voice say the same.
 */
class PanelView(ctx: Context) : View(ctx) {
    private var model: ScreenModel? = null
    private var word: String? = null
    private val bg = Theme.fill(Theme.WHITE)
    private val text = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply { color = Theme.NAVY }
    private val r = RectF()

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun show(m: ScreenModel, word: String?) {
        if (m == model && word == this.word) return
        model = m
        this.word = word
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val m = model ?: return
        val d = Theme.dp(context, 1f)
        r.set(0f, 0f, width.toFloat(), height.toFloat())
        c.drawRoundRect(r, 48 * d, 48 * d, bg)
        val k = (height / (224 * d)).coerceAtMost(1f) // the 184 dp block on short screens
        text.typeface = Theme.text(context, 700)
        text.textSize = Theme.sp(context, 36f) * k
        val w = word
        when {
            m.screen == Screen.PREPARE && m.icon == null -> {
                val dw = 46 * d * k
                val dh = 58 * d * k
                val gap = 14 * d * k
                val l = centred(w ?: "", text, width - (48 * d).toInt())
                val total = dh + gap + l.height
                var x = (width - (5 * dw + 4 * gap)) / 2
                val y = (height - total) / 2
                for (i in 0 until 5) {
                    (if (i < m.drops) Drawings.DROP_FULL else Drawings.DROP_EMPTY).draw(c, x, y, dw, dh)
                    x += dw + gap
                }
                c.save(); c.translate(24 * d, y + dh + gap); l.draw(c); c.restore()
            }
            w != null -> {
                val s = 112 * d * k
                val gap = 14 * d * k
                val l = centred(w, text, width - (48 * d).toInt())
                val y = (height - (s + gap + l.height)) / 2
                m.icon?.let { Drawings.ICONS[it]?.draw(c, (width - s) / 2, y, s, s) }
                c.save(); c.translate(24 * d, y + s + gap); l.draw(c); c.restore()
            }
            else -> {
                val s = minOf(160 * d, height - 32 * d)
                m.icon?.let { Drawings.ICONS[it]?.draw(c, (width - s) / 2, (height - s) / 2, s, s) }
            }
        }
    }
}

/**
 * The DAMLA button: the whole bottom block while aiming. Counts on touch-down
 * (a trembling finger slides), ignores repeats for [DEBOUNCE_MS], vibrates
 * shortly. White with a 5 dp navy border, or navy when aligned. In it the dial
 * (view box 320 x 168 at 267 x 140 dp) or, the face lost, its icon.
 */
class DropButton(ctx: Context, private val onDrop: () -> Unit) : View(ctx) {
    private var model: ScreenModel? = null
    private var label = ""
    private var lastPress = Long.MIN_VALUE / 2
    private val d = Theme.dp(ctx, 1f)
    private val bg = Theme.fill(Theme.WHITE)
    private val border = Theme.stroke(5 * d, Theme.NAVY)
    private val text = TextPaint(TextPaint.ANTI_ALIAS_FLAG)
    private val fill = Theme.fill(Theme.NAVY)
    private val line = Theme.stroke(1f, Theme.NAVY)
    private val path = Path()
    private val r = RectF()
    private val dropPath = androidx.core.graphics.PathParser.createPathFromPathData(
        "M0 -34C0 -34 27 -3 27 13A27 25 0 0 1 -27 13C-27 -3 0 -34 0 -34Z",
    )

    init {
        isClickable = true
        isFocusable = true
    }

    fun show(m: ScreenModel, label: String, description: String) {
        contentDescription = description
        if (m == model && label == this.label) return
        model = m
        this.label = label
        invalidate()
    }

    @Suppress("ClickableViewAccessibility") // performClick is TalkBack's way in; touch counts on down
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) press()
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        press()
        return true
    }

    private fun press() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastPress < DEBOUNCE_MS) return
        lastPress = now
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        onDrop()
    }

    override fun onDraw(c: Canvas) {
        val m = model ?: return
        val aligned = m.look == AimLook.ALIGNED
        r.set(2.5f * d, 2.5f * d, width - 2.5f * d, height - 2.5f * d)
        bg.color = if (aligned) Theme.NAVY else Theme.WHITE
        c.drawRoundRect(r, 48 * d, 48 * d, bg)
        if (!aligned) c.drawRoundRect(r, 48 * d, 48 * d, border)
        text.typeface = Theme.text(context, 700)
        text.color = if (aligned) Theme.WHITE else Theme.NAVY
        text.textSize = Theme.sp(context, 52f)
        val l = centred(label, text, width - (32 * d).toInt())
        val gap = 4 * d
        var dw = 267 * d
        var dh = 140 * d
        val room = height - 24 * d - gap - l.height
        if (dh > room) { dw *= room / dh; dh = room }
        val y = (height - (dh + gap + l.height)) / 2
        val x = (width - dw) / 2
        if (m.look == AimLook.FACE_LOST) {
            val s = minOf(dh, 112 * d)
            Drawings.ICONS[WarningIcon.FACE_MISSING]!!.draw(c, (width - s) / 2, y + (dh - s) / 2, s, s)
        } else {
            c.save()
            c.translate(x, y)
            c.scale(dw / Dial.W.toFloat(), dh / Dial.H.toFloat())
            dial(c, m)
            c.restore()
        }
        c.save(); c.translate(16 * d, y + dh + gap); l.draw(c); c.restore()
    }

    /** In the view box's units. */
    private fun dial(c: Canvas, m: ScreenModel) {
        val cx = Dial.CX.toFloat()
        val cy = Dial.CY.toFloat()
        fun stroke(w: Float, col: Int, dash: FloatArray? = null) {
            line.strokeWidth = w; line.color = col
            line.pathEffect = dash?.let { android.graphics.DashPathEffect(it, 0f) }
        }
        fun drop(x: Float, y: Float, s: Float, fillC: Int, strokeW: Float?) {
            c.save(); c.translate(x, y); c.scale(s, s)
            fill.color = fillC
            c.drawPath(dropPath, fill)
            if (strokeW != null) { stroke(strokeW, Theme.NAVY); c.drawPath(dropPath, line) }
            c.restore()
        }
        when (m.look) {
            AimLook.ALIGNED -> {
                fill.color = Theme.NAVY
                c.drawCircle(cx, cy, 72f, fill)
                stroke(10f, Theme.MINT_BRIGHT); c.drawCircle(cx, cy, 72f, line)
                drop(160f, 82f, 1.25f, Theme.MINT_BRIGHT, null)
                path.reset(); path.moveTo(145f, 90f); path.lineTo(156f, 101f); path.lineTo(177f, 78f)
                stroke(8f, Theme.NAVY); c.drawPath(path, line)
            }
            AimLook.TOO_CLOSE -> {
                drop(160f, 81f, 2f, Theme.PEACH_BRIGHT, 2.6f)
                stroke(6f, Theme.NAVY, floatArrayOf(11f, 10f)); c.drawCircle(160f, 98f, 32f, line)
                path.reset(); path.moveTo(272f, 124f); path.lineTo(272f, 52f)
                path.moveTo(248f, 76f); path.lineTo(272f, 50f); path.lineTo(296f, 76f)
                stroke(11f, Theme.NAVY); c.drawPath(path, line)
            }
            else -> {
                fill.color = Theme.DIAL_FILL
                c.drawCircle(cx, cy, Dial.R.toFloat(), fill)
                stroke(7f, Theme.DIAL_BLUE, floatArrayOf(16f, 13f)); c.drawCircle(cx, cy, Dial.R.toFloat(), line)
                fill.color = Theme.DIAL_BLUE
                c.drawCircle(cx, cy, 9f, fill)
                val p = m.dial
                if (m.look == AimLook.NOT_ALIGNED && p != null) {
                    val x = p.first.toFloat()
                    val y = p.second.toFloat()
                    drop(x, y, 1f, Theme.DROP_BLUE, 5f)
                    val dir = m.arrow
                    val dist = hypot(cx - x, cy - y)
                    if (dir != null && dist > 60f) {
                        val a = dir * Math.PI / 4
                        val ux = cos(a).toFloat()
                        val uy = sin(a).toFloat()
                        val len = minOf(44f, dist - 52f)
                        val sx = x + ux * 40f
                        val sy = y + uy * 40f
                        val ex = sx + ux * len
                        val ey = sy + uy * len
                        path.reset(); path.moveTo(sx, sy); path.lineTo(ex, ey)
                        for (s in listOf(-1, 1)) {
                            val b = a + Math.PI + s * Math.PI / 4
                            path.moveTo(ex + (cos(b) * 22.6).toFloat(), ey + (sin(b) * 22.6).toFloat()); path.lineTo(ex, ey)
                        }
                        stroke(9f, Theme.NAVY); c.drawPath(path, line)
                    }
                } else {
                    // no fresh tip: the bottle in the ring, nothing about the aim
                    Drawings.BOTTLE_ONLY.draw(c, cx - 44f, cy - 44f, 88f, 88f)
                }
            }
        }
    }

    companion object {
        const val DEBOUNCE_MS = 1000L
    }
}

/**
 * The countdown ring (366 dp, in the camera's place): ten arcs of 24° with 12°
 * gaps, r 158, stroke 28. Solid navy: still to go; white in a navy outline:
 * gone. Time up: all mintRing with a large check. The camera found the drop: a
 * larger check alone, without the ring. Redrawn when a second turns.
 */
class CountdownView(ctx: Context) : View(ctx) {
    private var secondsLeft = -1
    private var arcsLeft = -1
    private var done = false
    private var seen = false
    private var word = ""
    private val navy = Theme.stroke(28f, Theme.NAVY)
    private val inner = Theme.stroke(18f, Theme.WHITE)
    private val disc = Theme.fill(Theme.MINT_RING)
    private val digit = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply { color = Theme.NAVY; textAlign = android.graphics.Paint.Align.CENTER }
    private val small = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply { color = Theme.NAVY; textAlign = android.graphics.Paint.Align.CENTER }
    private val r = RectF()

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun show(secondsLeft: Int, arcsLeft: Int, done: Boolean, word: String, background: Int, seen: Boolean = false) {
        setBackgroundColor(background) // no camera picture under the countdown (the camera runs on)
        if (secondsLeft == this.secondsLeft && arcsLeft == this.arcsLeft && done == this.done && word == this.word && seen == this.seen) return
        this.seen = seen
        this.secondsLeft = secondsLeft
        this.arcsLeft = arcsLeft
        this.done = done
        this.word = word
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val d = Theme.dp(context, 1f)
        val size = minOf(width.toFloat(), height.toFloat(), 366 * d)
        val k = size / 366f // view box 366
        c.save()
        c.translate((width - size) / 2, (height - size) / 2)
        c.scale(k, k)
        if (seen) {
            c.drawCircle(183f, 183f, 158f, disc)
            Drawings.BIG_CHECK.draw(c, 183f - 125f, 183f - 125f, 250f, 250f)
            c.restore()
            return
        }
        r.set(183f - 158f, 183f - 158f, 183f + 158f, 183f + 158f)
        inner.color = if (done) Theme.MINT_RING else Theme.WHITE
        for (i in 0 until 10) {
            val start = -84f + 36f * i
            c.drawArc(r, start, 24f, false, navy)
            if (done || i >= arcsLeft) c.drawArc(r, start, 24f, false, inner)
        }
        if (done) {
            Drawings.BIG_CHECK.draw(c, 183f - 85f, 183f - 85f, 170f, 170f)
        } else {
            val scale = minOf(context.resources.configuration.fontScale, Theme.CAMERA_FONT_SCALE_MAX)
            digit.typeface = Theme.digits(context)
            digit.textSize = 170f * scale
            small.typeface = Theme.text(context, 700)
            small.textSize = 36f * scale
            val fm = digit.fontMetrics
            val digitH = 170f * scale * 0.95f
            val total = digitH + 36f * scale * 1.1f
            val top = 183f - total / 2
            // the digit's cap height centred in its 0.95 line box
            val base = top + digitH / 2 - (fm.ascent + fm.descent) / 2 * 0.72f
            c.drawText(secondsLeft.toString(), 183f, base, digit)
            c.drawText(word, 183f, top + digitH + 36f * scale * 0.95f, small)
        }
        c.restore()
    }
}
