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
