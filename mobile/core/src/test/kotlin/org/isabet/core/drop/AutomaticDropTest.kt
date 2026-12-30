package org.isabet.core.drop

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.isabet.core.GuidanceState
import org.isabet.core.Point
import org.isabet.core.Sb
import org.isabet.core.drop.TrackFixtureTest.Companion.bottle
import org.isabet.core.drop.TrackFixtureTest.Companion.drawn
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The automatic path with version 3 ([TrackedGoneFinder]) in it, as the app has it when
 * AUTOMATIC_DROP is on: drawn strips and tips, the finder, [DropGate], the real state
 * machine. The drop in the drawings is let go 484 ms after their start.
 */
class AutomaticDropTest {
    /** What the finder is given, with the camera's time since the start of the drawing, ms. */
    private class Given(val ms: Long, val strip: GreyStrip?, val tip: DropTip?)
    private class DropTip(val tNs: Long, val tip: Point, val call: JsonObject)

    private fun given(name: String): List<Given> {
        val case = TrackFixtureTest.cases().first { it.name == name }.payload
        var ms = 0L
        return case.getValue("calls").jsonArray.map { it.jsonObject }.mapNotNull { call ->
            val strip = if ("strip" in call) drawn(call) else null
            strip?.let { ms = (it.tNs - START) / MS }
            val tip = call["tip"]?.let { v -> DropTip(v.jsonArray[0].jsonPrimitive.long, v.numbers().let { Point(it[1], it[2]) }, call) }
            if (strip == null && tip == null) null else Given(ms, strip, tip)
        }
    }

    private class Played(val session: DropSession, val reports: List<DropGone>, val stateAtReport: List<GuidanceState>)

    /**
     * An aiming session in which the drawing [name] is what the camera sees, and 2 s more.
     * [press]: the button, ms after the start of the drawing. [noFaceBefore]: no face from so
     * long before the start on. [late]: the drop thread is so far behind, ms.
     */
    private fun play(name: String, press: Long? = null, noFaceBefore: Long? = null, late: Long = 0): Played {
        val s = DropSession()
        s.aim()
        noFaceBefore?.let { s.frames(it, face = false) }
        val start = s.t
        val finder = TrackedGoneFinder(clock = { 0L })
        val reports = ArrayList<DropGone>()
        val states = ArrayList<GuidanceState>()
        val waiting = ArrayDeque<Pair<Long, DropGone>>() // since when
        val given = ArrayDeque(given(name))
        var aiming = true
        while (s.t - start < 3000) {
            val now = s.t - start
            // the camera and the drop thread, up to now
            while (aiming && given.isNotEmpty() && given.first().ms <= now) {
                val g = given.removeFirst()
                g.strip?.let { strip -> finder.offer(strip)().mapTo(waiting) { g.ms to it } }
                g.tip?.let { t -> finder.onTip(t.tNs, t.tip, t.call.bottle()).mapTo(waiting) { g.ms to it } }
            }
            while (waiting.isNotEmpty() && waiting.first().first + late <= now) {
                val d = waiting.removeFirst().second
                reports.add(d)
                states.add(s.machine.state)
                s.camera(ago = now - (d.releaseNs - START) / MS)
            }
            if (press != null && now - press in 0 until Sb.DT) s.button()
            s.frames(Sb.DT, face = noFaceBefore == null)
            if (aiming && s.machine.state != GuidanceState.AIMING) { // setAiming(false) in the app
                aiming = false
                finder.flush().mapTo(waiting) { s.t - start to it }
                finder.reset()
            }
        }
        return Played(s, reports, states)
    }

    @Test
    fun `a report of version 3 becomes one DROP`() {
        for (name in listOf("every tip, the hand moves", "no tip for a while", "no tip again", "the bottle leaves after the drop")) {
            val p = play(name)
            assertEquals(1, p.reports.size, name)
            assertEquals(1, p.session.machine.result().dropCount, name)
            assertEquals(GuidanceState.EYE_CLOSED, p.session.machine.state, name)
        }
    }

    @Test
    fun `what version 3 stops or does not see becomes no DROP`() {
        for (name in listOf("no tip for a while, drawn back", "the tip jumps", "bigger after the drop", "the bottle moves across the picture")) {
            val p = play(name)
            assertEquals(0, p.reports.size, name)
            assertEquals(0, p.session.machine.result().dropCount, name)
            assertEquals(GuidanceState.AIMING, p.session.machine.state, name)
        }
    }

    @Test
    fun `the button on the drop version 3 reports, before or after it, counts once`() {
        // just before the drop, before the report, with it and after it
        for (press in listOf(400L, 700L, 800L, 900L, 1300L)) {
            val p = play("no tip for a while", press)
            assertEquals(1, p.session.machine.result().dropCount, "pressed at $press ms")
            if (press >= 700) assertEquals(1, p.reports.size, "the camera reports it too, pressed at $press ms")
        }
        // late by so much that the press comes first and the session has gone on
        for (press in listOf(700L, 900L)) {
            val p = play("no tip for a while", press, late = 700)
            assertEquals(1, p.reports.size)
            assertTrue(p.stateAtReport.single() != GuidanceState.AIMING)
            assertEquals(1, p.session.machine.result().dropCount, "pressed at $press ms, reported late")
        }
    }

    @Test
    fun `reported late, back in SETUP, it counts once, also without a face and with the button`() {
        for (press in listOf(null, 1200L, 1700L)) {
            // the face is lost 0.3 s before the start: SETUP comes 0.2 s after the drop, the report 0.9 s later
            val p = play("no tip for a while", press, noFaceBefore = 300, late = 900)
            assertEquals(1, p.reports.size)
            if (press != 1200L) assertEquals(listOf(GuidanceState.SETUP), p.stateAtReport)
            assertEquals("left" to 1, p.session.machine.result().let { it.eye to it.dropCount }, "pressed at $press ms")
            assertEquals(GuidanceState.EYE_CLOSED, p.session.machine.state)
        }
    }

    @Test
    fun `still open when AIMING ends, it is decided then and counts in SETUP`() {
        val p = play("no tip for a while", noFaceBefore = 300)
        assertEquals(listOf(GuidanceState.SETUP), p.stateAtReport)
        assertEquals(1, p.session.machine.result().dropCount)
    }

    /** The camera needs the frames up to some 0.1 s after the drop. Then only the button is left. */
    @Test
    fun `pressed as the drop falls, the button ends AIMING before the camera can tell and counts alone`() {
        val p = play("no tip for a while", press = 500)
        assertEquals(0, p.reports.size)
        assertEquals(1, p.session.machine.result().dropCount)
    }

    // ---- when the finder breaks or cannot keep up ----------------------------------------

    /** The drop thread of the app round a finder; [take] is the camera's and the tip model's side. */
    private class DropThread(correlation: Correlation) {
        val finder = TrackedGoneFinder(clock = { 0L }, correlation = { correlation })
        val reports = CopyOnWriteArrayList<DropGone>()
        val errors = CopyOnWriteArrayList<Throwable>()
        var skipped = 0
        val worker = DropWorker<DropTip>(
            3,
            work = { reports += finder.onTip(it.tNs, it.tip, it.call.bottle()) },
            reset = finder::reset,
            skipped = { skipped++ },
            failed = errors::add,
        )

        fun take(g: Given) {
            g.strip?.let { s -> worker.here { finder.offer(s).let { work -> worker.beside { reports += work() } } } }
            g.tip?.let(worker::offer)
        }

        /** [take] in step with the camera: waits until the drop thread is done, or [trouble] is there. */
        fun step(g: Given, trouble: () -> Boolean = { false }) {
            take(g)
            val done = CountDownLatch(1)
            worker.run { done.countDown() }
            val end = System.nanoTime() + 20_000 * MS
            while (!trouble() && !done.await(5, TimeUnit.MILLISECONDS)) assertTrue(System.nanoTime() < end, "the drop thread is not done")
        }
    }

    /** Lets [before] run ahead of the first sums. */
    private class Trouble(val before: () -> Unit) : Correlation {
        private val real = KotlinCorrelation()
        private var calls = 0
        override fun sums(image: Piece, part: Piece, at: Places, out: IntArray) {
            if (calls++ == 0) before()
            real.sums(image, part, at, out)
        }
    }

    /** The button gives this session its one drop. */
    private fun buttonWorks(s: DropSession) {
        assertEquals(GuidanceState.AIMING, s.machine.state)
        s.button()
        s.frames(1000)
        assertEquals(1, s.machine.result().dropCount)
        assertEquals(GuidanceState.EYE_CLOSED, s.machine.state)
    }

    /** A new session on the same thread and finder: the drop is found and counts. */
    private fun nextSessionFindsTheDrop(d: DropThread) {
        d.worker.newSession()
        d.reports.clear()
        for (g in given("no tip for a while")) d.step(g)
        val s = DropSession()
        s.aim()
        d.reports.forEach { _ -> s.camera(ago = 300) }
        s.frames(1000)
        assertEquals(1, d.reports.size)
        assertEquals(1, s.machine.result().dropCount)
    }

    @Test
    fun `the finder breaks - the session and the button go on, the next session finds drops again`() {
        val d = DropThread(Trouble { throw UnsatisfiedLinkError("no library") })
        try {
            val s = DropSession()
            s.aim()
            for (g in given("no tip for a while")) d.step(g) { !d.worker.working } // no error comes back to the camera
            assertEquals(listOf("no library"), d.errors.map { it.message })
            assertFalse(d.worker.working)
            for (g in given("no tip for a while")) d.take(g)
            assertEquals(0, d.reports.size)
            buttonWorks(s)
            nextSessionFindsTheDrop(d)
            assertEquals(1, d.errors.size)
        } finally {
            d.worker.close()
        }
    }

    @Test
    fun `the phone cannot keep up - nobody waits, the button works, later drops are found`() {
        val stuck = CountDownLatch(1)
        val go = CountDownLatch(1)
        val d = DropThread(Trouble { stuck.countDown(); go.await(60, TimeUnit.SECONDS) })
        try {
            val s = DropSession()
            s.aim()
            val camera = given("no tip for a while")
            for (g in camera) d.step(g) { stuck.count == 0L }
            assertEquals(0, stuck.count)
            repeat(3) { for (g in camera) d.take(g) } // returns although the drop thread stands still
            assertTrue(d.skipped > 10, "${d.skipped} tips skipped")
            assertEquals(1, go.count, "still stuck")
            buttonWorks(s)
            go.countDown()
            nextSessionFindsTheDrop(d)
            assertEquals(emptyList<Throwable>(), d.errors)
        } finally {
            go.countDown()
            d.worker.close()
        }
    }

    private companion object {
        const val START = 7_000_000_000L // of the drawings, ns
        const val MS = 1_000_000L
    }
}
