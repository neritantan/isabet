package org.isabet.core.tip

import org.isabet.core.Box
import kotlin.math.abs
import kotlin.math.max

/**
 * For the phone measurements: did a tip that reached guidance land on the
 * bottle where it really was? Each passed tip is kept for a while; when sise
 * later finds the bottle in a frame within [maxSkewNs] of the tip's frame,
 * the tip is checked against that fresh box, grown by [marginSides] of its
 * longer side on every edge. A tip outside is "wrong place": uc ran on an
 * older box while the bottle moved. Tips sise never checks are not counted.
 */
class TipPlaceCheck(private val maxSkewNs: Long, private val marginSides: Double, private val keepNs: Long = 1_000_000_000) {
    private class Pending(val tNs: Long, val x: Double, val y: Double)

    private val pending = ArrayDeque<Pending>()

    fun onTip(tNs: Long, tip: Tip) {
        pending.addLast(Pending(tNs, tip.x, tip.y))
        while (pending.isNotEmpty() && tNs - pending.first().tNs > keepNs) pending.removeFirst()
    }

    /** A sise result with a bottle: (right, wrong) counts of the tips it settled. */
    fun onBox(frameNs: Long, box: Box): Pair<Int, Int> {
        var ok = 0
        var bad = 0
        val m = max(box.x2 - box.x1, box.y2 - box.y1) * marginSides
        val it = pending.iterator()
        while (it.hasNext()) {
            val p = it.next()
            if (abs(p.tNs - frameNs) > maxSkewNs) continue
            if (p.x >= box.x1 - m && p.x <= box.x2 + m && p.y >= box.y1 - m && p.y <= box.y2 + m) ok++ else bad++
            it.remove()
        }
        return ok to bad
    }
}
