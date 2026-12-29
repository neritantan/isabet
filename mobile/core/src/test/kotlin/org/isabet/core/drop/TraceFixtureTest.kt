package org.isabet.core.drop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.isabet.core.Box
import org.isabet.core.Point
import org.isabet.core.pyRound
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Named
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.util.Base64

/**
 * The trace finder against the Python reference on trace_fixture.json: drawn
 * strips written by tools/make_trace_fixture.py, with the small network that is in
 * the file. The same signs at the same tips with the same decisions; lengths and
 * scores within 0.002, times within 0.01 ms.
 */
class TraceFixtureTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    fun `same as Python`(c: JsonObject) {
        val finder = TraceFinder(HangModel.read(model), TraceParams(minFps = c.getValue("min_fps").jsonPrimitive.double))
        finder.prepare() // leaves nothing behind
        val lengths = HashMap<String, Double>()
        for (call in c.getValue("calls").jsonArray.map { it.jsonObject }) {
            if ("reset" in call) finder.reset()
            call["strip"]?.let { s ->
                val (t, x0, y0) = s.jsonArray.map { it.jsonPrimitive.long }
                val grey = draw(GreyStrip.WIDTH, GreyStrip.HEIGHT, x0.toInt(), y0.toInt(), call)
                assertEquals(call.getValue("crc").jsonPrimitive.long, crc(grey), "drawing of the strip at $t")
                finder.onStrip(GreyStrip(t, x0.toInt(), y0.toInt(), GreyStrip.WIDTH, GreyStrip.HEIGHT, grey))
            }
            call["tip"]?.let { v ->
                val t = v.jsonArray[0].jsonPrimitive.long
                val (x1, y1, x2, y2) = call.getValue("bottle").numbers()
                val got = finder.onTip(t, Point(v.jsonArray[1].jsonPrimitive.double, v.jsonArray[2].jsonPrimitive.double), Box(x1, y1, x2, y2, 1.0, "bottle"))
                assertEquals(call.getValue("fps").jsonPrimitive.double, finder.fps, 0.002, "fps at $t")
                same(call.getValue("signs").jsonArray, got, "at $t")
                for ((ms, length) in finder.lengths()) lengths[pyRound(ms * 1e6).toLong().toString()] = length
                // the phone has about 17 ms per frame, and the drop thread gives up when three tips wait
                assertTrue(finder.framesTraced <= 3, "${finder.framesTraced} frames of the trace left to one tip, at $t")
            }
            if ("end" in call) same(call.getValue("signs").jsonArray, finder.flush(), "at the end")
        }
        val want = c.getValue("lengths").jsonObject
        assertEquals(want.keys, lengths.keys, "frames with a length")
        for ((t, v) in want) assertEquals(v.jsonPrimitive.double, lengths.getValue(t), 0.002, "length at $t")
    }

    private fun same(want: JsonArray, got: List<Sign>, at: String) {
        assertEquals(want.map { it.jsonObject.getValue("drop").jsonPrimitive.boolean }, got.map { it.drop }, "decisions $at")
        for ((w, g) in want.map { it.jsonObject }.zip(got)) {
            fun number(k: String) = w.getValue(k).jsonPrimitive.double
            assertEquals(number("gone_ns") / 1e6, g.goneNs / 1e6, 0.01, "gone $at")
            assertEquals(number("release_ns") / 1e6, g.releaseNs / 1e6, 0.01, "release $at")
            assertEquals(number("before"), g.before, 0.002, "before $at")
            assertEquals(number("after"), g.after, 0.002, "after $at")
            assertEquals(number("score"), g.score, 0.002, "score $at")
        }
    }

    @Test
    fun `prepare goes through a trace and makes one background`() {
        var made = 0
        var frames = 0
        val finder = TraceFinder(HangModel.read(model)) {
            made++
            val real = KotlinBackground()
            object : Background by real {
                override fun frame(strip: GreyStrip, x: Int, y: Int, area: Area, out: Grey) {
                    frames++
                    real.frame(strip, x, y, area, out)
                }
            }
        }
        finder.times = DropTimes()
        finder.prepare()
        finder.prepare()
        assertEquals(1, made)
        // at 0.2 mm per px a fall is out of the strip after 0.1 s: some 9 frames
        assertTrue(frames >= 2 * 6, "$frames frames")
        assertTrue(finder.times!!.frames.isEmpty(), "the warm-up is not timed")
    }

    @Test
    fun `a file that is no model or is cut off is refused`() {
        assertThrows(IllegalArgumentException::class.java) { HangModel.read("tip.ms, not a hanging-drop model".toByteArray()) }
        assertThrows(IllegalArgumentException::class.java) { HangModel.read(model + ByteArray(4)) }
        assertThrows(RuntimeException::class.java) { HangModel.read(model.copyOf(model.size - 4)) }
    }

    companion object {
        private val fixture: JsonObject by lazy {
            val text = TraceFixtureTest::class.java.getResource("/trace_fixture.json")!!.readText()
            Json.parseToJsonElement(text).jsonObject
        }
        private val model: ByteArray by lazy { Base64.getDecoder().decode(fixture.getValue("model").jsonPrimitive.content) }

        @JvmStatic
        fun cases(): List<Named<JsonObject>> = fixture.getValue("cases").jsonArray.map { it.jsonObject }
            .map { Named.of(it.getValue("name").jsonPrimitive.content, it) }
    }
}
