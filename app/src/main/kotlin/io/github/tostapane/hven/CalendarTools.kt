// Reads visible Android calendar occurrences and saves events through CalendarContract.
// Only events seen in this chat can be changed. A batch gets one preview and one confirmation.
package io.github.tostapane.hven

import android.content.ContentProviderOperation
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import java.time.*
import java.time.temporal.ChronoUnit
import java.text.Normalizer
import kotlinx.serialization.json.*
import org.json.JSONObject

class CalendarTools(private val resolver: ContentResolver) {
    private data class Found(
        val id: Long, val calendar: String, val event: CalendarEvent, val seriesStart: Long, val writable: Boolean,
    )

    private data class Calendar(val name: String, val account: String)

    private val seen = mutableListOf<Found?>()
    private var destination: Long? = null

    // Chat-local ids are small and cannot address an arbitrary Android event.
    fun forget() {
        seen.clear()
        destination = null
    }

    // Reuse the id of the same occurrence on repeated searches.
    private fun remember(found: Found): String {
        var index = seen.indexOf(found)
        if (index < 0) {
            index = seen.size
            seen.add(found)
        }
        return "id ${index + 1}: ${found.event.describe()}"
    }

    // No calendar provider access at all during a benchmark, including reads of private events.
    fun run(call: ToolCall): ToolResult = try {
        when {
            call.name == "find_events" -> find(call.args)
            call.name == "add_event" -> add(CalendarEvent.create(call.args))
            call.tool.confirm -> change(call)
            else -> ToolResult.Error("Calendar changes need confirmation.")
        }
    } catch (e: DateTimeException) {
        ToolResult.Error("Invalid calendar date or time.")
    } catch (e: IllegalArgumentException) {
        ToolResult.Error(e.message ?: "Invalid calendar request.")
    } catch (e: Exception) {
        ToolResult.Error("Cannot access the calendar.")
    }

    // Capture the proposed event without asking for permission or saving anything.
    fun preview(call: ToolCall, trace: JSONObject?): ToolResult {
        trace?.put("dispatch", "blocked")
        if (call.name != "add_event") return ToolResult.Error("Calendar data unavailable in benchmark mode.")
        val event = runCatching { CalendarEvent.create(call.args).also { it.begin } }.getOrNull()
            ?: return ToolResult.Error("Invalid calendar event.")
        trace?.put("event", JSONObject().put("title", event.title).put("begin_ms", event.begin)
            .put("end_ms", event.end).put("all_day", event.allDay).put("repeat", event.rule))
        return ToolResult.Success("Preview only, not saved: ${event.describe()}")
    }

    // Match all title words without regard to case or accents.
    private fun fold(text: String) = Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "")

    // Stop before a large calendar fills the model's context.
    private fun find(args: JsonObject): ToolResult {
        val first = LocalDate.parse(args.text("from_date"))
        val last = args["to_date"]?.let { LocalDate.parse(it.jsonPrimitive.content) } ?: first
        require(ChronoUnit.DAYS.between(first, last) in 0..400) { "Search up to 400 days ahead of the start date." }
        val words = fold(args["query"]?.jsonPrimitive?.content.orEmpty()).trim().split(Regex("\\s+"))
        val matches = occurrences(first, last).filter { found -> words.all { it in fold(found.event.title) } }.take(21)
        val lines = matches.take(20).map(::remember)
        val more = if (matches.size > 20) "\nMore events exist. Narrow the search." else ""
        return ToolResult.Success(lines.joinToString("\n").ifEmpty { "No events." } + more)
    }

    // Instances expands repeats and exceptions. Cover both local and UTC days, then filter each in its zone.
    private fun occurrences(first: LocalDate, last: LocalDate): List<Found> {
        val local = ZoneId.systemDefault()
        val uri = Instances.CONTENT_URI.buildUpon()
        ContentUris.appendId(uri, first.minusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
        ContentUris.appendId(uri, last.plusDays(2).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
        val columns = arrayOf(Instances.EVENT_ID, Instances.TITLE, Instances.BEGIN, Instances.END, Instances.ALL_DAY,
            Instances.RRULE, Instances.DTSTART, Instances.CALENDAR_DISPLAY_NAME, Instances.CALENDAR_ACCESS_LEVEL, Instances.RDATE)
        val result = mutableListOf<Found>()
        val filter = "${Instances.VISIBLE}=1 AND (${Instances.STATUS} IS NULL OR ${Instances.STATUS}!=${Events.STATUS_CANCELED})"
        val rows = resolver.query(uri.build(), columns, filter, null, Instances.BEGIN)
            ?: error("Calendar provider unavailable")
        rows.use {
            while (it.moveToNext()) {
                val allDay = it.getInt(4) != 0
                val zone = if (allDay) ZoneOffset.UTC else local
                val begin = it.getLong(2)
                val end = it.getLong(3)
                val start = Instant.ofEpochMilli(begin).atZone(zone)
                if (start.toLocalDate() > last || end <= first.atStartOfDay(zone).toInstant().toEpochMilli()) continue
                val event = CalendarEvent(it.getString(1) ?: "(untitled)", start.toLocalDate(),
                    if (allDay) null else start.toLocalTime(), ((end - begin) / 60000).toInt(),
                    it.getString(5) ?: it.getString(9))
                result += Found(it.getLong(0), it.getString(7).orEmpty(), event, it.getLong(6),
                    it.getInt(8) >= Calendars.CAL_ACCESS_CONTRIBUTOR)
            }
        }
        return result.sortedWith(compareBy({ it.event.date }, { it.event.start }))
    }

    // Only visible calendars that allow new events are offered as destinations.
    private fun calendars(): Map<Long, Calendar> {
        val columns = arrayOf(Calendars._ID, Calendars.CALENDAR_DISPLAY_NAME, Calendars.ACCOUNT_NAME)
        val filter = "${Calendars.VISIBLE}=1 AND ${Calendars.CALENDAR_ACCESS_LEVEL}>=${Calendars.CAL_ACCESS_CONTRIBUTOR}"
        val choices = mutableMapOf<Long, Calendar>()
        resolver.query(Calendars.CONTENT_URI, columns, filter, null, null)?.use {
            while (it.moveToNext()) choices[it.getLong(0)] = Calendar(it.getString(1).orEmpty(), it.getString(2).orEmpty())
        }
        return choices
    }

    // Ask when there is more than one writable calendar. Keep the choice for this chat.
    private fun add(event: CalendarEvent): ToolResult {
        val values = event.values()
        val calendars = calendars()
        if (calendars.isEmpty()) return ToolResult.Error("No visible writable calendar. Enable one in your calendar app.")
        val id = destination?.takeIf { it in calendars } ?: calendars.keys.singleOrNull()
            ?: return ToolResult.ChooseCalendar(calendars.mapValues { (_, c) -> "${c.name} · ${c.account}" }) { destination = it }
        values.put(Events.CALENDAR_ID, id)
        val saved = resolver.insert(Events.CONTENT_URI, values) ?: return ToolResult.Error("Could not save the event.")
        val added = Found(ContentUris.parseId(saved), calendars.getValue(id).name, event, event.begin, true)
        return ToolResult.Success("Added: " + remember(added))
    }

    // A recurring series stores a duration instead of an end timestamp.
    private fun CalendarEvent.values() = ContentValues().apply {
        put(Events.TITLE, title)
        put(Events.DTSTART, begin)
        put(Events.ALL_DAY, if (allDay) 1 else 0)
        put(Events.EVENT_TIMEZONE, if (allDay) "UTC" else zone.id)
        if (rule == null) {
            put(Events.DTEND, end)
        } else {
            put(Events.RRULE, rule)
            put(Events.DURATION, if (allDay) "P1D" else "PT${minutes * 60}S")
        }
    }

    // Build the exact operations shown to the user. Reject a mixed or ambiguous batch before writing.
    private fun change(call: ToolCall): ToolResult {
        val args = call.args
        val selected = args.getValue("ids").jsonArray.map {
            seen.getOrNull(it.jsonPrimitive.int - 1) ?: return ToolResult.Error("Unknown event id. Use find_events first.")
        }
        val ids = selected.map { it.id }.toSet()
        require(ids.size == selected.size) { "Use each event or series only once." }
        val operations = arrayListOf<ContentProviderOperation>()
        val lines = mutableListOf<String>()
        for (found in selected) {
            require(found.writable) { "This calendar is read-only." }
            val event = found.event
            val uri = ContentUris.withAppendedId(Events.CONTENT_URI, found.id)
            val label = "${found.calendar}\n${event.describe()}"
            val series = event.rule != null
            if (call.name == "edit_events") {
                val changed = event.edit(args)
                val scope = if (series) "entire series" else "event"
                lines += "Edit $scope\n$label\n→ ${changed.describe()}"
                val values = changed.values()
                if (changed.copy(title = event.title) == event) {
                    values.clear()
                    values.put(Events.TITLE, changed.title)
                } else if (series) {
                    require(event.rule in repeats.values) { "Edit complex series in the calendar app." }
                    val days = ChronoUnit.DAYS.between(event.date, changed.date)
                    val first = Instant.ofEpochMilli(found.seriesStart).atZone(if (event.allDay) ZoneOffset.UTC else event.zone)
                    values.put(Events.DTSTART, changed.copy(date = first.toLocalDate().plusDays(days)).begin)
                }
                operations += ContentProviderOperation.newUpdate(uri).withValues(values).withExpectedCount(1).build()
            } else {
                val day = args["date"]?.let { LocalDate.parse(it.jsonPrimitive.content) }
                require(day == null || event.date == day) { "Look up the event on the requested date first." }
                if (series && day != null) {
                    lines += "Delete this occurrence only\n$label"
                    operations += ContentProviderOperation.newInsert(ContentUris.withAppendedId(Events.CONTENT_EXCEPTION_URI, found.id))
                        .withValue(Events.ORIGINAL_INSTANCE_TIME, event.begin)
                        .withValue(Events.STATUS, Events.STATUS_CANCELED).build()
                } else {
                    lines += (if (series) "Delete entire series" else "Delete event") + "\n$label"
                    operations += ContentProviderOperation.newDelete(uri).withExpectedCount(1).build()
                }
            }
        }
        return ToolResult.NeedsConfirmation(lines.joinToString("\n\n")) {
            try {
                if (selected.groupBy { it.event.date }.any { (day, rows) -> !occurrences(day, day).containsAll(rows) }) {
                    ToolResult.Error("The calendar changed. Search again before making changes.")
                } else {
                    resolver.applyBatch(CalendarContract.AUTHORITY, operations)
                    for (index in seen.indices) if (seen[index]?.id in ids) seen[index] = null
                    val verb = if (call.name == "edit_events") "Updated" else "Deleted"
                    ToolResult.Success("$verb ${selected.size} calendar event(s).")
                }
            } catch (e: Exception) {
                ToolResult.Error("Could not apply the calendar changes.")
            }
        }
    }
}
