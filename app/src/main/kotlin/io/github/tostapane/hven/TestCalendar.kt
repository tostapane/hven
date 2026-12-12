// The made-up calendar that tests read and change, in memory. It repeats events as a real one would, so finding,
// editing and planning can be evaluated. New chat makes a fresh one.
package io.github.tostapane.hven

import java.time.DayOfWeek.MONDAY
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.time.temporal.TemporalAdjusters.previousOrSame

class TestCalendar(today: LocalDate) : CalendarSource {
    private class Row(val id: Long, var event: CalendarEvent, val busy: Boolean) { val deletedDays = mutableSetOf<LocalDate>() }

    private val rows = mutableListOf<Row>()
    private var lastId = 0L

    init {
        fun put(title: String, day: LocalDate, start: String?, minutes: Int, repeat: String? = null, location: String? = null, busy: Boolean = true) {
            rows += Row(++lastId, CalendarEvent(title, day, start?.let(LocalTime::parse), minutes, repeat?.let(repeats::getValue), location = location), busy)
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

    override fun apply(changes: List<CalendarChange>) {
        for (change in changes) {
            val row = rows.first { it.id == change.found.id }
            val to = change.to
            when {
                to == null && change.day != null -> row.deletedDays += change.day
                to == null -> rows -= row
                else -> row.event = to.copy(date = Instant.ofEpochMilli(change.seriesBegin())
                    .atZone(if (to.allDay) ZoneOffset.UTC else to.zone).toLocalDate())
            }
        }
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
