package org.isabet.app

import android.os.Bundle
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.ComponentActivity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.isabet.core.Box
import org.isabet.core.Point
import org.isabet.core.drop.Background
import org.isabet.core.drop.DropFinder
import org.isabet.core.drop.DropFound
import org.isabet.core.drop.DropTimes
import org.isabet.core.drop.GreyStrip
import org.isabet.core.drop.KotlinBackground
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Modern debug and device builds only: the drop finder's two image steps
 * ([KotlinBackground], [OpenCvBackground]) next to each other on the phone,
 * without the camera.
 *
 *     adb push drop_fixture.json /sdcard/Android/data/org.isabet.app.modern/files/bench/
 *     adb shell am start -n org.isabet.app.modern/org.isabet.app.DropBenchActivity \
 *         --ei seconds 60 --ei load 0 --es name run1
 *
 * 1. **live**, once per path for `seconds`: replays the drawn strips of
 *    drop_fixture.json (no person in them; drawn once at the start) at their own
 *    60 fps timing: strips from one thread as the camera would, tips on one drop
 *    thread as GuidanceActivity does, the finder reset between cases as when
 *    AIMING starts again. This gives the times to compare with a session.
 *    `--ei seconds 0` leaves it out.
 * 2. **compare**: both paths get the same strips and tips, one after the other on
 *    one thread, as fast as they go and with nothing skipped: the drawn cases,
 *    then every recording of trial mode (`--ez drop_record true`) that is on the
 *    phone, files/drop_strips and files/bench (NAME.bin or .bin.gz). Decisions
 *    must be the same.
 *
 * `load` threads spin meanwhile, standing in for the tip models. Writes to bench/:
 * NAME.summary.txt (times and decisions side by side, also in the log under
 * IsabetDrop), NAME.compare.csv (every tip of 2.) and per path of 1.
 * NAME.PATH.frames.csv (ns per step of every frame looked at), .tips.csv (per
 * tip: work, frames, fit, GCs during it, CPU), .gc.txt (ART's GC counters before
 * and after) and .late.csv (1 ms ticks more than 2 ms late, and whether a GC ran
 * meanwhile). Ends with "bench done" in the log.
 */
class DropBenchActivity : ComponentActivity() {
    @Volatile private var stop = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val text = TextView(this).apply { text = "drop bench running"; textSize = 20f }
        setContentView(text)
        val seconds = intent.getIntExtra("seconds", 60)
        val load = intent.getIntExtra("load", 0)
        val name = intent.getStringExtra("name") ?: "bench"
        val dir = File(getExternalFilesDir(null), "bench")
        thread(name = "isabet-bench") {
            val msg = try {
                run(File(dir, "drop_fixture.json"), dir, name, seconds, load)
            } catch (e: Exception) {
                Log.e(TAG, "bench failed", e)
                "bench failed: $e"
            }
            Log.i(TAG, msg)
            runOnUiThread { text.text = msg }
        }
    }

    override fun onDestroy() {
        stop = true
        super.onDestroy()
    }

    /** The fixture's cases that run at 45 fps or more, with their strips. */
    private class Drawn(val calls: List<JsonObject>, val name: String) {
        // every strip drawn once, so the bench's own drawing neither costs CPU nor allocates while it runs
        val grey = calls.map { call ->
            call["strip"]?.let { s ->
                val (_, x0, y0) = s.jsonArray.map { it.jsonPrimitive.long }
                draw(GreyStrip.WIDTH, GreyStrip.HEIGHT, x0.toInt(), y0.toInt(), call)
            }
        }
    }

    private fun run(fixture: File, dir: File, name: String, seconds: Int, load: Int): String {
        val cases = Json.parseToJsonElement(fixture.readText()).jsonObject.getValue("cases").jsonArray
            .map { it.jsonObject }
            .filter { it.getValue("min_fps").jsonPrimitive.double >= 45.0 && !it.getValue("name").jsonPrimitive.content.startsWith("30 fps") }
            .map { c -> Drawn(c.getValue("calls").jsonArray.map { it.jsonObject }, c.getValue("name").jsonPrimitive.content) }
        val spinners = List(load) {
            thread(name = "isabet-load-$it") {
                var x = 1L
                while (!stop) x = x * 6364136223846793005L + 1
                if (x == 42L) Log.i(TAG, "")
            }
        }
        val out = StringBuilder("bench $name seconds=$seconds load=$load\n")
        if (OpenCvBackground.orKotlin() !is OpenCvBackground) out.append("OPENCV DID NOT LOAD: both paths below are the Kotlin code\n")
        if (seconds > 0) {
            out.append("\nlive, drawn strips at 60 fps, ms per frame looked at (median / p95)\n")
            for ((path, make) in PATHS) if (!stop) out.append(live(cases, dir, "$name.$path", path, make, seconds))
        }
        if (!stop) out.append(compare(cases, dir, name))
        stop = true
        spinners.forEach { it.join() }
        dir.mkdirs()
        File(dir, "$name.summary.txt").writeText(out.toString())
        out.lines().forEach { Log.i(TAG, it) }
        return "bench done name=$name\n$out"
    }

    /** Both paths on the same strips and tips; see the class comment. */
    private fun compare(cases: List<Drawn>, dir: File, name: String): String {
        val finders = PATHS.map { (_, make) -> DropFinder(background = make).also { it.prepare() } }
        val times = finders.map { f -> DropTimes().also { f.times = it } }
        val csv = StringBuilder("source,t_ms,frames,kotlin_us,opencv_us,kotlin_drop,opencv_drop,same\n")
        val out = StringBuilder("\ncompare, same strips one after the other, ms per frame looked at (median / p95)\n")
        out.append("%-34s %7s %15s %15s %6s %6s %9s\n".format("source", "frames", "kotlin", "opencv", "kotlin", "opencv", "different"))
        var differ = 0
        var turn = 0

        fun source(label: String, feed: (onStrip: (GreyStrip) -> Unit, onTip: (Long, Point, Box) -> Unit) -> Unit) {
            finders.forEach { it.reset() }
            times.forEach { it.clear() }
            val drops = IntArray(2)
            var wrong = 0
            feed({ s -> finders.forEach { it.onStrip(s) } }) { t, tip, bottle ->
                if (stop) return@feed
                val got = arrayOfNulls<DropFound>(2)
                val us = LongArray(2)
                turn++
                for (k in 0..1) { // take turns at going first
                    val i = (k + turn) % 2
                    val t0 = System.nanoTime()
                    got[i] = finders[i].onTip(t, tip, bottle)
                    us[i] = (System.nanoTime() - t0) / 1000
                    if (got[i] != null) drops[i]++
                }
                val same = same(got[0], got[1])
                if (!same) wrong++
                if (finders[0].framesLooked > 0 || !same) {
                    csv.append("%s,%.1f,%d,%d,%d,%s,%s,%b\n".format(label, t / 1e6, finders[0].framesLooked, us[0], us[1], text(got[0]), text(got[1]), same))
                }
            }
            differ += wrong
            val ms = times.map { t -> t.frames.map { it.sum() / 1e6 } }
            out.append("%-34s %7d %15s %15s %6d %6d %9d\n".format(label.take(34), ms[0].size, spread(ms[0]), spread(ms[1]), drops[0], drops[1], wrong))
        }

        for (c in cases) source("drawn: " + c.name.replace(',', ' ')) { onStrip, onTip ->
            c.calls.forEachIndexed { k, call ->
                call["strip"]?.let { s ->
                    val (t, x0, y0) = s.jsonArray.map { it.jsonPrimitive.long }
                    onStrip(GreyStrip(t, x0.toInt(), y0.toInt(), GreyStrip.WIDTH, GreyStrip.HEIGHT, c.grey[k]!!))
                }
                call["tip"]?.let { v -> onTip(v.jsonArray[0].jsonPrimitive.long, tipOf(v.jsonArray), bottleOf(call)) }
            }
        }
        val recordings = listOf(getExternalFilesDir("drop_strips"), dir).flatMap { d ->
            d?.listFiles { f -> f.name.endsWith(".bin") || f.name.endsWith(".bin.gz") }.orEmpty().sorted()
        }
        for (f in recordings) if (!stop) {
            Log.i(TAG, "bench: comparing on ${f.name}")
            source(f.name) { onStrip, onTip -> StripReader.read(f, onStrip, onTip) }
        }
        out.append(if (stop) "STOPPED EARLY\n" else if (differ == 0) "same decisions everywhere\n" else "DIFFERENT DECISIONS: $differ, see $name.compare.csv\n")
        dir.mkdirs()
        File(dir, "$name.compare.csv").writeText(csv.toString())
        return out.toString()
    }

    /** The same fall: same frames and spots, start within 1 ms (as DropFixtureTest). */
    private fun same(a: DropFound?, b: DropFound?) = if (a == null || b == null) {
        a == b
    } else {
        a.firstNs == b.firstNs && a.lastNs == b.lastNs && a.spots == b.spots && kotlin.math.abs(a.releaseNs - b.releaseNs) <= 1_000_000
    }

    private fun text(d: DropFound?) = d?.let { "%.1f-%.1f ms %d spots".format(it.firstNs / 1e6, it.lastNs / 1e6, it.spots) } ?: ""

    /** Replays the drawn strips in real time through one path; see the class comment. */
    private fun live(cases: List<Drawn>, dir: File, name: String, path: String, make: () -> Background, seconds: Int): String {
        var stop = false
        val finder = DropFinder(background = make)
        val times = DropTimes()
        finder.times = times
        val drop = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, LinkedBlockingQueue(), ThreadPoolExecutor.DiscardPolicy())
        drop.submit { finder.prepare() }.get() // as GuidanceActivity, before the first strip
        val start0 = SystemClock.elapsedRealtimeNanos()
        val tips = StringBuilder("t_ms,work_us,frames,fit_us,gc_during,cpu,queue\n")
        // a 1 ms ticker: a late tick while a GC ran is (at most) that GC's pause, as any thread sees it
        val late = StringBuilder("t_ms,late_us,gc\n")
        val ticker = thread(name = "isabet-ticker", priority = Thread.MAX_PRIORITY) {
            var g = gcCount()
            var t = System.nanoTime()
            while (!stop && !this.stop) {
                Thread.sleep(1)
                val now = System.nanoTime()
                val g1 = gcCount()
                val over = now - t - 1_000_000
                if (over > 2_000_000) late.append("%.1f,%d,%d\n".format((SystemClock.elapsedRealtimeNanos() - start0) / 1e6, over / 1000, g1 - g))
                g = g1
                t = now
            }
        }
        val gc0 = gcStats()
        val start = start0
        val end = start + seconds * 1_000_000_000L
        var base = start // where the case's first strip lands
        var found = 0
        var emptied = 0
        while (!this.stop && SystemClock.elapsedRealtimeNanos() < end) for (c in cases) {
            if (this.stop || SystemClock.elapsedRealtimeNanos() >= end) break
            drop.execute { finder.reset() }
            val calls = c.calls
            val t0 = calls.first { "strip" in it }.getValue("strip").jsonArray[0].jsonPrimitive.long
            var last = base
            for ((k, call) in calls.withIndex()) {
                call["strip"]?.let { s ->
                    val (t, x0, y0) = s.jsonArray.map { it.jsonPrimitive.long }
                    val at = base + (t - t0)
                    val wait = at - SystemClock.elapsedRealtimeNanos()
                    if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
                    val grey = c.grey[k]!!.copyOf() // GreyStrip.cut copies too
                    finder.onStrip(GreyStrip(at, x0.toInt(), y0.toInt(), GreyStrip.WIDTH, GreyStrip.HEIGHT, grey))
                    last = at
                }
                call["tip"]?.let { v ->
                    val t = base + (v.jsonArray[0].jsonPrimitive.long - t0)
                    val tip = tipOf(v.jsonArray)
                    val bottle = bottleOf(call)
                    if (drop.queue.size >= GuidanceActivity.DROP_MAX_WAITING) {
                        drop.queue.clear()
                        drop.execute { finder.reset() }
                        emptied++
                    } else {
                        val q = drop.queue.size
                        drop.execute {
                            val g0 = gcCount()
                            val fits = times.fits.size
                            val w0 = System.nanoTime()
                            if (finder.onTip(t, tip, bottle) != null) found++
                            val w = System.nanoTime() - w0
                            val fit = if (times.fits.size > fits) times.fits.last() else 0L
                            tips.append("%.1f,%d,%d,%d,%d,%d,%d\n".format(
                                (t - start) / 1e6, w / 1000, finder.framesLooked, fit / 1000, gcCount() - g0, cpu(), q,
                            ))
                        }
                    }
                }
            }
            base = last + 16_666_667L * 3 // a short gap, then the next case
        }
        stop = true
        drop.shutdown()
        drop.awaitTermination(5, TimeUnit.SECONDS)
        ticker.join()
        val gc1 = gcStats()
        dir.mkdirs()
        File(dir, "$name.tips.csv").writeText(tips.toString())
        File(dir, "$name.late.csv").writeText(late.toString())
        File(dir, "$name.frames.csv").writeText(
            buildString {
                append(DropTimes.STEPS.joinToString(",", postfix = "\n") { "${it}_ns" })
                for (f in times.frames) append(f.joinToString(",", postfix = "\n"))
            },
        )
        File(dir, "$name.gc.txt").writeText(gc0.keys.joinToString("\n") { "$it ${gc0[it]} ${gc1[it]}" } + "\n")
        val steps = DropTimes.STEPS.indices.joinToString("  ") { i -> DropTimes.STEPS[i] + " " + spread(times.frames.map { it[i] / 1e6 }) }
        val ms = times.frames.map { it.sum() / 1e6 }
        return "%-7s frames %d  all %s  | %s  | over 16 ms: %.1f%%  drops %d  queue emptied %d\n".format(
            path, ms.size, spread(ms), steps, 100.0 * ms.count { it > 16.0 } / maxOf(1, ms.size), found, emptied,
        )
    }

    /** "median / p95" */
    private fun spread(v: List<Double>): String {
        if (v.isEmpty()) return "-"
        val s = v.sorted()
        return "%.2f / %.2f".format(s[s.size / 2], s[minOf(s.size - 1, s.size * 95 / 100)])
    }

    private fun gcCount() = Debug.getRuntimeStat("art.gc.gc-count")?.toLongOrNull() ?: -1

    private fun gcStats() = listOf(
        "art.gc.gc-count", "art.gc.gc-time", "art.gc.bytes-allocated", "art.gc.bytes-freed",
        "art.gc.blocking-gc-count", "art.gc.blocking-gc-time",
    ).associateWith { Debug.getRuntimeStat(it) ?: "?" }

    /** The CPU this thread last ran on (field 39 of /proc/thread-self/stat). */
    private fun cpu(): Int = try {
        val s = File("/proc/self/task/${Process.myTid()}/stat").readText()
        s.substring(s.lastIndexOf(')') + 2).split(' ')[36].toInt()
    } catch (e: Exception) {
        -1
    }

    internal companion object {
        const val TAG = GuidanceActivity.DROP_TAG

        val PATHS: List<Pair<String, () -> Background>> = listOf("kotlin" to ::KotlinBackground, "opencv" to OpenCvBackground::orKotlin)

        /** A fixture call's tip, [t, x, y], and its bottle box. */
        fun tipOf(v: JsonArray) = Point(v[1].jsonPrimitive.double, v[2].jsonPrimitive.double)

        fun bottleOf(call: JsonObject): Box {
            val (x1, y1, x2, y2) = call.getValue("bottle").jsonArray.map { it.jsonPrimitive.double }
            return Box(x1, y1, x2, y2, 1.0, "bottle")
        }

        fun tri(v: Int, p: Int) = kotlin.math.abs(Math.floorMod(v, 2 * p) - p)

        /** The same picture as `draw` in tools/make_drop_fixture.py (and Drawing.kt in :core's tests). */
        fun draw(w: Int, h: Int, x0: Int, y0: Int, scene: JsonObject): ByteArray {
            val (sx, sy) = scene.getValue("shift").jsonArray.map { it.jsonPrimitive.int }
            val lean = scene.getValue("lean").jsonPrimitive.int
            val shapes = scene.getValue("shapes").jsonArray.map { s -> s.jsonArray.map { it.jsonPrimitive.long } }
            val bottle = scene["paint"]?.jsonArray?.map { it.jsonPrimitive.long }
            return ByteArray(w * h) { i ->
                val x = x0 + i % w
                val y = y0 + i / w
                val a = x + sx + (y * lean shr 8)
                val b = y + sy
                var v = 90 + tri((a * 5 + b * 3) shr 2, 40) + tri((a * 2 - b * 7) shr 3, 24)
                v += (((a shr 1) * 7919 + (b shr 1) * 104729) shr 3) and 3
                for ((cx, cy, rx, ry, level) in shapes) {
                    val dx = (x * 16 - cx) * ry
                    val dy = (y * 16 - cy) * rx
                    if (dx * dx + dy * dy <= rx * ry * rx * ry) v += level.toInt()
                }
                (bottle?.let { bottle(x, y, it) } ?: v.coerceIn(0, 255)).toByte()
            }
        }

        /** The bottle's grey at (x, y), as `paint_bottle` in tools/make_track_fixture.py (and Drawing.kt); null beside it. */
        private fun bottle(x: Int, y: Int, paint: List<Long>): Int? {
            val (cx, cy, mm) = paint
            val up = (cy - y * 16) * 16
            val side = (x * 16 - cx) * 16
            val body = up > 6 * mm && up < 40 * mm && kotlin.math.abs(side) * 10 < minOf(60 * mm, 24 * mm + 4 * (up - 6 * mm))
            if (!body) return null
            val ring = up * 2 > 24 * mm && up * 2 < 27 * mm
            return (150 - Math.floorDiv(side * 6, mm) - if (ring) 70 else 0).coerceIn(0, 255).toInt()
        }

        /** Whether [strip] has the CRC-32 the fixture's [call] gives; true when it gives none. */
        fun asInFile(call: JsonObject, strip: ByteArray): Boolean {
            val want = call["crc"]?.jsonPrimitive?.long ?: return true
            return java.util.zip.CRC32().apply { update(strip) }.value == want
        }
    }
}
