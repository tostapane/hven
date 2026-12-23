package io.github.tostapane.hven

import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime

// What a model needs to run in Hven: its file, sampling, chat format, tool-call grammar and parser.
// One object per model (Qwen35.kt, Gemma4.kt, Lfm25.kt, Ministral3.kt). What every model shares is in the companion below.
interface ModelConfig {
    val fileName: String
    val temperature: Float
    val topK: Int
    val topP: Float
    val presencePenalty: Float
    val repeatPenalty: Float get() = 1.0f // 1: off
    // Copy the weights into a layout faster on this CPU, in the app's own memory. Off when the file is bigger
    // than the RAM we can use: the weights then stay in the file and Android reads them in as needed.
    val repack: Boolean get() = true
    val limits: Limits get() = Limits()
    val grammarFile: String // in core's resources
    val toolCallStart: String // the token that starts a call and switches the grammar on
    val reasoning get() = "<think>" to "</think>" // what the model writes around its reasoning
    val bannedTokens: List<String> get() = emptyList() // tokens the model may never write
    fun systemTurn(tools: List<Tool>): String // read into the model's memory once, before the first message (ChatViewModel.warmUp)
    fun toolDefinitions(tools: List<Tool>): String // the tools as systemTurn lists them, for a selector's result (Router.kt)
    fun chatTurn(): String = error("Only Qwen and LFM have a system turn without tools.") // for messages that can't act (Gate)
    fun write(call: ToolCall): String = error("Only Qwen and LFM can show examples.") // a call as the model writes it (Examples.kt)

    // The new part of the chat (the system turn and earlier turns are already in the model's memory):
    // close the last answer, the user's message with the current time, open the model's answer.
    fun turn(userMessage: String, isFirstTurn: Boolean, now: LocalDateTime): Turn

    // A tool's result, sent right after its call so the model can go on in the same answer.
    // The result travels as userText: file names and contents can't inject control markers.
    fun toolResponse(tool: String, result: String, isLast: Boolean): Turn

    // The tool call in a finished answer, or null if the model only chatted or was stopped mid-call.
    val format: CallFormat

    // One turn of the chat. `before` and `after` are our template, where control markers like
    // <|im_start|> are real. The user's text travels separately, so markers in it stay plain text.
    class Turn(val before: String, val userText: String, val after: String)

    companion object {
        // Threads, each pinned to one of the fastest cores (Cpu.kt); 0 = "max", every core but the slowest group (4 on
        // the M35). Reading the prompt is compute-bound and uses "max"; generating is limited by memory speed: on the
        // M35, 2 threads match 4 (7.3 tok/s) and run much cooler.
        // Debug builds can change these from adb (evaluation/scripts/speed_test.py --prompt-threads 0 --generation-threads 2).
        var promptThreads = 0
        var generationThreads = 2
        // Off: Android places the threads (as before 2026-12-05); for comparing (evaluation/scripts/speed_test.py --no-pin).
        var pin = true
        // Debug experiment for the shared matrices of LFM Q4.
        var repackNonExperts = false
        // For a mixture of experts read from storage: threads reading experts before they're needed (hven.cpp); 0 = off.
        var prefetchThreads = 4
        // MB of experts the prefetch threads read back after each answer, first layers first; 0 = off.
        var warmMb = 0
        // Prompt tokens computed together (llama.cpp's default: 512), and whether to tell Android the model file is
        // read in random order. Both for a mixture of experts read from storage; tried with evaluation/scripts/speed_test.py.
        var promptChunk = 512
        var randomAccess = false

        // A benchmark run's own limits, from adb.
        var overrideLimits: (Limits) -> Limits = { it }

        // Off: read the system prompt at every start, and neither use nor write the saved copy (PrefixCache.kt).
        var prefixCache = true

        // -1: random. Debug builds take a fixed one from adb (evaluation/scripts/speed_test.py), so runs are comparable.
        var seed = -1
        // null: the real time. The benchmark fixes it, so the answers don't change.
        var clock: LocalDateTime? = null
        // The prompt being tried, from adb or the laptop runner. Choose it before the model loads.
        var prompt = PromptVariant.A
        // Which tools the model sees during a message (Router.kt), from the laptop runner. The app keeps DIRECT.
        var routing = ToolRouting.DIRECT
        // Experiments of the laptop runner. The first two: null for the model's own sampling. The app has no examples and no gate.
        var fixedTemperature: Float? = null
        var fixedPresencePenalty: Float? = null
        var examples = emptyList<Example>() // Examples.kt
        var gate: Gate? = null // Agent.kt

        // Added to the result after which no more tools can run (Limits).
        const val LAST_CALL = "That was the last tool call for this message: answer the user now."

        // The models Hven can run, by the name debug builds take from adb (--es model gemma).
        val MODELS: Map<String, ModelConfig> by lazy {
            mapOf(
                "qwen" to Qwen35,
                "qwen-9b" to Qwen35.sized("Qwen3.5-9B-Q4_K_M.gguf"),
                "ministral-14b-q4" to Ministral3("Ministral-3-14B-Instruct-2512-Q4_K_M.gguf"),
                "ministral-14b-q3" to Ministral3("Ministral-3-14B-Instruct-2512-Q3_K_S.gguf"),
                "gemma" to Gemma4,
                "lfm" to Lfm25(thinking = false),
                "lfm-think" to Lfm25(thinking = true),
                "lfm-q2" to Lfm25(thinking = false, fileName = "LFM2.5-8B-A1B-UD-Q2_K_XL.gguf"),
                "lfm-q2-think" to Lfm25(thinking = true, fileName = "LFM2.5-8B-A1B-UD-Q2_K_XL.gguf"),
                "lfm-iq3" to Lfm25(thinking = false, fileName = "LFM2.5-8B-A1B-UD-IQ3_XXS.gguf"),
                "lfm-q3" to Lfm25(thinking = false, fileName = "LFM2.5-8B-A1B-UD-Q3_K_M.gguf"),
            )
        }
        val standard: ModelConfig get() = MODELS.getValue("lfm-q2-think")
        // standard until something is chosen. Read late: a model's object can start this companion before MODELS can be built.
        private var chosen: ModelConfig? = null
        var current: ModelConfig
            get() = chosen ?: standard
            set(value) { chosen = value }

        // The reference time of a user turn: prompt A shows it and every tool call of the turn resolves dates from it.
        fun now(): ZonedDateTime = clock?.atZone(ZoneId.systemDefault()) ?: ZonedDateTime.now()
    }
}
