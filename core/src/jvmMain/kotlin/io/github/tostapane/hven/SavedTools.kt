// The note, reminder and list tools, on Hven's own storage. Editing finds the item by its words or by an #id shown in this chat,
// deleting only by id. Both need a confirmation.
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
    private val appended = mutableSetOf<Pair<Long, String>>() // in this message: the same line must not be added twice

    // A new message from the user.
    fun beginTurn() = appended.clear()

    // What the approval dialog shows. Null if the request is invalid: run() says why.
    fun proposal(call: ToolCall, now: ZonedDateTime): String? =
        if (call.name != "add_reminder") argumentsText(call.args)
        else runCatching { schedule(call.args, now, Saved(0, text(call.args))).describe(now.zone) }.getOrNull()

    // now: the reference time of the turn.
    fun run(call: ToolCall, now: ZonedDateTime, trace: Trace): ToolResult {
        val args = call.args
        return try {
            when (call.name) {
                "add_note" -> {
                    val note = store.add("note", Saved(0, text(args)))
                    shown += note.id
                    ToolResult.Success("Note saved, #${note.id}.")
                }
                "add_reminder" -> addReminder(args, now)
                "edit_note" -> editNote(args, trace)
                "edit_reminder" -> editReminder(args, now, trace)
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
    private fun editReminder(args: JsonObject, now: ZonedDateTime, trace: Trace): ToolResult {
        val old = item("reminder", args.text("reminder"), trace)
        val text = if ("text" in args) text(args) else old.text
        val new = schedule(args, now, old).copy(text = text)
        requireNotifications()
        return edit("reminder", old, new)
    }

    // Replaces the text of a note, or adds a line to it.
    private fun editNote(args: JsonObject, trace: Trace): ToolResult {
        require(("text" in args) != ("append" in args)) { "Give either text or append." }
        val old = item("note", args.text("note"), trace)
        val line = if ("append" in args) text(args, "append") else null
        require(line == null || old.id to line !in appended) { ALREADY_DONE }
        val text = if (line == null) text(args) else old.text + "\n" + line
        require(text.length <= MAX_NOTE) { "Notes can have $MAX_NOTE characters and this one would have ${text.length}. Save another note instead." }
        return edit("note", old, old.copy(text = text)) { if (line != null) appended += old.id to line }
    }

    // The one item an edit is about: an #id shown in this chat, or the only item with all these words. Finding it by words doesn't
    // show its id, so it can't be deleted with it.
    private fun item(kind: String, reference: String, trace: Trace): Saved {
        val (number, text) = shownId(reference) ?: (null to "")
        val id = number?.toLong()
        val found = if (id != null) store.all(kind).filter { it.id == id && id in shown } else matching(kind, reference)
        if (id == null) {
            require(normalize(reference).isNotEmpty()) { "Say which $kind." }
            trace.lookup = Lookup("find_${kind}s", found.joinToString("\n") { numbered(it.id, it.describe(clock().zone)) }.ifEmpty { "No ${kind}s found." })
        }
        require(id == null || found.isNotEmpty()) { "Unknown $kind id. Use find_${kind}s first." }
        require(found.isNotEmpty()) { "No $kind has the words '$reference'. Nothing was changed. Try fewer words, or ask the user which $kind." }
        require(found.size == 1) { "Several ${kind}s match '$reference':\n${show(found)}\nNothing was changed. Ask the user which one, then use its #id." }
        val shown = found[0].describe(clock().zone)
        require(oneLine(text) in oneLine(shown)) {
            "${numbered(found[0].id, shown)}\nThat isn't '$text'. Nothing was changed. Use only the #id of the right $kind, or search with find_${kind}s."
        }
        trace.target = "${found[0].id}"
        return found[0]
    }

    // How the text written after an #id is compared with the item: without capitals, accents and line breaks.
    private fun oneLine(text: String) = unaccented(text).replace(Regex("\\s+"), " ").trim()

    // Saves only if the item is still as the dialog showed it: a reminder may have rung in the meantime.
    private fun edit(kind: String, old: Saved, new: Saved, done: () -> Unit = {}): ToolResult {
        require(new != old) { "Nothing to change." }
        val execute = {
            try {
                require(new.at == old.at && new.moment == old.moment || !new.isDue(clock())) { "Not changed: that time has already passed." }
                require(store.replace(old, new)) { "Not changed: the $kind was different by then. Use find_${kind}s again." }
                if (kind == "reminder") alarms.refresh()
                done()
                ToolResult.Success("Changed: " + line(new) + if (kind == "reminder") lateWarning() else "")
            } catch (e: RuntimeException) {
                storageError(e)
            }
        }
        val series = if (old.days.isEmpty()) "" else "\n\nThis changes every repeat."
        return ToolResult.NeedsConfirmation("Change:\n${old.describe(clock().zone)}\n\nTo:\n${new.describe(clock().zone)}$series", execute)
    }

    // "#3: Paint for the shed". Without the id if this chat hasn't shown it.
    private fun line(item: Saved) = item.describe(clock().zone).let { if (item.id in shown) numbered(item.id, it) else it }

    // The first of these items with their ids, which can be used from now on.
    private fun show(items: List<Saved>): String {
        val first = items.take(MAX_SHOWN)
        shown += first.map { it.id }
        return first.joinToString("\n", transform = ::line) + if (items.size > MAX_SHOWN) "\n${items.size - MAX_SHOWN} more not shown." else ""
    }

    // Items with every word of the query: newest notes first, soonest reminders first.
    private fun matching(kind: String, query: String): List<Saved> {
        val words = normalize(query).split(' ')
        val all = store.all(kind).let { if (kind == "note") it.reversed() else it.sortedBy { item -> item.ringTime(clock().zone) } }
        return all.filter { item -> words.all { it in normalize(item.text) } }
    }

    private fun find(kind: String, args: JsonObject) =
        ToolResult.Success(matching(kind, args.find("query").orEmpty()).let { if (it.isEmpty()) "No ${kind}s found." else show(it) })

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
        return ToolResult.NeedsConfirmation("Delete:\n" + items.joinToString("\n") { it.describe(clock().zone) } + series, execute)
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
