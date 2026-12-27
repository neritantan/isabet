package org.isabet.core.drop

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.round

// Image steps with the results of the OpenCV functions the Python reference
// calls (cv2 5.1), for one-channel images stored row by row.

/** 8-bit grey image, values 0..255 held in ints, row by row from the start of [v] (which may be longer). */
class Grey(val w: Int, val h: Int, val v: IntArray = IntArray(w * h))

/** Float image. */
internal class Plane(val w: Int, val h: Int) {
    val v = FloatArray(w * h)
}

/** One output sample of a resize: weights [w] of the source samples from [from] on. */
private class Span(val from: Int, val w: FloatArray)

internal object Images {
    /** cv2.GaussianBlur 3 x 3 on 8 bits (border reflected without the edge pixel). */
    fun smooth(src: ByteArray, off: Int, stride: Int, out: Grey) {
        val w = out.w
        val h = out.h
        for (y in 0 until h) {
            val a = off + stride * (if (y == 0) 1 else y - 1)
            val b = off + stride * y
            val c = off + stride * (if (y == h - 1) h - 2 else y + 1)
            var left = column(src, a, b, c, 1)
            var mid = column(src, a, b, c, 0)
            for (x in 0 until w) {
                val right = column(src, a, b, c, if (x == w - 1) w - 2 else x + 1)
                out.v[y * w + x] = (left + 2 * mid + right + 8) shr 4
                left = mid
                mid = right
            }
        }
    }

    private fun column(s: ByteArray, a: Int, b: Int, c: Int, x: Int) =
        (s[a + x].toInt() and 0xFF) + 2 * (s[b + x].toInt() and 0xFF) + (s[c + x].toInt() and 0xFF)

    /** cv2.warpAffine by a whole-pixel shift, edge pixels repeated: out(x, y) = src(x - dx, y - dy). */
    fun shift(src: Grey, dx: Int, dy: Int, out: Grey) {
        val w = src.w
        val h = src.h
        for (y in 0 until h) {
            val r = (y - dy).coerceIn(0, h - 1) * w
            for (x in 0 until w) out.v[y * w + x] = src.v[r + (x - dx).coerceIn(0, w - 1)]
        }
    }

    private fun areaSpans(src: Int, dst: Int): Array<Span> {
        val scale = src.toDouble() / dst
        return Array(dst) { i ->
            val a = i * scale
            val b = a + scale
            val cell = min(scale, src - a)
            val s2 = min(floor(b).toInt(), src - 1)
            val s1 = min(ceil(a).toInt(), s2)
            val first = if (s1 - a > 1e-3) s1 - 1 else s1
            val w = ArrayList<Float>()
            if (first < s1) w.add(((s1 - a) / cell).toFloat())
            repeat(s2 - s1) { w.add((1.0 / cell).toFloat()) }
            if (b - s2 > 1e-3) w.add((min(min(b - s2, 1.0), cell) / cell).toFloat())
            Span(first, w.toFloatArray())
        }
    }

    /** cv2.resize INTER_AREA of 8 bits to a smaller size. */
    fun shrink(src: Grey, out: Grey) {
        val k = src.w / out.w
        if (k * out.w == src.w && k * out.h == src.h) {
            val scale = 1f / (k * k)
            for (y in 0 until out.h) for (x in 0 until out.w) {
                var s = 0
                for (j in 0 until k) for (i in 0 until k) s += src.v[(y * k + j) * src.w + x * k + i]
                out.v[y * out.w + x] = if (k == 2) (s + 2) shr 2 else round(s * scale).toInt()
            }
            return
        }
        val f = area(src.w, src.h, out.w, out.h) { src.v[it].toFloat() }
        for (i in f.indices) out.v[i] = round(f[i]).toInt().coerceIn(0, 255)
    }

    /** cv2.resize INTER_AREA of floats to a smaller size. */
    fun shrink(src: Plane, out: Plane) {
        area(src.w, src.h, out.w, out.h) { src.v[it] }.copyInto(out.v)
    }

    private inline fun area(sw: Int, sh: Int, dw: Int, dh: Int, at: (Int) -> Float): FloatArray {
        val xs = areaSpans(sw, dw)
        val ys = areaSpans(sh, dh)
        val out = FloatArray(dw * dh)
        val row = FloatArray(dw)
        for (y in 0 until dh) {
            val sy = ys[y]
            for (j in sy.w.indices) {
                val r = (sy.from + j) * sw
                for (x in 0 until dw) {
                    val sx = xs[x]
                    var s = 0f
                    for (i in sx.w.indices) s += at(r + sx.from + i) * sx.w[i]
                    row[x] = s
                }
                val b = sy.w[j]
                val o = y * dw
                for (x in 0 until dw) out[o + x] += row[x] * b
            }
        }
        return out
    }

    /** The two source samples and the second one's weight, per output sample of a linear resize. */
    class Linear(src: Int, dst: Int) {
        val a = IntArray(dst)
        val b = IntArray(dst)
        val f = FloatArray(dst)

        init {
            val scale = src.toDouble() / dst
            for (i in 0 until dst) {
                val x = ((i + 0.5) * scale - 0.5).toFloat()
                val k = floor(x).toInt()
                a[i] = k.coerceIn(0, src - 1)
                b[i] = min(a[i] + 1, src - 1)
                f[i] = if (k < 0 || k >= src - 1) 0f else x - k
            }
        }
    }

    /** cv2.resize INTER_LINEAR of floats, times [gain]; only output rows and columns inside the given ranges. */
    fun enlarge(
        src: Plane, out: Plane, gain: Float = 1f,
        x0: Int = 0, x1: Int = out.w, y0: Int = 0, y1: Int = out.h,
    ) {
        val lx = Linear(src.w, out.w)
        val ly = Linear(src.h, out.h)
        val rows = arrayOf(FloatArray(out.w), FloatArray(out.w))
        val held = intArrayOf(-1, -1)
        for (y in y0 until y1) {
            // rows of the source, stretched sideways once each
            for (k in 0..1) {
                val want = if (k == 0) ly.a[y] else ly.b[y]
                if (held[k] == want) continue
                if (k == 0 && held[1] == want) {
                    val t = rows[0]; rows[0] = rows[1]; rows[1] = t
                    held[0] = want; held[1] = -1
                    continue
                }
                val r = want * src.w
                val o = rows[k]
                for (x in x0 until x1) o[x] = src.v[r + lx.a[x]] * (1f - lx.f[x]) + src.v[r + lx.b[x]] * lx.f[x]
                held[k] = want
            }
            val f = ly.f[y]
            val g = 1f - f
            val a = rows[0]
            val b = rows[1]
            val o = y * out.w
            for (x in x0 until x1) out.v[o + x] = (a[x] * g + b[x] * f) * gain
        }
    }

    /** cv2.medianBlur 5 on floats (edge pixels repeated). */
    fun median5(src: Plane, out: Plane) {
        val win = FloatArray(25)
        for (y in 0 until src.h) for (x in 0 until src.w) {
            var n = 0
            for (j in -2..2) {
                val r = (y + j).coerceIn(0, src.h - 1) * src.w
                for (i in -2..2) win[n++] = src.v[r + (x + i).coerceIn(0, src.w - 1)]
            }
            win.sort()
            out.v[y * src.w + x] = win[12]
        }
    }

    /** cv2.remap INTER_LINEAR at (x + u, y + v), edge pixels repeated, for one pixel of an 8-bit image. */
    fun sample(src: Grey, px: Float, py: Float): Int {
        val ix = floor(px).toInt()
        val iy = floor(py).toInt()
        val fx = px - ix
        val fy = py - iy
        val a = ix.coerceIn(0, src.w - 1)
        val b = (ix + 1).coerceIn(0, src.w - 1)
        val c = iy.coerceIn(0, src.h - 1) * src.w
        val d = (iy + 1).coerceIn(0, src.h - 1) * src.w
        val p = src.v[c + a].toFloat()
        val q = src.v[d + a].toFloat()
        val top = p + fx * (src.v[c + b] - p)
        val low = q + fx * (src.v[d + b] - q)
        return round(top + fy * (low - top)).toInt()
    }
}

/**
 * cv2.medianBlur 41 on |a - b| (edge pixels repeated), only at the pixels of a
 * window. Values are counted in 16 coarse and 256 fine bins per column, so the
 * cost per pixel does not grow with the 41 x 41 area.
 */
internal class WideMedian(w: Int) {
    private val coarse = IntArray(w * 16)
    private val fine = IntArray(w * 256)
    private val sum = IntArray(16)
    private val part = IntArray(16)

    /** out(x, y) for x in x0..<x1, y in y0..<y1; [diff] is a w x h image of 0..255. */
    fun run(diff: Grey, x0: Int, x1: Int, y0: Int, y1: Int, out: Grey) {
        val w = diff.w
        val h = diff.h
        coarse.fill(0)
        fine.fill(0)
        val c0 = maxOf(0, x0 - R)
        val c1 = minOf(w - 1, x1 - 1 + R)
        for (j in y0 - R..y0 + R) count(diff, j.coerceIn(0, h - 1), c0, c1, 1)
        for (y in y0 until y1) {
            if (y > y0) {
                count(diff, (y - R - 1).coerceIn(0, h - 1), c0, c1, -1)
                count(diff, (y + R).coerceIn(0, h - 1), c0, c1, 1)
            }
            sum.fill(0)
            var partOf = -1
            for (i in x0 - R..x0 + R) addCoarse(i.coerceIn(0, w - 1), 1)
            for (x in x0 until x1) {
                if (x > x0) {
                    addCoarse((x - R - 1).coerceIn(0, w - 1), -1)
                    addCoarse((x + R).coerceIn(0, w - 1), 1)
                }
                var left = HALF
                var k = 0
                while (left >= sum[k]) left -= sum[k++]
                // the fine bins of bin k: moved along with the window while k stays the same
                if (x > x0 && k == partOf) {
                    addFine((x - R - 1).coerceIn(0, w - 1), k, -1)
                    addFine((x + R).coerceIn(0, w - 1), k, 1)
                } else {
                    part.fill(0)
                    for (i in x - R..x + R) addFine(i.coerceIn(0, w - 1), k, 1)
                    partOf = k
                }
                var b = 0
                while (left >= part[b]) left -= part[b++]
                out.v[y * w + x] = k * 16 + b
            }
        }
    }

    private fun count(d: Grey, row: Int, c0: Int, c1: Int, by: Int) {
        val r = row * d.w
        for (x in c0..c1) {
            val v = d.v[r + x]
            coarse[x * 16 + (v shr 4)] += by
            fine[x * 256 + v] += by
        }
    }

    private fun addCoarse(col: Int, by: Int) {
        val o = col * 16
        for (k in 0 until 16) sum[k] += by * coarse[o + k]
    }

    private fun addFine(col: Int, k: Int, by: Int) {
        val o = col * 256 + k * 16
        for (b in 0 until 16) part[b] += by * fine[o + b]
    }

    private companion object {
        const val R = 20
        const val HALF = (2 * R + 1) * (2 * R + 1) / 2
    }
}

/** |a - b| inside the window. */
internal fun absDiff(a: Grey, b: Grey, out: Grey, x0: Int, x1: Int, y0: Int, y1: Int) {
    for (y in y0 until y1) for (o in y * a.w + x0 until y * a.w + x1) out.v[o] = abs(a.v[o] - b.v[o])
}
