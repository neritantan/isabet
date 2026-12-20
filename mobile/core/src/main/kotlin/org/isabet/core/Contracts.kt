package org.isabet.core

// The data the guidance logic works on (app/src/isabet/contracts.py, frames.jsonl).

/** A pixel position: x right, y down, in the corrected (upright, not mirrored) frame. */
data class Point(val x: Double, val y: Double)

/** A detector box; for the tip, its centre is the tip position. */
data class Box(val x1: Double, val y1: Double, val x2: Double, val y2: Double, val score: Double, val cls: String) {
    val centre: Point get() = Point((x1 + x2) / 2, (y1 + y2) / 2)
}

/** An event from the event detector: SQUEEZE, DROP or TIP_CONTACT (contracts README). */
data class Event(val kind: String, val tMs: Long, val p: Double? = null) {
    companion object {
        val KINDS = setOf("SQUEEZE", "DROP", "TIP_CONTACT")
    }
}

/**
 * Measures of one frame (frames.jsonl fields of the same name). Without a face
 * every other field is null. `_l` / `_r` are the person's anatomical left/right.
 */
data class FrameMeasures(
    val tMs: Long,
    val i: Int,
    val face: Boolean,
    val earL: Double? = null,
    val earR: Double? = null,
    val pitchDeg: Double? = null,
    val yawDeg: Double? = null,
    val rollDeg: Double? = null,
    val irisPx: Double? = null,
    val mmPerPx: Double? = null,
    val distMm: Double? = null,
    val eyeL: Point? = null, // left iris centre, landmark 473
    val eyeR: Point? = null, // right iris centre, landmark 468
    val blinkScoreL: Double? = null, // blink blendshape score, 0 open .. 1 closed
    val blinkScoreR: Double? = null,
    val squintScoreL: Double? = null, // squint blendshape score, 0 .. 1 squeezed
    val squintScoreR: Double? = null,
    val faceLuma: Double? = null,
    val faceWidthPx: Double? = null,
)
