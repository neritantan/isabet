package org.isabet.core.tip

import org.isabet.core.pyRound
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * sise's input: the frame scaled to fit [inW] x [inH] without changing its
 * aspect ratio, centred, the rest filled with grey (ANDROID.md section 5).
 * The input need not be square: 640 x 640, or e.g. 384 wide x 640 high for a
 * portrait frame with the grey side bands cut.
 */
class Letterbox(val frameW: Int, val frameH: Int, val inW: Int = TipSpec.SISE_SIZE, val inH: Int = inW) {
    val scale: Double = min(inW.toDouble() / frameW, inH.toDouble() / frameH)
    val newW: Int = pyRound(frameW * scale).toInt()
    val newH: Int = pyRound(frameH * scale).toInt()
    val left: Int = (inW - newW) / 2
    val top: Int = (inH - newH) / 2

    // Plain bilinear source positions (OpenCV INTER_LINEAR): src = (dst + 0.5) * W / nw - 0.5,
    // clamped at the edges; per output column and row, computed once.
    private val xs = taps(frameW, newW)
    private val ys = taps(frameH, newH)

    private class Taps(val i0: IntArray, val f: FloatArray)

    private fun taps(src: Int, dst: Int): Taps {
        val r = src.toDouble() / dst
        val i0 = IntArray(dst)
        val f = FloatArray(dst)
        for (d in 0 until dst) {
            var x = (d + 0.5) * r - 0.5
            if (x < 0) x = 0.0
            var i = floor(x).toInt()
            var fr = x - i
            if (i >= src - 1) {
                i = src - 1
                fr = 0.0
            }
            i0[d] = i
            f[d] = fr.toFloat()
        }
        return Taps(i0, f)
    }

    // Byte offsets of each output column's two source pixels in a row.
    private val xa = IntArray(newW) { xs.i0[it] * 4 }
    private val xb = IntArray(newW) { min(xs.i0[it] + 1, frameW - 1) * 4 }
    private val row0 = ByteArray(frameW * 4)
    private val row1 = ByteArray(frameW * 4)

    /**
     * Fills [out] (NCHW, RGB, value / 255, [3 * inH * inW]) from [img] (frameW x frameH).
     * The two source rows of each output row are copied out in bulk first; the
     * arithmetic is the plain per-pixel one (TipPrepTest checks it is bit-identical).
     * Not thread-safe: one instance per thread.
     */
    fun fill(img: RgbaImage, out: FloatArray, pad: Int) {
        require(img.width == frameW && img.height == frameH) { "frame ${img.width}x${img.height}, letterbox for ${frameW}x$frameH" }
        val plane = inW * inH
        require(out.size == 3 * plane)
        val g = pad / 255f
        java.util.Arrays.fill(out, g)
        val buf = img.buf.duplicate()
        val rowBytes = frameW * 4
        val r0 = row0
        val r1 = row1
        var loaded0 = -1
        var loaded1 = -1
        for (y in 0 until newH) {
            val sy = ys.i0[y]
            val fy = ys.f[y]
            val sy1 = min(sy + 1, frameH - 1)
            if (loaded0 != sy) {
                if (loaded1 == sy) System.arraycopy(r1, 0, r0, 0, rowBytes) else buf.position(sy * rowBytes).let { buf.get(r0, 0, rowBytes) }
                loaded0 = sy
            }
            if (loaded1 != sy1) {
                buf.position(sy1 * rowBytes)
                buf.get(r1, 0, rowBytes)
                loaded1 = sy1
            }
            val o = (top + y) * inW + left
            for (x in 0 until newW) {
                val fx = xs.f[x]
                val a = xa[x]
                val b = xb[x]
                for (ch in 0 until 3) {
                    val p00 = r0[a + ch].toInt() and 0xFF
                    val p01 = r0[b + ch].toInt() and 0xFF
                    val p10 = r1[a + ch].toInt() and 0xFF
                    val p11 = r1[b + ch].toInt() and 0xFF
                    val top = p00 + (p01 - p00) * fx
                    val bot = p10 + (p11 - p10) * fx
                    val v = floor(top + (bot - top) * fy + 0.5f).toInt() // a uint8 image, as OpenCV's
                    out[ch * plane + o + x] = v / 255f
                }
            }
        }
    }

    /** A sise box (letterbox pixels) in frame pixels, clipped to the frame. */
    fun toFrame(d: Det): org.isabet.core.Box {
        val sx = newW.toDouble() / frameW
        val sy = newH.toDouble() / frameH
        fun fx(x: Double) = ((x - left) / sx).coerceIn(0.0, frameW.toDouble())
        fun fy(y: Double) = ((y - top) / sy).coerceIn(0.0, frameH.toDouble())
        return org.isabet.core.Box(fx(d.x1), fy(d.y1), fx(d.x2), fy(d.y2), d.score, "bottle")
    }
}

/**
 * The square crop around a bottle box that uc runs on (uc/crop.py, ANDROID.md
 * section 6): frame -> crop is u = k * x + tx, v = k * y + ty. [n] is the
 * power-of-two block average applied first when the crop shrinks by 2x or more.
 */
class CropGeom(val k: Double, val tx: Double, val ty: Double, val size: Int) {
    val n: Int = run {
        var n = 1
        while (k * n * 2 <= 1.0) n *= 2
        n
    }

    fun toCrop(x: Double, y: Double): Pair<Double, Double> = k * x + tx to k * y + ty

    /** Back to the frame with the first k, tx, ty (not the block-averaged ones). */
    fun toFrame(u: Double, v: Double): Pair<Double, Double> = (u - tx) / k to (v - ty) / k

    /** OpenCV's 2x3 matrix [k, 0, tx, 0, k, ty]. */
    val m2x3: DoubleArray get() = doubleArrayOf(k, 0.0, tx, 0.0, k, ty)

    companion object {
        fun of(bottle: org.isabet.core.Box, margin: Double, size: Int): CropGeom {
            val bcx = (bottle.x1 + bottle.x2) / 2
            val bcy = (bottle.y1 + bottle.y2) / 2
            val side = max(max(bottle.x2 - bottle.x1, bottle.y2 - bottle.y1), 16.0) * (1 + 2 * margin)
            val k = size / side
            return CropGeom(k, size / 2.0 - k * bcx, size / 2.0 - k * bcy, size)
        }
    }
}

/**
 * Renders [CropGeom] crops: an n x n block average of the part of the frame
 * the crop covers (blocks from the frame's (0, 0), as cv2.resize INTER_AREA
 * to (W / n, H / n)), then bilinear sampling where every neighbour outside
 * the (averaged) frame is the pad grey (warpAffine INTER_LINEAR, constant
 * border). Buffers are reused; one instance per thread.
 */
class Cropper(private val pad: Int) {
    private var small = IntArray(0)

    private var row = ByteArray(0)

    /**
     * Fills [out] (NCHW, RGB, value / 255, [3 * size * size]). Source rows are
     * read in bulk, and the averaged pixels sit in a grid with a one-pixel pad
     * border, so sampling is plain array lookups; the arithmetic is unchanged
     * (TipPrepTest checks it is bit-identical).
     */
    fun fill(img: RgbaImage, g: CropGeom, out: FloatArray) {
        val s = g.size
        val plane = s * s
        require(out.size == 3 * plane)
        val n = g.n
        val k2 = g.k * n
        val tx2 = g.tx + g.k * (n - 1) / 2
        val ty2 = g.ty + g.k * (n - 1) / 2
        val sw = img.width / n
        val sh = img.height / n
        // Source positions of the output columns / rows, in the averaged image.
        val xs = DoubleArray(s) { (it - tx2) / k2 }
        val ys = DoubleArray(s) { (it - ty2) / k2 }
        // The averaged pixels the crop can touch: [x0, x1] x [y0, y1], inside the image.
        val x0 = max(0, floor(xs[0]).toInt())
        val x1 = min(sw - 1, floor(xs[s - 1]).toInt() + 1)
        val y0 = max(0, floor(ys[0]).toInt())
        val y1 = min(sh - 1, floor(ys[s - 1]).toInt() + 1)
        val g255 = pad / 255f
        if (x0 > x1 || y0 > y1) { // the crop misses the frame
            java.util.Arrays.fill(out, g255)
            return
        }
        val rw = x1 - x0 + 1
        val rh = y1 - y0 + 1
        // Grid (rw + 2) x (rh + 2): the averaged pixels, framed by pad.
        val gw = rw + 2
        val need = gw * (rh + 2) * 3
        if (small.size < need) small = IntArray(need)
        java.util.Arrays.fill(small, 0, need, pad)
        val buf = img.buf.duplicate()
        val rowBytes = img.width * 4
        val span = rw * n * 4
        if (row.size < span) row = ByteArray(span)
        val rb = row
        val area = n * n
        for (y in 0 until rh) {
            val o0 = ((y + 1) * gw + 1) * 3
            if (n == 1) {
                buf.position((y0 + y) * rowBytes + x0 * 4)
                buf.get(rb, 0, span)
                for (x in 0 until rw) {
                    val o = o0 + x * 3
                    val p = x * 4
                    small[o] = rb[p].toInt() and 0xFF
                    small[o + 1] = rb[p + 1].toInt() and 0xFF
                    small[o + 2] = rb[p + 2].toInt() and 0xFF
                }
            } else {
                // Sums per averaged pixel over the n source rows, then rounded.
                for (x in 0 until rw * 3) small[o0 + x] = 0
                val by = (y0 + y) * n
                for (dy in 0 until n) {
                    buf.position((by + dy) * rowBytes + x0 * n * 4)
                    buf.get(rb, 0, span)
                    var p = 0
                    for (x in 0 until rw) {
                        val o = o0 + x * 3
                        var r = 0
                        var gg = 0
                        var b = 0
                        for (dx in 0 until n) {
                            r += rb[p].toInt() and 0xFF
                            gg += rb[p + 1].toInt() and 0xFF
                            b += rb[p + 2].toInt() and 0xFF
                            p += 4
                        }
                        small[o] += r
                        small[o + 1] += gg
                        small[o + 2] += b
                    }
                }
                for (x in 0 until rw * 3) small[o0 + x] = (small[o0 + x] + area / 2) / area // rounded to the nearest, as a uint8 image
            }
        }
        // Grid column / row of an averaged-image index: 0 or the last for pad.
        fun col(x: Int) = if (x < x0 || x > x1) 0 else x - x0 + 1
        fun rowOf(y: Int) = if (y < y0 || y > y1) 0 else y - y0 + 1
        val c0 = IntArray(s)
        val c1 = IntArray(s)
        val fxs = DoubleArray(s)
        for (u in 0 until s) {
            val ix = floor(xs[u]).toInt()
            fxs[u] = xs[u] - ix
            c0[u] = col(ix) * 3
            c1[u] = col(ix + 1) * 3
        }
        for (v in 0 until s) {
            val yy = ys[v]
            val iy = floor(yy).toInt()
            val fy = yy - iy
            val g0 = rowOf(iy) * gw * 3
            val g1 = rowOf(iy + 1) * gw * 3
            val ob = v * s
            for (u in 0 until s) {
                val fx = fxs[u]
                val a0 = g0 + c0[u]
                val a1 = g0 + c1[u]
                val b0 = g1 + c0[u]
                val b1 = g1 + c1[u]
                for (c in 0 until 3) {
                    val p00 = small[a0 + c]
                    val p01 = small[a1 + c]
                    val p10 = small[b0 + c]
                    val p11 = small[b1 + c]
                    val top = p00 + (p01 - p00) * fx
                    val bot = p10 + (p11 - p10) * fx
                    out[c * plane + ob + u] = floor(top + (bot - top) * fy + 0.5).toInt() / 255f
                }
            }
        }
    }
}
