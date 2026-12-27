// Flow and Refinement below are a Kotlin port of parts of OpenCV 5.1
// (modules/video/src/dis_flow.cpp and variational_refinement.cpp), changed to
// what the drop finder needs. The notice of those files:
//
//                           License Agreement
//                For Open Source Computer Vision Library
//
// Copyright (C) 2000-2008, Intel Corporation, all rights reserved.
// Copyright (C) 2009, Willow Garage Inc., all rights reserved.
// Third party copyrights are property of their respective owners.
//
// Redistribution and use in source and binary forms, with or without modification,
// are permitted provided that the following conditions are met:
//
//   * Redistribution's of source code must retain the above copyright notice,
//     this list of conditions and the following disclaimer.
//
//   * Redistribution's in binary form must reproduce the above copyright notice,
//     this list of conditions and the following disclaimer in the documentation
//     and/or other materials provided with the distribution.
//
//   * The name of the copyright holders may not be used to endorse or promote products
//     derived from this software without specific prior written permission.
//
// This software is provided by the copyright holders and contributors "as is" and
// any express or implied warranties, including, but not limited to, the implied
// warranties of merchantability and fitness for a particular purpose are disclaimed.
// In no event shall the Intel Corporation or contributors be liable for any direct,
// indirect, incidental, special, exemplary, or consequential damages
// (including, but not limited to, procurement of substitute goods or services;
// loss of use, data, or profits; or business interruption) however caused
// and on any theory of liability, whether in contract, strict liability,
// or tort (including negligence or otherwise) arising in any way out of
// the use of this software, even if advised of the possibility of such damage.

package org.isabet.core.drop

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Dense optical flow between two 8-bit images: a port of OpenCV's
 * DISOpticalFlow at PRESET_FAST (the notice above), with its defaults: finest scale
 * 1/4, 8 x 8 patches every 4 px, 16 descent steps, 5 refinement rounds.
 * Sums run in OpenCV's order, so the results agree to float rounding.
 *
 * Keeps its buffers; use from one thread.
 */
internal class Flow {
    /** One pyramid level of the image size in use. */
    private class Level(val w: Int, val h: Int) {
        val i0 = Grey(w, h)
        val i1 = Grey(w, h)
        val ext = IntArray((w + 2 * EDGE) * (h + 2 * EDGE)) // i1 with repeated edges
        val gx = IntArray(w * h) // gradients of i0
        val gy = IntArray(w * h)
        val u = Plane(w, h)
        val v = Plane(w, h)
        val ws = 1 + (w - PATCH) / STEP // patches across and down
        val hs = 1 + (h - PATCH) / STEP
        val su = FloatArray(ws * hs)
        val sv = FloatArray(ws * hs)
        // per patch: sums of gx gx, gy gy, gx gy, gx, gy
        val xx = FloatArray(ws * hs)
        val yy = FloatArray(ws * hs)
        val xy = FloatArray(ws * hs)
        val sx = FloatArray(ws * hs)
        val sy = FloatArray(ws * hs)
        val refine = Refinement(w, h)
    }

    private var w = 0
    private var h = 0
    private var levels: List<Level> = emptyList() // from the finest (1/4) to the coarsest

    // results of one patch comparison
    private var dU = 0f
    private var dV = 0f
    private var ssd = 0f

    private fun size(width: Int, height: Int) {
        if (width == w && height == h) return
        w = width
        h = height
        val longest = (ln(max(w, h) / (4.0 * PATCH)) / ln(2.0) + 0.5).toInt()
        val deepest = (ln((min(w, h) / PATCH).toDouble()) / ln(2.0)).toInt()
        val coarsest = min(longest, deepest)
        require(coarsest >= FINEST) { "image too small for the flow: ${w}x$h" }
        var lw = w shr FINEST
        var lh = h shr FINEST
        levels = List(coarsest - FINEST + 1) { Level(lw, lh).also { lw /= 2; lh /= 2 } }
    }

    /** The image the flow starts from; kept for the following [to] calls. */
    fun from(a: Grey) {
        size(a.w, a.h)
        levels.forEachIndexed { i, l ->
            Images.shrink(if (i == 0) a else levels[i - 1].i0, l.i0)
            gradients(l)
            tensors(l)
        }
    }

    /** Flow from the image given to [from] to [b]: b(x + u, y + v) looks like a(x, y). */
    fun to(b: Grey, u: Plane, v: Plane) {
        require(b.w == w && b.h == h)
        levels.forEachIndexed { i, l ->
            Images.shrink(if (i == 0) b else levels[i - 1].i1, l.i1)
            val ew = l.w + 2 * EDGE
            for (y in 0 until l.h + 2 * EDGE) {
                val r = (y - EDGE).coerceIn(0, l.h - 1) * l.w
                for (x in 0 until ew) l.ext[y * ew + x] = l.i1.v[r + (x - EDGE).coerceIn(0, l.w - 1)]
            }
        }
        val top = levels.last()
        top.u.v.fill(0f)
        top.v.v.fill(0f)
        for (i in levels.indices.reversed()) {
            val l = levels[i]
            search(l)
            densify(l)
            l.refine.run(l.i0, l.i1, l.u, l.v)
            if (i > 0) {
                Images.enlarge(l.u, levels[i - 1].u, 2f)
                Images.enlarge(l.v, levels[i - 1].v, 2f)
            }
        }
        Images.enlarge(levels[0].u, u, (1 shl FINEST).toFloat())
        Images.enlarge(levels[0].v, v, (1 shl FINEST).toFloat())
    }

    /** cv2.spatialGradient (3 x 3 Sobel, border reflected without the edge pixel). */
    private fun gradients(l: Level) {
        val p = l.i0.v
        for (y in 0 until l.h) {
            val a = (if (y == 0) 1 else y - 1) * l.w
            val b = y * l.w
            val c = (if (y == l.h - 1) l.h - 2 else y + 1) * l.w
            for (x in 0 until l.w) {
                val m = if (x == 0) 1 else x - 1
                val n = if (x == l.w - 1) l.w - 2 else x + 1
                l.gx[b + x] = p[a + n] - p[a + m] + 2 * (p[b + n] - p[b + m]) + p[c + n] - p[c + m]
                l.gy[b + x] = p[c + m] - p[a + m] + 2 * (p[c + x] - p[a + x]) + p[c + n] - p[a + n]
            }
        }
    }

    // OpenCV keeps running float sums over whole rows, so the order is part of the result.
    private fun tensors(l: Level) {
        val aux = FloatArray(l.h * l.ws)
        boxSums(l, aux, l.xx) { l.gx[it] * l.gx[it] }
        boxSums(l, aux, l.yy) { l.gy[it] * l.gy[it] }
        boxSums(l, aux, l.xy) { l.gx[it] * l.gy[it] }
        boxSums(l, aux, l.sx) { l.gx[it] }
        boxSums(l, aux, l.sy) { l.gy[it] }
    }

    private inline fun boxSums(l: Level, aux: FloatArray, out: FloatArray, at: (Int) -> Int) {
        val ws = l.ws
        for (i in 0 until l.h) {
            val r = i * l.w
            var s = 0f
            for (j in 0 until PATCH) s += at(r + j)
            aux[i * ws] = s
            var js = 1
            for (j in PATCH until l.w) {
                s += at(r + j) - at(r + j - PATCH)
                if ((j - PATCH + 1) % STEP == 0) aux[i * ws + js++] = s
            }
        }
        for (j in 0 until ws) {
            var s = 0f
            for (i in 0 until PATCH) s += aux[i * ws + j]
            out[j] = s
            var k = 1
            for (i in PATCH until l.h) {
                s += aux[i * ws + j] - aux[(i - PATCH) * ws + j]
                if ((i - PATCH + 1) % STEP == 0) out[k++ * ws + j] = s
            }
        }
    }

    /**
     * Patch (at i, j in i0) against i1 moved by (u, v), mean brightness removed:
     * [ssd], and with [descend] the descent direction in [dU], [dV].
     */
    private fun compare(l: Level, i: Int, j: Int, u: Float, v: Float, k: Int, descend: Boolean) {
        val ew = l.w + 2 * EDGE
        val y = min(max(i + v + EDGE, EDGE - PATCH + 1f), EDGE + l.h - 1f)
        val x = min(max(j + u + EDGE, EDGE - PATCH + 1f), EDGE + l.w - 1f)
        val yi = y.toInt()
        val xi = x.toInt()
        val fy = y - yi
        val fx = x - xi
        val w11 = fy * fx
        val w10 = fy * (1 - fx)
        val w01 = (1 - fy) * fx
        val w00 = (1 - fy) * (1 - fx)
        // Four running sums, as OpenCV's vector code adds them up.
        var d0 = 0f; var d1 = 0f; var d2 = 0f; var d3 = 0f
        var q0 = 0f; var q1 = 0f; var q2 = 0f; var q3 = 0f
        var x0 = 0f; var x1 = 0f; var x2 = 0f; var x3 = 0f
        var y0 = 0f; var y1 = 0f; var y2 = 0f; var y3 = 0f
        val e = l.ext
        val a = l.i0.v
        val gx = l.gx
        val gy = l.gy
        for (r in 0 until PATCH) {
            val p = (yi + r) * ew + xi
            val n = p + ew
            val o = (i + r) * l.w + j
            val a0 = w00 * e[p] + w01 * e[p + 1] + w10 * e[n] + w11 * e[n + 1] - a[o]
            val a1 = w00 * e[p + 1] + w01 * e[p + 2] + w10 * e[n + 1] + w11 * e[n + 2] - a[o + 1]
            val a2 = w00 * e[p + 2] + w01 * e[p + 3] + w10 * e[n + 2] + w11 * e[n + 3] - a[o + 2]
            val a3 = w00 * e[p + 3] + w01 * e[p + 4] + w10 * e[n + 3] + w11 * e[n + 4] - a[o + 3]
            val b0 = w00 * e[p + 4] + w01 * e[p + 5] + w10 * e[n + 4] + w11 * e[n + 5] - a[o + 4]
            val b1 = w00 * e[p + 5] + w01 * e[p + 6] + w10 * e[n + 5] + w11 * e[n + 6] - a[o + 5]
            val b2 = w00 * e[p + 6] + w01 * e[p + 7] + w10 * e[n + 6] + w11 * e[n + 7] - a[o + 6]
            val b3 = w00 * e[p + 7] + w01 * e[p + 8] + w10 * e[n + 7] + w11 * e[n + 8] - a[o + 7]
            d0 += a0 + b0; d1 += a1 + b1; d2 += a2 + b2; d3 += a3 + b3
            q0 += a0 * a0 + b0 * b0; q1 += a1 * a1 + b1 * b1
            q2 += a2 * a2 + b2 * b2; q3 += a3 * a3 + b3 * b3
            if (descend) {
                x0 += a0 * gx[o] + b0 * gx[o + 4]; x1 += a1 * gx[o + 1] + b1 * gx[o + 5]
                x2 += a2 * gx[o + 2] + b2 * gx[o + 6]; x3 += a3 * gx[o + 3] + b3 * gx[o + 7]
                y0 += a0 * gy[o] + b0 * gy[o + 4]; y1 += a1 * gy[o + 1] + b1 * gy[o + 5]
                y2 += a2 * gy[o + 2] + b2 * gy[o + 6]; y3 += a3 * gy[o + 3] + b3 * gy[o + 7]
            }
        }
        val d = (d0 + d1) + (d2 + d3)
        ssd = (q0 + q1) + (q2 + q3) - d * d / N
        if (descend) {
            dU = (x0 + x1) + (x2 + x3) - d * l.sx[k] / N
            dV = (y0 + y1) + (y2 + y3) - d * l.sy[k] / N
        }
    }

    /**
     * One flow vector per patch: the best of the coarser level's and the
     * neighbours' vectors, improved by gradient descent. Two passes, forward
     * and back, inside each of 8 bands of patch rows (OpenCV's fixed split).
     */
    private fun search(l: Level) {
        val band = (l.hs + BANDS - 1) / BANDS
        for (n in 0 until BANDS) {
            val lo = min(n * band, l.hs)
            val hi = min((n + 1) * band, l.hs)
            for (pass in 0..1) {
                val dir = if (pass == 0) 1 else -1
                val firstRow = if (pass == 0) lo else hi - 1
                val firstCol = if (pass == 0) 0 else l.ws - 1
                for (r in 0 until hi - lo) for (c in 0 until l.ws) {
                    val row = firstRow + dir * r
                    val col = firstCol + dir * c
                    patch(l, row, col, pass == 0, if (c > 0) row * l.ws + col - dir else -1, if (r > 0) (row - dir) * l.ws + col else -1)
                }
            }
        }
    }

    private fun patch(l: Level, row: Int, col: Int, first: Boolean, beside: Int, before: Int) {
        val i = row * STEP
        val j = col * STEP
        val k = row * l.ws + col
        if (first) {
            val c = (i + PATCH / 2) * l.w + j + PATCH / 2
            l.su[k] = l.u.v[c]
            l.sv[k] = l.v.v[c]
        }
        compare(l, i, j, l.su[k], l.sv[k], k, false)
        var best = ssd
        for (n in 0..1) {
            val o = if (n == 0) beside else before
            if (o < 0) continue
            compare(l, i, j, l.su[o], l.sv[o], k, false)
            if (ssd < best) {
                best = ssd
                l.su[k] = l.su[o]
                l.sv[k] = l.sv[o]
            }
        }
        var u = l.su[k]
        var v = l.sv[k]
        var det = l.xx[k] * l.yy[k] - l.xy[k] * l.xy[k]
        if (abs(det) < EPS) det = EPS
        val h11 = l.yy[k] / det
        val h12 = -l.xy[k] / det
        val h22 = l.xx[k] / det
        var prev = 1e10f
        for (t in 0 until DESCENT / 2) {
            compare(l, i, j, u, v, k, true)
            u -= h11 * dU + h12 * dV
            v -= h12 * dU + h22 * dV
            if (ssd >= prev) break
            prev = ssd
        }
        // A descent that ran farther than a patch is not trusted.
        val du = (u - l.su[k]).toDouble()
        val dv = (v - l.sv[k]).toDouble()
        if (sqrt(du * du + dv * dv) <= PATCH) {
            l.su[k] = u
            l.sv[k] = v
        }
    }

    /** Dense flow: at each pixel the mean over the patches covering it, weighted by how well each fits. */
    private fun densify(l: Level) {
        val w = l.w
        val a = l.i0.v
        val b = l.i1.v
        val xMax = w - 1f - EPS
        val yMax = l.h - 1f - EPS
        for (i in 0 until l.h) {
            // patch rows covering row i
            val r1 = min(i / STEP, l.hs - 1)
            val r0 = min(max(0, (i - PATCH + STEP) / STEP), r1)
            for (j in 0 until w) {
                val c1 = min(j / STEP, l.ws - 1)
                val c0 = min(max(0, (j - PATCH + STEP) / STEP), c1)
                var sum = 0f
                var su = 0f
                var sv = 0f
                val g = a[i * w + j]
                for (r in r0..r1) for (c in c0..c1) {
                    val u = l.su[r * l.ws + c]
                    val v = l.sv[r * l.ws + c]
                    val x = min(max(j + u, 0f), xMax)
                    val y = min(max(i + v, 0f), yMax)
                    val xl = x.toInt()
                    val yl = y.toInt()
                    val fx = x - xl
                    val fy = y - yl
                    val gx = (xl + 1) - x
                    val gy = (yl + 1) - y
                    val p = yl * w + xl
                    val diff = fx * fy * b[p + w + 1] + gx * fy * b[p + w] + fx * gy * b[p + 1] + gx * gy * b[p] - g
                    val coef = 1 / max(1f, abs(diff))
                    su += coef * u
                    sv += coef * v
                    sum += coef
                }
                l.u.v[i * w + j] = su / sum
                l.v.v[i * w + j] = sv / sum
            }
        }
    }

    internal companion object {
        const val FINEST = 2
        const val PATCH = 8
        const val STEP = 4
        const val DESCENT = 16
        const val EDGE = 16
        const val BANDS = 8
        const val EPS = 0.001f
        const val N = (PATCH * PATCH).toFloat()
    }
}

/**
 * OpenCV's VariationalRefinement for one image size: moves a dense flow towards
 * brightness and gradient constancy and smoothness. Red-black successive
 * over-relaxation; "red" pixels have x + y even. Arrays have a one-pixel border
 * that stays zero (weights and increments) or repeats the edge (the flow).
 */
internal class Refinement(private val w: Int, private val h: Int) {
    private val s = w + 2
    private fun plane() = FloatArray(s * (h + 2))

    private val mean = plane()
    private val iz = plane()
    private val ix = plane()
    private val iy = plane()
    private val ixx = plane()
    private val ixy = plane()
    private val iyy = plane()
    private val ixz = plane()
    private val iyz = plane()
    private val a11 = plane()
    private val a12 = plane()
    private val a22 = plane()
    private val b1 = plane()
    private val b2 = plane()
    private val weight = plane()
    private val u0 = plane()
    private val v0 = plane()
    private val u = plane()
    private val v = plane()
    private val du = plane()
    private val dv = plane()

    fun run(i0: Grey, i1: Grey, flowU: Plane, flowV: Plane) {
        prepare(i0, i1, flowU, flowV)
        repeat(ROUNDS) {
            dataTerm()
            for (red in 0..1) smoothAcross(red)
            for (red in 0..1) smoothDown(red)
            repeat(SOR) { for (red in 0..1) relax(red) }
            for (y in 1..h) for (o in y * s + 1..y * s + w) {
                u[o] = u0[o] + du[o]
                v[o] = v0[o] + dv[o]
            }
            repeatEdge(u)
            repeatEdge(v)
        }
        for (y in 0 until h) {
            u.copyInto(flowU.v, y * w, (y + 1) * s + 1, (y + 1) * s + 1 + w)
            v.copyInto(flowV.v, y * w, (y + 1) * s + 1, (y + 1) * s + 1 + w)
        }
    }

    private fun prepare(i0: Grey, i1: Grey, flowU: Plane, flowV: Plane) {
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            val o = (y + 1) * s + x + 1
            u0[o] = flowU.v[i]
            v0[o] = flowV.v[i]
            val g = warped(i1, x + flowU.v[i], y + flowV.v[i])
            mean[o] = 0.5f * i0.v[i] + 0.5f * g
            iz[o] = g - i0.v[i]
        }
        repeatEdge(mean)
        repeatEdge(iz)
        across(mean, ix)
        down(mean, iy)
        across(iz, ixz)
        down(iz, iyz)
        repeatEdge(ix)
        repeatEdge(iy)
        across(ix, ixx)
        down(ix, ixy)
        down(iy, iyy)
        repeatEdge(u0)
        repeatEdge(v0)
        u0.copyInto(u)
        v0.copyInto(v)
        du.fill(0f)
        dv.fill(0f)
    }

    private fun warped(src: Grey, px: Float, py: Float): Float {
        val xi = floor(px).toInt()
        val yi = floor(py).toInt()
        val fx = px - xi
        val fy = py - yi
        val a = xi.coerceIn(0, w - 1)
        val b = (xi + 1).coerceIn(0, w - 1)
        val c = yi.coerceIn(0, h - 1) * w
        val d = (yi + 1).coerceIn(0, h - 1) * w
        val p = src.v[c + a].toFloat()
        val q = src.v[d + a].toFloat()
        val top = p + fx * (src.v[c + b] - p)
        val low = q + fx * (src.v[d + b] - q)
        return top + fy * (low - top)
    }

    private fun repeatEdge(p: FloatArray) {
        for (y in 1..h) {
            p[y * s] = p[y * s + 1]
            p[y * s + w + 1] = p[y * s + w]
        }
        p.copyInto(p, 0, s, 2 * s)
        p.copyInto(p, (h + 1) * s, h * s, (h + 1) * s)
    }

    private fun across(p: FloatArray, out: FloatArray) {
        for (y in 1..h) for (o in y * s + 1..y * s + w) out[o] = p[o + 1] - p[o - 1]
    }

    private fun down(p: FloatArray, out: FloatArray) {
        for (y in 1..h) for (o in y * s + 1..y * s + w) out[o] = p[o + s] - p[o - s]
    }

    private fun dataTerm() {
        for (y in 1..h) for (o in y * s + 1..y * s + w) {
            val x = ix[o]
            val yy = iy[o]
            val z = iz[o]
            val pu = du[o]
            val pv = dv[o]
            val n = x * x + yy * yy + ZETA2
            val k = z + x * pu + yy * pv
            val c = DELTA2 / sqrt(k * k / n + EPS2) / n
            val gxx = ixx[o]
            val gxy = ixy[o]
            val gyy = iyy[o]
            val gxz = ixz[o]
            val gyz = iyz[o]
            val n1 = gxx * gxx + gxy * gxy + ZETA2
            val n2 = gyy * gyy + gxy * gxy + ZETA2
            val kx = gxz + gxx * pu + gxy * pv
            val ky = gyz + gxy * pu + gyy * pv
            val g = GAMMA2 / sqrt(kx * kx / n1 + ky * ky / n2 + EPS2)
            a11[o] = c * (x * x) + ZETA2 + g * (gxx * gxx / n1 + gxy * gxy / n2)
            a12[o] = c * (x * yy) + g * (gxx * gxy / n1 + gxy * gyy / n2)
            a22[o] = c * (yy * yy) + ZETA2 + g * (gxy * gxy / n1 + gyy * gyy / n2)
            b1[o] = 0f - c * (z * x) - g * (gxx * gxz / n1 + gxy * gyz / n2)
            b2[o] = 0f - c * (z * yy) - g * (gxy * gxz / n1 + gyy * gyz / n2)
        }
    }

    /** Smoothness weights from the current flow, and their terms between left and right neighbours. */
    private fun smoothAcross(colour: Int) {
        for (y in 1..h) {
            val row = y * s
            var x = 1 + ((y - 1 + colour) and 1)
            while (x <= w) {
                val o = row + x
                val ux = u[o + 1] - u[o]
                val vx = v[o + 1] - v[o]
                val uy = u[o + s] - u[o]
                val vy = v[o + s] - v[o]
                val k = ALPHA2 / sqrt(ux * ux + vx * vx + uy * uy + vy * vy + EPS2)
                weight[o] = k
                if (x < w) join(o, o + 1, k)
                x += 2
            }
        }
    }

    private fun smoothDown(colour: Int) {
        for (y in 1 until h) {
            val row = y * s
            var x = 1 + ((y - 1 + colour) and 1)
            while (x <= w) {
                join(row + x, row + x + s, weight[row + x])
                x += 2
            }
        }
    }

    private fun join(o: Int, n: Int, k: Float) {
        val fu = k * (u0[n] - u0[o])
        val fv = k * (v0[n] - v0[o])
        a11[o] += k
        a22[o] += k
        b1[o] += fu
        b2[o] += fv
        a11[n] += k
        a22[n] += k
        b1[n] -= fu
        b2[n] -= fv
    }

    private fun relax(colour: Int) {
        for (y in 1..h) {
            val row = y * s
            var x = 1 + ((y - 1 + colour) and 1)
            while (x <= w) {
                val o = row + x
                val k = weight[o]
                val kl = weight[o - 1]
                val kt = weight[o - s]
                val su = kl * du[o - 1] + k * du[o + 1] + kt * du[o - s] + k * du[o + s]
                val sv = kl * dv[o - 1] + k * dv[o + 1] + kt * dv[o - s] + k * dv[o + s]
                val a = du[o] + OMEGA * ((su + b1[o] - dv[o] * a12[o]) / a11[o] - du[o])
                du[o] = a
                dv[o] += OMEGA * ((sv + b2[o] - a * a12[o]) / a22[o] - dv[o])
                x += 2
            }
        }
    }

    private companion object {
        const val ROUNDS = 5
        const val SOR = 5
        const val OMEGA = 1.6f
        const val ZETA2 = 0.1f * 0.1f
        const val EPS2 = 0.01f * 0.01f
        const val ALPHA2 = 20f / 2
        const val DELTA2 = 5f / 2
        const val GAMMA2 = 10f / 2
    }
}
