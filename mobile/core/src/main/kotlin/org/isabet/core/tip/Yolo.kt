package org.isabet.core.tip

import kotlin.math.max
import kotlin.math.min

/** One candidate box of a YOLO raw head, in the model's input pixels. */
data class Det(val x1: Double, val y1: Double, val x2: Double, val y2: Double, val score: Double, val index: Int) {
    val cx: Double get() = (x1 + x2) / 2
    val cy: Double get() = (y1 + y2) / 2
}

/**
 * Reading the raw (not "nmsfree") output of sise and uc: one class, [1, 5, N]
 * flattened, rows cx, cy, w, h, score (ANDROID.md section 4).
 */
object Yolo {
    fun candidate(o: FloatArray, n: Int, i: Int): Det {
        val cx = o[i].toDouble()
        val cy = o[n + i].toDouble()
        val w = o[2 * n + i].toDouble()
        val h = o[3 * n + i].toDouble()
        return Det(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2, o[4 * n + i].toDouble(), i)
    }

    /** The highest-scoring candidate (first of equals), whatever its score. */
    fun top(o: FloatArray, n: Int): Det {
        require(o.size == 5 * n) { "output has ${o.size} values, want 5 x $n" }
        var best = 0
        var s = o[4 * n]
        for (i in 1 until n) {
            val v = o[4 * n + i]
            if (v > s) {
                s = v
                best = i
            }
        }
        return candidate(o, n, best)
    }

    /**
     * The one object the app looks for: the top candidate if its score is at
     * least [minScore] (equal passes), else null. This is what NMS would keep
     * first: NMS never drops the highest-scoring box, and with one bottle and
     * one tip per frame only that box is used ([nms] checks it in the tests).
     */
    fun detect(o: FloatArray, n: Int, minScore: Double): Det? = top(o, n).takeIf { it.score >= minScore }

    /** All candidates with score >= [minScore], best first. */
    fun candidates(o: FloatArray, n: Int, minScore: Double): List<Det> =
        (0 until n).filter { o[4 * n + it] >= minScore }.map { candidate(o, n, it) }.sortedByDescending { it.score }

    /** Greedy non-maximum suppression: keeps a box unless it overlaps a kept, better one by more than [iou]. */
    fun nms(dets: List<Det>, iou: Double): List<Det> {
        val kept = ArrayList<Det>()
        for (d in dets.sortedByDescending { it.score }) {
            if (kept.none { iou(it, d) > iou }) kept.add(d)
        }
        return kept
    }

    fun iou(a: Det, b: Det): Double {
        val iw = max(0.0, min(a.x2, b.x2) - max(a.x1, b.x1))
        val ih = max(0.0, min(a.y2, b.y2) - max(a.y1, b.y1))
        val inter = iw * ih
        val union = (a.x2 - a.x1) * (a.y2 - a.y1) + (b.x2 - b.x1) * (b.y2 - b.y1) - inter
        return if (union <= 0) 0.0 else inter / union
    }
}
