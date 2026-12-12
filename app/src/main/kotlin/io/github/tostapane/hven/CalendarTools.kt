// Finds, adds, changes and deletes calendar events, and finds free time between them.
// Only events seen in this chat can be changed. A batch gets one preview and one confirmation.
package io.github.tostapane.hven

import java.text.Normalizer
import java.time.*
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlinx.serialization.json.*
import org.json.JSONObject

private const val MAX_GAPS = 5

class CalendarTools(private val phone: CalendarSource) {
    val names = setOf("find_events", "add_event", "edit_events", "delete_events", "find_free_time")
    private var test = TestCalendar(now().toLocalDate())
    private val seen = mutableListOf<Found?>()
    private var destination: Long? = null

    // Chat-local ids are small and cannot address an arbitrary Android event.
    fun forget() {
        seen.clear()
        destination = null
        test = TestCalendar(now().toLocalDate())
    }

    private fun now() = ModelConfig.clock?.atZone(ZoneId.systemDefault()) ?: ZonedDateTime.now()

    // Reuse the id of the same occurrence on repeated searches.
    private fun remember(found: Found): String {
        var index = seen.indexOf(found)
        if (index < 0) {
            index = seen.size
            seen.add(found)
        }
        return "id ${index + 1}: ${found.event.describe()}"
    }

    // Tests use the made-up calendar and never reach the phone's. They apply changes without a dialog.
    fun run(call: ToolCall, preview: Boolean, trace: JSONObject?): ToolResult = try {
        val source = if (preview) test else phone
        when (call.name) {
            "find_events" -> find(source, call.args)
            "find_free_time" -> freeTime(source, call.args)
            "add_event" -> add(source, CalendarEvent.create(call.args), trace)
            else -> change(source, call, preview)
        }
    } catch (e: DateTimeException) {
        ToolResult.Error("Invalid calendar date or time.")
    } catch (e: IllegalArgumentException) {
        ToolResult.Error(e.message ?: "Invalid calendar request.")
    } catch (e: Exception) {
        ToolResult.Error("Cannot access the calendar.")
    }

    // The event add_event would save, for the approval dialog. Null if the request is invalid: run() says why.
    fun proposal(args: JsonObject): String? = runCatching { CalendarEvent.create(args).also { it.begin }.describe() }.getOrNull()

    // Match all title words without regard to case or accents.
    private fun fold(text: String) = Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "")

    // Stop before a large calendar fills the model's context.
    private fun find(source: CalendarSource, args: JsonObject): ToolResult {
        val first = LocalDate.parse(args.text("from_date"))
        val last = args["to_date"]?.let { LocalDate.parse(it.jsonPrimitive.content) } ?: first
        require(ChronoUnit.DAYS.between(first, last) in 0..400) { "Search up to 400 days ahead of the start date." }
        val words = fold(args["query"]?.jsonPrimitive?.content.orEmpty()).trim().split(Regex("\\s+"))
        val matches = source.occurrences(first, last).filter { found -> words.all { it in fold(found.event.title) } }.take(21)
        val lines = matches.take(20).map(::remember)
        val more = if (matches.size > 20) "\nMore events exist. Narrow the search." else ""
        return ToolResult.Success(lines.joinToString("\n").ifEmpty { "No events." } + more)
    }

    // The first gaps that are long enough. Says which hours it searched, and which days an all-day event blocks.
    private fun freeTime(source: CalendarSource, args: JsonObject): ToolResult {
        fun time(key: String) = args[key]?.let { LocalTime.parse(it.jsonPrimitive.content) }
        val now = now()
        val first = LocalDate.parse(args.text("from_date"))
        val last = args["to_date"]?.let { LocalDate.parse(it.jsonPrimitive.content) } ?: first
        val minutes = args.getValue("duration_minutes").jsonPrimitive.int
        require(minutes in 1..1440) { "Duration must be 1 to 1440 minutes." }
        require(ChronoUnit.DAYS.between(first, last) in 0..30) { "Search up to 31 days, from the first to the last." }
        require(last >= now.toLocalDate()) { "Those days have passed." }
        val window = Window(time("after"), time("before"))
        val events = source.occurrences(first, last)
        val gaps = freeGaps(events, first, last, window, minutes, now)
        val lines = gaps.take(MAX_GAPS).map { gap ->
            val end = gap.end.toLocalTime().let { if (it == LocalTime.MIDNIGHT) "midnight" else "$it" }
            "${day(gap.start.toLocalDate())} ${gap.start.toLocalTime()} to $end"
        }
        val found = if (gaps.isEmpty()) "No free time of at least $minutes min $window." else "Free for at least $minutes min, $window:"
        val blocked = events.filter { it.busy && it.event.allDay }.take(MAX_GAPS).map { "Busy all day ${day(it.event.date)}: ${it.event.title}" }
        val more = if (gaps.size > MAX_GAPS) listOf("More free time exists after these.") else emptyList()
        return ToolResult.Success((listOf(found) + lines + more + blocked).joinToString("\n"))
    }

    private fun day(date: LocalDate) = "${date.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH)} $date"

    // Ask when there is more than one writable calendar. Keep the choice for this chat.
    private fun add(source: CalendarSource, event: CalendarEvent, trace: JSONObject?): ToolResult {
        val begin = event.begin
        trace?.put("event", JSONObject().put("title", event.title).put("begin_ms", begin).put("end_ms", event.end)
            .put("all_day", event.allDay).put("repeat", event.rule).put("location", event.location))
        val calendars = source.calendars()
        if (calendars.isEmpty()) return ToolResult.Error("No visible writable calendar. Enable one in your calendar app.")
        val calendar = destination?.takeIf { it in calendars } ?: calendars.keys.singleOrNull()
            ?: return ToolResult.ChooseCalendar(calendars) { destination = it }
        val id = source.add(calendar, event) ?: return ToolResult.Error("Could not save the event.")
        // Read it back, so a later edit finds exactly the same event. It is saved even if that fails.
        val added = runCatching { source.occurrences(event.date, event.date).find { it.id == id } }.getOrNull()
            ?: Found(id, calendars.getValue(calendar), event, begin, true, begin, event.end)
        return ToolResult.Success("Added: " + remember(added))
    }

    // Build the exact changes shown to the user. Reject a mixed or ambiguous batch before writing.
    private fun change(source: CalendarSource, call: ToolCall, preview: Boolean): ToolResult {
        val args = call.args
        val selected = args.getValue("ids").jsonArray.map {
            seen.getOrNull(it.jsonPrimitive.int - 1) ?: return ToolResult.Error("Unknown event id. Use find_events first.")
        }
        val ids = selected.map { it.id }.toSet()
        require(ids.size == selected.size) { "Use each event or series only once." }
        val lines = mutableListOf<String>()
        val changes = selected.map { found ->
            require(found.writable) { "This calendar is read-only." }
            val event = found.event
            val label = "${found.calendar}\n${event.describe()}"
            val series = event.rule != null
            if (call.name == "edit_events") {
                val changed = event.edit(args)
                lines += "Edit ${if (series) "entire series" else "event"}\n$label\n→ ${changed.describe()}"
                CalendarChange(found, changed).also {
                    require(!series || !it.retimed || event.rule in repeats.values) { "Edit complex series in the calendar app." }
                }
            } else {
                val day = args["date"]?.let { LocalDate.parse(it.jsonPrimitive.content) }
                require(day == null || event.date == day) { "Look up the event on the requested date first." }
                lines += when {
                    series && day != null -> "Delete this occurrence only"
                    series -> "Delete entire series"
                    else -> "Delete event"
                } + "\n$label"
                CalendarChange(found, null, day.takeIf { series })
            }
        }
        val execute: () -> ToolResult.Finished = {
            try {
                if (selected.groupBy { it.event.date }.any { (day, rows) -> !source.occurrences(day, day).containsAll(rows) }) {
                    ToolResult.Error("The calendar changed. Search again before making changes.")
                } else {
                    source.apply(changes)
                    for (index in seen.indices) if (seen[index]?.id in ids) seen[index] = null
                    val verb = if (call.name == "edit_events") "Updated" else "Deleted"
                    ToolResult.Success("$verb ${selected.size} calendar event(s).")
                }
            } catch (e: Exception) {
                ToolResult.Error("Could not apply the calendar changes.")
            }
        }
        return if (preview) execute() else ToolResult.NeedsConfirmation(lines.joinToString("\n\n"), execute)
    }
}
