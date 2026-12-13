// The made-up calendar that tests read and change, in memory. It repeats events as a real one would, so finding,
// editing and planning can be evaluated. It starts the same for the same day and time zone.
package io.github.tostapane.hven

import java.time.DayOfWeek.MONDAY
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters.previousOrSame

class SimulatedCalendar(now: ZonedDateTime) : CalendarSource {
    private data class Row(val id: Long, val event: CalendarEvent, val busy: Boolean, val deletedDays: Set<LocalDate> = emptySet())

    private var rows = emptyList<Row>()
    private var lastId = 0L

    init {
        val today = now.toLocalDate()
        fun put(title: String, day: LocalDate, start: String?, minutes: Int, repeat: String? = null, location: String? = null, busy: Boolean = true) {
            rows += Row(++lastId, CalendarEvent(title, day, start?.let(LocalTime::parse), minutes, repeat?.let(repeats::getValue), now.zone, location), busy)
        }
        put("Team standup", today.with(previousOrSame(MONDAY)), "09:30", 15, repeat = "weekdays")
        put("Lunch with Anna", today.plusDays(1), "12:30", 60, location = "Trattoria da Enzo, Via dei Vascellari 29, Rome")
        put("Project review", today.plusDays(1), "14:00", 90)
        put("Call with Marco", today.plusDays(1), "15:00", 60)
        put("Gym", today.plusDays(2), "18:00", 60, repeat = "weekly")
        put("Sofia's birthday", today.plusDays(3), null, 1440, repeat = "yearly", busy = false)
        put("Conference", today.plusDays(5), null, 1440, location = "Milan")
    }

    override fun occurrences(first: LocalDate, last: LocalDate): List<Found> =
        generateSequence(first.minusDays(1)) { it.plusDays(1) }.takeWhile { it <= last }.flatMap { day ->
            rows.filter { it.event.happensOn(day) && day !in it.deletedDays }.map { found(it, day) }
        }.filter { it.event.date >= first || !it.event.allDay && it.end > first.atStartOfDay(it.event.zone).toInstant().toEpochMilli() }
            .sortedWith(compareBy({ it.event.date }, { it.event.start })).toList()

    private fun found(row: Row, day: LocalDate): Found {
        val event = row.event.copy(date = day)
        return Found(row.id, "Test", event, row.event.begin, true, event.begin, event.end, row.busy)
    }

    override fun calendars() = mapOf(1L to "Test")

    override fun add(calendar: Long, event: CalendarEvent): Long {
        rows += Row(++lastId, event, true)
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
