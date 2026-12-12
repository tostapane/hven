// Dispatch calls on the model thread. Every external action goes through the same
// benchmark, permission and confirmation checks before it reaches Android.
package io.github.tostapane.hven

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import org.json.JSONObject

class PhoneIntent(val intent: Intent, val line: String)

sealed interface ToolResult {
    sealed interface Finished : ToolResult { val line: String }
    class Success(override val line: String) : Finished
    class Error(override val line: String) : Finished
    sealed interface Pending : ToolResult
    class NeedsPermission(val permissions: List<String>) : Pending
    class NeedsConfirmation(val summary: String, val execute: () -> Finished) : Pending
    class ChooseCalendar(val calendars: Map<Long, String>, val select: (Long) -> Unit) : Pending
}

class Tools(private val context: Context, private val files: Files) {
    private val calendarNames = setOf("find_events", "add_event", "edit_events", "delete_events")
    private val calendar = CalendarTools(context.contentResolver)

    // A new chat cannot act on ids from an older conversation.
    fun forget() {
        files.forget()
        calendar.forget()
    }

    // Debug messages must never read the personal calendar or write to it.
    fun run(call: ToolCall, trace: JSONObject?, debugMessage: Boolean): ToolResult {
        val benchmark = trace != null || Overnight.enabled
        val calendarCall = call.name in calendarNames
        if (calendarCall && (benchmark || debugMessage)) return calendar.preview(call, trace)
        val missing = call.tool.permissions.filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            if (benchmark) return ToolResult.Error("Permission unavailable in benchmark mode.")
            return ToolResult.NeedsPermission(missing)
        }
        if (calendarCall) return calendar.run(call)
        val args = call.args
        if (!call.tool.action) {
            trace?.put("dispatch", "executed")
            return when (call.name) {
                "find_files" -> files.find(args.text("query"))
                "read_file" -> files.read(args.text("id"))
                else -> ToolResult.Error("Unknown read tool.")
            }
        }
        val action = when (call.name) {
            "set_timer" -> ClockTools.timer(args)
            "set_alarm" -> ClockTools.alarm(args)
            else -> null
        } ?: return ToolResult.Error("Couldn't do that: the request had missing or invalid values.")
        val intent = action.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (benchmark) {
            trace?.put("dispatch", "blocked")
            return ToolResult.Success(action.line)
        }
        return try {
            context.startActivity(intent)
            ToolResult.Success(action.line)
        } catch (e: ActivityNotFoundException) {
            ToolResult.Error("No app on this phone can handle it. ${action.line}")
        } catch (e: SecurityException) {
            ToolResult.Error("Android denied access.")
        }
    }
}
