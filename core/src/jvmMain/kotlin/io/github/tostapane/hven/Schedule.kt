// When reminders ring: what a call asks for, repeats, and clock changes. The host saves them and rings them.
package io.github.tostapane.hven

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlinx.serialization.json.JsonObject

// A saved row. Only list items have a list. A reminder has either a local time (at), which follows the phone's clock,
// or the exact moment for "in 90 minutes". With days it repeats, and at is the next time.
data class Saved(
    val id: Long, val text: String, val at: LocalDateTime? = null, val list: String? = null, val days: Set<DayOfWeek> = emptySet(),
    val moment: Instant? = null,
)

// e.g. "every day", "every Monday, Friday".
fun repeatText(days: Set<DayOfWeek>) =
    "every " + if (days.size == 7) "day" else days.joinToString { it.getDisplayName(TextStyle.FULL, Locale.ENGLISH) }

// The first of these days, from start on, whose time is still to come.
fun nextTime(days: Set<DayOfWeek>, time: LocalTime, now: ZonedDateTime, start: LocalDate = now.toLocalDate()): LocalDateTime {
    val first = maxOf(start, now.toLocalDate())
    return (0L..7L).map { first.plusDays(it).atTime(time) }.first { it.dayOfWeek in days && it.ringsAfter(now) }
}

// What the phone's clock shows when a reminder rings. Null if it has no time yet.
fun Saved.localTime(zone: ZoneId) = moment?.atZone(zone)?.toLocalDateTime() ?: at

// Sets when a new or edited reminder rings, and the days it repeats on. An edit keeps what the call leaves out.
// now: the reference time of the turn, so "in 12 minutes" counts from the user's message.
fun schedule(args: JsonObject, now: ZonedDateTime, item: Saved): Saved {
    val asked = args.find("when")?.let { resolveWhen(it, now.toLocalDate()) } ?: When()
    require(!asked.allDay) { "A reminder needs a time, not all day: ask the user." }
    val (delay, date, time) = Triple(asked.delay, asked.date, asked.time)
    val days = weekdays(args) ?: item.days
    val old = item.localTime(now.zone)
    if (old != null && delay == null && date == null && time == null && days == item.days) return item
    require(delay == null || days.isEmpty()) { "A repeating reminder needs a time, not a delay." }
    // The exact moment: a clock change or a trip to another time zone must not change how long it takes.
    val new = if (delay != null) item.copy(at = null, days = days, moment = now.plus(delay).truncatedTo(ChronoUnit.SECONDS).toInstant())
    else {
        val clock = requireNotNull(time ?: old?.toLocalTime()) { "The time is missing: ask the user." }
        val at = if (days.isEmpty()) {
            // Only a time: the next time the clock shows it, like an alarm.
            (date ?: old?.toLocalDate())?.atTime(clock) ?: now.toLocalDate().atTime(clock).let { if (it > now.toLocalDateTime()) it else it.plusDays(1) }
        } else {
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
fun Saved.describe(zone: ZoneId) = text + (localTime(zone)?.let {
    (if (days.isEmpty()) ", " else ", ${repeatText(days)}, next ") + "${dayText(it.toLocalDate())} ${it.toLocalTime().truncatedTo(ChronoUnit.SECONDS)}"
} ?: "")

// A local time that a clock change skips rings an hour later, on that day only.
fun ringTime(at: LocalDateTime, zone: ZoneId) = at.atZone(zone).toInstant().toEpochMilli()

fun Saved.ringTime(zone: ZoneId) = moment?.toEpochMilli() ?: ringTime(at!!, zone)

// These compare real moments. Local times alone are wrong around a clock change.
fun Saved.isDue(now: ZonedDateTime) = ringTime(now.zone) <= now.toInstant().toEpochMilli()

fun LocalDateTime.ringsAfter(now: ZonedDateTime) = ringTime(this, now.zone) > now.toInstant().toEpochMilli()
