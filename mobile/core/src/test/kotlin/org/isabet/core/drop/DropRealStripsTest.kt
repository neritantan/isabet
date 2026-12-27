package org.isabet.core.drop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.isabet.core.Box
import org.isabet.core.Point
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.stream.Collectors
import java.util.zip.GZIPInputStream
import kotlin.math.abs

/**
 * The drop finder on strips cut from real recordings against the Python
 * reference: same decisions on the same frames, spots within 0.1 mm, release
 * within 1 ms. The strips show faces, so they stay in
 * $ISABET_DATA/drop_strips and never enter the repo; without that folder the
 * test is skipped (CI). DropFixtureTest does the same on drawn strips.
 *
 * A recording NAME.bin.gz (little endian) is the calls in order: 'S' tNs i64,
 * frame number, x0, y0, width, height i32, grey bytes; 'T' tNs i64, tip x, y and
 * bottle x1, y1, x2, y2 f64; 'X' the same for a tip the phone skipped (here it is
 * not); 'G' (gravity, 32 bytes) and 'D' (36 bytes) are skipped. NAME.F.json is the
 * reference's answer with min_fps F.
 */
class DropRealStripsTest {
    private val root = File(System.getProperty("isabet.data") ?: "/srv/isabet-data").resolve("drop_strips")

    private class Result(val name: String, val drops: Int, val frames: Int, val ms: Double, val spots: Int, val worstMm: Double, val worstMs: Double, val wrong: List<String>)

    @Test
    fun `same decisions as Python on real strips`() {
        val answers = (root.listFiles { f -> f.isDirectory } ?: emptyArray()).flatMap { d ->
            d.listFiles { f -> f.extension == "json" }!!.toList()
        }.sorted()
        assumeTrue(answers.isNotEmpty(), "no real strips at $root (skipped)")
        val all = answers.parallelStream().map(::replay).collect(Collectors.toList())
        for (r in all) if (r.drops > 0 || r.wrong.isNotEmpty()) {
            println("%s: %d falls, %d spots, worst %.3f mm %.3f ms %s".format(r.name, r.drops, r.spots, r.worstMm, r.worstMs, r.wrong))
        }
        println(
            "real strips: %d runs, %d frames looked at, %d falls, %d spots, worst spot %.4f mm, worst release %.4f ms, %.2f ms per frame (parallel), %d differences".format(
                all.size, all.sumOf { it.frames }, all.sumOf { it.drops }, all.sumOf { it.spots }, all.maxOf { it.worstMm },
                all.maxOf { it.worstMs }, all.sumOf { it.ms } / all.sumOf { it.frames }, all.sumOf { it.wrong.size },
            ),
        )
        assertEquals(emptyList<String>(), all.flatMap { r -> r.wrong.map { "${r.name}: $it" } })
        assertTrue(all.sumOf { it.drops } > 0)
    }

    private fun replay(answer: File): Result {
        val want = Json.parseToJsonElement(answer.readText()).jsonObject
        val minFps = want.getValue("min_fps").jsonPrimitive.double
        val finder = DropFinder(FinderParams(minFps = minFps))
        val found = ArrayList<Pair<Long, DropFound>>()
        val spots = HashMap<Long, List<Spot>>()
        var frames = 0
        var ns = 0L
        val bin = answer.resolveSibling(answer.name.substringBefore('.') + ".bin.gz")
        DataInputStream(GZIPInputStream(bin.inputStream(), 1 shl 16).buffered(1 shl 16)).use { f ->
            fun buf(n: Int) = ByteBuffer.wrap(ByteArray(n).also(f::readFully)).order(ByteOrder.LITTLE_ENDIAN)
            while (true) {
                when (val kind = f.read()) {
                    -1 -> break
                    'S'.code -> {
                        val b = buf(28)
                        val t = b.long
                        b.int
                        val x = b.int
                        val y = b.int
                        val w = b.int
                        val h = b.int
                        finder.onStrip(GreyStrip(t, x, y, w, h, ByteArray(w * h).also(f::readFully)))
                    }
                    'T'.code, 'X'.code -> {
                        val b = buf(56)
                        val t = b.long
                        val tip = Point(b.double, b.double)
                        val box = Box(b.double, b.double, b.double, b.double, 1.0, "bottle")
                        val t0 = System.nanoTime()
                        val d = finder.onTip(t, tip, box)
                        ns += System.nanoTime() - t0
                        frames += finder.framesLooked
                        finder.spotsByFrame().let(spots::putAll)
                        if (d != null) found.add(t to d)
                    }
                    'G'.code -> buf(32)
                    'D'.code -> buf(36)
                    else -> error("bad record $kind in $bin")
                }
            }
        }
        val wrong = ArrayList<String>()
        val wantFound = want.getValue("found").jsonArray.map { it.jsonObject }
        fun ids(d: JsonObject) = listOf("tip_ns", "first_ns", "last_ns", "spots").map { d.getValue(it).jsonPrimitive.content.toLong() }
        val got = found.map { (t, d) -> listOf(t, d.firstNs, d.lastNs, d.spots.toLong()) }
        if (got != wantFound.map(::ids)) wrong.add("decisions $got, Python ${wantFound.map(::ids)}")
        val worstMs = found.zip(wantFound).maxOfOrNull { (g, w) -> abs(g.second.releaseNs - w.getValue("release_ns").jsonPrimitive.content.toLong()) / 1e6 } ?: 0.0
        if (worstMs > 1.0) wrong.add("release $worstMs ms")
        var worstMm = 0.0
        val wantSpots = want.getValue("spots").jsonObject.entries.associate { (t, v) -> t.toLong() to v.jsonArray.map { s -> s.jsonArray.map { it.jsonPrimitive.double } } }
        for (t in spots.keys + wantSpots.keys) {
            val g = spots[t].orEmpty().sortedWith(compareBy({ it.yMm }, { it.xMm }))
            val w = wantSpots[t].orEmpty().sortedWith(compareBy({ it[0] }, { it[1] }))
            if (g.size != w.size) wrong.add("frame $t: ${g.size} spots, Python ${w.size}")
            else for ((a, b) in g.zip(w)) worstMm = maxOf(worstMm, abs(a.yMm - b[0]), abs(a.xMm - b[1]), abs(a.frameYMm - b[3]), abs(a.frameXMm - b[4]))
        }
        if (worstMm > 0.1) wrong.add("a spot is off by $worstMm mm")
        return Result("${answer.parentFile.name}/${answer.nameWithoutExtension}", found.size, frames, ns / 1e6, spots.values.sumOf { it.size }, worstMm, worstMs, wrong)
    }
}
