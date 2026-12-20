// The limits of the agent loop, in one place. A model can have its own (ModelConfig.limits), then a phone (deviceLimits),
// and a benchmark run overrides any of them by name from adb (MainActivity).
package io.github.tostapane.hven

data class Limits(
    val context: Int = 16384, // tokens the model can hold: system prompt, conversation, results and answers
    val attempts: Int = 16, // tool calls per user message, selectors included (Router.kt)
    val stepTokens: Int = 1536, // the longest one model step can be, thinking included. The longest good one had 1,213
    val messageTokens: Int = 4096, // what the model can write for one user message, over every step
    val answerTokens: Int = 512, // kept free for the final answer
    val historyTokens: Int = 512, // older conversation to read again when the context is rebuilt
    val failures: Int = 3, // failed calls in a row before the model has to answer
) {
    // The names used by adb, the benchmark plans and the records.
    fun byName() = mapOf("context" to context, "attempts" to attempts, "step_tokens" to stepTokens, "message_tokens" to messageTokens,
        "answer_tokens" to answerTokens, "history_tokens" to historyTokens, "failures" to failures)

    // value gets a name and the current limit, and returns the one to use.
    fun override(value: (String, Int) -> Int) = Limits(value("context", context), value("attempts", attempts),
        value("step_tokens", stepTokens), value("message_tokens", messageTokens), value("answer_tokens", answerTokens),
        value("history_tokens", historyTokens), value("failures", failures))

    // What is wrong with them, or null. Checked before loading the model.
    fun invalid(): String? = when {
        historyTokens < 0 || (byName() - "history_tokens").values.any { it < 1 } -> "Limits must be positive."
        stepTokens < answerTokens -> "A step needs room for an answer: step_tokens is below answer_tokens."
        messageTokens < 2 * answerTokens -> "message_tokens must be at least twice answer_tokens."
        else -> null
    }

    // The same once the model is loaded. loaded: the context llama.cpp made. trained: the longest the model knows.
    fun unfit(loaded: Int, trained: Int, systemTokens: Int): String? = when {
        loaded < context -> "Asked for a context of $context tokens and got $loaded."
        context > trained -> "This model supports $trained tokens of context, not $context."
        systemTokens + stepTokens >= context -> "The system prompt takes $systemTokens of $context tokens and leaves no room to answer."
        else -> null
    }
}

// Limits of a phone, by Build.MODEL. Filled in from benchmarks.
val deviceLimits = mapOf<String, (Limits) -> Limits>()
