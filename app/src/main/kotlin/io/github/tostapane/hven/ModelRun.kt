// The loaded model as the agent loop uses it (Agent.kt), for one user message, with the numbers that the screen, the
// log and the benchmark show: time, tokens and speed of every step.
package io.github.tostapane.hven

import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer

// prefix: the model's memory right after the system prompt. traced: count exact tokens for the benchmark.
// stepDone: gets the engine's stats after every step.
class ModelRun(
    private val handle: Long, override val systemTokens: Int, private val prefix: ByteBuffer?, private val traced: Boolean,
    private val stepDone: (DoubleArray) -> Unit = {},
) : Model {
    private val start = System.nanoTime()
    var firstWordSeconds = 0.0 // what the user waits for, 0 until something is written
        private set
    val outputs = JSONArray()
    val steps = JSONArray() // per step: model seconds and [tokens, ms] every 50 tokens. The caller adds the tools' seconds
    val counts = DoubleArray(4) // prompt tokens, prompt ms, answer tokens, answer ms, over every step
    var processedPrompt = 0L
        private set
    var outputTokens = 0L
        private set
    var endTokens = 0L
        private set
    // For the dashboard, which may not ask the engine while it works: what the model is doing, and the tokens in its
    // memory before the step in progress, or after the last one.
    enum class Phase { IDLE, READING, WRITING }
    @Volatile var phase = Phase.IDLE
        private set
    @Volatile var contextUsed = used()
        private set

    override fun used() = LlamaEngine.used(handle)

    override fun count(turn: ModelConfig.Turn) =
        LlamaEngine.count(handle, turn.before.toByteArray(), turn.userText.toByteArray(), turn.after.toByteArray()).checked("count")

    override fun read(turn: ModelConfig.Turn) {
        val begin = System.nanoTime()
        phase = Phase.READING
        val tokens = LlamaEngine.prefill(handle, turn.before.toByteArray(), turn.userText.toByteArray(), turn.after.toByteArray()).checked("read")
        counts[0] += tokens.toDouble()
        counts[1] += secondsSince(begin) * 1000
        processedPrompt += tokens
        settle()
    }

    override fun restart() {
        if (!restorePrefix(handle, prefix, systemTokens)) throw EngineError("restore")
        settle()
    }

    private fun settle() {
        phase = Phase.IDLE
        contextUsed = used()
    }

    override fun write(turn: ModelConfig.Turn, limit: Int, show: (String) -> Unit) = write(turn, limit, null, show)

    // probe: a fixed-length speed test, which ignores the limit.
    internal fun write(turn: ModelConfig.Turn, limit: Int, probe: BenchRequest?, show: (String) -> Unit): Reply {
        val answer = StringBuilder()
        val curve = JSONArray()
        val stepStart = System.nanoTime()
        contextUsed = used()
        phase = Phase.WRITING
        val result = LlamaEngine.generate(
            handle, turn.before.toByteArray(), turn.userText.toByteArray(), turn.after.toByteArray(),
            probe?.promptTokens ?: 0, probe?.outputTokens ?: 0, limit, probe != null && Overnight.counters,
        ) { bytes ->
            if (firstWordSeconds == 0.0) firstWordSeconds = secondsSince(start)
            val piece = bytes.decodeToString()
            answer.append(piece)
            show(piece)
            if (!traced) {
                val (_, _, tokens, ms) = LlamaEngine.stats(handle)
                if (tokens >= 50.0 * (curve.length() + 1)) curve.put(JSONArray().put(tokens.toInt()).put(ms.toInt()))
            }
        }
        settle()
        val step = JSONObject().put("model_s", secondsSince(stepStart)).put("curve", curve)
        val (prompt, output, end) = LlamaEngine.tokenTrace(handle)
        processedPrompt += prompt
        outputTokens += output
        endTokens += end
        if (traced) step.put("processed_prompt_tokens", prompt).put("output_tokens", output).put("end_tokens", end).put("context_used", contextUsed)
        steps.put(step)
        val stats = LlamaEngine.stats(handle)
        stats.forEachIndexed { i, value -> counts[i] += value }
        stepDone(stats)
        outputs.put(answer.toString())
        return Reply(answer.toString(), output.toInt(), result)
    }

    private fun Int.checked(what: String) = also { if (it < 0) throw EngineError(what) }
}

// Back to only the system prompt. False if the copy can't be used or doesn't hold exactly its tokens.
internal fun restorePrefix(handle: Long, prefix: ByteBuffer?, systemTokens: Int) =
    prefix != null && LlamaEngine.restoreState(handle, prefix) && LlamaEngine.used(handle) == systemTokens

internal fun secondsSince(startNanos: Long) = (System.nanoTime() - startNanos) / 1e9
