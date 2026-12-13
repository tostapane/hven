// The note, reminder and list tools, on Hven's own storage.
// Editing and deleting need ids shown in this chat and a confirmation.
package io.github.tostapane.hven

import java.time.DateTimeException
import java.time.ZonedDateTime
import kotlinx.serialization.json.*

private const val MAX_SHOWN = 10

private const val MAX_NOTE = 500

// "To-do", "todo list" and "to do" are the same list.
internal fun listKey(name: String) = normalize(name).removeSuffix("list").replace(" ", "")

// What the model reads when a request is wrong or the storage fails. Anything else is a bug.
internal fun storageError(e: RuntimeException) = ToolResult.Error(when (e) {
    is DateTimeException -> "Invalid date or time."
    is IllegalArgumentException -> e.message ?: "Invalid request."
    is StorageException -> "Couldn't use Hven's storage."
    else -> throw e
})

// One per chat: only the ids it has shown can be used.
class SavedTools(private val store: Storage, private val alarms: ReminderAlarms, private val clock: () -> ZonedDateTime) {
    private val shown = mutableSetOf<Long>()

    // What the approval dialog shows. Null if the request is invalid: run() says why.
    fun proposal(call: ToolCall, now: ZonedDateTime): String? =
        if (call.name != "add_reminder") argumentsText(call.args)
        else runCatching { schedule(call.args, now, Saved(0, text(call.args))).describe(now.zone) }.getOrNull()

    // now: the reference time of the turn.
    fun run(call: ToolCall, now: ZonedDateTime): ToolResult {
        val args = call.args
        return try {
            when (call.name) {
                "add_note" -> {
                    val note = store.add("note", Saved(0, text(args)))
                    shown += note.id
                    ToolResult.Success("Note saved, id ${note.id}.")
                }
                "add_reminder" -> addReminder(args, now)
                "edit_note" -> editNote(args)
                "edit_reminder" -> editReminder(args, now)
                "find_notes" -> find("note", args)
                "find_reminders" -> find("reminder", args)
                "delete_notes" -> delete("note", args)
                "delete_reminders" -> delete("reminder", args)
                else -> list(call)
            }
        } catch (e: RuntimeException) {
            storageError(e)
        }
    }

    private fun text(args: JsonObject, key: String = "text") = args.text(key).trim().also { require(it.isNotEmpty()) { "Give the text." } }

    private fun addReminder(args: JsonObject, now: ZonedDateTime): ToolResult {
        val new = schedule(args, now, Saved(0, text(args)))
        require(!new.isDue(clock())) { "Not saved: that time has passed in the meantime." }
        requireNotifications()
        val reminder = store.add("reminder", new)
        shown += reminder.id
        alarms.refresh()
        return ToolResult.Success("Reminder set: " + line(reminder) + lateWarning())
    }

    private fun requireNotifications() = require(alarms.canShow()) {
        "Not saved: the user must turn on Reminders in Hven's notification settings."
    }

    private fun lateWarning() =
        if (alarms.canBeExact()) "" else "\nAndroid blocks exact alarms for Hven: it may ring an hour late or more."

    // Changes the reminder itself, and with it every repeat. What the call leaves out stays.
    private fun editReminder(args: JsonObject, now: ZonedDateTime): ToolResult {
        val old = item("reminder", args)
        val text = if ("text" in args) text(args) else old.text
        val new = schedule(args, now, old).copy(text = text)
        requireNotifications()
        return edit("reminder", old, new)
    }

    // Replaces the text of a note, or adds a line to it.
    private fun editNote(args: JsonObject): ToolResult {
        require(("text" in args) != ("append" in args)) { "Give either text or append." }
        val old = item("note", args)
        val text = if ("text" in args) text(args) else old.text + "\n" + text(args, "append")
        require(text.length <= MAX_NOTE) { "Notes can have $MAX_NOTE characters and this one would have ${text.length}. Save another note instead." }
        return edit("note", old, old.copy(text = text))
    }

    // The one item an edit is about.
    private fun item(kind: String, args: JsonObject): Saved {
        val id = args.getValue("id").jsonPrimitive.long
        return requireNotNull(store.all(kind).find { it.id == id && id in shown }) { "Unknown $kind id. Use find_${kind}s first." }
    }

    // Saves only if the item is still as the dialog showed it: a reminder may have rung in the meantime.
    private fun edit(kind: String, old: Saved, new: Saved): ToolResult {
        require(new != old) { "Nothing to change." }
        val execute = {
            try {
                require(new.at == old.at && new.moment == old.moment || !new.isDue(clock())) { "Not changed: that time has already passed." }
                require(store.replace(old, new)) { "Not changed: the $kind was different by then. Use find_${kind}s again." }
                if (kind == "reminder") alarms.refresh()
                ToolResult.Success("Changed: " + line(new) + if (kind == "reminder") lateWarning() else "")
            } catch (e: RuntimeException) {
                storageError(e)
            }
        }
        val series = if (old.days.isEmpty()) "" else "\n\nThis changes every repeat."
        return ToolResult.NeedsConfirmation("Change:\n${line(old)}\n\nTo:\n${line(new)}$series", execute)
    }

    private fun line(item: Saved) = "id ${item.id}: ${item.describe(clock().zone)}"

    // Items with every word of the query: newest notes first, soonest reminders first.
    private fun find(kind: String, args: JsonObject): ToolResult {
        val words = normalize(args["query"]?.jsonPrimitive?.content.orEmpty()).split(' ')
        val all = store.all(kind).let { if (kind == "note") it.reversed() else it.sortedBy { item -> item.ringTime(clock().zone) } }
        val found = all.filter { item -> words.all { it in normalize(item.text) } }
        if (found.isEmpty()) return ToolResult.Success("No ${kind}s found.")
        val first = found.take(MAX_SHOWN)
        shown += first.map { it.id }
        val more = if (found.size > MAX_SHOWN) "\n${found.size - MAX_SHOWN} more not shown." else ""
        return ToolResult.Success(first.joinToString("\n", transform = ::line) + more)
    }

    private fun delete(kind: String, args: JsonObject): ToolResult {
        val ids = args.getValue("ids").jsonArray.map { it.jsonPrimitive.long }.toSet()
        val items = store.all(kind).filter { it.id in ids && it.id in shown }
        require(items.size == ids.size) { "Unknown $kind id. Use find_${kind}s first." }
        val execute = {
            try {
                store.delete(items)
                if (kind == "reminder") alarms.refresh()
                ToolResult.Success("Deleted ${items.size} $kind(s).")
            } catch (e: RuntimeException) {
                storageError(e)
            }
        }
        val series = if (items.all { it.days.isEmpty() }) "" else "\n\nRepeating reminders are deleted with every repeat."
        return ToolResult.NeedsConfirmation("Delete:\n" + items.joinToString("\n", transform = ::line) + series, execute)
    }

    // A list exists while it has items: adding to a new name starts one.
    private fun list(call: ToolCall): ToolResult {
        val lists = store.all("list").groupBy { listKey(it.list!!) }
        val asked = call.args["list"]?.jsonPrimitive?.content?.trim() ?: return ToolResult.Success(
            lists.values.joinToString("\n") { "${it[0].list}: ${it.size} item(s)" }.ifEmpty { "No lists." })
        val current = lists[listKey(asked)].orEmpty()
        val name = current.firstOrNull()?.list ?: asked
        if (call.name != "add_to_list") require(current.isNotEmpty()) {
            "No list called '$asked'. " + if (lists.isEmpty()) "There are no lists." else "Lists: ${lists.values.joinToString { it[0].list!! }}."
        }
        fun contents(items: List<String>) = "$name: ${items.joinToString().ifEmpty { "no items left." }}"
        val before = current.map { it.text }
        if (call.name == "show_list") return ToolResult.Success(contents(before))

        val items = call.args.getValue("items").jsonArray.map { it.jsonPrimitive.content.trim() }
            .filter { it.isNotEmpty() }.distinctBy(::normalize)
        require(items.isNotEmpty()) { "Give the items." }
        val (present, absent) = items.partition { item -> before.any { normalize(it) == normalize(item) } }
        if (call.name == "add_to_list") {
            for (item in absent) store.add("list", Saved(0, item, list = name))
            val already = if (present.isEmpty()) "" else "Already on the list: ${present.joinToString()}. "
            return ToolResult.Success(already + contents(before + absent))
        }
        require(absent.isEmpty()) { "Not on the list: ${absent.joinToString()}. ${contents(before)}" }
        val (gone, left) = current.partition { old -> items.any { normalize(it) == normalize(old.text) } }
        store.delete(gone)
        return ToolResult.Success(contents(left.map { it.text }))
    }

    companion object {
        val names = setOf("add_note", "find_notes", "edit_note", "delete_notes", "add_reminder", "find_reminders",
            "edit_reminder", "delete_reminders", "add_to_list", "remove_from_list", "show_list")
    }
}
