package org.isabet.core.drop

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.util.zip.CRC32

// The drawings of the fixtures, for their tests.

/** The array as numbers. */
internal fun JsonElement.numbers() = jsonArray.map { it.jsonPrimitive.double }

internal fun crc(b: ByteArray) = CRC32().apply { update(b) }.value

private fun tri(v: Int, p: Int) = kotlin.math.abs(Math.floorMod(v, 2 * p) - p)

/** The same picture as `draw` in tools/make_drop_fixture.py: whole numbers only, so the same bytes. */
internal fun draw(w: Int, h: Int, x0: Int, y0: Int, scene: JsonObject): ByteArray {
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
