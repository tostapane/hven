// Ways of showing the tools to LFM in its system prompt, under comparison (documentation/CURRENT.md). They only change what
// the model reads: the catalog, the output grammar and how calls run are always the same.
package io.github.tostapane.hven

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

enum class ToolList(val render: (List<Tool>) -> String) {
    // The format LFM was trained with, with every description.
    NATIVE({ tools -> tools.joinToString(", ", " [", "]") { promptJson(it.schema) } }),
    // set_timer(duration: string, label?: string)
    SIGNATURES({ tools -> tools.joinToString("\n", "\n", transform = ::signature) }),
    // set_timer(duration: string, label?: string) # Start a countdown for a given duration.
    // Selectors keep their own description, already short.
    COMMENTED({ tools -> tools.joinToString("\n", "\n") { "${signature(it)} # ${toolComments[it.name] ?: it.schema.text("description")}" } }),
}

private fun signature(tool: Tool) = arguments(tool).joinToString(", ", "${tool.name}(", ")") { (name, type) -> "$name: $type" }

// Every argument with its type. "?" marks the optional ones.
private fun arguments(tool: Tool) = tool.properties.map { (name, schema) -> (if (name in tool.required) name else "$name?") to type(schema.jsonObject) }

// "string", "up|down", "integer[]" or "(monday|tuesday)[]"
private fun type(schema: JsonObject): String {
    schema["items"]?.let { items -> return type(items.jsonObject).let { if ('|' in it) "($it)[]" else "$it[]" } }
    return schema["enum"]?.jsonArray?.joinToString("|") { (it as JsonPrimitive).content } ?: schema.text("type")
}

// What each tool does, in 5 to 8 words and without sample values. Tools that are easily confused say what sets them apart.
internal val toolComments = mapOf(
    "set_timer" to "Start a countdown timer in the clock app.",
    "stop_ringing_timers" to "Stop all timers that are ringing now.",
    "show_timers" to "Open the clock app's list of timers.",
    "set_alarm" to "Set a clock alarm within a day.",
    "find_events" to "Find calendar events and get their ids.",
    "find_free_time" to "Find free time between calendar events.",
    "add_event" to "Save a new event in the calendar.",
    "edit_events" to "Move or change events already in the calendar.",
    "delete_events" to "Delete calendar events by their ids.",
    "find_contact" to "Find a contact's phone number and email.",
    "add_contact" to "Prepare a new contact to be saved.",
    "call" to "Call a contact or number after confirmation.",
    "draft_message" to "Prepare a message to a contact or number.",
    "draft_email" to "Prepare an email to a contact or address.",
    "add_reminder" to "Remind the user to do something later.",
    "edit_reminder" to "Change a reminder that is already saved.",
    "find_reminders" to "List upcoming reminders and get their ids.",
    "delete_reminders" to "Delete saved reminders by their ids.",
    "add_note" to "Save a separate, new text note.",
    "find_notes" to "Find saved notes and get their ids.",
    "edit_note" to "Add to or replace a saved note.",
    "delete_notes" to "Delete saved notes by their ids.",
    "add_to_list" to "Add items to a named list.",
    "remove_from_list" to "Remove items from a named list.",
    "show_list" to "Show a list's items or all list names.",
    "calculate" to "Compute the result of an arithmetic expression.",
    "days_until" to "Count the days from today to a date.",
    "convert" to "Convert a value from one unit to another.",
    "time_in" to "Get the time in a city or here.",
    "open_app" to "Open an installed app by its name.",
    "navigate" to "Open the maps app on a destination.",
    "open_settings" to "Open a page of the phone's settings.",
    "phone_status" to "Read battery, connections, volume and free storage.",
    "flashlight" to "Turn the phone's flashlight on or off.",
    "media_control" to "Control the music or video now playing.",
    "volume" to "Change the media volume by step or percentage.",
    "play_music" to "Play music that matches a search.",
    "web_search" to "Search the web for public information only.",
    "read_notifications" to "Read the phone's recent notifications.",
    "remember" to "Keep something about the user for later chats.",
    "recall" to "Look up saved memories about the user.",
    "forget_memory" to "Delete saved memories by their ids.",
    "find_files" to "Find the user's own documents and bills.",
    "read_file" to "Read the user's own document or bill.",
    "open_file" to "Show the user's own file or photo.",
    "share_file" to "Open the share menu for a file.",
    "share_text" to "Open the share menu for some text.",
    "current_datetime" to "Get the current local date and time.",
)
