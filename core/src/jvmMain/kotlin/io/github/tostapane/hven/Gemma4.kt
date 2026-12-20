// Gemma 4 E2B as its chat template prints a chat: <|turn> turns, tools as declarations, calls like
// <|tool_call>call:set_timer{minutes:5}<tool_call|>, results inside the model's own turn. Strings sit between
// <|"|> tokens. Thinking is off when the system turn has no <|think|>. Grammar: gemma4.gbnf.
package io.github.tostapane.hven

import io.github.tostapane.hven.ModelConfig.Companion.LAST_CALL
import io.github.tostapane.hven.ModelConfig.Companion.prompt
import java.time.LocalDateTime
import kotlinx.serialization.json.*

object Gemma4 : ModelConfig {
    override val fileName = "gemma-4-E2B_q4_0-it.gguf"
    override val temperature = 1.0f
    override val topK = 64
    override val topP = 0.95f
    override val presencePenalty = 0.0f
    override val grammarFile = "gemma4.gbnf"
    override val toolCallStart = "<|tool_call>"
    override val reasoning get() = "<|channel>thought" to "<channel|>"

    private const val Q = "<|\"|>" // one token: Gemma's quote around strings

    // Our prompt, then the tools. The tokenizer adds <bos> in front.
    override fun systemTurn(tools: List<Tool>) =
        "<|turn>system\n" + prompt.system + tools.joinToString("") { "<|tool>" + declaration(it) + "<tool|>" } + "<turn|>\n"

    // In a result, without the <|tool> markers, which would be plain text there.
    override fun toolDefinitions(tools: List<Tool>) = tools.joinToString("\n", transform = ::declaration)

    // One tool, parameters in alphabetical order, e.g. declaration:set_alarm{description:<|"|>Set an alarm…<|"|>,
    // parameters:{properties:{hour:{description:<|"|>0-23<|"|>,type:<|"|>INTEGER<|"|>},…},required:[…],type:…}}
    fun declaration(tool: Tool): String {
        val names = tool.properties.keys.sorted()
        val properties = if (names.isEmpty()) "" else names.joinToString(",", "properties:{", "},") { name ->
            "$name:" + property(tool.properties.getValue(name).jsonObject)
        }
        val required = if (tool.required.isEmpty()) "" else "required:[" + tool.required.joinToString(",") { "$Q$it$Q" } + "],"
        return "declaration:${tool.name}{description:$Q${tool.schema.text("description")}$Q," +
            "parameters:{$properties${required}type:${Q}OBJECT$Q}}"
    }

    // Gemma quotes strings with its own token and capitalizes schema types.
    private fun property(schema: JsonObject): String = buildList {
        schema["description"]?.let { add("description:$Q${it.jsonPrimitive.content}$Q") }
        schema["enum"]?.let { add("enum:" + it.jsonArray.joinToString(",", "[", "]") { v -> "$Q${v.jsonPrimitive.content}$Q" }) }
        schema["items"]?.let { add("items:" + property(it.jsonObject)) }
        add("type:$Q${schema.text("type").uppercase()}$Q")
    }.joinToString(",", "{", "}")

    // The model's last answer ended with <turn|>, which stops generating and so isn't in its memory yet.
    override fun turn(userMessage: String, isFirstTurn: Boolean, now: LocalDateTime) = ModelConfig.Turn(
        before = (if (isFirstTurn) "" else "<turn|>\n") + "<|turn>user\n" + prompt.timeLine(now),
        userText = userMessage,
        after = "<turn|>\n<|turn>model\n",
    )

    // After a call the model stops at <|tool_response>; the result follows it and the model's turn goes on.
    override fun toolResponse(tool: String, result: String, isLast: Boolean) = ModelConfig.Turn(
        before = "<|tool_response>response:$tool{value:$Q",
        userText = result + if (isLast) "\n$LAST_CALL" else "",
        after = "$Q}<tool_response|>",
    )

    override val format = CallFormat.GEMMA
}
