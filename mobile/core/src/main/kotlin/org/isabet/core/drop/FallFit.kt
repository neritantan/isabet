package org.isabet.core.drop

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/** A fall over rows [first]..[last] with [n] spots on one free-fall curve. */
internal class Fall(val first: Int, val last: Int, val releaseMs: Double, val fitMm: Double, val n: Int)

/** Spots that follow ONE free-fall curve starting at the tip (Python drop_fall.falls). */
internal class FallFit(private val p: FallParams) {
    /** The longest fall starting at each row that has one. */
    fun falls(rows: List<Row>): List<Fall> = rows.indices.mapNotNull { if (rows[it].spots.isEmpty()) null else longest(rows, it) }

    private class Link(val row: Int, val spot: Spot)

    private fun longest(rows: List<Row>, i: Int): Fall? {
        val k = rows[i].mm
        val tipY = (rows[i].oy + SpotFinder.TIP_Y) * k // heights are from row i's tip
        var hit: Fall? = null
        val chain = ArrayList<Link>()

        fun height(n: Int, s: Spot) = s.frameYMm / rows[n].mm * k - tipY

        // b in row n can come after the chain's last spot
        fun follows(n: Int, b: Spot): Boolean {
            val q = chain.last()
            val dt = (rows[n].tMs - rows[q.row].tMs) / 1000
            val y0 = height(q.row, q.spot)
            val y1 = height(n, b)
            if (y1 <= y0 + 1 || y0 <= 0) return false
            val step = sqrt(2 * y1 / G) - sqrt(2 * y0 / G)
            return step >= 0.65 * dt - 0.003 && step <= 1.35 * dt + 0.003 &&
                abs(b.frameXMm / rows[n].mm * k - chain[0].spot.frameXMm) <= p.xMm &&
                b.contrast / q.spot.contrast in 1 / 3.5..3.5
        }

        fun go() {
            val j = chain.last().row
            if (chain.size >= p.need) {
                val t = DoubleArray(chain.size) { rows[chain[it].row].tMs / 1000 }
                val y = DoubleArray(chain.size) { height(chain[it].row, chain[it].spot) }
                val (e, t0) = fit(t, y)
                if (e > p.fitMm || rows[j].tMs - t0 * 1000 > p.spanMs) return
                if (chain.size > (hit?.n ?: 0)) hit = Fall(i, j, t0 * 1000, e, chain.size)
            }
            for (n in j + 1 until rows.size) {
                if ((rows[n].tMs - rows[j].tMs) / 1000 > p.gapMs / 1000) break
                for (b in rows[n].spots) if (follows(n, b)) {
                    chain.add(Link(n, b))
                    go()
                    chain.removeAt(chain.size - 1)
                }
            }
        }
        for (b in rows[i].spots) {
            chain.add(Link(i, b))
            go()
            chain.clear()
        }
        return hit
    }

    /** Best y = g/2 (t - t0)^2 through (t s, y mm): worst distance (mm) and t0 (s). */
    fun fit(t: DoubleArray, y: DoubleArray): Pair<Double, Double> {
        var best = 9e9
        var bestT0 = 0.0
        for (a in 0..8) {
            val g = G * (p.gLo + (p.gHi - p.gLo) * (a / 8.0))
            var sum = 0.0
            for (i in t.indices) sum += t[i] - sqrt(2 * max(y[i], 0.1) / g)
            val c = sum / t.size
            for (s in 0..12) {
                val t0 = c + (-0.006 + s * T0_STEP)
                if (t0 >= t[0]) continue
                var e = 0.0
                for (i in t.indices) {
                    val d = t[i] - t0
                    e = max(e, abs(y[i] - 0.5 * g * (d * d)))
                }
                if (e < best) {
                    best = e
                    bestT0 = t0
                }
            }
        }
        return best to bestT0
    }

    private companion object {
        const val G = SpotFinder.G_MM_S2
        /** numpy.arange's own step for (-0.006, 0.0061, 0.001). */
        const val T0_STEP = (-0.006 + 0.001) - -0.006
    }
}
