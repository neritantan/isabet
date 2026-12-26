package org.isabet.app

/**
 * One processed frame for the guidance session: landmarks in the upright, NOT
 * mirrored camera image (0..1), from [org.isabet.app.camera.FramePipeline].
 */
class FaceFrame(
    val width: Int,
    val height: Int,
    /** x, y pairs of all landmarks, or null when no face was found. */
    val points: FloatArray?,
    val prepMs: Double,
    val mediapipeMs: Double,
    /** Camera time of the frame in ms (strictly increasing). */
    val tMs: Long = 0,
    /** MediaPipe blendshape scores by category name (eyeBlinkLeft, ...); null without a face. */
    val blendshapes: Map<String, Double>? = null,
    /** 4x4 facial transformation matrix, rows first; null without one. */
    val matrix: Array<DoubleArray>? = null,
    /** The upright frame's pixels (ARGB, row by row), for the tip detector and face luma. */
    val argb: IntArray? = null,
    /** Sensor timestamp of the frame, ns (for pairing with the tip of the same moment). */
    val tNs: Long = tMs * 1_000_000,
)
