package org.isabet.app.ui

import android.content.Context
import android.graphics.Color
import android.util.TypedValue
import android.view.Gravity
import android.widget.LinearLayout
import org.isabet.app.R

/** The two places of the app, below their first screens; each an icon with its name. */
enum class Tab(val label: Int, val icon: Drawing) {
    TODAY(R.string.tab_today, Drawings.CLOCK),
    CARE(R.string.care, Drawings.EYE),
}

/** The one that shows has a blue field with a navy edge, and TalkBack says "selected". */
class TabBar(ctx: Context, onTab: (Tab) -> Unit) : LinearLayout(ctx) {
    private val d = Theme.dp(ctx, 1f)
    private val tabs = Tab.entries.associateWith { tab ->
        LinearLayout(ctx).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            minimumHeight = (MIN_TAB_DP * d).toInt()
            val p = (6 * d).toInt()
            setPadding(p, p, p, p)
            addView(IconView(ctx).apply { drawing = tab.icon }, LayoutParams((34 * d).toInt(), (34 * d).toInt()))
            addView(Kit.text(ctx, 20f, 700, center = true, lh = 1.15f).apply {
                text = ctx.getString(tab.label)
                // grows with the system font, but leaves the page the most of a small screen
                setTextSize(TypedValue.COMPLEX_UNIT_PX, Theme.sp(ctx, 20f, FONT_SCALE_MAX))
                setLineHeight((textSize * 1.15f).toInt())
            }, LayoutParams(-2, -2).apply { topMargin = (2 * d).toInt() })
            Kit.asButton(this) { onTab(tab) }
        }
    }

    init {
        setBackgroundColor(Theme.WHITE)
        isBaselineAligned = false
        for (t in tabs.values) addView(t, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply { val m = (6 * d).toInt(); setMargins(m, m, m, m) })
        setInsets(0, 0, 0)
    }

    fun setInsets(bottom: Int, left: Int, right: Int) = setPadding(left, 0, right, bottom)

    fun select(tab: Tab) {
        for ((t, v) in tabs) {
            val on = t == tab
            v.isSelected = on
            v.background = Kit.press(if (on) Theme.HIGHLIGHT else Color.TRANSPARENT, if (on) Theme.NAVY else 0, 24f, context)
        }
    }

    private companion object {
        const val MIN_TAB_DP = 72f
        const val FONT_SCALE_MAX = 1.35f
    }
}
