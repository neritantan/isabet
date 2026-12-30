package org.isabet.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/** WAV length, as Python audio_durations_ms: round(frames * 1000 / rate). */
object Wav {
    fun durationMs(bytes: ByteArray): Long {
        fun u32(o: Int) = (bytes[o].toLong() and 0xFF) or ((bytes[o + 1].toLong() and 0xFF) shl 8) or
            ((bytes[o + 2].toLong() and 0xFF) shl 16) or ((bytes[o + 3].toLong() and 0xFF) shl 24)
        fun u16(o: Int) = (bytes[o].toInt() and 0xFF) or ((bytes[o + 1].toInt() and 0xFF) shl 8)
        require(String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" && String(bytes, 8, 4, Charsets.US_ASCII) == "WAVE") { "not a WAV file" }
        var o = 12
        var channels = 0
        var rate = 0L
        var bits = 0
        while (o + 8 <= bytes.size) {
            val id = String(bytes, o, 4, Charsets.US_ASCII)
            val size = u32(o + 4)
            if (id == "fmt ") {
                channels = u16(o + 10); rate = u32(o + 12); bits = u16(o + 22)
            } else if (id == "data") {
                val frames = size / (channels * bits / 8)
                return pyRound(frames * 1000.0 / rate).toLong()
            }
            o += 8 + size.toInt() + (size.toInt() and 1)
        }
        error("WAV without data chunk")
    }
}

/**
 * One guidance session on the phone, like Python pipeline.Session after the
 * measures: the state machine and the alert manager, fed each frame's measures,
 * tip and events. `rules` already has any override applied (e.g. demo.json).
 * Without an event detector (only the DROP button) tip_contact is unknown.
 */
class Session(
    rules: JsonObject,
    alerts: List<JsonObject>,
    durationsMs: Map<String, Long>,
    mirrored: Boolean? = false,
    secondDrugEnabled: Boolean = false,
    eventsAvailable: Boolean = false,
    /** The length of the clip that plays for an alert starting on this frame ([AlertManager]). */
    clipMs: (String) -> Long = { durationsMs.getValue(it) },
) {
    val machine = GuidanceMachine(GuidanceRules.from(rules), secondDrugEnabled, mirrored, eventsAvailable)
    private val manager = AlertManager(
        AlertSpec.from(alerts, rules), durationsMs, rules.obj("alerts").num("preempt_min_priority").toInt(), clipMs,
    )
    val irisMm: Double = rules.obj("measures").num("iris_diameter_mm")
    val language: String = rules.getValue("language").jsonPrimitive.content

    data class Output(val step: Step, val started: Started?)

    fun process(m: FrameMeasures, tip: Box?, events: List<Event>): Output {
        val step = machine.step(m, tip, null, events)
        return Output(step, manager.update(step.tMs, step.conditions, step.cues))
    }

    fun result(): SessionResult = machine.result()
}
