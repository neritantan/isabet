package org.isabet.app

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.widget.TextView
import org.isabet.app.camera.MsModel
import org.isabet.app.camera.TipPipeline
import org.isabet.core.tip.Diff
import org.isabet.core.tip.RefCases
import org.isabet.core.tip.RefCheck
import org.isabet.core.tip.RgbaImage
import org.isabet.core.tip.TipChain
import org.isabet.core.tip.TipSpec
import java.io.File
import java.nio.ByteBuffer
import kotlin.concurrent.thread

/**
 * Debug only, no camera: the tip models against the Python references on the
 * phone (ANDROID.md section 9, all steps 1 to 8), then each model's speed
 * back to back. The reference folder (camera frames, so never in the repo) is
 * pushed to the app's files folder first:
 *
 *   adb push $ISABET_DATA/models/real_v2/android_ref /data/local/tmp/
 *   adb shell chmod -R a+rX /data/local/tmp/android_ref
 *   adb shell run-as org.isabet.app cp -r /data/local/tmp/android_ref files/
 *   adb shell rm -rf /data/local/tmp/android_ref
 *   adb shell am start -n org.isabet.app/.TipRefActivity [--ei threads 2] [--es ms_bind none] [--ei runs 50]
 *
 * The 640 x 384 sise: `--es sise 384`, with its own references
 * ($ISABET_DATA/models/sise_640x384/android_ref_720x1280) copied the same way
 * to files/android_ref_384.
 *
 * Results: logcat tag IsabetTipRef and files/tipref.txt.
 */
class TipRefActivity : Activity() {
    private lateinit var text: TextView
    private val out = StringBuilder()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        text = TextView(this).apply { typeface = android.graphics.Typeface.MONOSPACE; textSize = 11f }
        setContentView(android.widget.ScrollView(this).apply { addView(text) })
        val threads = intent.getIntExtra("threads", 2)
        val bind = intent.getStringExtra("ms_bind")?.let { MsModel.Bind.valueOf(it.uppercase()) } ?: MsModel.Bind.NONE
        val runs = intent.getIntExtra("runs", 50)
        val fp16 = intent.getBooleanExtra("fp16", TipPipeline.Options().siseFp16) // the app default
        fun dev(k: String) = intent.getStringExtra(k)?.let { MsModel.Device.valueOf(it.uppercase()) } ?: MsModel.Device.CPU
        val opt = Opt(
            intent.getBooleanExtra("sise_fp16", fp16), intent.getBooleanExtra("uc_fp16", fp16),
            dev("sise_dev"), dev("uc_dev"), intent.getStringExtra("sise") == "384",
        )
        thread(name = "tipref") {
            try {
                run(threads, bind, runs, opt)
            } catch (e: Throwable) {
                say("FAILED: $e")
                Log.e(TAG, "failed", e)
            }
            File(getExternalFilesDir(null), "tipref.txt").writeText(out.toString())
            say("done")
        }
    }

    private fun say(s: String) {
        Log.i(TAG, s)
        synchronized(out) { out.appendLine(s) }
        runOnUiThread { text.text = out.toString() }
    }

    private fun png(f: File): RgbaImage {
        val o = BitmapFactory.Options().apply {
            inScaled = false
            inPremultiplied = false
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val b = BitmapFactory.decodeFile(f.path, o) ?: error("cannot read $f")
        val buf = ByteBuffer.allocate(b.width * b.height * 4)
        b.copyPixelsToBuffer(buf) // ARGB_8888 is R, G, B, A bytes in memory
        return RgbaImage(buf, b.width, b.height).also { b.recycle() }
    }

    private fun run(threads: Int, bind: MsModel.Bind, runs: Int, o: Opt) {
        // The app's external files folder, or its internal one: a folder adb pushed
        // there belongs to the shell user and the app may not read it, so the usual
        // way is /data/local/tmp + run-as cp into files/ (see the class comment).
        val name = if (o.sise384) "android_ref_384" else "android_ref"
        val dir = listOf(File(getExternalFilesDir(null), name), File(filesDir, name))
            .firstOrNull { it.resolve("cases.json").canRead() }
            ?: error("copy the references to ${File(filesDir, name)} first")
        val r = RefCases(dir)
        val frozen = TipPipeline.frozen(this) ?: error("app built without the tip models")
        val spec = TipSpec.from(frozen)
        say("threads=$threads bind=$bind $o runs=$runs spec=$spec")
        say("spec equals cases.json thresholds: ${spec == r.spec}")
        val sums = frozen.getValue("sha256") as kotlinx.serialization.json.JsonObject
        fun sum(k: String) = (sums.getValue(k) as kotlinx.serialization.json.JsonPrimitive).content
        val t0 = SystemClock.elapsedRealtime()
        val sise = TipPipeline.loadSise(this, o.sise384, frozen, threads, bind, o.siseFp16, o.siseDev)
        val t1 = SystemClock.elapsedRealtime()
        val uc = MsModel.fromAsset(this, TipPipeline.UC_ASSET, sum(TipPipeline.UC_FILE), spec.cropSize, threads, bind, o.ucFp16, o.ucDev)
        val t2 = SystemClock.elapsedRealtime()
        say("models loaded: sise ${t1 - t0} ms, uc ${t2 - t1} ms (incl. sha256)")
        val chain = TipChain(spec, sise, uc, siseW = sise.inputShape[3], siseH = sise.inputShape[2])
        say("sise input ${sise.inputShape.contentToString()}")

        val (gm, gp) = RefCheck.geometry(r)
        line("1 geometry M_2x3", gm)
        line("1 geometry crop_point", gp)
        line("2 box_age_rule", RefCheck.boxAge(r))
        line("3 sise raw -> box px", Diff.worst(r.cases.map { RefCheck.siseDecode(r, it) }))
        line("4 uc raw -> tip px", Diff.worst(r.cases.mapNotNull { RefCheck.ucDecode(r, it) }))
        line("5 letterbox pixel", Diff.worst(r.cases.map { RefCheck.letterbox(r, it, ::png) }))
        line("6 crop pixel", Diff.worst(r.cases.mapNotNull { RefCheck.crop(r, it, ::png) }))
        val s7 = ArrayList<Diff>()
        val u7 = ArrayList<Diff>()
        val p7 = ArrayList<Diff>()
        val p8 = ArrayList<Diff>()
        val c8 = ArrayList<Diff>()
        for (c in r.cases) {
            val m = RefCheck.models(r, c, chain, ::png)
            val (tp, sc) = RefCheck.endToEnd(c, chain, ::png)
            say("  ${c.name}: 7 sise_score=${m.siseScore} uc_score=${m.ucScore ?: "-"} tip_px=${m.tipPx ?: "-"} " +
                "raw_max sise=%.4f uc=%s; 8 tip_px=$tp score=$sc".format(m.siseRawMax, m.ucRawMax?.let { "%.4f".format(it) } ?: "-"))
            s7.add(m.siseScore); m.ucScore?.let(u7::add); m.tipPx?.let(p7::add); p8.add(tp); c8.add(sc)
        }
        line("7 sise score", Diff.worst(s7))
        line("7 uc score", Diff.worst(u7))
        line("7 tip px", Diff.worst(p7))
        line("8 tip px", Diff.worst(p8))
        line("8 score", Diff.worst(c8))

        // Speed, back to back (no camera, no MediaPipe): prep + model per call.
        val case = r.cases.first { it.name == "tip_up" }
        val frame = png(case.folder.resolve("frame.png"))
        val bottle = case.bottle!!
        repeat(5) { chain.bottle(frame); chain.tip(frame, bottle) }
        fun timeIt(name: String, f: () -> Unit) {
            val run = DoubleArray(runs)
            val prep = DoubleArray(runs)
            for (i in 0 until runs) {
                f()
                run[i] = chain.runMs
                prep[i] = chain.prepMs
            }
            run.sort(); prep.sort()
            say("speed $name: model median %.1f ms p90 %.1f min %.1f; prep median %.1f ms".format(
                run[runs / 2], run[(runs * 9) / 10], run[0], prep[runs / 2]))
        }
        timeIt("sise") { chain.bottle(frame) }
        timeIt("uc") { chain.tip(frame, bottle) }
        sise.close()
        uc.close()
    }

    private fun line(step: String, d: Diff) {
        val limit = RefCases.LIMITS.getValue(step)
        say("%-24s %-10s limit %-6s %s".format(step, d.toString(), limit, if (d.within(limit)) "PASS" else "FAIL"))
    }

    companion object {
        const val TAG = "IsabetTipRef"
    }
}

/** Per-model precision and device for a TipRefActivity run. */
private data class Opt(val siseFp16: Boolean, val ucFp16: Boolean, val siseDev: MsModel.Device, val ucDev: MsModel.Device, val sise384: Boolean)
