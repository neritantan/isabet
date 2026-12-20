package org.isabet.app

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.ComponentActivity
import com.google.mediapipe.tasks.core.Delegate
import org.isabet.app.camera.Camera2Source
import org.isabet.app.camera.CameraFrame
import org.isabet.app.camera.CameraRequest
import org.isabet.app.camera.CameraXSource
import org.isabet.app.camera.CaptureStats
import org.isabet.app.camera.CropResult
import org.isabet.app.camera.FaceResult
import org.isabet.app.camera.FramePipeline
import org.isabet.app.camera.FrameSink
import org.isabet.app.camera.FrameSource
import org.isabet.app.camera.OnnxCropModel
import org.isabet.app.camera.PipelineListener
import org.isabet.app.camera.SourceInfo
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Executors

/**
 * Camera and pipeline benchmark: one run per launch, settings from the intent,
 * per-frame timings written as CSV to the app's external files dir, bench/<tag>/
 * (pulled to $ISABET_DATA by tools/android_bench.sh, never the repo). The camera
 * is stopped and the activity finishes when the run ends ("DONE <tag>" in logcat).
 *
 *   adb shell am start -n org.isabet.app/.BenchActivity --es tag cx30 \
 *     --es backend camerax|camera2|camera2hs --ei fps 30 --es size 1280x720 \
 *     --ei seconds 25 --ez mp true --es delegate CPU --ei mp_threads 0 \
 *     --es crop /data/data/org.isabet.app/files/models/standin_yolo_n_160.onnx --ei crop_size 160 \
 *     --ei crop_px 320 --ei crop_threads 2 --ez xnnpack false --ez pbo true \
 *     --ef scale 1.0 --ei save_frames 3
 *
 * `--ez micro true`: grab one live frame after 3 s, close the camera, then time
 * MediaPipe and the crop model on that frame in every configuration
 * (micro.csv); compute cost without camera or pipeline load.
 */
class BenchActivity : ComponentActivity() {
    private lateinit var text: TextView
    private val main = Handler(Looper.getMainLooper())
    private var source: FrameSource? = null
    private var pipeline: FramePipeline? = null
    private val frames = StringBuilder("seq,t_ns,ready_ns,fetch_ms,to_mp,mp_busy,to_crop,crop_busy\n")
    private val mp = StringBuilder("t_ns,start_ns,done_ns,mp_ms,face,luma,noise\n")
    private val crops = StringBuilder("t_ns,start_ns,done_ns,prep_ms,run_ms,cx,cy\n")
    private val captures = StringBuilder("t_ns,exposure_ns,iso,frame_duration_ns\n")
    private val drops = StringBuilder("t_ns\n")
    private val aux = StringBuilder("t_ns\n")
    private var info: SourceInfo? = null
    private var error: String? = null
    private val saver = Executors.newSingleThreadExecutor()
    private var startNs = 0L
    private var saved = 0
    private var nextSaveNs = 0L
    private lateinit var dir: File
    private lateinit var tag: String
    @Volatile private var finished = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        text = TextView(this).apply { textSize = 18f }
        setContentView(text)
        tag = intent.getStringExtra("tag") ?: "run"
        dir = File(getExternalFilesDir("bench"), tag).also { it.deleteRecursively(); it.mkdirs() }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            fail("no CAMERA permission (grant: adb shell pm grant org.isabet.app android.permission.CAMERA)")
            return
        }
        start()
    }

    private fun start() {
        val i = intent
        val backend = when (i.getStringExtra("backend") ?: "camerax") {
            "camera2" -> CameraRequest.Backend.CAMERA2
            "camera2hs" -> CameraRequest.Backend.CAMERA2_HIGH_SPEED
            else -> CameraRequest.Backend.CAMERAX
        }
        val (sl, ss) = (i.getStringExtra("size") ?: "1280x720").split("x").map { it.toInt() }
        val req = CameraRequest(backend, i.getIntExtra("fps", 30), sl, ss, i.getFloatExtra("scale", 1f).toDouble())
        val seconds = i.getIntExtra("seconds", 25)
        val saveFrames = i.getIntExtra("save_frames", 0)
        val micro = i.getBooleanExtra("micro", false)
        val useMp = i.getBooleanExtra("mp", true) && !micro
        val delegate = Delegate.valueOf((i.getStringExtra("delegate") ?: "CPU").uppercase())
        val cropPath = i.getStringExtra("crop")?.takeIf { it != "none" }
        val crop: (() -> org.isabet.app.camera.CropModel)? = cropPath?.takeIf { !micro }?.let { path -> {
            OnnxCropModel(path, i.getIntExtra("crop_size", 160), i.getIntExtra("crop_px", 320),
                i.getIntExtra("crop_threads", 2), i.getBooleanExtra("xnnpack", false), i.getBooleanExtra("crop_spin", true)) } }
        val listener = object : PipelineListener {
            override fun onDispatch(f: CameraFrame, toMediaPipe: Boolean, mpBusy: Boolean, toCrop: Boolean, cropBusy: Boolean) {
                synchronized(frames) {
                    frames.append("${f.seq},${f.tNs},${f.readyNs},${"%.3f".format(f.fetchMs)},${b(toMediaPipe)},${b(mpBusy)},${b(toCrop)},${b(cropBusy)}\n")
                }
            }

            override fun onFace(r: FaceResult) {
                val face = r.result.faceLandmarks().isNotEmpty()
                val (luma, noise) = quality(r.frame)
                synchronized(mp) {
                    mp.append("${r.frame.tNs},${r.startNs},${r.doneNs},${"%.3f".format(r.mpMs)},${b(face)},${"%.1f".format(luma)},${"%.2f".format(noise)}\n")
                }
                maybeSave(r.frame, saveFrames)
            }

            override fun onCrop(r: CropResult) {
                synchronized(crops) {
                    crops.append("${r.tNs},${r.startNs},${r.doneNs},${"%.3f".format(r.prepMs)},${"%.3f".format(r.runMs)},${r.cx},${r.cy}\n")
                }
            }
        }
        val p = if (useMp || crop != null) {
            FramePipeline(this, delegate, i.getIntExtra("mp_threads", 0), i.getFloatExtra("mp_hz", 30f).toDouble(),
                crop, listener, mediapipe = useMp,
                tuning = FramePipeline.Tuning(pinBig = i.getBooleanExtra("pin_big", false), hint = i.getBooleanExtra("hint", false)),
            ).also { pipeline = it }
        } else {
            null
        }
        val sink = object : FrameSink {
            override fun onStarted(info: SourceInfo) {
                this@BenchActivity.info = info
                startNs = SystemClock.elapsedRealtimeNanos()
                nextSaveNs = startNs + 5_000_000_000L
                Log.i(TAG, "STARTED $tag $info delegate=${p?.delegate}")
                main.post { text.text = "bench $tag\n$info" }
                if (!micro) main.postDelayed({ end() }, seconds * 1000L) // micro ends itself
            }

            override fun onFrame(frame: CameraFrame) {
                if (micro) {
                    if (grabbed == null && SystemClock.elapsedRealtimeNanos() - startNs > 3_000_000_000L) {
                        grabbed = frame
                        Thread { runMicro(frame, cropPath) }.start()
                    } else {
                        frame.release()
                    }
                    return
                }
                if (p != null) {
                    p.submit(frame)
                } else {
                    listener.onDispatch(frame, false, false, false, false)
                    frame.release()
                }
            }

            override fun onSourceDrop(tNs: Long) {
                synchronized(drops) { drops.append("$tNs\n") }
            }

            override fun onAux(tNs: Long) {
                synchronized(aux) { aux.append("$tNs\n") }
            }

            override fun onCapture(stats: CaptureStats) {
                synchronized(captures) {
                    captures.append("${stats.tNs},${stats.exposureNs ?: ""},${stats.iso ?: ""},${stats.frameDurationNs ?: ""}\n")
                }
            }

            override fun onError(message: String, e: Throwable?) {
                Log.e(TAG, message, e)
                fail(message)
            }
        }
        val src = when (backend) {
            CameraRequest.Backend.CAMERAX -> CameraXSource(this, this, req)
            else -> Camera2Source(this, req, pbo = i.getBooleanExtra("pbo", true), aux = i.getStringExtra("aux") ?: "none",
                dummyPreview = i.getBooleanExtra("dummy_preview", false),
                readerImages = i.getIntExtra("reader_images", 16))
        }
        source = src
        thermal("start")
        src.start(sink)
    }

    private fun b(v: Boolean) = if (v) "1" else "0"

    @Volatile private var grabbed: CameraFrame? = null

    /** Micro-benchmark on one frame, with the camera already closed. */
    private fun runMicro(f: CameraFrame, cropPath: String?) {
        val src = source
        source = null
        src?.stop()
        Log.i(TAG, "MICRO camera closed, timing on one ${f.width}x${f.height} frame")
        main.post { text.text = "micro: camera closed, timing" }
        val out = StringBuilder("kind,config,i,ms\n")
        val image = com.google.mediapipe.framework.image.ByteBufferImageBuilder(
            f.buffer, f.width, f.height, com.google.mediapipe.framework.image.MPImage.IMAGE_FORMAT_RGBA,
        ).build()
        data class Mp(val name: String, val d: Delegate, val threads: Int, val xnn: Boolean)
        val mps = listOf(
            Mp("cpu_default", Delegate.CPU, 0, true),
            Mp("cpu_t1", Delegate.CPU, 1, true), Mp("cpu_t2", Delegate.CPU, 2, true),
            Mp("cpu_t3", Delegate.CPU, 3, true), Mp("cpu_t4", Delegate.CPU, 4, true),
            Mp("cpu_t6", Delegate.CPU, 6, true), Mp("cpu_t2_noxnn", Delegate.CPU, 2, false),
            Mp("gpu", Delegate.GPU, 0, true),
        )
        var ts = 1L
        for (c in mps) {
            val lm = try {
                org.isabet.app.camera.FramePipeline.createLandmarker(this, c.d, c.threads, c.xnn)
            } catch (e: Exception) {
                out.append("mp,${c.name},-1,nan\n")
                continue
            }
            f.buffer.rewind()
            repeat(30) { lm.detectForVideo(image, ts); ts += 33 }
            repeat(150) { k ->
                val t0 = System.nanoTime()
                lm.detectForVideo(image, ts)
                ts += 33
                out.append("mp,${c.name},$k,${"%.3f".format((System.nanoTime() - t0) / 1e6)}\n")
            }
            lm.close()
        }
        if (cropPath != null) {
            data class Cr(val name: String, val path: String, val size: Int, val threads: Int, val xnn: Boolean)
            val p320 = cropPath.replace("_160.onnx", "_320.onnx")
            val crs = listOf(
                Cr("c160_t1", cropPath, 160, 1, false), Cr("c160_t2", cropPath, 160, 2, false),
                Cr("c160_t3", cropPath, 160, 3, false), Cr("c160_t4", cropPath, 160, 4, false),
                Cr("c160_xnn1", cropPath, 160, 1, true), Cr("c160_xnn2", cropPath, 160, 2, true),
                Cr("c160_xnn4", cropPath, 160, 4, true),
                Cr("c320_t2", p320, 320, 2, false), Cr("c320_t4", p320, 320, 4, false),
            )
            for (c in crs) {
                val m = OnnxCropModel(c.path, c.size, 2 * c.size, c.threads, c.xnn)
                repeat(30) { m.run(f, f.width / 2, f.height / 2) }
                repeat(200) { k ->
                    val (prep, run) = m.run(f, f.width / 2, f.height / 2)
                    out.append("crop,${c.name},$k,${"%.3f".format(run)}\n")
                    out.append("crop_prep,${c.name},$k,${"%.3f".format(prep)}\n")
                }
                m.close()
            }
        }
        File(dir, "micro.csv").writeText(out.toString())
        f.release()
        Log.i(TAG, "MICRO done")
        main.post { end() }
    }

    /** Mean luma and a noise figure (mean |pixel - right neighbour| in luma) on the centre 128 x 128. */
    private fun quality(f: CameraFrame): Pair<Double, Double> {
        val n = minOf(128, f.width, f.height)
        val x0 = (f.width - n) / 2
        val y0 = (f.height - n) / 2
        var sum = 0.0
        var diff = 0.0
        val buf = f.buffer
        for (y in y0 until y0 + n) {
            var prev = -1.0
            for (x in x0 until x0 + n) {
                val p = (y * f.width + x) * 4
                val l = 0.299 * (buf.get(p).toInt() and 0xFF) + 0.587 * (buf.get(p + 1).toInt() and 0xFF) +
                    0.114 * (buf.get(p + 2).toInt() and 0xFF)
                sum += l
                if (prev >= 0) diff += kotlin.math.abs(l - prev)
                prev = l
            }
        }
        return sum / (n * n) to diff / (n * (n - 1))
    }

    /** After the warm-up, up to [count] frames, 3 s apart, as PNG next to the CSVs. */
    private fun maybeSave(f: CameraFrame, count: Int) {
        val now = SystemClock.elapsedRealtimeNanos()
        if (saved >= count || now < nextSaveNs) return
        saved++
        nextSaveNs = now + 3_000_000_000L
        val copy = ByteBuffer.allocateDirect(f.buffer.capacity())
        f.buffer.rewind()
        copy.put(f.buffer)
        f.buffer.rewind()
        copy.rewind()
        val w = f.width
        val h = f.height
        val k = saved
        saver.execute {
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(copy)
            File(dir, "frame_$k.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bmp.recycle()
        }
    }

    private fun thermal(at: String) {
        val pm = getSystemService(PowerManager::class.java)
        synchronized(meta) { meta.append("\"thermal_$at\": ${pm.currentThermalStatus}, \"headroom_$at\": ${pm.getThermalHeadroom(0)},\n") }
    }

    private val meta = StringBuilder()

    private fun fail(message: String) {
        error = message
        main.post { end() }
    }

    private fun end() {
        if (finished) return
        finished = true
        Thread {
            source?.stop() // returns once the camera is closed
            pipeline?.close()
            saver.shutdown()
            saver.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)
            thermal("end")
            val readerCounts = (source as? Camera2Source)?.readerCounts()
            File(dir, "frames.csv").writeText(synchronized(frames) { frames.toString() })
            File(dir, "mp.csv").writeText(synchronized(mp) { mp.toString() })
            File(dir, "crop.csv").writeText(synchronized(crops) { crops.toString() })
            File(dir, "captures.csv").writeText(synchronized(captures) { captures.toString() })
            File(dir, "drops.csv").writeText(synchronized(drops) { drops.toString() })
            File(dir, "aux.csv").writeText(synchronized(aux) { aux.toString() })
            val inf = info
            File(dir, "meta.json").writeText(
                "{\n" + meta +
                    "\"tag\": \"$tag\",\n" +
                    "\"extras\": \"${intent.extras?.keySet()?.joinToString(" ") { k -> "$k=${intent.extras?.get(k)}" }}\",\n" +
                    "\"backend\": \"${inf?.backend}\", \"mode\": \"${inf?.mode}\", \"requested_fps\": ${inf?.requestedFps},\n" +
                    "\"stream\": \"${inf?.streamSize}\", \"frame\": \"${inf?.frameSize}\", \"rotation\": ${inf?.rotationDegrees},\n" +
                    "\"delegate\": \"${pipeline?.delegate}\",\n" +
                    "\"placement\": \"${pipeline?.placement}\",\n" +
                    "\"gl_signalled\": ${readerCounts?.first}, \"gl_repeats\": ${readerCounts?.second}, " +
                    "\"egl_images\": ${(source as? Camera2Source)?.importedBuffers},\n" +
                    "\"detail\": \"${inf?.detail?.replace("\"", "'")}\",\n" +
                    "\"error\": ${error?.let { "\"" + it.replace("\"", "'") + "\"" } ?: "null"}\n}\n",
            )
            Log.i(TAG, "DONE $tag error=$error")
            main.post { finish() }
        }.start()
    }

    override fun onStop() {
        super.onStop()
        end() // never leave the camera open behind the screen
    }

    companion object {
        const val TAG = "IsabetBench"
    }
}
