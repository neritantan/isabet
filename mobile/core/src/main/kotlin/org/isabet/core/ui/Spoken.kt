package org.isabet.core.ui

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
}
