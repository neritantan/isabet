package org.isabet.core.ui

import org.isabet.core.GuidanceState

/**
 * Which alert's text the message block shows: one at a time, the app's own
 * choice (the alert manager), from the moment its clip starts. It stays while
 * its condition holds or its clip plays; a new state clears it.
 */
class MessagePicker {
    var shown: String? = null
        private set
    private var state: GuidanceState? = null

    /**
     * [started]: the alert that started on this frame; [conditions]: the state
     * machine's conditions now; [voice]: the clip playing now.
     */
    fun update(state: GuidanceState, started: String?, conditions: List<String>, voice: String?): String? {
        if (state != this.state) {
            this.state = state
            shown = null
        }
        if (started != null) {
            shown = started
        } else {
            val s = shown
            if (s != null && s !in conditions && s != voice && state != GuidanceState.SETUP) shown = null
        }
        return shown
    }
}
