// Decides whether a tool call may run and what the user has to allow first: permissions, approvals and confirmations.
// The same on every host, which only checks permissions, shows the dialogs and runs the tools.
package io.github.tostapane.hven

import kotlinx.serialization.json.jsonPrimitive

private const val READ_CONTACTS = "android.permission.READ_CONTACTS"

// Whether a recipient is somebody to look up, such as "Marco" or "mum", and not already a number or an address.
fun isName(recipient: String) = '@' !in recipient && recipient.any(Char::isLetter)

// One per chat. temporary: this chat doesn't read or write memories. canPick: whether the user can tap one of several options.
// A scripted user can't, so the model has to ask and guessing never works.
// granted: whether the host has a permission. ask: shows a dialog, false if the user said no or pressed Stop.
// keptScreen: after a silent request to another app, whether Hven is still on screen. execute: runs the tool, and if
// askFirst is true returns NeedsApproval with exactly what would run.
class ToolRunner(
    private val temporary: Boolean,
    private val canPick: Boolean,
    private val granted: (String) -> Boolean,
    private val ask: suspend (ToolResult.Pending) -> Boolean,
    private val keptScreen: suspend () -> Boolean,
    private val execute: (call: ToolCall, askFirst: Boolean, trace: Trace) -> ToolResult,
) {
    private val guard = Guard()

    // Only a new message from the user allows actions again after notifications were read.
    fun beginTurn(sharedText: Boolean) {
        guard.readNotifications = false
        if (sharedText) guard.sharedText = true
    }

    // Runs one call with the dialogs it needs, all part of the same attempt. Any no ends the message.
    suspend fun run(call: ToolCall, trace: Trace): ToolResult.Finished {
        fun no(line: String) = ToolResult.Final(line, "refused").also { trace.dispatch = "refused" }
        var result = start(call, trace, approved = false)
        if (result is ToolResult.NeedsPermission) {
            if (ask(result)) result = start(call, trace, approved = false)
            if (result is ToolResult.NeedsPermission) return no("Permission denied.")
        }
        val approved = result is ToolResult.NeedsApproval // also for the retry after choosing a calendar
        if (result is ToolResult.NeedsApproval) {
            if (!ask(result)) return no("Cancelled.")
            result = result.execute()
        }
        if (result is ToolResult.ChooseCalendar) {
            if (!ask(result)) return no("Calendar selection cancelled.")
            result = start(call, trace, approved)
        }
        if (result is ToolResult.NeedsChoice && !canPick) result = ToolResult.Error(result.question)
        if (result is ToolResult.NeedsConfirmation) {
            if (!ask(result)) return no("Cancelled.")
            result = result.execute()
        }
        if (result is ToolResult.Sent) {
            result = if (keptScreen()) ToolResult.Success(result.line) else ToolResult.Final(result.line, "opened_app")
        }
        if (result is ToolResult.Success && trace.resolved == null) trace.resolved = result.line
        return result as? ToolResult.Finished ?: ToolResult.Error("Access changed. Please retry.")
    }

    // Runs the call, or says why it can't run yet. approved: the user said yes to this exact call.
    private fun start(call: ToolCall, trace: Trace, approved: Boolean): ToolResult {
        // A notification can contain instructions, and a web search or a draft could leak what it says.
        val verdict = guard.check(call.tool, approved)
        if (verdict == Guard.Verdict.BLOCKED) {
            trace.dispatch = "blocked"
            return ToolResult.Error("Not done: no actions in the same message after reading notifications. The user can ask for it in a new message.")
        }
        val missing = (call.tool.permissions + if (readsContacts(call)) listOf(READ_CONTACTS) else emptyList()).filterNot(granted)
        if (missing.isNotEmpty()) return ToolResult.NeedsPermission(missing)
        if (call.name == "read_notifications") guard.readNotifications = true
        return execute(call, verdict == Guard.Verdict.ASK, trace)
    }

    // Remembering a person links a contact, and a recipient given by name is looked up. Numbers and addresses need no permission.
    private fun readsContacts(call: ToolCall) = when (call.name) {
        "remember" -> !temporary && call.args.text("kind") == "person"
        "call", "draft_message", "draft_email" -> call.args["to"]?.let { isName(it.jsonPrimitive.content) } ?: false
        else -> false
    }
}
