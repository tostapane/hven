// What the chat shows for each tool, instead of its name and arguments. "done" only says what Hven can know: it asked
// the clock for a timer, but can't see it ring.
package io.github.tostapane.hven

import androidx.compose.ui.graphics.vector.ImageVector

internal class ToolText(val icon: ImageVector, val doing: String, val done: String)

private val texts = mapOf(
    "set_timer" to ToolText(Icons.clock, "Setting a timer", "Asked the clock for a timer"),
    "stop_ringing_timers" to ToolText(Icons.clock, "Stopping the timer", "Asked the clock to stop the timer"),
    "show_timers" to ToolText(Icons.clock, "Opening the timers", "Opened the timers"),
    "set_alarm" to ToolText(Icons.clock, "Setting an alarm", "Asked the clock for an alarm"),
    "find_events" to ToolText(Icons.calendar, "Checking the calendar", "Checked the calendar"),
    "find_free_time" to ToolText(Icons.calendar, "Looking for free time", "Looked for free time"),
    "add_event" to ToolText(Icons.calendar, "Adding to the calendar", "Added to the calendar"),
    "edit_events" to ToolText(Icons.calendar, "Changing the calendar", "Changed the calendar"),
    "delete_events" to ToolText(Icons.calendar, "Deleting from the calendar", "Deleted from the calendar"),
    "find_contact" to ToolText(Icons.person, "Looking in the contacts", "Looked in the contacts"),
    "add_contact" to ToolText(Icons.person, "Preparing a contact", "Opened the new contact"),
    "call" to ToolText(Icons.person, "Starting the call", "Started the call"),
    "draft_message" to ToolText(Icons.message, "Writing a draft", "Opened the draft"),
    "draft_email" to ToolText(Icons.message, "Writing an email draft", "Opened the email draft"),
    "add_reminder" to ToolText(Icons.bell, "Setting a reminder", "Set a reminder"),
    "edit_reminder" to ToolText(Icons.bell, "Changing the reminder", "Changed the reminder"),
    "find_reminders" to ToolText(Icons.bell, "Checking the reminders", "Checked the reminders"),
    "delete_reminders" to ToolText(Icons.bell, "Deleting reminders", "Deleted reminders"),
    "add_note" to ToolText(Icons.note, "Saving a note", "Saved a note"),
    "find_notes" to ToolText(Icons.note, "Looking in the notes", "Looked in the notes"),
    "edit_note" to ToolText(Icons.note, "Changing the note", "Changed the note"),
    "delete_notes" to ToolText(Icons.note, "Deleting notes", "Deleted notes"),
    "add_to_list" to ToolText(Icons.list, "Adding to the list", "Added to the list"),
    "remove_from_list" to ToolText(Icons.list, "Removing from the list", "Removed from the list"),
    "show_list" to ToolText(Icons.list, "Reading the list", "Read the list"),
    "calculate" to ToolText(Icons.sum, "Calculating", "Calculated"),
    "days_until" to ToolText(Icons.calendar, "Counting the days", "Counted the days"),
    "convert" to ToolText(Icons.sum, "Converting", "Converted"),
    "time_in" to ToolText(Icons.clock, "Checking the time", "Checked the time"),
    "current_datetime" to ToolText(Icons.clock, "Checking the time", "Checked the time"),
    "open_app" to ToolText(Icons.device, "Opening the app", "Opened the app"),
    "navigate" to ToolText(Icons.compass, "Opening the map", "Opened the map"),
    "open_settings" to ToolText(Icons.device, "Opening the settings", "Opened the settings"),
    "phone_status" to ToolText(Icons.device, "Checking the phone", "Checked the phone"),
    "flashlight" to ToolText(Icons.device, "Switching the flashlight", "Switched the flashlight"),
    "media_control" to ToolText(Icons.music, "Controlling the player", "Asked the player"),
    "volume" to ToolText(Icons.music, "Changing the volume", "Changed the volume"),
    "play_music" to ToolText(Icons.music, "Asking for music", "Asked the music app"),
    "web_search" to ToolText(Icons.search, "Opening a web search", "Opened a web search"),
    "read_notifications" to ToolText(Icons.bell, "Reading the notifications", "Read the notifications"),
    "remember" to ToolText(Icons.memory, "Remembering", "Remembered"),
    "recall" to ToolText(Icons.memory, "Looking in the memory", "Looked in the memory"),
    "forget_memory" to ToolText(Icons.memory, "Forgetting", "Forgot"),
    "find_files" to ToolText(Icons.search, "Looking in the files", "Looked in the files"),
    "read_file" to ToolText(Icons.folder, "Reading a file", "Read a file"),
    "open_file" to ToolText(Icons.folder, "Opening a file", "Opened a file"),
    "share_file" to ToolText(Icons.share, "Sharing a file", "Opened the share menu"),
    "share_text" to ToolText(Icons.share, "Sharing a text", "Opened the share menu"),
)

// A new tool without its own words still shows something sensible.
internal fun toolText(name: String) = texts[name] ?: name.replace('_', ' ').replaceFirstChar(Char::uppercase)
    .let { ToolText(Icons.device, it, it) }

// What a tool reports without the ids, which only the model needs: "#11: Move the money" is "Move the money". Hven's ids start a
// line (numbered in Normalize.kt). The text of a file or a notification stays as it is.
internal fun withoutIds(tool: String, result: ToolResult.Finished) =
    if (result is ToolResult.Success && tool in setOf("read_file", "read_notifications")) result.line
    else result.line.replace(Regex("""^#\d+: """, RegexOption.MULTILINE), "")
