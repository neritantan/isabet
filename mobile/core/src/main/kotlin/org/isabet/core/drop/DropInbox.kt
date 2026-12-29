package org.isabet.core.drop

import org.isabet.core.Event
import org.isabet.core.GuidanceState

/**
 * Drops that [DropGate] let through, on their way to the state machine. They go
 * with the next frame and carry that frame's time, so a drop reported late never
 * turns the machine's clock back.
 *
 * The machine takes a DROP in AIMING and passes over one in SETUP, where it is
 * again when the face was lost for a while. A drop the camera saw fall in AIMING
 * waits here until the machine is out of SETUP. The button's does not wait: it
 * says what is happening now.
 */
class DropInbox {
    private var button = 0
    private var camera = 0

    @Synchronized
    fun add(fromCamera: Boolean) {
        if (fromCamera) camera++ else button++
    }

    /** The events for the frame at [tMs] (session time), with the machine in [state] before it. */
    @Synchronized
    fun take(tMs: Long, state: GuidanceState): List<Event> {
        val waits = state == GuidanceState.SETUP
        val n = button + if (waits) 0 else camera
        button = 0
        if (!waits) camera = 0
        return List(n) { Event("DROP", tMs) }
    }
}
