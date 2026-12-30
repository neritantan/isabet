package org.isabet.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.view.View
import androidx.core.graphics.PathParser
import org.isabet.app.R
import org.isabet.core.ui.Appear
import org.isabet.core.ui.CharLine
import org.isabet.core.ui.VisionState
import org.isabet.core.ui.VisionState.Companion.FACE_LINES
import org.isabet.core.ui.VisionState.Companion.LEFT_EYE
import org.isabet.core.ui.VisionState.Companion.LEFT_IRIS
import org.isabet.core.ui.VisionState.Companion.RIGHT_EYE
import org.isabet.core.ui.VisionState.Companion.RIGHT_IRIS
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Vision mode's drawing over the whole camera picture: the face's points and lines, both
 * eyes, boxes around bottle and tip, and the drop the camera found, with small labels,
 * and a few numbers at the top right (docs/android-ui.md). It draws itself [HZ] times a second at most and
 * only what [VisionState] calls fresh. Nothing is made anew while drawing, and the
 * points go to the canvas in one call. The view covers the picture exactly; [mirror]:
 * the picture is mirrored, as the preview is (the gallery's scenes already are).
 */
class VisionView(ctx: Context, private val state: VisionState, texts: UiTexts, private val mirror: Boolean = true) : View(ctx) {
    private val d = Theme.dp(ctx, 1f)
    private val seen = VisionState.Seen()

    private val dots = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; strokeWidth = 2.2f * d; strokeCap = Paint.Cap.ROUND; alpha = 215 }
    private val white = Theme.stroke(2.5f * d, Color.WHITE)
    private val whiteLine = Theme.stroke(1.5f * d, Color.WHITE)
    private val cyan = Theme.stroke(2f * d, CYAN)
    private val yellow = Theme.stroke(5f * d, YELLOW)
    private val yellowLine = Theme.stroke(1.5f * d, YELLOW)
    private val pink = Theme.stroke(2.5f * d, PINK)
    private val green = Theme.stroke(3f * d, GREEN)
    private val greenFill = Theme.fill(GREEN)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Theme.text(ctx, 700); textSize = 14 * d }

    /** Under every text, so that it can be read on any picture. */
    private val under = Paint(text).apply { style = Paint.Style.STROKE; strokeWidth = 3.5f * d; strokeJoin = Paint.Join.ROUND; color = Color.argb(190, 0, 0, 0) }

    private val dropPath = PathParser.createPathFromPathData("M0 -12C0 -12 9 -1 9 5A9 8.5 0 0 1 -9 5C-9 -1 0 -12 0 -12Z")
    private val xy = FloatArray(2 * VisionState.MAX_POINTS)
    private val lines = FloatArray(2 * FACE_LINES.size)
    private val outline = FloatArray(4 * LEFT_EYE.size)
    private val corners = FloatArray(32)
    private val line = CharLine()

    private val faceIn = Appear(FACE_MS)
    private val bottleIn = Appear(BOTTLE_MS)

    private val tFace = texts.s(R.string.vision_face)
    private val tLeft = texts.s(R.string.vision_left_eye) + " "
    private val tRight = texts.s(R.string.vision_right_eye) + " "
    private val tBottle = texts.s(R.string.vision_bottle) + " "
    private val tTip = texts.s(R.string.vision_tip) + " "
    private val tDrop = texts.dropSeen
    private val nTip = texts.s(R.string.vision_n_tip) + " "
    private val nEye = texts.s(R.string.vision_n_to_eye) + " "
    private val nYes = texts.s(R.string.vision_n_drop_yes) + " "
    private val nNo = texts.s(R.string.vision_n_drop_no)

    private var running = false
    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            invalidate()
            postDelayed(this, PERIOD_MS)
        }
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** From now on it draws; everything appears once more. */
    fun start() {
        if (running) return
        running = true
        faceIn.reset()
        bottleIn.reset()
        post(tick)
    }

    fun stop() {
        running = false
        removeCallbacks(tick)
    }

    override fun onDetachedFromWindow() {
        stop()
        super.onDetachedFromWindow()
    }

    private fun x(share: Float) = (if (mirror) 1 - share else share) * width
    private fun y(share: Float) = share * height

    override fun onDraw(c: Canvas) {
        val now = SystemClock.elapsedRealtimeNanos()
        state.read(now, seen)
        val s = seen
        val f = faceIn.at(now, s.face)
        if (s.face) face(c, s, f)
        val b = bottleIn.at(now, s.bottle)
        if (s.bottle) bottle(c, s, b)
        if (s.tip) tip(c, s)
        if (s.dropShown && s.dropPlaced) drop(c, s)
        numbers(c, s)
    }

    private fun face(c: Canvas, s: VisionState.Seen, shown: Float) {
        var x1 = Float.MAX_VALUE
        var y1 = Float.MAX_VALUE
        var x2 = -Float.MAX_VALUE
        var y2 = -Float.MAX_VALUE
        for (i in 0 until s.n) {
            val px = x(s.points[2 * i])
            val py = y(s.points[2 * i + 1])
            if (px < x1) x1 = px
            if (px > x2) x2 = px
            if (py < y1) y1 = py
            if (py > y2) y2 = py
        }
        // from the forehead down to the chin
        val down = if (shown < 1f) y1 + (y2 - y1) * shown else Float.MAX_VALUE
        var n = 0
        for (i in 0 until s.n) {
            val py = y(s.points[2 * i + 1])
            if (py > down) continue
            xy[n++] = x(s.points[2 * i])
            xy[n++] = py
        }
        c.drawPoints(xy, 0, n, dots)
        faceLines(c, s, down)
        val pad = 14 * d
        corners(c, x1 - pad, y1 - pad, x2 + pad, y2 + pad, 22 * d, white)
        label(c, line.clear().add(tFace), x1 - pad, y1 - pad - 7 * d, Color.WHITE, Paint.Align.LEFT)
        if (shown < 0.6f) return
        eye(c, s, LEFT_EYE, LEFT_IRIS, tLeft, s.openL, left = true)
        eye(c, s, RIGHT_EYE, RIGHT_IRIS, tRight, s.openR, left = false)
    }

    /** Outline, eyebrows and lips, as far as the points have appeared. */
    private fun faceLines(c: Canvas, s: VisionState.Seen, down: Float) {
        var n = 0
        for (i in FACE_LINES.indices step 2) {
            val a = FACE_LINES[i]
            val b = FACE_LINES[i + 1]
            if (a >= s.n || b >= s.n) continue
            val ay = y(s.points[2 * a + 1])
            val by = y(s.points[2 * b + 1])
            if (ay > down || by > down) continue
            lines[n++] = x(s.points[2 * a])
            lines[n++] = ay
            lines[n++] = x(s.points[2 * b])
            lines[n++] = by
        }
        c.drawLines(lines, 0, n, whiteLine)
    }

    /** [left]: the user's own left eye, which a mirror shows on the left; its label runs outwards. */
    private fun eye(c: Canvas, s: VisionState.Seen, around: IntArray, iris: IntArray, name: String, open: Float, left: Boolean) {
        if (s.n <= maxOf(iris[4], around[0])) return
        var top = Float.MAX_VALUE
        for (i in around.indices) {
            val a = around[i]
            val b = around[(i + 1) % around.size]
            val ay = y(s.points[2 * a + 1])
            outline[4 * i] = x(s.points[2 * a])
            outline[4 * i + 1] = ay
            outline[4 * i + 2] = x(s.points[2 * b])
            outline[4 * i + 3] = y(s.points[2 * b + 1])
            if (ay < top) top = ay
        }
        c.drawLines(outline, cyan)
        val cx = x(s.points[2 * iris[0]])
        val cy = y(s.points[2 * iris[0] + 1])
        var r = 0f
        for (i in 1..4) r += hypot(x(s.points[2 * iris[i]]) - cx, y(s.points[2 * iris[i] + 1]) - cy) / 4
        c.drawCircle(cx, cy, r, cyan)
        label(c, line.clear().add(name).percent(open), cx + (if (left) 16 else -16) * d, top - 12 * d, CYAN, if (left) Paint.Align.RIGHT else Paint.Align.LEFT)
    }

    private fun bottle(c: Canvas, s: VisionState.Seen, shown: Float) {
        val b = s.bottleBox
        val out = (1 - shown) * 28 * d // the box comes from outside
        val x1 = minOf(x(b[0]), x(b[2])) - out
        val x2 = maxOf(x(b[0]), x(b[2])) + out
        val y1 = y(b[1]) - out
        val y2 = y(b[3]) + out
        c.drawRect(x1, y1, x2, y2, yellowLine)
        corners(c, x1, y1, x2, y2, minOf(20 * d, (x2 - x1) / 3), yellow)
        line.clear().add(tBottle).percent(b[4])
        // above the box, or beside it when the box begins at the top of the picture
        if (y1 > 24 * d) label(c, line, x1, y1 - 7 * d, YELLOW, Paint.Align.LEFT) else label(c, line, x1 - 7 * d, 26 * d, YELLOW, Paint.Align.RIGHT)
    }

    private fun tip(c: Canvas, s: VisionState.Seen) {
        val b = s.tipBox
        val px = (x(b[0]) + x(b[2])) / 2
        val py = (y(b[1]) + y(b[3])) / 2
        // the model's box, but large enough to see
        val rx = maxOf(abs(x(b[2]) - x(b[0])) / 2, TIP_MIN_DP / 2 * d)
        val ry = maxOf((y(b[3]) - y(b[1])) / 2, TIP_MIN_DP / 2 * d)
        c.drawRect(px - rx, py - ry, px + rx, py + ry, pink)
        label(c, line.clear().add(tTip).percent(b[4]), px + rx + 6 * d, py + 5 * d, PINK, Paint.Align.LEFT)
    }

    private fun drop(c: Canvas, s: VisionState.Seen) {
        val px = x(s.dropX)
        val py = y(s.dropY)
        val fall = 46 * d
        c.drawLine(px, py + 4 * d, px, py + fall - 16 * d, green)
        c.save()
        c.translate(px, py + fall)
        c.scale(d, d)
        c.drawPath(dropPath, greenFill)
        c.restore()
        label(c, line.clear().add(tDrop), px - 10 * d, py + fall / 2, GREEN, Paint.Align.RIGHT) // clear of the labels of tip and eyes
    }

    private fun numbers(c: Canvas, s: VisionState.Seen) {
        val right = width - 14 * d
        var at = 26 * d
        val row = 19 * d
        line.clear().add(nTip)
        if (s.tip) line.add(s.tipPxX).add(", ").add(s.tipPxY) else line.add('-')
        label(c, line, right, at, Color.WHITE, Paint.Align.RIGHT)
        at += row
        line.clear().add(nEye)
        if (s.toEyeMm >= 0) line.add(s.toEyeMm).add(" mm") else line.add('-')
        label(c, line, right, at, Color.WHITE, Paint.Align.RIGHT)
        at += row
        line.clear()
        if (s.dropFound) line.add(nYes).add(s.dropMs).add(" ms") else line.add(nNo)
        label(c, line, right, at, if (s.dropFound) GREEN else Color.WHITE, Paint.Align.RIGHT)
        at += row
        label(c, line.clear().add(s.fps).add(" fps"), right, at, Color.WHITE, Paint.Align.RIGHT)
    }

    private fun label(c: Canvas, l: CharLine, x: Float, y: Float, color: Int, align: Paint.Align) {
        under.textAlign = align
        text.textAlign = align
        text.color = color
        // kept inside the picture
        val w = text.measureText(l.chars, 0, l.length)
        val edge = 6 * d
        val at = if (align == Paint.Align.LEFT) x.coerceAtMost(width - edge - w).coerceAtLeast(edge) else x.coerceAtLeast(edge + w).coerceAtMost(width - edge)
        c.drawText(l.chars, 0, l.length, at, y, under)
        c.drawText(l.chars, 0, l.length, at, y, text)
    }

    /** The four corners of a box, each [len] long. */
    private fun corners(c: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, len: Float, p: Paint) {
        var i = 0
        for (k in 0 until 4) {
            val px = if (k % 2 == 0) x1 else x2
            val py = if (k < 2) y1 else y2
            val dx = if (k % 2 == 0) len else -len
            val dy = if (k < 2) len else -len
            corners[i++] = px; corners[i++] = py; corners[i++] = px + dx; corners[i++] = py
            corners[i++] = px; corners[i++] = py; corners[i++] = px; corners[i++] = py + dy
        }
        c.drawLines(corners, p)
    }

    companion object {
        /** Drawings a second, at most. */
        const val HZ = 15
        const val PERIOD_MS = 1000L / HZ + 1
        const val FACE_MS = 500L
        const val BOTTLE_MS = 250L
        private const val TIP_MIN_DP = 14f
        val CYAN = Color.parseColor("#4DE8FF")
        val YELLOW = Color.parseColor("#FFD93B")
        val PINK = Color.parseColor("#FF5FA8")
        val GREEN = Color.parseColor("#4BE38A")
    }
}
