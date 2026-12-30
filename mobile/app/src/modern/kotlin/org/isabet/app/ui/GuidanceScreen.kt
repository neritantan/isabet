package org.isabet.app.ui

import android.content.Context
import android.view.View
import android.view.ViewGroup
import org.isabet.core.ui.Screen
import org.isabet.core.ui.ScreenModel

/**
 * The guidance screen (docs/android-ui.md, section 4): top padding (44 dp, or
 * the status bar + 12), the message (122 dp), the camera block (flexes), the
 * bottom block (224 dp, 184 below 340 dp of camera), 14 dp gaps, 12 dp sides
 * and bottom plus the navigation bar. Nothing moves between steps.
 * [cameraContent]: the preview (or the gallery's scene).
 */
class GuidanceScreen(ctx: Context, cameraContent: View, private val texts: UiTexts, onDrop: () -> Unit) : ViewGroup(ctx) {
    val message = MessageView(ctx)
    val camera = CameraCard(ctx, cameraContent)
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
        for (v in listOf(message, camera, countdown, panel, button)) addView(v)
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
        setBackgroundColor(Theme.backdrop(m.backdrop))
        if (m.messageId == null && m.screen == Screen.AIM && m.look == org.isabet.core.ui.AimLook.ALIGNED) {
            message.showAligned(texts.aligned, texts.alignedSub)
        } else if (m.dropSeen) {
            message.showAligned(texts.dropSeen)
        } else {
            message.showText(m.messageId?.let { texts.alert(it, m.move) })
        }
        val clock = m.screen == Screen.COUNTDOWN || m.screen == Screen.TIME_UP
        // the camera keeps running under the countdown (the models need it), only hidden
        countdown.visibility = if (clock) VISIBLE else GONE
        if (clock) countdown.show(m.secondsLeft, m.arcsLeft, m.screen == Screen.TIME_UP, texts.seconds(m.secondsLeft), Theme.backdrop(m.backdrop), m.dropSeen)
        else camera.show(m, g)
        val aiming = m.screen == Screen.AIM
        button.visibility = if (aiming) VISIBLE else GONE
        panel.visibility = if (aiming) GONE else VISIBLE
        if (aiming) {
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

    /** A short vibration, with the sound for "aligned" and for a drop the camera found. */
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
        fun exact(v: View, ww: Int, hh: Int) = v.measure(MeasureSpec.makeMeasureSpec(ww, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(hh, MeasureSpec.EXACTLY))
        exact(message, inner, b.msgH)
        exact(camera, inner, b.camH)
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
        camera.layout(x, cy, x + camera.measuredWidth, cy + b.camH)
        countdown.layout(x, cy, x + countdown.measuredWidth, cy + b.camH)
        val by = cy + b.camH + gap
        panel.layout(x, by, x + panel.measuredWidth, by + b.bottomH)
        button.layout(x, by, x + button.measuredWidth, by + b.bottomH)
    }
}
