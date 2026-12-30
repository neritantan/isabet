package org.isabet.app.ui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import org.isabet.app.R
import org.isabet.core.ui.ResultText

/**
 * After a drop, for an eye that sees blurred: a large check, "Done", when the next one is,
 * and OK. Never that the drop went in. When only the user can say whether the dose was
 * done ([ask]), it asks first; there is no check then. The cloud's answer is a small line.
 */
class AfterDropPage(ctx: Context, private val texts: UiTexts) : Page(ctx) {
    private val cloudIcon = IconView(ctx)
    private val cloudText = Kit.text(ctx, 20f)
    private val cloud = LinearLayout(ctx).apply {
        gravity = Gravity.CENTER
        addView(cloudIcon, LinearLayout.LayoutParams((32 * d).toInt(), (24 * d).toInt()).apply { rightMargin = (10 * d).toInt() })
        addView(cloudText, LinearLayout.LayoutParams(-2, -2))
    }

    private fun s(id: Int) = context.getString(id)

    /** [counted] false: the session ended without a drop. [next]: "Next: 21:00" or null. */
    fun done(counted: Boolean, next: String?, onOk: () -> Unit) {
        column.removeAllViews()
        spring()
        if (counted) put(IconView(context).apply { drawing = Drawings.DISC_CHECK }, w = 200f, h = 200f)
        put(Kit.title(context, if (counted) 72f else 48f, center = true).apply { text = s(if (counted) R.string.after_done else R.string.after_no_drop) }, top = 24f)
        if (next != null) put(Kit.text(context, 40f, 700, center = true).apply { text = Kit.together(next) }, top = 16f)
        spring()
        put(cloud, top = 12f)
        put(Kit.mainButton(context, s(R.string.after_ok), sp = 64f, minH = 190f, onClick = onOk), top = 12f)
        scrollTo(0, 0)
    }

    /** [planned]: "Right eye, 21:00". */
    fun ask(question: String, planned: String, onYes: () -> Unit, onNo: () -> Unit) {
        column.removeAllViews()
        spring()
        put(Kit.title(context, 48f).apply { text = question })
        put(Kit.text(context, 32f).apply { text = Kit.together(s(R.string.after_planned).replace("{dose}", planned)) }, top = 18f)
        spring()
        put(cloud, top = 12f)
        // the same size: neither is the usual one
        put(Kit.mainButton(context, s(R.string.after_yes), sp = 48f, minH = 124f, onClick = onYes), top = 12f)
        put(Kit.calmButton(context, s(R.string.after_no), sp = 48f, minH = 124f, onClick = onNo), top = 14f)
        scrollTo(0, 0)
    }

    /** The cloud line, only once the answer has come; none without a key. */
    fun showCloud(c: ResultText.Cloud?) {
        cloud.visibility = if (c == null) View.INVISIBLE else View.VISIBLE
        if (c == null) return
        cloudText.text = texts.cloud(c)
        cloudIcon.drawing = when (c) {
            ResultText.Cloud.SAVED -> Drawings.CLOUD_SAVED
            ResultText.Cloud.QUEUED -> Drawings.CLOUD_QUEUED
            ResultText.Cloud.REJECTED -> Drawings.CLOUD_FAILED
        }
    }
}
