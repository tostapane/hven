// Debug-only benchmark requests, quiet Intent capture, and process measurements.
package io.github.tostapane.hven

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import kotlinx.serialization.json.JsonObject
import org.json.JSONObject
import java.io.File

internal const val BENCH_PASSAGE_FILE = "bench-long-text.txt"
private const val DEFAULT_MISSING = "hvenmissing927451"
private val CHECKPOINTS = intArrayOf(1, 16, 64, 128, 256)

internal class BenchRequest(
    val id: String?,
    val promptTokens: Int,
    val outputTokens: Int,
    val raw: Boolean,
    val overflow: Boolean,
) {
    val fixed = promptTokens != 0 || outputTokens != 0 || raw
    val probe get() = Probe(promptTokens, outputTokens, Overnight.counters)
}

internal object Overnight {
    @Volatile var enabled = false
        private set
    var counters = true
        private set
    var missingFile = DEFAULT_MISSING
        private set
    // Off: a plain black screen, to measure what the dashboard costs.
    var dashboard = true
        private set
    @Volatile var progress: BenchProgress? = null
        private set

    // Debug activities keep the quiet guard across process death until the runner explicitly clears it.
    fun configure(context: Context, intent: Intent) {
        val prefs = context.getSharedPreferences("overnight", Context.MODE_PRIVATE)
        val mode = when {
            intent.hasExtra("overnight") -> intent.getBooleanExtra("overnight", false)
            intent.hasExtra("bench_id") || intent.hasExtra("bench_snapshot") -> true
            else -> prefs.getBoolean("enabled", false)
        }
        if (mode != prefs.getBoolean("enabled", false)) prefs.edit().putBoolean("enabled", mode).commit()
        enabled = mode
        if (intent.hasExtra("bench_counters")) counters = intent.getBooleanExtra("bench_counters", true)
        intent.getStringExtra("bench_missing")?.let { missingFile = it }
        if (intent.hasExtra("dashboard")) dashboard = intent.getBooleanExtra("dashboard", true)
        intent.getStringExtra("bench_progress")?.let { progress = BenchProgress.parse(it, benchClock()) }
    }

    // The dashboard's night colors. Remembered, because every profile starts the app again.
    fun night(context: Context) = context.getSharedPreferences("overnight", Context.MODE_PRIVATE).getBoolean("night", false)

    fun setNight(context: Context, on: Boolean) =
        context.getSharedPreferences("overnight", Context.MODE_PRIVATE).edit().putBoolean("night", on).apply()

    // Raw bytes read from storage by this process, with null for inaccessible counters.
    fun storageBytes(): Long? = procValues("/proc/self/io", setOf("read_bytes"))["read_bytes"]

    // Takes a snapshot outside inference. scanned: also measure how much of this model's file is in RAM.
    fun snapshot(file: File, scanned: LlamaModel? = null): JSONObject {
        val stamp = SystemClock.elapsedRealtimeNanos()
        val status = if (counters) procValues("/proc/self/status", MEMORY_FIELDS) else emptyMap()
        val device = if (counters) procValues("/proc/meminfo", setOf("MemAvailable")) else emptyMap()
        val storage = if (counters) storageBytes() else null
        val fileSize = file.length()
        val resident = if (counters) scanned?.residentBytes() else null
        return JSONObject()
            .put("elapsed_ns", stamp)
            .nullable("rss_bytes", status["VmRSS"]?.times(1024))
            .nullable("rss_anon_bytes", status["RssAnon"]?.times(1024))
            .nullable("rss_file_bytes", status["RssFile"]?.times(1024))
            .nullable("peak_rss_bytes", status["VmHWM"]?.times(1024))
            .nullable("swap_bytes", status["VmSwap"]?.times(1024))
            .nullable("mem_available_bytes", device["MemAvailable"]?.times(1024))
            .nullable("storage_read_bytes", storage)
            .nullable("gguf_bytes", fileSize.takeIf { it > 0 })
            .nullable("resident_bytes", resident)
    }

    // Extracts the requested numeric fields from a Linux proc file in one read.
    private fun procValues(path: String, names: Set<String>): Map<String, Long> = runCatching {
        File(path).useLines { lines ->
            lines.mapNotNull { line ->
                val name = line.substringBefore(':')
                if (name !in names) null else line.substringAfter(':').trimStart()
                    .takeWhile(Char::isDigit).toLongOrNull()?.let { name to it }
            }.toMap()
        }
    }.getOrDefault(emptyMap())

    private val MEMORY_FIELDS = setOf("VmRSS", "RssAnon", "RssFile", "VmHWM", "VmSwap")
}

// Adds a record made by core, which has no org.json.
internal fun JSONObject.putAll(record: JsonObject) = apply {
    val fields = JSONObject(record.toString())
    fields.keys().forEach { put(it, fields.get(it)) }
}

// Keep unavailable values in the wire record as JSON nulls.
internal fun JSONObject.nullable(key: String, value: Any?) = put(key, value ?: JSONObject.NULL)

// Differences use the same raw monotonic byte counters at both ends of the interval.
internal fun counterDelta(before: Long?, after: Long?) =
    if (before != null && after != null && after >= before) after - before else null

// Snapshots store absolute read counters so idle windows can be compared across requests.
internal fun JSONObject.storageBytes() = optLong("storage_read_bytes", -1).takeIf { it >= 0 }

// The fixed-probe record pairs native timing with requested and processed token lengths.
internal fun BenchRequest.metrics(llama: LlamaModel, measured: Boolean): JSONObject {
    val stats = if (measured) llama.stats() else DoubleArray(4)
    val trace = if (measured) llama.tokenTrace() else longArrayOf(0, 0, 0, -1, -1, -1, -1)
    val checks = JSONObject()
    if (measured) llama.checkpoints().forEachIndexed { index, ms ->
        if (ms > 0) checks.put(CHECKPOINTS[index].toString(), ms)
    }
    return JSONObject()
        .put("raw", raw)
        .put("requested_prompt_tokens", promptTokens)
        .put("requested_output_tokens", outputTokens)
        .put("prompt_tokens", trace[0])
        .put("output_tokens", trace[1])
        .put("end_tokens", trace[2])
        .put("checkpoints_ms", checks)
        .nullable("prefill_ms", stats[1].takeIf { trace[0] > 0 && it > 0 })
        .nullable("decode_ms", stats[3].takeIf { trace[1] > 1 && it > 0 })
        .nullable("prefill_read_bytes", trace[3].takeIf { it >= 0 })
        .nullable("decode_read_bytes", trace[4].takeIf { it >= 0 })
        .nullable("prefill_cpu_ns", trace[5].takeIf { it >= 0 })
        .nullable("decode_cpu_ns", trace[6].takeIf { it >= 0 })
}
