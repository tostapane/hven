// Limits on the model's reasoning, only for experiments on the laptop (scenario_run.py --thinking). Hven itself never limits it.
// Results so far: ../documentation/HVEN-REASONING-RESULTS.md. The C++ side is inference/thinking.h.
package io.github.tostapane.hven

// method: the number in thinking.h. "cap:128" ends the reasoning after 128 tokens; "odds:32" doubles the odds of ending it every
// 32 tokens.
class Thinking(internal val method: Int, internal val value: Float) {
    override fun toString() = "${METHODS[method - 1]}:${value.toInt()}"

    companion object {
        private val METHODS = listOf("cap", "odds")

        fun parse(text: String): Thinking {
            val (name, value) = text.split(":").also { require(it.size == 2) { "Use e.g. cap:128 or odds:32, not $text." } }
            require(name in METHODS && value.toInt() > 0) { "Use e.g. cap:128 or odds:32, not $text." }
            return Thinking(METHODS.indexOf(name) + 1, value.toFloat())
        }
    }
}

// Which one each reply of a message uses: right after an action that worked, or any other time. null leaves it unrestricted.
class ThinkingPlan(val ordinary: Thinking?, val afterAction: Thinking?)
