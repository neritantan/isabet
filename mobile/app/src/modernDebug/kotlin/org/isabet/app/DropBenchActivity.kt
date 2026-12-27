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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.isabet.core.Box
import org.isabet.core.Point
import org.isabet.core.drop.DropFinder
import org.isabet.core.drop.DropTimes
import org.isabet.core.drop.GreyStrip
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Modern debug and device builds only: the drop finder's cost on the phone,
 * without the camera. Replays the drawn strips of drop_fixture.json (no person
 * in them; drawn once at the start) at their own 60 fps timing: strips from one thread as the camera
 * would, tips on one drop thread as GuidanceActivity does, the finder reset
 * between cases as when AIMING starts again.
 *
 *     adb push drop_fixture.json /sdcard/Android/data/org.isabet.app.modern/files/bench/
 *     adb shell am start -n org.isabet.app.modern/org.isabet.app.DropBenchActivity \
 *         --ei seconds 60 --ei load 0 --es name run1
 *
 * `load` threads spin meanwhile, standing in for the tip models. Writes
 * bench/NAME.frames.csv (ns per step of every frame looked at), NAME.tips.csv
 * (per tip: work, frames, fit, GCs during it, CPU) and NAME.gc.txt (ART's GC
 * counters before and after), NAME.late.csv (1 ms ticks more than 2 ms late,
 * and whether a GC ran meanwhile); logs "bench done" under IsabetDrop.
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

    private fun run(fixture: File, dir: File, name: String, seconds: Int, load: Int): String {
        val cases = Json.parseToJsonElement(fixture.readText()).jsonObject.getValue("cases").jsonArray
            .map { it.jsonObject }
            .filter { it.getValue("min_fps").jsonPrimitive.double >= 45.0 && !it.getValue("name").jsonPrimitive.content.startsWith("30 fps") }
        // every strip drawn once, so the bench's own drawing neither costs CPU nor allocates while it runs
        val drawn = cases.map { c ->
            c.getValue("calls").jsonArray.map { it.jsonObject }.map { call ->
                call["strip"]?.let { s ->
                    val (_, x0, y0) = s.jsonArray.map { it.jsonPrimitive.long }
                    draw(GreyStrip.WIDTH, GreyStrip.HEIGHT, x0.toInt(), y0.toInt(), call)
                }
            }
        }
        val finder = DropFinder()
        val times = DropTimes()
        finder.times = times
        val drop = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, LinkedBlockingQueue(), ThreadPoolExecutor.DiscardPolicy())
        val start0 = SystemClock.elapsedRealtimeNanos()
        val tips = StringBuilder("t_ms,work_us,frames,fit_us,gc_during,cpu,queue\n")
        val spinners = List(load) {
            thread(name = "isabet-load-$it") {
                var x = 1L
                while (!stop) x = x * 6364136223846793005L + 1
                if (x == 42L) Log.i(TAG, "")
            }
        }
        // a 1 ms ticker: a late tick while a GC ran is (at most) that GC's pause, as any thread sees it
        val late = StringBuilder("t_ms,late_us,gc\n")
        val ticker = thread(name = "isabet-ticker", priority = Thread.MAX_PRIORITY) {
            var g = gcCount()
            var t = System.nanoTime()
            while (!stop) {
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
        while (!stop && SystemClock.elapsedRealtimeNanos() < end) for ((ci, c) in cases.withIndex()) {
            if (stop || SystemClock.elapsedRealtimeNanos() >= end) break
            drop.execute { finder.reset() }
            val calls = c.getValue("calls").jsonArray.map { it.jsonObject }
            val t0 = calls.first { "strip" in it }.getValue("strip").jsonArray[0].jsonPrimitive.long
            var last = base
            for ((k, call) in calls.withIndex()) {
                call["strip"]?.let { s ->
                    val (t, x0, y0) = s.jsonArray.map { it.jsonPrimitive.long }
                    val at = base + (t - t0)
                    val wait = at - SystemClock.elapsedRealtimeNanos()
                    if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
                    val grey = drawn[ci][k]!!.copyOf() // GreyStrip.cut copies too
                    finder.onStrip(GreyStrip(at, x0.toInt(), y0.toInt(), GreyStrip.WIDTH, GreyStrip.HEIGHT, grey))
                    last = at
                }
                call["tip"]?.let { v ->
                    val t = base + (v.jsonArray[0].jsonPrimitive.long - t0)
                    val tip = Point(v.jsonArray[1].jsonPrimitive.double, v.jsonArray[2].jsonPrimitive.double)
                    val (x1, y1, x2, y2) = call.getValue("bottle").jsonArray.map { it.jsonPrimitive.double }
                    val bottle = Box(x1, y1, x2, y2, 1.0, "bottle")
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
        spinners.forEach { it.join() }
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
        return "bench done name=$name seconds=$seconds load=$load frames=${times.frames.size} found=$found queue_emptied=$emptied"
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

    private companion object {
        const val TAG = GuidanceActivity.DROP_TAG

        fun tri(v: Int, p: Int) = kotlin.math.abs(Math.floorMod(v, 2 * p) - p)

        /** The same picture as `draw` in tools/make_drop_fixture.py (and DropFixtureTest). */
        fun draw(w: Int, h: Int, x0: Int, y0: Int, scene: JsonObject): ByteArray {
            val (sx, sy) = scene.getValue("shift").jsonArray.map { it.jsonPrimitive.int }
            val lean = scene.getValue("lean").jsonPrimitive.int
            val shapes = scene.getValue("shapes").jsonArray.map { s -> s.jsonArray.map { it.jsonPrimitive.long } }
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
                v.coerceIn(0, 255).toByte()
            }
        }
    }
}
