// Finds, adds, changes and deletes calendar events, and finds free time between them.
// An edit names an event and its day, or uses ids seen in this chat. Deleting needs ids. A batch gets one preview and one confirmation.
package io.github.tostapane.hven

import java.lang.Character.UnicodeScript
import java.text.Normalizer
import java.time.*
import java.time.temporal.ChronoUnit
import kotlinx.serialization.json.*

private const val MAX_GAPS = 5
private const val MAX_EVENTS = 20

// Scripts without spaces between words: there, any part of a title can be a word.
private val UNSPACED = setOf(UnicodeScript.HAN, UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA, UnicodeScript.THAI, UnicodeScript.LAO,
    UnicodeScript.KHMER, UnicodeScript.MYANMAR, UnicodeScript.TIBETAN)

// The letters whose accents a change ignores.
private const val ACCENTED = "\\p{IsLatin}\\p{IsGreek}\\p{IsCyrillic}"

// A mark on the letter before it, or an invisible joiner inside a word.
private fun joins(c: Int) = c == 0x200C || c == 0x200D || Character.getType(c).toByte() in
    setOf(Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK)

// Whether a word goes on from one code point to the next. A letter and its mark are never two words.
private fun sameWord(a: Int, b: Int): Boolean {
    fun part(c: Int) = Character.isLetterOrDigit(c) || joins(c)
    return part(a) && (joins(b) || part(b) && UnicodeScript.of(a) !in UNSPACED && UnicodeScript.of(b) !in UNSPACED)
}

// One per chat: the ids and the chosen calendar end with it.
class CalendarTools(private val source: CalendarSource) {
    // Chat-local ids are small and cannot address an arbitrary event.
    private val seen = mutableListOf<Found?>()
    private var destination: Long? = null
    // Whether an event in the past was refused: in this message, and in the one before, which the user is answering now.
    private var refused = false
    private var answering = false
    private val shifted = mutableSetOf<Pair<Long, Shift>>() // in this message: the same shift must not move an event twice

    // A new message from the user.
    fun beginTurn() {
        shifted.clear()
        answering = refused
        refused = false
    }

    // Reuse the id of the same occurrence on repeated searches.
    private fun remember(found: Found): String {
        var index = seen.indexOf(found)
        if (index < 0) {
            index = seen.size
            seen.add(found)
        }
        return numbered(index + 1, found.event.describe())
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
            else -> change(call, trace, now.toLocalDate())
        }
    } catch (e: DateTimeException) {
        ToolResult.Error("Invalid calendar date or time.")
    } catch (e: IllegalArgumentException) {
        ToolResult.Error(e.message ?: "Invalid calendar request.")
    } catch (e: Exception) {
        ToolResult.Error("Cannot access the calendar.")
    }

    // The event a call describes. One in the past is usually a wrong date, so the model hears what day it is. If the user really
    // means the past, the very next message gets a confirmation instead. Its date can differ: the first one may have been wrong.
    private fun create(args: JsonObject, now: ZonedDateTime): CalendarEvent {
        val event = CalendarEvent.create(args, now)
        if (event.hasPassed(now) && !answering) {
            refused = true
            throw IllegalArgumentException("Nothing was saved: ${event.describe()} is in the past. Now it is ${dayText(now.toLocalDate())} " +
                "${now.toLocalTime().truncatedTo(ChronoUnit.MINUTES)}. If the date is wrong, correct it and try again. If the user means a past " +
                "event, ask them to confirm. After they say yes, call add_event again with the past date they mean, and it can be saved.")
        }
        return event
    }

    // The event add_event would save, for the approval dialog. Null if the request is invalid: execute() says why. Also null for
    // an event in the past: its own confirmation is the approval, so the user is asked only once.
    private fun proposal(args: JsonObject, now: ZonedDateTime): String? = runCatching { create(args, now).takeUnless { it.hasPassed(now) }?.also { it.begin }?.describe() }.getOrNull()

    // For searches and suggestions: all title words, without regard to case or any mark.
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
        val query = args.find("query").orEmpty()
        val today = now.toLocalDate()
        val year = today..today.plusYears(1)
        val days = if ("date" in args) days(args, today) else args.find("until")?.let { today..resolveDate(it, today) } ?: year
        val (first, last) = days.start to days.endInclusive
        trace.resolved = text(days)
        require(ChronoUnit.DAYS.between(first, last) <= 400) { "Search up to 400 days ahead of the start date." }
        val matches = titled(days, query)
        // The user often doesn't know the date either: say where it is instead of only that it isn't here.
        val other = if (matches.isNotEmpty() || query.isBlank()) emptyList() else similar(year, query).ifEmpty { similar(today.minusMonths(6)..today, query) }
        return ToolResult.Success(when {
            other.isNotEmpty() -> (if ("date" in args) "Not on ${text(days)}, but:\n" else "") + show(other)
            matches.isEmpty() -> "No events, ${text(days)}."
            else -> "${text(days)}:\n${show(matches)}"
        } + "\n" + todayText(today))
    }

    // The events of these days with every word in the title. A search also takes parts of words.
    private fun titled(days: ClosedRange<LocalDate>, query: String) = fold(query).trim().split(Regex("\\s+")).let { words ->
        source.occurrences(days.start, days.endInclusive).filter { found -> words.all { it in fold(found.event.title) } }
    }

    // Whether these words can say which event to change: all of them are whole words of its title.
    private fun names(query: String, event: CalendarEvent): Boolean {
        val title = unaccented(event.title, ACCENTED)
        return unaccented(query, ACCENTED).trim().split(Regex("\\s+")).all { word ->
            generateSequence(title.indexOf(word)) { title.indexOf(word, it + 1) }.takeWhile { it >= 0 }.any { start ->
                val end = start + word.length
                !(start > 0 && sameWord(title.codePointBefore(start), title.codePointAt(start))) &&
                    !(end < title.length && sameWord(title.codePointBefore(end), title.codePointAt(end)))
            }
        }
    }

    // The next day of each event whose title has the most of these words, at least half. Only to suggest: a change needs them all.
    private fun similar(days: ClosedRange<LocalDate>, query: String): List<Found> {
        val words = fold(query).trim().split(Regex("\\W+")).filter { it.length > 2 }
        val scored = source.occurrences(days.start, days.endInclusive).distinctBy { it.id }
            .map { found -> words.count { it in fold(found.event.title) } to found }
        val best = scored.maxOfOrNull { it.first } ?: 0
        return if (best == 0 || best * 2 < words.size) emptyList() else scored.filter { it.first == best }.map { it.second }
    }

    // The first of these events with their ids, which can be used from now on.
    private fun show(events: List<Found>) = events.take(MAX_EVENTS).joinToString("\n", transform = ::remember) +
        if (events.size > MAX_EVENTS) "\nMore events exist. Narrow the search." else ""

    // The model doesn't know the date: this shows it when it searched the wrong days.
    private fun todayText(today: LocalDate) = "Today is ${dayText(today)}."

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
        return ToolResult.Success((listOf(found) + lines + more + blocked + todayText(now.toLocalDate())).joinToString("\n"))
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
        refused = false // the date was corrected: the next message answers nothing
        // Read it back, so a later edit finds exactly the same event. It is saved even if that fails.
        val added = runCatching { source.occurrences(event.date, event.date).find { it.id == id } }.getOrNull()
            ?: Found(id, name, event, begin, true, begin, event.end)
        return ToolResult.Success("Added: " + remember(added))
    }

    // Build the exact changes shown to the user. Reject a mixed or ambiguous batch before writing.
    private fun change(call: ToolCall, trace: Trace, today: LocalDate): ToolResult {
        val args = call.args
        val selected = if ("ids" !in args) listOf(named(args, trace, today)) else {
            val chosen = args.getValue("ids").jsonArray.map { requireNotNull(seen.getOrNull(it.jsonPrimitive.int - 1)) { "Unknown event id. Use find_events first." } }
            // The id says which event. A name and a day may come with it if they are that event's.
            val name = args.find("event")
            val on = args.find("on")?.let { resolveDate(it, today) }
            require(chosen.all { found -> (name == null || names(name, found.event)) && (on == null || on == found.event.date) }) {
                "Give ids, or an event and the day it is on, not both. A new day goes in when."
            }
            chosen
        }
        val ids = selected.map { it.id }.toSet()
        trace.target = ids.joinToString()
        val shift = args.find("shift")?.let(::resolveShift)
        require(shift == null || ids.none { it to shift in shifted }) { ALREADY_DONE }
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
                else -> apply(changes).also {
                    if (it is ToolResult.Success) {
                        for (i in seen.indices) if (seen[i]?.id in ids) seen[i] = null
                        if (shift != null) shifted += ids.map { id -> id to shift }
                    }
                }
            }
        }
        return ToolResult.NeedsConfirmation(lines.joinToString("\n\n"), execute)
    }

    // The one event with these words in its title on the day it is on now. Finding it doesn't show its id, so it can't be deleted with it.
    // Only an id can change a whole series: the words name a single day.
    private fun named(args: JsonObject, trace: Trace, today: LocalDate): Found {
        val title = args.text("event")
        require(fold(title).isNotBlank()) { "Say which event." }
        // Without a day, the next one of each event in the coming year. A wrong day never picks another event: the model hears where it is.
        val ahead = titled(today..today.plusYears(1), title).filter { names(title, it.event) }.distinctBy { it.id }
        val day = args.find("on")?.let { resolveDate(it, today) }
        val found = if (day == null) ahead else titled(day..day, title).filter { names(title, it.event) }
        val searched = if (day == null) text(today..today.plusYears(1)) else dayText(day)
        trace.lookup = Lookup("find_events", found.joinToString("\n") { it.event.describe() }.ifEmpty { "No events, $searched." })
        require(found.isNotEmpty()) {
            "No event called '$title' on $searched. Nothing was changed. ${todayText(today)} " +
                if (ahead.isEmpty()) "Check the day with find_events, or ask the user." else "It is here:\n${show(ahead)}\nAsk the user if it isn't clear which one."
        }
        require(found.size == 1) { "Several events match '$title' on $searched:\n${show(found)}\nNothing was changed. Ask the user which one, then use ids." }
        require(found[0].event.rule == null) {
            "This event repeats, and a change applies to the whole series:\n${show(found)}\nNothing was changed. Ask the user. If they want that, use ids."
        }
        return found[0]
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
