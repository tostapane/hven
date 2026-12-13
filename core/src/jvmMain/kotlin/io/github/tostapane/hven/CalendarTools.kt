// Finds, adds, changes and deletes calendar events, and finds free time between them.
// Only events seen in this chat can be changed. A batch gets one preview and one confirmation.
package io.github.tostapane.hven

import java.text.Normalizer
import java.time.*
import java.time.temporal.ChronoUnit
import kotlinx.serialization.json.*

private const val MAX_GAPS = 5

// One per chat: the ids and the chosen calendar end with it.
class CalendarTools(private val source: CalendarSource) {
    // Chat-local ids are small and cannot address an arbitrary event.
    private val seen = mutableListOf<Found?>()
    private var destination: Long? = null
    // Days of past events that were refused: in this message, and in the one before, which the user is answering now.
    private var refused = setOf<LocalDate>()
    private var answered = setOf<LocalDate>()

    // A new message from the user.
    fun beginTurn() {
        answered = refused
        refused = emptySet()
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

    // now: the reference time of the turn. askFirst: the user has to approve the event before it is saved (ToolRunner.kt).
    fun run(call: ToolCall, askFirst: Boolean, trace: Trace, now: ZonedDateTime): ToolResult {
        val proposal = if (askFirst) proposal(call.args, now) else null
        if (proposal != null) return ToolResult.NeedsApproval(approvalText(call, proposal)) { run(call, askFirst = false, trace, now) }
        trace.dispatch = "executed"
        return execute(call, trace, now)
    }

    private fun execute(call: ToolCall, trace: Trace, now: ZonedDateTime): ToolResult = try {
        when (call.name) {
            "find_events" -> find(call.args, trace, now)
            "find_free_time" -> freeTime(call.args, trace, now)
            "add_event" -> add(create(call.args, now), trace, now)
            else -> change(call, now.toLocalDate())
        }
    } catch (e: DateTimeException) {
        ToolResult.Error("Invalid calendar date or time.")
    } catch (e: IllegalArgumentException) {
        ToolResult.Error(e.message ?: "Invalid calendar request.")
    } catch (e: Exception) {
        ToolResult.Error("Cannot access the calendar.")
    }

    // The event a call describes. One in the past is usually a wrong date, so the model hears what day it is. If the user really
    // means it, the same day in the very next message gets a confirmation instead.
    private fun create(args: JsonObject, now: ZonedDateTime): CalendarEvent {
        val event = CalendarEvent.create(args, now)
        if (event.hasPassed(now) && event.date !in answered) {
            refused += event.date
            throw IllegalArgumentException("Not saved: ${event.describe()} is in the past. Now it is ${dayText(now.toLocalDate())} " +
                "${now.toLocalTime().truncatedTo(ChronoUnit.MINUTES)}. Correct the date, or ask the user if they really mean the past.")
        }
        return event
    }

    // The event add_event would save, for the approval dialog. Null if the request is invalid: execute() says why. Also null for
    // an event in the past: its own confirmation is the approval, so the user is asked only once.
    private fun proposal(args: JsonObject, now: ZonedDateTime): String? = runCatching { create(args, now).takeUnless { it.hasPassed(now) }?.also { it.begin }?.describe() }.getOrNull()

    // Match all title words without regard to case or accents.
    private fun fold(text: String) = Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "")

    // The days to search: one, a period, or from date through until.
    private fun days(args: JsonObject, today: LocalDate): ClosedRange<LocalDate> {
        val days = resolveDates(args.text("date"), today)
        val last = resolveDate(args.find("until") ?: return days, today)
        require(days.start == days.endInclusive) { "Give a period, or a first and a last day, not both." }
        require(last >= days.start) { "The last day, ${dayText(last)}, is before the first, ${dayText(days.start)}." }
        return days.start..last
    }

    // "Monday 2026-12-14 to Sunday 2026-12-20", or one day.
    private fun text(days: ClosedRange<LocalDate>) =
        dayText(days.start) + if (days.start == days.endInclusive) "" else " to ${dayText(days.endInclusive)}"

    // Says which days it searched. Stops before a large calendar fills the model's context.
    private fun find(args: JsonObject, trace: Trace, now: ZonedDateTime): ToolResult {
        val days = days(args, now.toLocalDate())
        val (first, last) = days.start to days.endInclusive
        trace.resolved = text(days)
        require(ChronoUnit.DAYS.between(first, last) <= 400) { "Search up to 400 days ahead of the start date." }
        val words = fold(args["query"]?.jsonPrimitive?.content.orEmpty()).trim().split(Regex("\\s+"))
        val matches = source.occurrences(first, last).filter { found -> words.all { it in fold(found.event.title) } }.take(21)
        val lines = matches.take(20).map(::remember)
        val more = if (matches.size > 20) "\nMore events exist. Narrow the search." else ""
        return ToolResult.Success((if (lines.isEmpty()) "No events, ${text(days)}." else "${text(days)}:\n" + lines.joinToString("\n")) + more)
    }

    // The first gaps that are long enough. Says which hours it searched, and which days an all-day event blocks.
    private fun freeTime(args: JsonObject, trace: Trace, now: ZonedDateTime): ToolResult {
        val days = days(args, now.toLocalDate())
        val (first, last) = days.start to days.endInclusive
        val minutes = resolveDuration(args.text("duration")).plusSeconds(59).toMinutes().toInt()
        val window = Window(args.find("after")?.let(::resolveTime), args.find("before")?.let(::resolveTime))
        trace.resolved = "${text(days)}, $window, $minutes min"
        require(minutes in 1..1440) { "Duration must be 1 to 1440 minutes." }
        require(ChronoUnit.DAYS.between(first, last) <= 30) { "Search up to 31 days, from the first to the last." }
        require(last >= now.toLocalDate()) { "Those days have passed." }
        val events = source.occurrences(first, last)
        val gaps = freeGaps(events, first, last, window, minutes, now)
        val lines = gaps.take(MAX_GAPS).map { gap ->
            val end = gap.end.toLocalTime().let { if (it == LocalTime.MIDNIGHT) "midnight" else "$it" }
            "${dayText(gap.start.toLocalDate())} ${gap.start.toLocalTime()} to $end"
        }
        val found = if (gaps.isEmpty()) "No free time of at least $minutes min $window, ${text(days)}." else "Free for at least $minutes min, $window:"
        val blocked = events.filter { it.busy && it.event.allDay }.take(MAX_GAPS).map { "Busy all day ${dayText(it.event.date)}: ${it.event.title}" }
        val more = if (gaps.size > MAX_GAPS) listOf("More free time exists after these.") else emptyList()
        return ToolResult.Success((listOf(found) + lines + more + blocked).joinToString("\n"))
    }

    // Ask when there is more than one writable calendar. Keep the choice for this chat.
    private fun add(event: CalendarEvent, trace: Trace, now: ZonedDateTime): ToolResult {
        val begin = event.begin
        trace.event = buildJsonObject {
            put("title", event.title)
            put("begin_ms", begin)
            put("end_ms", event.end)
            put("all_day", event.allDay)
            event.rule?.let { put("repeat", it) }
            event.location?.let { put("location", it) }
        }
        val calendars = source.calendars()
        if (calendars.isEmpty()) return ToolResult.Error("No visible writable calendar. Enable one in your calendar app.")
        val calendar = destination?.takeIf { it in calendars } ?: calendars.keys.singleOrNull()
            ?: return ToolResult.ChooseCalendar(calendars) { destination = it }
        val save = { save(event, begin, calendar, calendars.getValue(calendar)) }
        return if (event.hasPassed(now)) ToolResult.NeedsConfirmation("Add an event in the past\n\n${event.describe()}", save) else save()
    }

    // Saves a checked event and gives it an id of this chat.
    private fun save(event: CalendarEvent, begin: Long, calendar: Long, name: String): ToolResult {
        val id = try {
            source.add(calendar, event)
        } catch (e: SecurityException) {
            return ToolResult.Error("Cannot access the calendar.")
        } catch (e: RuntimeException) {
            null
        } ?: return unknown() // Android also gives null when the calendar app crashed, maybe after saving
        // Read it back, so a later edit finds exactly the same event. It is saved even if that fails.
        val added = runCatching { source.occurrences(event.date, event.date).find { it.id == id } }.getOrNull()
            ?: Found(id, name, event, begin, true, begin, event.end)
        return ToolResult.Success("Added: " + remember(added))
    }

    // Build the exact changes shown to the user. Reject a mixed or ambiguous batch before writing.
    private fun change(call: ToolCall, today: LocalDate): ToolResult {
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
                val changed = event.edit(args, today)
                lines += "Edit ${if (series) "entire series" else "event"}\n$label\n→ ${changed.describe()}"
                CalendarChange(found, changed).also {
                    if (series && it.retimed) {
                        require(event.rule in repeats.values) { "Edit complex series in the calendar app." }
                        it.seriesBegin() // Fails here, before the dialog, if the series can't move there.
                    }
                }
            } else {
                val day = args.find("date")?.let { resolveDate(it, today) }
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
            val fresh = runCatching { selected.groupBy { it.event.date }.all { (day, rows) -> source.occurrences(day, day).containsAll(rows) } }
            when {
                fresh.isFailure -> ToolResult.Error("Cannot access the calendar.")
                !fresh.getOrThrow() -> ToolResult.Error("The calendar changed. Search again before making changes.")
                else -> apply(changes).also { if (it is ToolResult.Success) for (i in seen.indices) if (seen[i]?.id in ids) seen[i] = null }
            }
        }
        return ToolResult.NeedsConfirmation(lines.joinToString("\n\n"), execute)
    }

    private fun apply(changes: List<CalendarChange>) = try {
        if (!source.apply(changes)) ToolResult.Error("Could not apply the calendar changes.")
        else ToolResult.Success(changes.joinToString("\n") {
            when {
                it.to != null -> "Updated: ${it.to.describe()}"
                it.day != null -> "Deleted only on ${dayText(it.day)}: ${it.found.event.title}"
                else -> "Deleted: ${it.found.event.describe()}"
            }
        })
    } catch (e: SecurityException) {
        ToolResult.Error("Cannot access the calendar.")
    } catch (e: Exception) {
        unknown()
    }

    private fun unknown() = ToolResult.Final("Hven can't tell whether this was saved: check the calendar.", "unknown_outcome")

    companion object {
        val names = setOf("find_events", "add_event", "edit_events", "delete_events", "find_free_time")
    }
}
