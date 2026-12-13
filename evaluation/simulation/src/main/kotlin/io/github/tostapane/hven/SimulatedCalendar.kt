// The made-up calendar that tests read and change, in memory. It repeats events as a real one would, so finding,
// editing and planning can be evaluated. It starts the same for the same day and time zone.
package io.github.tostapane.hven

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.time.ZonedDateTime
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// items: the events of the phone's JSON. Without a start they last all day. calendars: their names, the first is the default.
internal class SimulatedCalendar(now: ZonedDateTime, items: List<JsonObject>, private val calendars: List<String>) : CalendarSource {
    private data class Row(
        val id: Long, val event: CalendarEvent, val busy: Boolean, val calendar: String, val writable: Boolean, val deletedDays: Set<LocalDate> = emptySet(),
    )

    private var rows = items.mapIndexed { i, item ->
        val start = item.find("start")?.let(LocalTime::parse)
        val event = CalendarEvent(item.text("title"), day(item.find("day"), now.toLocalDate()), start,
            if (start == null) 1440 else item.text("minutes").toInt(), item.find("repeat")?.let(repeats::getValue), now.zone, item.find("location"))
        Row(i + 1L, event, !item.flag("free"), item.find("calendar") ?: calendars[0], !item.flag("readonly"))
    }
    private var lastId = rows.size.toLong()

    // The events as they are saved, not every time they repeat.
    fun record() = JsonArray(rows.map { row ->
        buildJsonObject {
            val event = row.event
            put("id", row.id)
            put("title", event.title)
            put("date", event.date.toString())
            put("start", event.start?.toString() ?: "all day")
            put("minutes", event.minutes)
            event.rule?.let { rule -> put("repeat", repeats.entries.first { it.value == rule }.key) }
            event.location?.let { put("location", it) }
            put("calendar", row.calendar)
            if (row.deletedDays.isNotEmpty()) put("skipped", words(row.deletedDays.map(LocalDate::toString)))
        }
    })

    override fun occurrences(first: LocalDate, last: LocalDate): List<Found> =
        generateSequence(first.minusDays(1)) { it.plusDays(1) }.takeWhile { it <= last }.flatMap { day ->
            rows.filter { it.event.happensOn(day) && day !in it.deletedDays }.map { found(it, day) }
        }.filter { it.event.date >= first || !it.event.allDay && it.end > first.atStartOfDay(it.event.zone).toInstant().toEpochMilli() }
            .sortedWith(compareBy({ it.event.date }, { it.event.start })).toList()

    private fun found(row: Row, day: LocalDate): Found {
        val event = row.event.copy(date = day)
        return Found(row.id, row.calendar, event, row.event.begin, row.writable, event.begin, event.end, row.busy)
    }

    override fun calendars() = calendars.withIndex().associate { (i, name) -> i + 1L to name }

    override fun add(calendar: Long, event: CalendarEvent): Long {
        rows += Row(++lastId, event, true, calendars[(calendar - 1).toInt()], true)
        return lastId
    }

    // Works on a copy, which replaces the rows only if every change went through.
    override fun apply(changes: List<CalendarChange>): Boolean {
        var next = rows
        for (change in changes) {
            val row = next.find { it.id == change.found.id } ?: return false
            val new = changed(row, change)
            next = if (new == null) next - row else next.map { if (it == row) new else it }
        }
        rows = next
        return true
    }

    // Null if the whole event is deleted.
    private fun changed(row: Row, change: CalendarChange): Row? {
        val to = change.to
        val day = change.day
        if (to == null) return if (day == null) null else row.copy(deletedDays = row.deletedDays + day)
        val zone = if (to.allDay) ZoneOffset.UTC else to.zone
        return row.copy(event = to.copy(date = Instant.ofEpochMilli(change.seriesBegin()).atZone(zone).toLocalDate()))
    }
}

// A month without the 31st, or a year without February 29, is skipped, as in Android's calendar.
internal fun CalendarEvent.happensOn(day: LocalDate) = day >= date && when (rule) {
    null -> day == date
    repeats["daily"] -> true
    repeats["weekdays"] -> day.dayOfWeek.value <= 5
    repeats["weekly"] -> day.dayOfWeek == date.dayOfWeek
    repeats["monthly"] -> day.dayOfMonth == date.dayOfMonth
    repeats["yearly"] -> day.dayOfMonth == date.dayOfMonth && day.month == date.month
    else -> error("Unknown repeat $rule")
}
