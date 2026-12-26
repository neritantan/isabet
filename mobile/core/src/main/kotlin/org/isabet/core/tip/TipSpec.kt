package org.isabet.core.tip

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.nio.ByteBuffer

/**
 * The frozen settings of the real-bottle tip models (sise_real640 and
 * uc_box25_nomos): the "thresholds" object of FROZEN.json, which ships next to
 * the models (never hard-coded here). Models, crop and thresholds are frozen
 * until the final test set has been evaluated; nothing here may tune them.
 */
data class TipSpec(
    val siseScoreMin: Double,
    val ucScoreMin: Double,
    /** Crop side = max(w, h, 16) * (1 + 2 * margin). */
    val cropMargin: Double,
    /** uc input side, px. */
    val cropSize: Int,
    /** Grey value for everything outside the frame (letterbox and crop). */
    val pad: Int,
    /** A bottle box is used for at most this long after its frame (inclusive), ms. */
    val maxBoxAgeMs: Long,
    /** How often sise runs, Hz. */
    val siseHz: Double,
) {
    companion object {
        /** sise input side, px (the model's input is checked against it when loaded). */
        const val SISE_SIZE = 640

        /** From FROZEN.json (or android_ref/cases.json): its "thresholds" object. */
        fun from(frozen: JsonObject): TipSpec {
            val t = frozen.getValue("thresholds").jsonObject
            fun p(k: String) = t.getValue(k).jsonPrimitive
            require(t["box_between_runs"]?.jsonPrimitive?.content == "hold last box") { "unknown box_between_runs" }
            return TipSpec(
                siseScoreMin = p("sise_score_min").double,
                ucScoreMin = p("uc_score_min").double,
                cropMargin = p("crop_margin").double,
                cropSize = p("crop_size").int,
                pad = p("pad").int,
                maxBoxAgeMs = p("max_box_age_ms").long,
                siseHz = p("sise_hz").double,
            )
        }

        fun parse(text: String): TipSpec = from(Json.parseToJsonElement(text).jsonObject)
    }
}

/**
 * An upright, not mirrored RGB image: packed RGBA bytes, rows of width * 4
 * (the camera frame's layout; alpha is ignored).
 */
class RgbaImage(val buf: ByteBuffer, val width: Int, val height: Int) {
    init {
        require(buf.capacity() >= width * height * 4) { "buffer too small for ${width}x$height" }
    }

    /** Channel c (0 R, 1 G, 2 B) at (x, y), 0..255. */
    fun at(x: Int, y: Int, c: Int): Int = buf.get((y * width + x) * 4 + c).toInt() and 0xFF

    companion object {
        /** From ARGB ints (java.awt / android getPixels order). */
        fun fromArgb(argb: IntArray, width: Int, height: Int): RgbaImage {
            val b = ByteBuffer.allocate(width * height * 4)
            for (v in argb) {
                b.put((v ushr 16).toByte()).put((v ushr 8).toByte()).put(v.toByte()).put((v ushr 24).toByte())
            }
            return RgbaImage(b, width, height)
        }
    }
}
