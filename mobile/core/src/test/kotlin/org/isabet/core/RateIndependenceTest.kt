package org.isabet.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.io.File
import kotlin.math.abs

/**
 * The guidance logic times everything from frame timestamps, never from frame
 * counts: every shared scenario, fed at 2x and 4x its frame rate (each frame
 * held until the next, i.e. extra frames with the same measures at evenly
 * spaced timestamps; scripted events stay on their original frame), gives the
 * same states, the same alerts in the same order and the same result. Times
 * may move by less than one original frame interval, since a threshold can now
 * be crossed on an inserted frame.
 */
class RateIndependenceTest {
    @ParameterizedTest(name = "{0} x{1}")
    @MethodSource("cases")
    fun `same states, alerts and result at a higher frame rate`(file: File, factor: Int) {
        val sc = Fixtures.load(file)
        val frames = sc.getValue("frames").jsonArray.map { it.jsonObject }
        val dtMax = frames.zipWithNext { a, b -> b.t() - a.t() }.maxOrNull() ?: 0L
        val base = ScenarioRunner.run(sc)
        val fast = ScenarioRunner.run(resample(sc, factor))
        val name = "${file.name} x$factor"

        val sb = base.getValue("states").jsonArray.map { it.jsonObject }
        val sf = fast.getValue("states").jsonArray.map { it.jsonObject }
        assertEquals(sb.map { it.str("state") }, sf.map { it.str("state") }, "$name: state sequence")
        sb.zip(sf).forEach { (a, b) ->
            assertTrue(abs(a.t() - b.t()) <= dtMax, "$name: ${a.str("state")} at ${a.t()} vs ${b.t()} ms")
        }

        val ab = base.getValue("alerts").jsonArray.map { it.jsonObject }
        val af = fast.getValue("alerts").jsonArray.map { it.jsonObject }
        assertEquals(ab.map { it.str("id") }, af.map { it.str("id") }, "$name: alert order")
        ab.zip(af).forEach { (a, b) ->
            assertTrue(abs(a.t() - b.t()) <= dtMax, "$name: alert ${a.str("id")} at ${a.t()} vs ${b.t()} ms")
        }

        val rb = base.getValue("result").jsonObject
        val rf = fast.getValue("result").jsonObject
        for (k in rb.keys - "eye_closed_s") assertEquals(rb[k], rf[k], "$name: result.$k")
        val cb = (rb["eye_closed_s"] as? JsonPrimitive)?.takeIf { !it.isString && it.content != "null" }?.double
        val cf = (rf["eye_closed_s"] as? JsonPrimitive)?.takeIf { !it.isString && it.content != "null" }?.double
        if (cb == null || cf == null) {
            assertEquals(rb["eye_closed_s"], rf["eye_closed_s"], "$name: result.eye_closed_s")
        } else {
            assertTrue(abs(cb - cf) <= dtMax / 1000.0 + 1e-9, "$name: eye_closed_s $cb vs $cf")
        }
    }

    private fun JsonObject.t(): Long = getValue("t_ms").jsonPrimitive.long

    private fun JsonObject.str(k: String): String = getValue(k).jsonPrimitive.content

    /** The scenario with [factor] frames per original frame interval. */
    private fun resample(sc: JsonObject, factor: Int): JsonObject {
        val frames = sc.getValue("frames").jsonArray.map { it.jsonObject }
        var i = 0
        val out = buildJsonArray {
            frames.forEachIndexed { k, f ->
                add(withTimeAndIndex(f, f.t(), i++, keepEvents = true))
                val next = frames.getOrNull(k + 1) ?: return@forEachIndexed
                val dt = next.t() - f.t()
                for (m in 1 until factor) {
                    val t = f.t() + dt * m / factor
                    if (t > f.t() && t < next.t()) add(withTimeAndIndex(f, t, i++, keepEvents = false))
                }
            }
        }
        return JsonObject(sc + ("frames" to out))
    }

    private fun withTimeAndIndex(f: JsonObject, t: Long, i: Int, keepEvents: Boolean): JsonObject = buildJsonObject {
        for ((k, v) in f) {
            when (k) {
                "t_ms" -> put(k, JsonPrimitive(t))
                "i" -> put(k, JsonPrimitive(i))
                "events" -> if (keepEvents) put(k, v) else put(k, JsonArray(emptyList()))
                else -> put(k, v)
            }
        }
    }

    companion object {
        @JvmStatic
        fun cases() = Fixtures.namedScenarioFiles().flatMap { named ->
            listOf(2, 4).map { org.junit.jupiter.params.provider.Arguments.of(named, it) }
        }
    }
}
