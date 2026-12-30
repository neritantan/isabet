package org.isabet.core.drop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.isabet.core.Box
import org.isabet.core.Point
import org.isabet.core.pyRound
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Named
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/**
 * The gone finder against the Python reference on gone_fixture.json: drawn strips
 * written by tools/make_gone_fixture.py. Every frame's change under the tip is the
 * same to the last digit; the same traces are looked at; a score above the limit is
 * the same within 0.01, and what is left of the others is never below the
 * reference's and never above the limit; and the same drops are reported.
 */
class GoneFixtureTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    fun `same as Python, with the same tip`(c: JsonObject) = replay(c) { late -> late == 0.0 }

    /** The hardest the timer may be driven: right up to the frame of the next tip. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    fun `the timer changes no decision, only makes it earlier`(c: JsonObject) = replay(c, timer = true) { late -> late <= 0 }

    /** The slowest phone: the time of a call is over after its first step. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    fun `too little time changes no decision, only makes it later`(c: JsonObject) {
        var now = 0L
        replay(c, clock = { now += 1_000 * MS; now }) { late -> late >= 0 }
    }

    private fun replay(c: JsonObject, timer: Boolean = false, clock: (() -> Long)? = null, late: (Double) -> Boolean) {
        val finder = GoneFinder(GoneParams(minFps = c.getValue("min_fps").jsonPrimitive.double), clock ?: { 0L }) // it stands still: time enough
        if (timer) finder.prepare() // leaves nothing behind
        val gone = HashMap<String, Double>()
        val traces = HashMap<String, Double>()
        finder.onGone = { t, v -> gone[t.toString()] = v }
        finder.onTrace = { t, v -> traces[pyRound(t * MS).toLong().toString()] = v }
        val want = ArrayList<Pair<Long, JsonObject>>() // with the time of the call
        val got = ArrayList<Pair<Long, DropGone>>()
        var now = 0L
        for (call in c.getValue("calls").jsonArray.map { it.jsonObject }) {
            if ("reset" in call) finder.reset()
            call["strip"]?.let {
                val strip = drawn(call)
                assertEquals(call.getValue("crc").jsonPrimitive.long, crc(strip.grey), "drawing of the strip at ${strip.tNs}")
                finder.onStrip(strip)
                now = strip.tNs
            }
            call["tip"]?.let { v ->
                val t = v.jsonArray[0].jsonPrimitive.long
                if (timer) finder.onNoTip(t - 1).mapTo(got) { now to it }
                finder.onTip(t, v.point(), call.bottle()).mapTo(got) { now to it }
                assertEquals(call.getValue("fps").jsonPrimitive.double, finder.fps, 0.002, "fps at $t")
                if (clock != null) assertTrue(finder.framesTraced + finder.motions <= 1, "more than a step at $t")
            }
            if ("end" in call) finder.flush().mapTo(got) { now to it }
            call["drops"]?.jsonArray?.mapTo(want) { now to it.jsonObject }
        }

        assertEquals(c.getValue("gone").jsonObject.mapValues { it.value.jsonPrimitive.double }, gone, "change under the tip")
        val scores = c.getValue("traces").jsonObject.mapValues { it.value.jsonPrimitive.double }
        if (c.getValue("calls").jsonArray.any { "reset" in it.jsonObject }) {
            // what was put off when it started afresh is gone; the app calls flush before that
            assertTrue(scores.keys.containsAll(traces.keys), "traces looked at")
        } else {
            assertEquals(scores.keys, traces.keys, "traces looked at")
        }
        val limit = finder.params.score
        for ((t, v) in traces) {
            val score = scores.getValue(t)
            if (score > limit) assertEquals(score, v, 0.01, "score of the trace at $t")
            assertEquals(score > limit, v > limit, "the trace at $t is over the limit")
            assertTrue(v >= score - 0.01, "the most the trace at $t can be: $v, but it is $score")
        }
        assertEquals(want.map { it.second.getValue("release_ns").jsonPrimitive.long }, got.map { it.second.releaseNs }, "drops")
        for ((w, g) in want.zip(got)) {
            assertEquals(w.second.getValue("gone").jsonPrimitive.double, g.second.gone, "change under the tip of the drop")
            assertEquals(w.second.getValue("score").jsonPrimitive.double, g.second.score, 0.01, "score of the drop")
            val by = (g.first - w.first) / 1e6
            assertTrue(late(by), "reported $by ms after Python")
        }
    }

    /** The case "falls", let go at 0.3 s: tips every 50 ms until [lastTip] ms, then only frames without one. */
    private fun tipsStop(lastTip: Long): List<Pair<Double, DropGone>> {
        val finder = GoneFinder(clock = { 0L })
        val out = ArrayList<Pair<Double, DropGone>>()
        val start = 7_000_000_000L
        for (call in cases().first { it.name == "falls" }.payload.getValue("calls").jsonArray.map { it.jsonObject }) {
            if ("strip" in call) finder.onStrip(drawn(call))
            call["tip"]?.let { v ->
                val t = v.jsonArray[0].jsonPrimitive.long
                val got = if (t <= start + lastTip * MS) finder.onTip(t, v.point(), call.bottle()) else finder.onNoTip(t)
                got.mapTo(out) { (t - start) / 1e6 to it }
            }
        }
        // the drawing ends here; the camera goes on
        for (t in 720L..1100L step 40) finder.onNoTip(start + t * MS).mapTo(out) { t.toDouble() to it }
        assertEquals(emptyList<DropGone>(), finder.flush(), "nothing is left open")
        return out
    }

    @Test
    fun `no tip after the drop - the timer decides in time, as with tips`() {
        val (_, drop) = tipsStop(10_000).single()
        val (at, byTimer) = tipsStop(470).single()
        assertEquals(drop.releaseNs, byTimer.releaseNs)
        assertEquals(drop.score, byTimer.score)
        assertTrue(at < 650, "decided at $at ms")
    }

    @Test
    fun `a tip older than every strip`() {
        val finder = GoneFinder()
        finder.onStrip(GreyStrip(2_000 * MS, 0, 0, GreyStrip.WIDTH, GreyStrip.HEIGHT, ByteArray(GreyStrip.WIDTH * GreyStrip.HEIGHT)))
        assertEquals(emptyList<DropGone>(), finder.onTip(1_000 * MS, Point(100.0, 100.0), Box(50.0, 0.0, 150.0, 110.0, 1.0, "bottle")))
    }

    @Test
    fun `the timer does nothing before the first tip, and finds nothing without tips`() {
        assertEquals(emptyList<DropGone>(), GoneFinder().onNoTip(5_000 * MS))
        assertEquals(emptyList<DropGone>(), tipsStop(100))
    }

    @Test
    fun `prepare works out motions too, and makes one background`() {
        var made = 0
        var motions = 0
        val finder = GoneFinder {
            made++
            val real = KotlinBackground()
            object : Background by real {
                override fun neighbour(strip: GreyStrip, x: Int, y: Int, dx: Int, dy: Int, out: Grey) {
                    motions++
                    real.neighbour(strip, x, y, dx, dy, out)
                }
            }
        }
        finder.times = DropTimes()
        finder.prepare()
        finder.prepare()
        assertEquals(1, made)
        assertTrue(motions in 2 * 10..2 * 30, "$motions motions")
        assertTrue(finder.times!!.frames.isEmpty(), "the warm-up is not timed")
    }

    companion object {
        private val fixture: JsonObject by lazy {
            Json.parseToJsonElement(GoneFixtureTest::class.java.getResource("/gone_fixture.json")!!.readText()).jsonObject
        }

        @JvmStatic
        fun cases(): List<Named<JsonObject>> = fixture.getValue("cases").jsonArray.map { it.jsonObject }
            .map { Named.of(it.getValue("name").jsonPrimitive.content, it) }

        private fun drawn(call: JsonObject): GreyStrip {
            val (t, x0, y0) = call.getValue("strip").jsonArray.map { it.jsonPrimitive.long }
            return GreyStrip(t, x0.toInt(), y0.toInt(), GreyStrip.WIDTH, GreyStrip.HEIGHT, draw(GreyStrip.WIDTH, GreyStrip.HEIGHT, x0.toInt(), y0.toInt(), call))
        }

        /** The place in a tip of the file: time, x, y. */
        private fun JsonElement.point() = numbers().let { Point(it[1], it[2]) }

        private fun JsonObject.bottle() = getValue("bottle").numbers().let { (x1, y1, x2, y2) -> Box(x1, y1, x2, y2, 1.0, "bottle") }
    }
}
