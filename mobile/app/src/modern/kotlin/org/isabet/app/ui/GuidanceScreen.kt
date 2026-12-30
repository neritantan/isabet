package org.isabet.app.ui

import android.content.Context
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import org.isabet.core.ui.AimLook
import org.isabet.core.ui.Backdrop
import org.isabet.core.ui.Screen
import org.isabet.core.ui.ScreenModel
import org.isabet.core.ui.VisionState

/**
 * The guidance screen (docs/android-ui.md, section 4): top padding (44 dp, or
 * the status bar + 12), the message (122 dp), the camera block (flexes), the
 * bottom block (224 dp, 184 below 340 dp of camera), 14 dp gaps, 12 dp sides
 * and bottom plus the navigation bar. Nothing moves between steps.
 * [cameraContent]: the preview (or the gallery's scene).
 *
 * Vision mode, for an audience: a double tap on the camera's top left corner (nothing
 * shows it) hides everything but the camera, which then shows its whole picture with
 * what the models see ([VisionView]). Another one brings the guidance back. The session
 * and the voice go on meanwhile.
 */
class GuidanceScreen(
    ctx: Context, cameraContent: View, private val texts: UiTexts, seen: VisionState = VisionState(), mirror: Boolean = true,
    private val onVision: (Boolean) -> Unit = {}, onDrop: () -> Unit,
) : ViewGroup(ctx) {
    val message = MessageView(ctx)
    val camera = CameraCard(ctx, cameraContent, VisionView(ctx, seen, texts, mirror))
    private val corner = object : View(ctx) {
        private val taps = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true

            override fun onDoubleTap(e: MotionEvent): Boolean {
                vision = !vision
                return true
            }
        }).apply { setIsLongpressEnabled(false) }

        @Suppress("ClickableViewAccessibility") // nothing for TalkBack: it is for whoever presents the app
        override fun onTouchEvent(e: MotionEvent): Boolean = taps.onTouchEvent(e)
    }.apply { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    /** Aligned: from the edges of the whole screen, over everything. */
    private val glow = GlowView(ctx)

    /** Vision mode is on. */
    var vision = false
        set(on) {
            if (field == on) return
            field = on
            camera.showsVision = on
            blocks()
            requestLayout()
            onVision(on)
        }
    private val countdown = CountdownView(ctx)
    private val panel = PanelView(ctx)
    private val button = DropButton(ctx, onDrop)
    private var insetTop = 0
    private var insetBottom = 0
    private var insetLeft = 0
    private var insetRight = 0
    private var model: ScreenModel? = null

    init {
        setBackgroundColor(Theme.LAVENDER)
        for (v in listOf(message, camera, countdown, panel, button, corner, glow)) addView(v)
        countdown.visibility = GONE
        button.visibility = GONE
    }

    fun setInsets(top: Int, bottom: Int, left: Int, right: Int) {
        insetTop = top; insetBottom = bottom; insetLeft = left; insetRight = right
        requestLayout()
    }

    fun show(m: ScreenModel, g: FrameGeometry) {
        val prev = model
        model = m
        if (m.dropSeen) {
            message.showTitle(texts.dropSeen)
        } else if (m.screen == Screen.AIM && m.look == AimLook.ALIGNED) {
            message.showText(texts.squeeze)
        } else {
            message.showText(m.messageId?.let { texts.alert(it, m.move) })
        }
        val clock = m.screen == Screen.COUNTDOWN || m.screen == Screen.TIME_UP
        // the camera keeps running under the countdown (the models need it), only hidden
        if (clock) countdown.show(m.secondsLeft, m.arcsLeft, m.screen == Screen.TIME_UP, texts.seconds(m.secondsLeft), Theme.backdrop(m.backdrop), m.dropSeen)
        if (!clock || vision) camera.show(m, g)
        blocks()
        if (m.screen == Screen.AIM) {
            button.show(m, texts.s(org.isabet.app.R.string.ui_drop), texts.s(org.isabet.app.R.string.ui_drop_description))
        } else {
            panel.show(m, when (m.screen) {
                Screen.PREPARE -> if (m.icon == null) texts.s(org.isabet.app.R.string.ui_measuring) else null // an issue: its icon only
                Screen.COUNTDOWN -> texts.s(org.isabet.app.R.string.ui_listen)
                Screen.TIME_UP -> texts.s(org.isabet.app.R.string.ui_done)
                else -> null
            })
        }
        // spec 7: a longer pulse when time is up; the short ones come with their sounds (pulse)
        if (prev != null && prev.screen != Screen.TIME_UP && m.screen == Screen.TIME_UP) {
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        }
    }

    /** Which blocks show, and the background; in vision mode the camera alone, on navy. */
    private fun blocks() {
        val m = model
        val clock = m != null && (m.screen == Screen.COUNTDOWN || m.screen == Screen.TIME_UP)
        val aiming = m?.screen == Screen.AIM
        fun show(v: View, on: Boolean) { v.visibility = if (on && !vision) VISIBLE else GONE }
        setBackgroundColor(if (vision) Theme.NAVY else Theme.backdrop(m?.backdrop ?: Backdrop.LAVENDER))
        show(message, true)
        show(countdown, clock)
        show(button, aiming)
        show(panel, !aiming)
        glow.on = aiming && m?.look == AimLook.ALIGNED && !vision
    }

    /** A short vibration, for a drop the camera found. */
    fun pulse() {
        performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM)
    }

    private data class Blocks(val top: Int, val msgH: Int, val camH: Int, val bottomH: Int)

    private fun blocks(h: Int): Blocks {
        val d = Theme.dp(context, 1f)
        val top = maxOf((44 * d).toInt(), insetTop + (12 * d).toInt())
        val msg = (122 * d).toInt()
        val gap = (14 * d).toInt()
        val bottomPad = (12 * d).toInt() + insetBottom
        var bh = (224 * d).toInt()
        var cam = h - top - msg - 2 * gap - bh - bottomPad
        if (cam < 340 * d) {
            bh = (184 * d).toInt()
            cam = h - top - msg - 2 * gap - bh - bottomPad
        }
        return Blocks(top, msg, cam.coerceAtLeast(0), bh)
    }

    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val w = MeasureSpec.getSize(wSpec)
        val h = MeasureSpec.getSize(hSpec)
        setMeasuredDimension(w, h)
        val d = Theme.dp(context, 1f)
        val inner = w - 2 * (12 * d).toInt() - insetLeft - insetRight
        val b = blocks(h)
        val touch = (CORNER_DP * d).toInt()
        fun exact(v: View, ww: Int, hh: Int) = v.measure(MeasureSpec.makeMeasureSpec(ww, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(hh, MeasureSpec.EXACTLY))
        exact(corner, touch, touch)
        exact(glow, w, h)
        exact(message, inner, b.msgH)
        if (vision) { // the whole picture, as large as it fits
            val vw = minOf(w - insetLeft - insetRight, camera.pictureWidth(h - insetTop - insetBottom))
            exact(camera, vw, camera.pictureHeight(vw))
        } else {
            exact(camera, inner, b.camH)
        }
        exact(countdown, inner, b.camH)
        exact(panel, inner, b.bottomH)
        exact(button, inner, b.bottomH)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, bt: Int) {
        val d = Theme.dp(context, 1f)
        val side = (12 * d).toInt()
        val x = side + insetLeft
        val gap = (14 * d).toInt()
        val b = blocks(bt - t)
        message.setPadding(side, 0, side, 0)
        message.layout(x, b.top, x + message.measuredWidth, b.top + b.msgH)
        val cy = b.top + b.msgH + gap
        if (vision) {
            val vx = insetLeft + (r - l - insetLeft - insetRight - camera.measuredWidth) / 2
            val vy = insetTop + (bt - t - insetTop - insetBottom - camera.measuredHeight) / 2
            camera.layout(vx, vy, vx + camera.measuredWidth, vy + camera.measuredHeight)
        } else {
            camera.layout(x, cy, x + camera.measuredWidth, cy + b.camH)
        }
        corner.layout(camera.left, camera.top, camera.left + corner.measuredWidth, camera.top + corner.measuredHeight)
        glow.layout(0, 0, r - l, bt - t)
        countdown.layout(x, cy, x + countdown.measuredWidth, cy + b.camH)
        val by = cy + b.camH + gap
        panel.layout(x, by, x + panel.measuredWidth, by + b.bottomH)
        button.layout(x, by, x + button.measuredWidth, by + b.bottomH)
    }

    private companion object {
        /** The corner for the double tap: at least 96 dp. */
        const val CORNER_DP = 120f
    }
}
