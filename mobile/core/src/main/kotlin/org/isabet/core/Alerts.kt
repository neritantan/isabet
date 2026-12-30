package org.isabet.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive

/** One alerts.json item's timing; `order` is its catalogue position, for ties. */
data class AlertSpec(val id: String, val priority: Int, val cooldownMs: Long, val minPersistMs: Long, val order: Int) {
    companion object {
        /**
         * Specs from alerts.json items and rules.json: the alert's own cooldown_s /
         * min_persist_ms, else rules.json alerts.default_* (contracts README "Alert timing").
         */
        fun from(alerts: List<JsonObject>, rules: JsonObject): Map<String, AlertSpec> {
            val d = rules.obj("alerts")
            return alerts.withIndex().associate { (k, a) ->
                val id = a.getValue("id").jsonPrimitive.content
                id to AlertSpec(
                    id = id,
                    priority = a.getValue("priority").jsonPrimitive.int,
                    cooldownMs = pyRound((a["cooldown_s"]?.jsonPrimitive?.let { it.content.toDouble() } ?: d.num("default_cooldown_s")) * 1000).toLong(),
                    minPersistMs = (a["min_persist_ms"]?.jsonPrimitive?.content?.toDouble() ?: d.num("default_min_persist_ms")).toLong(),
                    order = k,
                )
            }
        }
    }
}

/** An alert sound that starts on this frame; `interrupted`: the alert it cut off. */
data class Started(val tMs: Long, val id: String, val interrupted: String? = null)

/**
 * Which alert sound starts, and when (Python guidance/alerts.py). Pure logic, the
 * only clock is t_ms:
 * - conditions (level-triggered) are due once held without a break for
 *   min_persist_ms; a gap restarts the count, and one that stops holding while
 *   waiting is dropped;
 * - cues (one-shot) are due at once, wait while a sound plays and are never dropped;
 * - cooldown counts from the alert's last start;
 * - a sound's length is asked for when it starts ([clipMs]): an alert can have more
 *   than one clip (TIP_NOT_OVER_EYE says where to move the bottle);
 * - one sound at a time: a due alert with priority >= preemptMinPriority
 *   interrupts the one playing (never itself), any other waits;
 * - the highest priority starts, ties in catalogue order; at most one start per frame.
 */
class AlertManager(
    specs: Map<String, AlertSpec>,
    durationsMs: Map<String, Long>,
    private val preemptMinPriority: Int,
    /** The length of the clip that plays for an alert starting now. */
    private val clipMs: (String) -> Long = { durationsMs.getValue(it) },
) {
    private val specs = specs.toMap()
    private var t: Long? = null
    private var since = LinkedHashMap<String, Long>() // condition -> first t_ms of its run
    private val pending = mutableListOf<String>() // cues waiting, in arrival order
    private val lastStart = HashMap<String, Long>()
    private var playingId: String? = null
    private var playingEnds = 0L

    init {
        val missing = (specs.keys - durationsMs.keys).sorted()
        require(missing.isEmpty()) { "no sound length for ${missing.joinToString()}" }
    }

    val playing: String? get() = playingId

    fun update(tMs: Long, conditions: List<String> = emptyList(), cues: List<String> = emptyList()): Started? {
        for (a in conditions + cues) require(a in specs) { "unknown alert '$a'" }
        t?.let { require(tMs >= it) { "t_ms went back: $tMs < $it" } }
        t = tMs
        if (playingId != null && tMs >= playingEnds) playingId = null

        val held = conditions.toSet()
        since = LinkedHashMap(since.filterKeys { it in held })
        for (a in conditions) since.putIfAbsent(a, tMs)
        for (a in cues) if (a !in pending) pending.add(a)

        val best = bestDue(tMs) ?: return null
        var interrupted: String? = null
        if (playingId != null) {
            if (best.priority < preemptMinPriority) return null // waits for the sound to end
            interrupted = playingId
        }
        start(best.id, tMs)
        return Started(tMs, best.id, interrupted)
    }

    private fun bestDue(tMs: Long): AlertSpec? {
        val due = since.filter { (a, s) -> tMs - s >= specs.getValue(a).minPersistMs }.keys.map { specs.getValue(it) } +
            pending.map { specs.getValue(it) }
        return due
            .filter { s -> s.id != playingId && (lastStart[s.id]?.let { tMs - it >= s.cooldownMs } ?: true) }
            .minWithOrNull(compareBy<AlertSpec>({ -it.priority }, { it.order }))
    }

    private fun start(alert: String, tMs: Long) {
        lastStart[alert] = tMs
        playingId = alert
        playingEnds = tMs + clipMs(alert)
        pending.remove(alert)
    }
}
