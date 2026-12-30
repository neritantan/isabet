package org.isabet.app.ui

import android.content.Context
import android.widget.LinearLayout
import org.isabet.app.R
import org.isabet.core.plan.Medicine
import org.isabet.core.plan.MedicineText
import org.isabet.core.plan.PlanBook
import java.time.LocalDateTime

/** The lines that describe [m]: eye, times, days, and what is left of a plan with an end. */
private fun lines(ctx: Context, book: PlanBook, m: Medicine, now: LocalDateTime): List<String> = listOfNotNull(
    MedicineText.eye(m.answers.eye),
    MedicineText.times(m.answers),
    MedicineText.days(m.answers),
    MedicineText.left(book, m, now) ?: ctx.getString(R.string.plan_ongoing),
)

/** My medicines: a card for each; a tap opens it. */
class MedicinesPage(ctx: Context, book: PlanBook, now: LocalDateTime, onOpen: (Medicine) -> Unit, onAdd: () -> Unit, onBack: () -> Unit) : Page(ctx) {
    init {
        put(Kit.title(ctx, 40f).apply { text = ctx.getString(R.string.medicines) }, top = 8f)
        if (book.current.isEmpty()) put(Kit.text(ctx, 30f).apply { text = ctx.getString(R.string.medicines_none) }, top = 20f)
        for (m in book.current) {
            val card = put(Kit.card(ctx) { onOpen(m) }, top = 16f)
            put(Kit.title(ctx, 32f).apply { text = MedicineText.name(m.answers) }, to = card)
            for (l in lines(ctx, book, m, now)) put(Kit.text(ctx, 26f).apply { text = l }, top = 6f, to = card)
        }
        spring()
        put(Kit.mainButton(ctx, ctx.getString(R.string.medicines_add), sp = 32f, minH = 88f, onClick = onAdd), top = 24f)
        put(Kit.calmButton(ctx, ctx.getString(R.string.back), sp = 32f, minH = 88f, onClick = onBack), top = 14f)
    }
}

/** One medicine: what it is, Change and Remove. */
class MedicinePage(ctx: Context, book: PlanBook, m: Medicine, now: LocalDateTime, onChange: () -> Unit, onRemove: () -> Unit, onBack: () -> Unit) : Page(ctx) {
    init {
        put(Kit.title(ctx, 40f).apply { text = MedicineText.name(m.answers) }, top = 8f)
        val card = put(Kit.card(ctx, null), top = 20f)
        for ((i, l) in lines(ctx, book, m, now).withIndex()) put(Kit.text(ctx, 32f).apply { text = l }, top = if (i == 0) 0f else 10f, to = card)
        spring()
        val two = put(LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }, top = 24f)
        put(Kit.calmButton(ctx, ctx.getString(R.string.medicine_change), sp = 32f, minH = 88f, onClick = onChange), to = two)
        put(Kit.calmButton(ctx, ctx.getString(R.string.medicine_remove), sp = 32f, minH = 88f, onClick = onRemove), top = 14f, to = two)
        put(Kit.mainButton(ctx, ctx.getString(R.string.back), sp = 32f, minH = 88f, onClick = onBack), top = 14f)
    }
}
