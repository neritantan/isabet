package org.isabet.core.drop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.isabet.core.Event
import org.isabet.core.GuidanceState
import org.isabet.core.Point
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** One drop, one event ([DropGate]); the trial mode's log ([DropTrial]). Python: app/tests/test_drop_finder.py. */
class DropGateTest {
    private val aiming = GuidanceState.AIMING

    @Test
    fun `the camera and the button on the same drop count once`() {
        val g = DropGate(1000)
        assertEquals(Event("DROP", 5000, null), g.automatic(5000, aiming))
        assertNull(g.button(5600))
        assertEquals(Event("DROP", 6000, null), g.button(6000))
        assertNull(g.automatic(6999, aiming))
        // reported in the other order of times
        assertNull(g.button(5500))
        g.reset()
        assertEquals(Event("DROP", 6100, null), g.button(6100))
    }

    @Test
    fun `the camera counts only in AIMING, the button always`() {
        for (s in GuidanceState.entries) {
            assertEquals(if (s == aiming) Event("DROP", 10) else null, DropGate(1000).automatic(10, s), s.name)
        }
        // a fall that did not count does not swallow the button
        val g = DropGate(1000)
        assertNull(g.automatic(10, GuidanceState.EYE_CLOSED))
        assertEquals(Event("DROP", 20), g.button(20))
    }

    @Test
    fun `the trial writes what it saw and nothing else`() {
        val lines = ArrayList<String>()
        val t = DropTrial(lines::add)
        val d = DropFound(1_000_400_000, 1_020_000_000, 1_060_000_000, 3, 0.234, Point(100.0, 200.0), 0.22, 59.94)
        t.found(1_150_000_000, d, listOf(Point(100.0, 300.0), Point(400.0, 300.0)))
        t.found(1_150_000_000, d)
        t.button(1_300_000_000)
        t.timing(1_400_000_000, 59.94, 2, 9.0)
        t.timing(1_500_000_000, 30.0, 0, 0.1)
        t.sign(1_600_000_000, Sign(1_032_800_000, 1_000_000_000, 3.456, 0.012, 7.8912, true))
        t.timing(1_700_000_000, 60.0, 3, 12.0, 2)
        val j = lines.map { Json.parseToJsonElement(it).jsonObject }
        assertEquals(listOf("found", "found", "button", "timing", "timing", "sign", "timing"), j.map { it.getValue("kind").jsonPrimitive.content })
        assertEquals(
            setOf("kind", "t_ms", "release_ms", "spots", "fit_mm", "tip_x", "tip_y", "tip_eye_mm", "fps"), j[0].keys,
        )
        assertEquals(1150.0, j[0].getValue("t_ms").jsonPrimitive.double)
        assertEquals(1000.4, j[0].getValue("release_ms").jsonPrimitive.double)
        assertEquals(22.0, j[0].getValue("tip_eye_mm").jsonPrimitive.double)
        assertEquals(JsonNull, j[1].getValue("tip_eye_mm"))
        assertEquals(4.5, j[3].getValue("frame_ms").jsonPrimitive.double)
        assertEquals(JsonNull, j[4].getValue("frame_ms"))
        assertEquals(setOf("kind", "t_ms", "fps", "frames", "frame_ms"), j[4].keys)
        assertEquals(
            """{"kind":"sign","t_ms":1600.0,"gone_ms":1032.8,"release_ms":1000.0,"before":3.46,"after":0.01,"score":7.891,"drop":true}""", lines[5],
        )
        assertEquals("""{"kind":"timing","t_ms":1700.0,"fps":60.0,"frames":3,"frame_ms":4.0,"traced":2,"work_ms":12.0}""", lines[6])
    }
}
