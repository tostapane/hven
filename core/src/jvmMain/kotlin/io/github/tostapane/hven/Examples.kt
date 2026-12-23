// Example chats, an experiment (evaluation/examples.yaml): read right after the system turn, as if they had happened, and saved
// with it. They show a small model when to call a tool and when only to talk. Only for prompts without a clock line.
package io.github.tostapane.hven

import java.time.LocalDateTime

// call and result: null in a chat that only talks.
class Example(val message: String, val answer: String, val call: ToolCall? = null, val result: String = "")

// The chats as this model writes them, one after the other.
fun ModelConfig.write(examples: List<Example>) = examples.joinToString("") { example ->
    fun text(turn: ModelConfig.Turn) = turn.before + turn.userText + turn.after
    require(ModelConfig.prompt.timeLine(LocalDateTime.MIN).isEmpty()) { "Examples need a prompt without a clock line." }
    text(turn(example.message, isFirstTurn = true, LocalDateTime.MIN)) +
        example.call?.let { write(it) + text(toolResponse(it.name, example.result, isLast = false)) }.orEmpty() + example.answer + "<|im_end|>\n"
}
