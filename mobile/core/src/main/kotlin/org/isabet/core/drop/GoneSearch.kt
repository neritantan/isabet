package org.isabet.core.drop

import org.isabet.core.Box
import org.isabet.core.Point

/**
 * What the app does with a finder of drops that are gone: [GoneFinder] (version 2) or
 * [TrackedGoneFinder] (version 3). All of it on the drop thread, but [offer].
 */
interface GoneSearch {
    /** The camera's rate at the last tip; 0 when unknown. */
    val fps: Double

    /** Of the last call: frames it brought a tip for, frames of traces it looked at, motions it worked out. */
    val framesLooked: Int
    val framesTraced: Int
    val motions: Int

    /** Profiling only; null: nothing is timed. */
    var times: DropTimes?

    /** The strips are its timer ([offer]): it needs no [onNoTip]. A recording of strips and tips then holds all it was given. */
    val stripsAreTimer: Boolean

    fun prepare()

    /**
     * Every camera frame, in time order, on the camera thread: it only leaves the strip.
     * What is returned, if anything, is to be run on the drop thread, in order with the tips.
     */
    fun offer(s: GreyStrip): (() -> List<DropGone>)?

    fun onTip(tNs: Long, tip: Point, bottle: Box): List<DropGone>

    fun onNoTip(tNs: Long): List<DropGone>

    fun flush(): List<DropGone>

    fun reset()
}
