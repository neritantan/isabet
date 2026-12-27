package org.isabet.app

import android.util.Log
import org.isabet.core.drop.Area
import org.isabet.core.drop.Background
import org.isabet.core.drop.DropTimes
import org.isabet.core.drop.Grey
import org.isabet.core.drop.GreyStrip
import org.isabet.core.drop.KotlinBackground
import org.isabet.core.drop.timed
import org.opencv.android.OpenCVLoader
import org.opencv.core.Core
import org.opencv.core.CvException
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Rect
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import org.opencv.video.DISOpticalFlow
import kotlin.math.max
import kotlin.math.min

/**
 * The drop finder's image step on the OpenCV library (org.opencv:opencv, the
 * version the Python reference runs on), with the same calls as Python
 * drop_fall.background. Results are read only inside the area, so the warp and
 * the 41 px median run on it plus the 20 px the median sees. Mats are kept:
 * the pixels once for the largest strip, the views per area.
 *
 * Get one from [orKotlin], which loads the library. Use from one thread.
 */
class OpenCvBackground : Background {
    override var times: DropTimes? = null

    private val flow = DISOpticalFlow.create(DISOpticalFlow.PRESET_FAST)
    private val motion = Mat()
    private val noMap = Mat()
    private val three = Size(3.0, 3.0)

    /** The images' pixels, at the largest size seen so far. */
    private class Pixels(val w: Int, val h: Int) {
        private fun bytes() = Mat(h, w, CvType.CV_8UC1)
        val raw = bytes()
        val a = bytes()
        val b = bytes()
        val c = bytes()
        val v = bytes()
        val e = bytes()
        val e0 = bytes()
        val e1 = bytes()
        val coarse = Mat(h / 8, w / 8, CvType.CV_32FC2)
        val steady = Mat(h / 8, w / 8, CvType.CV_32FC2)
        val moved = Mat(h, w, CvType.CV_32FC2)
        val map = Mat(h, w, CvType.CV_32FC2)
        val grid = Mat(h, w, CvType.CV_32FC2).also { g ->
            g.put(0, 0, FloatArray(w * h * 2) { i -> (if (i % 2 == 0) i / 2 % w else i / 2 / w).toFloat() })
        }
        val copy = ByteArray(w * h)
        val kept = List(4) { ByteArray(w * h) }
    }

    /**
     * Views of the pixels for one [Area]: the whole image (full width, so the
     * rows lie next to each other as the flow needs), the "wide" window (the
     * area and what its medians see) and the area inside each.
     */
    private class Views(p: Pixels, val area: Area) {
        private val wx0 = max(0, area.x0 - Background.REACH)
        private val wy0 = max(0, area.y0 - Background.REACH)
        private val wide = Rect(wx0, wy0, min(area.w, area.x1 + Background.REACH) - wx0, min(area.h, area.y1 + Background.REACH) - wy0)
        private val inImage = Rect(area.x0, area.y0, area.x1 - area.x0, area.y1 - area.y0)
        private val inWide = Rect(area.x0 - wx0, area.y0 - wy0, inImage.width, inImage.height)
        private fun whole(m: Mat) = m.rowRange(0, area.h)

        val raw = whole(p.raw)
        val a = whole(p.a)
        val b = whole(p.b)
        val c = whole(p.c)
        val coarse = p.coarse.rowRange(0, area.h / 8)
        val steady = p.steady.rowRange(0, area.h / 8)
        val moved = whole(p.moved)
        val size = Size(area.w.toDouble(), area.h.toDouble())
        val coarseSize = Size((area.w / 8).toDouble(), (area.h / 8).toDouble())

        val aWide = p.a.submat(wide)
        val cWide = p.c.submat(wide)
        val movedWide = p.moved.submat(wide)
        val gridWide = p.grid.submat(wide)
        private val corner = Rect(0, 0, wide.width, wide.height)
        val map = p.map.submat(corner)
        val v = p.v.submat(corner)
        val e = p.e.submat(corner)
        val e0 = p.e0.submat(corner)
        val e1 = p.e1.submat(corner)

        val aIn = p.a.submat(inImage)
        val cIn = p.c.submat(inImage)
        val vIn = p.v.submat(inWide)
        val e0In = p.e0.submat(inWide)
        val e1In = p.e1.submat(inWide)
    }

    private var pixels: Pixels? = null
    private val views = HashMap<Area, Views>()
    private lateinit var view: Views

    override fun frame(strip: GreyStrip, x: Int, y: Int, area: Area, out: Grey) {
        val p = pixels?.takeIf { it.w == area.w && it.h >= area.h } ?: Pixels(area.w, max(area.h, STRIP_H)).also {
            pixels = it
            views.clear()
        }
        // The area follows the bottle box's size, so a few dozen come up again and again.
        if (views.size > MAX_VIEWS) views.clear()
        val z = views.getOrPut(area) { Views(p, area) }
        view = z
        timed(times, DropTimes.SMOOTH) {
            smooth(strip, x, y, p, z, z.a)
            val a = p.kept[0]
            z.aIn.get(0, 0, a)
            var i = 0
            for (r in area.y0 until area.y1) for (o in r * area.w + area.x0 until r * area.w + area.x1) out.v[o] = a[i++].toInt() and 0xFF
        }
    }

    private fun smooth(s: GreyStrip, x: Int, y: Int, p: Pixels, z: Views, out: Mat) {
        val w = z.area.w
        for (r in 0 until z.area.h) System.arraycopy(s.grey, (y + r) * s.width + x, p.copy, r * w, w)
        z.raw.put(0, 0, p.copy, 0, w * z.area.h)
        // ISOLATED: the view ends where the image ends; the rows below it are not part of it.
        Imgproc.GaussianBlur(z.raw, out, three, 0.0, 0.0, Core.BORDER_DEFAULT or Core.BORDER_ISOLATED)
    }

    override fun neighbour(strip: GreyStrip, x: Int, y: Int, dx: Int, dy: Int, out: Grey) {
        val p = pixels!!
        val z = view
        val t = times
        val still = dx == 0 && dy == 0
        timed(t, DropTimes.SMOOTH) { smooth(strip, x, y, p, z, if (still) z.c else z.b) }
        if (!still) timed(t, DropTimes.WARP) { shift(z, dx, dy) }
        timed(t, DropTimes.FLOW) {
            // calc takes a flow of the right size as its first guess, which would
            // change the result: hand it an empty one (Python passes None).
            motion.release()
            flow.calc(z.a, z.c, motion)
        }
        timed(t, DropTimes.WARP) {
            Imgproc.resize(motion, z.coarse, z.coarseSize, 0.0, 0.0, Imgproc.INTER_AREA)
            Imgproc.medianBlur(z.coarse, z.steady, 5)
            Imgproc.resize(z.steady, z.moved, z.size, 0.0, 0.0, Imgproc.INTER_LINEAR)
            Core.add(z.gridWide, z.movedWide, z.map)
            Imgproc.remap(z.c, z.v, z.map, noMap, Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE)
            Core.absdiff(z.aWide, z.cWide, z.e)
        }
        timed(t, DropTimes.MEDIAN) { Imgproc.medianBlur(z.e, z.e0, MEDIAN) }
        timed(t, DropTimes.WARP) { Core.absdiff(z.aWide, z.v, z.e) }
        timed(t, DropTimes.MEDIAN) { Imgproc.medianBlur(z.e, z.e1, MEDIAN) }
        timed(t, DropTimes.WARP) {
            // The flow only where the wide surroundings need it (as KotlinBackground).
            val (c, v, e0, e1) = p.kept
            z.cIn.get(0, 0, c)
            z.vIn.get(0, 0, v)
            z.e0In.get(0, 0, e0)
            z.e1In.get(0, 0, e1)
            val area = z.area
            var i = 0
            for (r in area.y0 until area.y1) for (o in r * area.w + area.x0 until r * area.w + area.x1) {
                val still0 = (e0[i].toInt() and 0xFF) <= (e1[i].toInt() and 0xFF) + 1
                out.v[o] = (if (still0) c[i] else v[i]).toInt() and 0xFF
                i++
            }
        }
    }

    /** c(x, y) = b(x - dx, y - dy), edge pixels repeated. */
    private fun shift(z: Views, dx: Int, dy: Int) {
        val w = z.area.w
        val h = z.area.h
        val sx = dx.coerceIn(1 - w, w - 1)
        val sy = dy.coerceIn(1 - h, h - 1)
        val left = max(0, sx)
        val right = max(0, -sx)
        val top = max(0, sy)
        val bottom = max(0, -sy)
        val part = z.b.submat(Rect(right, bottom, w - left - right, h - top - bottom))
        Core.copyMakeBorder(part, z.c, top, bottom, left, right, Core.BORDER_REPLICATE or Core.BORDER_ISOLATED)
        part.release()
    }

    companion object {
        private const val MEDIAN = 2 * Background.REACH + 1
        private const val STRIP_H = 310
        private const val MAX_VIEWS = 64

        /**
         * The OpenCV step, or [KotlinBackground] when the library does not load
         * (it is packaged for arm64-v8a only). Says in the log which one.
         */
        fun orKotlin(): Background {
            val t0 = System.nanoTime()
            val why = try {
                if (OpenCVLoader.initLocal()) {
                    Core.setNumThreads(1) // the tip models need the other cores
                    val b = OpenCvBackground()
                    b.tryOut()
                    Log.i(TAG, "background: OpenCV ${Core.getVersionString()}, ready in %.0f ms".format((System.nanoTime() - t0) / 1e6))
                    return b
                }
                "library not loaded"
            } catch (e: LinkageError) {
                e.toString()
            } catch (e: CvException) {
                e.toString()
            }
            Log.w(TAG, "background: Kotlin, no OpenCV: $why")
            return KotlinBackground()
        }

        private const val TAG = GuidanceActivity.DROP_TAG
    }

    /** One made-up frame, so that a call that does not work shows here and not in a session. */
    private fun tryOut() {
        val s = GreyStrip(0, 0, 0, GreyStrip.WIDTH, GreyStrip.HEIGHT, ByteArray(GreyStrip.WIDTH * GreyStrip.HEIGHT) { (it % 251).toByte() })
        val area = Area(160, STRIP_H, 40, 121, 28, 288)
        val out = Grey(area.w, area.h)
        frame(s, 60, 60, area, out)
        neighbour(s, 58, 61, 2, -1, out)
    }
}
