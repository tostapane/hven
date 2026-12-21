// Startup order: whichever model object a fresh JVM touches first, the model list and the current model must come out whole.
// Each case runs in its own JVM, since a class starts only once per process.
package io.github.tostapane.hven

import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Test

class StartupTest {
    // Qwen35 first used to start ModelConfig's companion halfway, building MODELS with a null Qwen35.
    @Test
    fun anyFirstAccess() {
        for (first in listOf("qwen", "companion")) {
            val java = File(System.getProperty("java.home"), "bin/java").path
            val process = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), FreshStart::class.java.name, first)
                .redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            process.waitFor(60, TimeUnit.SECONDS)
            assertEquals(first, "Qwen3.5-2B-Q4_K_M.gguf Qwen3.5-9B-Q4_K_M.gguf LFM2.5-8B-A1B-UD-Q2_K_XL.gguf", output.trim())
            assertEquals(first, 0, process.exitValue())
        }
    }
}

// What the fresh JVM runs: touches Qwen35 or the companion first, then prints the files of qwen, qwen-9b and the current model.
object FreshStart {
    @JvmStatic
    fun main(args: Array<String>) {
        if (args[0] == "qwen") Qwen35.fileName else ModelConfig.prompt
        val models = ModelConfig.MODELS
        print(listOf(models.getValue("qwen").fileName, models.getValue("qwen-9b").fileName, ModelConfig.current.fileName).joinToString(" "))
    }
}
