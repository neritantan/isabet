package org.isabet.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import org.isabet.core.Box

/**
 * Draws over the preview: the eye outlines and iris centres of the last
 * [FaceFrame], the bottle box and the tip, and "face not visible" when the face
 * is lost (the speed numbers are in MainActivity's status bar). Everything is
 * in the NOT mirrored session frame's pixels; the front camera preview is shown
 * mirrored, so x is flipped here, for display only.
 *
 * Nothing stale is drawn: the eyes and the tip only while their frame is at
 * most [staleNs] older than the newest camera frame ([tick]); a newer "no tip"
 * clears the tip at once (ANDROID.md section 7: never keep an old tip on screen).
 */
class OverlayView(context: Context, private val staleNs: Long) : View(context) {
    private class TipShown(val tip: Box?, val bottle: Box?, val tNs: Long)

    @Volatile private var frame: FaceFrame? = null
    @Volatile private var marker: Box? = null
    @Volatile private var tip: TipShown? = null
    @Volatile private var size: Pair<Int, Int>? = null
    @Volatile private var newestNs = Long.MIN_VALUE
    @Volatile private var lastFaceNs = Long.MIN_VALUE

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.GREEN; style = Paint.Style.STROKE; strokeWidth = 3f
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.RED }
    private val tipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.MAGENTA; style = Paint.Style.STROKE; strokeWidth = 5f
    }
    private val tipDot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.MAGENTA }
    private val bottlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.YELLOW; style = Paint.Style.STROKE; strokeWidth = 2f
    }
    private val lostPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 64f; textAlign = Paint.Align.CENTER; isFakeBoldText = true
    }
    private val lostBack = Paint().apply { color = 0xCCB00020.toInt() }

    /** A MediaPipe frame; [marker]: the fake-marker tip box (fake-marker mode only). */
    fun show(frame: FaceFrame, marker: Box? = null) {
        this.frame = frame
        this.marker = marker
        size = frame.width to frame.height
        if (frame.points != null) lastFaceNs = maxOf(lastFaceNs, frame.tNs)
        tick(frame.tNs)
    }

    /** The model's result for the frame at [tNs] (session frame pixels, [w] x [h]); null tip = nothing to draw. */
    fun showTip(tip: Box?, bottle: Box?, tNs: Long, w: Int, h: Int) {
        val cur = this.tip
        if (cur == null || tNs >= cur.tNs) this.tip = TipShown(tip, bottle, tNs)
        size = w to h
        tick(tNs)
    }

    /** The newest camera frame time; redraws so stale things disappear even when no result comes. */
    fun tick(tNs: Long) {
        if (tNs > newestNs) newestNs = tNs
        postInvalidate()
    }

    /** Time of the last onDraw, ms (UI thread; the canvas work only). */
    @Volatile var lastDrawMs = 0.0
        private set

    override fun onDraw(canvas: Canvas) {
        val t0 = System.nanoTime()
        drawOverlay(canvas)
        lastDrawMs = (System.nanoTime() - t0) / 1e6
    }

    private fun fresh(tNs: Long) = newestNs - tNs <= staleNs

    private fun drawOverlay(canvas: Canvas) {
        val (fw, fh) = size ?: return
        // The preview is FIT_CENTER with the same aspect ratio as the analysis image.
        val scale = minOf(width / fw.toFloat(), height / fh.toFloat())
        val ox = (width - fw * scale) / 2
        val oy = (height - fh * scale) / 2
        fun sx(x: Double) = ox + (fw - x.toFloat()) * scale // mirrored for display
        fun sy(y: Double) = oy + y.toFloat() * scale
        val f = frame
        val pts = f?.points
        if (f != null && pts != null && fresh(f.tNs)) {
            fun x(i: Int) = ox + (1f - pts[2 * i]) * fw * scale
            fun y(i: Int) = oy + pts[2 * i + 1] * fh * scale
            for (eye in EYES) {
                val path = Path()
                eye.forEachIndexed { k, i -> if (k == 0) path.moveTo(x(i), y(i)) else path.lineTo(x(i), y(i)) }
                path.close()
                canvas.drawPath(path, line)
            }
            if (pts.size >= 2 * 478) for (i in IRIS_CENTRES) canvas.drawCircle(x(i), y(i), 7f, dot)
        }
        if (f != null && fresh(f.tNs)) marker?.let { b ->
            canvas.drawRect(sx(b.x2), sy(b.y1), sx(b.x1), sy(b.y2), tipPaint)
        }
        tip?.takeIf { fresh(it.tNs) }?.let { t ->
            t.bottle?.let { b -> canvas.drawRect(sx(b.x2), sy(b.y1), sx(b.x1), sy(b.y2), bottlePaint) }
            t.tip?.let { b ->
                val c = b.centre
                canvas.drawRect(sx(b.x2), sy(b.y1), sx(b.x1), sy(b.y2), tipPaint)
                canvas.drawCircle(sx(c.x), sy(c.y), 9f, tipDot)
            }
        }
        if (newestNs != Long.MIN_VALUE && newestNs - lastFaceNs > staleNs) {
            val y = oy + 160f
            canvas.drawRect(0f, y - 80f, width.toFloat(), y + 30f, lostBack)
            canvas.drawText(FACE_LOST_TEXT, width / 2f, y, lostPaint)
        }
    }

    companion object {
        /** Eye contours of the MediaPipe face mesh (same as the PC side). */
        val EYES = listOf(
            intArrayOf(33, 7, 163, 144, 145, 153, 154, 155, 133, 173, 157, 158, 159, 160, 161, 246),
            intArrayOf(263, 249, 390, 373, 374, 380, 381, 382, 362, 398, 384, 385, 386, 387, 388, 466),
        )

        /** measures/landmarks.py RIGHT_IRIS_CENTER, LEFT_IRIS_CENTER. */
        val IRIS_CENTRES = intArrayOf(468, 473)

        /** On-screen text (the app's UI language, as the other screen texts). */
        const val FACE_LOST_TEXT = "YÜZ GÖRÜNMÜYOR"
    }
}
