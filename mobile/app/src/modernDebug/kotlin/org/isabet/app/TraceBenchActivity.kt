package org.isabet.app

import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.ComponentActivity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.isabet.core.Box
import org.isabet.core.Point
import org.isabet.core.drop.DropTimes
import org.isabet.core.drop.DropWorker
import org.isabet.core.drop.GreyStrip
import org.isabet.core.drop.HangModel
import org.isabet.core.drop.Sign
import org.isabet.core.drop.TraceFinder
import org.isabet.core.drop.TraceParams
import org.isabet.app.DropBenchActivity.Companion.TAG
import org.isabet.app.DropBenchActivity.Companion.bottleOf
import org.isabet.app.DropBenchActivity.Companion.draw
import org.isabet.app.DropBenchActivity.Companion.tipOf
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * Modern debug and device builds only: the trace finder ([TraceFinder]) on the
 * phone, without the camera.
 *
 *     adb push trace_fixture.json /sdcard/Android/data/org.isabet.app.modern/files/bench/
 *     adb shell am start -n org.isabet.app.modern/org.isabet.app.TraceBenchActivity \
 *         --ei load 6 --es name run1
 *
 * Plays its sources once each, in real time: strips from one thread as the camera
 * would, tips on a [DropWorker] as GuidanceActivity does.
 *
 * 1. The drawn strips of trace_fixture.json (no person in them). The small network
 *    in that file is blown up to the size of version 1's: the same answers for the
 *    same work. The signs must be those in the file.
 * 2. Every recording of trial mode (`--ez drop_record true`) that is on the phone,
 *    files/drop_strips and files/bench (NAME.bin or .bin.gz), with the weights of
 *    version 1. Left out when the build has no weights.
 *
 * `load` threads spin meanwhile, standing in for the tip models. Writes to bench/:
 * NAME.trace.txt (times and signs, also in the log under IsabetDrop) and
 * NAME.trace.csv (every tip). A time is ms per camera frame looked at: the work of
 * a tip over its frames, as frame_ms in the trial log. Ends with "bench done".
 */
class TraceBenchActivity : ComponentActivity() {
    @Volatile private var stop = false

    /** One call of [TraceFinder.onTip]. */
    private class Call(val ms: Double, val frames: Int, val traced: Int)

    private class Tip(val tNs: Long, val tip: Point, val bottle: Box)

    /** What a source hands on, in its order. */
    private class Sink(val strip: (GreyStrip) -> Unit, val tip: (Long, Point, Box) -> Unit, val reset: () -> Unit)

    private val calls = ArrayList<Call>()
    private val times = DropTimes()
    private val csv = StringBuilder("source,t_ms,work_us,frames,traced\n")
    private val background by lazy { OpenCvBackground.orKotlin() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val text = TextView(this).apply { text = "trace bench running"; textSize = 20f }
        setContentView(text)
        val load = intent.getIntExtra("load", 0)
        val name = intent.getStringExtra("name") ?: "bench"
        val dir = File(getExternalFilesDir(null), "bench")
        thread(name = "isabet-bench") {
            val msg = try {
                run(dir, name, load)
            } catch (e: Exception) {
                Log.e(TAG, "bench failed", e)
                "bench failed: $e"
            }
            stop = true
            msg.lines().forEach { Log.i(TAG, it) }
            runOnUiThread { text.text = msg }
        }
    }

    override fun onDestroy() {
        stop = true
        super.onDestroy()
    }

    private fun run(dir: File, name: String, load: Int): String {
        val out = StringBuilder("trace bench $name load=$load\n")
        if (background !is OpenCvBackground) out.append("OPENCV DID NOT LOAD: the image step below is the Kotlin code\n")
        repeat(load) {
            thread(name = "isabet-load-$it") {
                var x = 1L
                while (!stop) x = x * 6364136223846793005L + 1
                if (x == 42L) Log.i(TAG, "")
            }
        }

        val fixture = Json.parseToJsonElement(File(dir, "trace_fixture.json").readText()).jsonObject
        val drawn = HangModel.read(blownUp(Base64.getDecoder().decode(fixture.getValue("model").jsonPrimitive.content), 4))
        out.append("\ndrawn strips\n")
        var wrong = 0
        for (c in fixture.getValue("cases").jsonArray.map { it.jsonObject }) if (!stop) {
            val params = TraceParams(minFps = c.getValue("min_fps").jsonPrimitive.double)
            val want = c.getValue("calls").jsonArray.flatMap { it.jsonObject["signs"]?.jsonArray.orEmpty() }.map { it.jsonObject }
            val got = play("drawn: " + c.getValue("name").jsonPrimitive.content.replace(',', ' '), drawn, params, out) { drawn(c, it) }
            val same = want.size == got.size && want.zip(got).all { (w, g) ->
                w.getValue("drop").jsonPrimitive.boolean == g.drop && abs(w.getValue("release_ns").jsonPrimitive.long - g.releaseNs) <= 1_000_000
            }
            if (!same) {
                wrong++
                out.append("  DIFFERENT from the file: $want\n")
            }
        }
        out.append(if (wrong == 0) "the same signs as in the file\n" else "DIFFERENT SIGNS in $wrong cases\n")
        out.append(summary())

        val weights = try {
            assets.open(GuidanceActivity.TRACE_ASSET).use { HangModel.read(it.readBytes()) }
        } catch (e: java.io.IOException) {
            null
        }
        val recordings = listOf(getExternalFilesDir("drop_strips"), dir).flatMap { d ->
            d?.listFiles { f -> f.name.endsWith(".bin") || f.name.endsWith(".bin.gz") }.orEmpty().sorted()
        }
        if (weights == null) {
            out.append("\nno ${GuidanceActivity.TRACE_ASSET} in this build: ${recordings.size} recordings left out\n")
        } else if (recordings.isNotEmpty()) {
            out.append("\nrecordings\n")
            for (f in recordings) if (!stop) {
                Log.i(TAG, "bench: playing ${f.name}")
                play(f.name, weights, TraceParams(), out) { to -> StripReader.read(f, to.strip, to.tip) }
            }
            out.append(summary())
        }
        if (stop) out.append("STOPPED EARLY\n")
        dir.mkdirs()
        File(dir, "$name.trace.txt").writeText(out.toString())
        File(dir, "$name.trace.csv").writeText(csv.toString())
        return "$out\nbench done name=$name"
    }

    /** Plays [feed] in real time through a new finder and adds a line to [out]; the signs. */
    private fun play(label: String, model: HangModel, params: TraceParams, out: StringBuilder, feed: (Sink) -> Unit): List<Sign> {
        val finder = TraceFinder(model, params) { background }
        finder.times = times
        finder.prepare() // as the app does before a session
        val signs = ArrayList<Sign>()
        val from = calls.size
        var skipped = 0
        var error: Throwable? = null
        val worker = DropWorker<Tip>(
            GuidanceActivity.DROP_MAX_WAITING,
            work = { t ->
                val t0 = System.nanoTime()
                signs += finder.onTip(t.tNs, t.tip, t.bottle)
                val ns = System.nanoTime() - t0
                calls += Call(ns / 1e6, finder.framesLooked, finder.framesTraced)
                csv.append("%s,%.1f,%d,%d,%d\n".format(label, t.tNs / 1e6, ns / 1000, finder.framesLooked, finder.framesTraced))
            },
            reset = finder::reset,
            skipped = { skipped++ },
            failed = { error = it },
        )
        var first = Long.MIN_VALUE
        var start = 0L
        feed(
            Sink(
                strip = { s ->
                    if (first == Long.MIN_VALUE) {
                        first = s.tNs
                        start = SystemClock.elapsedRealtimeNanos()
                    }
                    val wait = start + (s.tNs - first) - SystemClock.elapsedRealtimeNanos()
                    if (wait > 0 && !stop) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
                    if (!stop) finder.onStrip(s)
                },
                tip = { t, tip, bottle -> if (!stop) worker.offer(Tip(t, tip, bottle)) },
                reset = worker::reset,
            ),
        )
        val done = CountDownLatch(1)
        worker.run {
            signs += finder.flush()
            done.countDown()
        }
        done.await(10, TimeUnit.SECONDS)
        worker.close()
        val mine = calls.subList(from, calls.size)
        out.append("%-52s %s  longest tip %.1f ms  tips skipped %d\n".format(label, perFrame(mine), mine.maxOfOrNull { it.ms } ?: 0.0, skipped))
        for (s in signs) out.append("  %.1f ms %s, score %.2f, length %.2f to %.2f\n".format(s.releaseNs / 1e6, if (s.drop) "DROP" else "no drop", s.score, s.before, s.after))
        error?.let { out.append("  FAILED: $it\n") }
        return signs
    }

    /** The strips and tips of a case of the fixture; every strip is drawn before the first is handed on. */
    private fun drawn(c: JsonObject, to: Sink) {
        val calls = c.getValue("calls").jsonArray.map { it.jsonObject }
        val strips = calls.map { call ->
            call["strip"]?.let { s ->
                val (t, x0, y0) = s.jsonArray.map { it.jsonPrimitive.long }
                GreyStrip(t, x0.toInt(), y0.toInt(), GreyStrip.WIDTH, GreyStrip.HEIGHT, draw(GreyStrip.WIDTH, GreyStrip.HEIGHT, x0.toInt(), y0.toInt(), call))
            }
        }
        for ((call, strip) in calls.zip(strips)) {
            if ("reset" in call) to.reset()
            strip?.let(to.strip)
            call["tip"]?.let { v -> to.tip(v.jsonArray[0].jsonPrimitive.long, tipOf(v.jsonArray), bottleOf(call)) }
        }
    }

    /** All tips since the last summary, those with a trace on their own, and the steps. */
    private fun summary(): String {
        val seen = calls.filter { it.frames > 0 }
        val slow = seen.count { it.ms / it.frames > 16 }
        val out = StringBuilder("all tips          %s  over 16 ms: %.1f%%  longest tip %.1f ms\n".format(perFrame(calls), 100.0 * slow / maxOf(1, seen.size), calls.maxOfOrNull { it.ms } ?: 0.0))
        out.append("tips with a trace %s  most frames of a trace in one tip: %d\n".format(perFrame(calls.filter { it.traced > 0 }), calls.maxOfOrNull { it.traced } ?: 0))
        val frames = maxOf(1, calls.sumOf { it.frames })
        val traced = maxOf(1, calls.sumOf { it.traced })
        fun mean(step: Int, n: Int) = "${DropTimes.STEPS[step]} %.2f".format(times.frames.sumOf { it[step] } / 1e6 / n)
        out.append("mean ms per frame looked at: ${listOf(DropTimes.LOOK, DropTimes.NET).joinToString { mean(it, frames) }}\n")
        val steps = listOf(DropTimes.SMOOTH, DropTimes.FLOW, DropTimes.WARP, DropTimes.MEDIAN, DropTimes.NOISE, DropTimes.SUM)
        out.append("mean ms per frame of a trace: ${steps.joinToString { mean(it, traced) }}\n")
        calls.clear()
        times.clear()
        return out.toString()
    }

    /** "median / p95 / p99 ms per frame (tips)" */
    private fun perFrame(v: List<Call>): String {
        val s = v.filter { it.frames > 0 }.map { it.ms / it.frames }.sorted()
        if (s.isEmpty()) return "no frames"
        fun at(percent: Int) = s[minOf(s.size - 1, s.size * percent / 100)]
        return "%.2f / %.2f / %.2f ms per frame (%d tips)".format(at(50), at(95), at(99), s.size)
    }

    /**
     * The network file with every plane [m] times next to itself and the weights that
     * read them divided by [m]: the same lengths for as much work as a wider network.
     */
    private fun blownUp(file: ByteArray, m: Int): ByteArray {
        val b = ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN)
        val out = ByteBuffer.allocate(file.size * m * m + 1024).order(ByteOrder.LITTLE_ENDIAN)
        out.putLong(b.long)
        val nets = b.int
        out.putInt(nets)
        repeat(nets) {
            val widths = IntArray(5) { b.int }
            widths.forEach { out.putInt(it * m) }

            /** [rows] x [cols] x [each] numbers; rows are planes made here, cols the planes read. */
            fun copy(rows: Int, rowsM: Int, cols: Int, colsM: Int, each: Int) {
                val v = FloatArray(rows * cols * each) { b.float }
                for (r in 0 until rows * rowsM) for (c in 0 until cols * colsM) for (k in 0 until each) {
                    out.putFloat(v[(r / rowsM * cols + c / colsM) * each + k] / colsM)
                }
            }
            for (i in 0 until 4) {
                copy(widths[i], m, if (i == 0) 1 else widths[i - 1], if (i == 0) 1 else m, 9)
                repeat(3) { copy(widths[i], m, 1, 1, 1) } // offsets, the norm's gain and offset
            }
            copy(widths[4], m, widths[3], m, (HangModel.H / 8) * (HangModel.W / 8))
            copy(widths[4], m, 1, 1, 1)
            copy(4, 1, widths[4], m, 1)
            copy(4, 1, 1, 1, 1)
        }
        return out.array().copyOf(out.position())
    }
}
