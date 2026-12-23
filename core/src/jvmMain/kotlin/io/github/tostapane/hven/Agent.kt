// The agent loop, the same for every model: the model writes, Kotlin runs the tool it calls, the model reads the result
// and goes on until it answers. Also keeps the conversation, to rebuild the model's context when it runs out of space.
package io.github.tostapane.hven

import io.github.tostapane.hven.ModelConfig.Turn
import java.time.ZonedDateTime
import kotlinx.serialization.json.JsonObject

// The model as the loop sees it: text to read, and a context that fills up. The real one is ModelRun, tests script one.
interface Model {
    val systemTokens: Int
    fun used(): Int // tokens in the context now
    fun count(turn: Turn): Int
    fun read(turn: Turn) // without answering
    // Reads the turn, then writes up to limit tokens. afterAction: the turn is the result of an action that worked.
    fun write(turn: Turn, limit: Int, afterAction: Boolean, show: (String) -> Unit): Reply
    val hasTools: Boolean get() = true // whether the system prompt in the context lists the tools (Gate.WIPE)
    fun restart(tools: Boolean = hasTools) // back to only the system prompt, the one with the tools or the one without
    fun block(on: Boolean) {} // on: the next replies can't call anything
    fun allow(tools: List<Tool>) {} // the calls the next replies may write (tool routing); can throw EngineError
}

// What changes in a message that may not act, an experiment on needless calls in chat (../documentation/specs/act-gate.md). A small
// classifier outside the agent decides. BLOCK: the model can't start a call. WIPE: also, its system prompt has no tools.
enum class Gate { BLOCK, WIPE }

// Why the model stopped writing.
enum class Ending { DONE, TOKEN_LIMIT, CONTEXT_FULL, ERROR }

class Reply(val text: String, val tokens: Int, val ending: Ending)

// The engine failed: what the context holds is unknown.
class EngineError(message: String) : Exception(message)

// ran: false if Kotlin refused the call without trying it. malformed: the call couldn't be read, so its args are empty.
class Attempt(val call: ToolCall, val result: ToolResult.Finished, val ran: Boolean, val malformed: Boolean = false)

// One selector call of tool routing (Router.kt), never a phone call. before: the selector chosen earlier in the message.
// shown: the tools it made available, none if refused. tokens: its result's. write: which of the message's replies it was.
class Selection(val name: String, val before: String?, val shown: List<String>, val result: ToolResult.Finished, val tokens: Int, val write: Int)

class Rebuild(val keptTokens: Int, val keptExchanges: Int, val droppedExchanges: Int, val taskTokens: Int, val ms: Double)

// How one user message went. stop: why it ended. closedBy: the limit after which no more tools could run.
class Report {
    var stop = ""
    var answer: String? = null
    var closedBy: String? = null
    var rebuild: Rebuild? = null
    var writtenTokens = 0
    var contextPeak = 0
    val attempts = mutableListOf<Attempt>()
    val routing = mutableListOf<Selection>()

    // What certainly happened, from the tools and not from the model.
    val done get() = attempts.filter { it.call.tool.action && it.result is ToolResult.Success }.map { it.result.line }
}

// routing: which tools the model sees in each message (Router.kt). The app keeps DIRECT, and no gate.
class Agent(
    private val config: ModelConfig, catalog: List<Tool>, private val limits: Limits, routing: ToolRouting = ModelConfig.routing,
    private val gate: Gate? = ModelConfig.gate,
) {
    private val router = Router(routing, catalog)

    private class Step(val text: String, val call: ToolCall, val result: String, val isLast: Boolean)

    private class Exchange(val message: String, val now: ZonedDateTime) {
        val steps = mutableListOf<Step>()
        var answer = "" // empty while it runs, or if it was cut
    }

    private val history = mutableListOf<Exchange>()
    // What the model has to read before it writes again. Usually one turn. A message that ended on a tool's result
    // leaves it here for the next one.
    private val unread = mutableListOf<Turn>()

    // A new chat.
    fun forget() {
        history.clear()
        unread.clear()
    }

    // Runs one user message. runTool executes a call, asking the user if needed. mayAct: false if the gate says it's only chat.
    suspend fun run(
        model: Model, message: String, now: ZonedDateTime, stopped: () -> Boolean, show: (String) -> Unit,
        mayAct: Boolean = true, runTool: suspend (ToolCall) -> ToolResult.Finished,
    ): Report {
        val report = Report()
        val exchange = Exchange(message, now)
        try {
            if (gate != null) model.block(!mayAct)
            if (gate == Gate.WIPE && model.hasTools != mayAct) changePrompt(model, mayAct)
            unread += config.turn(message, unread.isEmpty() && model.used() == model.systemTokens, now.toLocalDateTime())
            history += exchange
            report.stop = loop(model, exchange, report, stopped, show, mayAct, runTool)
            finish(exchange, report)
        } catch (e: EngineError) {
            report.stop = "error"
            forget()
            val _ = runCatching { model.restart(tools = true) }
        }
        return report
    }

    // Starts again from the other system prompt. The model then reads the whole conversation again, without its reasoning. What was
    // still unread is part of it.
    private fun changePrompt(model: Model, tools: Boolean) {
        model.restart(tools)
        unread.clear()
        history.forEachIndexed { i, old ->
            unread += turns(old, isFirst = i == 0, whole = true)
            if (old.answer.isEmpty()) unread += Turn("", UNFINISHED, "")
        }
    }

    private suspend fun loop(
        model: Model, exchange: Exchange, report: Report, stopped: () -> Boolean, show: (String) -> Unit, mayAct: Boolean,
        runTool: suspend (ToolCall) -> ToolResult.Finished,
    ): String {
        val repeats = Repeats(exchange.now)
        var failures = 0
        var afterAction = false
        var chosen: Tool? = null // the selector of this message, kept if the context is rebuilt
        var calls = 0 // selectors included
        while (true) {
            val room = makeRoom(model, exchange, report)
            if (room < limits.answerTokens) return "context_full"
            while (unread.size > 1 && !stopped()) {
                model.read(unread.first())
                unread.removeAt(0)
            }
            if (stopped()) return "stopped"
            val left = limits.messageTokens - report.writtenTokens - if (report.closedBy == null) limits.answerTokens else 0
            val limit = minOf(limits.stepTokens, left, room)
            val tools = router.available(chosen)
            if (router.routing != ToolRouting.DIRECT) model.allow(tools)
            val reply = model.write(unread.removeAt(0), limit, afterAction, show)
            report.writtenTokens += reply.tokens
            report.contextPeak = maxOf(report.contextPeak, model.used())
            if (stopped()) return "stopped"
            // Only a finished reply can call a tool: a cut one may lack part of what the user asked.
            when (reply.ending) {
                Ending.DONE -> {}
                Ending.CONTEXT_FULL -> return "context_full"
                Ending.TOKEN_LIMIT -> return when (limit) {
                    limits.stepTokens -> "step_tokens"
                    left -> "message_tokens"
                    else -> "context_full"
                }
                Ending.ERROR -> throw EngineError("generate")
            }
            // A message that may not act can still spell a call with ordinary tokens. It isn't run: it's only text.
            val name = if (mayAct) config.format.calledName(reply.text) else null
            if (name == null) {
                exchange.answer = reply.text.substringAfterLast("</think>").trim()
                report.answer = exchange.answer
                return "answered"
            }
            val parsed = config.format.parse(reply.text, tools)
            val call = parsed ?: ToolCall(router.find(name) ?: Tool.unknown(name), JsonObject(emptyMap()))
            // A selector, also malformed or not offered now, is never a phone call. Direct mode has no selectors.
            val selector = router.routing != ToolRouting.DIRECT && router.isSelector(call.tool)
            val unparsed = ToolResult.Error(if (tools.any { it.name == name }) unreadable(name) else "Not run: $name isn't available now.")
            val result: ToolResult.Finished
            if (selector) {
                result = when {
                    report.closedBy != null -> NO_MORE_CALLS
                    parsed == null -> unparsed
                    else -> router.select(call.tool, chosen, config::toolDefinitions)
                }
                afterAction = false
            } else {
                val refusal = when {
                    report.closedBy != null -> NO_MORE_CALLS
                    parsed == null -> unparsed
                    else -> repeats.check(call)
                }
                result = refusal ?: runTool(call)
                report.attempts += Attempt(call, result, ran = refusal == null, malformed = parsed == null)
                if (parsed != null) repeats.add(call, result)
                afterAction = refusal == null && call.tool.action && result is ToolResult.Success
            }

            calls++
            failures = if (result is ToolResult.Success) 0 else failures + 1
            if (report.closedBy == null) report.closedBy = when {
                calls >= limits.attempts -> "attempts"
                failures >= limits.failures -> "failures"
                limits.messageTokens - report.writtenTokens < 2 * limits.answerTokens -> "message_tokens"
                else -> null
            }
            val step = Step(reply.text.substring(reply.text.lastIndexOf(config.toolCallStart)), call, result.line, report.closedBy != null)
            exchange.steps += step
            val response = config.toolResponse(call.name, result.line, step.isLast)
            unread += response
            if (selector) {
                val shown = if (result is ToolResult.Success) router.shows(call.tool).map { it.name } else emptyList()
                report.routing += Selection(call.name, chosen?.name, shown, result, model.count(response), write = calls - 1)
                if (result is ToolResult.Success) chosen = call.tool
            }
            if (result is ToolResult.Final) {
                exchange.answer = result.line
                return result.stop
            }
        }
    }

    // Leaves the conversation ready for the next message.
    private fun finish(exchange: Exchange, report: Report) {
        if (report.stop == "context_full" && exchange.steps.isEmpty() && unread.isNotEmpty()) {
            // The model never read this message: as if it hadn't been sent.
            history.remove(exchange)
            unread.removeAt(unread.lastIndex)
            return
        }
        if (exchange.answer.isEmpty() && exchange.steps.isNotEmpty()) {
            exchange.answer = (listOf(UNFINISHED) + report.done).joinToString("\n")
        }
        if (unread.isNotEmpty()) unread += Turn("", exchange.answer.ifEmpty { UNFINISHED }, "")
    }

    // Returns how many tokens are left once the model has read what is waiting. If a whole step doesn't fit, rebuilds the
    // context first, once per message: the system prompt, the latest exchanges that fit, and all of the current one.
    // It only reads text: no tool runs again.
    private fun makeRoom(model: Model, exchange: Exchange, report: Report): Int {
        fun size(turns: List<Turn>) = turns.sumOf(model::count)
        val room = limits.context - model.used() - size(unread)
        if (room >= limits.stepTokens || report.rebuild != null) return room
        val task = size(turns(exchange, isFirst = false, whole = true))
        val free = limits.context - model.systemTokens - task
        if (free < limits.answerTokens) return room // the current message alone doesn't fit
        val kept = mutableListOf<Exchange>()
        var keptTokens = 0
        for (old in history.dropLast(1).asReversed()) {
            if (old.answer.isEmpty()) continue
            val tokens = size(turns(old, isFirst = false, whole = false))
            if (keptTokens + tokens > minOf(limits.historyTokens, free - limits.stepTokens)) break
            keptTokens += tokens
            kept.add(0, old)
        }
        if (free - keptTokens <= room) return room

        val start = System.nanoTime()
        val dropped = history.size - 1 - kept.size
        history.clear()
        history += kept + exchange
        unread.clear()
        unread += turns(exchange, isFirst = kept.isEmpty(), whole = true)
        model.restart()
        kept.forEachIndexed { i, old -> turns(old, isFirst = i == 0, whole = false).forEach(model::read) }
        report.rebuild = Rebuild(keptTokens, kept.size, dropped, task, (System.nanoTime() - start) / 1e6)
        return limits.context - model.used() - size(unread)
    }

    // An exchange as the model reads it again, without its reasoning. Not whole: long results of reads are cut, and the
    // model can look them up again. The user's words and the results stay plain text (Turn.userText).
    private fun turns(exchange: Exchange, isFirst: Boolean, whole: Boolean) = buildList {
        add(config.turn(exchange.message, isFirst, exchange.now.toLocalDateTime()))
        for (step in exchange.steps) {
            val cut = !whole && !step.call.tool.action && step.result.length > SHORT_RESULT
            add(Turn(step.text, "", ""))
            add(config.toolResponse(step.call.name, if (cut) step.result.take(SHORT_RESULT) + "… (shortened)" else step.result, whole && step.isLast))
        }
        if (exchange.answer.isNotEmpty()) add(Turn("", exchange.answer, ""))
    }
}

private const val SHORT_RESULT = 200 // characters
private const val UNFINISHED = "Not finished." // stands for an answer that was cut

// Ends the message: the tools are closed (Limits).
private val NO_MORE_CALLS get() = ToolResult.Final("Not run: no more tool calls for this message.", "tool_limit")

// What the model reads after a whole call that doesn't parse. Fixed text: the model's own words aren't repeated back.
internal fun unreadable(tool: String) =
    "Not run: this $tool call couldn't be read. Use only its listed arguments, give the required ones and leave out empty values."

// What a call that creates something comes to, whatever words it used: "1h" and "60m" are the same timer.
// Null for the other calls, and for invalid ones.
private fun created(call: ToolCall, now: ZonedDateTime): String? = runCatching {
    when (call.name) {
        "set_timer" -> timerText(call.args)
        "set_alarm" -> alarmText(resolveAlarm(call.args, now), now)
        "add_event" -> CalendarEvent.create(call.args, now).describe()
        "add_reminder" -> schedule(call.args, now, Saved(0, call.args.text("text").trim())).describe(now.zone)
        else -> null
    }
}.getOrNull()

// The calls of one user message, to refuse those that repeat an action or can't bring anything new.
internal class Repeats(private val now: ZonedDateTime) {
    private val done = mutableSetOf<String>()
    private val read = mutableSetOf<String>()
    private val failed = mutableSetOf<String>()

    private fun key(call: ToolCall) = call.name + (created(call, now)?.lowercase() ?: call.args.toSortedMap())

    // Null: the call can run.
    fun check(call: ToolCall): ToolResult.Error? = when (key(call)) {
        in done -> ToolResult.Error(ALREADY_DONE)
        in read -> ToolResult.Error("Nothing changed since the same call above: use that result.")
        in failed -> ToolResult.Error("The same call just failed. Change the arguments or tell the user.")
        else -> null
    }

    // A read can run again after an action, and a failed call after any other call that worked.
    fun add(call: ToolCall, result: ToolResult.Finished) {
        when {
            result !is ToolResult.Success -> failed += key(call)
            call.tool.action -> {
                read.clear()
                failed.clear()
                if (!call.tool.repeatable) done += key(call)
            }
            else -> {
                failed.clear()
                read += key(call)
            }
        }
    }
}
