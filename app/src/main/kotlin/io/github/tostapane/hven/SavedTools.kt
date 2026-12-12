// The note, reminder and list tools, on Hven's own storage (Store.kt).
// Deleting needs ids shown in this chat and a confirmation. Test messages use a table in memory.
package io.github.tostapane.hven

import android.content.Context
import android.database.SQLException
import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlinx.serialization.json.*

private const val MAX_SHOWN = 10

// When a reminder rings: in some minutes, or at a date and time.
internal fun reminderTime(args: JsonObject, now: LocalDateTime): LocalDateTime {
    val minutes = args["in_minutes"]?.jsonPrimitive?.long
    val date = args["date"]?.let { LocalDate.parse(it.jsonPrimitive.content) }
    val time = args["time"]?.let { LocalTime.parse(it.jsonPrimitive.content) }
    require(minutes == null || date == null && time == null) { "Give in_minutes, or a date and time, not both." }
    require(minutes != null || date != null && time != null) { "Give a date and a time, or in_minutes." }
    val at = if (minutes != null) now.plusMinutes(minutes) else date!!.atTime(time!!)
    require(at > now) { "That time has already passed." }
    return at.truncatedTo(ChronoUnit.SECONDS)
}

// "To-do", "todo list" and "to do" are the same list.
internal fun listKey(name: String) = normalize(name).removeSuffix("list").replace(" ", "")

class SavedTools(private val context: Context) {
    val names = setOf("add_note", "find_notes", "delete_notes", "add_reminder", "find_reminders", "delete_reminders",
        "add_to_list", "remove_from_list", "show_list")
    private val saved = Store(context)
    private var scratch = Store(context, null)
    private val shown = mutableSetOf<Long>()

    // A new chat can't delete by old ids, and a test starts with nothing saved.
    fun forget() {
        shown.clear()
        scratch.close()
        scratch = Store(context, null)
    }

    fun run(call: ToolCall, preview: Boolean): ToolResult {
        val store = if (preview) scratch else saved
        val args = call.args
        return try {
            when (call.name) {
                "add_note" -> {
                    val id = store.add("note", text(args))
                    shown += id
                    ToolResult.Success("Note saved, id $id.")
                }
                "add_reminder" -> addReminder(store, args, preview)
                "find_notes" -> find(store, "note", args)
                "find_reminders" -> find(store, "reminder", args)
                "delete_notes" -> delete(store, "note", args, preview)
                "delete_reminders" -> delete(store, "reminder", args, preview)
                else -> list(store, call)
            }
        } catch (e: DateTimeException) {
            ToolResult.Error("Invalid date or time.")
        } catch (e: IllegalArgumentException) {
            ToolResult.Error(e.message ?: "Invalid request.")
        } catch (e: SQLException) {
            ToolResult.Error("Couldn't use Hven's storage.")
        }
    }

    private fun text(args: JsonObject) = args.text("text").trim().also { require(it.isNotEmpty()) { "Give the text." } }

    private fun addReminder(store: Store, args: JsonObject, preview: Boolean): ToolResult {
        val at = reminderTime(args, ModelConfig.clock ?: LocalDateTime.now())
        val text = text(args)
        require(preview || Reminders.canShow(context)) { "Not saved: the user must turn on Reminders in Hven's notification settings." }
        val id = store.add("reminder", text, at)
        shown += id
        if (!preview) Reminders.refresh(context, store)
        val late = if (preview || Reminders.canBeExact(context)) "" else "\nAndroid blocks exact alarms for Hven: it may ring an hour late or more."
        return ToolResult.Success("Reminder set: " + line(Saved(id, text, at, null)) + late)
    }

    // "id 3: Call the bank, Friday 2026-12-18 09:00"; a note has no time.
    private fun line(item: Saved) = "id ${item.id}: ${item.text}" + (item.at?.let {
        ", ${it.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH)} ${it.toLocalDate()} ${it.toLocalTime().truncatedTo(ChronoUnit.MINUTES)}"
    } ?: "")

    // Items with every word of the query: newest notes first, soonest reminders first.
    private fun find(store: Store, kind: String, args: JsonObject): ToolResult {
        val words = normalize(args["query"]?.jsonPrimitive?.content.orEmpty()).split(' ')
        val all = store.all(kind).let { if (kind == "note") it.reversed() else it }
        val found = all.filter { item -> words.all { it in normalize(item.text) } }
        if (found.isEmpty()) return ToolResult.Success("No ${kind}s found.")
        val first = found.take(MAX_SHOWN)
        shown += first.map { it.id }
        val more = if (found.size > MAX_SHOWN) "\n${found.size - MAX_SHOWN} more not shown." else ""
        return ToolResult.Success(first.joinToString("\n", transform = ::line) + more)
    }

    private fun delete(store: Store, kind: String, args: JsonObject, preview: Boolean): ToolResult {
        val ids = args.getValue("ids").jsonArray.map { it.jsonPrimitive.long }.toSet()
        val items = store.all(kind).filter { it.id in ids && it.id in shown }
        require(items.size == ids.size) { "Unknown $kind id. Use find_${kind}s first." }
        val execute = {
            store.delete(items)
            if (kind == "reminder" && !preview) Reminders.refresh(context, store)
            ToolResult.Success("Deleted ${items.size} $kind(s).")
        }
        return if (preview) execute() else ToolResult.NeedsConfirmation("Delete:\n" + items.joinToString("\n", transform = ::line), execute)
    }

    // A list exists while it has items: adding to a new name starts one.
    private fun list(store: Store, call: ToolCall): ToolResult {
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
            for (item in absent) store.add("list", item, list = name)
            val already = if (present.isEmpty()) "" else "Already on the list: ${present.joinToString()}. "
            return ToolResult.Success(already + contents(before + absent))
        }
        require(absent.isEmpty()) { "Not on the list: ${absent.joinToString()}. ${contents(before)}" }
        val (gone, left) = current.partition { old -> items.any { normalize(it) == normalize(old.text) } }
        store.delete(gone)
        return ToolResult.Success(contents(left.map { it.text }))
    }
}
