package org.isabet.core.drop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.isabet.core.pyRound
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.util.stream.Collectors
import kotlin.math.abs

/**
 * The gone finder on strips of real recordings against the frozen Python (version
 * 2): the same drops, every frame's change under the tip to the last digit, and the
 * same traces looked at, on the same side of the limit. A score above it is the same
 * within 0.05 (the image step is the Kotlin one here; with the reference's own OpenCV
 * step they are equal), and what is left of the others is not below the reference's.
 * The strips show faces and the answers are measured on them, so both stay in
 * $ISABET_DATA and never enter the repo; without them the test is skipped (CI).
 * GoneFixtureTest does the same on drawn strips.
 *
 * drop_gone/NAME.json names its recording ([readStrips]) and holds the answers.
 */
class GoneRealStripsTest {
    private val data = File(System.getProperty("isabet.data") ?: "/srv/isabet-data")

    private class Result(
        val name: String, val frames: Int, val traces: Int, val drops: Int, val times: DropTimes, val calls: List<DoubleArray>,
        val worstScore: Double, val lateMs: List<Double>, val wrong: List<String>,
    )

    @Test
    fun `same decisions as the frozen Python on real strips`() {
        val answers = data.resolve("drop_gone").listFiles { f -> f.extension == "json" }.orEmpty().sortedByDescending { it.length() }
        assumeTrue(answers.isNotEmpty(), "no real strips at $data/drop_gone (skipped)")
        val all = answers.parallelStream().map(::replay).collect(Collectors.toList())
        val steps = DropTimes.STEPS.indices.associate { i -> DropTimes.STEPS[i] to all.sumOf { r -> r.times.frames.sumOf { it[i] } } / 1e6 }
        val calls = all.flatMap { it.calls }
        val perFrame = calls.filter { it[1] > 0 }.map { it[0] / it[1] }.sorted()
        val late = all.flatMap { it.lateMs }.sorted()
        println(
            ("gone, real strips: %d recordings, %d frames, %d traces, %d drops, worst score %.4f, %d differences; reports later than Python by median %.0f, at most %.0f ms; " +
                "ms per camera frame (parallel) median %.2f, p95 %.2f, p99 %.2f; %d frames looked at for traces, %d motions; ms per step %s").format(
                all.size, all.sumOf { it.frames }, all.sumOf { it.traces }, all.sumOf { it.drops }, all.maxOf { it.worstScore }, all.sumOf { it.wrong.size },
                late[late.size / 2], late.last(), perFrame[perFrame.size / 2], perFrame[perFrame.size * 95 / 100], perFrame[perFrame.size * 99 / 100],
                calls.sumOf { it[2] }.toInt(), calls.sumOf { it[3] }.toInt(), steps.mapValues { it.value.toInt() },
            ),
        )
        assertEquals(emptyList<String>(), all.flatMap { r -> r.wrong.map { "${r.name}: $it" } })
        assertTrue(all.sumOf { it.drops } > 0)
    }

    private fun replay(answer: File): Result {
        val want = Json.parseToJsonElement(answer.readText()).jsonObject
        val finder = GoneFinder()
        val times = DropTimes().also { finder.times = it }
        val got = ArrayList<Pair<Long, DropGone>>()
        val gone = HashMap<Long, Double>()
        val traces = HashMap<Long, Double>()
        finder.onGone = { t, v -> gone[t] = v }
        finder.onTrace = { t, v -> traces[pyRound(t * MS).toLong()] = v }
        val calls = ArrayList<DoubleArray>() // ms, camera frames, frames looked at, motions
        val strips = ArrayDeque<Long>()
        var last = 0L
        readStrips(File(want.getValue("recording").jsonPrimitive.content), { finder.onStrip(it); strips.add(it.tNs) }) { t, tip, box ->
            // the timer, driven as hard as it may be: it changes no decision
            val t0 = System.nanoTime()
            val early = finder.onNoTip(t - 1)
            val traced = finder.framesTraced
            val motions = finder.motions
            val drops = early + finder.onTip(t, tip, box)
            val ms = (System.nanoTime() - t0) / 1e6
            var passed = 0
            while (strips.isNotEmpty() && strips.first() <= t) passed++.also { strips.removeFirst() }
            calls.add(doubleArrayOf(ms, passed.toDouble(), (traced + finder.framesTraced).toDouble(), (motions + finder.motions).toDouble()))
            drops.mapTo(got) { t to it }
            last = t
        }
        finder.flush().mapTo(got) { last to it }

        val wrong = ArrayList<String>()
        fun numbers(k: String) = want.getValue(k).jsonArray.associate { (it as JsonArray)[0].jsonPrimitive.long to it[1].jsonPrimitive.double }
        val wantGone = numbers("gone")
        if (gone != wantGone) wrong.add("change under the tip: ${wantGone.count { gone[it.key] != it.value }} of ${wantGone.size} differ, ${gone.size} here")
        val wantTraces = numbers("traces")
        if (traces.keys != wantTraces.keys) wrong.add("${(traces.keys - wantTraces.keys).size} traces too many, ${(wantTraces.keys - traces.keys).size} missing")
        val limit = finder.params.score
        val worst = wantTraces.maxOfOrNull { (t, v) -> traces[t].let { if (it == null) Double.NaN else if (v > limit) abs(it - v) else v - it } } ?: 0.0
        if (!(worst <= 0.05)) wrong.add("a score is off by $worst")
        val across = wantTraces.count { (t, v) -> (v > limit) != ((traces[t] ?: 0.0) > limit) }
        if (across > 0) wrong.add("$across scores on the other side of the limit")

        val wantDrops = want.getValue("drops").jsonArray.map { it.jsonObject }
        fun JsonObject.number(k: String) = getValue(k).jsonPrimitive.long
        if (got.map { it.second.releaseNs } != wantDrops.map { it.number("release_ns") }) wrong.add("drops ${got.map { it.second }}, Python $wantDrops")
        val late = got.zip(wantDrops).filter { "null" != it.second.getValue("tip_ns").toString() }.map { (g, w) -> (g.first - w.number("tip_ns")) / 1e6 }
        return Result(
            answer.nameWithoutExtension, gone.size, traces.size, got.size, times, calls, worst, late, wrong,
        )
    }
}
