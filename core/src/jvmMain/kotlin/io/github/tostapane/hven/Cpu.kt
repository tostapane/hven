// The CPU as Linux describes it, on a phone (no permission needed) or a laptop: whether libhven.so can run on it, and its
// cores fastest first, for pinning llama.cpp's threads (hven.cpp).
package io.github.tostapane.hven

import java.io.File

object Cpu {
    // Dot product and FP16 arithmetic, which Android's libhven.so is built with (inference/CMakeLists.txt). True if
    // unreadable, and on a laptop, which builds its own.
    fun supported(): Boolean = runCatching {
        val features = File("/proc/cpuinfo").readLines().first { it.startsWith("Features") }
        "asimddp" in features && "asimdhp" in features
    }.getOrDefault(true)

    // Each core's top clock in kHz; 0 if unreadable.
    private val clocks = (0 until Runtime.getRuntime().availableProcessors()).map { core ->
        runCatching { File("/sys/devices/system/cpu/cpu$core/cpufreq/cpuinfo_max_freq").readText().trim().toInt() }
            .getOrDefault(0)
    }

    // Every core, fastest first.
    val cores: IntArray = clocks.indices.sortedByDescending { clocks[it] }.toIntArray()

    // The "max" thread setting: every core but the slowest group (4 on the M35); all of them if they're all the same.
    val fast: Int = clocks.count { it > clocks.min() }.takeIf { it > 0 } ?: clocks.size

    // A thread setting as a number of threads: 0 means "max".
    fun threads(setting: Int) = if (setting > 0) setting else fast
}
