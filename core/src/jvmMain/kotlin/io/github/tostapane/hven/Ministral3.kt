// Ministral 3 14B Instruct 2512 as its chat template prints a chat (the GGUF's and Mistral's agree, 2026-12-20): <s>, our
// prompt in [SYSTEM_PROMPT], the tools as one JSON list in [AVAILABLE_TOOLS], [INST] turns, calls like
// [TOOL_CALLS]set_timer[ARGS]{"duration": "5m"} closed by </s>, results in [TOOL_RESULTS]. No thinking. Grammar: ministral3.gbnf.
package io.github.tostapane.hven

import io.github.tostapane.hven.ModelConfig.Companion.LAST_CALL
import io.github.tostapane.hven.ModelConfig.Companion.prompt
import java.time.LocalDateTime

// fileName: Unsloth's Q4_K_M or Q3_K_S. Everything else is the same for both files and every tool routing.
class Ministral3(override val fileName: String) : ModelConfig {
    // Mistral recommends "a temperature below 0.1" and gives no top-k or top-p: those are llama.cpp's defaults.
    override val temperature = 0.05f
    override val topK = 40
    override val topP = 0.95f
    override val presencePenalty = 0.0f
    // 6-8 GB: more than a phone's RAM can hold twice.
    override val repack = false
    override val grammarFile = "ministral3.gbnf"
    override val toolCallStart = "[TOOL_CALLS]"

    // The tokenizer adds <s> in front. The template's default system prompt, with the real date, is only for chats without one.
    override fun systemTurn(tools: List<Tool>) =
        "[SYSTEM_PROMPT]" + prompt.system + "[/SYSTEM_PROMPT][AVAILABLE_TOOLS]" + toolDefinitions(tools) + "[/AVAILABLE_TOOLS]"

    // The template's tojson of the tools: {"type": "function", "function": {...}} in a list, as Qwen writes each one.
    override fun toolDefinitions(tools: List<Tool>) = tools.joinToString(", ", "[", "]", transform = Qwen35::json)

    // The model's last answer ended with </s>, which stops generating and so isn't in its memory yet.
    override fun turn(userMessage: String, isFirstTurn: Boolean, now: LocalDateTime) = ModelConfig.Turn(
        before = (if (isFirstTurn) "" else "</s>") + "[INST]" + prompt.timeLine(now),
        userText = userMessage,
        after = "[/INST]",
    )

    // A call ends with </s> too; the model goes on right after the result.
    override fun toolResponse(tool: String, result: String, isLast: Boolean) = ModelConfig.Turn(
        before = "</s>[TOOL_RESULTS]",
        userText = result,
        after = (if (isLast) "\n$LAST_CALL" else "") + "[/TOOL_RESULTS]",
    )

    override val format = CallFormat.MINISTRAL
}
