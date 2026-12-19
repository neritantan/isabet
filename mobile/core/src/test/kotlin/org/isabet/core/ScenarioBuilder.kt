package org.isabet.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A port of tools/make_scenarios.py's frame builder, for the safety edge cases
 * (test_safety.py builds scenarios the same way). ScenarioBuilderTest checks it
 * against a generated file, frame for frame.
 */
object Sb {
    private val RULES = SharedFiles.rules()
    const val DT = 100L
    const val SOUND_MS = 1500L
    const val IRIS_PX = 40.0
    val MM = pyRound(RULES.obj("measures").num("iris_diameter_mm") / IRIS_PX, 6)
    val STRAIGHT = RULES.obj("calibration").num("straight_pitch_deg")
    val PITCH_MIN = RULES.obj("head_pitch_deg").num("min")
    val PITCH_MAX = RULES.obj("head_pitch_deg").num("max")
    val POSTURE = STRAIGHT + (PITCH_MIN + PITCH_MAX) / 2
    val EYE_L = 500.0 to 400.0
    val EYE_R = 300.0 to 400.0
    const val OPEN_EAR = 0.30
    val CLOSED_EAR = pyRound(OPEN_EAR * RULES.obj("ear").num("closed_ratio") / 2, 3)
    val FAST: JsonObject = buildJsonObject {
        put("calibration", buildJsonObject { put("duration_s", 1); put("ear_window_s", 0.5); put("timeout_s", 5) })
        put("timers_s", buildJsonObject { put("close_eye", 2); put("second_drug_wait", 1) })
        put("drop", buildJsonObject { put("window_ms", 300) })
    }

    private fun pt(p: Pair<Double, Double>) = buildJsonObject { put("x", p.first); put("y", p.second) }

    fun face(pitch: Double = POSTURE, ear: Double = OPEN_EAR, over: Map<String, Double> = emptyMap()): Map<String, JsonElement> {
        val f = linkedMapOf<String, JsonElement>(
            "face" to JsonPrimitive(true),
            "ear_l" to JsonPrimitive(ear), "ear_r" to JsonPrimitive(ear),
            "pitch_deg" to JsonPrimitive(pitch), "yaw_deg" to JsonPrimitive(0.0), "roll_deg" to JsonPrimitive(0.0),
            "iris_px" to JsonPrimitive(IRIS_PX), "mm_per_px" to JsonPrimitive(MM),
            "eye_l" to pt(EYE_L), "eye_r" to pt(EYE_R),
            "squint_score_l" to JsonPrimitive(0.0), "squint_score_r" to JsonPrimitive(0.0),
            "face_luma" to JsonPrimitive(120.0), "face_width_px" to JsonPrimitive(400.0),
        )
        over.forEach { (k, v) -> f[k] = JsonPrimitive(v) }
        return f
    }

    /** mm above the eye centre (negative: below), asideMm to the image right. */
    fun tipAbove(eye: Pair<Double, Double> = EYE_L, mm: Double = 30.0, asideMm: Double = 0.0): JsonObject = buildJsonObject {
        put("x", pyRound(eye.first + asideMm / MM, 3))
        put("y", pyRound(eye.second - mm / MM, 3))
        put("score", 0.9)
    }

    class Builder {
        val frames = mutableListOf<MutableMap<String, JsonElement>>()
        val t: Long get() = frames.size * DT

        fun add(ms: Long, make: () -> Map<String, JsonElement>, extra: Map<String, JsonElement?> = emptyMap()): Builder {
            repeat((ms / DT).toInt()) {
                val f = linkedMapOf<String, JsonElement>("t_ms" to JsonPrimitive(t), "i" to JsonPrimitive(frames.size))
                f.putAll(make())
                extra.forEach { (k, v) -> if (v != null) f[k] = v }
                frames.add(f)
            }
            return this
        }

        /** One aiming frame carrying an event. */
        fun event(kind: String, p: Double?): Builder {
            val f = linkedMapOf<String, JsonElement>("t_ms" to JsonPrimitive(t), "i" to JsonPrimitive(frames.size))
            f.putAll(face())
            f["tip"] = tipAbove()
            f["events"] = JsonArray(listOf(buildJsonObject { put("kind", kind); put("t_ms", t); put("p", p) }))
            frames.add(f)
            return this
        }

        fun calibrate() = add(1200, { face(pitch = STRAIGHT) })
        fun waitForBottle(ms: Long = 1000) = add(ms, { face() })
        fun aim(ms: Long = 1000, tip: JsonObject? = null) = add(ms, { face() }, mapOf("tip" to (tip ?: tipAbove())))
        fun dropWindow(pDrop: Double? = null) =
            add(400, { face() }, mapOf("tip" to tipAbove(), "p_drop" to pDrop?.let { JsonPrimitive(it) }))
        fun eyeClosed(ms: Long = 2500) = add(ms, { face(ear = CLOSED_EAR) })
    }

    fun happy(b: Builder, p: Double? = 0.9, tailMs: Long = 1000): Builder {
        b.calibrate().waitForBottle().aim().event("DROP", p).dropWindow()
        return b.eyeClosed().add(tailMs, { face() })
    }

    /** A scenario without `expected`, like make_scenarios.build before it runs. */
    fun build(name: String, settings: Map<String, JsonElement>, b: Builder): JsonObject = JsonObject(
        linkedMapOf<String, JsonElement>(
            "schema_version" to JsonPrimitive(1), "name" to JsonPrimitive(name), "description" to JsonPrimitive(""),
            "eye" to JsonPrimitive("left"),
        ) + settings + mapOf(
            "sound_ms" to JsonPrimitive(SOUND_MS),
            "rules_overrides" to FAST,
            "frames" to JsonArray(b.frames.map { JsonObject(it) }),
        ),
    )

    val SECOND_DRUG_ON = mapOf<String, JsonElement>("second_drug_enabled" to JsonPrimitive(true))
    val NULL: JsonElement = JsonNull
}
