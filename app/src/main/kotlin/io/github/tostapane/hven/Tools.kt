// Dispatch calls on the model thread. Every external action goes through the same
// benchmark, permission and confirmation checks before it reaches Android.
package io.github.tostapane.hven

import android.Manifest
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.SQLException
import android.media.AudioManager
import java.time.ZonedDateTime
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.json.JSONObject

// details: what the approval dialog shows when the call's arguments don't say it all (see approvalText).
class PhoneIntent(val intent: Intent, val line: String, val confirmation: String? = null, val details: String? = null)

sealed interface ToolResult {
    sealed interface Finished : ToolResult { val line: String }
    class Success(override val line: String) : Finished
    class Error(override val line: String) : Finished
    sealed interface Pending : ToolResult
    class NeedsPermission(val permissions: List<String>) : Pending
    open class NeedsConfirmation(val summary: String, val execute: () -> Finished) : Pending
    // Picking one of the options is the confirmation: select gets its index, then execute runs.
    class NeedsChoice(summary: String, val options: List<String>, val select: (Int) -> Unit, execute: () -> Finished) :
        NeedsConfirmation(summary, execute)
    // Runs only if the user approves it, because this chat contains shared text (Guard.kt).
    class NeedsApproval(val summary: String, val execute: () -> ToolResult) : Pending
    class ChooseCalendar(val calendars: Map<Long, String>, val select: (Long) -> Unit) : Pending
}

class Tools(private val context: Context, private val files: Files) {
    private val calendar = CalendarTools(PhoneCalendar(context.contentResolver))

    private val contacts = ContactTools(PhoneContacts(context.contentResolver))
    private val saved = SavedTools(context)
    private val memory = MemoryTools(contacts::search)
    private val apps = AppTools(context)
    private val media = MediaTools { context.getSystemService(AudioManager::class.java) }
    private val phone = PhoneTools(context, media)
    private val notifications = NotificationTools(context)
    private var openedApp = false
    private var temporary = false
    private var now = ModelConfig.now()
    private val guard = Guard()

    // Android can open one external activity before Hven goes into the background.
    // Only a new message from the user allows actions again after notifications were read. message is only what the
    // user typed: a number in shared text doesn't count as given by the user.
    // temporary: this chat doesn't read or write memories. now: every call of this turn resolves dates from it, also
    // after a permission or approval dialog, so what runs is what the user saw.
    fun beginTurn(message: String, sharedText: Boolean, temporary: Boolean, now: ZonedDateTime) {
        this.now = now
        openedApp = false
        this.temporary = temporary
        guard.readNotifications = false
        if (sharedText) guard.sharedText = true
        contacts.rememberUserText(message)
    }

    // A new chat cannot act on ids from an older conversation.
    fun forget(keepTestData: Boolean = false) {
        guard.sharedText = false
        files.forget()
        calendar.forget()
        contacts.forget()
        saved.forget(keepTestData)
        memory.forget()
        media.forget()
    }

    private fun memories(preview: Boolean): Memories? = if (temporary) null else saved.store(preview)

    // For the Memory screen. The user acts without the model here, so Guard doesn't apply.
    fun savedMemories(): List<Memory> = saved.store(preview = false).memories()

    fun editMemory(old: Memory, key: String, value: String): ToolResult {
        val permission = Manifest.permission.READ_CONTACTS
        if (old.kind == "person" && !granted(permission)) return ToolResult.NeedsPermission(listOf(permission))
        return memory.edit(saved.store(preview = false), old, key, value)
    }

    fun forgetMemories(items: List<Memory>): ToolResult = memory.forget(saved.store(preview = false), items)

    // Before Android 13 notifications need no permission, but the user can still turn them off.
    // Access to other apps' notifications is a switch in Android's settings, not a normal permission.
    private fun granted(permission: String): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java)
        return when (permission) {
            Manifest.permission.POST_NOTIFICATIONS -> manager.areNotificationsEnabled()
            Manifest.permission.BIND_NOTIFICATION_LISTENER_SERVICE ->
                manager.isNotificationListenerAccessGranted(ComponentName(context, NotificationReader::class.java))
            else -> context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        }
    }

    // Test messages cannot access the personal calendar, contacts, memories, notifications or installed apps, and never
    // open another app. approved: the user said yes to this exact call.
    // The trace keeps the model's arguments and what they resolved to, so a test can tell whose mistake it was.
    fun run(call: ToolCall, trace: JSONObject?, debugMessage: Boolean, approved: Boolean): ToolResult =
        dispatch(call, trace, debugMessage, approved).also {
            if (it is ToolResult.Success && trace?.has("resolved") == false) trace.put("resolved", it.line)
        }

    private fun dispatch(call: ToolCall, trace: JSONObject?, debugMessage: Boolean, approved: Boolean): ToolResult {
        val preview = trace != null || Overnight.enabled || debugMessage
        // A notification can contain instructions, and a web search or a draft could leak what it says.
        val verdict = guard.check(call.tool, preview, approved)
        if (verdict == Guard.Verdict.BLOCKED) {
            trace?.put("dispatch", "blocked")
            return ToolResult.Error("Not done: no actions in the same message after reading notifications. The user can ask for it in a new message.")
        }
        if (!preview) {
            val linksContact = !temporary && call.name == "remember" && call.args.text("kind") == "person"
            val needed = call.tool.permissions + if (linksContact) listOf(Manifest.permission.READ_CONTACTS) else emptyList()
            val missing = needed.filterNot(::granted)
            if (missing.isNotEmpty()) return ToolResult.NeedsPermission(missing)
        }
        val ask = verdict == Guard.Verdict.ASK
        fun approval(details: String? = null) =
            ToolResult.NeedsApproval(approvalText(call, details)) { run(call, trace, debugMessage, approved = true) }
        if (call.name in calendar.names) {
            if (ask) calendar.proposal(call.args, now)?.let { return approval(it) }
            trace?.put("dispatch", "executed")
            return calendar.run(call, preview, trace, now)
        }
        if (call.name in saved.names) {
            if (ask) saved.proposal(call, now)?.let { return approval(it) }
            trace?.put("dispatch", "executed")
            return saved.run(call, preview, now)
        }
        if (call.name in memory.names) {
            trace?.put("dispatch", "executed")
            return memory.run(call, memories(preview), preview)
        }
        val args = call.args
        if (!call.tool.action) {
            trace?.put("dispatch", "executed")
            return when (call.name) {
                "find_contact" -> try {
                    contacts.find(args.text("name"), memory.find(memories(preview), "person", args.text("name")), preview)
                } catch (e: SQLException) {
                    storageError(e)
                }
                "calculate", "days_until", "convert", "time_in" -> Compute.run(call, now)
                "phone_status" -> phone.status(preview)
                "read_notifications" -> {
                    guard.readNotifications = true
                    notifications.read(args["app"]?.jsonPrimitive?.content, preview)
                }
                "find_files" -> files.find(args.text("query"))
                "read_file" -> files.read(args.text("id"))
                else -> ToolResult.Error("Unknown read tool.")
            }
        }
        // These act at once and keep Hven on screen.
        if (ask && call.name in setOf("flashlight", "media_control", "volume")) return approval()
        val done = when (call.name) {
            "flashlight" -> phone.flashlight(args.getValue("on").jsonPrimitive.boolean, preview)
            "media_control" -> media.control(args.text("action"), preview)
            "volume" -> media.volume(args["direction"]?.jsonPrimitive?.content, args["percent"]?.jsonPrimitive?.int, preview)
            else -> null
        }
        if (done != null) {
            trace?.put("dispatch", if (preview) "blocked" else "executed")
            return done
        }
        if (openedApp) return ToolResult.Error("Return to Hven before opening another app.")
        val action = try {
            when (call.name) {
                "set_timer" -> ClockTools.timer(args)
                "set_alarm" -> ClockTools.alarm(args)
                "stop_ringing_timers" -> ClockTools.stopRinging()
                "show_timers" -> ClockTools.showTimers()
                "call", "draft_email", "add_contact" -> contacts.prepare(call)
                "draft_message" -> contacts.prepare(call, memory.messagingApp(memories(preview)))
                "navigate" -> apps.prepare(call, preview, memory.place(memories(preview), args.text("destination")))
                "open_app", "web_search" -> apps.prepare(call, preview)
                "open_file" -> files.open(args.text("id"))
                "share_file" -> files.share(args.text("id"))
                "share_text" -> shareText(context, args.text("text"))
                "play_music" -> media.play(args.text("query"))
                "open_settings" -> phone.settings(args.text("panel"))
                else -> null
            }
        } catch (e: RuntimeException) {
            return storageError(e)
        } ?: return ToolResult.Error("Couldn't do that: the request had missing or invalid values.")
        // The model reads the same reply as in real use. The trace tells that nothing was opened,
        // and what would have been: the real address, app and recipient.
        if (preview) {
            trace?.put("dispatch", "blocked")?.put("resolved", action.details ?: action.line)
            openedApp = true
            return ToolResult.Success(action.line)
        }
        if (call.tool.confirm || action.confirmation != null) {
            return ToolResult.NeedsConfirmation(action.confirmation ?: action.line) { launch(action) }
        }
        if (ask) return ToolResult.NeedsApproval(approvalText(call, action.details)) { launch(action) }
        return launch(action)
    }

    // Callers must pass the exact Intent the user approved.
    private fun launch(action: PhoneIntent): ToolResult.Finished {
        return try {
            context.startActivity(action.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            openedApp = true
            ToolResult.Success(action.line)
        } catch (e: ActivityNotFoundException) {
            ToolResult.Error("No app on this phone can handle that request.")
        } catch (e: SecurityException) {
            ToolResult.Error("Android denied access.")
        }
    }
}
