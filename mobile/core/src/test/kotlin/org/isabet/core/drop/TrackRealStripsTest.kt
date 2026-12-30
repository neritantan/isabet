package org.isabet.core.drop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.util.stream.Collectors

/**
 * Version 3 on strips of real recordings against the Python reference: every followed tip
 * to the last bit, the same stretches blocked, the same drops checked, stopped and why,
 * and the same drops reported. The time of a call is limited as on a phone, by the real
 * clock, so the reports may come later than Python's; how much is printed.
 *
 * The strips show faces and the answers are measured on them, so both stay in $ISABET_DATA
 * and never enter the repo; without them the test is skipped (CI). TrackFixtureTest does
 * the same on drawn strips. drop_track/NAME.json names its recording ([readStrips]) and
 * holds the answers.
 */
class TrackRealStripsTest {
    private val data = File(System.getProperty("isabet.data") ?: "/srv/isabet-data")

    private class Result(val name: String, val frames: List<Double>, val drops: Int, val followed: Int, val lateMs: List<Double>, val wrong: List<String>, val restarts: Int)

    @Test
    fun `same decisions as Python on real strips`() {
        val answers = data.resolve("drop_track").listFiles { f -> f.extension == "json" }.orEmpty().sortedByDescending { it.length() }
        assumeTrue(answers.isNotEmpty(), "no real strips at $data/drop_track (skipped)")
        val all = answers.parallelStream().map(::replay).collect(Collectors.toList())
        val ms = all.flatMap { it.frames }.sorted()
        val late = all.flatMap { it.lateMs }.sorted()
        println(
            ("track, real strips: %d recordings, %d camera frames, %d followed, %d drops, %d differences, %d restarts; reports later than Python by median %.0f, at most %.0f ms; " +
                "ms per camera frame (parallel) median %.2f, p95 %.2f, p99 %.2f, most %.1f").format(
                all.size, ms.size, all.sumOf { it.followed }, all.sumOf { it.drops }, all.sumOf { it.wrong.size }, all.sumOf { it.restarts },
                late.getOrElse(late.size / 2) { 0.0 }, late.lastOrNull() ?: 0.0, ms[ms.size / 2], ms[ms.size * 95 / 100], ms[ms.size * 99 / 100], ms.last(),
            ),
        )
        assertEquals(emptyList<String>(), all.flatMap { r -> r.wrong.map { "${r.name}: $it" } })
        assertTrue(all.sumOf { it.drops } > 0)
    }

    private fun replay(answer: File): Result {
        val want = Json.parseToJsonElement(answer.readText()).jsonObject
        val finder = TrackedGoneFinder()
        finder.mostWaiting = Int.MAX_VALUE // many run at once here
        val got = ArrayList<Pair<Double, DropGone>>() // with the newest strip's time
        val stopped = ArrayList<Pair<Long, String>>()
        val followed = ArrayList<List<Number>>()
        val blocks = ArrayList<List<Any>>()
        finder.onFollowed = { t, p -> followed.add(listOf(t, p.x, p.y)) }
        finder.onBlock = { a, b, why -> blocks.add(listOf(a, b, why)) }
        val spots = ArrayList<Pair<Double, Double>>()
        finder.onSpot = { size, far -> spots.add(size to far) }
        val strips = ArrayList<Double>() // time of the strip at or before each call
        val ms = ArrayList<Double>()
        fun note(drops: List<DropGone>) {
            drops.mapTo(got) { strips.last() to it }
            finder.stopped.mapTo(stopped) { it.releaseNs to it.why }
        }
        readStrips(File(want.getValue("recording").jsonPrimitive.content), { s ->
            strips.add(s.tNs / 1e6)
            val t0 = System.nanoTime()
            val drops = finder.onStrip(s)
            ms.add((System.nanoTime() - t0) / 1e6)
            note(drops)
        }) { t, tip, box ->
            strips.add(strips.lastOrNull() ?: 0.0)
            val t0 = System.nanoTime()
            val drops = finder.onTip(t, tip, box)
            if (ms.isNotEmpty()) ms[ms.size - 1] += (System.nanoTime() - t0) / 1e6
            note(drops)
        }
        strips.add(strips.last())
        note(finder.flush())

        val wrong = ArrayList<String>()
        fun <T> same(what: String, a: List<T>, b: List<T>) {
            if (a == b) return
            val i = a.zip(b).indexOfFirst { it.first != it.second }.let { if (it < 0) minOf(a.size, b.size) else it }
            wrong.add("$what: ${b.size}, Python ${a.size}; first difference at $i: ${b.getOrNull(i)}, Python ${a.getOrNull(i)}")
        }
        val drops = want.getValue("drops").jsonArray.map { it.jsonObject }
        same("drops", drops.map { it.getValue("release_ns").jsonPrimitive.long to it.getValue("gone").jsonPrimitive.double }, got.map { it.second.releaseNs to it.second.gone })
        same("stopped", want.getValue("dropped").jsonArray.map { it.jsonArray[0].jsonPrimitive.long to it.jsonArray[1].jsonPrimitive.content }, stopped)
        same("followed", want.getValue("followed").jsonArray.map { v -> listOf<Number>(v.jsonArray[0].jsonPrimitive.long, v.jsonArray[1].jsonPrimitive.double, v.jsonArray[2].jsonPrimitive.double) }, followed)
        same("blocks", want.getValue("blocks").jsonArray.map { v -> listOf<Any>(v.jsonArray[0].jsonPrimitive.long, v.jsonArray[1].jsonPrimitive.long, v.jsonArray[2].jsonPrimitive.content) }, blocks)
        same("sizes and distances", spots(want.getValue("spots"), want.getValue("dropped")), spots)
        val late = got.zip(drops).map { (g, w) -> g.first - strips[w.getValue("call").jsonPrimitive.long.toInt() - 1] }
        return Result(answer.nameWithoutExtension, ms, got.size, followed.size, late, wrong, finder.restarts)
    }
}
