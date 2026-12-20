package org.isabet.app.camera

import android.content.Context
import android.os.PerformanceHintManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.google.mediapipe.framework.image.ByteBufferImageBuilder
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** MediaPipe's result for one frame, with where the time went. */
class FaceResult(
    val frame: CameraFrame,
    val result: FaceLandmarkerResult,
    /** detectForVideo wall time, ms. */
    val mpMs: Double,
    val startNs: Long,
    val doneNs: Long,
)

/** The crop model's run on one frame. */
class CropResult(val tNs: Long, val prepMs: Double, val runMs: Double, val startNs: Long, val doneNs: Long, val cx: Int, val cy: Int)

/** What the pipeline reports; called on the worker threads. */
interface PipelineListener {
    /** Before the frame is released; [FaceResult.frame]'s pixels are still valid here. */
    fun onFace(r: FaceResult) {}
    fun onCrop(r: CropResult) {}
    /** A frame that arrived and what was done with it. */
    fun onDispatch(f: CameraFrame, toMediaPipe: Boolean, mpBusy: Boolean, toCrop: Boolean, cropBusy: Boolean) {}
}

/**
 * Splits camera frames between two workers, each on its own thread:
 * - MediaPipe FaceLandmarker (VIDEO mode, RGBA straight from the frame buffer,
 *   no Bitmap) at about [mediapipeHz]: a frame goes to it when at least one
 *   MediaPipe period has passed since the last one sent, by the frames' own
 *   timestamps (half a frame of slack), so 30, 60 and 120 fps cameras all give
 *   MediaPipe ~30 frames a second, and the same frames at 30 fps;
 * - the crop model on every frame, on a square around the last eye centre.
 * A worker that is still busy does not queue: the frame is skipped for it and
 * counted, so nothing runs on a backlog.
 *
 * Each model is created on its own worker thread, so with [Tuning.pinBig] its
 * internal thread pool inherits the worker's CPU mask; with [Tuning.hint] each
 * worker and the threads its model created get an ADPF hint session with a
 * per-run target time, and every run reports its actual time.
 */
class FramePipeline(
    context: Context,
    delegate: Delegate,
    mediapipeThreads: Int,
    private val mediapipeHz: Double,
    cropFactory: (() -> CropModel)?,
    private val listener: PipelineListener,
    private val threadPriority: Int = Process.THREAD_PRIORITY_DISPLAY,
    /** False: the crop model only (MediaPipe is loaded but never fed). */
    private val mediapipe: Boolean = true,
    private val tuning: Tuning = Tuning(),
) {
    /** CPU placement of the two workers (measured options, see the bench). */
    data class Tuning(
        val pinBig: Boolean = false,
        val hint: Boolean = false,
        /** ADPF target per run, ns (MediaPipe, crop model). */
        val mpTargetNs: Long = 15_000_000,
        val cropTargetNs: Long = 6_000_000,
    )
    private val mpExec: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread({ Process.setThreadPriority(threadPriority); r.run() }, "mediapipe")
    }
    private val cropExec: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread({ Process.setThreadPriority(threadPriority); r.run() }, "crop-model")
    }
    private val mpBusy = AtomicBoolean(false)
    private val cropBusy = AtomicBoolean(false)
    private val cropPending = java.util.concurrent.atomic.AtomicReference<CameraFrame?>(null)
    private val mpPeriodNs = (1e9 / mediapipeHz).toLong()
    private var lastMpNs = Long.MIN_VALUE
    private var lastFrameNs = Long.MIN_VALUE
    private var frameDtNs = 0.0 // running mean of the camera's frame interval
    private var lastMpTsMs = -1L
    /** Latest eye centre (upright pixels) for the crop; frame centre until a face is seen. */
    @Volatile private var eye: Pair<Int, Int>? = null
    @Volatile private var closed = false

    val landmarker: FaceLandmarker
    val delegate: Delegate
    private val crop: CropModel?
    private var mpHint: PerformanceHintManager.Session? = null
    private var cropHint: PerformanceHintManager.Session? = null
    /** How the workers were placed: pinned mask, hinted thread ids. */
    var placement: String = ""
        private set

    init {
        val hints = if (tuning.hint) context.getSystemService(PerformanceHintManager::class.java) else null
        val mp = mpExec.submit<Triple<FaceLandmarker, Delegate, PerformanceHintManager.Session?>> {
            val pinned = tuning.pinBig && CpuAffinity.pin(CpuAffinity.bigMask)
            val before = threadIds()
            var d = delegate
            val lm = try {
                createLandmarker(context, delegate, mediapipeThreads)
            } catch (e: Exception) {
                if (delegate == Delegate.CPU) throw e
                Log.w(TAG, "delegate $delegate failed, CPU instead", e)
                d = Delegate.CPU
                createLandmarker(context, Delegate.CPU, mediapipeThreads)
            }
            val tids = intArrayOf(Process.myTid()) + (threadIds() - before).toIntArray()
            val session = hints?.createHintSession(tids, tuning.mpTargetNs)
            synchronized(this) { placement += "mp pinned=$pinned threads=${tids.size} hint=${session != null}; " }
            Triple(lm, d, session)
        }.get()
        landmarker = mp.first
        this.delegate = mp.second
        mpHint = mp.third
        crop = cropFactory?.let { factory ->
            cropExec.submit<CropModel> {
                val pinned = tuning.pinBig && CpuAffinity.pin(CpuAffinity.bigMask)
                val before = threadIds()
                val m = factory()
                val tids = intArrayOf(Process.myTid()) + (threadIds() - before).toIntArray()
                cropHint = hints?.createHintSession(tids, tuning.cropTargetNs)
                synchronized(this) { placement += "crop pinned=$pinned threads=${tids.size} hint=${cropHint != null}; " }
                m
            }.get()
        }
        placement += "big_mask=0x${CpuAffinity.bigMask.toString(16)} max_khz=${CpuAffinity.maxKhz}"
    }

    /** Thread ids of this process now. */
    private fun threadIds(): Set<Int> =
        File("/proc/self/task").list()?.mapNotNull { it.toIntOrNull() }?.toSet() ?: emptySet()

    companion object {
        const val TAG = "IsabetPipe"
        const val MODEL = "face_landmarker.task"

        /**
         * FaceLandmarker in VIDEO mode. [threads] > 0 sets the CPU thread count;
         * XNNPACK is then switched on explicitly ([xnnpack]), since CpuOptions
         * otherwise leaves it to its own default.
         */
        fun createLandmarker(context: Context, d: Delegate, threads: Int, xnnpack: Boolean = true): FaceLandmarker {
            val base = BaseOptions.builder().setModelAssetPath(MODEL).setDelegate(d)
            if (d == Delegate.CPU && threads > 0) {
                base.setDelegateOptions(
                    BaseOptions.DelegateOptions.CpuOptions.builder().setNumThreads(threads).setUseXnnpack(xnnpack).build(),
                )
            }
            return FaceLandmarker.createFromOptions(
            context,
            FaceLandmarker.FaceLandmarkerOptions.builder()
                .setBaseOptions(base.build())
                .setRunningMode(RunningMode.VIDEO)
                .setNumFaces(1)
                .setOutputFaceBlendshapes(true)
                .setOutputFacialTransformationMatrixes(true)
                .build(),
            )
        }
    }

    /** From the camera source's thread; takes over the caller's reference to [f]. */
    fun submit(f: CameraFrame) {
        if (closed) {
            f.release()
            return
        }
        if (lastFrameNs != Long.MIN_VALUE) {
            val dt = (f.tNs - lastFrameNs).toDouble()
            frameDtNs = if (frameDtNs == 0.0) dt else 0.9 * frameDtNs + 0.1 * dt
        }
        lastFrameNs = f.tNs
        val due = mediapipe && (lastMpNs == Long.MIN_VALUE || f.tNs - lastMpNs >= mpPeriodNs - frameDtNs / 2)
        var toMp = false
        var mpWasBusy = false
        if (due) {
            if (mpBusy.compareAndSet(false, true)) {
                toMp = true
                lastMpNs = f.tNs
            } else {
                mpWasBusy = true
            }
        }
        var toCrop = false
        var cropWasBusy = false
        if (crop != null) {
            if (cropBusy.compareAndSet(false, true)) {
                toCrop = true
            } else {
                // Busy: the frame waits in a one-frame mailbox (camera frames can
                // arrive bunched, e.g. 9 ms apart at 60 fps), replacing an older
                // waiting frame, which is the one skipped. Never a longer backlog.
                cropPending.getAndSet(f.retain())?.let { old ->
                    old.release()
                    cropWasBusy = true
                }
                pullPendingCrop()
            }
        }
        listener.onDispatch(f, toMp, mpWasBusy, toCrop, cropWasBusy)
        if (toMp) {
            f.retain()
            mpExec.execute { runMediaPipe(f) }
        }
        if (toCrop) {
            f.retain()
            cropExec.execute { runCrop(f) }
        }
        f.release()
    }

    private fun runMediaPipe(f: CameraFrame) {
        try {
            if (closed) return
            // VIDEO mode needs strictly increasing ms timestamps.
            val ts = maxOf(f.tNs / 1_000_000, lastMpTsMs + 1)
            lastMpTsMs = ts
            f.buffer.rewind()
            val image = ByteBufferImageBuilder(f.buffer, f.width, f.height, MPImage.IMAGE_FORMAT_RGBA).build()
            val t0 = SystemClock.elapsedRealtimeNanos()
            val result = landmarker.detectForVideo(image, ts)
            val t1 = SystemClock.elapsedRealtimeNanos()
            mpHint?.reportActualWorkDuration(t1 - t0)
            result.faceLandmarks().firstOrNull()?.let { lms ->
                // Midpoint of the two iris centres (468, 473), upright pixels.
                val x = (lms[468].x() + lms[473].x()) / 2 * f.width
                val y = (lms[468].y() + lms[473].y()) / 2 * f.height
                eye = x.toInt() to y.toInt()
            }
            listener.onFace(FaceResult(f, result, (t1 - t0) / 1e6, t0, t1))
        } catch (e: Exception) {
            Log.e(TAG, "MediaPipe failed", e)
        } finally {
            f.release()
            mpBusy.set(false)
        }
    }

    private fun runCrop(f: CameraFrame) {
        try {
            if (closed) return
            val (cx, cy) = eye ?: (f.width / 2 to f.height / 2)
            val s = SystemClock.elapsedRealtimeNanos()
            val (prep, run) = crop!!.run(f, cx, cy)
            cropHint?.reportActualWorkDuration(SystemClock.elapsedRealtimeNanos() - s)
            listener.onCrop(CropResult(f.tNs, prep, run, s, SystemClock.elapsedRealtimeNanos(), cx, cy))
        } catch (e: Exception) {
            Log.e(TAG, "crop model failed", e)
        } finally {
            f.release()
            cropBusy.set(false)
            pullPendingCrop()
        }
    }

    /** Starts the waiting frame, if any, when the crop worker is free. */
    private fun pullPendingCrop() {
        if (closed) {
            cropPending.getAndSet(null)?.release()
            return
        }
        if (cropPending.get() == null || !cropBusy.compareAndSet(false, true)) return
        val next = cropPending.getAndSet(null)
        if (next == null) {
            cropBusy.set(false)
            return
        }
        try {
            cropExec.execute { runCrop(next) }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            next.release() // closing
            cropBusy.set(false)
        }
    }

    /** Waits for the workers to finish their current frame, then frees the models. */
    fun close() {
        closed = true
        cropPending.getAndSet(null)?.release()
        mpExec.shutdown()
        cropExec.shutdown()
        mpExec.awaitTermination(3, TimeUnit.SECONDS)
        cropExec.awaitTermination(3, TimeUnit.SECONDS)
        landmarker.close()
        crop?.close()
        mpHint?.close()
        cropHint?.close()
    }
}
