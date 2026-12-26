package org.isabet.core

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.temporal.ChronoUnit

/** The body of POST /v1/results (shared/contracts/results.openapi.yaml, ResultUpload). */
object ResultUpload {
    /** result.json models for the Android app: uc and the sise it runs (640 x 384 by default, or the frozen 640 x 640). */
    fun androidModels(sise384: Boolean): Map<String, String> = mapOf(
        "tip_detector" to "uc_box25_nomos",
        "bottle_detector" to if (sise384) "sise_real640_640x384" else "sise_real640",
    )

    /** `{device_id, result}`, with `result` as session_result.schema.json has it. */
    fun body(
        deviceId: String,
        result: SessionResult,
        startedAt: Instant,
        appVersion: String,
        rulesVersion: String,
        models: Map<String, String>,
    ): JsonObject = JsonObject(
        mapOf(
            "device_id" to JsonPrimitive(deviceId),
            "result" to resultJson(result, startedAt, appVersion, rulesVersion, models),
        ),
    )

    /**
     * result.json. [SessionResult.completed] is not in the schema, which allows no
     * extra fields: sending it would be answered with 400.
     */
    fun resultJson(
        result: SessionResult,
        startedAt: Instant,
        appVersion: String,
        rulesVersion: String,
        models: Map<String, String>,
    ): JsonObject = JsonObject(
        mapOf(
            "schema_version" to JsonPrimitive(1),
            "started_at" to JsonPrimitive(startedAt.truncatedTo(ChronoUnit.SECONDS).toString()),
            "eye" to JsonPrimitive(result.eye),
            "entered_eye" to JsonObject(
                mapOf("p" to number(result.enteredEye.p), "decision" to JsonPrimitive(result.enteredEye.decision)),
            ),
            "tip_contact" to (result.tipContact?.let { JsonPrimitive(it) } ?: JsonNull),
            "drop_count" to JsonPrimitive(result.dropCount),
            "eye_closed_s" to number(result.eyeClosedS),
            "second_drug_enabled" to JsonPrimitive(result.secondDrugEnabled),
            "calibration_verified" to JsonPrimitive(result.calibrationVerified),
            "app_version" to JsonPrimitive(appVersion),
            "rules_version" to JsonPrimitive(rulesVersion),
            "models" to JsonObject(models.mapValues { JsonPrimitive(it.value) }),
        ),
    )

    /** JSON has no NaN or infinity: like null, "could not be measured". */
    private fun number(x: Double?) = if (finite(x)) JsonPrimitive(x) else JsonNull
}
