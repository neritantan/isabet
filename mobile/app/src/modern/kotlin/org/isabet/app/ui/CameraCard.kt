package org.isabet.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.PointF
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import org.isabet.core.ui.AimLook
import org.isabet.core.ui.Crop
import org.isabet.core.ui.Dial
import org.isabet.core.ui.ScreenModel
import kotlin.math.cos
import kotlin.math.sin

/**
 * Where things are in the camera frame, in its own pixels ([frameW] x [frameH],
 * unmirrored unless [mirrored] is false: the gallery's scenes already are).
 */
data class FrameGeometry(
    val frameW: Int,
    val frameH: Int,
    val mirror: Boolean,
    /** The ring's eye, or null. */
    val eye: PointF? = null,
    /** Half the eye's width (corner to corner), px. */
    val eyeHalfW: Float = 0f,
    val tipCentre: PointF? = null,
    val tipTop: Float? = null,
)

/**
 * The camera block: [content] (the camera preview, or the gallery's scene)
 * scaled to the block's width at the frame's aspect, cropped by the block
 * (rounded corners, 36 dp), centred, or moved up to keep the bottle tip in
 * ([Crop]); over it the guides: the face oval and the ring on the eye with
 * its arrow or check. Only the picture is cropped; the models see every frame whole.
 */
class CameraCard(ctx: Context, private val content: View, private val vision: VisionView) : ViewGroup(ctx) {
    private val overlay = Overlay(ctx)

    /**
     * Vision mode: the whole picture without rounded corners, and [vision]'s drawing in
     * place of the guides. The block must then have the picture's shape.
     */
    var showsVision = false
        set(on) {
            if (field == on) return
            field = on
            overlay.visibility = if (on) GONE else VISIBLE
            vision.visibility = if (on) VISIBLE else GONE
            if (on) vision.start() else vision.stop()
            top = Float.NaN // the crop starts afresh
            invalidateOutline()
        }
    private var geo = FrameGeometry(720, 1280, true)
    private var model: ScreenModel? = null
    private var top = Float.NaN

    init {
        setBackgroundColor(Theme.CAMERA_BG)
        addView(content)
        addView(overlay)
        addView(vision)
        vision.visibility = GONE
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, if (showsVision) 0f else Theme.dp(context, 36f))
        }
    }

    private val previewH: Float get() = width * geo.frameH / geo.frameW.toFloat()

    /** The whole picture's height at the width [w], and its width at the height [h]. */
    fun pictureHeight(w: Int): Int = (w * geo.frameH / geo.frameW.toFloat()).toInt()
    fun pictureWidth(h: Int): Int = (h * geo.frameW / geo.frameH.toFloat()).toInt()

    fun show(m: ScreenModel, g: FrameGeometry) {
        val sizeChanged = g.frameW != geo.frameW || g.frameH != geo.frameH
        model = m
        geo = g
        if (showsVision) {
            if (sizeChanged) requestLayout()
            return
        }
        // the crop: only aiming and placement move it, and smoothly
        val s = width / g.frameW.toFloat()
        val margin = Theme.dp(context, 24f)
        val want = Crop.top(previewH.toDouble(), height.toDouble(), g.eye?.let { it.y * s }?.toDouble(),
            g.tipTop?.let { it * s }?.toDouble(), margin.toDouble()).toFloat()
        val next = if (top.isNaN() || sizeChanged) want else top + (want - top) * 0.25f
        if (sizeChanged) requestLayout()
        if (kotlin.math.abs(next - top) >= 0.5f || top.isNaN()) {
            top = next
            content.translationY = -top
        }
        overlay.invalidate()
    }

    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val w = MeasureSpec.getSize(wSpec)
        val h = MeasureSpec.getSize(hSpec)
        setMeasuredDimension(w, h)
        val ph = pictureHeight(w)
        content.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(ph, MeasureSpec.EXACTLY))
        overlay.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
        vision.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        content.layout(0, 0, r - l, content.measuredHeight)
        overlay.layout(0, 0, r - l, b - t)
        vision.layout(0, 0, r - l, b - t)
        if (top.isNaN()) {
            top = ((content.measuredHeight - (b - t)) / 2f).coerceAtLeast(0f)
            content.translationY = -top
        }
    }

    private companion object {
        const val EDGE_FADE_MS = 250f
        const val EDGE_LINE_DP = 5f

        /** From the edge inwards. */
        val EDGE_ALPHA = intArrayOf(255, 190, 125, 70, 30)
    }

    /** A frame point in this block's px. */
    private fun map(p: PointF): PointF {
        val s = width / geo.frameW.toFloat()
        val x = if (geo.mirror) (geo.frameW - p.x) * s else p.x * s
        return PointF(x, p.y * s - top)
    }

    private inner class Overlay(ctx: Context) : View(ctx) {
        private val d = Theme.dp(ctx, 1f)
        private val under = Theme.stroke(13 * d, Theme.NAVY)
        private val over = Theme.stroke(7 * d, Theme.WHITE)
        private val dashUnder = Theme.stroke(13 * d, Theme.NAVY, floatArrayOf(26 * d, 26 * d))
        private val dashOver = Theme.stroke(7 * d, Theme.WHITE, floatArrayOf(26 * d, 26 * d))
        private val ringDash = Theme.stroke(7 * d, Theme.WHITE, floatArrayOf(20 * d, 16 * d))
        private val p = Theme.stroke(1f, Theme.NAVY)
        private val badge = Theme.fill(Theme.NAVY)
        private val path = android.graphics.Path()

        private val edge = Theme.stroke(EDGE_LINE_DP * d, Theme.EDGE_GREEN)
        private var edgeColor = 0
        private var edgeSince = 0L

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        /**
         * The camera's edge: green while aligned, orange while the tip is too close.
         * It fades in once, in [EDGE_FADE_MS], and then stays as it is. A few
         * half-transparent lines inside each other, no blur.
         */
        private fun edge(c: Canvas, look: AimLook) {
            val color = when (look) {
                AimLook.ALIGNED -> Theme.EDGE_GREEN
                AimLook.TOO_CLOSE -> Theme.EDGE_ORANGE
                else -> 0
            }
            val now = android.os.SystemClock.uptimeMillis()
            if (color != edgeColor) {
                edgeColor = color
                edgeSince = now
            }
            if (color == 0) return
            val p = ((now - edgeSince) / EDGE_FADE_MS).coerceIn(0f, 1f)
            val shown = p * p * (3 - 2 * p)
            edge.color = color
            for (i in EDGE_ALPHA.indices) {
                edge.alpha = (EDGE_ALPHA[i] * shown).toInt()
                val at = (i + 0.5f) * EDGE_LINE_DP * d
                val r = (36 * d - at).coerceAtLeast(0f)
                c.drawRoundRect(at, at, width - at, height - at, r, r, edge)
            }
            if (p < 1f) postInvalidateOnAnimation()
        }

        override fun onDraw(c: Canvas) {
            val m = model ?: return
            val w = width.toFloat()
            val h = height.toFloat()
            edge(c, if (m.screen == org.isabet.core.ui.Screen.AIM) m.look else AimLook.NEUTRAL)
            when (m.screen) {
                org.isabet.core.ui.Screen.PREPARE -> oval(c, w, h, 0.567f, 0.374f, m.ovalDashed)
                else -> if (m.ovalDashed) oval(c, w, h, 0.499f, 0.328f, true)
            }
            if (m.screen == org.isabet.core.ui.Screen.PREPARE) return
            val eye = geo.eye?.takeIf { m.ringEye != null } ?: return
            val e = map(eye)
            val s = width / geo.frameW.toFloat()
            val r = (1.6f * geo.eyeHalfW * s).coerceIn(28 * d, 90 * d)
            val k = r / (46 * d) // the design's strokes are for r = 46
            when (m.look) {
                AimLook.ALIGNED -> {
                    ring(c, e, r * 47 / 46, 19 * d * k, Theme.NAVY, 12 * d * k, Theme.MINT_BRIGHT, null)
                    val bx = e.x + 39 * d * k
                    val by = e.y + 40 * d * k
                    badge.color = Theme.NAVY
                    c.drawCircle(bx, by, 23 * d * k, badge)
                    p.color = Theme.MINT_BRIGHT; p.strokeWidth = 4 * d * k; p.pathEffect = null
                    c.drawCircle(bx, by, 23 * d * k, p)
                    path.reset()
                    path.moveTo(bx - 11 * d * k, by); path.lineTo(bx - 3 * d * k, by + 8 * d * k); path.lineTo(bx + 11 * d * k, by - 8 * d * k)
                    p.color = Theme.WHITE; p.strokeWidth = 6 * d * k
                    c.drawPath(path, p)
                }
                AimLook.TOO_CLOSE -> {
                    ring(c, e, r, 11 * d * k, Theme.NAVY, 5 * d * k, Theme.PEACH_BRIGHT, null)
                    // up arrow beside the ring, on the side towards the middle of the picture
                    val x = if (e.x > w / 2) e.x - r - 25 * d else e.x + r + 25 * d
                    arrow(c, x, e.y - 22 * d, x, e.y - 86 * d, 18 * d, 9 * d, 20 * d)
                }
                AimLook.NOT_ALIGNED, AimLook.NEUTRAL -> {
                    under.strokeWidth = 13 * d * k
                    c.drawCircle(e.x, e.y, r, under)
                    ringDash.strokeWidth = 7 * d * k
                    c.drawCircle(e.x, e.y, r, ringDash)
                    val dir = m.arrow
                    val tip = geo.tipCentre
                    if (m.look == AimLook.NOT_ALIGNED && dir != null && tip != null) {
                        // next to the tip, pointing (8 ways) towards the eye
                        val t = map(tip)
                        val a = dir * Math.PI / 4
                        val ux = cos(a).toFloat()
                        val uy = sin(a).toFloat()
                        val len = 52 * d
                        val sx = (t.x - ux * 10 * d).coerceIn(30 * d, w - 30 * d)
                        val sy = (t.y - uy * 10 * d).coerceIn(30 * d, h - 30 * d)
                        arrow(c, sx, sy, sx + ux * len, sy + uy * len, 17 * d, 9 * d, 17 * d)
                    }
                }
                AimLook.FACE_LOST -> {}
            }
        }

        private fun oval(c: Canvas, w: Float, h: Float, cyF: Float, rxF: Float, dashed: Boolean) {
            val rx = w * rxF
            val ry = minOf(rx * 194f / 146f, h * 0.47f)
            val cy = h * cyF
            val r = android.graphics.RectF(w / 2 - rx, cy - ry, w / 2 + rx, cy + ry)
            c.drawOval(r, if (dashed) dashUnder else under)
            c.drawOval(r, if (dashed) dashOver else over)
        }

        private fun ring(c: Canvas, e: PointF, r: Float, uw: Float, uc: Int, ow: Float, oc: Int, dash: FloatArray?) {
            p.pathEffect = null
            p.color = uc; p.strokeWidth = uw
            c.drawCircle(e.x, e.y, r, p)
            p.color = oc; p.strokeWidth = ow
            p.pathEffect = dash?.let { android.graphics.DashPathEffect(it, 0f) }
            c.drawCircle(e.x, e.y, r, p)
            p.pathEffect = null
        }

        /** Navy-under-white arrow from (x0, y0) to (x1, y1), head [head] long. */
        private fun arrow(c: Canvas, x0: Float, y0: Float, x1: Float, y1: Float, uw: Float, ow: Float, head: Float) {
            val a = kotlin.math.atan2(y1 - y0, x1 - x0)
            path.reset()
            path.moveTo(x0, y0); path.lineTo(x1, y1)
            for (s in listOf(-1, 1)) {
                val b = a + Math.PI + s * Math.PI / 4
                path.moveTo(x1 + (cos(b) * head * 1.41f).toFloat(), y1 + (sin(b) * head * 1.41f).toFloat())
                path.lineTo(x1, y1)
            }
            p.pathEffect = null
            p.color = Theme.NAVY; p.strokeWidth = uw
            c.drawPath(path, p)
            p.color = Theme.WHITE; p.strokeWidth = ow
            c.drawPath(path, p)
        }
    }
}
