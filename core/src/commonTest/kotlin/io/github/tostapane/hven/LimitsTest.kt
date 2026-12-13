// Checks the limits of the agent loop.
package io.github.tostapane.hven

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LimitsTest {
    @Test
    fun limitsAreChecked() {
        val run = Limits().override { name, value -> if (name == "context") 8192 else value }
        assertEquals(Limits(context = 8192), run)
        assertEquals(null, run.invalid())
        assertEquals(null, run.unfit(loaded = 8192, trained = 128000, systemTokens = 5095))
        assertTrue(Limits(attempts = 0).invalid() != null && Limits(stepTokens = 100).invalid() != null && Limits(messageTokens = 600).invalid() != null)
        assertTrue(run.unfit(4096, 128000, 100) != null && run.unfit(8192, 4096, 100) != null && run.unfit(8192, 128000, 7000) != null)
    }
}
