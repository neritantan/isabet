package org.isabet.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** shared/rules/rules.json and shared/alerts/alerts.json, packed into :core as resources. */
object SharedFiles {
    fun rules(): JsonObject = resource("rules/rules.json").jsonObject

    /** rules.json with shared/rules/<name>.json applied over it (e.g. "demo", as --rules-override). */
    fun rules(overrideName: String): JsonObject = mergeOverrides(rules(), resource("rules/$overrideName.json").jsonObject)

    /** The same, but in rules.json's own language, whatever the override says (the classic app). */
    fun rulesInOwnLanguage(overrideName: String): JsonObject =
        JsonObject(rules(overrideName) + ("language" to rules().getValue("language")))

    /** The items of alerts.json `alerts`, in catalogue order. */
    fun alerts(): List<JsonObject> = resource("alerts/alerts.json").jsonObject.getValue("alerts").jsonArray.map { it.jsonObject }

    private fun resource(path: String): JsonElement {
        val stream = SharedFiles::class.java.classLoader.getResourceAsStream(path)
            ?: error("$path is not on the classpath (packed from shared/ by :core)")
        return stream.bufferedReader(Charsets.UTF_8).use { Json.parseToJsonElement(it.readText()) }
    }
}

internal fun JsonObject.obj(key: String): JsonObject = getValue(key).jsonObject

internal fun JsonObject.num(key: String): Double = getValue(key).jsonPrimitive.double

/** rules.json with overrides of the same nested structure applied (Python merge_overrides). */
fun mergeOverrides(base: JsonObject, overrides: JsonObject?): JsonObject {
    if (overrides == null) return base
    val out = base.toMutableMap()
    for ((key, value) in overrides) {
        val old = out[key]
        out[key] = if (value is JsonObject && old is JsonObject) mergeOverrides(old, value) else value
    }
    return JsonObject(out)
}

/**
 * The rules.json values the guidance logic uses (Python GuidanceRules). Times in
 * ms; seconds are converted with Python's round so both sides agree exactly.
 */
data class GuidanceRules(
    val calibrationMs: Double,
    val earWindowMs: Double,
    val straightPitchDeg: Double,
    val straightPitchToleranceDeg: Double,
    val calibrationResetAfterMs: Double,
    val calibrationTimeoutMs: Double,
    val closedRatio: Double,
    val faceLostToleranceMs: Double,
    val minLuma: Double,
    val distMinMm: Double,
    val distMaxMm: Double,
    val pitchMinDeg: Double,
    val pitchMaxDeg: Double,
    val tipOverEyeToleranceMm: Double,
    val tipTooCloseMm: Double,
    val squintScoreMin: Double,
    val squeezeMargin: Double,
    val squeezeMaxThreshold: Double,
    val dropWindowMs: Double,
    val pYesMin: Double,
    val pNoMax: Double,
    val closeEyeMs: Double,
    val secondDrugWaitMs: Double,
) {
    companion object {
        /** From a rules.json object; a missing key fails at start-up. */
        fun from(r: JsonObject): GuidanceRules {
            val cal = r.obj("calibration")
            return GuidanceRules(
                calibrationMs = pyRound(cal.num("duration_s") * 1000),
                earWindowMs = pyRound(cal.num("ear_window_s") * 1000),
                straightPitchDeg = cal.num("straight_pitch_deg"),
                straightPitchToleranceDeg = cal.num("straight_pitch_tolerance_deg"),
                calibrationResetAfterMs = cal.num("reset_after_ms"),
                calibrationTimeoutMs = pyRound(cal.num("timeout_s") * 1000),
                closedRatio = r.obj("ear").num("closed_ratio"),
                faceLostToleranceMs = r.obj("face_lost").num("tolerance_ms"),
                minLuma = r.obj("light").num("min_luma"),
                distMinMm = r.obj("distance_mm").num("min"),
                distMaxMm = r.obj("distance_mm").num("max"),
                pitchMinDeg = r.obj("head_pitch_deg").num("min"),
                pitchMaxDeg = r.obj("head_pitch_deg").num("max"),
                tipOverEyeToleranceMm = r.obj("aim").num("tip_over_eye_tolerance_mm"),
                tipTooCloseMm = r.obj("aim").num("tip_too_close_mm"),
                squintScoreMin = r.obj("squeeze").num("squint_score_min"),
                squeezeMargin = r.obj("squeeze").num("margin"),
                squeezeMaxThreshold = r.obj("squeeze").num("max_threshold"),
                dropWindowMs = r.obj("drop").num("window_ms"),
                pYesMin = r.obj("drop").num("p_yes_min"),
                pNoMax = r.obj("drop").num("p_no_max"),
                closeEyeMs = pyRound(r.obj("timers_s").num("close_eye") * 1000),
                secondDrugWaitMs = pyRound(r.obj("timers_s").num("second_drug_wait") * 1000),
            )
        }
    }
}
