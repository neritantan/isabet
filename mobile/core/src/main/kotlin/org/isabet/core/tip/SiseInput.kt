package org.isabet.core.tip

/**
 * The 640 x 384 sise was made and checked for portrait 9:16 frames only
 * (720 x 1280, 1080 x 1920): there its input is the 640 letterbox without the
 * grey bands. On any other frame the bottle would be smaller than in the frozen
 * 640 x 640 sise, so the app uses that one instead.
 */
object SiseInput {
    /** True for a portrait 9:16 frame (w : h = 9 : 16 exactly). */
    fun isPortrait916(frameW: Int, frameH: Int): Boolean =
        frameW > 0 && frameH > 0 && frameW.toLong() * 16 == frameH.toLong() * 9

    /** Whether a sise of [inW] x [inH] may run on this frame: square always, non-square on 9:16 only. */
    fun fits(inW: Int, inH: Int, frameW: Int, frameH: Int): Boolean =
        inW == inH || isPortrait916(frameW, frameH)
}
