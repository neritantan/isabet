package org.isabet.app.camera

import android.os.PerformanceHintManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * One model on its own thread, fed camera frames without a backlog: a frame is
 * taken when the worker is free; with [mailbox] a frame that comes while it is
 * busy waits as the one pending frame (a newer one replaces it), without it the
 * frame is skipped. Optional ADPF hint session over the thread and the threads
 * its model creates ([init]).
 */
class FrameWorker(
    private val name: String,
    priority: Int,
    private val mailbox: Boolean,
    private val work: (CameraFrame) -> Unit,
) {
    private val exec: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread({ Process.setThreadPriority(priority); r.run() }, name)
    }
    private val busy = AtomicBoolean(false)
    private val pending = AtomicReference<CameraFrame?>(null)
    @Volatile private var closed = false
    private var hint: PerformanceHintManager.Session? = null

    /** Frames skipped because the worker was busy. */
    val skipped = AtomicLong()

    /**
     * Runs [create] on the worker's thread (models must live there) and, with
     * [hints], starts a hint session over the threads it made with [targetNs].
     */
    fun <T> init(hints: PerformanceHintManager?, targetNs: Long, create: () -> T): T = exec.submit<T> {
        val before = threadIds()
        val v = create()
        val tids = intArrayOf(Process.myTid()) + (threadIds() - before).toIntArray()
        hint = hints?.createHintSession(tids, targetNs)
        Log.i(TAG, "$name: ${tids.size} threads, hint=${hint != null}")
        v
    }.get()

    /** Offers a frame (the worker retains it itself); true when it was taken or is waiting. */
    fun offer(f: CameraFrame): Boolean {
        if (closed) return false
        if (busy.compareAndSet(false, true)) {
            start(f.retain())
            return true
        }
        if (!mailbox) {
            skipped.incrementAndGet()
            return false
        }
        pending.getAndSet(f.retain())?.let {
            it.release()
            skipped.incrementAndGet()
        }
        pull()
        return true
    }

    /** True when a frame offered now would be taken at once. */
    val free: Boolean get() = !busy.get()

    private fun start(f: CameraFrame) {
        try {
            exec.execute { runOne(f) }
        } catch (e: RejectedExecutionException) {
            f.release()
            busy.set(false)
        }
    }

    private fun runOne(f: CameraFrame) {
        try {
            if (closed) return
            val t0 = SystemClock.elapsedRealtimeNanos()
            work(f)
            hint?.reportActualWorkDuration(SystemClock.elapsedRealtimeNanos() - t0)
        } catch (e: Exception) {
            Log.e(TAG, "$name failed", e)
        } finally {
            f.release()
            busy.set(false)
            pull()
        }
    }

    /** Starts the pending frame, if any, when the worker is free. */
    private fun pull() {
        if (closed) {
            pending.getAndSet(null)?.release()
            return
        }
        if (pending.get() == null || !busy.compareAndSet(false, true)) return
        val next = pending.getAndSet(null)
        if (next == null) busy.set(false) else start(next)
    }

    /** Runs [block] on the worker's thread after the current frame (e.g. to free its model). */
    fun close(block: () -> Unit = {}) {
        closed = true
        pending.getAndSet(null)?.release()
        try {
            exec.submit(block)
        } catch (_: RejectedExecutionException) {
        }
        exec.shutdown()
        exec.awaitTermination(3, TimeUnit.SECONDS)
        hint?.close()
    }

    companion object {
        const val TAG = "IsabetWorker"

        fun threadIds(): Set<Int> =
            File("/proc/self/task").list()?.mapNotNull { it.toIntOrNull() }?.toSet() ?: emptySet()
    }
}
