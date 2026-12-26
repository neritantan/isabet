package org.isabet.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.Xml
import android.view.View
import androidx.core.graphics.PathParser
import org.xmlpull.v1.XmlPullParser

/**
 * Gallery only: draws one of the design's camera scenes (assets gallery/F<nn>scene.svg,
 * an illustration in place of the camera) with the few SVG features they use:
 * rect, circle, ellipse, path, g with translate/scale, fill and stroke
 * attributes (inherited from g). The view box is scaled to the view's width.
 */
class SvgScene(ctx: Context, asset: String) : View(ctx) {
    private class Item(val path: Path, val fill: Int?, val stroke: Int?, val strokeW: Float, val cap: Paint.Cap, val dash: FloatArray?)

    private val items = ArrayList<Item>()
    private var vb = RectF(0f, 0f, 390f, 441f)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        ctx.assets.open(asset).use { input ->
            val p = Xml.newPullParser()
            p.setInput(input, "UTF-8")
            val stack = ArrayList<Map<String, String>>()
            val mats = ArrayList<Matrix>()
            mats += Matrix()
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                when (p.eventType) {
                    XmlPullParser.START_TAG -> {
                        val a = (0 until p.attributeCount).associate { p.getAttributeName(it) to p.getAttributeValue(it) }
                        val inherited = HashMap(stack.lastOrNull() ?: emptyMap())
                        for (k in listOf("fill", "stroke", "stroke-width", "stroke-linecap", "stroke-dasharray")) a[k]?.let { inherited[k] = it }
                        when (p.name) {
                            "svg" -> a["viewBox"]?.split(" ")?.map { it.toFloat() }?.let { vb = RectF(it[0], it[1], it[0] + it[2], it[1] + it[3]) }
                            "g" -> {
                                val m = Matrix(mats.last())
                                a["transform"]?.let { m.preConcat(transform(it)) }
                                mats += m
                            }
                            else -> shape(p.name, a)?.let { path ->
                                a["transform"]?.let { path.transform(transform(it)) }
                                path.transform(mats.last())
                                items += item(path, inherited)
                            }
                        }
                        stack += inherited
                    }
                    XmlPullParser.END_TAG -> {
                        stack.removeAt(stack.size - 1)
                        if (p.name == "g") mats.removeAt(mats.size - 1)
                    }
                }
            }
        }
    }

    private fun f(a: Map<String, String>, k: String) = a[k]?.toFloat() ?: 0f

    private fun shape(name: String, a: Map<String, String>): Path? = when (name) {
        "path" -> PathParser.createPathFromPathData(a.getValue("d"))
        "rect" -> Path().apply {
            val x = f(a, "x"); val y = f(a, "y")
            val r = f(a, "rx")
            addRoundRect(RectF(x, y, x + f(a, "width"), y + f(a, "height")), r, r, Path.Direction.CW)
        }
        "circle" -> Path().apply { addCircle(f(a, "cx"), f(a, "cy"), f(a, "r"), Path.Direction.CW) }
        "ellipse" -> Path().apply {
            val cx = f(a, "cx"); val cy = f(a, "cy"); val rx = f(a, "rx"); val ry = f(a, "ry")
            addOval(RectF(cx - rx, cy - ry, cx + rx, cy + ry), Path.Direction.CW)
        }
        else -> null
    }

    private fun color(v: String?): Int? = when (v) {
        null -> null
        "none" -> null
        else -> Color.parseColor(v)
    }

    private fun item(path: Path, a: Map<String, String>) = Item(
        path,
        if (a.containsKey("fill")) color(a["fill"]) else Color.BLACK,
        color(a["stroke"]),
        a["stroke-width"]?.toFloat() ?: 1f,
        if (a["stroke-linecap"] == "round") Paint.Cap.ROUND else Paint.Cap.BUTT,
        a["stroke-dasharray"]?.split(" ", ",")?.filter { it.isNotBlank() }?.map { it.toFloat() }?.toFloatArray(),
    )

    private fun transform(t: String): Matrix {
        val m = Matrix()
        for (op in Regex("(\\w+)\\(([^)]*)\\)").findAll(t)) {
            val v = op.groupValues[2].split(" ", ",").filter { it.isNotBlank() }.map { it.toFloat() }
            when (op.groupValues[1]) {
                "translate" -> m.preTranslate(v[0], v.getOrElse(1) { 0f })
                "scale" -> m.preScale(v[0], v.getOrElse(1) { v[0] })
            }
        }
        return m
    }

    override fun onDraw(c: Canvas) {
        val s = width / vb.width()
        c.save()
        c.scale(s, s)
        c.translate(-vb.left, -vb.top)
        for (it in items) {
            it.fill?.let { col -> paint.style = Paint.Style.FILL; paint.color = col; paint.pathEffect = null; c.drawPath(it.path, paint) }
            it.stroke?.let { col ->
                paint.style = Paint.Style.STROKE; paint.color = col; paint.strokeWidth = it.strokeW
                paint.strokeCap = it.cap; paint.strokeJoin = Paint.Join.ROUND
                paint.pathEffect = it.dash?.let { d -> DashPathEffect(d, 0f) }
                c.drawPath(it.path, paint)
            }
        }
        c.restore()
    }
}
