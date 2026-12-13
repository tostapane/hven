// What the benchmark dashboard works out by itself: model names, finished cases and elapsed time.
package io.github.tostapane.hven

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BenchmarkScreenTest {
    @Test
    fun splitsModelFileNames() {
        assertEquals("Qwen3.5 2B" to "Q4_K_M", modelName(Qwen35.fileName))
        assertEquals("Gemma 4-E2B" to "q4_0-it", modelName(Gemma4.fileName))
        assertEquals("LFM2.5 8B-A1B" to "Q4_0", modelName(Lfm25.Q4_FILE_NAME))
        assertEquals("LFM2.5 8B-A1B" to "UD-Q2_K_XL", modelName("LFM2.5-8B-A1B-UD-Q2_K_XL.gguf"))
        assertEquals("LFM2.5 8B-A1B" to "UD-IQ3_XXS", modelName("LFM2.5-8B-A1B-UD-IQ3_XXS.gguf"))
    }

    // As bench.py sends it.
    private fun progress(case: Int, battery: String = "34.2") = BenchProgress.parse(
        """{"suite": "all", "case": $case, "cases": 62, "name": "tool/x", "profile": 2, "profiles": 4, "round": 1, "rounds": 3, """ +
            """"elapsed_s": 5000, "battery_c": $battery}""", nowMs = 1_000)

    @Test
    fun countsOnlyFinishedCases() {
        assertEquals(0, progress(0).done)
        val running = progress(43)
        assertEquals(42, running.done)
        running.finished = true
        assertEquals(43, running.done)
        assertNull(progress(1, battery = "null").batteryC)
    }

    @Test
    fun elapsedGoesOnBetweenCases() {
        assertEquals("1h 23m elapsed", progress(43).elapsed(nowMs = 1_000))
        assertEquals("1h 24m elapsed", progress(43).elapsed(nowMs = 41_000))
    }
}
