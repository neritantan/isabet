package org.isabet.app.ui

import android.content.Context
import org.isabet.app.R
import org.isabet.core.ui.Spoken

/** One card of the guide: a drawing, one sentence that is also spoken, a large Next and a small Skip. */
class GuidePage(ctx: Context, card: Spoken, sentence: String, onNext: () -> Unit, onSkip: () -> Unit) : Page(ctx) {
    init {
        spring()
        put(IconView(ctx).apply { drawing = Drawings.GUIDE.getValue(card) }, w = 300f, h = 250f)
        put(Kit.title(ctx, 34f).apply { text = sentence }, top = 28f)
        spring()
        put(Kit.mainButton(ctx, ctx.getString(R.string.next), sp = 44f, minH = 120f, onClick = onNext), top = 24f)
        put(Kit.quietButton(ctx, ctx.getString(R.string.skip), onClick = onSkip), top = 6f)
    }
}
