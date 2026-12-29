package org.isabet.core.drop

import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/**
 * Cuts the picture [HangModel] sees out of a camera strip (Python
 * drop_trace.look): the surroundings of the tip at one scale, whatever the
 * bottle's distance. Gives the bytes of the OpenCV functions the reference calls
 * (GaussianBlur, remap). Keeps its buffers; use from one thread.
 */
internal class HangLook {
    /** The last picture, [HangModel.H] x [HangModel.W] grey values. */
    val picture = IntArray(HangModel.H * HangModel.W)

    private val near = IntArray(H * W)
    private val across = IntArray(H * W)
    private val soft = IntArray(H * W)
    private val xs = FloatArray(HangModel.W)
    private val ys = FloatArray(HangModel.H)

    /** For a tip at ([x], [y]) in the frame, [mm] mm per px. False: too much of it is cut off. */
    fun cut(s: GreyStrip, x: Int, y: Int, mm: Double): Boolean {
        val left = x - LEFT - s.x0
        val top = y - UP - s.y0
        val r0 = max(0, -top)
        val r1 = min(H, s.height - top)
        val c0 = max(0, -left)
        val c1 = min(W, s.width - left)
        if (r1 - r0 <= 100 || c1 - c0 <= 60) return false
        near.fill(0)
        for (r in r0 until r1) for (c in c0 until c1) near[r * W + c] = s.grey[(top + r) * s.width + left + c].toInt() and 0xFF
        for (i in ys.indices) ys[i] = (UP + ((i + 0.5) * HangModel.MM - HangModel.UP_MM) / mm).toFloat()
        for (i in xs.indices) xs[i] = (LEFT + ((i + 0.5) * HangModel.MM - HangModel.LEFT_MM) / mm).toFloat()
        val shrinks = mm <= 0.28 // finer than the picture: smooth first
        if (shrinks) blur(0.45 * HangModel.MM / mm)
        val from = if (shrinks) soft else near
        for (i in ys.indices) for (j in xs.indices) picture[i * HangModel.W + j] = sample(from, xs[j], ys[i])
        return true
    }

    /** cv2.GaussianBlur of [near] with [sigma] to [soft], only the pixels [cut] looks at. */
    private fun blur(sigma: Double) {
        val k = kernel(sigma)
        val r = k.size / 2
        val y0 = floor(ys.first()).toInt().coerceIn(0, H - 1)
        val y1 = (floor(ys.last()).toInt() + 1).coerceIn(0, H - 1)
        val x0 = floor(xs.first()).toInt().coerceIn(0, W - 1)
        val x1 = (floor(xs.last()).toInt() + 1).coerceIn(0, W - 1)
        for (y in max(0, y0 - r)..min(H - 1, y1 + r)) for (x in x0..x1) {
            var s = 0
            for (i in k.indices) s += k[i] * near[y * W + mirror(x + i - r, W)]
            across[y * W + x] = s
        }
        for (y in y0..y1) for (x in x0..x1) {
            var s = 1 shl 15
            for (i in k.indices) s += k[i] * across[mirror(y + i - r, H) * W + x]
            soft[y * W + x] = s shr 16
        }
    }

    /** OpenCV's 8-bit kernel: 256 in all, what rounding loses goes to the next one. */
    private fun kernel(sigma: Double): IntArray {
        val n = round(sigma * 3 * 2 + 1).toInt() or 1
        val half = DoubleArray(n / 2) { i -> exp((2.0 * i + 1 - n) * (2.0 * i + 1 - n) * (-0.125 / (sigma * sigma))) }
        val scale = 256 / (2 * half.sum() + 1)
        val k = IntArray(n)
        var over = 0.0
        for (i in half.indices) {
            val v = half[i] * scale + over
            k[i] = round(v).toInt()
            k[n - 1 - i] = k[i]
            over = v - k[i]
        }
        k[n / 2] = 256 - k.sum()
        return k
    }

    /** cv2.remap INTER_LINEAR for one pixel, 0 outside the image. */
    private fun sample(v: IntArray, px: Float, py: Float): Int {
        val ix = floor(px).toInt()
        val iy = floor(py).toInt()
        val fx = px - ix
        val fy = py - iy
        fun at(y: Int, x: Int) = if (x in 0 until W && y in 0 until H) v[y * W + x].toFloat() else 0f
        val p = at(iy, ix)
        val q = at(iy + 1, ix)
        val top = p + fx * (at(iy, ix + 1) - p)
        val low = q + fx * (at(iy + 1, ix + 1) - q)
        return round(top + fy * (low - top)).toInt()
    }

    private companion object {
        /** What is copied first: H x W px, the tip at (LEFT, UP). */
        const val H = 130
        const val W = 90
        const val UP = 50
        const val LEFT = 45
    }
}

/** Index [i] mirrored into 0..<n at the first and last one, which are not repeated (BORDER_REFLECT_101). */
internal fun mirror(i: Int, n: Int): Int {
    if (i in 0 until n) return i
    val p = 2 * (n - 1)
    val k = Math.floorMod(i, p)
    return if (k < n) k else p - k
}
