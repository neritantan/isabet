package org.isabet.core.ui

import org.isabet.core.plan.Eye

/** The sentences of the screens around the session: shown as they are written in clips.json, and said by [clip]'s sound. */
enum class Spoken(val clip: String) {
    PLAN_NAME("plan_name"),
    PLAN_EYE("plan_eye"),
    PLAN_DAYS("plan_days"),
    PLAN_WHICH_DAYS("plan_which_days"),
    PLAN_COUNT("plan_count"),
    PLAN_FIRST_TIME("plan_first_time"),
    PLAN_NEXT_TIME("plan_next_time"),
    PLAN_LENGTH("plan_length"),
    PLAN_ANOTHER("plan_another"),
    WELL_DONE_1_RIGHT("well_done_1_right"),
    WELL_DONE_1_LEFT("well_done_1_left"),
    WELL_DONE_1("well_done_1"),
    WELL_DONE_2_RIGHT("well_done_2_right"),
    WELL_DONE_2_LEFT("well_done_2_left"),
    WELL_DONE_2("well_done_2"),
    WELL_DONE_3_RIGHT("well_done_3_right"),
    WELL_DONE_3_LEFT("well_done_3_left"),
    WELL_DONE_3("well_done_3"),
    WELL_DONE("well_done"),
    MARK_DONE("mark_done"),
    GUIDE_PLACE("guide_1"),
    GUIDE_LOOK("guide_2"),
    GUIDE_TILT("guide_3"),
    GUIDE_SQUEEZE("guide_4");

    companion object {
        /** The guide's cards, in order. */
        val GUIDE = listOf(GUIDE_PLACE, GUIDE_LOOK, GUIDE_TILT, GUIDE_SQUEEZE)

        /** After a session: how many drops were counted, over which eye if that is known. Not that they went in. */
        fun wellDone(drops: Int, eye: Eye?): Spoken =
            entries.firstOrNull { it.clip == listOfNotNull("well_done", drops, eye?.name?.lowercase()).joinToString("_") } ?: WELL_DONE
    }
}
