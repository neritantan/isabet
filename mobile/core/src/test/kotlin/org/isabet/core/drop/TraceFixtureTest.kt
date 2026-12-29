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
    fun `same as Python`(c: JsonObject) = replay(c, timer = false)

    /** The hardest the timer may be driven: right up to the frame of the next tip. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    fun `the timer changes no decision, only makes reports earlier`(c: JsonObject) = replay(c, timer = true)

    private fun replay(c: JsonObject, timer: Boolean) {
        val early = ArrayList<Sign>()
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
                if (timer) early += finder.onNoTip(t - 1)
                val got = early + finder.onTip(t, Point(v.jsonArray[1].jsonPrimitive.double, v.jsonArray[2].jsonPrimitive.double), Box(x1, y1, x2, y2, 1.0, "bottle"))
                assertEquals(call.getValue("fps").jsonPrimitive.double, finder.fps, 0.002, "fps at $t")
                val want = call.getValue("signs").jsonArray
                if (got.size > want.size) {
                    assertTrue(timer, "${got.size} signs at $t")
                } else {
                    same(want, got, "at $t")
                    early.clear()
                }
                for ((ms, length) in finder.lengths()) lengths[pyRound(ms * 1e6).toLong().toString()] = length
                // the phone has about 17 ms per frame, and the drop thread gives up when three tips wait
                assertTrue(finder.framesTraced <= 3, "${finder.framesTraced} frames of the trace left to one tip, at $t")
            }
            if ("end" in call) same(call.getValue("signs").jsonArray, early + finder.flush(), "at the end")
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

    /** The case "falls", let go at 0.4 s: tips every 40 ms until [lastTip], then only frames without one. */
    private fun tipsStop(lastTip: Long): List<Pair<Double, Sign>> {
        val c = cases().first { it.name == "falls" }.payload
        val finder = TraceFinder(HangModel.read(model))
        val out = ArrayList<Pair<Double, Sign>>()
        val start = 7_000_000_000L
        for (call in c.getValue("calls").jsonArray.map { it.jsonObject }) {
            call["strip"]?.let { s ->
                val (t, x0, y0) = s.jsonArray.map { it.jsonPrimitive.long }
                finder.onStrip(GreyStrip(t, x0.toInt(), y0.toInt(), GreyStrip.WIDTH, GreyStrip.HEIGHT, draw(GreyStrip.WIDTH, GreyStrip.HEIGHT, x0.toInt(), y0.toInt(), call)))
            }
            call["tip"]?.let { v ->
                val t = v.jsonArray[0].jsonPrimitive.long
                val (x1, y1, x2, y2) = call.getValue("bottle").numbers()
                val got = if (t <= start + lastTip * MS) {
                    finder.onTip(t, Point(v.jsonArray[1].jsonPrimitive.double, v.jsonArray[2].jsonPrimitive.double), Box(x1, y1, x2, y2, 1.0, "bottle"))
                } else {
                    finder.onNoTip(t)
                }
                assertTrue(finder.framesTraced <= 3, "${finder.framesTraced} frames of the trace left to one call")
                got.mapTo(out) { (t - start) / 1e6 to it }
            }
        }
        // the drawing ends here; the camera goes on
        for (t in 1140L..1500L step 40) finder.onNoTip(start + t * MS).mapTo(out) { t.toDouble() to it }
        assertEquals(emptyList<Sign>(), finder.flush(), "nothing is left open")
        return out
    }

    @Test
    fun `no tip after the drop - the timer decides in time, as with tips`() {
        val (_, sign) = tipsStop(10_000).single()
        assertTrue(sign.drop)
        val (at, byTimer) = tipsStop(560).single() // let go at 396 ms
        assertEquals(sign, byTimer)
        assertTrue(at < 1200, "decided at $at ms")
    }

    @Test
    fun `a tip older than every strip`() {
        val finder = TraceFinder(HangModel.read(model))
        finder.onStrip(GreyStrip(2_000 * MS, 0, 0, GreyStrip.WIDTH, GreyStrip.HEIGHT, ByteArray(GreyStrip.WIDTH * GreyStrip.HEIGHT)))
        assertEquals(emptyList<Sign>(), finder.onTip(1_000 * MS, Point(100.0, 100.0), Box(50.0, 0.0, 150.0, 110.0, 1.0, "bottle")))
    }

    @Test
    fun `the timer does nothing while a tip could still be joined, or before the first`() {
        val finder = TraceFinder(HangModel.read(model))
        assertEquals(emptyList<Sign>(), finder.onNoTip(5_000 * MS))
        assertEquals(emptyList<Sign>(), tipsStop(100))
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
