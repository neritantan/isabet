package org.isabet.app

import android.util.Log
import org.isabet.core.drop.Correlation
import org.isabet.core.drop.KotlinCorrelation
import org.isabet.core.drop.Piece
import org.isabet.core.drop.Places
import org.opencv.android.OpenCVLoader
import org.opencv.core.Core
import org.opencv.core.CvException
import org.opencv.core.CvType
import org.opencv.core.Mat
import kotlin.math.abs
import kotlin.math.round

/**
 * The sums of the finder's matching ([Correlation]) with OpenCV's Fourier transform: the
 * work depends on the size of the image, not on how many places there are times how big
 * the part is. In 64-bit numbers the sums are off by some 1e-8 at most (matchTemplate's 32 bits
 * can be off by whole units), so rounded they are the exact whole numbers and the
 * decisions are those of the Kotlin code. Should one ever be further off than [SURE],
 * Kotlin works that call out.
 *
 * Get one from [orKotlin], which loads the library and compares the two. Use from one thread.
 */
class OpenCvCorrelation : Correlation {
    private val exact = KotlinCorrelation()

    /** The transform of the pixels less 128, with zeros up to [w] x [h]. */
    private class Spectrum(val of: Piece, val w: Int, val h: Int, val m: Mat)

    private var image: Spectrum? = null
    private val parts = ArrayDeque<Spectrum>() // newest last
    private val product = Mat()
    private val result = Mat()
    private var pixels = DoubleArray(0)
    private var sums = DoubleArray(0)

    /** Calls that Kotlin worked out because a sum was not close to a whole number. */
    var unsure = 0
        private set

    override fun sums(image: Piece, part: Piece, at: Places, out: IntArray) {
        val w = Core.getOptimalDFTSize(image.w)
        val h = Core.getOptimalDFTSize(image.h)
        val a = this.image?.takeIf { it.of.same(image) } ?: run {
            this.image?.m?.release()
            spectrum(image, w, h).also { this.image = it }
        }
        val b = parts.firstOrNull { it.w == w && it.h == h && it.of.same(part) } ?: run {
            if (parts.size >= MOST_PARTS) parts.removeFirst().m.release()
            spectrum(part, w, h).also(parts::addLast)
        }
        Core.mulSpectrums(a.m, b.m, product, 0, true)
        Core.dft(product, result, Core.DFT_INVERSE or Core.DFT_SCALE, at.y0 + at.h)
        val n = at.w * at.h
        if (sums.size != n) sums = DoubleArray(n)
        val v = sums
        val seen = result.submat(at.y0, at.y0 + at.h, at.x0, at.x0 + at.w)
        seen.get(0, 0, v)
        seen.release()
        for (i in 0 until n) {
            val r = round(v[i])
            if (!(abs(v[i] - r) < SURE)) {
                unsure++
                return exact.sums(image, part, at, out)
            }
            out[i] = r.toInt()
        }
    }

    private fun spectrum(p: Piece, w: Int, h: Int): Spectrum {
        if (pixels.size != w * h) pixels = DoubleArray(w * h) else pixels.fill(0.0)
        for (y in 0 until p.h) {
            val from = p.off + y * p.stride
            for (x in 0 until p.w) pixels[y * w + x] = ((p.px[from + x].toInt() and 0xFF) - 128).toDouble()
        }
        val m = Mat(h, w, CvType.CV_64FC1)
        m.put(0, 0, *pixels)
        Core.dft(m, m, 0, p.h)
        return Spectrum(p, w, h, m)
    }

    /** Compares it with Kotlin, bright, dark and mixed pixels; the first difference, or null. */
    private fun differs(): String? {
        val random = java.util.Random(1)
        fun noise(n: Int) = ByteArray(n).also(random::nextBytes)
        val all = listOf<(Int) -> ByteArray>(::noise, { ByteArray(it) }, { n -> ByteArray(n) { -1 } }, { n -> ByteArray(n) { (it % 251).toByte() } })
        for ((k, make) in all.withIndex()) for (big in listOf(true, false)) {
            val image = Piece(make(WIDTH * 200), 3 * WIDTH + 7, WIDTH, if (big) 160 else 61, if (big) 180 else 50)
            val part = Piece(make(WIDTH * 200), 5, WIDTH, if (big) 57 else 21, if (big) 80 else 30)
            // twice from the same image: the second uses what is kept
            for (at in listOf(Places(0, 0, 9, 11), Places(image.w - part.w - 5, image.h - part.h - 7, 6, 8))) {
                val want = IntArray(at.w * at.h).also { exact.sums(image, part, at, it) }
                val got = IntArray(at.w * at.h).also { sums(image, part, at, it) }
                if (!want.contentEquals(got)) return "sums differ from the Kotlin code (pixels $k, big $big)"
            }
        }
        return if (unsure > 0) "sums are not close to whole numbers" else null
    }

    companion object {
        private const val WIDTH = 200
        private const val SURE = 0.1

        /** The 13 sizes of the check after a drop, and some more. */
        private const val MOST_PARTS = 16
        private const val TAG = GuidanceActivity.DROP_TAG

        /** The OpenCV sums, or [KotlinCorrelation] when the library does not load or differs. Says in the log which one. */
        fun orKotlin(): Correlation {
            val why = try {
                if (OpenCVLoader.initLocal()) {
                    Core.setNumThreads(1) // the tip models need the other cores
                    val c = OpenCvCorrelation()
                    val d = c.differs()
                    if (d == null) {
                        Log.i(TAG, "matching: OpenCV ${Core.getVersionString()}, the same sums as Kotlin")
                        return c
                    }
                    d
                } else {
                    "library not loaded"
                }
            } catch (e: LinkageError) {
                e.toString()
            } catch (e: CvException) {
                e.toString()
            }
            Log.w(TAG, "matching: Kotlin, no OpenCV: $why")
            return KotlinCorrelation()
        }
    }
}
