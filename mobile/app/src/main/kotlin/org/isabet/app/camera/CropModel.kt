package org.isabet.app.camera

/** A small per-frame model on a square crop of the frame. */
interface CropModel : AutoCloseable {
    /** Runs on a crop centred on (cx, cy) (upright pixels); returns (prep ms, model ms). */
    fun run(f: CameraFrame, cx: Int, cy: Int): Pair<Double, Double>
}
