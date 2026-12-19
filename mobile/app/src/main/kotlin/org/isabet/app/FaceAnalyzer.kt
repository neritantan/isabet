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
)

/**
 * CameraX analyzer: each frame is turned upright (by the camera's rotation, never
 * mirrored) and handed to FaceLandmarker in LIVE_STREAM mode. The MediaPipe time of a
 * frame is from detectAsync to its result; prep is ImageProxy -> upright Bitmap.
 * Every result is logged with tag [TAG] for the T5 numbers (tools: logcat).
 */
class FaceAnalyzer(context: Context, private val onFrame: (FaceFrame) -> Unit) :
    ImageAnalysis.Analyzer {

    private val started = ConcurrentHashMap<Long, Pair<Long, Double>>() // ts -> (start ns, prep ms)
    private var lastTs = -1L

    private val landmarker: FaceLandmarker = FaceLandmarker.createFromOptions(
        context,
        FaceLandmarker.FaceLandmarkerOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL).build())
            .setRunningMode(RunningMode.LIVE_STREAM)
            .setNumFaces(1)
            .setResultListener { result, image -> onResult(result, image.width, image.height) }
            .setErrorListener { e -> Log.e(TAG, "MediaPipe error", e) }
            .build(),
    )

    override fun analyze(proxy: ImageProxy) {
        proxy.use {
            val t0 = SystemClock.elapsedRealtimeNanos()
            val upright = upright(proxy.toBitmap(), proxy.imageInfo.rotationDegrees)
            // MediaPipe needs strictly increasing timestamps (ms).
            val ts = maxOf(proxy.imageInfo.timestamp / 1_000_000, lastTs + 1)
            lastTs = ts
            val t1 = SystemClock.elapsedRealtimeNanos()
            started[ts] = t1 to (t1 - t0) / 1e6
            landmarker.detectAsync(BitmapImageBuilder(upright).build(), ts)
        }
    }

    private fun onResult(result: FaceLandmarkerResult, width: Int, height: Int) {
        val (t1, prepMs) = started.remove(result.timestampMs()) ?: return
        val mpMs = (SystemClock.elapsedRealtimeNanos() - t1) / 1e6
        val face = result.faceLandmarks().firstOrNull()
        val points = face?.let { lms ->
            FloatArray(lms.size * 2).also { a ->
                lms.forEachIndexed { i, p -> a[2 * i] = p.x(); a[2 * i + 1] = p.y() }
            }
        }
        Log.i(TAG, "frame ts=${result.timestampMs()} face=${face != null} " +
            "prep_ms=%.2f mp_ms=%.2f size=${width}x$height".format(prepMs, mpMs))
        onFrame(FaceFrame(width, height, points, prepMs, mpMs))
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
