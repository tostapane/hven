package io.github.tostapane.hven

import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import java.time.format.TextStyle
import java.util.Locale

// What a model needs to run in Hven: its file, sampling, chat format, tool-call grammar and parser.
// One object per model (Qwen35.kt, Gemma4.kt, Lfm25.kt). What every model shares is in the companion below.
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
    val grammarFile: String // in assets/
    val toolCallStart: String // the token that starts a call and switches the grammar on
    val bannedTokens: List<String> get() = emptyList() // tokens the model may never write
    fun systemTurn(tools: List<Tool>): String // read into the model's memory once, before the first message (ChatViewModel.warmUp)

    // The new part of the chat (the system turn and earlier turns are already in the model's memory):
    // close the last answer, the user's message with the date list, open the model's answer.
    fun turn(userMessage: String, isFirstTurn: Boolean, now: LocalDateTime = clock ?: LocalDateTime.now()): Turn

    // A tool's result, sent right after its call so the model can go on in the same answer.
    // The result travels as userText: file names and contents can't inject control markers.
    fun toolResponse(tool: String, result: String, isLast: Boolean): Turn

    // The tool call in a finished answer, or null if the model only chatted or was stopped mid-call.
    val format: CallFormat

    // One turn of the chat. `before` and `after` are our template, where control markers like
    // <|im_start|> are real. The user's text travels separately, so markers in it stay plain text.
    class Turn(val before: String, val userText: String, val after: String)

    companion object {
        const val CONTEXT_SIZE = 8192 // Tokens of conversation the model can hold: our choice (memory), not a model limit.
        // Threads, each pinned to one of the fastest cores (Cpu.kt); 0 = "max", every core but the slowest group (4 on
        // the M35). Reading the prompt is compute-bound and uses "max"; generating is limited by memory speed: on the
        // M35, 2 threads match 4 (7.3 tok/s) and run much cooler.
        // Debug builds can change these from adb (scripts/speed_test.py --prompt-threads 0 --generation-threads 2).
        var promptThreads = 0
        var generationThreads = 2
        // Off: Android places the threads (as before 2026-12-05); for comparing (scripts/speed_test.py --no-pin).
        var pin = true
        // Debug experiment for the shared matrices of LFM Q4.
        var repackNonExperts = false
        // For a mixture of experts read from storage: threads reading experts before they're needed (hven.cpp); 0 = off.
        var prefetchThreads = 4
        // MB of experts the prefetch threads read back after each answer, first layers first; 0 = off.
        var warmMb = 0
        // Prompt tokens computed together (llama.cpp's default: 512), and whether to tell Android the model file is
        // read in random order. Both for a mixture of experts read from storage; tried with scripts/speed_test.py.
        var promptChunk = 512
        var randomAccess = false

        // The longest one model step can be, thinking included, so a confused model can't write until the chat is full;
        // 0 = no limit. The longest good one in past benchmarks had 1,213 tokens.
        // Debug builds take it from adb (--ei max_reply_tokens 2048).
        var maxReplyTokens = 1536

        // -1: random. Debug builds take a fixed one from adb (scripts/speed_test.py), so runs are comparable.
        var seed = -1
        // null: the real time. The benchmark fixes it, so the date list (and the answers) don't change.
        var clock: LocalDateTime? = null

        // Kept short: the model reads it at the start of every chat. Small models act out every
        // sentence, so it states who Hven is once and otherwise only asks for behavior.
        const val SYSTEM_PROMPT =
            "You are Hven, a private assistant that runs offline on the user's phone. Answer directly and briefly."

        // Added to the 3rd tool result of a message: there's no 4th call.
        const val LAST_CALL = "That was the last tool call for this message: answer the user now."

        // The models Hven can run, by the name debug builds take from adb (--es model gemma).
        val MODELS: Map<String, ModelConfig> by lazy {
            mapOf(
                "qwen" to Qwen35,
                "gemma" to Gemma4,
                "lfm" to Lfm25(thinking = false),
                "lfm-think" to Lfm25(thinking = true),
                "lfm-q2" to Lfm25(thinking = false, fileName = "LFM2.5-8B-A1B-UD-Q2_K_XL.gguf"),
                "lfm-q2-think" to Lfm25(thinking = true, fileName = "LFM2.5-8B-A1B-UD-Q2_K_XL.gguf"),
                "lfm-iq3" to Lfm25(thinking = false, fileName = "LFM2.5-8B-A1B-UD-IQ3_XXS.gguf"),
                "lfm-q3" to Lfm25(thinking = false, fileName = "LFM2.5-8B-A1B-UD-Q3_K_M.gguf"),
            )
        }
        var current: ModelConfig = MODELS.getValue("lfm-q2-think")

        // Dates the model can look up, so it never does date arithmetic. For example:
        //   Today: Wednesday 2026-11-11, 14:30
        //   Tomorrow: Thursday 2026-11-12
        //   Friday: 2026-11-13
        //   ...
        //   Next Wednesday: 2026-11-18
        // Weekday names are in English whatever the phone's language, because the prompt is in English.
        // LocalDate and LocalTime print as ISO (2026-11-11, 14:30) in every locale.
        fun dateList(now: LocalDateTime): String {
            val today = now.toLocalDate()
            fun weekday(offset: Long) =
                today.plusDays(offset).dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH)
            val lines = mutableListOf(
                "Today: ${weekday(0)} $today, ${now.toLocalTime().truncatedTo(ChronoUnit.MINUTES)}",
                "Tomorrow: ${weekday(1)} ${today.plusDays(1)}",
            )
            for (offset in 2L..6L) lines += "${weekday(offset)}: ${today.plusDays(offset)}"
            // Today's weekday name alone would be ambiguous, so the one a week from now gets "Next".
            lines += "Next ${weekday(7)}: ${today.plusDays(7)}"
            return lines.joinToString("\n")
        }
    }
}
