package org.isabet.core.drop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.isabet.core.Box
import org.isabet.core.Point
import org.isabet.core.tip.RgbaImage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Named
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.nio.ByteBuffer
import java.util.zip.CRC32

/**
 * The drop finder against the Python reference on drop_fixture.json: drawn
 * strips written by tools/make_drop_fixture.py. Same decisions on the same
 * frames; spots within 0.1 mm, release within 1 ms, flow within 0.01 px.
 */
class DropFixtureTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    fun `same as Python`(c: JsonObject) = replay(c, ::KotlinBackground)

    /** What a [Background] promises is enough: nothing outside the area is used, and one is made for all frames. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    fun `same with rubbish outside the area`(c: JsonObject) {
        var made = 0
        replay(c) {
            made++
            object : Background {
                private val real = KotlinBackground()
                private lateinit var area: Area
                override var times: DropTimes? by real::times

                private fun spoil(out: Grey) {
                    for (i in 0 until area.w * area.h) if (i % area.w !in area.x0 until area.x1 || i / area.w !in area.y0 until area.y1) out.v[i] = i * 7919 and 0xFF
                }

                override fun frame(strip: GreyStrip, x: Int, y: Int, area: Area, out: Grey) {
                    this.area = area
                    real.frame(strip, x, y, area, out)
                    spoil(out)
                }

                override fun neighbour(strip: GreyStrip, x: Int, y: Int, dx: Int, dy: Int, out: Grey) {
                    real.neighbour(strip, x, y, dx, dy, out)
                    spoil(out)
                }
            }
        }
        assertTrue(made <= 1, "made $made times")
    }

    private fun replay(c: JsonObject, background: () -> Background) {
        val finder = DropFinder(FinderParams(minFps = c.getValue("min_fps").jsonPrimitive.double), background)
        val spots = HashMap<Long, List<Spot>>()
        for (call in c.getValue("calls").jsonArray.map { it.jsonObject }) {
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
                spots += finder.spotsByFrame()
                val want = call.getValue("found").takeIf { it !is JsonNull }?.jsonObject
                fun id(k: String) = want?.getValue(k)?.jsonPrimitive?.long
                assertEquals(listOf(id("first_ns"), id("last_ns"), id("spots")), listOf(got?.firstNs, got?.lastNs, got?.spots?.toLong()), "decision at $t")
                if (want != null) {
                    assertEquals(id("release_ns")!! / 1e6, got!!.releaseNs / 1e6, 1.0, "release")
                    assertEquals(want.getValue("fit_mm").jsonPrimitive.double, got.fitMm, 0.1, "fit")
                }
            }
        }
        val want = c.getValue("spots").jsonObject
        assertEquals(want.keys, spots.keys.map { it.toString() }.toSet(), "frames with spots")
        for ((t, w) in want) {
            val g = spots.getValue(t.toLong())
            assertEquals(w.jsonArray.size, g.size, "spots at $t")
            for ((a, b) in g.sortedBy { it.yMm }.zip(w.jsonArray.map { it.numbers() }.sortedBy { it[0] })) {
                assertEquals(b[0], a.yMm, 0.1, "spot y at $t")
                assertEquals(b[1], a.xMm, 0.1, "spot x at $t")
                assertEquals(b[2], a.contrast, 1.0, "spot contrast at $t")
            }
        }
    }

    @Test
    fun `same optical flow as OpenCV`() {
        val f = fixture.getValue("flow").jsonObject
        val (w, h) = f.getValue("size").numbers().map { it.toInt() }
        val (a, b) = f.getValue("scenes").jsonArray.map { s ->
            Grey(w, h).also { Images.smooth(draw(w, h, 0, 0, s.jsonObject), 0, w, it) }
        }
        val u = Plane(w, h)
        val v = Plane(w, h)
        Flow().apply { from(a); to(b, u, v) }
        for ((name, full) in listOf("u" to u, "v" to v)) {
            val coarse = Plane(w / 8, h / 8)
            val steady = Plane(w / 8, h / 8)
            Images.shrink(full, coarse)
            Images.median5(coarse, steady)
            f.getValue(name).numbers().forEachIndexed { i, want -> assertEquals(want, steady.v[i].toDouble(), 0.01, "$name[$i]") }
        }
    }

    @Test
    fun `same strips cut from a colour frame`() {
        val c = fixture.getValue("cut").jsonObject
        val (w, h) = c.getValue("size").numbers().map { it.toInt() }
        val rgb = c.getValue("scenes").jsonArray.map { draw(w, h, 0, 0, it.jsonObject) }
        val buf = ByteBuffer.allocate(w * h * 4)
        for (i in 0 until w * h) buf.put(rgb[0][i]).put(rgb[1][i]).put(rgb[2][i]).put(-1)
        for (s in c.getValue("strips").jsonArray.map { it.jsonObject }) {
            val (x, y) = s.getValue("tip").numbers()
            val got = GreyStrip.cut(RgbaImage(buf, w, h), Point(x, y), 5)
            assertEquals(listOf(s.getValue("x0"), s.getValue("y0")).map { it.jsonPrimitive.int }, listOf(got.x0, got.y0))
            assertEquals(s.getValue("crc").jsonPrimitive.long, crc(got.grey), "strip round ($x, $y)")
        }
    }

    companion object {
        private val fixture: JsonObject by lazy {
            val text = DropFixtureTest::class.java.getResource("/drop_fixture.json")!!.readText()
            Json.parseToJsonElement(text).jsonObject
        }

        @JvmStatic
        fun cases(): List<Named<JsonObject>> = fixture.getValue("cases").jsonArray.map { it.jsonObject }
            .map { Named.of(it.getValue("name").jsonPrimitive.content, it) }

        private fun JsonElement.numbers() = jsonArray.map { it.jsonPrimitive.double }

        private fun crc(b: ByteArray) = CRC32().apply { update(b) }.value

        private fun tri(v: Int, p: Int) = kotlin.math.abs(Math.floorMod(v, 2 * p) - p)

        /** The same picture as `draw` in tools/make_drop_fixture.py. */
        private fun draw(w: Int, h: Int, x0: Int, y0: Int, scene: JsonObject): ByteArray {
            val (sx, sy) = scene.getValue("shift").jsonArray.map { it.jsonPrimitive.int }
            val lean = scene.getValue("lean").jsonPrimitive.int
            val shapes = scene.getValue("shapes").jsonArray.map { s -> s.jsonArray.map { it.jsonPrimitive.long } }
            return ByteArray(w * h) { i ->
                val x = x0 + i % w
                val y = y0 + i / w
                val a = x + sx + (y * lean shr 8)
                val b = y + sy
                var v = 90 + tri((a * 5 + b * 3) shr 2, 40) + tri((a * 2 - b * 7) shr 3, 24)
                v += (((a shr 1) * 7919 + (b shr 1) * 104729) shr 3) and 3
                for ((cx, cy, rx, ry, level) in shapes) {
                    val dx = (x * 16 - cx) * ry
                    val dy = (y * 16 - cy) * rx
                    if (dx * dx + dy * dy <= rx * ry * rx * ry) v += level.toInt()
                }
                v.coerceIn(0, 255).toByte()
            }
        }
    }
}
