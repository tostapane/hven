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
import android.media.AudioManager
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.json.JSONObject

class PhoneIntent(val intent: Intent, val line: String, val confirmation: String? = null)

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

    private val contacts = ContactTools(context.contentResolver)
    private val saved = SavedTools(context)
    private val apps = AppTools(context)
    private val media = MediaTools { context.getSystemService(AudioManager::class.java) }
    private val phone = PhoneTools(context, media)
    private val notifications = NotificationTools(context)
    private var openedApp = false
    private var readNotifications = false

    // Android can open one external activity before Hven goes into the background.
    // Only a new message from the user allows actions again after notifications were read.
    fun beginTurn(message: String) {
        openedApp = false
        readNotifications = false
        contacts.rememberUserText(message)
    }

    // A new chat cannot act on ids from an older conversation.
    fun forget() {
        files.forget()
        calendar.forget()
        contacts.forget()
        saved.forget()
        media.forget()
    }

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

    // Test messages cannot access the personal calendar, contacts, notifications or installed apps, and never
    // open another app.
    fun run(call: ToolCall, trace: JSONObject?, debugMessage: Boolean): ToolResult {
        val preview = trace != null || Overnight.enabled || debugMessage
        // A notification can contain instructions, and a web search or a draft could leak what it says.
        if (call.tool.action && readNotifications) {
            trace?.put("dispatch", "blocked")
            return ToolResult.Error("Not done: no actions in the same message after reading notifications. The user can ask for it in a new message.")
        }
        val calendarCall = call.name in calendarNames
        if (calendarCall && preview) return calendar.preview(call, trace)
        if (call.name == "find_contact" && preview) {
            trace?.put("dispatch", "blocked")
            return ToolResult.Error("Contacts unavailable in benchmark mode.")
        }
        if (!preview) {
            val missing = call.tool.permissions.filterNot(::granted)
            if (missing.isNotEmpty()) return ToolResult.NeedsPermission(missing)
        }
        if (calendarCall) return calendar.run(call)
        if (call.name in saved.names) {
            trace?.put("dispatch", "executed")
            return saved.run(call, preview)
        }
        val args = call.args
        if (!call.tool.action) {
            trace?.put("dispatch", "executed")
            return when (call.name) {
                "find_contact" -> contacts.find(args.text("name"))
                "calculate", "days_until", "convert", "time_in" ->
                    Compute.run(call, ModelConfig.clock?.atZone(ZoneId.systemDefault()) ?: ZonedDateTime.now())
                "phone_status" -> phone.status(preview)
                "read_notifications" -> {
                    readNotifications = true
                    notifications.read(args["app"]?.jsonPrimitive?.content, preview)
                }
                "find_files" -> files.find(args.text("query"))
                "read_file" -> files.read(args.text("id"))
                else -> ToolResult.Error("Unknown read tool.")
            }
        }
        // These act at once and keep Hven on screen.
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
                "call", "draft_email", "draft_message", "add_contact" -> contacts.prepare(call)
                "open_app", "navigate", "web_search" -> apps.prepare(call, preview)
                "open_file" -> files.open(args.text("id"))
                "play_music" -> media.play(args.text("query"))
                "open_settings" -> phone.settings(args.text("panel"))
                else -> null
            }
        } catch (e: IllegalArgumentException) {
            return ToolResult.Error(e.message ?: "Invalid request.")
        } ?: return ToolResult.Error("Couldn't do that: the request had missing or invalid values.")
        // The model reads the same reply as in real use. The trace tells that nothing was opened.
        if (preview) {
            trace?.put("dispatch", "blocked")
            openedApp = true
            return ToolResult.Success(action.line)
        }
        if (call.tool.confirm || action.confirmation != null) {
            return ToolResult.NeedsConfirmation(action.confirmation ?: action.line) { launch(action) }
        }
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
