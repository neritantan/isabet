package org.isabet.core.tip

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.isabet.core.Box
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The Python references for the tip chain (android_ref/, ANDROID.md section 9):
 * steps 1 to 6 need no model and run as JVM tests; 7 and 8 run the models on
 * the phone. Each check returns its largest difference; the limits are
 * ANDROID.md's ([LIMITS]). The folder holds camera frames, so it lives only
 * under the data folder, never in the repo.
 */
class RefCases(val dir: File) {
    val json: JsonObject = Json.parseToJsonElement(dir.resolve("cases.json").readText()).jsonObject
    val spec: TipSpec = TipSpec.from(json)
    val cases: List<Case> = json.getValue("cases").jsonArray.map { Case(it.jsonObject) }

    inner class Case(val j: JsonObject) {
        val name: String = j.getValue("case").jsonPrimitive.content
        val folder: File get() = dir.resolve(name)
        val frameW: Int = j.getValue("frame_wh").jsonArray[0].jsonPrimitive.double.toInt()
        val frameH: Int = j.getValue("frame_wh").jsonArray[1].jsonPrimitive.double.toInt()
        val bottle: Box? = nums("bottle_frame_px")?.let { Box(it[0], it[1], it[2], it[3], it[4], "bottle") }
        val siseTop: DoubleArray = nums("sise_top_input_px")!!
        val tip: DoubleArray? = nums("tip_frame_px")
        val m2x3: DoubleArray? = (j["crop"] as? JsonObject)?.get("M_2x3")?.jsonArray?.map { it.jsonPrimitive.double }?.toDoubleArray()
        val areaN: Int? = (j["crop"] as? JsonObject)?.get("area_downscale_n")?.jsonPrimitive?.double?.toInt()

        /** sise's input size, from "letterbox.input_wh" (the 640 x 384 package); else 640 x 640. */
        val siseW: Int = siseWh()?.get(0) ?: TipSpec.SISE_SIZE
        val siseH: Int = siseWh()?.get(1) ?: TipSpec.SISE_SIZE

        private fun siseWh(): List<Int>? =
            ((j["letterbox"] as? JsonObject)?.get("input_wh") as? JsonArray)?.map { it.jsonPrimitive.double.toInt() }

        private fun nums(k: String): DoubleArray? =
            (j[k] as? JsonArray)?.map { it.jsonPrimitive.double }?.toDoubleArray()

        /** sise_raw_1x5x8400_f32le.bin, or 1x5x5040 for 640 x 384. */
        fun siseRaw(): FloatArray = readF32(folder.resolve("sise_raw_1x5x${siseCount()}_f32le.bin"))

        /** sise_input.png, or sise_input_384x640.png. */
        val siseInput: File
            get() = folder.resolve(if (siseW == TipSpec.SISE_SIZE && siseH == TipSpec.SISE_SIZE) "sise_input.png" else "sise_input_${siseW}x$siseH.png")

        /** YOLO candidates: one per cell of the stride 8, 16 and 32 grids. */
        fun siseCount(): Int = listOf(8, 16, 32).sumOf { (siseW / it) * (siseH / it) }
        fun ucRaw(): FloatArray? = folder.resolve("uc_raw_1x5x2100_f32le.bin").takeIf { it.exists() }?.let(::readF32)
    }

    companion object {
        /** ANDROID.md section 9: step -> limit (7 and 8 are proposals for the phone). */
        val LIMITS = mapOf(
            "1 geometry M_2x3" to 0.001, "1 geometry crop_point" to 0.01, "2 box_age_rule" to 0.0,
            "3 sise raw -> box px" to 0.05, "4 uc raw -> tip px" to 0.05,
            "5 letterbox pixel" to 1.0, "6 crop pixel" to 2.0,
            "7 sise score" to 0.01, "7 uc score" to 0.01, "7 tip px" to 0.5,
            "8 tip px" to 1.0, "8 score" to 0.05,
        )

        fun readF32(f: File): FloatArray {
            val b = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            return FloatArray(b.remaining()).also { b.get(it) }
        }
    }
}

/** One check's result: the largest difference, or a failure message (e.g. a missing or extra detection). */
data class Diff(val max: Double, val error: String? = null) {
    fun within(limit: Double) = error == null && max <= limit
    override fun toString() = error ?: "%.4f".format(max)

    companion object {
        fun of(vararg d: Double) = Diff(d.maxOrNull() ?: 0.0)
        fun worst(ds: List<Diff>) = ds.firstOrNull { it.error != null } ?: Diff(ds.maxOfOrNull { it.max } ?: 0.0)
    }
}

object RefCheck {
    /** Step 1: crop matrix and frame -> crop -> frame of the 20 geometry samples. Returns (M_2x3, crop_point). */
    fun geometry(r: RefCases): Pair<Diff, Diff> {
        var dm = 0.0
        var dp = 0.0
        for (s in r.json.getValue("geometry").jsonArray) {
            val o = s.jsonObject
            fun arr(k: String) = o.getValue(k).jsonArray.map { it.jsonPrimitive.double }
            val b = arr("bottle")
            val g = CropGeom.of(Box(b[0], b[1], b[2], b[3], 1.0, "bottle"), r.spec.cropMargin, r.spec.cropSize)
            arr("M_2x3").zip(g.m2x3.toList()).forEach { (a, c) -> dm = max(dm, abs(a - c)) }
            val fp = arr("frame_point")
            val (u, v) = g.toCrop(fp[0], fp[1])
            val cp = arr("crop_point")
            dp = max(dp, max(abs(u - cp[0]), abs(v - cp[1])))
            val (x, y) = g.toFrame(u, v)
            val back = arr("back_to_frame")
            dp = max(dp, max(abs(x - back[0]), abs(y - back[1])))
        }
        return Diff(dm) to Diff(dp)
    }

    /** Step 2: the 170 ms rule, replayed in order; the number of wrong answers. */
    fun boxAge(r: RefCases): Diff {
        val h = BoxHolder(r.spec.maxBoxAgeMs)
        var wrong = 0
        val box = Box(0.0, 0.0, 1.0, 1.0, 1.0, "bottle")
        for (s in r.json.getValue("box_age_rule").jsonArray) {
            val o = s.jsonObject
            val last = o["last_sise"]
            if (last != null && last !is JsonNull) {
                val l = last.jsonObject
                h.onSise(l.getValue("frame_ms").jsonPrimitive.long, if (l.getValue("bottle").jsonPrimitive.boolean) box else null)
            }
            val use = h.get(o.getValue("now_ms").jsonPrimitive.long) != null
            if (use != o.getValue("use_box").jsonPrimitive.boolean) wrong++
        }
        return Diff(wrong.toDouble(), if (wrong > 0) "$wrong wrong" else null)
    }

    /** Step 3: sise's raw output -> the bottle box (input and frame pixels). */
    fun siseDecode(r: RefCases, c: RefCases.Case): Diff {
        val raw = c.siseRaw()
        val top = Yolo.top(raw, raw.size / 5)
        val dTop = maxOf(abs(top.x1 - c.siseTop[0]), abs(top.y1 - c.siseTop[1]), abs(top.x2 - c.siseTop[2]), abs(top.y2 - c.siseTop[3]))
        val chain = TipChain(r.spec, null, null, c.siseW, c.siseH)
        val got = chain.bottleFromRaw(raw, chain.letterboxFor(c.frameW, c.frameH))
        val want = c.bottle
        return when {
            got == null && want == null -> Diff(dTop)
            got == null || want == null -> Diff(0.0, "bottle ${got != null}, reference ${want != null}")
            else -> Diff.of(dTop, boxDiff(got, want), abs(got.score - want.score))
        }
    }

    /** Step 4: uc's raw output -> the tip in frame pixels, with the reference bottle's crop. */
    fun ucDecode(r: RefCases, c: RefCases.Case): Diff? {
        val raw = c.ucRaw() ?: return null
        val g = CropGeom.of(c.bottle!!, r.spec.cropMargin, r.spec.cropSize)
        val got = TipChain(r.spec, null, null).tipFromRaw(raw, g)
        return tipDiff(got, c.tip)
    }

    /** Step 5: frame.png -> the 640 letterbox, against sise_input.png, in 0..255. */
    fun letterbox(r: RefCases, c: RefCases.Case, load: (File) -> RgbaImage): Diff {
        val frame = load(c.folder.resolve("frame.png"))
        val lb = Letterbox(frame.width, frame.height, c.siseW, c.siseH)
        val out = FloatArray(3 * lb.inW * lb.inH)
        lb.fill(frame, out, r.spec.pad)
        return Diff(pixelDiff(out, load(c.siseInput)))
    }

    /** Step 6: frame.png + the reference bottle -> the 320 crop, against crop.png, in 0..255. */
    fun crop(r: RefCases, c: RefCases.Case, load: (File) -> RgbaImage): Diff? {
        val bottle = c.bottle ?: return null
        val frame = load(c.folder.resolve("frame.png"))
        val g = CropGeom.of(bottle, r.spec.cropMargin, r.spec.cropSize)
        if (c.areaN != null && c.areaN != g.n) return Diff(0.0, "block average n=${g.n}, reference ${c.areaN}")
        val out = FloatArray(3 * g.size * g.size)
        Cropper(r.spec.pad).fill(frame, g, out)
        return Diff(pixelDiff(out, load(c.folder.resolve("crop.png"))))
    }

    /**
     * Step 7 (phone): the models on the reference inputs. Returns (sise top score
     * diff, uc top score diff, tip px diff with the reference crop) and the
     * largest raw-output differences for the log.
     */
    class ModelDiffs(val siseScore: Diff, val ucScore: Diff?, val tipPx: Diff?, val siseRawMax: Double, val ucRawMax: Double?)

    fun models(r: RefCases, c: RefCases.Case, chain: TipChain, load: (File) -> RgbaImage): ModelDiffs {
        val refS = c.siseRaw()
        require(chain.siseW == c.siseW && chain.siseH == c.siseH) { "sise ${chain.siseW}x${chain.siseH}, reference ${c.siseW}x${c.siseH}" }
        val gotS = chain.siseOnInput(load(c.siseInput))
        val ts = Yolo.top(gotS, gotS.size / 5)
        val rs = Yolo.top(refS, refS.size / 5)
        val siseScore = Diff(abs(ts.score - rs.score))
        val refU = c.ucRaw() ?: return ModelDiffs(siseScore, null, null, rawDiff(gotS, refS), null)
        val gotU = chain.ucOnInput(load(c.folder.resolve("crop.png")))
        val tu = Yolo.top(gotU, gotU.size / 5)
        val ru = Yolo.top(refU, refU.size / 5)
        val g = CropGeom.of(c.bottle!!, r.spec.cropMargin, r.spec.cropSize)
        return ModelDiffs(
            siseScore, Diff(abs(tu.score - ru.score)), tipDiff(chain.tipFromRaw(gotU, g), c.tip, scoreToo = false),
            rawDiff(gotS, refS), rawDiff(gotU, refU),
        )
    }

    /** Step 8 (phone): frame.png -> tip, the whole chain. Returns (tip px, score). */
    fun endToEnd(c: RefCases.Case, chain: TipChain, load: (File) -> RgbaImage): Pair<Diff, Diff> {
        val frame = load(c.folder.resolve("frame.png"))
        val bottle = chain.bottle(frame)
        val tip = bottle?.let { chain.tip(frame, it) }
        val want = c.tip
        if ((tip == null) != (want == null)) {
            val e = Diff(0.0, "tip ${tip != null}, reference ${want != null} (bottle ${bottle != null})")
            return e to e
        }
        if (tip == null) return Diff(0.0) to Diff(0.0)
        return Diff(hypot(tip.x - want!![0], tip.y - want[1])) to Diff(abs(tip.score - want[2]))
    }

    private fun tipDiff(got: Tip?, want: DoubleArray?, scoreToo: Boolean = true): Diff = when {
        got == null && want == null -> Diff(0.0)
        got == null || want == null -> Diff(0.0, "tip ${got != null}, reference ${want != null}")
        else -> {
            val d = max(abs(got.x - want[0]), abs(got.y - want[1]))
            if (scoreToo) Diff.of(d, abs(got.score - want[2])) else Diff(d)
        }
    }

    private fun boxDiff(a: Box, b: Box) =
        maxOf(abs(a.x1 - b.x1), abs(a.y1 - b.y1), abs(a.x2 - b.x2), abs(a.y2 - b.y2))

    private fun rawDiff(a: FloatArray, b: FloatArray): Double {
        require(a.size == b.size) { "raw outputs ${a.size} != ${b.size}" }
        var m = 0.0
        for (i in a.indices) m = max(m, abs(a[i] - b[i]).toDouble())
        return m
    }

    /** Largest |ours - png| over every pixel and channel, in 0..255. */
    private fun pixelDiff(nchw: FloatArray, png: RgbaImage): Double {
        val plane = png.width * png.height
        require(nchw.size == 3 * plane) { "size ${nchw.size} != 3 x ${png.width}x${png.height}" }
        var m = 0
        for (y in 0 until png.height) for (x in 0 until png.width) for (c in 0 until 3) {
            val ours = (nchw[c * plane + y * png.width + x] * 255f).roundToInt()
            m = max(m, abs(ours - png.at(x, y, c)))
        }
        return m.toDouble()
    }
}
