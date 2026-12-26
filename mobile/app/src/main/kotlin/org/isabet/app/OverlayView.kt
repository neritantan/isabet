package org.isabet.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View

/**
 * Draws the eye outlines and iris centres of the last [FaceFrame] over the preview
 * (the speed numbers are in MainActivity's status bar). Landmarks come from the NOT mirrored image; the front
 * camera preview is shown mirrored, so x is flipped here, for display only.
 */
class OverlayView(context: Context) : View(context) {
    private var frame: FaceFrame? = null
    private var tip: org.isabet.core.Box? = null

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.GREEN; style = Paint.Style.STROKE; strokeWidth = 3f
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.RED }

    private val tipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.MAGENTA; style = Paint.Style.STROKE; strokeWidth = 5f
    }

    /** `tip` in pixels of the frame (not mirrored), or null. */
    fun show(frame: FaceFrame, tip: org.isabet.core.Box? = null) {
        this.frame = frame
        this.tip = tip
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

    private fun drawOverlay(canvas: Canvas) {
        val f = frame ?: return
        // The preview is FIT_CENTER with the same aspect ratio as the analysis image.
        val scale = minOf(width / f.width.toFloat(), height / f.height.toFloat())
        val ox = (width - f.width * scale) / 2
        val oy = (height - f.height * scale) / 2
        val pts = f.points
        if (pts != null) {
            fun x(i: Int) = ox + (1f - pts[2 * i]) * f.width * scale // mirrored for display
            fun y(i: Int) = oy + pts[2 * i + 1] * f.height * scale
            for (eye in EYES) {
                val path = Path()
                eye.forEachIndexed { k, i -> if (k == 0) path.moveTo(x(i), y(i)) else path.lineTo(x(i), y(i)) }
                path.close()
                canvas.drawPath(path, line)
            }
            if (pts.size >= 2 * 478) for (i in IRIS_CENTRES) canvas.drawCircle(x(i), y(i), 7f, dot)
        }
        tip?.let { b -> // mirrored for display, as the landmarks
            canvas.drawRect(ox + (f.width - b.x2.toFloat()) * scale, oy + b.y1.toFloat() * scale,
                ox + (f.width - b.x1.toFloat()) * scale, oy + b.y2.toFloat() * scale, tipPaint)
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
    }
}
