package org.isabet.core.ui

/**
 * The camera block shows a crop of the preview. The frame is scaled to the
 * block's width (portrait frames are taller than the block), so only the top
 * of the crop moves: centred, unless in aiming the centre crop would cut off
 * the bottle tip above the target eye; then it moves up, as far as needed and
 * possible, keeping the eye in. All in the scaled preview's pixels.
 */
object Crop {
    /**
     * The crop's top in [0, previewH - blockH]. [eyeY]/[tipTopY]: the target
     * eye and the top of the tip box, or null; [margin]: room kept around them.
     */
    fun top(previewH: Double, blockH: Double, eyeY: Double?, tipTopY: Double?, margin: Double): Double {
        val maxTop = (previewH - blockH).coerceAtLeast(0.0)
        val centre = maxTop / 2
        if (eyeY == null || tipTopY == null) return centre
        val wantTop = tipTopY - margin
        if (wantTop >= centre) return centre // the centre crop already shows the tip
        val lowest = eyeY + margin - blockH // higher than this would cut the eye off
        return maxOf(wantTop, lowest, 0.0).coerceAtMost(centre)
    }
}
