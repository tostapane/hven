// The loaded model as the agent loop uses it (Agent.kt), for one user message, with the numbers that the screen, the
// log and the benchmarks show: time, tokens and speed of every step, and how every tool call went.
package io.github.tostapane.hven

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

// A speed test: the prompt is cut to promptTokens and exactly outputTokens are written. counters: measure CPU and storage too.
class Probe(val promptTokens: Int, val outputTokens: Int, val counters: Boolean)

// Made by LlamaModel.run. llama: the model it belongs to, which knows what system prompt is in the context. traced: count
// exact tokens for the benchmark. plan: ends the reasoning early, only for an experiment. stepDone: gets the engine's stats
// after every step.
class ModelRun internal constructor(
    private val handle: Long, private val llama: LlamaModel,
    private val traced: Boolean, private val plan: ThinkingPlan?, private val stepDone: (DoubleArray) -> Unit,
) : Model {
    private val start = System.nanoTime()
    var firstWordSeconds = 0.0 // what the user waits for, 0 until something is written
        private set
    @Volatile var firstShownSeconds: Double? = null // the first word of the last step that isn't reasoning
        private set
    var processedPrompt = 0L
        private set
    var endTokens = 0L
        private set
    private var outputTokens = 0L
    private val outputs = mutableListOf<JsonPrimitive>()
    private val steps = mutableListOf<JsonObject>() // the model's, with [tokens, ms] every 50 tokens, and the tools'
    private val counts = DoubleArray(4) // prompt tokens, prompt ms, answer tokens, answer ms, over every step
    private val traces = mutableListOf<Trace>() // one per call that ran
    // For the dashboard, which may not ask the engine while it works: what the model is doing, and the tokens in its
    // memory before the step in progress, or after the last one.
    enum class Phase { IDLE, READING, WRITING }
    @Volatile var phase = Phase.IDLE
        private set
    @Volatile var contextUsed = used()
        private set

    override val systemTokens get() = llama.systemTokens
    override val hasTools get() = llama.hasTools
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

    override fun restart(tools: Boolean) {
        if (!llama.restore(tools)) throw EngineError("restore")
        settle()
    }

    override fun allow(tools: List<Tool>) = llama.allow(tools)
    override fun block(on: Boolean) = llama.block(on)

    private fun settle() {
        phase = Phase.IDLE
        contextUsed = used()
    }

    override fun write(turn: ModelConfig.Turn, limit: Int, afterAction: Boolean, show: (String) -> Unit) =
        write(turn, limit, null, afterAction, show)

    // A probe ignores the limit.
    fun write(turn: ModelConfig.Turn, limit: Int, probe: Probe?, afterAction: Boolean = false, show: (String) -> Unit): Reply {
        val thinking = if (afterAction) plan?.afterAction else plan?.ordinary
        val answer = StringBuilder()
        val curve = mutableListOf<JsonArray>()
        val stepStart = System.nanoTime()
        firstShownSeconds = null
        contextUsed = used()
        phase = Phase.WRITING
        val result = LlamaEngine.generate(
            handle, turn.before.toByteArray(), turn.userText.toByteArray(), turn.after.toByteArray(),
            probe?.promptTokens ?: 0, probe?.outputTokens ?: 0, limit, probe?.counters ?: false,
            thinking?.method ?: 0, thinking?.value ?: 0f,
        ) { bytes ->
            if (firstWordSeconds == 0.0) firstWordSeconds = secondsSince(start)
            val piece = bytes.decodeToString()
            answer.append(piece)
            if (firstShownSeconds == null && piece.isNotBlank() && "think>" !in piece && !thinking(answer)) firstShownSeconds = secondsSince(start)
            show(piece)
            if (!traced) {
                val (_, _, tokens, ms) = LlamaEngine.stats(handle)
                if (tokens >= 50.0 * (curve.size + 1)) curve += JsonArray(listOf(JsonPrimitive(tokens.toInt()), JsonPrimitive(ms.toInt())))
            }
        }
        settle()
        val (prompt, output, end) = LlamaEngine.tokenTrace(handle)
        processedPrompt += prompt
        outputTokens += output
        endTokens += end
        steps += buildJsonObject {
            put("model_s", secondsSince(stepStart))
            put("curve", JsonArray(curve))
            if (traced) {
                put("processed_prompt_tokens", prompt)
                put("output_tokens", output)
                put("end_tokens", end)
                put("context_used", contextUsed)
            }
            thinking?.let { put("thinking", thinkingRecord(it, afterAction)) }
        }
        val stats = LlamaEngine.stats(handle)
        stats.forEachIndexed { i, value -> counts[i] += value }
        stepDone(stats)
        outputs += JsonPrimitive(answer.toString())
        return Reply(answer.toString(), output.toInt(), when (result) {
            LlamaEngine.DONE -> Ending.DONE
            LlamaEngine.TOKEN_LIMIT -> Ending.TOKEN_LIMIT
            LlamaEngine.CONTEXT_FULL -> Ending.CONTEXT_FULL
            else -> Ending.ERROR
        })
    }

    // The ends: for each way a block can end, the reasoning tokens of the blocks that ended so (LlamaEngine.thinkingTrace).
    private fun thinkingRecord(setting: Thinking, afterAction: Boolean) = buildJsonObject {
        val trace = LlamaEngine.thinkingTrace(handle)
        val ends = trace.drop(2).chunked(2).groupBy({ (_, kind) -> kind.toInt() }, { (n, _) -> JsonPrimitive(n.toInt()) })
        put("setting", setting.toString())
        put("after_action", afterAction)
        put("blocks", trace[0].toInt())
        put("tokens", trace[1].toInt())
        listOf("natural_ends", "forced_ends", "unclosed").forEachIndexed { kind, name -> put(name, JsonArray(ends[kind].orEmpty())) }
    }

    // Runs one call and keeps what happened and how long it took.
    suspend fun tool(call: ToolCall, tools: Tools): ToolResult.Finished {
        val trace = Trace().also { traces += it }
        val begin = System.nanoTime()
        return tools.run(call, trace).also {
            steps += buildJsonObject {
                put("tool", call.name)
                put("tool_s", secondsSince(begin))
            }
        }
    }

    // What a test message logs, for the Python graders: the answer, the tools and how the agent loop went. It holds the
    // whole conversation turn, so never write it for a chat with the user's own data. Selector calls of tool routing go in
    // "routing", with their own output: "outputs", "results" and "tool_calls" stay one per phone call, then the answer.
    fun record(message: String, report: Report, seconds: Double): JsonObject = buildJsonObject {
        val ran = traces.iterator()
        val selections = report.routing.associateBy { it.write }
        val modelSteps = steps.filter { "tool" !in it }
        put("message", message)
        put("outputs", JsonArray(outputs.filterIndexed { i, _ -> i !in selections }))
        put("results", JsonArray(report.attempts.map { JsonPrimitive(it.result.line) }))
        put("tool_calls", buildJsonArray {
            for (attempt in report.attempts) add(attempt.record(if (attempt.ran && ran.hasNext()) ran.next() else Trace()))
        })
        put("seconds", seconds)
        put("first_word", firstWordSeconds)
        put("first_answer", firstShownSeconds.takeIf { report.stop == "answered" })
        put("result", when (report.stop) {
            "answered", "refused", "opened_app", "not_possible" -> "done"
            "step_tokens", "message_tokens" -> "token_limit"
            else -> report.stop
        })
        put("stop_reason", report.stop)
        put("tools_closed_by", report.closedBy)
        put("steps", JsonArray(steps))
        put("prompt_tokens", counts[0].toLong())
        put("prompt_ms", counts[1])
        put("answer_tokens", if (traced) outputTokens else counts[2].toLong())
        put("reasoning_tokens", outputs.sumOf { reasoningTokens(it.content) })
        put("answer_ms", counts[3])
        put("context_used", used())
        put("context_peak", maxOf(report.contextPeak, used()))
        put("rebuilds", if (report.rebuild == null) 0 else 1)
        put("rebuild", report.rebuild?.let {
            buildJsonObject {
                put("kept_tokens", it.keptTokens)
                put("kept_exchanges", it.keptExchanges)
                put("dropped_exchanges", it.droppedExchanges)
                put("task_tokens", it.taskTokens)
                put("ms", it.ms)
            }
        } ?: JsonNull)
        put("final_answer", report.answer)
        put("processed_prompt_tokens", processedPrompt)
        put("end_tokens", endTokens)
        if (report.routing.isNotEmpty()) put("routing", JsonArray(report.routing.map { it.record(outputs[it.write].content, modelSteps.getOrNull(it.write)) }))
    }

    private fun thinking(output: CharSequence) = output.startsWith("<think>") && "</think>" !in output

    // What a thinking model wrote before its answer. A reply cut while thinking is all reasoning.
    private fun reasoningTokens(output: String) =
        if ("<think>" in output) count(ModelConfig.Turn(output.substringBeforeLast("</think>"), "", "")) else 0

    private fun Int.checked(what: String) = also { if (it < 0) throw EngineError(what) }
}

// One selector call in the record. step: the model's step that wrote it, with its tokens and time.
fun Selection.record(output: String, step: JsonObject?) = buildJsonObject {
    put("write", write)
    put("selector", name)
    put("before", before)
    put("shown", JsonArray(shown.map(::JsonPrimitive)))
    put("outcome", when (result) {
        is ToolResult.Success -> "success"
        is ToolResult.Error -> if (result.line == ALREADY_SHOWN) "repeated" else "error"
        is ToolResult.Final -> result.stop
    })
    if (result !is ToolResult.Success) put("result", result.line)
    put("result_tokens", tokens)
    step?.get("output_tokens")?.let { put("output_tokens", it) }
    step?.get("model_s")?.let { put("model_s", it) }
    put("output", output)
}

// One call in the record. Without the fields that don't apply.
fun Attempt.record(trace: Trace) = buildJsonObject {
    put("dispatch", trace.dispatch)
    trace.resolved?.let { put("resolved", it) }
    trace.event?.let { put("event", it) }
    trace.target?.let { put("target", it) }
    trace.lookup?.let {
        putJsonObject("lookup") {
            put("tool", it.tool)
            put("result", it.result)
        }
    }
    put("name", call.name)
    put("args", call.args)
    put("result", result.line)
    put("action", call.tool.action)
    put("outcome", when (result) {
        is ToolResult.Success -> "success"
        is ToolResult.Error -> if (malformed || ran && result.line != ALREADY_DONE) "error" else "repeated"
        is ToolResult.Final -> result.stop
    })
}

// Writes down everything the model is given, in order. The exact input of any step is the system turn, then what follows the
// last restart: these texts, and after every "write" the output it got (the same order as "outputs" in the record). "restart_chat"
// starts from the system turn without tools (Gate.WIPE), until the next "restart" or new chat.
class InputLog(private val model: Model) : Model by model {
    val entries = mutableListOf<JsonObject>()

    private fun add(kind: String, turn: ModelConfig.Turn? = null) {
        entries += buildJsonObject {
            put("kind", kind)
            turn?.let {
                put("before", it.before)
                put("text", it.userText)
                put("after", it.after)
            }
        }
    }

    override fun read(turn: ModelConfig.Turn) {
        add("read", turn)
        model.read(turn)
    }

    override fun write(turn: ModelConfig.Turn, limit: Int, afterAction: Boolean, show: (String) -> Unit): Reply {
        add("write", turn)
        return model.write(turn, limit, afterAction, show)
    }

    override fun restart(tools: Boolean) {
        add(if (tools) "restart" else "restart_chat")
        model.restart(tools)
    }
}
