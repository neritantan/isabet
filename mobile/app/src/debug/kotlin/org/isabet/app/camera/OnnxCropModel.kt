package org.isabet.app.camera

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * ONNX Runtime on a square input of [size] px (NCHW float32 RGB in [0, 1], as the
 * model card example). The crop is [cropPx] square around the centre, clamped to
 * the frame, sampled down to [size] (nearest pixel) straight from the RGBA
 * buffer into one reused input tensor: no Bitmap, no extra copy.
 *
 * [threads]: ONNX Runtime intra-op threads. [xnnpack]: run on the XNNPACK
 * execution provider with that many threads instead (ORT's advice: intra-op
 * pool 1 then, so the two pools do not fight).
 */
class OnnxCropModel(
    path: String,
    private val size: Int,
    private val cropPx: Int,
    threads: Int,
    xnnpack: Boolean,
    /**
     * Let ORT's intra-op threads busy-wait between runs (its default). Measured
     * off at 120 fps: the model got slower (5.4 -> 21 ms) and MediaPipe no faster.
     */
    spin: Boolean = true,
) : CropModel {
    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val input: FloatBuffer =
        ByteBuffer.allocateDirect(3 * size * size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val tensor: OnnxTensor
    private val row = ByteArray(cropPx * 4)
    private val r = FloatArray(size * size)
    private val g = FloatArray(size * size)
    private val b = FloatArray(size * size)
    private val name: String

    init {
        val opts = OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
            addConfigEntry("session.intra_op.allow_spinning", if (spin) "1" else "0")
            if (xnnpack) {
                setIntraOpNumThreads(1)
                addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
            } else {
                setIntraOpNumThreads(threads)
            }
        }
        session = env.createSession(path, opts)
        name = session.inputNames.first()
        tensor = OnnxTensor.createTensor(env, input, longArrayOf(1, 3, size.toLong(), size.toLong()))
    }

    override fun run(f: CameraFrame, cx: Int, cy: Int): Pair<Double, Double> {
        val t0 = SystemClock.elapsedRealtimeNanos()
        val c = minOf(cropPx, f.width, f.height)
        val x0 = (cx - c / 2).coerceIn(0, f.width - c)
        val y0 = (cy - c / 2).coerceIn(0, f.height - c)
        // One bulk read per sampled source row, then plain array indexing (a
        // ByteBuffer.get per pixel cost 15 ms at 160 x 160 on the test phone).
        val src = f.buffer.duplicate()
        for (y in 0 until size) {
            val sy = y0 + y * c / size
            src.limit((sy * f.width + x0 + c) * 4).position((sy * f.width + x0) * 4)
            src.get(row, 0, c * 4)
            val o = y * size
            for (x in 0 until size) {
                val p = (x * c / size) * 4
                r[o + x] = LUT[row[p].toInt() and 0xFF]
                g[o + x] = LUT[row[p + 1].toInt() and 0xFF]
                b[o + x] = LUT[row[p + 2].toInt() and 0xFF]
            }
        }
        input.position(0)
        input.put(r).put(g).put(b)
        input.position(0)
        val t1 = SystemClock.elapsedRealtimeNanos()
        session.run(mapOf(name to tensor)).use { }
        val t2 = SystemClock.elapsedRealtimeNanos()
        return (t1 - t0) / 1e6 to (t2 - t1) / 1e6
    }

    override fun close() {
        tensor.close()
        session.close()
    }

    private companion object {
        /** Byte value -> float in [0, 1]. */
        val LUT = FloatArray(256) { it / 255f }
    }
}
