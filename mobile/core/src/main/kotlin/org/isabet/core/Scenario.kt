package org.isabet.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/**
 * Runs a scenario (shared/fixtures/scenarios, scenario.schema.json) through the
 * state machine and the alert manager, like Python guidance/scenario.py
 * run_scenario. The output has the shape of the scenario's `expected`:
 * `alerts` [{t_ms, id}], `states` [{t_ms, state}] (first frame and every
 * change) and `result` (the guidance fields of result.json).
 */
object ScenarioRunner {
    val RESULT_FIELDS = listOf("eye", "entered_eye", "tip_contact", "drop_count", "eye_closed_s", "calibration_verified")

    fun run(
        scenario: JsonObject,
        rules: JsonObject = SharedFiles.rules(),
        alerts: List<JsonObject> = SharedFiles.alerts(),
    ): JsonObject {
        val merged = mergeOverrides(rules, scenario["rules_overrides"]?.takeUnless { it is JsonNull }?.jsonObject)
        val soundMs = scenario["sound_ms"]?.jsonPrimitive?.long
            ?: error("scenario without sound_ms: Kotlin has no audio lengths here")
        val specs = AlertSpec.from(alerts, merged)
        val manager = AlertManager(specs, specs.keys.associateWith { soundMs }, merged.obj("alerts").num("preempt_min_priority").toInt())
        val mirrored: Boolean? = when (val m = scenario["mirrored"]) {
            null -> false // absent: not mirrored (Python default False)
            is JsonNull -> null
            else -> m.jsonPrimitive.boolean
        }
        val machine = GuidanceMachine(
            GuidanceRules.from(merged),
            secondDrugEnabled = scenario["second_drug_enabled"]?.jsonPrimitive?.booleanOrNull ?: false,
            mirrored = mirrored,
            eventsAvailable = true,
        )
        val frames = scenario.getValue("frames").jsonArray.map { it.jsonObject }
        val events = scriptedEvents(frames)
        val started = mutableListOf<Pair<Long, String>>()
        val states = mutableListOf<Pair<Long, GuidanceState>>()
        for (f in frames) {
            val m = measuresFrom(f)
            val step = machine.step(m, tipFrom(f), f.optDouble("p_drop"), events[m.i].orEmpty())
            if (states.isEmpty() || states.last().second != step.state) states.add(step.tMs to step.state)
            manager.update(step.tMs, step.conditions, step.cues)?.let { started.add(it.tMs to it.id) }
        }
        val res = machine.result()
        return buildJsonObject {
            put("alerts", buildJsonArray { started.forEach { (t, id) -> add(buildJsonObject { put("t_ms", t); put("id", id) }) } })
            put("states", buildJsonArray { states.forEach { (t, s) -> add(buildJsonObject { put("t_ms", t); put("state", s.name) }) } })
            put("result", buildJsonObject {
                put("eye", res.eye)
                put("entered_eye", buildJsonObject { put("p", res.enteredEye.p); put("decision", res.enteredEye.decision) })
                put("tip_contact", res.tipContact)
                put("drop_count", res.dropCount)
                put("eye_closed_s", res.eyeClosedS)
                put("calibration_verified", res.calibrationVerified)
            })
        }
    }

    /** FrameMeasures from a scenario frame; an absent field is null, and all are null without a face. */
    fun measuresFrom(f: JsonObject): FrameMeasures {
        val face = f.getValue("face").jsonPrimitive.boolean
        fun d(k: String) = if (face) f.optDouble(k) else null
        fun p(k: String): Point? {
            val o = f[k]
            if (!face || o == null || o is JsonNull) return null
            val po = o.jsonObject
            return Point(po.getValue("x").jsonPrimitive.double, po.getValue("y").jsonPrimitive.double)
        }
        return FrameMeasures(
            tMs = f.getValue("t_ms").jsonPrimitive.long,
            i = f.getValue("i").jsonPrimitive.int,
            face = face,
            earL = d("ear_l"), earR = d("ear_r"),
            pitchDeg = d("pitch_deg"), yawDeg = d("yaw_deg"), rollDeg = d("roll_deg"),
            irisPx = d("iris_px"), mmPerPx = d("mm_per_px"), distMm = d("dist_mm"),
            eyeL = p("eye_l"), eyeR = p("eye_r"),
            squintScoreL = d("squint_score_l"), squintScoreR = d("squint_score_r"),
            faceLuma = d("face_luma"), faceWidthPx = d("face_width_px"),
        )
    }

    /** The tip as a zero-size box at its point (Python tip_from). */
    fun tipFrom(f: JsonObject): Box? {
        val t = f["tip"]
        if (t == null || t is JsonNull) return null
        val o = t.jsonObject
        val x = o.getValue("x").jsonPrimitive.double
        val y = o.getValue("y").jsonPrimitive.double
        return Box(x, y, x, y, o.getValue("score").jsonPrimitive.double, "tip")
    }

    /** Scripted event detector: each frame's events, by frame index. */
    fun scriptedEvents(frames: List<JsonObject>): Map<Int, List<Event>> {
        val byI = LinkedHashMap<Int, MutableList<Event>>()
        for (f in frames) {
            val list = (f["events"] as? JsonArray).orEmpty().map { it.jsonObject }
            for (e in list) {
                val ev = Event(e.getValue("kind").jsonPrimitive.content, e.getValue("t_ms").jsonPrimitive.long, e.optDouble("p"))
                require(ev.kind in Event.KINDS) { "frame ${f["i"]}: unknown event kind '${ev.kind}'" }
                byI.getOrPut(f.getValue("i").jsonPrimitive.int) { mutableListOf() }.add(ev)
            }
        }
        return byI
    }
}

internal fun JsonObject.optDouble(key: String): Double? {
    val v: JsonElement = this[key] ?: return null
    if (v is JsonNull) return null
    return (v as JsonPrimitive).double
}
