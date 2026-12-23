// LFM2.5-8B-A1B (Liquid AI, a mixture of experts) as its chat template prints a chat: ChatML turns, tools as one
// JSON list in the system turn, Python-like calls <|tool_call_start|>[set_timer(minutes=5)]<|tool_call_end|>,
// results in a "tool" turn. The model reasons first, in <think>...</think>: thinking = true lets it, false bans
// both tokens so it can't. Grammar: lfm25.gbnf.
package io.github.tostapane.hven

import io.github.tostapane.hven.ModelConfig.Companion.LAST_CALL
import io.github.tostapane.hven.ModelConfig.Companion.prompt
import java.time.LocalDateTime
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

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

    override fun systemTurn(tools: List<Tool>) =
        "<|im_start|>system\n" + prompt.system + "\nList of tools:" + prompt.toolList.render(tools) + "<|im_end|>\n"

    override fun chatTurn() = "<|im_start|>system\n$ONLY_TALKING<|im_end|>\n"

    override fun write(call: ToolCall) =
        "<|tool_call_start|>[${call.name}(" + call.args.entries.joinToString(", ") { (name, value) -> "$name=${quoted(value)}" } + ")]<|tool_call_end|>"

    // Texts in single quotes, the rest as JSON.
    private fun quoted(value: JsonElement) = if (value is JsonPrimitive && value.isString) "'${value.content}'" else promptJson(value)

    override fun toolDefinitions(tools: List<Tool>) = prompt.toolList.render(tools).trim()

    // The model's last answer ended with <|im_end|>, which stops generating and so isn't in its memory yet.
    override fun turn(userMessage: String, isFirstTurn: Boolean, now: LocalDateTime) = ModelConfig.Turn(
        before = (if (isFirstTurn) "" else "<|im_end|>\n") + "<|im_start|>user\n" + prompt.timeLine(now),
        userText = userMessage,
        after = "<|im_end|>\n<|im_start|>assistant\n",
    )

    override fun toolResponse(tool: String, result: String, isLast: Boolean) = ModelConfig.Turn(
        before = "<|im_end|>\n<|im_start|>tool\n",
        userText = result,
        after = (if (isLast) "\n$LAST_CALL" else "") + "<|im_end|>\n<|im_start|>assistant\n",
    )

    override val format = CallFormat.LFM
}
