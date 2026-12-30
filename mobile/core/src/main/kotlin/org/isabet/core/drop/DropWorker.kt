package org.isabet.core.drop

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * The drop finder's own thread. Work runs on it in order.
 *
 * - **Behind:** when [maxWaiting] items wait already, all of them and the new one
 *   are given to [skipped] instead, and [reset] runs next: starting afresh is
 *   better than deciding late.
 * - **Broken:** an error in any of the work goes to [failed] and not to the
 *   thread, where it would close the app. Nothing more runs until [newSession].
 *   The same for what the caller has to do first on its own thread ([here]).
 */
class DropWorker<T : Any>(
    private val maxWaiting: Int,
    private val work: (T) -> Unit,
    private val reset: () -> Unit,
    /** On the caller's thread, in the order the items came. */
    private val skipped: (T) -> Unit,
    /** On the thread where it happened. */
    private val failed: (Throwable) -> Unit,
) {
    private inner class Item(val value: T) : Runnable {
        override fun run() = guarded { work(value) }
    }

    /** Work beside the items: it does not make the thread behind, but is skipped with them. */
    private inner class Beside(val skipped: () -> Unit, val block: () -> Unit) : Runnable {
        override fun run() = guarded(block)
    }

    /** Work after [close] is dropped. */
    private val executor = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, LinkedBlockingQueue(), ThreadPoolExecutor.DiscardPolicy())

    /** False from an error until the next session: no use cutting strips meanwhile. */
    @Volatile
    var working = true
        private set

    /** Hands over an item; false when the thread is behind and the waiting ones were skipped. */
    fun offer(value: T): Boolean {
        if (!working) return true
        if (executor.queue.count { it is DropWorker<*>.Item } < maxWaiting) {
            executor.execute(Item(value))
            return true
        }
        skipWaiting()
        skipped(value)
        reset()
        return false
    }

    /**
     * Hands over work that belongs to a camera frame, in order with the items. When the
     * thread is behind it is skipped with them: [skipped] runs instead, on the thread that
     * finds that out. False: so much of it waits ([MOST_BESIDE]) that this happened now.
     */
    fun beside(skipped: () -> Unit = {}, block: () -> Unit): Boolean {
        if (!working) return true
        if (executor.queue.size < MOST_BESIDE) {
            executor.execute(Beside(skipped, block))
            return true
        }
        skipWaiting()
        skipped()
        reset()
        return false
    }

    private fun skipWaiting() {
        val waiting = ArrayList<Runnable>()
        executor.queue.drainTo(waiting)
        for (w in waiting) when (w) {
            is DropWorker<*>.Item -> @Suppress("UNCHECKED_CAST") skipped(w.value as T)
            is DropWorker<*>.Beside -> w.skipped()
        }
    }

    /** Runs [block] after the work that waits. */
    fun run(block: () -> Unit) = executor.execute { guarded(block) }

    /** Runs [block] now, on the caller's thread: an error there must not stop the camera or the session either. */
    fun here(block: () -> Unit) = guarded(block)

    /** Runs the reset after the work that waits. */
    fun reset() = run(reset)

    /** A new session: starts afresh, also after an error. */
    fun newSession() {
        executor.execute { working = true }
        reset()
    }

    fun close() {
        executor.shutdownNow()
    }

    companion object {
        /** Camera frames, 1 s of them: each holds a strip. */
        const val MOST_BESIDE = 60
    }

    private fun guarded(block: () -> Unit) {
        if (!working) return
        try {
            block()
        } catch (e: Throwable) { // also what a native library throws; the button does not need the finder
            working = false
            failed(e)
        }
    }
}
