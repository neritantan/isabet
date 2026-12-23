package org.isabet.core.tip

import org.isabet.core.pyRound
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * sise's input: the frame scaled to fit [size] x [size] without changing its
 * aspect ratio, centred, the rest filled with grey (ANDROID.md section 5).
 */
class Letterbox(val frameW: Int, val frameH: Int, val size: Int = TipSpec.SISE_SIZE) {
    val scale: Double = min(size.toDouble() / frameW, size.toDouble() / frameH)
    val newW: Int = pyRound(frameW * scale).toInt()
    val newH: Int = pyRound(frameH * scale).toInt()
    val left: Int = (size - newW) / 2
    val top: Int = (size - newH) / 2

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

    /** Fills [out] (NCHW, RGB, value / 255, [3 * size * size]) from [img] (frameW x frameH). */
    fun fill(img: RgbaImage, out: FloatArray, pad: Int) {
        require(img.width == frameW && img.height == frameH) { "frame ${img.width}x${img.height}, letterbox for ${frameW}x$frameH" }
        val plane = size * size
        require(out.size == 3 * plane)
        val g = pad / 255f
        java.util.Arrays.fill(out, g)
        val buf = img.buf
        val rowBytes = frameW * 4
        for (y in 0 until newH) {
            val sy = ys.i0[y]
            val fy = ys.f[y]
            val sy1 = min(sy + 1, frameH - 1)
            val r0 = sy * rowBytes
            val r1 = sy1 * rowBytes
            val o = (top + y) * size + left
            for (x in 0 until newW) {
                val sx = xs.i0[x]
                val fx = xs.f[x]
                val a = r0 + sx * 4
                val b = r0 + min(sx + 1, frameW - 1) * 4
                val c = r1 + sx * 4
                val d = r1 + min(sx + 1, frameW - 1) * 4
                for (ch in 0 until 3) {
                    val p00 = buf.get(a + ch).toInt() and 0xFF
                    val p01 = buf.get(b + ch).toInt() and 0xFF
                    val p10 = buf.get(c + ch).toInt() and 0xFF
                    val p11 = buf.get(d + ch).toInt() and 0xFF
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

    /** Fills [out] (NCHW, RGB, value / 255, [3 * size * size]). */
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
        if (small.size < rw * rh * 3) small = IntArray(rw * rh * 3)
        val buf = img.buf
        val rowBytes = img.width * 4
        val area = n * n
        for (y in 0 until rh) {
            for (x in 0 until rw) {
                val o = (y * rw + x) * 3
                if (n == 1) {
                    val p = (y0 + y) * rowBytes + (x0 + x) * 4
                    small[o] = buf.get(p).toInt() and 0xFF
                    small[o + 1] = buf.get(p + 1).toInt() and 0xFF
                    small[o + 2] = buf.get(p + 2).toInt() and 0xFF
                } else {
                    var r = 0
                    var gg = 0
                    var b = 0
                    val bx = (x0 + x) * n
                    val by = (y0 + y) * n
                    for (dy in 0 until n) {
                        var p = (by + dy) * rowBytes + bx * 4
                        for (dx in 0 until n) {
                            r += buf.get(p).toInt() and 0xFF
                            gg += buf.get(p + 1).toInt() and 0xFF
                            b += buf.get(p + 2).toInt() and 0xFF
                            p += 4
                        }
                    }
                    // rounded to the nearest, as a uint8 image
                    small[o] = (r + area / 2) / area
                    small[o + 1] = (gg + area / 2) / area
                    small[o + 2] = (b + area / 2) / area
                }
            }
        }
        fun px(x: Int, y: Int, c: Int): Int =
            if (x < x0 || x > x1 || y < y0 || y > y1) pad else small[((y - y0) * rw + (x - x0)) * 3 + c]
        for (v in 0 until s) {
            val yy = ys[v]
            val iy = floor(yy).toInt()
            val fy = yy - iy
            for (u in 0 until s) {
                val xx = xs[u]
                val ix = floor(xx).toInt()
                val fx = xx - ix
                for (c in 0 until 3) {
                    val p00 = px(ix, iy, c)
                    val p01 = px(ix + 1, iy, c)
                    val p10 = px(ix, iy + 1, c)
                    val p11 = px(ix + 1, iy + 1, c)
                    val top = p00 + (p01 - p00) * fx
                    val bot = p10 + (p11 - p10) * fx
                    out[c * plane + v * s + u] = floor(top + (bot - top) * fy + 0.5).toInt() / 255f
                }
            }
        }
    }
}
