// A model loaded with llama.cpp, from its file to a system prompt ready in memory, the same on Android and on a laptop.
// Only this file, ModelRun.kt and LlamaEngine.kt know llama.cpp. The agent loop only knows Model (Agent.kt).
package io.github.tostapane.hven

import java.io.File
import java.nio.ByteBuffer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// cacheFolder: where the saved system prompt goes (PrefixCache.kt).
// Call everything from one thread, except stop() and stats().
class LlamaModel(
    private val config: ModelConfig, private val file: File, private val limits: Limits, private val catalog: List<Tool>,
    private val cacheFolder: File,
) {
    private val repackNonExperts = ModelConfig.repackNonExperts && config.fileName == Lfm25.Q4_FILE_NAME
    private val router = Router(ModelConfig.routing, catalog)
    // A system turn, and the model's memory right after it: a new chat restores it. suffix: of its saved copy.
    private class Beginning(val text: String, val suffix: String) {
        @Volatile var tokens = 0
        var memory: ByteBuffer? = null
    }
    private val withTools by lazy { Beginning(config.systemTurn(router.menu) + config.write(ModelConfig.examples), routingSuffix) }
    private val onlyTalking by lazy { Beginning(config.chatTurn() + config.write(ModelConfig.examples.filter { it.call == null }), ".chat") } // Gate.WIPE
    @Volatile private var hasToolsNow = true
    private val beginning get() = if (hasToolsNow) withTools else onlyTalking // the one in the context
    val hasTools get() = hasToolsNow
    private val grammar by lazy { resource(config.grammarFile) }
    private var allowed: List<String>? = null // what the engine's grammar allows now, if set by allow()
    private var blocked = false // set by block()
    @Volatile private var handle = 0L
    @Volatile var loadSeconds = 0.0
        private set
    @Volatile var warmUpSeconds = 0.0
        private set
    val systemTokens get() = beginning.tokens
    @Volatile var fromCopy = false // the system prompt came from the saved copy
        private set
    @Volatile private var firstReading = false
    // How much of the system prompt is read, from 0 to 1, the first time a model starts. Null the rest of the time.
    val progress get() = if (firstReading && systemTokens > 0) LlamaEngine.prefilled(handle).toFloat() / systemTokens else null
    private val temperature get() = ModelConfig.fixedTemperature ?: config.temperature
    private val presencePenalty get() = ModelConfig.fixedPresencePenalty ?: config.presencePenalty
    private val prefixRecord = mutableMapOf<String, JsonPrimitive>() // where the copy came from, its size and the times

    // Loads the file. Null, or why it can't be used.
    fun load(): String? {
        if (!Cpu.supported()) return "This phone's processor isn't supported: Hven needs ARM dot product and FP16."
        limits.invalid()?.let { return it }
        if (ModelConfig.prompt.toolList != ToolList.NATIVE && config !is Lfm25) return "Prompt ${ModelConfig.prompt} is only for LFM."
        val start = System.nanoTime()
        handle = LlamaEngine.load(
            file.path,
            limits.context,
            Cpu.threads(ModelConfig.promptThreads),
            Cpu.threads(ModelConfig.generationThreads),
            if (ModelConfig.pin) Cpu.cores else IntArray(0),
            temperature,
            config.topK,
            config.topP,
            presencePenalty,
            config.repeatPenalty,
            config.repack,
            repackNonExperts,
            ModelConfig.prefetchThreads,
            ModelConfig.warmMb,
            ModelConfig.promptChunk,
            ModelConfig.randomAccess,
            resource(config.grammarFile),
            config.toolCallStart,
            config.bannedTokens.toTypedArray(),
            config.reasoning.toList().toTypedArray(),
            ModelConfig.seed,
        )
        loadSeconds = secondsSince(start)
        return if (handle == 0L) "Can't load the model from ${file.path} with ${limits.context} tokens of context" else null
    }

    // Gets the system prompt ready after load(). Null, or why the model can't be used.
    fun start(): String? {
        if (!warmUp()) return "Couldn't read the system prompt: it may not fit in ${limits.context} tokens."
        val loaded = LlamaEngine.configuration(handle)
        return limits.unfit(loaded[0], loaded[8], systemTokens)
    }

    // Gets every system turn this run needs ready. The one with the tools comes last, so it's in the context and in the records.
    private fun warmUp(): Boolean {
        val start = System.nanoTime()
        val ready = (ModelConfig.gate != Gate.WIPE || warmUp(tools = false)) && warmUp(tools = true)
        warmUpSeconds = secondsSince(start)
        return ready
    }

    // Puts a system turn in the model's memory: from the saved copy, or by reading it. Then it's restored too, so every
    // chat starts from exactly the same numbers.
    private fun warmUp(tools: Boolean): Boolean {
        hasToolsNow = tools
        val systemTurn = beginning.text
        val start = System.nanoTime()
        prefixRecord.clear()
        fun record(name: String, since: Long) { prefixRecord[name] = JsonPrimitive(secondsSince(since) * 1000) }
        LlamaEngine.reset(handle)
        beginning.tokens = LlamaEngine.count(handle, systemTurn.toByteArray(), ByteArray(0), ByteArray(0))
        val packing = if (config.repack) "repacked" else if (repackNonExperts) "partly-repacked" else "plain"
        val cache = if (!ModelConfig.prefixCache) null else PrefixCache(cacheFolder, "${config.fileName}.$packing" + beginning.suffix, mapOf(
            "model" to "${file.length()} bytes, ${file.lastModified()}",
            "prompt" to sha256(systemTurn),
            "engine" to LlamaEngine.stateFormat(),
        ))
        beginning.memory = cache?.load()
        record("check_ms", start)
        var restoring = System.nanoTime()
        val hit = beginning.memory != null && restore(tools)
        fromCopy = hit
        if (!hit) {
            if (beginning.memory != null) cache?.delete()
            prefixRecord["reason"] = JsonPrimitive(if (beginning.memory != null) "refused by the engine" else cache?.miss)
            LlamaEngine.reset(handle)
            val reading = System.nanoTime()
            firstReading = true
            val read = LlamaEngine.prefill(handle, systemTurn.toByteArray(), ByteArray(0), ByteArray(0))
            firstReading = false
            if (read < 0) return false
            beginning.tokens = read
            record("read_ms", reading)
            val writing = System.nanoTime()
            val state = ByteBuffer.allocateDirect(LlamaEngine.stateSize(handle).toInt())
            if (!LlamaEngine.saveState(handle, state)) return false
            val saved = cache?.save(state)
            if (cache != null) {
                record("write_ms", writing)
                prefixRecord["saved"] = JsonPrimitive(saved != null)
            }
            beginning.memory = saved ?: state // can't be written: it stays in RAM
            restoring = System.nanoTime()
            if (!restore(tools)) return false
        }
        prefixRecord["result"] = JsonPrimitive(if (cache == null) "bypass" else if (hit) "hit" else "miss")
        record("restore_ms", restoring)
        prefixRecord["bytes"] = JsonPrimitive(beginning.memory?.capacity())
        prefixRecord["engine"] = JsonPrimitive(LlamaEngine.stateFormat())
        return true
    }

    // Back to only the system prompt, for a new chat always the one with the tools. False if the copy can't be used or doesn't hold
    // exactly its tokens.
    fun restore(tools: Boolean = true): Boolean {
        hasToolsNow = tools
        val copy = beginning.memory ?: return false
        return LlamaEngine.restoreState(handle, copy) && LlamaEngine.used(handle) == systemTokens
    }

    // The same for a new chat, which can also read the prompt again.
    fun newChat() = restore() || warmUp()

    // The model for one user message. traced, plan and stepDone: see ModelRun.
    fun run(traced: Boolean, plan: ThinkingPlan? = null, stepDone: (DoubleArray) -> Unit = {}) =
        ModelRun(handle, this, traced, plan, stepDone)

    // While on, the model can't write the token that starts a call (Gate).
    internal fun block(on: Boolean) {
        if (on != blocked) LlamaEngine.block(handle, on)
        blocked = on
    }

    // Lets the next replies call only these tools (Router.kt). Never generate after it fails: the old grammar is still there.
    internal fun allow(tools: List<Tool>) {
        val names = tools.map { it.name }
        if (names == allowed) return
        allowed = null
        if (!LlamaEngine.setGrammar(handle, Router.grammar(grammar, tools))) throw EngineError("grammar")
        allowed = names
    }

    // Tool routing gets its own saved system prompt, so that runs in different modes don't overwrite each other's.
    private val routingSuffix get() = if (router.routing == ToolRouting.DIRECT) "" else "." + router.routing.name.lowercase()

    // Safe from any thread: the answer ends after the current token.
    fun stop() { if (handle != 0L) LlamaEngine.stop(handle) }

    // Safe from any thread: whatever the model is doing ends soon, and it can only be freed after that.
    fun close() { if (handle != 0L) LlamaEngine.close(handle) }

    fun free() {
        val loaded = handle
        handle = 0
        if (loaded != 0L) LlamaEngine.free(loaded)
    }

    // Safe from any thread once loaded: prompt tokens, prompt ms, answer tokens and answer ms of the current or last step.
    fun stats(): DoubleArray = LlamaEngine.stats(handle)

    // For the benchmark's fixed probes, see LlamaEngine.
    fun tokenTrace(): LongArray = LlamaEngine.tokenTrace(handle)
    fun checkpoints(): DoubleArray = LlamaEngine.checkpoints(handle)

    // Where the layers run, only with a GPU build: its backend and name, and the share of the layers' weights it holds.
    // Null on a CPU build, so CPU records stay as they were.
    fun gpu(): JsonObject? {
        val (backend, name) = LlamaEngine.gpu().takeIf { it.size == 2 } ?: return null
        val (onGpu, layers) = LlamaEngine.offload(handle)
        return buildJsonObject {
            put("backend", backend.trimEnd { it.isDigit() }.lowercase())
            put("gpu", name)
            put("gpu_layer_mb", onGpu / 1_048_576)
            put("layer_mb", layers / 1_048_576)
            put("offloaded", layers > 0 && onGpu == layers)
        }
    }

    // How much of the file is in RAM, or null if unknown.
    fun residentBytes(): Long? = if (handle == 0L) null else LlamaEngine.residentBytes(handle, file.path).takeIf { it in 0..file.length() }

    // What this run is made of, for the records of both hosts: model, settings, prompt, and how long starting took.
    fun settings(): JsonObject = buildJsonObject {
        put("model", file.name)
        put("model_mb", file.length() / 1_048_576)
        limits.byName().forEach { (name, value) -> put(name, value) }
        put("prompt_threads", ModelConfig.promptThreads)
        put("generation_threads", ModelConfig.generationThreads)
        put("prefetch_threads", ModelConfig.prefetchThreads)
        put("warm_mb", ModelConfig.warmMb)
        put("prompt_chunk", ModelConfig.promptChunk)
        put("random_access", ModelConfig.randomAccess)
        put("pin", ModelConfig.pin)
        put("banned_tokens", JsonArray(config.bannedTokens.map(::JsonPrimitive)))
        put("temperature", temperature.toDouble())
        put("top_k", config.topK)
        put("top_p", config.topP.toDouble())
        put("presence_penalty", presencePenalty.toDouble())
        put("repeat_penalty", config.repeatPenalty.toDouble())
        put("repack", config.repack)
        put("repack_non_experts", repackNonExperts)
        put("seed", ModelConfig.seed)
        put("clock", ModelConfig.clock?.toString() ?: "real")
        put("tools", JsonArray(catalog.map { JsonPrimitive(it.name) }))
        put("tool_routing", router.routing.name.lowercase())
        if (router.routing != ToolRouting.DIRECT) put("tool_groups_sha256", sha256(resource("tool_groups.json")))
        put("prompt_variant", ModelConfig.prompt.name)
        put("prompt_sha256", sha256(withTools.text))
        if (ModelConfig.examples.isNotEmpty()) put("examples", ModelConfig.examples.size)
        ModelConfig.gate?.let { put("gate_mode", it.name.lowercase()) }
        if (ModelConfig.gate == Gate.WIPE) {
            put("chat_prompt_sha256", sha256(onlyTalking.text))
            put("chat_system_tokens", onlyTalking.tokens)
        }
        put("system_tokens", systemTokens)
        put("load_s", loadSeconds)
        put("warm_up_s", warmUpSeconds)
        put("prefix_cache", ModelConfig.prefixCache)
        put("prefix", JsonObject(prefixRecord.toMap()))
    }

    // The exact texts behind the hashes, so that a saved run can always be read: the system turn (prompt and tools) and the grammar.
    fun texts(): JsonObject = buildJsonObject {
        put("system_turn", withTools.text)
        if (ModelConfig.gate == Gate.WIPE) put("chat_system_turn", onlyTalking.text)
        put("grammar", grammar)
    }

    // What llama.cpp says it loaded, to compare with the settings. Only after load().
    fun loaded(): JsonObject = buildJsonObject {
        val loaded = LlamaEngine.configuration(handle)
        val packing = LlamaEngine.repackStats(handle)
        put("model_key", ModelConfig.MODELS.entries.first { it.value === config }.key)
        put("model_description", LlamaEngine.modelDescription(handle))
        put("loaded", buildJsonObject {
            put("context", loaded[0])
            put("prompt_threads", loaded[1])
            put("generation_threads", loaded[2])
            put("batch", loaded[3])
            put("prompt_chunk", loaded[4])
            put("prefetch_threads", loaded[5])
            put("warm_mb", loaded[6])
            put("random_access_ranges", loaded[7])
            put("trained_context", loaded[8])
        })
        put("repacked_weight_bytes", packing[0])
        put("expert_weight_bytes", packing[1])
        put("mapped_expert_bytes", packing[2])
    }
}

fun secondsSince(startNanos: Long) = (System.nanoTime() - startNanos) / 1e9
