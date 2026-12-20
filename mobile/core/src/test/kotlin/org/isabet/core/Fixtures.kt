package org.isabet.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Named
import java.io.File

/** The repo's shared/ folder and its scenario files, for the tests. */
object Fixtures {
    val shared = File(System.getProperty("isabet.shared"))
    val scenarioFiles: List<File> get() = Shared.scenarios(shared)

    /** The scenario files as test arguments named by file name. */
    fun namedScenarioFiles(): List<Named<File>> = scenarioFiles.map { Named.of(it.nameWithoutExtension, it) }

    fun load(file: File): JsonObject = Json.parseToJsonElement(file.readText()).jsonObject

    /**
     * JSON equality where numbers compare by value (Python writes -13 and 27.0,
     * Kotlin 27.0 for both) and everything else exactly. Null when equal, else
     * the path of the first difference.
     */
    fun diff(a: JsonElement, b: JsonElement, path: String = "$"): String? = when {
        a is JsonObject && b is JsonObject ->
            if (a.keys != b.keys) "$path: keys ${a.keys} != ${b.keys}"
            else a.keys.firstNotNullOfOrNull { diff(a.getValue(it), b.getValue(it), "$path.$it") }
        a is JsonArray && b is JsonArray ->
            if (a.size != b.size) "$path: ${a.size} items != ${b.size}"
            else a.indices.firstNotNullOfOrNull { diff(a[it], b[it], "$path[$it]") }
        a is JsonNull || b is JsonNull -> if (a == b) null else "$path: $a != $b"
        a is JsonPrimitive && b is JsonPrimitive && !a.isString && !b.isString &&
            a.doubleOrNull != null && b.doubleOrNull != null ->
            if (a.doubleOrNull == b.doubleOrNull) null else "$path: $a != $b"
        else -> if (a == b) null else "$path: $a != $b"
    }
}
