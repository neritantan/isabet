package org.isabet.app

import android.util.Log
import org.isabet.core.Box
import org.isabet.core.Point
import org.isabet.core.drop.GreyStrip
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Trial mode with `--ez drop_record true`: writes what the drop finder is given,
 * in the order it gets it, to [file] (uncompressed; gzip it on the PC). The
 * format is the one DropRealStripsTest reads from $ISABET_DATA/drop_strips:
 * little endian, 'S' tNs i64, frame number, x0, y0, width, height i32, grey
 * bytes; 'T' tNs i64, tip x, y, bottle x1, y1, x2, y2 f64; 'X' the same for a tip
 * the finder did not get, because the drop thread was behind (the finder was reset
 * after such a run of tips); 'G' tNs i64, gravity x, y, z f64 (m/s^2, device axes:
 * x right, y up the screen, z out of it) before the first strip it holds for, when
 * it changed. Older recordings have no 'X' and no 'G'. The strips show a
 * face: the file stays on the phone and in $ISABET_DATA, never in the repo.
 *
 * Flushed about once a second, since a force-stop skips [close]; the reader
 * on the PC drops a cut-off last record. One writer thread; when it falls behind, records are dropped and counted
 * rather than slowing the camera or the drop thread.
 */
class StripRecorder(val file: File) {
    private val queue = ArrayBlockingQueue<Any>(256)
    private val lost = AtomicInteger()
    private var frame = 0
    private var gravity: FloatArray? = null // the last one written
    @Volatile private var open = true
    private val writer = thread(name = "isabet-strip-rec") {
        BufferedOutputStream(FileOutputStream(file), 1 shl 20).use { out ->
            var written = 0
            val head = ByteBuffer.allocate(57).order(ByteOrder.LITTLE_ENDIAN)
            while (open || queue.isNotEmpty()) {
                val r = queue.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS)
                if (r == null || ++written % 60 == 0) out.flush() // a force-stop loses at most about a second
                if (r == null) continue
                head.clear()
                when (r) {
                    is S -> {
                        head.put('S'.code.toByte()).putLong(r.s.tNs).putInt(r.n).putInt(r.s.x0).putInt(r.s.y0).putInt(r.s.width).putInt(r.s.height)
                        out.write(head.array(), 0, head.position())
                        out.write(r.s.grey)
                    }
                    is G -> {
                        head.put('G'.code.toByte()).putLong(r.tNs)
                        for (v in r.g) head.putDouble(v.toDouble())
                        out.write(head.array(), 0, head.position())
                    }
                    is T -> {
                        head.put((if (r.given) 'T' else 'X').code.toByte()).putLong(r.tNs).putDouble(r.tip.x).putDouble(r.tip.y)
                            .putDouble(r.bottle.x1).putDouble(r.bottle.y1).putDouble(r.bottle.x2).putDouble(r.bottle.y2)
                        out.write(head.array(), 0, head.position())
                    }
                }
            }
        }
        Log.i(GuidanceActivity.DROP_TAG, "strip recording closed: ${file.name}, ${file.length() / 1_000_000} MB, lost ${lost.get()} records")
    }

    private class S(val s: GreyStrip, val n: Int)
    private class G(val tNs: Long, val g: FloatArray)
    private class T(val tNs: Long, val tip: Point, val bottle: Box, val given: Boolean)

    /**
     * The strip just given to the finder, on the thread that gives it, or one it will not get
     * because the drop thread is behind (not copied: strips are not changed after cut).
     * [g] is the gravity sensor's newest value, x, y, z: a new array for each reading, NaN before the first.
     */
    @Synchronized
    fun strip(s: GreyStrip, g: FloatArray) {
        if (g !== gravity && !g[0].isNaN()) {
            if (queue.offer(G(s.tNs, g))) gravity = g else lost.incrementAndGet()
        }
        if (!queue.offer(S(s, frame++))) lost.incrementAndGet()
    }

    /** Drop thread: the tip just given to the finder. */
    fun tip(tNs: Long, tip: Point, bottle: Box) {
        if (!queue.offer(T(tNs, tip, bottle, given = true))) lost.incrementAndGet()
    }

    /** uc thread: a tip the finder will not get, the drop thread being behind. */
    fun skipped(tNs: Long, tip: Point, bottle: Box) {
        if (!queue.offer(T(tNs, tip, bottle, given = false))) lost.incrementAndGet()
    }

    fun close() {
        open = false
        writer.join(5000)
    }
}
