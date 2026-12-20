package org.isabet.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Fake-marker settings (Python infer/fake_marker.py MarkerSettings): OpenCV HSV
 * (H 0..179, S and V 0..255; hueMin > hueMax wraps around 0), areas in pixels of
 * the frame given to [FakeMarker.detect].
 */
data class MarkerSettings(
    val hueMin: Int = 40, val hueMax: Int = 85,
    val satMin: Int = 120, val satMax: Int = 255,
    val valMin: Int = 80, val valMax: Int = 255,
    val minAreaPx: Double = 100.0,
    val openPx: Int = 3,
    val faceRegionScale: Double = 2.0,
    val markerLengthMm: Double = 5.0, val markerWidthMm: Double = 3.0,
    val areaRatioMin: Double = 0.4, val areaRatioMax: Double = 3.0,
    val aspectMin: Double = 1.0, val aspectMax: Double = 3.0,
    val fillMin: Double = 0.6,
) {
    fun expectedAreaPx(mmPerPx: Double?): Double? =
        if (mmPerPx == null || !mmPerPx.isFinite() || mmPerPx <= 0) null else markerLengthMm * markerWidthMm / (mmPerPx * mmPerPx)

    /**
     * The presets were tuned on 1080 x 1920 frames; on smaller frames the
     * min_area_px noise floor shrinks with the pixel count (the mm size check
     * scales by itself through mm_per_px).
     */
    fun forFrame(width: Int, height: Int, presetLongEdgePx: Double = 1920.0): MarkerSettings {
        val k = maxOf(width, height) / presetLongEdgePx
        return copy(minAreaPx = minAreaPx * k * k)
    }

    companion object {
        /** A preset from :core's resources (app/src/isabet/infer/presets/<name>.json, its one source). */
        fun preset(name: String): MarkerSettings {
            val text = MarkerSettings::class.java.classLoader.getResourceAsStream("presets/$name.json")
                ?.bufferedReader()?.use { it.readText() } ?: error("no fake-marker preset '$name'")
            return from(kotlinx.serialization.json.Json.parseToJsonElement(text) as JsonObject)
        }

        fun from(o: JsonObject): MarkerSettings {
            val d = MarkerSettings()
            fun i(k: String, def: Int) = o[k]?.jsonPrimitive?.int ?: def
            fun n(k: String, def: Double) = o[k]?.jsonPrimitive?.double ?: def
            val size = o["marker_size_mm"]?.jsonArray?.map { it.jsonPrimitive.double }
            return MarkerSettings(
                hueMin = i("hue_min", d.hueMin), hueMax = i("hue_max", d.hueMax),
                satMin = i("sat_min", d.satMin), satMax = i("sat_max", d.satMax),
                valMin = i("val_min", d.valMin), valMax = i("val_max", d.valMax),
                minAreaPx = n("min_area_px", d.minAreaPx), openPx = i("open_px", d.openPx),
                faceRegionScale = n("face_region_scale", d.faceRegionScale),
                markerLengthMm = size?.get(0) ?: d.markerLengthMm, markerWidthMm = size?.get(1) ?: d.markerWidthMm,
                areaRatioMin = n("area_ratio_min", d.areaRatioMin), areaRatioMax = n("area_ratio_max", d.areaRatioMax),
                aspectMin = n("aspect_min", d.aspectMin), aspectMax = n("aspect_max", d.aspectMax),
                fillMin = n("fill_min", d.fillMin),
            )
        }
    }
}

/**
 * Fake tip model, a port of Python infer/fake_marker.py: the largest blob of the
 * marker colour near the face that looks like the marker (size with the
 * calibrated scale, rotated-box aspect and fill). Pure Kotlin on ARGB pixels.
 */
class FakeMarker(val s: MarkerSettings) {
    /** OpenCV's 8-bit BGR->HSV (H 0..179). */
    internal fun hsv(c: Int): Triple<Int, Int, Int> {
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        val v = maxOf(r, g, b)
        val diff = v - minOf(r, g, b)
        val sat = if (v == 0) 0 else (255.0 * diff / v).roundToInt()
        if (diff == 0) return Triple(0, sat, v)
        var h = when (v) {
            r -> 60.0 * (g - b) / diff
            g -> 120.0 + 60.0 * (b - r) / diff
            else -> 240.0 + 60.0 * (r - g) / diff
        }
        if (h < 0) h += 360.0
        return Triple((h / 2).roundToInt() % 180, sat, v)
    }

    private fun inColour(c: Int): Boolean {
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        val v = maxOf(r, g, b)
        if (v < s.valMin || v > s.valMax) return false
        val diff = v - minOf(r, g, b)
        val sat = if (v == 0) 0 else (255.0 * diff / v).roundToInt()
        if (sat < s.satMin || sat > s.satMax) return false
        val h = if (diff == 0) 0 else {
            var hd = when (v) {
                r -> 60.0 * (g - b) / diff
                g -> 120.0 + 60.0 * (b - r) / diff
                else -> 240.0 + 60.0 * (r - g) / diff
            }
            if (hd < 0) hd += 360.0
            (hd / 2).roundToInt() % 180
        }
        return if (s.hueMin <= s.hueMax) h in s.hueMin..s.hueMax else h >= s.hueMin || h <= s.hueMax
    }

    /** (x0, y0, x1, y1): the face box scaled by faceRegionScale about its centre, clipped. */
    fun searchRegion(face: DoubleArray, width: Int, height: Int): IntArray? {
        var fx0 = Double.POSITIVE_INFINITY
        var fy0 = Double.POSITIVE_INFINITY
        var fx1 = Double.NEGATIVE_INFINITY
        var fy1 = Double.NEGATIVE_INFINITY
        for (k in 0 until face.size / 2) {
            val x = face[2 * k]
            val y = face[2 * k + 1]
            if (!x.isFinite() || !y.isFinite()) continue
            fx0 = minOf(fx0, x); fx1 = maxOf(fx1, x); fy0 = minOf(fy0, y); fy1 = maxOf(fy1, y)
        }
        if (!fx0.isFinite()) return null
        val cx = (fx0 + fx1) / 2
        val cy = (fy0 + fy1) / 2
        val hw = (fx1 - fx0) / 2 * s.faceRegionScale
        val hh = (fy1 - fy0) / 2 * s.faceRegionScale
        val x0 = maxOf(0, floor(cx - hw).toInt())
        val y0 = maxOf(0, floor(cy - hh).toInt())
        val x1 = minOf(width, ceil(cx + hw).toInt())
        val y1 = minOf(height, ceil(cy + hh).toInt())
        return if (x1 > x0 && y1 > y0) intArrayOf(x0, y0, x1, y1) else null
    }

    /** Colour mask of the region, then a k x k opening (as cv2.MORPH_OPEN; the border never erodes). */
    internal fun mask(argb: IntArray, width: Int, r: IntArray): BooleanArray {
        val w = r[2] - r[0]
        val h = r[3] - r[1]
        var m = BooleanArray(w * h) { i -> inColour(argb[(r[1] + i / w) * width + r[0] + i % w]) }
        val k = s.openPx
        if (k > 1) {
            val a = (k - 1) / 2 // anchor as OpenCV's kernel centre
            m = morph(m, w, h, k, a, erode = true)
            m = morph(m, w, h, k, a, erode = false)
        }
        return m
    }

    /**
     * Erosion (min) or dilation (max) with a k x k rectangle, pixels outside the
     * region ignored (OpenCV's default border for both): a row pass then a column
     * pass, which is the same window as the rectangle clipped to the region.
     */
    private fun morph(m: BooleanArray, w: Int, h: Int, k: Int, a: Int, erode: Boolean): BooleanArray {
        val rows = BooleanArray(m.size)
        for (y in 0 until h) {
            val o = y * w
            for (x in 0 until w) {
                var v = erode
                for (xx in maxOf(0, x - a)..minOf(w - 1, x + k - 1 - a)) {
                    if (m[o + xx] != erode) { v = !erode; break }
                }
                rows[o + x] = v
            }
        }
        val out = BooleanArray(m.size)
        for (y in 0 until h) {
            for (x in 0 until w) {
                var v = erode
                for (yy in maxOf(0, y - a)..minOf(h - 1, y + k - 1 - a)) {
                    if (rows[yy * w + x] != erode) { v = !erode; break }
                }
                out[y * w + x] = v
            }
        }
        return out
    }

    /** (aspect, fill) in the blob's smallest rotated box; +1 as pixel centres span one pixel less. */
    internal fun shape(xs: IntArray, ys: IntArray, area: Int): Pair<Double, Double> {
        val (w0, h0) = minAreaRect(xs, ys)
        val w = w0 + 1
        val h = h0 + 1
        return maxOf(w, h) / minOf(w, h) to minOf(1.0, area / (w * h))
    }

    /**
     * Detects the marker. `argb`: the corrected frame (Android ARGB ints, row by
     * row); `face`: its 478 landmark pixels interleaved; `mmPerPx`: the calibrated
     * scale for the size check (null: only minAreaPx).
     */
    fun detect(argb: IntArray, width: Int, height: Int, face: DoubleArray?, mmPerPx: Double?): Box? {
        if (face == null) return null
        val r = searchRegion(face, width, height) ?: return null
        val w = r[2] - r[0]
        val h = r[3] - r[1]
        val m = mask(argb, width, r)
        val label = IntArray(m.size)
        val expected = s.expectedAreaPx(mmPerPx)
        var best: Box? = null
        var bestArea = 0
        var next = 0
        val stack = IntArray(m.size)
        val px = IntArray(m.size) // this component's pixels
        for (start in m.indices) { // raster order, as OpenCV's labels
            if (!m[start] || label[start] != 0) continue
            next += 1
            var sp = 0
            stack[sp++] = start
            label[start] = next
            var area = 0
            while (sp > 0) {
                val p = stack[--sp]
                px[area++] = p
                val x = p % w
                val y = p / w
                for (dy in -1..1) for (dx in -1..1) {
                    val xx = x + dx
                    val yy = y + dy
                    if (xx !in 0 until w || yy !in 0 until h) continue
                    val q = yy * w + xx
                    if (m[q] && label[q] == 0) { label[q] = next; stack[sp++] = q }
                }
            }
            if (area < s.minAreaPx || (best != null && area <= bestArea)) continue
            if (expected != null && (area / expected < s.areaRatioMin || area / expected > s.areaRatioMax)) continue
            val xs = IntArray(area) { px[it] % w }
            val ys = IntArray(area) { px[it] / w }
            val (aspect, fill) = shape(xs, ys, area)
            if (aspect < s.aspectMin || aspect > s.aspectMax || fill < s.fillMin) continue
            val bx0 = xs.min()
            val by0 = ys.min()
            best = Box(
                (bx0 + r[0]).toDouble(), (by0 + r[1]).toDouble(),
                (xs.max() + 1 + r[0]).toDouble(), (ys.max() + 1 + r[1]).toDouble(), fill, "tip",
            )
            bestArea = area
        }
        return best
    }

    companion object {
        /** Width and height of the smallest rotated rectangle around the points (rotating calipers on the hull). */
        fun minAreaRect(xs: IntArray, ys: IntArray): Pair<Double, Double> {
            val pts = xs.indices.map { xs[it].toLong() to ys[it].toLong() }.distinct().sortedWith(compareBy({ it.first }, { it.second }))
            if (pts.size == 1) return 0.0 to 0.0
            fun cross(o: Pair<Long, Long>, a: Pair<Long, Long>, b: Pair<Long, Long>) =
                (a.first - o.first) * (b.second - o.second) - (a.second - o.second) * (b.first - o.first)
            val lower = ArrayList<Pair<Long, Long>>()
            for (p in pts) { while (lower.size >= 2 && cross(lower[lower.size - 2], lower.last(), p) <= 0) lower.removeAt(lower.size - 1); lower.add(p) }
            val upper = ArrayList<Pair<Long, Long>>()
            for (p in pts.asReversed()) { while (upper.size >= 2 && cross(upper[upper.size - 2], upper.last(), p) <= 0) upper.removeAt(upper.size - 1); upper.add(p) }
            val hull = lower.dropLast(1) + upper.dropLast(1)
            if (hull.size == 2) { // a line of pixels
                return kotlin.math.hypot((hull[1].first - hull[0].first).toDouble(), (hull[1].second - hull[0].second).toDouble()) to 0.0
            }
            var best = Double.POSITIVE_INFINITY
            var bw = 0.0
            var bh = 0.0
            for (i in hull.indices) {
                val a = hull[i]
                val b = hull[(i + 1) % hull.size]
                val ex = (b.first - a.first).toDouble()
                val ey = (b.second - a.second).toDouble()
                val len = kotlin.math.hypot(ex, ey)
                val ux = ex / len
                val uy = ey / len
                var minU = Double.POSITIVE_INFINITY; var maxU = Double.NEGATIVE_INFINITY
                var minV = Double.POSITIVE_INFINITY; var maxV = Double.NEGATIVE_INFINITY
                for (p in hull) {
                    val u = p.first * ux + p.second * uy
                    val v = -p.first * uy + p.second * ux
                    minU = minOf(minU, u); maxU = maxOf(maxU, u); minV = minOf(minV, v); maxV = maxOf(maxV, v)
                }
                val area = (maxU - minU) * (maxV - minV)
                if (area < best) { best = area; bw = maxU - minU; bh = maxV - minV }
            }
            return bw to bh
        }
    }
}
