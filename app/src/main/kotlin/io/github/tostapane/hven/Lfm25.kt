// LFM2.5-8B-A1B (Liquid AI, a mixture of experts) as its chat template prints a chat: ChatML turns, tools as one
// JSON list in the system turn, Python-like calls <|tool_call_start|>[set_timer(minutes=5)]<|tool_call_end|>,
// results in a "tool" turn. The model reasons first, in <think>...</think>: thinking = true lets it, false bans
// both tokens so it can't. Grammar: assets/lfm25.gbnf.
package io.github.tostapane.hven

import io.github.tostapane.hven.ModelConfig.Companion.LAST_CALL
import io.github.tostapane.hven.ModelConfig.Companion.SYSTEM_PROMPT
import io.github.tostapane.hven.ModelConfig.Companion.TOOLS
import io.github.tostapane.hven.ModelConfig.Companion.dateList
import io.github.tostapane.hven.ModelConfig.Companion.toolJson
import java.time.LocalDateTime

// fileName: Liquid's Q4_0, or Unsloth's UD-IQ3_XXS (experts at 2-3 bits, attention at 6; 3.27 GB), UD-Q2_K_XL
// (2.93 GB) or UD-Q3_K_M (3.94 GB).
class Lfm25(val thinking: Boolean, override val fileName: String = Q4_FILE_NAME) : ModelConfig {
    companion object {
        const val Q4_FILE_NAME = "LFM2.5-8B-A1B-Q4_0.gguf"
    }

    // Liquid's recommended settings.
    override val temperature = 0.2f
    override val topK = 80
    override val topP = 1.0f
    override val presencePenalty = 0.0f
    override val repeatPenalty = 1.05f
    // 3.3-4.8 GB doesn't fit in the phone's RAM: the experts stay in the file and the OS reads them on demand.
    override val repack = false
    override val grammarFile = "lfm25.gbnf"
    override val toolCallStart = "<|tool_call_start|>"
    override val bannedTokens: List<String> get() = if (thinking) emptyList() else listOf("<think>", "</think>")

    override val systemTurn by lazy {
        "<|im_start|>system\n" + SYSTEM_PROMPT + "\nList of tools: [" + TOOLS.joinToString(", ", transform = ::toolJson) +
            "]<|im_end|>\n"
    }

    // The model's last answer ended with <|im_end|>, which stops generating and so isn't in its memory yet.
    override fun turn(userMessage: String, isFirstTurn: Boolean, now: LocalDateTime) = ModelConfig.Turn(
        before = (if (isFirstTurn) "" else "<|im_end|>\n") + "<|im_start|>user\n" + dateList(now) + "\n\n",
        userText = userMessage,
        after = "<|im_end|>\n<|im_start|>assistant\n",
    )

    override fun toolResponse(tool: String, result: String, isLast: Boolean) = ModelConfig.Turn(
        before = "<|im_end|>\n<|im_start|>tool\n",
        userText = result,
        after = (if (isLast) "\n$LAST_CALL" else "") + "<|im_end|>\n<|im_start|>assistant\n",
    )

    // <|tool_call_start|>[add_calendar_event(title="Dentist", date="2026-12-04", start="10:00")]<|tool_call_end|>
    // Strings come in double or single quotes (the template prints single ones).
    override fun parseToolCall(answer: String): ModelConfig.ToolCall? {
        val call = Regex("<\\|tool_call_start\\|>\\[(\\w+)\\((.*)\\)]<\\|tool_call_end\\|>", RegexOption.DOT_MATCHES_ALL)
            .find(answer) ?: return null
        val args = Regex("(\\w+)=(?:\"([^\"]*)\"|'([^']*)'|([^,)]*))")
            .findAll(call.groupValues[2])
            .associate { it.groupValues[1] to (it.groupValues[2] + it.groupValues[3] + it.groupValues[4]) }
        return ModelConfig.ToolCall(call.groupValues[1], args)
    }
}
