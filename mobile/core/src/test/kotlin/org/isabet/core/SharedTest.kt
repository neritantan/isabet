package org.isabet.core

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class SharedTest {
    private val shared = File(System.getProperty("isabet.shared"))

    @Test
    fun `the scenario files are reachable from the tests`() {
        val names = Shared.scenarios(shared).map { it.name }
        assertTrue(names.isNotEmpty(), "no scenarios under $shared")
        assertTrue("tip_too_close_interrupts.json" in names, names.toString())
    }
}
