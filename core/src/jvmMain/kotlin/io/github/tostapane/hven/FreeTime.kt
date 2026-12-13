// Finds the gaps between events. Works on real moments, so days with a clock change come out right.
package io.github.tostapane.hven

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

private val DAY_START = LocalTime.of(9, 0)
private val DAY_END = LocalTime.of(18, 0)

// The part of each day to search: 09:00-18:00, or from after to midnight, or from midnight to before.
// A null end is midnight.
internal class Window(after: LocalTime?, before: LocalTime?) {
    val start: LocalTime = after ?: if (before == null) DAY_START else LocalTime.MIDNIGHT
    val end: LocalTime? = (before ?: if (after == null) DAY_END else null)?.takeIf { it != LocalTime.MIDNIGHT }

    init {
        require(end == null || start < end) { "The time window must start before it ends, on the same day." }
    }

    override fun toString() = "between $start and ${end ?: "midnight"}"
}

internal class Gap(val start: ZonedDateTime, val end: ZonedDateTime)

// Every gap of at least some minutes, in order. Nothing before now, which is rounded up to the next minute.
internal fun freeGaps(
    events: List<Found>, first: LocalDate, last: LocalDate, window: Window, minutes: Int, now: ZonedDateTime,
): List<Gap> {
    val zone = now.zone
    val soon = now.truncatedTo(ChronoUnit.MINUTES).let { if (it < now) it.plusMinutes(1) else it }.toInstant().toEpochMilli()
    val busy = events.filter { it.busy }.map { it.span(zone) }.sortedBy { it.first }
    return generateSequence(first) { it.plusDays(1) }.takeWhile { it <= last }.flatMap { day ->
        var free = maxOf(ringTime(day.atTime(window.start), zone), soon)
        val close = ringTime(window.end?.let(day::atTime) ?: day.plusDays(1).atStartOfDay(), zone)
        buildList {
            for ((begin, end) in busy + (close to close)) {
                val until = minOf(begin, close)
                if (until - free >= minutes * 60_000L) add(Gap(moment(free, zone), moment(until, zone)))
                free = maxOf(free, end)
            }
        }
    }.toList()
}

private fun moment(time: Long, zone: ZoneId) = Instant.ofEpochMilli(time).atZone(zone)

// Android keeps all-day events in UTC, but they fill the user's own day.
private fun Found.span(zone: ZoneId) = if (!event.allDay) begin to end else
    ringTime(event.date.atStartOfDay(), zone) to ringTime(event.date.plusDays(maxOf(1L, event.minutes / 1440L)).atStartOfDay(), zone)
