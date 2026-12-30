package org.isabet.core.drop

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class DropWorkerTest {
    private val log = CopyOnWriteArrayList<String>()
    private val started = CountDownLatch(1)
    private val go = CountDownLatch(1)
    private val worker = DropWorker<Int>(
        3,
        work = {
            if (it == HOLD) {
                started.countDown()
                go.await(5, TimeUnit.SECONDS)
            }
            if (it < 0) throw UnsatisfiedLinkError("broken")
            log.add("work $it")
        },
        reset = { log.add("reset") },
        skipped = { log.add("skipped $it") },
        failed = { log.add("failed ${it.message}") },
    )

    @AfterEach
    fun close() = worker.close()

    /** Waits until everything handed over so far has run. */
    private fun settle() {
        val done = CountDownLatch(1)
        worker.newSession()
        worker.run { done.countDown() }
        assertTrue(done.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun `behind - the waiting items and the new one are skipped in order, then a reset`() {
        worker.offer(HOLD)
        started.await(5, TimeUnit.SECONDS)
        assertEquals(listOf(true, true, true, false), (1..4).map { worker.offer(it) })
        go.countDown()
        worker.offer(5)
        settle()
        assertEquals(listOf("skipped 1", "skipped 2", "skipped 3", "skipped 4", "work $HOLD", "reset", "work 5", "reset"), log)
    }

    @Test
    fun `work beside the items runs in order with them and is skipped with them`() {
        fun strip(n: Int) = worker.beside({ log.add("skipped strip $n") }) { log.add("strip $n") }
        worker.offer(HOLD)
        started.await(5, TimeUnit.SECONDS)
        repeat(4) { strip(it) } // does not make the thread behind
        assertEquals(listOf(true, true, true), (1..3).map { worker.offer(it) })
        strip(4)
        assertFalse(worker.offer(4))
        strip(5)
        worker.offer(5)
        go.countDown()
        settle()
        val skipped = List(4) { "skipped strip $it" } + listOf("skipped 1", "skipped 2", "skipped 3", "skipped strip 4", "skipped 4")
        assertEquals(skipped + listOf("work $HOLD", "reset", "strip 5", "work 5", "reset"), log)
    }

    @Test
    fun `an error on the caller's thread does not reach it and turns the work off until the next session`() {
        worker.here { throw IllegalStateException("cut") }
        assertFalse(worker.working)
        worker.here { log.add("not run") }
        worker.offer(1)
        settle()
        assertTrue(worker.working)
        worker.here { log.add("here") }
        assertEquals(listOf("failed cut", "reset", "here"), log)
    }

    @Test
    fun `too much work beside the items is skipped too`() {
        worker.offer(HOLD)
        started.await(5, TimeUnit.SECONDS)
        val taken = (0..DropWorker.MOST_BESIDE).map { worker.beside({ log.add("skipped") }) { log.add("strip") } }
        assertEquals(List(DropWorker.MOST_BESIDE) { true } + false, taken)
        go.countDown()
        settle()
        assertEquals(List(DropWorker.MOST_BESIDE + 1) { "skipped" } + listOf("work $HOLD", "reset", "reset"), log)
    }

    @Test
    fun `other work that waits does not make the thread behind`() {
        worker.offer(HOLD)
        started.await(5, TimeUnit.SECONDS)
        repeat(5) { worker.run { log.add("timer") } }
        assertEquals(listOf(true, true, true, false), (1..4).map { worker.offer(it) })
        go.countDown()
        settle()
    }

    @Test
    fun `an error is reported once, nothing more runs, and the next session works again`() {
        worker.offer(1)
        worker.offer(-1)
        worker.offer(2)
        worker.reset()
        val deadline = System.nanoTime() + 5_000_000_000
        while (worker.working && System.nanoTime() < deadline) Thread.sleep(1)
        assertFalse(worker.working)
        assertTrue(worker.offer(3))
        settle()
        assertTrue(worker.working)
        worker.offer(4)
        settle()
        assertEquals(listOf("work 1", "failed broken", "reset", "work 4", "reset"), log)
    }

    @Test
    fun `an error in other work on the thread counts too`() {
        worker.run { error("no library") }
        worker.offer(1)
        settle()
        assertEquals(listOf("failed no library", "reset"), log)
    }

    private companion object {
        const val HOLD = 100
    }
}
