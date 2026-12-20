package org.isabet.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Named
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/**
 * The Kotlin measures against the Python ones (isabet.measures.frame_measures)
 * on measures_fixture.json: synthetic frames written by
 * tools/make_measure_fixture.py, normal and degenerate. Every value within 1e-6,
 * and null exactly where Python has None.
 */
class MeasuresTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("frames")
    fun `same measures as Python`(f: JsonObject) {
        val m = Measures.frame(
            tMs = f.getValue("t_ms").jsonPrimitive.long,
            i = f.getValue("i").jsonPrimitive.int,
            points = points(f["points"]),
            blendshapes = (f["blendshapes"] as? JsonObject)?.mapValues { it.value.jsonPrimitive.double },
            matrix = (f["matrix"] as? JsonArray)?.map { row -> row.jsonArray.map { it.jsonPrimitive.double }.toDoubleArray() }?.toTypedArray(),
            irisMm = IRIS_MM,
            fPx = f.optDouble("f_px"),
        )
        val e = f.obj("expected")
        assertEquals(e.getValue("face").jsonPrimitive.boolean, m.face)
        val actual = mapOf(
            "ear_l" to m.earL, "ear_r" to m.earR,
            "pitch_deg" to m.pitchDeg, "yaw_deg" to m.yawDeg, "roll_deg" to m.rollDeg,
            "iris_px" to m.irisPx, "mm_per_px" to m.mmPerPx, "dist_mm" to m.distMm,
            "blink_score_l" to m.blinkScoreL, "blink_score_r" to m.blinkScoreR,
            "squint_score_l" to m.squintScoreL, "squint_score_r" to m.squintScoreR,
            "face_width_px" to m.faceWidthPx,
            "eye_l_x" to m.eyeL?.x, "eye_l_y" to m.eyeL?.y, "eye_r_x" to m.eyeR?.x, "eye_r_y" to m.eyeR?.y,
        )
        val expected = HashMap<String, Double?>()
        for ((k, v) in e) {
            if (k == "face") continue
            if (k == "eye_l" || k == "eye_r") {
                val p = v as? JsonArray
                expected["${k}_x"] = p?.get(0)?.jsonPrimitive?.double
                expected["${k}_y"] = p?.get(1)?.jsonPrimitive?.double
            } else {
                expected[k] = if (v is JsonNull) null else v.jsonPrimitive.double
            }
        }
        assertEquals(expected.keys, actual.keys)
        for ((k, want) in expected) {
            val got = actual.getValue(k)
            if (want == null) assertNull(got, "$k: Python None, Kotlin $got") else {
                assertTrue(got != null && kotlin.math.abs(got - want) <= 1e-6, "$k: Python $want, Kotlin $got")
            }
        }
    }

    @Test
    fun `the fixture covers the degenerate branches`() {
        val all = FIXTURE.getValue("frames").jsonArray.map { it.jsonObject.obj("expected") }
        fun nulls(k: String) = all.count { it[k] is JsonNull }
        assertTrue(all.count { !it.getValue("face").jsonPrimitive.boolean } > 0)
        for (k in listOf("ear_r", "iris_px", "pitch_deg", "face_width_px", "dist_mm", "squint_score_r")) {
            assertTrue(nulls(k) > 0, "no null $k")
        }
        val pitches = all.mapNotNull { (it["pitch_deg"] as? kotlinx.serialization.json.JsonPrimitive)?.takeUnless { p -> p is JsonNull }?.double }
        assertTrue(pitches.any { it == 90.0 } && pitches.any { it == -90.0 }, "gimbal lock frames")
    }

    companion object {
        private val JSON = Json { allowSpecialFloatingPointValues = true }
        val FIXTURE: JsonObject = JSON.parseToJsonElement(
            MeasuresTest::class.java.getResource("/measures_fixture.json")!!.readText(),
        ).jsonObject
        private val IRIS_MM = FIXTURE.getValue("iris_mm").jsonPrimitive.double

        /** 478 points: the listed ones, every other at (0, 0) as the generator does. */
        fun points(e: JsonElement?): DoubleArray? {
            if (e == null || e is JsonNull) return null
            val p = DoubleArray(2 * Landmarks.NUM)
            for ((k, xy) in e.jsonObject) {
                val a = xy.jsonArray
                p[2 * k.toInt()] = a[0].jsonPrimitive.double
                p[2 * k.toInt() + 1] = a[1].jsonPrimitive.double
            }
            return p
        }

        @JvmStatic
        fun frames() = FIXTURE.getValue("frames").jsonArray.map {
            Named.of("frame ${it.jsonObject.getValue("i").jsonPrimitive.int}", it.jsonObject)
        }
    }
}
