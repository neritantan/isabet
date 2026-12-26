package org.isabet.app.camera

import android.content.Context
import android.os.PerformanceHintManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.isabet.core.Box
import org.isabet.core.tip.BoxHolder
import org.isabet.core.tip.BoxState
import org.isabet.core.tip.RateGate
import org.isabet.core.tip.RgbaImage
import org.isabet.core.tip.SiseInput
import org.isabet.core.tip.Tip
import org.isabet.core.tip.TipChain
import org.isabet.core.tip.TipSpec

/** One sise run: the bottle box (frame pixels) found in the frame at [tNs], or null. */
class SiseRun(val tNs: Long, val bottle: Box?, val prepMs: Double, val runMs: Double, val startNs: Long, val doneNs: Long)

/**
 * One uc step for the frame at [tNs]: the bottle box it used ([boxFrameNs] its
 * frame) and the tip, both frame pixels; no box (none, or older than the
 * limit) means no uc run and no tip.
 */
class TipRun(
    val tNs: Long,
    val bottle: Box?,
    val boxFrameNs: Long?,
    val tip: Tip?,
    val prepMs: Double,
    val runMs: Double,
    val startNs: Long,
    val doneNs: Long,
)

interface TipListener {
    fun onSise(r: SiseRun) {}
    fun onTip(r: TipRun)
    /** Where the box stood when a camera frame came in (camera thread, every frame). */
    fun onBoxState(s: BoxState) {}
}

/**
 * The real-bottle tip on the phone (ANDROID.md section 1): sise on its own
 * thread at about the frozen sise rate, chosen by frame timestamps; uc on its
 * own thread on every frame it can keep up with (one-frame mailbox), with the
 * last bottle box if that box's frame is at most the frozen age older
 * ([BoxHolder]). Everything uses capture timestamps, never arrival times.
 */
class TipPipeline(
    private val context: Context,
    /** FROZEN.json as shipped with the models (thresholds and sha256). */
    private val frozen: JsonObject,
    private val listener: TipListener,
    private val opts: Options = Options(),
) {
    data class Options(
        /**
         * The 640 x 384 sise (same weights, grey bands cut; portrait 9:16 frames
         * only) instead of the frozen 640 x 640 one. Default since 2026-12-26
         * (after the final test): on the phone, with the camera, sise 68-75 vs
         * 100-112 ms, box age 117 vs 150-167 ms, no missed bottle or wrong place
         * in either, and no worse with the bottle close and tilted
         * (docs/notes/android-real-tip.md). `--es sise 640`: the frozen one.
         */
        val sise384: Boolean = true,
        /** 4: sise alone 116 -> 64 ms, under full load ~165 -> ~137 ms (phone, 2026-12-26). */
        val siseThreads: Int = 4,
        val ucThreads: Int = 2,
        val bind: MsModel.Bind = MsModel.Bind.NONE,
        val hint: Boolean = true,
        /**
         * FP16 per model (default since 2026-12-26, after the final test): steps
         * 1-8 pass (worst: step 8 tip 0.84 px of 1.0), sise ~135 -> ~100 ms under
         * load. `--ez sise_fp16 false` for FP32.
         */
        val siseFp16: Boolean = true,
        val ucFp16: Boolean = true,
        /** Where each model runs: experiments, CPU unless asked for (`--es sise_dev gpu`). */
        val siseDevice: MsModel.Device = MsModel.Device.CPU,
        val ucDevice: MsModel.Device = MsModel.Device.CPU,
        /**
         * The box age limit, an app setting ([APP_MAX_BOX_AGE_MS]; FROZEN.json's
         * max_box_age_ms is left as it is). `--ei box_age_ms N` for others.
         */
        val maxBoxAgeMs: Long = APP_MAX_BOX_AGE_MS,
        /**
         * CPU cores per model (MindSpore setThreadAffinity), e.g. sise on the
         * fast cores 4-7 and uc on 0-3 (`--es sise_cores 4,5,6,7`); null: none.
         */
        val siseCores: List<Int>? = null,
        val ucCores: List<Int>? = null,
        /** ADPF target per run, ns. */
        val siseTargetNs: Long = 60_000_000,
        val ucTargetNs: Long = 12_000_000,
    )

    val spec: TipSpec = TipSpec.from(frozen)
    /** The box age limit in use (the app setting, not FROZEN's). */
    val maxBoxAgeMs: Long = opts.maxBoxAgeMs
    private val holder = BoxHolder(maxBoxAgeMs)
    private val gate = RateGate(spec.siseHz)
    private lateinit var siseChain: TipChain
    private lateinit var ucChain: TipChain
    private var siseModel: MsModel? = null
    private var ucModel: MsModel? = null

    /** The frame sise is running on (ms), or null. */
    @Volatile private var siseRunningMs: Long? = null

    private val siseWorker = FrameWorker("tip-sise", Process.THREAD_PRIORITY_DISPLAY, mailbox = false, ::runSise)
    private val ucWorker = FrameWorker("tip-uc", Process.THREAD_PRIORITY_DISPLAY, mailbox = true, ::runUc)

    val siseSkipped get() = siseWorker.skipped.get()
    val ucSkipped get() = ucWorker.skipped.get()

    init {
        val sums = frozen.getValue("sha256").jsonObject
        fun sum(k: String) = sums.getValue(k).jsonPrimitive.content
        val hints = if (opts.hint) context.getSystemService(PerformanceHintManager::class.java) else null
        siseWorker.init(hints, opts.siseTargetNs) {
            val m = loadSise(context, opts.sise384, frozen, opts.siseThreads, opts.bind, opts.siseFp16, opts.siseDevice, opts.siseCores)
            siseModel = m
            // the input size from the model: 640 x 640, or a non-square sise (e.g. 384 x 640)
            siseChain = TipChain(spec, m, null, siseW = m.inputShape[3], siseH = m.inputShape[2])
        }
        ucWorker.init(hints, opts.ucTargetNs) {
            val m = MsModel.fromAsset(context, UC_ASSET, sum(UC_FILE), spec.cropSize, opts.ucThreads, opts.bind, opts.ucFp16, opts.ucDevice, opts.ucCores)
            ucModel = m
            ucChain = TipChain(spec, null, m)
        }
    }

    /** From the camera source's thread, frames in time order; takes over the caller's reference. */
    fun submit(f: CameraFrame) {
        try {
            val nowMs = f.tNs / 1_000_000
            val newest = holder.newest()
            listener.onBoxState(BoxState.of(nowMs, newest?.first, newest?.second ?: false, maxBoxAgeMs, siseRunningMs))
            if (gate.due(f.tNs) && siseWorker.free) {
                siseRunningMs = nowMs
                if (siseWorker.offer(f)) gate.take(f.tNs) else siseRunningMs = null
            }
            ucWorker.offer(f)
        } finally {
            f.release()
        }
    }

    private fun runSise(f: CameraFrame) {
        if (!SiseInput.fits(siseChain.siseW, siseChain.siseH, f.width, f.height)) useFrozenSise(f)
        val s = SystemClock.elapsedRealtimeNanos()
        val bottle = siseChain.bottle(RgbaImage(f.buffer, f.width, f.height))
        holder.onSise(f.tNs / 1_000_000, bottle)
        siseRunningMs = null
        listener.onSise(SiseRun(f.tNs, bottle, siseChain.prepMs, siseChain.runMs, s, SystemClock.elapsedRealtimeNanos()))
    }

    /**
     * On the sise thread, once: the frame is not portrait 9:16, so the
     * 640 x 384 sise is swapped for the frozen 640 x 640 one ([SiseInput]).
     */
    private fun useFrozenSise(f: CameraFrame) {
        Log.w("IsabetTip", "${f.width}x${f.height} frame is not portrait 9:16: sise 640x384 -> 640x640 (frozen)")
        val m = loadSise(context, false, frozen, opts.siseThreads, opts.bind, opts.siseFp16, opts.siseDevice, opts.siseCores)
        siseModel?.close()
        siseModel = m
        siseChain = TipChain(spec, m, null, siseW = m.inputShape[3], siseH = m.inputShape[2])
    }

    private fun runUc(f: CameraFrame) {
        val s = SystemClock.elapsedRealtimeNanos()
        val held = holder.getWithFrame(f.tNs / 1_000_000)
        if (held == null) {
            listener.onTip(TipRun(f.tNs, null, null, null, 0.0, 0.0, s, SystemClock.elapsedRealtimeNanos()))
            return
        }
        val (bottle, boxMs) = held
        val tip = ucChain.tip(RgbaImage(f.buffer, f.width, f.height), bottle)
        listener.onTip(TipRun(f.tNs, bottle, boxMs * 1_000_000, tip, ucChain.prepMs, ucChain.runMs, s, SystemClock.elapsedRealtimeNanos()))
    }

    fun close() {
        siseWorker.close { siseModel?.close() }
        ucWorker.close { ucModel?.close() }
    }

    companion object {
        /** Assets staged by the app build's stageTipModels task (checked against FROZEN.json there and here). */
        const val DIR = "tip"

        /**
         * The app's box age limit, ms (since 2026-12-26, after the final test;
         * FROZEN's max_box_age_ms is 170). With sise at ~100 ms under load, 170
         * left uc a ~30 ms window per sise result and no tip got through.
         */
        const val APP_MAX_BOX_AGE_MS = 300L
        const val SISE_ASSET = "$DIR/sise.ms"
        /** The 640 x 384 sise and its sha256 (from its package's SHA256SUMS; not in FROZEN.json). */
        const val SISE_384_ASSET = "$DIR/sise_384.ms"
        const val SISE_384_SHA_ASSET = "$DIR/sise_384.sha256"
        const val UC_ASSET = "$DIR/uc.ms"
        const val FROZEN_ASSET = "$DIR/FROZEN.json"
        /** Their names in FROZEN.json's sha256 list (ANDROID.md section 2: raw.ms, never nmsfree.ms). */
        const val SISE_FILE = "sise/sise_real640/mindspore/sise_real640_640_raw.ms"
        const val UC_FILE = "uc/mindspore/uc_box25_nomos_320_raw.ms"

        /** The 640 x 384 sise's sha256, or null when the app was built without it. */
        fun sise384Sha(context: Context): String? = try {
            context.assets.open(SISE_384_SHA_ASSET).use { it.readBytes().decodeToString().trim() }
        } catch (_: java.io.IOException) {
            null
        }

        /**
         * sise: the frozen 640 x 640 one ([SISE_FILE] in FROZEN.json), or with
         * [use384] the 640 x 384 one, whose input must be [1, 3, 640, 384].
         */
        fun loadSise(
            context: Context, use384: Boolean, frozen: JsonObject, threads: Int, bind: MsModel.Bind, fp16: Boolean,
            device: MsModel.Device, cores: List<Int>? = null,
        ): MsModel {
            if (!use384) {
                val sum = frozen.getValue("sha256").jsonObject.getValue(SISE_FILE).jsonPrimitive.content
                return MsModel.fromAsset(context, SISE_ASSET, sum, TipSpec.SISE_SIZE, threads, bind, fp16, device, cores)
            }
            val sum = sise384Sha(context) ?: error("app built without the 640x384 sise ($SISE_384_ASSET)")
            val m = MsModel.fromAsset(context, SISE_384_ASSET, sum, null, threads, bind, fp16, device, cores)
            if (!m.inputShape.contentEquals(intArrayOf(1, 3, 640, 384))) {
                val got = m.inputShape.contentToString()
                m.close()
                error("$SISE_384_ASSET: input $got, want [1, 3, 640, 384]")
            }
            return m
        }

        /** FROZEN.json from the assets, or null when the app was built without the models. */
        fun frozen(context: Context): JsonObject? = try {
            context.assets.open(FROZEN_ASSET).use { Json.parseToJsonElement(it.readBytes().decodeToString()).jsonObject }
        } catch (_: java.io.IOException) {
            null
        }
    }
}
