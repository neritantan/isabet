package org.isabet.core.ui

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.isabet.core.AlertSpec
import org.isabet.core.GuidanceState
import org.isabet.core.Sb
import org.isabet.core.ScenarioRunner
import org.isabet.core.Session
import org.isabet.core.SharedFiles
import org.isabet.core.Wav
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/** The sentences around calibration, with the real state machine, alert manager and sound lengths. */
class CalibrationVoiceTest {
    private val audio = File(System.getProperty("isabet.shared")).resolve("audio/en")
    private fun ms(name: String) = Wav.durationMs(audio.resolve("$name.wav").readBytes())
    private val alerts = SharedFiles.alerts()
    private val alertMs = alerts.associate { a -> (a.getValue("id") as JsonPrimitive).content.let { it to ms(it.lowercase()) } }
    private val lineMs = CalibrationLine.entries.associateWith { ms(it.clip) }

    /** What the user hears: name, start, end and whether it was cut. */
    private data class Heard(val name: String, val from: Long, val to: Long, val cut: Boolean)

    private fun session(b: Sb.Builder, voice: CalibrationVoice?): Pair<List<Heard>, Map<GuidanceState, Long>> {
        val s = Session(SharedFiles.rules("demo"), alerts, alertMs)
        val heard = ArrayList<Heard>()
        val states = LinkedHashMap<GuidanceState, Long>()
        var alert: Pair<String, Long>? = null
        for (f in b.frames.map { JsonObject(it) }) {
            val m = ScenarioRunner.measuresFrom(f)
            val out = s.process(m, ScenarioRunner.tipFrom(f), emptyList())
            val t = m.tMs
            states.putIfAbsent(out.step.state, t)
            out.started?.let {
                heard.lastOrNull()?.let { h -> if (h.to > t) heard[heard.size - 1] = h.copy(to = t, cut = true) }
                heard += Heard(it.id, t, t + alertMs.getValue(it.id), false)
                alert = it.id to t + alertMs.getValue(it.id)
            }
            val speaking = alert?.takeIf { t < it.second }?.first
            voice?.update(t, out.step.state, out.step.conditions, s.machine.calibrationProgress(), speaking)?.let {
                heard.lastOrNull()?.let { h -> assertTrue(h.to <= t, "$it over ${h.name}") }
                heard += Heard(it.clip, t, t + lineMs.getValue(it), false)
            }
        }
        return heard to states
    }

    private fun straight() = Sb.face(pitch = Sb.STRAIGHT)
    private fun noFace(): Map<String, JsonElement> = mapOf("face" to JsonPrimitive(false))
    private fun List<Heard>.of(l: CalibrationLine) = filter { it.name == l.clip }

    @Test
    fun `the first sentence starts with the session and is heard whole`() {
        val (heard, _) = session(Sb.Builder().add(12_500, ::straight), CalibrationVoice(lineMs))
        assertEquals(listOf(Heard("calibration_start", 0, lineMs.getValue(CalibrationLine.START), false)), heard.of(CalibrationLine.START))
    }

    @Test
    fun `the second starts as calibration ends and the tilt alert cuts it after its first word`() {
        val b = Sb.Builder().add(14_600, ::straight).add(6_000, { Sb.face() })
        val (heard, states) = session(b, CalibrationVoice(lineMs))
        val done = heard.of(CalibrationLine.DONE).single()
        assertEquals(states.getValue(GuidanceState.SETUP), done.from)
        assertTrue(done.cut)
        assertEquals("TILT_HEAD_BACK", heard[heard.indexOf(done) + 1].name)

        // the alert needs its condition for this long at least; "Good." is over by then and the next word has not begun
        val rules = SharedFiles.rules("demo")
        val persist = AlertSpec.from(alerts, rules).getValue("TILT_HEAD_BACK").minPersistMs
        assertTrue(done.to - done.from >= persist)
        assertTrue(loudness("calibration_done", 0, 240) > 0.1)
        assertTrue(loudness("calibration_done", persist, 540) < 0.01)
    }

    /** RMS of [from]..[to] ms of a clip (16 bit mono, 44 byte header), 0..1. */
    private fun loudness(clip: String, from: Long, to: Long): Double {
        val b = java.nio.ByteBuffer.wrap(audio.resolve("$clip.wav").readBytes()).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val rate = b.getInt(24)
        val at = { ms: Long -> (ms * rate / 1000).toInt() }
        val sum = (at(from) until at(to)).sumOf { i -> (b.getShort(44 + 2 * i) / 32768.0).let { it * it } }
        return kotlin.math.sqrt(sum / (at(to) - at(from)))
    }

    @Test
    fun `the second is heard whole when the head is back and the bottle there`() {
        val b = Sb.Builder().add(12_100, ::straight).add(6_000, { Sb.face() }, mapOf("tip" to Sb.tipAbove()))
        val (heard, _) = session(b, CalibrationVoice(lineMs))
        assertEquals(listOf(false), heard.of(CalibrationLine.DONE).map { it.cut }, "$heard")
    }

    @Test
    fun `no alert is later or missing because of the sentences`() {
        val scenes = listOf(
            Sb.Builder().add(16_000, ::straight).add(8_000, { Sb.face() }).add(3_000, { Sb.face() }, mapOf("tip" to Sb.tipAbove())),
            Sb.Builder().add(3_000, ::noFace).add(20_000, ::straight).add(5_000, { Sb.face() }),
            Sb.Builder().add(1_000, ::straight).add(2_000, ::noFace).add(20_000, ::straight).add(9_000, { Sb.face() }),
            Sb.Builder().add(12_300, ::straight).add(4_000, { Sb.face() }, mapOf("tip" to Sb.tipAbove(asideMm = 20.0))),
        )
        for (b in scenes) {
            fun alertsOf(v: CalibrationVoice?) = session(b, v).first.filter { it.name in alertMs }
            assertEquals(alertsOf(null), alertsOf(CalibrationVoice(lineMs)))
        }
    }

    @Test
    fun `without a face the first sentence waits, and one that was cut comes once more`() {
        val (late, _) = session(Sb.Builder().add(3_000, ::noFace).add(10_000, ::straight), CalibrationVoice(lineMs))
        assertEquals("FACE_NOT_VISIBLE", late.first().name)
        assertEquals(1, late.of(CalibrationLine.START).size, "$late")
        assertTrue(!late.of(CalibrationLine.START).single().cut)

        // the face leaves for a moment while it is said
        val (cut, _) = session(Sb.Builder().add(1_000, ::straight).add(900, ::noFace).add(20_000, ::straight), CalibrationVoice(lineMs))
        assertEquals(listOf(true, false), cut.of(CalibrationLine.START).map { it.cut }, "$cut")
    }

    @Test
    fun `cut again and again it is said twice at most`() {
        val v = CalibrationVoice(lineMs)
        var said = 0
        for (t in 0L..30_000 step 100) {
            val alert = if (t % 2_000 in 1_000..1_500) "LOW_LIGHT" else null
            if (v.update(t, GuidanceState.CALIBRATION, emptyList(), 0.1, alert) != null) said++
        }
        assertEquals(CalibrationVoice.START_TRIES, said)
    }

    @Test
    fun `the second is said once, and only after calibration`() {
        val v = CalibrationVoice(lineMs)
        v.update(0, GuidanceState.CALIBRATION, listOf("LOW_LIGHT"), 0.0, null)
        assertEquals(CalibrationLine.DONE, v.update(100, GuidanceState.SETUP, emptyList(), 1.0, null))
        assertNull(v.update(200, GuidanceState.SETUP, emptyList(), 1.0, null))
        assertNull(v.update(300, GuidanceState.AIMING, emptyList(), 1.0, null))
        assertNull(v.update(400, GuidanceState.SETUP, emptyList(), 1.0, null)) // back from aiming
        // an alert is speaking as calibration ends: nothing over it
        val w = CalibrationVoice(lineMs)
        w.update(0, GuidanceState.CALIBRATION, emptyList(), 0.0, null)
        assertNull(w.update(100, GuidanceState.SETUP, emptyList(), 1.0, "LOW_LIGHT"))
    }
}
