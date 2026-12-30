package org.isabet.core.ui

import org.isabet.core.Box
import kotlin.math.abs

/**
 * Vision mode (docs/android-ui.md): what the models see, for the drawing over the
 * camera. The session, tip and camera threads leave their newest results here; the
 * drawing asks for what is fresh ([read]). Places are 0..1 of the camera's picture,
 * which is not mirrored. Times are the camera's clock, ns.
 *
 * Nothing old is given out: face, bottle, tip and distance are gone [FRESH_NS] after
 * their own camera frame, a drop [DROP_NS] after it was reported.
 */
class VisionState(
    /** Camera pixels per pixel of the frames given here. */
    private val step: Int = 1,
) {
    private var points: FloatArray? = null
    private var faceNs = NEVER
    private var openL = Float.NaN
    private var openR = Float.NaN
    private var eyeMm = Double.NaN
    private var eyeMmNs = NEVER

    private val bottle = FloatArray(5) // x1, y1, x2, y2, score
    private var bottleNs = NEVER
    private val tip = FloatArray(5) // x1, y1, x2, y2, score
    private var tipNs = NEVER
    private var tipPxX = 0
    private var tipPxY = 0

    // the last tips, to find where it was when a drop was let go
    private val pastNs = LongArray(PAST) { NEVER }
    private val pastX = FloatArray(PAST)
    private val pastY = FloatArray(PAST)
    private var pastAt = 0

    private var dropNs = NEVER // reported
    private var dropMs = 0
    private var dropPlaced = false
    private var dropX = 0f
    private var dropY = 0f

    private var fpsFrom = NEVER
    private var fpsFrames = 0
    private var fps = 0

    /** A new session: no drop yet. */
    @Synchronized
    fun newSession() {
        dropNs = NEVER
    }

    /** [points]: x, y of each landmark, 0..1, or null without a face; not changed afterwards. Open: 1 - blink score, NaN unknown. */
    @Synchronized
    fun face(points: FloatArray?, openL: Float, openR: Float, tipToEyeMm: Double?, tNs: Long) {
        if (tipToEyeMm != null) {
            eyeMm = tipToEyeMm
            eyeMmNs = tNs
        }
        if (points == null) return
        this.points = points
        this.openL = openL
        this.openR = openR
        faceNs = tNs
    }

    /** A result of the tip models for a frame of [w] x [h]; null: not there on it. */
    @Synchronized
    fun tips(tip: Box?, bottle: Box?, tNs: Long, w: Int, h: Int) {
        if (bottle != null) {
            share(bottle, w, h, this.bottle)
            bottleNs = tNs
        }
        if (tip != null) {
            val x = (tip.x1 + tip.x2) / 2
            val y = (tip.y1 + tip.y2) / 2
            share(tip, w, h, this.tip)
            tipPxX = (x * step).toInt()
            tipPxY = (y * step).toInt()
            tipNs = tNs
            pastNs[pastAt] = tNs
            pastX[pastAt] = (x / w).toFloat()
            pastY[pastAt] = (y / h).toFloat()
            pastAt = (pastAt + 1) % PAST
        }
    }

    private fun share(b: Box, w: Int, h: Int, to: FloatArray) {
        to[0] = (b.x1 / w).toFloat()
        to[1] = (b.y1 / h).toFloat()
        to[2] = (b.x2 / w).toFloat()
        to[3] = (b.y2 / h).toFloat()
        to[4] = b.score.toFloat()
    }

    /** The CAMERA found a drop that was let go at [releaseNs]. */
    @Synchronized
    fun drop(releaseNs: Long, reportedNs: Long) {
        dropNs = reportedNs
        dropMs = ((reportedNs - releaseNs) / 1_000_000).toInt()
        var best = -1
        for (i in 0 until PAST) {
            if (pastNs[i] == NEVER) continue
            if (best < 0 || abs(pastNs[i] - releaseNs) < abs(pastNs[best] - releaseNs)) best = i
        }
        dropPlaced = best >= 0 && abs(pastNs[best] - releaseNs) <= FRESH_NS
        if (dropPlaced) {
            dropX = pastX[best]
            dropY = pastY[best]
        }
    }

    /** A camera frame arrived. */
    @Synchronized
    fun frame(tNs: Long) {
        if (fpsFrom == NEVER || tNs < fpsFrom) {
            fpsFrom = tNs
            fpsFrames = 0
            return
        }
        fpsFrames++
        val dt = tNs - fpsFrom
        if (dt >= 1_000_000_000) {
            fps = Math.round(fpsFrames * 1e9 / dt).toInt()
            fpsFrom = tNs
            fpsFrames = 0
        }
    }

    /** What is fresh at [now], into [out] (nothing is made anew). */
    @Synchronized
    fun read(now: Long, out: Seen) {
        fun fresh(t: Long) = t != NEVER && now - t <= FRESH_NS
        val p = points
        out.face = p != null && fresh(faceNs)
        out.n = 0
        if (out.face && p != null) {
            out.n = minOf(p.size, out.points.size) / 2
            p.copyInto(out.points, 0, 0, 2 * out.n)
        }
        out.openL = openL
        out.openR = openR
        out.bottle = fresh(bottleNs)
        bottle.copyInto(out.bottleBox)
        out.tip = fresh(tipNs)
        tip.copyInto(out.tipBox)
        out.tipPxX = tipPxX
        out.tipPxY = tipPxY
        out.toEyeMm = if (out.tip && fresh(eyeMmNs)) Math.round(eyeMm).toInt() else -1
        out.dropFound = dropNs != NEVER
        out.dropMs = dropMs
        out.dropShown = dropNs != NEVER && now - dropNs <= DROP_NS
        out.dropPlaced = dropPlaced
        out.dropX = dropX
        out.dropY = dropY
        out.fps = fps
    }

    /** What [read] fills; one is used again and again. */
    class Seen {
        var face = false
        val points = FloatArray(2 * MAX_POINTS)
        var n = 0
        var openL = Float.NaN
        var openR = Float.NaN
        var bottle = false
        /** x1, y1, x2, y2, score. */
        val bottleBox = FloatArray(5)
        var tip = false
        /** x1, y1, x2, y2, score. */
        val tipBox = FloatArray(5)
        var tipPxX = 0
        var tipPxY = 0
        /** -1: unknown. */
        var toEyeMm = -1
        /** The camera found a drop in this session, and how long after the release it was reported. */
        var dropFound = false
        var dropMs = 0
        /** Draw it now, at the tip's place when it was let go (when [dropPlaced]). */
        var dropShown = false
        var dropPlaced = false
        var dropX = 0f
        var dropY = 0f
        var fps = 0
    }

    companion object {
        const val FRESH_NS = 300_000_000L
        const val DROP_NS = 2_000_000_000L
        const val MAX_POINTS = 478
        private const val PAST = 64 // tips, 1 to 2 s
        private const val NEVER = Long.MIN_VALUE

        /** MediaPipe's face mesh: the eyes' outlines (as in the classic app), the user's own sides. */
        val LEFT_EYE = intArrayOf(263, 249, 390, 373, 374, 380, 381, 382, 362, 398, 384, 385, 386, 387, 388, 466)
        val RIGHT_EYE = intArrayOf(33, 7, 163, 144, 145, 153, 154, 155, 133, 173, 157, 158, 159, 160, 161, 246)

        /**
         * The face's lines, as pairs of points: outline, eyebrows and lips (outer and inner
         * edge). MediaPipe's own tables; the eyes have their own colour ([LEFT_EYE]).
         */
        val FACE_LINES: IntArray = listOf(
            closed(10, 338, 297, 332, 284, 251, 389, 356, 454, 323, 361, 288, 397, 365, 379, 378, 400, 377, 152,
                148, 176, 149, 150, 136, 172, 58, 132, 93, 234, 127, 162, 21, 54, 103, 67, 109),
            open(276, 283, 282, 295, 285), open(300, 293, 334, 296, 336), // the user's left eyebrow
            open(46, 53, 52, 65, 55), open(70, 63, 105, 66, 107),
            closed(61, 146, 91, 181, 84, 17, 314, 405, 321, 375, 291, 409, 270, 269, 267, 0, 37, 39, 40, 185),
            closed(78, 95, 88, 178, 87, 14, 317, 402, 318, 324, 308, 415, 310, 311, 312, 13, 82, 81, 80, 191),
        ).flatten().toIntArray()

        private fun open(vararg p: Int) = p.toList().zipWithNext().flatMap { listOf(it.first, it.second) }
        private fun closed(vararg p: Int) = open(*p) + listOf(p.last(), p.first())

        /** The iris: its centre, then four points on its edge. */
        val LEFT_IRIS = intArrayOf(473, 474, 475, 476, 477)
        val RIGHT_IRIS = intArrayOf(468, 469, 470, 471, 472)
    }
}

/** Something appears once: 0 to 1 in [ms], slower at the end; then it stays at 1 until [reset]. */
class Appear(private val ms: Long) {
    private var from = Long.MIN_VALUE

    /** How far at [nowNs]; [there]: it is on the screen. */
    fun at(nowNs: Long, there: Boolean): Float {
        if (from == Long.MIN_VALUE) {
            if (!there) return 0f
            from = nowNs
        }
        val p = ((nowNs - from) / (ms * 1e6f)).coerceIn(0f, 1f)
        return 1 - (1 - p) * (1 - p)
    }

    fun reset() {
        from = Long.MIN_VALUE
    }
}

/** A short line of text written into the same characters again and again (Canvas.drawText takes them). */
class CharLine(size: Int = 48) {
    val chars = CharArray(size)
    var length = 0
        private set

    fun clear(): CharLine {
        length = 0
        return this
    }

    fun add(s: String): CharLine {
        for (i in s.indices) add(s[i])
        return this
    }

    fun add(c: Char): CharLine {
        if (length < chars.size) chars[length++] = c
        return this
    }

    fun add(v: Int): CharLine {
        if (v < 0) add('-')
        var x = abs(v.toLong())
        var digits = 1
        var ten = 10L
        while (x >= ten) {
            digits++
            ten *= 10
        }
        repeat(digits) {
            ten /= 10
            add('0' + (x / ten).toInt())
            x %= ten
        }
        return this
    }

    /** [share] 0..1 as "87%"; nothing when unknown (NaN). */
    fun percent(share: Float): CharLine {
        if (share.isNaN()) return this
        return add(Math.round(share.coerceIn(0f, 1f) * 100)).add('%')
    }

    override fun toString() = String(chars, 0, length)
}
