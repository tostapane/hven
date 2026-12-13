// What a tool call comes to: a result for the model, or something the user has to answer first.
package io.github.tostapane.hven

import kotlinx.serialization.json.JsonObject

sealed interface ToolResult {
    sealed interface Finished : ToolResult { val line: String }
    class Success(override val line: String) : Finished
    class Error(override val line: String) : Finished
    // Ends the message, the model only reads it with the next one: the user said no, another app took over, or nobody
    // knows whether a change was saved. stop: which, for the benchmark.
    class Final(override val line: String, val stop: String) : Finished
    // A silent request went out. Whoever runs the tool checks that Hven is still on screen.
    class Sent(val line: String) : ToolResult
    sealed interface Pending : ToolResult
    class NeedsPermission(val permissions: List<String>) : Pending
    open class NeedsConfirmation(val summary: String, val execute: () -> ToolResult) : Pending
    // Picking one of the options is the confirmation: select gets its index, then execute runs.
    // question: what the model reads instead when nobody can tap one.
    class NeedsChoice(summary: String, val options: List<String>, val select: (Int) -> Unit, val question: String, execute: () -> Finished) :
        NeedsConfirmation(summary, execute)
    // Runs only if the user approves it, because this chat contains shared text (Guard.kt).
    class NeedsApproval(val summary: String, val execute: () -> ToolResult) : Pending
    class ChooseCalendar(val calendars: Map<Long, String>, val select: (Long) -> Unit) : Pending
}

// What happened to one call, for the benchmark's records.
class Trace {
    var dispatch = "skipped" // then blocked, refused or executed
    var resolved: String? = null // what the call's words came to: days, an address, an app
    var event: JsonObject? = null // the event add_event would save
}
