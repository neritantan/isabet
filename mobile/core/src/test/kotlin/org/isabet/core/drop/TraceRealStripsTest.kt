package org.isabet.core.drop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.util.stream.Collectors
import kotlin.math.abs

/**
 * The trace finder with the weights of version 1 on strips of real recordings
 * against the frozen Python: the same signs at the same tips with the same
 * decisions, lengths within 0.001, scores within 0.01, times within 1 ms. The
 * strips show faces and the answers are measured on them, so both stay in
 * $ISABET_DATA and never enter the repo; without them the test is skipped (CI).
 * TraceFixtureTest does the same on drawn strips.
 *
 * drop_trace/NAME.json names its recording ([readStrips]) and holds the frozen
 * version's signs and lengths; the weights are models/drop_trace/surum1.bin.
 */
class TraceRealStripsTest {
    private val data = File(System.getProperty("isabet.data") ?: "/srv/isabet-data")

    private class Result(
        val name: String, val frames: Int, val signs: Int, val drops: Int, val ms: Double, val times: DropTimes,
        val worstLength: Double, val worstScore: Double, val worstMs: Double, val wrong: List<String>,
    )

    @Test
    fun `same decisions as the frozen Python on real strips`() {
        val answers = data.resolve("drop_trace").listFiles { f -> f.extension == "json" }.orEmpty().sortedByDescending { it.length() }
        assumeTrue(answers.isNotEmpty(), "no real strips at $data/drop_trace (skipped)")
        val weights = data.resolve("models/drop_trace/surum1.bin").readBytes()
        val all = answers.parallelStream().map { replay(it, weights) }.collect(Collectors.toList())
        val steps = DropTimes.STEPS.indices.associate { i -> DropTimes.STEPS[i] to all.sumOf { r -> r.times.frames.sumOf { it[i] } } / 1e6 }
        println(
            "trace, real strips: %d recordings, %d frames, %d signs, %d drops, worst length %.6f, score %.4f, time %.4f ms, %.2f ms per frame (parallel), %d differences; ms per step %s".format(
                all.size, all.sumOf { it.frames }, all.sumOf { it.signs }, all.sumOf { it.drops }, all.maxOf { it.worstLength }, all.maxOf { it.worstScore },
                all.maxOf { it.worstMs }, all.sumOf { it.ms } / all.sumOf { it.frames }, all.sumOf { it.wrong.size }, steps.mapValues { it.value.toInt() },
            ),
        )
        assertEquals(emptyList<String>(), all.flatMap { r -> r.wrong.map { "${r.name}: $it" } })
        assertTrue(all.sumOf { it.drops } > 0)
    }

    private fun replay(answer: File, weights: ByteArray): Result {
        val want = Json.parseToJsonElement(answer.readText()).jsonObject
        val finder = TraceFinder(HangModel.read(weights))
        val times = DropTimes().also { finder.times = it }
        val got = ArrayList<Pair<Long?, Sign>>()
        val lengths = HashMap<Double, Double>()
        var ns = 0L
        readStrips(File(want.getValue("recording").jsonPrimitive.content), finder::onStrip) { t, tip, box ->
            val t0 = System.nanoTime()
            // the timer, driven as hard as it may be: it changes no decision
            val signs = finder.onNoTip(t - 1) + finder.onTip(t, tip, box)
            ns += System.nanoTime() - t0
            signs.mapTo(got) { t to it }
            lengths += finder.lengths()
        }
        finder.flush().mapTo(got) { null to it }

        val wrong = ArrayList<String>()
        val wantLengths = want.getValue("lengths").jsonArray.associate { it.jsonArray[0].jsonPrimitive.double to it.jsonArray[1].jsonPrimitive.double }
        if (lengths.keys != wantLengths.keys) wrong.add("${lengths.size} frames with a length, Python ${wantLengths.size}")
        val worstLength = wantLengths.maxOfOrNull { (t, v) -> abs((lengths[t] ?: Double.NaN) - v) } ?: 0.0
        if (!(worstLength <= 1e-3)) wrong.add("a length is off by $worstLength")

        val wantSigns = want.getValue("signs").jsonArray.map { it.jsonObject }
        fun JsonObject.number(k: String) = getValue(k).jsonPrimitive.double
        fun decision(tip: Long?, drop: Boolean) = "${tip ?: "end"} $drop"
        val a = got.map { (t, s) -> decision(t, s.drop) }
        val b = wantSigns.map { decision((it.getValue("tip_ns") as JsonPrimitive).longOrNull, it.getValue("drop").jsonPrimitive.boolean) }
        if (a != b) wrong.add("signs $a, Python $b")
        val pairs = got.map { it.second }.zip(wantSigns)
        val worstScore = pairs.maxOfOrNull { (g, w) -> abs(g.score - w.number("score")) } ?: 0.0
        if (worstScore > 0.01) wrong.add("a score is off by $worstScore")
        val worstMs = pairs.maxOfOrNull { (g, w) -> maxOf(abs(g.goneNs - w.number("gone_ns")), abs(g.releaseNs - w.number("release_ns"))) / 1e6 } ?: 0.0
        if (worstMs > 1.0) wrong.add("a time is off by $worstMs ms")
        return Result(answer.nameWithoutExtension, wantLengths.size, got.size, got.count { it.second.drop }, ns / 1e6, times, worstLength, worstScore, worstMs, wrong)
    }
}
