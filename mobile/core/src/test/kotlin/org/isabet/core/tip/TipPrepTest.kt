package org.isabet.core.tip

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertTrue

/**
 * The faster [Letterbox.fill] and [Cropper.fill] give exactly the floats of
 * the plain per-pixel versions they replaced (copied below unchanged, apart
 * from taking the geometry as arguments), on random frames.
 */
class TipPrepTest {
    private object Legacy {
        fun taps(src: Int, dst: Int): Pair<IntArray, FloatArray> {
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
            return i0 to f
        }

        /** Fills [out] (NCHW, RGB, value / 255, [3 * L.size * L.size]) from [img] (L.frameW x L.frameH). */
        fun fill(L: Letterbox, img: RgbaImage, out: FloatArray, pad: Int) {
            require(img.width == L.frameW && img.height == L.frameH) { "frame ${img.width}x${img.height}, letterbox for ${L.frameW}x$L.frameH" }
            val plane = L.size * L.size
            require(out.size == 3 * plane)
            val g = pad / 255f
            java.util.Arrays.fill(out, g)
            val buf = img.buf
            val (xsI, xsF) = taps(L.frameW, L.newW)
            val (ysI, ysF) = taps(L.frameH, L.newH)
            val rowBytes = L.frameW * 4
            for (y in 0 until L.newH) {
                val sy = ysI[y]
                val fy = ysF[y]
                val sy1 = min(sy + 1, L.frameH - 1)
                val r0 = sy * rowBytes
                val r1 = sy1 * rowBytes
                val o = (L.top + y) * L.size + L.left
                for (x in 0 until L.newW) {
                    val sx = xsI[x]
                    val fx = xsF[x]
                    val a = r0 + sx * 4
                    val b = r0 + min(sx + 1, L.frameW - 1) * 4
                    val c = r1 + sx * 4
                    val d = r1 + min(sx + 1, L.frameW - 1) * 4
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

        /** Fills [out] (NCHW, RGB, value / 255, [3 * size * size]). */
        fun crop(pad: Int, img: RgbaImage, g: CropGeom, out: FloatArray) {
            var small = IntArray(0)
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

    private fun frame(w: Int, h: Int, seed: Int): RgbaImage {
        val r = Random(seed)
        val b = java.nio.ByteBuffer.allocateDirect(w * h * 4)
        val bytes = ByteArray(w * h * 4).also { r.nextBytes(it) }
        b.put(bytes).rewind()
        return RgbaImage(b, w, h)
    }

    private fun same(a: FloatArray, b: FloatArray, what: String) {
        var bad = 0
        for (i in a.indices) if (a[i].toRawBits() != b[i].toRawBits()) bad++
        assertTrue(bad == 0) { "$what: $bad of ${a.size} values differ" }
    }

    @Test
    fun `letterbox is bit-identical to the per-pixel version`() {
        for ((w, h) in listOf(720 to 1280, 1080 to 1920, 1280 to 720, 641 to 997)) {
            val img = frame(w, h, w + h)
            val lb = Letterbox(w, h)
            val a = FloatArray(3 * lb.size * lb.size)
            val b = FloatArray(a.size)
            lb.fill(img, a, 114)
            Legacy.fill(lb, img, b, 114)
            same(a, b, "letterbox ${w}x$h")
            lb.fill(frame(w, h, 7), a, 114) // reused buffers, new frame
            Legacy.fill(lb, frame(w, h, 7), b, 114)
            same(a, b, "letterbox ${w}x$h again")
        }
    }

    @Test
    fun `crop is bit-identical to the per-pixel version`() {
        val r = Random(3)
        val cropper = Cropper(114)
        for ((w, h) in listOf(720 to 1280, 1080 to 1920)) {
            val img = frame(w, h, w)
            repeat(300) { i ->
                // sides from tiny (no averaging) to most of the frame (n up to 8), centres partly or fully outside
                val side = 8.0 + r.nextDouble() * (if (i % 3 == 0) 1500.0 else 300.0)
                val cx = -200.0 + r.nextDouble() * (w + 400)
                val cy = -200.0 + r.nextDouble() * (h + 400)
                val box = org.isabet.core.Box(cx - side / 2, cy - side / 2, cx + side / 2, cy + side / 2, 0.9, "bottle")
                val g = CropGeom.of(box, 0.25, 320)
                val a = FloatArray(3 * 320 * 320)
                val b = FloatArray(a.size)
                cropper.fill(img, g, a)
                Legacy.crop(114, img, g, b)
                same(a, b, "crop ${w}x$h #$i n=${g.n} side=$side c=($cx, $cy)")
            }
        }
    }
}
