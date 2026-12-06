// Gemma 4 E2B as its chat template prints a chat: <|turn> turns, tools as declarations, calls like
// <|tool_call>call:set_timer{minutes:5}<tool_call|>, results inside the model's own turn. Strings sit between
// <|"|> tokens. Thinking is off when the system turn has no <|think|>. Grammar: assets/gemma4.gbnf.
package io.github.tostapane.hven

import io.github.tostapane.hven.ModelConfig.Companion.LAST_CALL
import io.github.tostapane.hven.ModelConfig.Companion.SYSTEM_PROMPT
import io.github.tostapane.hven.ModelConfig.Companion.TOOLS
import io.github.tostapane.hven.ModelConfig.Companion.dateList
import java.time.LocalDateTime

object Gemma4 : ModelConfig {
    override val fileName = "gemma-4-E2B_q4_0-it.gguf"
    override val temperature = 1.0f
    override val topK = 64
    override val topP = 0.95f
    override val presencePenalty = 0.0f
    override val grammarFile = "gemma4.gbnf"
    override val toolCallStart = "<|tool_call>"

    private const val Q = "<|\"|>" // one token: Gemma's quote around strings

    // Our prompt, then the tools. The tokenizer adds <bos> in front.
    override val systemTurn by lazy {
        "<|turn>system\n" + SYSTEM_PROMPT + TOOLS.joinToString("") { "<|tool>" + declaration(it) + "<tool|>" } + "<turn|>\n"
    }

    // One tool, parameters in alphabetical order, e.g. declaration:set_alarm{description:<|"|>Set an alarm…<|"|>,
    // parameters:{properties:{hour:{description:<|"|>0-23<|"|>,type:<|"|>INTEGER<|"|>},…},required:[…],type:…}}
    fun declaration(tool: ModelConfig.Tool): String {
        val properties = tool.params.sortedBy { it.name }.joinToString(",") { p ->
            p.name + ":{" + (p.description?.let { "description:$Q$it$Q," } ?: "") + "type:$Q${p.type.uppercase()}$Q}"
        }
        val required = if (tool.required.isEmpty()) "" else "required:[" + tool.required.joinToString(",") { "$Q$it$Q" } + "],"
        return "declaration:${tool.name}{description:$Q${tool.description}$Q," +
            "parameters:{properties:{$properties},${required}type:${Q}OBJECT$Q}}"
    }

    // The model's last answer ended with <turn|>, which stops generating and so isn't in its memory yet.
    override fun turn(userMessage: String, isFirstTurn: Boolean, now: LocalDateTime) = ModelConfig.Turn(
        before = (if (isFirstTurn) "" else "<turn|>\n") + "<|turn>user\n" + dateList(now) + "\n\n",
        userText = userMessage,
        after = "<turn|>\n<|turn>model\n",
    )

    // After a call the model stops at <|tool_response>; the result follows it and the model's turn goes on.
    override fun toolResponse(tool: String, result: String, isLast: Boolean) = ModelConfig.Turn(
        before = "<|tool_response>response:$tool{value:$Q",
        userText = result + if (isLast) "\n$LAST_CALL" else "",
        after = "$Q}<tool_response|>",
    )

    // <|tool_call>call:find_files{query:<|"|>tax return<|"|>}<tool_call|>
    override fun parseToolCall(answer: String): ModelConfig.ToolCall? {
        val call = Regex("<\\|tool_call>call:(\\w+)\\{(.*)\\}<tool_call\\|>", RegexOption.DOT_MATCHES_ALL).find(answer) ?: return null
        val q = Regex.escape(Q)
        val args = Regex("(\\w+):(?:$q(.*?)$q|([^,}]*))", RegexOption.DOT_MATCHES_ALL)
            .findAll(call.groupValues[2])
            .associate { it.groupValues[1] to it.groupValues[2].ifEmpty { it.groupValues[3] } }
        return ModelConfig.ToolCall(call.groupValues[1], args)
    }
}
