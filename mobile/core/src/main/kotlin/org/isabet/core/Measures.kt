package org.isabet.core

import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.sqrt

/** MediaPipe FaceLandmarker indices (Python measures/landmarks.py, the one place for them). */
object Landmarks {
    const val NUM = 478
    val RIGHT_EYE_EAR = intArrayOf(33, 160, 158, 133, 153, 144) // p1..p6
    val LEFT_EYE_EAR = intArrayOf(362, 385, 387, 263, 373, 380)
    const val RIGHT_IRIS_CENTER = 468
    const val LEFT_IRIS_CENTER = 473
    val RIGHT_IRIS_BOUNDARY = intArrayOf(469, 470, 471, 472) // 0/2 and 1/3 opposite
    val LEFT_IRIS_BOUNDARY = intArrayOf(474, 475, 476, 477)
    const val RIGHT_FACE_EDGE = 234
    const val LEFT_FACE_EDGE = 454
    const val LEFT_BLINK = "eyeBlinkLeft"
    const val RIGHT_BLINK = "eyeBlinkRight"
    const val LEFT_SQUINT = "eyeSquintLeft"
    const val RIGHT_SQUINT = "eyeSquintRight"
}

/** Head pose in degrees: pitch > 0 tilted back, yaw > 0 towards image +x, roll > 0 counter-clockwise. */
data class HeadPose(val pitchDeg: Double, val yawDeg: Double, val rollDeg: Double)

/**
 * The measures of one frame (Python measures/: frame.py, eye.py, pose.py,
 * light.py, scale.py). Points are pixels of the corrected (upright, not
 * mirrored) frame, interleaved x0, y0, x1, y1, ... for all 478 landmarks.
 * MeasuresTest checks every value against the Python code within 1e-6.
 */
object Measures {
    // Numerical guard for "length is zero" in pixels (not a tuning threshold).
    private const val EPS_PX = 1e-6

    private fun dist(p: DoubleArray, a: Int, b: Int) = hypot(p[2 * a] - p[2 * b], p[2 * a + 1] - p[2 * b + 1])

    /** All 478 points finite (Python `_points`); otherwise the eye measures are unknown. */
    private fun allFinite(p: DoubleArray): Boolean = p.size == 2 * Landmarks.NUM && p.all { it.isFinite() }

    /** Eye aspect ratio of p1..p6: (|p2-p6| + |p3-p5|) / (2 |p1-p4|); null when the width is ~0. */
    fun ear(p: DoubleArray, idx: IntArray): Double? {
        val width = dist(p, idx[0], idx[3])
        if (width < EPS_PX) return null
        return (dist(p, idx[1], idx[5]) + dist(p, idx[2], idx[4])) / (2.0 * width)
    }

    /**
     * Horizontal iris diameter: of the two opposite boundary pairs, the one more
     * parallel to the corner line (the eyelids clip the vertical one).
     */
    fun irisDiameterPx(p: DoubleArray, boundary: IntArray, cornerA: Int, cornerB: Int): Double? {
        var ax = p[2 * cornerB] - p[2 * cornerA]
        var ay = p[2 * cornerB + 1] - p[2 * cornerA + 1]
        val axisLen = hypot(ax, ay)
        if (axisLen < EPS_PX) return null
        ax /= axisLen
        ay /= axisLen
        var bestLen: Double? = null
        var bestCos = -1.0
        for ((i, j) in listOf(0 to 2, 1 to 3)) {
            val vx = p[2 * boundary[j]] - p[2 * boundary[i]]
            val vy = p[2 * boundary[j] + 1] - p[2 * boundary[i] + 1]
            val length = hypot(vx, vy)
            if (length < EPS_PX) continue
            val c = kotlin.math.abs(vx * ax + vy * ay) / length
            if (c > bestCos) {
                bestLen = length
                bestCos = c
            }
        }
        return bestLen
    }

    private fun meanValid(values: List<Double?>): Double? {
        val v = values.filterNotNull()
        return if (v.isEmpty()) null else v.sum() / v.size
    }

    /** Face width: cheek points 234 to 454. */
    fun faceWidthPx(p: DoubleArray): Double? {
        if (!allFinite(p)) return null
        val w = dist(p, Landmarks.LEFT_FACE_EDGE, Landmarks.RIGHT_FACE_EDGE)
        return if (w.isFinite() && w >= EPS_PX) w else null
    }

    /** Pitch/yaw/roll from a 4x4 (or 3x3) transformation matrix, rows first; null if degenerate. */
    fun headPose(m: Array<DoubleArray>): HeadPose? {
        val r = rotation(m) ?: return null
        // Python takes the gimbal branch only when -r12 comes out as exactly +-1;
        // the two decompositions round differently there, so within 1e-12 of +-1
        // counts as +-1 (only an exact +-90 deg pitch gets this close).
        val sinB = (-r[1][2]).let { if (kotlin.math.abs(it) >= 1 - 1e-12) kotlin.math.sign(it) else it }
        val b = asin(sinB.coerceIn(-1.0, 1.0))
        val a: Double
        val c: Double
        if (cos(b) > 1e-9) {
            a = atan2(r[0][2], r[2][2])
            c = atan2(r[1][0], r[1][1])
        } else { // gimbal lock: yaw and roll share one axis; all in yaw
            a = atan2(-r[2][0], r[0][0])
            c = 0.0
        }
        return HeadPose(-Math.toDegrees(b), Math.toDegrees(a), Math.toDegrees(c))
    }

    /**
     * The rotation nearest the matrix's 3x3 part (Python: u @ vt of its SVD), as
     * the polar factor M (M^T M)^(-1/2); null if rank-deficient (smallest singular
     * value <= 1e-9 x largest), non-finite or a reflection.
     */
    internal fun rotation(m: Array<DoubleArray>): Array<DoubleArray>? {
        if (!((m.size == 4 && m.all { it.size == 4 }) || (m.size == 3 && m.all { it.size == 3 }))) return null
        if (m.any { row -> row.any { !it.isFinite() } }) return null
        val r = Array(3) { i -> DoubleArray(3) { j -> m[i][j] } }
        val ata = Array(3) { i -> DoubleArray(3) { j -> (0..2).sumOf { k -> r[k][i] * r[k][j] } } }
        val (values, v) = jacobiEigen(ata)
        val s = values.map { sqrt(maxOf(it, 0.0)) }
        // The smallest singular value from the eigenvalues of M^T M loses half its
        // digits; |det M| / (s1 s2) keeps them for the rank check.
        val sorted = s.sortedDescending()
        val sMin = kotlin.math.abs(det3(r)) / (sorted[0] * sorted[1])
        if (sorted[1] <= sorted[0] * 1e-9 || sMin <= sorted[0] * 1e-9) return null
        // (M^T M)^(-1/2) = V diag(1/s) V^T
        val inv = Array(3) { i -> DoubleArray(3) { j -> (0..2).sumOf { k -> v[i][k] / s[k] * v[j][k] } } }
        val rot = Array(3) { i -> DoubleArray(3) { j -> (0..2).sumOf { k -> r[i][k] * inv[k][j] } } }
        if (det3(rot) < 0) return null
        return rot
    }

    private fun det3(a: Array<DoubleArray>): Double =
        a[0][0] * (a[1][1] * a[2][2] - a[1][2] * a[2][1]) -
            a[0][1] * (a[1][0] * a[2][2] - a[1][2] * a[2][0]) +
            a[0][2] * (a[1][0] * a[2][1] - a[1][1] * a[2][0])

    /** Eigenvalues and eigenvectors (columns) of a symmetric 3x3 matrix, cyclic Jacobi. */
    private fun jacobiEigen(input: Array<DoubleArray>): Pair<DoubleArray, Array<DoubleArray>> {
        val a = Array(3) { input[it].copyOf() }
        val v = Array(3) { i -> DoubleArray(3) { j -> if (i == j) 1.0 else 0.0 } }
        repeat(100) {
            val off = a[0][1] * a[0][1] + a[0][2] * a[0][2] + a[1][2] * a[1][2]
            if (off < 1e-30) return@repeat
            for ((p, q) in listOf(0 to 1, 0 to 2, 1 to 2)) {
                if (a[p][q] == 0.0) continue
                val theta = (a[q][q] - a[p][p]) / (2 * a[p][q])
                val t = (if (theta >= 0) 1.0 else -1.0) / (kotlin.math.abs(theta) + sqrt(theta * theta + 1))
                val c = 1 / sqrt(t * t + 1)
                val sn = t * c
                for (k in 0..2) { // A = J^T A J
                    val akp = a[k][p]
                    val akq = a[k][q]
                    a[k][p] = c * akp - sn * akq
                    a[k][q] = sn * akp + c * akq
                }
                for (k in 0..2) {
                    val apk = a[p][k]
                    val aqk = a[q][k]
                    a[p][k] = c * apk - sn * aqk
                    a[q][k] = sn * apk + c * aqk
                }
                for (k in 0..2) {
                    val vkp = v[k][p]
                    val vkq = v[k][q]
                    v[k][p] = c * vkp - sn * vkq
                    v[k][q] = sn * vkp + c * vkq
                }
            }
        }
        return DoubleArray(3) { a[it][it] } to v
    }

    /**
     * Mean BT.601 luma (0..255) inside the bounding box of the face points;
     * `argb` is the corrected frame as Android ARGB ints, row by row.
     */
    fun faceLuma(argb: IntArray, width: Int, height: Int, p: DoubleArray): Double? {
        var minX = Double.POSITIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        var maxY = Double.NEGATIVE_INFINITY
        var any = false
        for (k in 0 until p.size / 2) {
            val x = p[2 * k]
            val y = p[2 * k + 1]
            if (!x.isFinite() || !y.isFinite()) continue
            any = true
            minX = minOf(minX, x); maxX = maxOf(maxX, x); minY = minOf(minY, y); maxY = maxOf(maxY, y)
        }
        if (!any) return null
        val x1 = floor(minX).toInt().coerceIn(0, width)
        val y1 = floor(minY).toInt().coerceIn(0, height)
        val x2 = (ceil(maxX).toInt() + 1).coerceIn(0, width)
        val y2 = (ceil(maxY).toInt() + 1).coerceIn(0, height)
        if (x2 <= x1 || y2 <= y1) return null
        var sum = 0.0
        for (y in y1 until y2) {
            for (x in x1 until x2) {
                val c = argb[y * width + x]
                sum += 0.114 * (c and 0xFF) + 0.587 * ((c shr 8) and 0xFF) + 0.299 * ((c shr 16) and 0xFF)
            }
        }
        return (sum / ((x2 - x1) * (y2 - y1))).coerceIn(0.0, 255.0)
    }

    private fun score(shapes: Map<String, Double>?, name: String): Double? {
        val v = shapes?.get(name) ?: return null
        return if (v.isFinite()) v.coerceIn(0.0, 1.0) else null
    }

    private fun point(p: DoubleArray, idx: Int): Point? {
        val x = p[2 * idx]
        val y = p[2 * idx + 1]
        return if (x.isFinite() && y.isFinite()) Point(x, y) else null
    }

    /**
     * FrameMeasures from the 478 pixel points (null: no face), MediaPipe
     * blendshapes (name -> score) and the transformation matrix. `fPx` at the
     * points' resolution (Scale.focalForFrame); null leaves dist_mm null.
     */
    fun frame(
        tMs: Long,
        i: Int,
        points: DoubleArray?,
        blendshapes: Map<String, Double>?,
        matrix: Array<DoubleArray>?,
        irisMm: Double,
        fPx: Double?,
        faceLuma: Double? = null,
    ): FrameMeasures {
        if (points == null) return FrameMeasures(tMs = tMs, i = i, face = false)
        require(points.size == 2 * Landmarks.NUM) { "need ${Landmarks.NUM} points, got ${points.size / 2}" }
        val ok = allFinite(points)
        val earL = if (ok) ear(points, Landmarks.LEFT_EYE_EAR) else null
        val earR = if (ok) ear(points, Landmarks.RIGHT_EYE_EAR) else null
        val iris = if (!ok) null else meanValid(listOf(
            irisDiameterPx(points, Landmarks.LEFT_IRIS_BOUNDARY, Landmarks.LEFT_EYE_EAR[0], Landmarks.LEFT_EYE_EAR[3]),
            irisDiameterPx(points, Landmarks.RIGHT_IRIS_BOUNDARY, Landmarks.RIGHT_EYE_EAR[0], Landmarks.RIGHT_EYE_EAR[3]),
        ))
        val pose = matrix?.let { headPose(it) }
        return FrameMeasures(
            tMs = tMs,
            i = i,
            face = true,
            earL = earL,
            earR = earR,
            pitchDeg = pose?.pitchDeg,
            yawDeg = pose?.yawDeg,
            rollDeg = pose?.rollDeg,
            irisPx = iris,
            mmPerPx = Scale.mmPerPx(iris, irisMm),
            distMm = Scale.distanceMm(iris, irisMm, fPx),
            eyeL = point(points, Landmarks.LEFT_IRIS_CENTER),
            eyeR = point(points, Landmarks.RIGHT_IRIS_CENTER),
            blinkScoreL = score(blendshapes, Landmarks.LEFT_BLINK),
            blinkScoreR = score(blendshapes, Landmarks.RIGHT_BLINK),
            squintScoreL = score(blendshapes, Landmarks.LEFT_SQUINT),
            squintScoreR = score(blendshapes, Landmarks.RIGHT_SQUINT),
            faceLuma = faceLuma,
            faceWidthPx = faceWidthPx(points),
        )
    }
}
