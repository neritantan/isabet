package org.isabet.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.OffsetDateTime

/**
 * The JSON Schema keywords session_result.schema.json uses, nothing more. An
 * unknown keyword throws, so a schema change can never pass unchecked.
 */
object MiniSchema {
    private val NOTES = setOf("\$schema", "\$id", "title", "description")

    fun errors(schema: JsonObject, v: JsonElement, path: String = "$"): List<String> = schema.flatMap { (key, rule) ->
        val number = (v as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
        val text = (v as? JsonPrimitive)?.takeIf { it.isString }?.content
        fun check(ok: Boolean) = if (ok) emptyList() else listOf("$path: $key")
        when (key) {
            in NOTES -> emptyList()
            "type" -> check((rule as? JsonArray ?: listOf(rule)).any { isType(it.jsonPrimitive.content, v) })
            "const" -> check(v == rule)
            "enum" -> check(v in rule.jsonArray)
            "minimum" -> check(number == null || number >= rule.jsonPrimitive.content.toDouble())
            "maximum" -> check(number == null || number <= rule.jsonPrimitive.content.toDouble())
            "pattern" -> check(text == null || Regex(rule.jsonPrimitive.content).containsMatchIn(text))
            "format" -> {
                require(rule.jsonPrimitive.content == "date-time") { "unknown format $rule" }
                check(text == null || runCatching { OffsetDateTime.parse(text) }.isSuccess)
            }
            "required" -> check(v !is JsonObject || rule.jsonArray.all { it.jsonPrimitive.content in v })
            "properties" -> (v as? JsonObject).orEmpty().flatMap { (k, x) ->
                rule.jsonObject[k]?.let { errors(it.jsonObject, x, "$path.$k") }.orEmpty()
            }
            "additionalProperties" -> (v as? JsonObject).orEmpty()
                .filterKeys { it !in (schema["properties"] as? JsonObject).orEmpty() }
                .flatMap { (k, x) -> if (rule is JsonObject) errors(rule, x, "$path.$k") else check((rule as JsonPrimitive).booleanOrNull!!) }
            else -> error("schema keyword $key is not supported by this test")
        }
    }

    private fun isType(type: String, v: JsonElement) = when (type) {
        "object" -> v is JsonObject
        "null" -> v is JsonNull
        "string" -> v is JsonPrimitive && v.isString
        "boolean" -> v is JsonPrimitive && !v.isString && v.booleanOrNull != null
        "number" -> v is JsonPrimitive && !v.isString && v.doubleOrNull != null
        "integer" -> v is JsonPrimitive && !v.isString && v.doubleOrNull?.let { it % 1.0 == 0.0 } == true
        else -> error("unknown type $type")
    }
}

class ResultUploadTest {
    private val schema = Fixtures.load(Fixtures.shared.resolve("contracts/session_result.schema.json"))
    private val full = SessionResult(
        eye = "left", enteredEye = EnteredEye(0.9, "yes"), tipContact = false, dropCount = 1,
        eyeClosedS = 10.25, secondDrugEnabled = false, completed = true, calibrationVerified = true,
    )
    private val nulls = full.copy(eye = "unknown", enteredEye = EnteredEye(null, "unsure"), tipContact = null, dropCount = 0, eyeClosedS = null)

    private fun json(r: SessionResult) = ResultUpload.resultJson(
        r, Instant.parse("2026-12-26T12:30:05.123Z"), "0.1.0",
        SharedFiles.rules().getValue("rules_version").jsonPrimitive.content, mapOf("tip_detector" to "uc"),
    )

    @Test
    fun `a full result and one with every nullable field null match the schema`() {
        for (r in listOf(full, nulls)) assertEquals(emptyList<String>(), MiniSchema.errors(schema, json(r)))
        val j = json(nulls)
        assertEquals(JsonNull, j["tip_contact"])
        assertEquals(JsonNull, j["eye_closed_s"])
        assertEquals(JsonNull, j.getValue("entered_eye").jsonObject["p"])
    }

    @Test
    fun `the Android app's body matches the schema, with either sise and the demo rules`() {
        for (s384 in listOf(true, false)) {
            val j = ResultUpload.resultJson(
                full, Instant.parse("2026-12-26T12:30:05Z"), "0.1.0",
                SharedFiles.rules("demo").getValue("rules_version").jsonPrimitive.content, ResultUpload.androidModels(s384),
            )
            assertEquals(emptyList<String>(), MiniSchema.errors(schema, j))
        }
        assertEquals("sise_real640_640x384", ResultUpload.androidModels(true)["bottle_detector"])
        assertEquals("sise_real640", ResultUpload.androidModels(false)["bottle_detector"])
    }

    @Test
    fun `exactly the required fields are sent, without completed`() {
        val required = schema.getValue("required").jsonArray.map { it.jsonPrimitive.content }.toSet()
        assertEquals(required, json(full).keys)
        assertFalse("completed" in json(full))
    }

    @Test
    fun `values and time are carried over`() {
        val j = json(full)
        assertEquals("2026-12-26T12:30:05Z", j.getValue("started_at").jsonPrimitive.content)
        assertEquals("10.25", j.getValue("eye_closed_s").jsonPrimitive.content)
        assertEquals("left", j.getValue("eye").jsonPrimitive.content)
        assertEquals("uc", j.getValue("models").jsonObject.getValue("tip_detector").jsonPrimitive.content)
    }

    @Test
    fun `a number that is not finite becomes null`() {
        assertEquals(JsonNull, json(full.copy(eyeClosedS = Double.NaN))["eye_closed_s"])
    }

    @Test
    fun `the body holds the device id and the result only`() {
        val b = ResultUpload.body("id", full, Instant.EPOCH, "0.1.0", "0.9.0", emptyMap())
        assertEquals(setOf("device_id", "result"), b.keys)
    }

    @Test
    fun `the test's schema check does find errors`() {
        val good = json(full)
        assertTrue(MiniSchema.errors(schema, JsonObject(good + ("completed" to JsonPrimitive(true)))).isNotEmpty())
        assertTrue(MiniSchema.errors(schema, JsonObject(good - "models")).isNotEmpty())
        assertTrue(MiniSchema.errors(schema, JsonObject(good + ("drop_count" to JsonPrimitive(-1)))).isNotEmpty())
        assertTrue(MiniSchema.errors(schema, JsonObject(good + ("app_version" to JsonPrimitive("dev")))).isNotEmpty())
        assertTrue(MiniSchema.errors(schema, JsonObject(good + ("started_at" to JsonPrimitive("today")))).isNotEmpty())
    }
}
