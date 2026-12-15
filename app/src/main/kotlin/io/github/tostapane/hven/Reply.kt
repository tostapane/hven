// One message as the chat shows it. While the model writes, LiveReply sorts its raw text into reasoning, tool steps and
// answer, so control markers and tool calls never reach the screen. What the benchmarks record doesn't come from here.
package io.github.tostapane.hven

enum class StepState { RUNNING, DONE, FAILED, CANCELLED }

sealed interface Part {
    data class Reasoning(val text: String, val finished: Boolean) : Part
    data class Step(val tool: String, val state: StepState, val result: String = "") : Part
    data class Answer(val text: String) : Part
    data class Note(val text: String) : Part // from Hven, not from the model: why a reply ended early
}

// status: what is happening now, null once the reply is over or the answer is being written.
data class Message(
    val fromUser: Boolean, val text: String = "", val shared: String? = null, val parts: List<Part> = emptyList(), val status: String? = null,
)

// The model's thread writes it while the screen's thread may read it.
class LiveReply(config: ModelConfig) {
    private val open = config.reasoning.first
    private val close = config.reasoning.second
    private val callStart = config.toolCallStart
    private val parts = mutableListOf<Part>()
    private val output = StringBuilder() // what the model wrote since its last finished step
    private var reasoningSince = 0L
    private var over = false

    @Synchronized fun write(piece: String) {
        output.append(piece)
        if (reasoningSince == 0L && open in output) reasoningSince = System.nanoTime()
    }

    // The model finished a step: what comes next is a tool's result or the next step.
    @Synchronized fun stepDone() {
        parts += split(finished = true)
        output.clear()
        reasoningSince = 0L
    }

    @Synchronized fun begin(tool: String) { parts += Part.Step(tool, StepState.RUNNING) }

    // Some results end the reply: the user said no, or another app took over and the result says what is left to do.
    @Synchronized fun end(result: ToolResult.Finished) {
        val step = parts.removeAt(parts.lastIndex) as Part.Step
        val stop = (result as? ToolResult.Final)?.stop
        val state = when {
            stop == "refused" -> StepState.CANCELLED
            result is ToolResult.Success || stop == "opened_app" -> StepState.DONE
            else -> StepState.FAILED
        }
        val last = stop != null && state != StepState.CANCELLED
        parts += step.copy(state = state, result = if (last) "" else withoutIds(step.tool, result))
        if (last) parts += Part.Answer(result.line)
    }

    // note: why it ended early, if it did.
    @Synchronized fun finish(note: String?) {
        stepDone()
        if (note != null) parts += Part.Note(note)
        else if (parts.none { it is Part.Answer || it is Part.Step }) parts += Part.Note("The model gave no answer.")
        over = true
    }

    @Synchronized fun message(stopping: Boolean): Message {
        val now = parts + if (over) emptyList() else split(finished = false)
        val last = now.lastOrNull()
        return Message(fromUser = false, parts = now, status = when {
            over -> null
            stopping -> "Stopping…"
            last is Part.Step && last.state == StepState.RUNNING -> null // its row says so
            last is Part.Reasoning && !last.finished -> "Thinking… ${(System.nanoTime() - reasoningSince) / 1_000_000_000} s"
            callStart in output -> "Choosing what to do…"
            last is Part.Answer && output.isNotEmpty() -> null
            else -> "Reading…"
        })
    }

    // The reasoning and the visible text of one model step.
    private fun split(finished: Boolean): List<Part> {
        val text = output.toString().substringBefore(callStart)
        val start = text.indexOf(open)
        val end = text.indexOf(close)
        val reasoning = when {
            start >= 0 -> text.substring(start + open.length, if (end > start) end else text.length)
            end >= 0 -> text.take(end)
            else -> ""
        }
        val answer = when {
            end >= 0 -> text.substring(end + close.length)
            start >= 0 -> ""
            else -> if (finished) text else text.withoutPart(open)
        }
        return listOfNotNull(
            Part.Reasoning(reasoning.trim(), finished || end >= 0).takeIf { reasoning.isNotBlank() },
            Part.Answer(answer.trim()).takeIf { answer.isNotBlank() },
        )
    }

    // A marker can arrive in pieces: hides its beginning at the end of the text.
    private fun String.withoutPart(marker: String) =
        (minOf(marker.length - 1, length) downTo 2).firstOrNull { endsWith(marker.take(it)) }?.let(::dropLast) ?: this
}
