package org.isabet.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult
import java.util.concurrent.ConcurrentHashMap

/** One processed frame: landmarks in the upright, NOT mirrored camera image (0..1). */
class FaceFrame(
    val width: Int,
    val height: Int,
    /** x, y pairs of all landmarks, or null when no face was found. */
    val points: FloatArray?,
    val prepMs: Double,
    val mediapipeMs: Double,
    /** Camera time of the frame in ms (strictly increasing). */
    val tMs: Long = 0,
    /** MediaPipe blendshape scores by category name (eyeBlinkLeft, ...); null without a face. */
    val blendshapes: Map<String, Double>? = null,
    /** 4x4 facial transformation matrix, rows first; null without one. */
    val matrix: Array<DoubleArray>? = null,
    /** The upright frame's pixels (ARGB, row by row), for the tip detector and face luma. */
    val argb: IntArray? = null,
)

/**
 * CameraX analyzer: each frame is turned upright (by the camera's rotation, never
 * mirrored) and handed to FaceLandmarker in LIVE_STREAM mode. The MediaPipe time of a
 * frame is from detectAsync to its result; prep is ImageProxy -> upright Bitmap.
 * Every result is logged with tag [TAG] for the T5 numbers (tools: logcat).
 *
 * `preferred` is the MediaPipe delegate to try; if it cannot start (e.g. no usable
 * GPU) the landmarker falls back to the CPU. [delegate] is the one in use.
 */
class FaceAnalyzer(
    context: Context,
    preferred: Delegate,
    private val onFrame: (FaceFrame) -> Unit,
) : ImageAnalysis.Analyzer {

    private class Pending(val startNs: Long, val prepMs: Double, val bitmap: Bitmap)
    private val started = ConcurrentHashMap<Long, Pending>() // ts -> frame waiting for its result
    private var lastTs = -1L
    private var loggedMatrix = false
    private val busy = java.util.concurrent.atomic.AtomicBoolean(false)
    /** Camera frames skipped because the one before was still in MediaPipe or the session. */
    @Volatile var skipped = 0L
        private set

    /** The delegate in use: [preferred], or CPU when that failed to start. */
    val delegate: Delegate
    private val landmarker: FaceLandmarker

    init {
        var chosen = preferred
        val lm = try {
            create(context, preferred)
        } catch (e: Exception) { // MediaPipe throws RuntimeException / IllegalStateException
            if (preferred == Delegate.CPU) throw e
            Log.w(TAG, "delegate $preferred failed, falling back to CPU", e)
            chosen = Delegate.CPU
            create(context, Delegate.CPU)
        }
        landmarker = lm
        delegate = chosen
        Log.i(TAG, "delegate=$chosen (preferred $preferred)")
    }

    private fun create(context: Context, d: Delegate): FaceLandmarker = FaceLandmarker.createFromOptions(
        context,
        FaceLandmarker.FaceLandmarkerOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL).setDelegate(d).build())
            .setRunningMode(RunningMode.LIVE_STREAM)
            .setNumFaces(1)
            .setOutputFaceBlendshapes(true)
            .setOutputFacialTransformationMatrixes(true)
            .setResultListener { result, image -> onResult(result, image.width, image.height) }
            .setErrorListener { e -> Log.e(TAG, "MediaPipe error", e); busy.set(false) }
            .build(),
    )

    override fun analyze(proxy: ImageProxy) {
        // One frame at a time through MediaPipe and the session: a frame that comes
        // while the last is still being processed is skipped, so the guidance never
        // runs on a backlog (LIVE_STREAM would queue them).
        if (!busy.compareAndSet(false, true)) {
            skipped++
            proxy.close()
            return
        }
        proxy.use {
            val t0 = SystemClock.elapsedRealtimeNanos()
            val upright = upright(proxy.toBitmap(), proxy.imageInfo.rotationDegrees)
            // MediaPipe needs strictly increasing timestamps (ms).
            val ts = maxOf(proxy.imageInfo.timestamp / 1_000_000, lastTs + 1)
            lastTs = ts
            val t1 = SystemClock.elapsedRealtimeNanos()
            started[ts] = Pending(t1, (t1 - t0) / 1e6, upright)
            landmarker.detectAsync(BitmapImageBuilder(upright).build(), ts)
        }
    }

    private fun onResult(result: FaceLandmarkerResult, width: Int, height: Int) {
        try {
            handle(result, width, height)
        } finally {
            busy.set(false)
        }
    }

    private fun handle(result: FaceLandmarkerResult, width: Int, height: Int) {
        val pending = started.remove(result.timestampMs()) ?: return
        val prepMs = pending.prepMs
        val mpMs = (SystemClock.elapsedRealtimeNanos() - pending.startNs) / 1e6
        val face = result.faceLandmarks().firstOrNull()
        val points = face?.let { lms ->
            FloatArray(lms.size * 2).also { a ->
                lms.forEachIndexed { i, p -> a[2 * i] = p.x(); a[2 * i + 1] = p.y() }
            }
        }
        Log.i(TAG, "frame ts=${result.timestampMs()} face=${face != null} delegate=$delegate " +
            "prep_ms=%.2f mp_ms=%.2f size=${width}x$height".format(prepMs, mpMs))
        val shapes = result.faceBlendshapes().orElse(null)?.firstOrNull()
            ?.associate { it.categoryName() to it.score().toDouble() }
        // MediaPipe gives the matrix column-major (OpenGL order).
        val matrix = result.facialTransformationMatrixes().orElse(null)?.firstOrNull()
            ?.let { m -> Array(4) { r -> DoubleArray(4) { c -> m[c * 4 + r].toDouble() } } }
        if (!loggedMatrix) result.facialTransformationMatrixes().orElse(null)?.firstOrNull()?.let {
            loggedMatrix = true // layout check: translation (z about -30..-60 cm) at 12..14
            Log.i(TAG, "matrix raw=${it.joinToString(",") { v -> "%.3f".format(v) }}")
        }
        val bmp = pending.bitmap
        val argb = IntArray(bmp.width * bmp.height).also { bmp.getPixels(it, 0, bmp.width, 0, 0, bmp.width, bmp.height) }
        onFrame(FaceFrame(width, height, points, prepMs, mpMs, result.timestampMs(), shapes, matrix, argb))
    }

    fun close() = landmarker.close()

    companion object {
        const val TAG = "IsabetT5"
        const val MODEL = "face_landmarker.task"

        /** Rotates to upright; never mirrors, so the analysis sees the scene as it is. */
        fun upright(bitmap: Bitmap, degrees: Int): Bitmap {
            if (degrees == 0) return bitmap
            val m = Matrix().apply { postRotate(degrees.toFloat()) }
            return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, false)
        }
    }
}
