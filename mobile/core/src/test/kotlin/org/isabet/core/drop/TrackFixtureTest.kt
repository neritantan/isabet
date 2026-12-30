package org.isabet.core.drop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.isabet.core.Box
import org.isabet.core.Point
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Named
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/**
 * Version 3 against the Python reference on track_fixture.json: drawn strips written by
 * tools/make_track_fixture.py. Every followed tip is the same to the last bit; the same
 * stretches are blocked, the same drops checked, stopped and reported, at the same call.
 */
class TrackFixtureTest {
    /** What a finder said: per call the drops, and the rest in order. */
    private class Said {
        val drops = ArrayList<Pair<Int, DropGone>>()
        val stopped = ArrayList<Pair<Long, String>>()
        val followed = ArrayList<Triple<Long, Double, Double>>()
        val blocks = ArrayList<Triple<Long, Long, String>>()
        val spots = ArrayList<Pair<Double, Double>>()
    }

    private fun play(finder: TrackedGoneFinder, c: JsonObject): Said {
        val said = Said()
        finder.onFollowed = { t, p -> said.followed.add(Triple(t, p.x, p.y)) }
        finder.onBlock = { a, b, why -> said.blocks.add(Triple(a, b, why)) }
        finder.onSpot = { size, far -> said.spots.add(size to far) }
        for ((i, call) in c.getValue("calls").jsonArray.map { it.jsonObject }.withIndex()) {
            if ("reset" in call) {
                finder.reset()
                said.followed.clear() // the reference notes from here on
                said.blocks.clear()
            }
            val got = ArrayList<DropGone>()
            call["strip"]?.let {
                val strip = drawn(call)
                assertEquals(call.getValue("crc").jsonPrimitive.long, crc(strip.grey), "drawing of the strip at ${strip.tNs}")
                got += finder.offer(strip)()
            }
            call["tip"]?.let { v ->
                val (_, x, y) = v.numbers()
                got += finder.onTip(v.jsonArray[0].jsonPrimitive.long, Point(x, y), call.bottle())
            }
            call["no_tip"]?.let { got += finder.onNoTip(it.jsonPrimitive.long) }
            // the calls stop here; what was put off is done before the end counts
            if ("end" in call) got += finder.flush()
            got.mapTo(said.drops) { i to it }
            finder.stopped.mapTo(said.stopped) { it.releaseNs to it.why }
        }
        return said
    }

    private fun check(c: JsonObject, said: Said, late: Boolean) {
        val calls = c.getValue("calls").jsonArray.map { it.jsonObject }
        val want = calls.flatMapIndexed { i, call -> call["drops"]?.jsonArray.orEmpty().map { i to it.jsonObject } }
        assertEquals(want.map { it.second.getValue("release_ns").jsonPrimitive.long }, said.drops.map { it.second.releaseNs }, "drops")
        assertEquals(want.map { it.second.getValue("gone").jsonPrimitive.double }, said.drops.map { it.second.gone }, "change under the tip")
        if (!late) assertEquals(want.map { it.first }, said.drops.map { it.first }, "reported at call")
        else for ((w, g) in want.zip(said.drops)) assertTrue(g.first >= w.first, "reported at call ${g.first}, Python at ${w.first}")
        assertEquals(c.getValue("stopped").jsonArray.map { it.jsonArray[0].jsonPrimitive.long to it.jsonArray[1].jsonPrimitive.content }, said.stopped, "stopped")
        assertEquals(c.getValue("followed").jsonArray.map { v -> v.numbers().let { Triple(v.jsonArray[0].jsonPrimitive.long, it[1], it[2]) } }, said.followed, "followed tips")
        assertEquals(spots(c.getValue("spots"), c.getValue("stopped")), said.spots, "size and distance after the drop")
        assertEquals(
            c.getValue("blocks").jsonArray.map { v -> v.jsonArray.let { Triple(it[0].jsonPrimitive.long, it[1].jsonPrimitive.long, it[2].jsonPrimitive.content) } },
            said.blocks, "blocks",
        )
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    fun `same as Python, at the same call`(c: JsonObject) = check(c, play(TrackedGoneFinder(clock = { 0L }), c), late = false)

    /** The slowest phone: the time of a call is over after its first step. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    fun `too little time changes no decision, only makes it later`(c: JsonObject) {
        if (c.getValue("calls").jsonArray.any { "reset" in it.jsonObject }) return // what was put off then is gone
        var now = 0L
        val finder = TrackedGoneFinder(clock = { now += 1_000 * MS; now })
        finder.mostWaiting = Int.MAX_VALUE
        check(c, play(finder, c), late = true)
    }

    /** Now enough time, now too little: the work is cut at ever other places. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    fun `time that runs out anywhere changes no decision`(c: JsonObject) {
        if (c.getValue("calls").jsonArray.any { "reset" in it.jsonObject }) return
        for (seed in 1L..3L) {
            val random = java.util.Random(seed)
            var now = 0L
            val finder = TrackedGoneFinder(clock = { now += random.nextInt(if (random.nextInt(4) == 0) 9_000_000 else 900_000); now })
            finder.mostWaiting = Int.MAX_VALUE
            check(c, play(finder, c), late = true)
        }
    }

    @Test
    fun `the camera thread only leaves the strip`() {
        var sums = 0
        val counting = object : Correlation {
            val real = KotlinCorrelation()
            override fun sums(image: Piece, part: Piece, at: Places, out: IntArray) {
                sums++
                real.sums(image, part, at, out)
            }
        }
        val c = cases().first { it.name == "no tip again" }.payload
        val finder = TrackedGoneFinder(clock = { 0L }, correlation = { counting })
        var drops = 0
        for (call in c.getValue("calls").jsonArray.map { it.jsonObject }) {
            if ("strip" in call) {
                val before = sums
                val work = finder.offer(drawn(call)) // the camera thread
                assertEquals(before, sums, "matches worked out on the camera thread")
                drops += work().size // the drop thread
            }
            call["tip"]?.let { v -> drops += finder.onTip(v.jsonArray[0].jsonPrimitive.long, v.numbers().let { Point(it[1], it[2]) }, call.bottle()).size }
        }
        assertEquals(1, drops)
        assertTrue(sums > 30, "$sums matches")
    }

    @Test
    fun `too far behind - it starts afresh`() {
        var now = 0L
        val finder = TrackedGoneFinder(clock = { now += 1_000 * MS; now })
        finder.mostWaiting = 5
        val calls = cases().first { it.name == "no tip again" }.payload.getValue("calls").jsonArray.map { it.jsonObject }
        for (call in calls) {
            if ("strip" in call) finder.onStrip(drawn(call))
            call["tip"]?.let { v -> finder.onTip(v.jsonArray[0].jsonPrimitive.long, v.numbers().let { Point(it[1], it[2]) }, call.bottle()) }
            assertTrue(finder.waiting <= 5)
        }
        assertTrue(finder.restarts > 0)
    }

    @Test
    fun `prepare leaves nothing behind and goes through every part`() {
        var sums = 0
        val finder = TrackedGoneFinder(clock = { 0L }, correlation = {
            val real = KotlinCorrelation()
            object : Correlation {
                override fun sums(image: Piece, part: Piece, at: Places, out: IntArray) {
                    sums++
                    real.sums(image, part, at, out)
                }
            }
        })
        finder.prepare()
        // about 30 to follow and to compare tips, and 13 sizes in each of three frames or more
        assertTrue(sums > 30 + 3 * 13, "$sums matches")
        val c = cases().first { it.name == "no tip for a while" }.payload
        check(c, play(finder, c), late = false)
    }

    companion object {
        private val fixture: JsonObject by lazy {
            Json.parseToJsonElement(TrackFixtureTest::class.java.getResource("/track_fixture.json")!!.readText()).jsonObject
        }

        @JvmStatic
        fun cases(): List<Named<JsonObject>> = fixture.getValue("cases").jsonArray.map { it.jsonObject }
            .map { Named.of(it.getValue("name").jsonPrimitive.content, it) }

        internal fun drawn(call: JsonObject): GreyStrip {
            val (t, x0, y0) = call.getValue("strip").jsonArray.map { it.jsonPrimitive.long }
            return GreyStrip(t, x0.toInt(), y0.toInt(), GreyStrip.WIDTH, GreyStrip.HEIGHT, draw(GreyStrip.WIDTH, GreyStrip.HEIGHT, x0.toInt(), y0.toInt(), call))
        }

        internal fun JsonObject.bottle() = getValue("bottle").numbers().let { (x1, y1, x2, y2) -> Box(x1, y1, x2, y2, 1.0, "bottle") }
    }
}

/**
 * The size and the distance Python measured after each drop, where it got that far. Not for
 * the drops in a blocked stretch: there Python measures too and does not use it, Kotlin does not.
 */
internal fun spots(spots: JsonElement, stopped: JsonElement): List<Pair<Double, Double>> {
    val why = stopped.jsonArray.associate { it.jsonArray[0].jsonPrimitive.long to it.jsonArray[1].jsonPrimitive.contentOrNull }
    return spots.jsonArray.map { it.jsonArray }
        .filter { it.size == 4 && why[it[0].jsonPrimitive.long] == it[1].jsonPrimitive.contentOrNull }
        .map { it[2].jsonPrimitive.double to it[3].jsonPrimitive.double }
}
