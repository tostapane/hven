// One chat's tools and the phone they act on, real or simulated. Chosen when the chat starts, so no tool can tell
// which one it has. A new chat makes a new one: nothing from an old conversation can be used.
package io.github.tostapane.hven

import java.time.ZonedDateTime
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive

// These act at once and keep Hven on screen.
private val quick = setOf("flashlight", "media_control", "volume")

// temporary: this chat doesn't read or write memories. canPick and ask: the user's side of the dialogs (ToolRunner.kt).
class Tools(private val phone: Phone, temporary: Boolean, canPick: Boolean, ask: suspend (ToolResult.Pending) -> Boolean) {
    private val calendar = CalendarTools(phone.calendar)
    private val contacts = ContactTools(phone.contacts)
    private val saved = SavedTools(phone.storage, phone.reminders, phone.clock)
    private val memory = MemoryTools(phone.memories.takeUnless { temporary }, phone.contacts)
    private val files = FileTools(phone.files)
    private val runner = ToolRunner(temporary, canPick, phone.permissions::granted, ask, phone.apps::keptScreen, ::execute)
    private lateinit var now: ZonedDateTime

    // message is only what the user typed: a number in shared text doesn't count as given by the user.
    // now: every call of this turn resolves dates from it, also after a permission or approval dialog, so what runs is
    // what the user saw.
    fun beginTurn(message: String, sharedText: Boolean, now: ZonedDateTime) {
        this.now = now
        runner.beginTurn(sharedText)
        calendar.beginTurn()
        saved.beginTurn()
        contacts.rememberUserText(message)
    }

    // Runs one call, with the dialogs it needs.
    suspend fun run(call: ToolCall, trace: Trace) = runner.run(call, trace)

    // askFirst: return NeedsApproval with exactly what would run.
    private fun execute(call: ToolCall, askFirst: Boolean, trace: Trace): ToolResult {
        fun approval(details: String? = null) = ToolResult.NeedsApproval(approvalText(call, details)) { execute(call, askFirst = false, trace) }
        if (call.name in CalendarTools.names) return calendar.run(call, askFirst, trace, now)
        if (call.name in SavedTools.names) {
            if (askFirst) saved.proposal(call, now)?.let { return approval(it) }
            trace.dispatch = "executed"
            return saved.run(call, now, trace)
        }
        if (askFirst && call.name in quick) return approval()
        if (call.name in MemoryTools.names || call.name in quick || !call.tool.action) {
            trace.dispatch = "executed"
            return runHere(call, trace)
        }
        val action = try {
            prepare(call, trace)
        } catch (e: NotPossible) {
            return ToolResult.Final(e.message!!, "not_possible")
        } catch (e: RuntimeException) {
            return storageError(e)
        }
        trace.resolved = action.details ?: action.line
        if (call.tool.confirm || action.confirmation != null) {
            return ToolResult.NeedsConfirmation(action.confirmation ?: action.line) { open(action, trace) }
        }
        return if (askFirst) ToolResult.NeedsApproval(approvalText(call, action.details)) { open(action, trace) } else open(action, trace)
    }

    // What doesn't need another app.
    private fun runHere(call: ToolCall, trace: Trace): ToolResult {
        val args = call.args
        return when (call.name) {
            in MemoryTools.names -> memory.run(call)
            "find_contact" -> try {
                contacts.find(args.text("name"), memory.find("person", args.text("name")))
            } catch (e: StorageException) {
                storageError(e)
            }
            "calculate", "days_until", "convert", "time_in", "current_datetime" -> Compute.run(call, now)
            "phone_status" -> ToolResult.Success(statusText(phone.device.status(), phone.media))
            "read_notifications" -> phone.notifications.read()
                ?.let { ToolResult.Success(noticeLines(it, args["app"]?.jsonPrimitive?.content, now.toLocalDate())) }
                ?: ToolResult.Error("Couldn't read the notifications. The user can try again in a moment.")
            "find_files" -> files.find(args.text("query"))
            "read_file" -> files.read(args.text("file"), trace)
            "flashlight" -> phone.device.switchLight(args.getValue("on").jsonPrimitive.boolean)
            "media_control" -> phone.media.control(args.text("action"))
            "volume" -> phone.media.change(args["direction"]?.jsonPrimitive?.content, args["percent"]?.jsonPrimitive?.int)
            else -> ToolResult.Error("Unknown tool.")
        }
    }

    // What another app does. Throws IllegalArgumentException with a message for the model when the request can't be prepared.
    private fun prepare(call: ToolCall, trace: Trace): AppAction {
        val args = call.args
        return when (call.name) {
            "set_timer" -> ClockTools.timer(args)
            "set_alarm" -> ClockTools.alarm(args, now)
            "stop_ringing_timers" -> ClockTools.stopRinging()
            "show_timers" -> ClockTools.showTimers()
            "call", "draft_email", "draft_message", "add_contact" -> contacts.prepare(
                call, person = args.find("to")?.takeIf(::isName)?.let { memory.find("person", it) },
                messagingApp = if (call.name == "draft_message") memory.messagingApp() else null, trace)
            "navigate" -> navigate(args, memory.place(args.text("destination")))
            "open_app" -> openApp(args.text("name"), phone.apps.installed())
            "web_search" -> webSearch(args)
            "open_file" -> files.open(args.text("file"), trace)
            "share_file" -> files.share(args.text("file"), trace)
            "share_text" -> shareText(args)
            "play_music" -> playMusic(args)
            "open_settings" -> openSettings(args.text("panel"))
            else -> throw IllegalArgumentException("Unknown tool.")
        }
    }

    // The only place that opens other apps, with exactly the request the user approved. Sent too late, the clock app would
    // set an alarm for tomorrow.
    private fun open(action: AppAction, trace: Trace): ToolResult {
        if (action.before?.isAfter(phone.clock()) == false) return ToolResult.Error("Not set: that time has passed in the meantime.")
        trace.dispatch = "executed"
        phone.apps.open(action.request)?.let { return ToolResult.Error(it) }
        return if (action.silent) ToolResult.Sent(action.line) else ToolResult.Final(action.line, "opened_app")
    }
}
