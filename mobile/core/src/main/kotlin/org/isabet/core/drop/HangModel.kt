package org.isabet.core.drop

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Length of the drop hanging from the nozzle, 0..4 (Python drop_trace.HangModel):
 * the mean of a few small networks. Each is 4 times (3 x 3 convolution, group
 * norm, ReLU) with the size halved after the 1st, 2nd and 4th, then two full
 * layers and four sigmoids, "longer than 1, 2, 3, 4 mm", which are added up.
 *
 * The weights come from recordings of a person's face, so they are not in the
 * repo; [read] takes them from a file. Keeps its buffers; use from one thread.
 */
class HangModel private constructor(private val nets: List<Net>) {
    /** [picture]: [H] x [W] grey values, row by row (see [HangLook]). */
    fun length(picture: IntArray): Double {
        require(picture.size == H * W)
        val mean = picture.sum().toDouble() / picture.size
        var far = 0.0
        for (v in picture) far += (v - mean) * (v - mean)
        val scale = 1 / (sqrt(far / (picture.size - 1)) + 6)
        val x = FloatArray(H * W) { ((picture[it] - mean) * scale).toFloat() }
        return nets.sumOf { it.length(x) } / nets.size
    }

    /** A convolution with its group norm and ReLU, on planes of [h] x [w]. */
    private class Layer(private val planesIn: Int, planes: Int, private val h: Int, private val w: Int, next: (Int) -> FloatArray) {
        private val weight = next(planes * planesIn * 9)
        private val bias = next(planes)
        private val gain = next(planes)
        private val offset = next(planes)

        /** What each of the 9 weights sees of an input plane: the plane moved by up to a pixel, 0 where it ends. */
        private val seen = Array(planesIn * 9) { FloatArray(h * w) }
        val out = Array(planes) { FloatArray(h * w) }

        fun input(c: Int, plane: FloatArray) {
            for (i in 0 until 9) {
                val dy = i / 3 - 1
                val dx = i % 3 - 1
                val to = seen[c * 9 + i]
                val by = dy * w + dx
                plane.copyInto(to, max(0, -by), max(0, by), h * w - max(0, -by))
                if (dy != 0) (if (dy < 0) 0 else h - 1).let { to.fill(0f, it * w, it * w + w) }
                if (dx != 0) for (y in 0 until h) to[y * w + if (dx < 0) 0 else w - 1] = 0f
            }
        }

        fun run() {
            for (o in out.indices) {
                out[o].fill(bias[o])
                for (i in 0 until planesIn) add(out[o], i, (o * planesIn + i) * 9)
            }
            for (g in out.indices step out.size / GROUPS) norm(g, g + out.size / GROUPS)
        }

        /**
         * One input plane's share. Nearly all the time goes here: every array has the
         * same index, counted from 0, which is what compilers turn into vectors.
         */
        private fun add(s: FloatArray, i: Int, k: Int) {
            val a = seen[i * 9]
            val b = seen[i * 9 + 1]
            val c = seen[i * 9 + 2]
            val d = seen[i * 9 + 3]
            val e = seen[i * 9 + 4]
            val f = seen[i * 9 + 5]
            val g = seen[i * 9 + 6]
            val q = seen[i * 9 + 7]
            val r = seen[i * 9 + 8]
            val wa = weight[k]
            val wb = weight[k + 1]
            val wc = weight[k + 2]
            val wd = weight[k + 3]
            val we = weight[k + 4]
            val wf = weight[k + 5]
            val wg = weight[k + 6]
            val wq = weight[k + 7]
            val wr = weight[k + 8]
            for (p in s.indices) {
                s[p] += wa * a[p] + wb * b[p] + wc * c[p] + wd * d[p] + we * e[p] + wf * f[p] + wg * g[p] + wq * q[p] + wr * r[p]
            }
        }

        /** Planes c0..<c1 to mean 0 and variance 1 together, then each its gain and offset, then ReLU. */
        private fun norm(c0: Int, c1: Int) {
            val n = (c1 - c0) * h * w
            var s = 0.0
            for (c in c0 until c1) for (v in out[c]) s += v
            val mean = s / n
            var far = 0.0
            for (c in c0 until c1) for (v in out[c]) far += (v - mean) * (v - mean)
            val scale = 1 / sqrt(far / n + 1e-5)
            for (c in c0 until c1) {
                val v = out[c]
                val a = (gain[c] * scale).toFloat()
                val b = (offset[c] - gain[c] * scale * mean).toFloat()
                for (p in v.indices) v[p] = max(0f, a * v[p] + b)
            }
        }
    }

    private class Net(widths: IntArray, next: (Int) -> FloatArray) {
        private val first = Layer(1, widths[0], H, W, next)
        private val second = Layer(widths[0], widths[1], H / 2, W / 2, next)
        private val third = Layer(widths[1], widths[2], H / 4, W / 4, next)
        private val fourth = Layer(widths[2], widths[3], H / 4, W / 4, next)
        private val flat = FloatArray(widths[3] * (H / 8) * (W / 8))
        private val middle = FloatArray(widths[4])
        private val w1 = next(middle.size * flat.size)
        private val b1 = next(middle.size)
        private val w2 = next(4 * middle.size)
        private val b2 = next(4)

        fun length(x: FloatArray): Double {
            first.input(0, x)
            first.run()
            first.out.forEachIndexed { c, v -> second.input(c, halve(v, H, W)) }
            second.run()
            second.out.forEachIndexed { c, v -> third.input(c, halve(v, H / 2, W / 2)) }
            third.run()
            third.out.forEachIndexed(fourth::input)
            fourth.run()
            fourth.out.forEachIndexed { c, v -> halve(v, H / 4, W / 4).copyInto(flat, c * (H / 8) * (W / 8)) }
            for (o in middle.indices) middle[o] = max(0f, dot(w1, o * flat.size, flat) + b1[o])
            return (0 until 4).sumOf { 1 / (1 + exp(-(dot(w2, it * middle.size, middle) + b2[it]).toDouble())) }
        }

        private fun dot(w: FloatArray, from: Int, x: FloatArray): Float {
            var s = 0f
            for (i in x.indices) s += w[from + i] * x[i]
            return s
        }

        /** The largest of every 2 x 2; an odd last column is left out. */
        private fun halve(v: FloatArray, h: Int, w: Int) = FloatArray((h / 2) * (w / 2)) {
            val a = it / (w / 2) * 2 * w + it % (w / 2) * 2
            max(max(v[a], v[a + 1]), max(v[a + w], v[a + w + 1]))
        }
    }

    companion object {
        /** The picture: [H] x [W] px of [MM] mm, from [UP_MM] above the tip and [LEFT_MM] beside it. */
        const val H = 40
        const val W = 30
        internal const val MM = 0.33
        internal const val UP_MM = 4.0
        internal const val LEFT_MM = 4.95
        private const val GROUPS = 4
        private const val MAGIC = "ISDROP01"

        /**
         * A model file, little endian: [MAGIC], the number of networks, then for
         * each its five widths (planes of the four layers, size of the full one)
         * and its weights as floats, layer by layer.
         */
        fun read(file: ByteArray): HangModel {
            require(file.size > 12 && String(file, 0, 8, Charsets.US_ASCII) == MAGIC) { "not a hanging-drop model" }
            val b = ByteBuffer.wrap(file, 8, file.size - 8).order(ByteOrder.LITTLE_ENDIAN)
            val nets = List(b.int) { Net(IntArray(5) { b.int }) { n -> FloatArray(n) { b.float } } }
            require(!b.hasRemaining()) { "${b.remaining()} bytes left over in the hanging-drop model" }
            return HangModel(nets)
        }
    }
}
