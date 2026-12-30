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
    val bottle = scene["paint"]?.jsonArray?.map { it.jsonPrimitive.long }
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
        (bottle?.let { bottle(x, y, it) } ?: v.coerceIn(0, 255)).toByte()
    }
}

/** The bottle's grey at (x, y), as `paint_bottle` in tools/make_track_fixture.py; null beside it. */
private fun bottle(x: Int, y: Int, paint: List<Long>): Int? {
    val (cx, cy, mm) = paint
    val up = (cy - y * 16) * 16
    val side = (x * 16 - cx) * 16
    val body = up > 6 * mm && up < 40 * mm && kotlin.math.abs(side) * 10 < minOf(60 * mm, 24 * mm + 4 * (up - 6 * mm))
    if (!body) return null
    val ring = up * 2 > 24 * mm && up * 2 < 27 * mm
    return (150 - Math.floorDiv(side * 6, mm) - if (ring) 70 else 0).coerceIn(0, 255).toInt()
}
