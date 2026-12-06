// Qwen3.5-2B as its chat template prints a chat: ChatML turns, tools as JSON lines, XML-style calls,
// tool results in a user turn, thinking off with an empty <think> block. Grammar: assets/qwen35.gbnf.
package io.github.tostapane.hven

import io.github.tostapane.hven.ModelConfig.Companion.LAST_CALL
import io.github.tostapane.hven.ModelConfig.Companion.SYSTEM_PROMPT
import io.github.tostapane.hven.ModelConfig.Companion.TOOLS
import io.github.tostapane.hven.ModelConfig.Companion.dateList
import io.github.tostapane.hven.ModelConfig.Companion.toolJson
import java.time.LocalDateTime

object Qwen35 : ModelConfig {
    override val fileName = "Qwen3.5-2B-Q4_K_M.gguf"
    override val temperature = 1.0f
    override val topK = 20
    override val topP = 1.0f
    override val presencePenalty = 2.0f
    override val grammarFile = "qwen35.gbnf"
    override val toolCallStart = "<tool_call>"

    // Qwen's tool instructions, copied word for word from the chat template in the GGUF.
    private const val TOOL_INSTRUCTIONS =
        "If you choose to call a function ONLY reply in the following format with NO suffix:\n\n" +
        "<tool_call>\n<function=example_function_name>\n<parameter=example_parameter_1>\nvalue_1\n</parameter>\n" +
        "<parameter=example_parameter_2>\nThis is the value for the second parameter\nthat can span\nmultiple lines\n" +
        "</parameter>\n</function>\n</tool_call>\n\n" +
        "<IMPORTANT>\nReminder:\n" +
        "- Function calls MUST follow the specified format: an inner <function=...></function> block must be nested within <tool_call></tool_call> XML tags\n" +
        "- Required parameters MUST be specified\n" +
        "- You may provide optional reasoning for your function call in natural language BEFORE the function call, but NOT after\n" +
        "- If there is no function call available, answer the question like normal with your current knowledge and do not tell the user about function calls\n" +
        "</IMPORTANT>"

    // Tools, instructions, our prompt: the order the template uses when tools are present.
    override val systemTurn by lazy {
        "<|im_start|>system\n# Tools\n\nYou have access to the following functions:\n\n<tools>\n" +
            TOOLS.joinToString("\n", transform = ::json) + "\n</tools>\n\n" + TOOL_INSTRUCTIONS + "\n\n" +
            SYSTEM_PROMPT + "<|im_end|>\n"
    }

    // One tool in Qwen's wrapper: {"type": "function", "function": {"name": "set_alarm", ...}}
    fun json(tool: ModelConfig.Tool) = "{\"type\": \"function\", \"function\": " + toolJson(tool) + "}"

    // Opens the model's answer, with thinking off.
    private const val ASSISTANT_START = "<|im_start|>assistant\n<think>\n\n</think>\n\n"

    override fun turn(userMessage: String, isFirstTurn: Boolean, now: LocalDateTime) = ModelConfig.Turn(
        before = (if (isFirstTurn) "" else "<|im_end|>\n") + "<|im_start|>user\n" + dateList(now) + "\n\n",
        userText = userMessage,
        after = "<|im_end|>\n$ASSISTANT_START",
    )

    override fun toolResponse(tool: String, result: String, isLast: Boolean) = ModelConfig.Turn(
        before = "<|im_end|>\n<|im_start|>user\n<tool_response>\n",
        userText = result,
        after = "\n</tool_response>" + (if (isLast) "\n$LAST_CALL" else "") + "<|im_end|>\n$ASSISTANT_START",
    )

    // <tool_call>\n<function=set_alarm>\n<parameter=hour>\n7\n</parameter>\n...</function>\n</tool_call>
    override fun parseToolCall(answer: String): ModelConfig.ToolCall? {
        val call = Regex("<tool_call>(.*)</tool_call>", RegexOption.DOT_MATCHES_ALL)
            .find(answer)?.groupValues?.get(1) ?: return null
        val name = Regex("<function=([^>]+)>").find(call)?.groupValues?.get(1) ?: return null
        val args = Regex("<parameter=([^>]+)>\n(.*?)\n</parameter>", RegexOption.DOT_MATCHES_ALL)
            .findAll(call)
            .associate { it.groupValues[1] to it.groupValues[2] }
        return ModelConfig.ToolCall(name, args)
    }
}
