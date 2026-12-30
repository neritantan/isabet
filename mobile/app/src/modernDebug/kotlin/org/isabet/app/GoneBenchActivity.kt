package org.isabet.app

import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.ComponentActivity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.isabet.core.Box
import org.isabet.core.Point
import org.isabet.core.drop.DropGone
import org.isabet.core.drop.DropTimes
import org.isabet.core.drop.DropWorker
import org.isabet.core.drop.GoneFinder
import org.isabet.core.drop.GoneParams
import org.isabet.core.drop.GoneSearch
import org.isabet.core.drop.GreyStrip
import org.isabet.core.drop.TrackedGoneFinder
import org.isabet.app.DropBenchActivity.Companion.TAG
import org.isabet.app.DropBenchActivity.Companion.asInFile
import org.isabet.app.DropBenchActivity.Companion.bottleOf
import org.isabet.app.DropBenchActivity.Companion.draw
import org.isabet.app.DropBenchActivity.Companion.tipOf
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * Modern debug and device builds only: the gone finder on the phone, without the
 * camera. `--es finder gone` (the default) is version 2, [GoneFinder], and `track`
 * version 3, [TrackedGoneFinder].
 *
 *     adb push track_fixture.json /sdcard/Android/data/org.isabet.app.modern/files/bench/
 *     adb shell am start -n org.isabet.app.modern/org.isabet.app.GoneBenchActivity \
 *         --es finder track --ei load 6 --es name run1
 *
 * Plays its sources once each, in real time: strips from one thread as the camera
 * would, tips on a [DropWorker] as GuidanceActivity does.
 *
 * 1. The drawn strips of gone_fixture.json or track_fixture.json (no person in them).
 *    The drops must be those in the file. "the drawing differs from the file" means
 *    that the strips drawn here are not the file's: then a different drop is a fault
 *    of the drawing and not of the finder.
 * 2. Every recording of trial mode (`--ez drop_record true`) that is on the phone,
 *    files/drop_strips and files/bench (NAME.bin or .bin.gz).
 *
 * `--ei work_ms 7` gives version 3 another share of time per camera frame
 * ([TrackedGoneFinder.WORK_NS]): less is quicker per frame, and reports come later.
 *
 * `load` threads spin meanwhile, standing in for the tip models. Writes to bench/:
 * NAME.gone.txt (times and drops, also in the log under IsabetDrop) and
 * NAME.gone.csv. Ends with "bench done". A time is ms per camera frame:
 *
 * - version 2 works when a tip comes: the work of a tip over the frames it looked at,
 *   as frame_ms in the trial log;
 * - version 3 works with every strip: all work on the drop thread from one strip to the
 *   next, the tips between them included, one by one and not averaged over frames.
 */
class GoneBenchActivity : ComponentActivity() {
    @Volatile private var stop = false

    /** The work of one tip (version 2) or of one camera frame (version 3). */
    private class Call(val ms: Double, val frames: Int, val traced: Int, val motions: Int)

    /** Version 3 ([TrackedGoneFinder]) is measured. */
    private var track = false
    private var workNs = TrackedGoneFinder.WORK_NS
    private val unit get() = if (track) "camera frame" else "tip"

    private class Tip(val tNs: Long, val tip: Point, val bottle: Box)

    /** What a source hands on, in its order. */
    private class Sink(val strip: (GreyStrip) -> Unit, val tip: (Long, Point, Box) -> Unit, val reset: () -> Unit)

    /** Of the last case drawn: strips that are not those of the file. */
    private var drawnWrong = 0

    private val calls = ArrayList<Call>()
    private val times = DropTimes()
    private val csv = StringBuilder("source,t_ms,work_us,frames,traced,motions\n")
    private val background by lazy { OpenCvBackground.orKotlin() }
    private val correlation by lazy { OpenCvCorrelation.orKotlin() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val text = TextView(this).apply { text = "gone bench running"; textSize = 20f }
        setContentView(text)
        val load = intent.getIntExtra("load", 0)
        track = when (val f = intent.getStringExtra("finder") ?: "gone") {
            "gone" -> false
            "track" -> true
            else -> throw IllegalArgumentException("--es finder $f: gone or track")
        }
        workNs = intent.getIntExtra("work_ms", (workNs / 1_000_000).toInt()) * 1_000_000L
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
        val out = StringBuilder("gone bench $name finder=${if (track) "track (version 3)" else "gone (version 2)"} load=$load${if (track) " work_ms=${workNs / 1_000_000}" else ""}\n")
        if (background !is OpenCvBackground) out.append("OPENCV DID NOT LOAD: the image step below is the Kotlin code\n")
        if (track && correlation !is OpenCvCorrelation) out.append("MATCHING IS THE KOTLIN CODE, not OpenCV: see the log\n")
        repeat(load) {
            thread(name = "isabet-load-$it") {
                var x = 1L
                while (!stop) x = x * 6364136223846793005L + 1
                if (x == 42L) Log.i(TAG, "")
            }
        }

        val fixture = Json.parseToJsonElement(File(dir, if (track) "track_fixture.json" else "gone_fixture.json").readText()).jsonObject
        out.append("\ndrawn strips\n")
        var wrong = 0
        var badDrawings = 0
        for (c in fixture.getValue("cases").jsonArray.map { it.jsonObject }) if (!stop) {
            val params = c["min_fps"]?.let { GoneParams(minFps = it.jsonPrimitive.double) } ?: GoneParams()
            val want = c.getValue("calls").jsonArray.flatMap { it.jsonObject["drops"]?.jsonArray.orEmpty() }.map { it.jsonObject }
            val got = play("drawn: " + c.getValue("name").jsonPrimitive.content.replace(',', ' '), params, out) { drawn(c, it) }
            val same = want.size == got.size && want.zip(got).all { (w, g) -> abs(w.getValue("release_ns").jsonPrimitive.long - g.releaseNs) <= 1_000_000 }
            if (!same) {
                wrong++
                out.append("  DIFFERENT from the file: $want\n")
            }
            if (drawnWrong > 0) {
                badDrawings++
                out.append("  the drawing differs from the file: $drawnWrong strips\n")
            }
        }
        if (badDrawings > 0) out.append("the drawing differs from the file in $badDrawings cases: their drops say nothing about the finder\n")
        out.append(if (wrong == 0) "the same drops as in the file\n" else "DIFFERENT DROPS in $wrong cases\n")
        out.append(summary())

        val recordings = listOf(getExternalFilesDir("drop_strips"), dir).flatMap { d ->
            d?.listFiles { f -> f.name.endsWith(".bin") || f.name.endsWith(".bin.gz") }.orEmpty().sorted()
        }
        if (recordings.isNotEmpty()) {
            out.append("\nrecordings\n")
            for (f in recordings) if (!stop) {
                Log.i(TAG, "bench: playing ${f.name}")
                play(f.name, GoneParams(), out) { to -> StripReader.read(f, to.strip, to.tip) }
            }
            out.append(summary())
        }
        if (stop) out.append("STOPPED EARLY\n")
        dir.mkdirs()
        File(dir, "$name.gone.txt").writeText(out.toString())
        File(dir, "$name.gone.csv").writeText(csv.toString())
        return "$out\nbench done name=$name"
    }

    /** Plays [feed] in real time through a new finder and adds a line to [out]; the drops. */
    private fun play(label: String, params: GoneParams, out: StringBuilder, feed: (Sink) -> Unit): List<DropGone> {
        val tracked = if (track) TrackedGoneFinder(gone = params, correlation = { correlation }, workNs = workNs, background = { background }) else null
        val finder: GoneSearch = tracked ?: GoneFinder(params) { background }
        finder.times = times
        finder.prepare() // as the app does before a session
        val drops = ArrayList<Pair<Long, DropGone>>() // with the tip or strip that decided it
        var last = 0L
        val from = calls.size
        var skipped = 0
        var error: Throwable? = null
        var tips = 0
        var mostWaiting = 0
        val stopped = ArrayList<String>()
        // version 3: the camera frame being worked on, until the next one comes
        var frameNs = 0L
        var frameMs = Double.NaN
        var traced = 0
        var motions = 0
        fun frameDone() {
            if (frameMs.isNaN()) return
            calls += Call(frameNs / 1e6, 1, traced, motions)
            csv.append("%s,%.1f,%d,1,%d,%d\n".format(label, frameMs, frameNs / 1000, traced, motions))
            frameNs = 0
            traced = 0
            motions = 0
        }
        fun part(ns: Long) {
            frameNs += ns
            traced += finder.framesTraced
            motions += finder.motions
            tracked?.stopped?.mapTo(stopped) { "%.1f ms not passed on: %s".format(it.releaseNs / 1e6, it.why) }
        }
        val worker = DropWorker<Tip>(
            GuidanceActivity.DROP_MAX_WAITING,
            work = { t ->
                val t0 = System.nanoTime()
                finder.onTip(t.tNs, t.tip, t.bottle).mapTo(drops) { t.tNs to it }
                val ns = System.nanoTime() - t0
                tips++
                if (tracked != null) return@DropWorker part(ns)
                calls += Call(ns / 1e6, finder.framesLooked, finder.framesTraced, finder.motions)
                csv.append("%s,%.1f,%d,%d,%d,%d\n".format(label, t.tNs / 1e6, ns / 1000, finder.framesLooked, finder.framesTraced, finder.motions))
                last = t.tNs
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
                    val rest = if (stop) null else finder.offer(s)
                    if (rest != null) worker.beside {
                        frameDone()
                        frameMs = s.tNs / 1e6
                        val t0 = System.nanoTime()
                        rest().mapTo(drops) { s.tNs to it }
                        part(System.nanoTime() - t0)
                        last = s.tNs
                        mostWaiting = maxOf(mostWaiting, tracked?.waiting ?: 0)
                    }
                },
                tip = { t, tip, bottle -> if (!stop) worker.offer(Tip(t, tip, bottle)) },
                reset = worker::reset,
            ),
        )
        val done = CountDownLatch(1)
        worker.run {
            frameDone()
            finder.flush().mapTo(drops) { last to it }
            tracked?.stopped?.mapTo(stopped) { "%.1f ms not passed on: %s".format(it.releaseNs / 1e6, it.why) }
            done.countDown()
        }
        done.await(10, TimeUnit.SECONDS)
        worker.close()
        val mine = calls.subList(from, calls.size)
        out.append("%-52s %s  longest $unit %.1f ms  tips skipped %d of %d\n".format(label, perFrame(mine), mine.maxOfOrNull { it.ms } ?: 0.0, skipped, tips + skipped))
        if (tracked != null) out.append("  %d tips followed, at most %d frames waited, %d restarts\n".format(tracked.followed, mostWaiting, tracked.restarts))
        for ((t, d) in drops) out.append("  %.1f ms DROP, change under the tip %.2f, score %.2f, decided with the ${if (track) "frame" else "tip"} %.0f ms later\n".format(d.releaseNs / 1e6, d.gone, d.score, (t - d.releaseNs) / 1e6))
        for (s in stopped) out.append("  $s\n")
        error?.let { out.append("  FAILED: $it\n") }
        return drops.map { it.second }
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
        drawnWrong = calls.zip(strips).count { (call, strip) -> strip != null && !asInFile(call, strip.grey) }
        for ((call, strip) in calls.zip(strips)) {
            if ("reset" in call) to.reset()
            strip?.let(to.strip)
            call["tip"]?.let { v -> to.tip(v.jsonArray[0].jsonPrimitive.long, tipOf(v.jsonArray), bottleOf(call)) }
        }
    }

    /** All tips (version 2) or camera frames (version 3) since the last summary, those with a trace on their own, and the steps. */
    private fun summary(): String {
        val seen = calls.filter { it.frames > 0 }
        val slow = seen.count { it.ms / it.frames > 16 }
        val out = StringBuilder("all ${unit}s          %s  over 16 ms: %.1f%%  longest $unit %.1f ms\n".format(perFrame(calls), 100.0 * slow / maxOf(1, seen.size), calls.maxOfOrNull { it.ms } ?: 0.0))
        out.append("${unit}s with a trace %s\n".format(perFrame(calls.filter { it.traced + it.motions > 0 })))
        val frames = calls.sumOf { it.frames }
        val traced = calls.sumOf { it.traced }
        val motions = calls.sumOf { it.motions }
        out.append("$frames frames, $traced of them looked at for a trace, $motions motions\n")
        fun mean(step: Int, n: Int) = "${DropTimes.STEPS[step]} %.2f".format(times.frames.sumOf { it[step] } / 1e6 / maxOf(1, n))
        out.append("mean ms per frame: ${mean(DropTimes.GONE, frames)}\n")
        out.append("mean ms per frame looked at for a trace: ${listOf(DropTimes.STILL, DropTimes.NOISE, DropTimes.SUM).joinToString { mean(it, traced) }}\n")
        out.append("mean ms per motion: ${listOf(DropTimes.SMOOTH, DropTimes.FLOW, DropTimes.WARP, DropTimes.MEDIAN).joinToString { mean(it, motions) }}\n")
        if (track) out.append("mean ms per camera frame: ${mean(DropTimes.MATCH, frames)}\n")
        calls.clear()
        times.clear()
        return out.toString()
    }

    /** "median / p95 / p99 ms per frame (tips)" */
    private fun perFrame(v: List<Call>): String {
        val s = v.filter { it.frames > 0 }.map { it.ms / it.frames }.sorted()
        if (s.isEmpty()) return "no frames"
        fun at(percent: Int) = s[minOf(s.size - 1, s.size * percent / 100)]
        return "%.2f / %.2f / %.2f ms per frame (%d ${unit}s)".format(at(50), at(95), at(99), s.size)
    }
}
