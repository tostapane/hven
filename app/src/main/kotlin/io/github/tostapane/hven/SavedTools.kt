// The note, reminder and list tools, on Hven's own storage (Store.kt).
// Editing and deleting need ids shown in this chat and a confirmation. Test messages use a table in memory.
package io.github.tostapane.hven

import android.content.Context
import android.database.SQLException
import java.time.DateTimeException
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlinx.serialization.json.*

private const val MAX_SHOWN = 10

private const val MAX_NOTE = 500

// e.g. "every day", "every Monday, Friday".
internal fun repeatText(days: Set<DayOfWeek>) =
    "every " + if (days.size == 7) "day" else days.joinToString { it.getDisplayName(TextStyle.FULL, Locale.ENGLISH) }

// The first of these days, from start on, whose time is still to come.
internal fun nextTime(days: Set<DayOfWeek>, time: LocalTime, now: ZonedDateTime, start: LocalDate = now.toLocalDate()): LocalDateTime {
    val first = maxOf(start, now.toLocalDate())
    return (0L..7L).map { first.plusDays(it).atTime(time) }.first { it.dayOfWeek in days && it.ringsAfter(now) }
}

// What the phone's clock shows when a reminder rings. Null if it has no time yet.
internal fun Saved.localTime(zone: ZoneId) = moment?.atZone(zone)?.toLocalDateTime() ?: at

// Sets when a new or edited reminder rings, and the days it repeats on. An edit keeps what the call leaves out.
// now: the reference time of the turn, so "in 12m" counts from the user's message.
internal fun schedule(args: JsonObject, now: ZonedDateTime, item: Saved): Saved {
    val delay = args.find("in")?.let(::resolveDuration)
    val date = args.find("date")?.let { resolveDate(it, now.toLocalDate()) }
    val time = args.find("time")?.let(::resolveTime)
    val days = weekdays(args) ?: item.days
    val old = item.localTime(now.zone)
    if (old != null && delay == null && date == null && time == null && days == item.days) return item
    require(delay == null || date == null && time == null) { "Give in, or a date and time, not both." }
    require(delay == null || days.isEmpty()) { "A repeating reminder needs a time, not in." }
    // The exact moment: a clock change or a trip to another time zone must not change how long it takes.
    val new = if (delay != null) item.copy(at = null, days = days, moment = now.plus(delay).truncatedTo(ChronoUnit.SECONDS).toInstant())
    else {
        val clock = requireNotNull(time ?: old?.toLocalTime()) { "The time is missing: ask the user." }
        val at = if (days.isEmpty()) requireNotNull(date ?: old?.toLocalDate()) { "Give the date too, e.g. today." }.atTime(clock)
        else {
            // Keep the date of a one-time reminder, and of a series that starts later, as the earliest day.
            val start = old?.takeIf { item.days.isEmpty() || it > nextTime(item.days, it.toLocalTime(), now) }?.toLocalDate()
            nextTime(days, clock, now, date ?: start ?: now.toLocalDate())
        }
        item.copy(at = at, days = days, moment = null)
    }
    require(!new.isDue(now)) { "That time has already passed." }
    return new
}

// "Call the bank, Friday 2026-12-18 09:00", or ", every Friday, next Friday 2026-12-18 09:00". Notes have no time.
// Seconds show unless they are zero: "in 90s" rings at 10:01:30.
internal fun Saved.describe(zone: ZoneId) = text + (localTime(zone)?.let {
    (if (days.isEmpty()) ", " else ", ${repeatText(days)}, next ") + "${dayText(it.toLocalDate())} ${it.toLocalTime().truncatedTo(ChronoUnit.SECONDS)}"
} ?: "")

// "To-do", "todo list" and "to do" are the same list.
internal fun listKey(name: String) = normalize(name).removeSuffix("list").replace(" ", "")

// What the model reads when a request is wrong or the storage fails. Anything else is a bug.
internal fun storageError(e: RuntimeException) = ToolResult.Error(when (e) {
    is DateTimeException -> "Invalid date or time."
    is IllegalArgumentException -> e.message ?: "Invalid request."
    is SQLException -> "Couldn't use Hven's storage."
    else -> throw e
})

class SavedTools(private val context: Context) {
    val names = setOf("add_note", "find_notes", "edit_note", "delete_notes", "add_reminder", "find_reminders",
        "edit_reminder", "delete_reminders", "add_to_list", "remove_from_list", "show_list")
    private val saved = Store(context)
    private var scratch = Store(context, null)
    private val shown = mutableSetOf<Long>()

    // A new chat can't use old ids, and a test starts with nothing saved. keepTestData: the test goes on in a new chat.
    fun forget(keepTestData: Boolean) {
        shown.clear()
        if (keepTestData) return
        scratch.close()
        scratch = Store(context, null)
    }

    // The user's data, or the table tests use.
    fun store(preview: Boolean) = if (preview) scratch else saved

    // What the approval dialog shows. Null if the request is invalid: run() says why.
    fun proposal(call: ToolCall, now: ZonedDateTime): String? =
        if (call.name != "add_reminder") argumentsText(call.args)
        else runCatching { schedule(call.args, now, Saved(0, text(call.args))).describe(now.zone) }.getOrNull()

    // now: the reference time of the turn.
    fun run(call: ToolCall, preview: Boolean, now: ZonedDateTime): ToolResult {
        val store = store(preview)
        val args = call.args
        return try {
            when (call.name) {
                "add_note" -> {
                    val note = store.add("note", Saved(0, text(args)))
                    shown += note.id
                    ToolResult.Success("Note saved, id ${note.id}.")
                }
                "add_reminder" -> addReminder(store, args, preview, now)
                "edit_note" -> editNote(store, args, preview)
                "edit_reminder" -> editReminder(store, args, preview, now)
                "find_notes" -> find(store, "note", args)
                "find_reminders" -> find(store, "reminder", args)
                "delete_notes" -> delete(store, "note", args, preview)
                "delete_reminders" -> delete(store, "reminder", args, preview)
                else -> list(store, call)
            }
        } catch (e: RuntimeException) {
            storageError(e)
        }
    }

    private fun text(args: JsonObject, key: String = "text") = args.text(key).trim().also { require(it.isNotEmpty()) { "Give the text." } }

    private fun addReminder(store: Store, args: JsonObject, preview: Boolean, now: ZonedDateTime): ToolResult {
        val new = schedule(args, now, Saved(0, text(args)))
        require(!new.isDue(ModelConfig.now())) { "Not saved: that time has passed in the meantime." }
        requireNotifications(preview)
        val reminder = store.add("reminder", new)
        shown += reminder.id
        if (!preview) Reminders.refresh(context, store)
        return ToolResult.Success("Reminder set: " + line(reminder) + lateWarning(preview))
    }

    private fun requireNotifications(preview: Boolean) = require(preview || Reminders.canShow(context)) {
        "Not saved: the user must turn on Reminders in Hven's notification settings."
    }

    private fun lateWarning(preview: Boolean) =
        if (preview || Reminders.canBeExact(context)) "" else "\nAndroid blocks exact alarms for Hven: it may ring an hour late or more."

    // Changes the reminder itself, and with it every repeat. What the call leaves out stays.
    private fun editReminder(store: Store, args: JsonObject, preview: Boolean, now: ZonedDateTime): ToolResult {
        val old = item(store, "reminder", args)
        val text = if ("text" in args) text(args) else old.text
        val new = schedule(args, now, old).copy(text = text)
        requireNotifications(preview)
        return edit(store, "reminder", old, new, preview)
    }

    // Replaces the text of a note, or adds a line to it.
    private fun editNote(store: Store, args: JsonObject, preview: Boolean): ToolResult {
        require(("text" in args) != ("append" in args)) { "Give either text or append." }
        val old = item(store, "note", args)
        val text = if ("text" in args) text(args) else old.text + "\n" + text(args, "append")
        require(text.length <= MAX_NOTE) { "Notes can have $MAX_NOTE characters and this one would have ${text.length}. Save another note instead." }
        return edit(store, "note", old, old.copy(text = text), preview)
    }

    // The one item an edit is about.
    private fun item(store: Store, kind: String, args: JsonObject): Saved {
        val id = args.getValue("id").jsonPrimitive.long
        return requireNotNull(store.all(kind).find { it.id == id && id in shown }) { "Unknown $kind id. Use find_${kind}s first." }
    }

    // Saves only if the item is still as the dialog showed it: a reminder may have rung in the meantime.
    private fun edit(store: Store, kind: String, old: Saved, new: Saved, preview: Boolean): ToolResult {
        require(new != old) { "Nothing to change." }
        val execute = {
            try {
                require(new.at == old.at && new.moment == old.moment || !new.isDue(ModelConfig.now())) { "Not changed: that time has already passed." }
                require(store.replace(old, new)) { "Not changed: the $kind was different by then. Use find_${kind}s again." }
                if (kind == "reminder" && !preview) Reminders.refresh(context, store)
                ToolResult.Success("Changed: " + line(new) + if (kind == "reminder") lateWarning(preview) else "")
            } catch (e: RuntimeException) {
                storageError(e)
            }
        }
        val series = if (old.days.isEmpty()) "" else "\n\nThis changes every repeat."
        return if (preview) execute() else ToolResult.NeedsConfirmation("Change:\n${line(old)}\n\nTo:\n${line(new)}$series", execute)
    }

    private fun line(item: Saved) = "id ${item.id}: ${item.describe(ModelConfig.now().zone)}"

    // Items with every word of the query: newest notes first, soonest reminders first.
    private fun find(store: Store, kind: String, args: JsonObject): ToolResult {
        val words = normalize(args["query"]?.jsonPrimitive?.content.orEmpty()).split(' ')
        val all = store.all(kind).let { if (kind == "note") it.reversed() else it.sortedBy { item -> item.ringTime(ModelConfig.now().zone) } }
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
            try {
                store.delete(items)
                if (kind == "reminder" && !preview) Reminders.refresh(context, store)
                ToolResult.Success("Deleted ${items.size} $kind(s).")
            } catch (e: RuntimeException) {
                storageError(e)
            }
        }
        val series = if (items.all { it.days.isEmpty() }) "" else "\n\nRepeating reminders are deleted with every repeat."
        return if (preview) execute() else ToolResult.NeedsConfirmation("Delete:\n" + items.joinToString("\n", transform = ::line) + series, execute)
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
            for (item in absent) store.add("list", Saved(0, item, list = name))
            val already = if (present.isEmpty()) "" else "Already on the list: ${present.joinToString()}. "
            return ToolResult.Success(already + contents(before + absent))
        }
        require(absent.isEmpty()) { "Not on the list: ${absent.joinToString()}. ${contents(before)}" }
        val (gone, left) = current.partition { old -> items.any { normalize(it) == normalize(old.text) } }
        store.delete(gone)
        return ToolResult.Success(contents(left.map { it.text }))
    }
}
