package org.isabet.core.drop

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** [w] x [h] grey pixels (0..255) of [px]: the first at [off], the rows [stride] apart. */
class Piece(val px: ByteArray, val off: Int, val stride: Int, val w: Int, val h: Int)

/**
 * The sums behind [Likeness], which take nearly all of its time. Whole numbers, so every
 * implementation gives the same ones, and with them the same decisions.
 */
interface Correlation {
    /**
     * For every place where [part] lies inside [area], row by row: the sum over the part of
     * (pixel - 128) of the one times (pixel - 128) of the other, to [out]. That fits an Int
     * for a part of up to 131,071 px.
     */
    fun sums(area: Piece, part: Piece, out: IntArray)
}

/** [Correlation] in plain Kotlin. Keeps its buffers; use from one thread. */
class KotlinCorrelation : Correlation {
    private var a = IntArray(0)
    private var b = IntArray(0)

    override fun sums(area: Piece, part: Piece, out: IntArray) {
        val w = part.w
        val n = w * part.h
        if (a.size < n) a = IntArray(n)
        if (b.size < w * area.h) b = IntArray(w * area.h)
        columns(part, 0, w, a)
        val across = area.w - w + 1
        for (x in 0 until across) {
            // the columns this place looks at, without gaps: one long sum per place
            columns(area, x, w, b)
            for (y in 0..area.h - part.h) out[y * across + x] = dot(a, b, y * w, n)
        }
    }

    private fun columns(p: Piece, x: Int, w: Int, to: IntArray) {
        for (r in 0 until p.h) {
            val o = p.off + r * p.stride + x
            for (c in 0 until w) to[r * w + c] = (p.px[o + c].toInt() and 0xFF) - 128
        }
    }

    /** A plain loop, so that the compiler can use its wide registers. */
    private fun dot(a: IntArray, b: IntArray, from: Int, n: Int): Int {
        var s = 0
        for (i in 0 until n) s += a[i] * b[from + i]
        return s
    }
}

/**
 * How alike a part and each place in an area are: normalized cross-correlation, 0 where
 * either is flat (Python drop_gone_track.ncc, to the last bit). Holds the last result.
 */
internal class Likeness(private val correlation: Correlation) {
    /** Places across and down. */
    var w = 0
        private set
    var h = 0
        private set
    private var v = DoubleArray(0)
    private var cross = IntArray(0)
    private var sum = IntArray(0)
    private var squares = IntArray(0)

    operator fun get(x: Int, y: Int) = v[y * w + x]

    fun of(area: Piece, part: Piece) {
        w = area.w - part.w + 1
        h = area.h - part.h + 1
        if (v.size < w * h) {
            v = DoubleArray(w * h)
            cross = IntArray(w * h)
        }
        correlation.sums(area, part, cross)
        // sums of the pixels above and left of each; all less 128, which changes no likeness
        val stride = area.w + 1
        if (sum.size < stride * (area.h + 1)) {
            sum = IntArray(stride * (area.h + 1))
            squares = IntArray(stride * (area.h + 1))
        }
        for (x in 0 until stride) {
            sum[x] = 0
            squares[x] = 0
        }
        for (y in 0 until area.h) {
            var s = 0
            var q = 0
            val o = (y + 1) * stride
            sum[o] = 0
            squares[o] = 0
            for (x in 0 until area.w) {
                val g = (area.px[area.off + y * area.stride + x].toInt() and 0xFF) - 128
                s += g
                q += g * g
                sum[o + x + 1] = sum[o + x + 1 - stride] + s
                squares[o + x + 1] = squares[o + x + 1 - stride] + q
            }
        }
        var st = 0L
        var stt = 0L
        for (y in 0 until part.h) for (x in 0 until part.w) {
            val g = (part.px[part.off + y * part.stride + x].toInt() and 0xFF) - 128
            st += g
            stt += g * g
        }
        val n = part.w.toLong() * part.h
        val spread = sqrt((n * stt - st * st).toDouble())
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            val a = y * stride + x
            val b = a + part.h * stride
            val sa = (sum[b + part.w] - sum[b] - sum[a + part.w] + sum[a]).toLong()
            val saa = (squares[b + part.w] - squares[b] - squares[a + part.w] + squares[a]).toLong()
            val den = sqrt((n * saa - sa * sa).toDouble()) * spread
            v[i] = if (den > 0) (n * cross[i] - sa * st).toDouble() / den else 0.0
        }
    }

    /** The first highest place, row by row: its index. */
    fun peak(): Int {
        var best = 0
        for (i in 1 until w * h) if (v[i] > v[best]) best = i
        return best
    }
}

/** Rounding half up (Python drop_gone_track.rnd). */
internal fun rnd(v: Double): Int = floor(v + 0.5).toInt()

/** Where a parabola through three values has its top, -0.5 ... 0.5. */
internal fun top(a: Double, b: Double, c: Double): Double {
    val d = a - 2 * b + c
    return if (d >= 0) 0.0 else 0.5 * (a - c) / d
}

internal fun median(v: List<Double>): Double {
    val s = v.sorted()
    val k = s.size / 2
    return if (s.size % 2 == 1) s[k] else (s[k - 1] + s[k]) / 2
}

/** Bilinear, [f] times the size, with 8-bit weights (Python drop_gone_track.resize). */
internal fun resize(p: Piece, f: Double): Piece {
    val h = rnd(p.h * f)
    val w = rnd(p.w * f)
    val ys = Taps(h, p.h, f)
    val xs = Taps(w, p.w, f)
    val out = ByteArray(w * h)
    for (y in 0 until h) {
        val a = p.off + ys.lo[y] * p.stride
        val b = p.off + ys.hi[y] * p.stride
        val wy = ys.weight[y]
        for (x in 0 until w) {
            val lo = xs.lo[x]
            val hi = xs.hi[x]
            val wx = xs.weight[x]
            val upper = (p.px[a + lo].toInt() and 0xFF) * (256 - wx) + (p.px[a + hi].toInt() and 0xFF) * wx
            val lower = (p.px[b + lo].toInt() and 0xFF) * (256 - wx) + (p.px[b + hi].toInt() and 0xFF) * wx
            out[y * w + x] = ((upper * (256 - wy) + lower * wy + 32768) shr 16).toByte()
        }
    }
    return Piece(out, 0, w, w, h)
}

/** The two source pixels of each of [n] resized ones, and the weight of the second, of 256. */
private class Taps(n: Int, from: Int, f: Double) {
    val lo = IntArray(n)
    val hi = IntArray(n)
    val weight = IntArray(n)

    init {
        for (i in 0 until n) {
            val v = min(max((i + 0.5) / f - 0.5, 0.0), from - 1.0)
            val k = floor(v).toInt()
            lo[i] = k
            hi[i] = min(k + 1, from - 1)
            weight[i] = rnd((v - k) * 256)
        }
    }
}
