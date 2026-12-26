package org.isabet.core.tip

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.io.File
import java.security.MessageDigest
import javax.imageio.ImageIO

/**
 * ANDROID.md section 9, steps 1 to 6, against the Python references in
 * $ISABET_DATA/models/real_v2/android_ref (camera frames: never in the repo,
 * so these tests are skipped where that folder is missing, e.g. CI).
 * Each test prints its largest difference per case.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class TipRefSteps(private val refDir: String) {
    private val data = File(System.getProperty("isabet.data") ?: "/srv/isabet-data").resolve("models")
    private val root = data.resolve("real_v2")
    private lateinit var r: RefCases

    @BeforeAll
    fun load() {
        assumeTrue(data.resolve("$refDir/cases.json").isFile, "no reference data at $data/$refDir (skipped)")
        r = RefCases(data.resolve(refDir))
    }

    private fun png(f: File): RgbaImage {
        val img = ImageIO.read(f)
        val argb = img.getRGB(0, 0, img.width, img.height, null, 0, img.width)
        return RgbaImage.fromArgb(argb, img.width, img.height)
    }

    private fun report(step: String, per: Map<String, Diff?>): Diff {
        val ds = per.values.filterNotNull()
        val worst = Diff.worst(ds)
        println("[$step] worst $worst (limit ${RefCases.LIMITS[step]}): " + per.entries.joinToString { "${it.key}=${it.value ?: "-"}" })
        return worst
    }

    @Test
    fun `the thresholds are FROZEN json's and the models are the frozen files`() {
        val frozen = root.resolve("FROZEN.json")
        assumeTrue(frozen.isFile)
        assertEquals(TipSpec.parse(frozen.readText()), r.spec)
        val sums = kotlinx.serialization.json.Json.parseToJsonElement(frozen.readText())
            .let { it as kotlinx.serialization.json.JsonObject }.getValue("sha256") as kotlinx.serialization.json.JsonObject
        for (f in listOf("sise/sise_real640/mindspore/sise_real640_640_raw.ms", "uc/mindspore/uc_box25_nomos_320_raw.ms")) {
            val d = MessageDigest.getInstance("SHA-256").digest(root.resolve(f).readBytes()).joinToString("") { "%02x".format(it) }
            assertEquals((sums.getValue(f) as kotlinx.serialization.json.JsonPrimitive).content, d, f)
        }
    }

    @Test
    fun `1 crop geometry`() {
        val (m, p) = RefCheck.geometry(r)
        println("[1 geometry] M_2x3 $m (limit 0.001), crop_point/back $p (limit 0.01)")
        assertTrue(m.within(RefCases.LIMITS.getValue("1 geometry M_2x3")), "M_2x3 $m")
        assertTrue(p.within(RefCases.LIMITS.getValue("1 geometry crop_point")), "crop_point $p")
    }

    @Test
    fun `2 box age rule`() {
        val d = RefCheck.boxAge(r)
        println("[2 box_age_rule] $d")
        assertTrue(d.within(0.0), d.toString())
    }

    @Test
    fun `3 sise raw output to the bottle box`() {
        val step = "3 sise raw -> box px"
        val w = report(step, r.cases.associate { it.name to RefCheck.siseDecode(r, it) })
        assertTrue(w.within(RefCases.LIMITS.getValue(step)), w.toString())
    }

    @Test
    fun `4 uc raw output to the tip`() {
        val step = "4 uc raw -> tip px"
        val w = report(step, r.cases.associate { it.name to RefCheck.ucDecode(r, it) })
        assertTrue(w.within(RefCases.LIMITS.getValue(step)), w.toString())
    }

    @Test
    fun `5 frame to the sise letterbox`() {
        val step = "5 letterbox pixel"
        val w = report(step, r.cases.associate { it.name to RefCheck.letterbox(r, it, ::png) })
        assertTrue(w.within(RefCases.LIMITS.getValue(step)), w.toString())
    }

    @Test
    fun `6 frame and bottle to the uc crop`() {
        val step = "6 crop pixel"
        val w = report(step, r.cases.associate { it.name to RefCheck.crop(r, it, ::png) })
        assertTrue(w.within(RefCases.LIMITS.getValue(step)), w.toString())
    }

    @Test
    fun `NMS keeps the same top box as the plain best score`() {
        for (c in r.cases) {
            for (raw in listOfNotNull(c.siseRaw(), c.ucRaw())) {
                val n = raw.size / 5
                val top = Yolo.top(raw, n)
                val kept = Yolo.nms(Yolo.candidates(raw, n, r.spec.siseScoreMin), 0.7)
                assertEquals(Yolo.detect(raw, n, r.spec.siseScoreMin), kept.firstOrNull(), c.name)
                if (kept.isNotEmpty()) assertEquals(top, kept.first(), c.name)
            }
        }
    }
}

/** The frozen 640 x 640 sise. */
class TipRefTest : TipRefSteps("real_v2/android_ref")

/** The same steps for the 640 x 384 sise (an experiment next to the frozen one; its own references). */
class TipRef384Test : TipRefSteps("sise_640x384/android_ref_720x1280")
