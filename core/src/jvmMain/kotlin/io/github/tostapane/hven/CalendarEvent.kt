// Calendar arithmetic shared by Android and the benchmark. Timed events use local wall
// time. Android stores all-day dates at midnight UTC, even on a phone in another zone.
package io.github.tostapane.hven

import java.time.*
import java.time.temporal.ChronoUnit
import kotlinx.serialization.json.*

val repeats = mapOf(
    "daily" to "FREQ=DAILY", "weekdays" to "FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR",
    "weekly" to "FREQ=WEEKLY", "monthly" to "FREQ=MONTHLY", "yearly" to "FREQ=YEARLY",
)

data class CalendarEvent(
    val title: String, val date: LocalDate, val start: LocalTime?, val minutes: Int,
    val rule: String? = null, val zone: ZoneId = ZoneId.systemDefault(), val location: String? = null,
) {
    val allDay get() = start == null
    val begin: Long get() {
        val local = date.atTime(start ?: LocalTime.MIDNIGHT)
        val zoned = local.atZone(if (allDay) ZoneOffset.UTC else zone)
        require(zoned.toLocalDateTime() == local) { "That local time does not exist." }
        return zoned.toInstant().toEpochMilli()
    }
    val end get() = begin + minutes * 60_000L

    // Whether it started before now. An all-day event has passed only when its day is over.
    fun hasPassed(now: ZonedDateTime) =
        if (allDay) date < now.toLocalDate() else begin < now.truncatedTo(ChronoUnit.MINUTES).toInstant().toEpochMilli()

    // Show enough detail for the model and the confirmation card to distinguish matches.
    fun describe(): String {
        val time = if (allDay) "all day" else "$start, $minutes min"
        val repeat = rule?.let { r -> repeats.entries.find { it.value == r }?.key ?: r }
        // A location can come from someone else's invitation: one line, and not a whole page of directions.
        val place = location?.replace(Regex("\\s+"), " ")?.take(200)
        return "$title, ${dayText(date)} $time" + (repeat?.let { ", repeats $it" } ?: "") + (place?.let { ", at $it" } ?: "")
    }

    // Apply either a replacement or a relative shift to each field.
    fun edit(args: JsonObject, today: LocalDate): CalendarEvent {
        val shift = args.find("shift")?.let(::resolveShift) ?: Shift(0, 0, 0)
        val asked = args.find("when")?.let { resolveWhen(it, today) } ?: When()
        require(asked.delay == null && !asked.allDay) { "Give the new date, the new time or both." }
        require("shift" !in args || asked.date == null) { "Give a new date or a shift, not both." }
        require(shift.minutes == 0L || asked.time == null) { "Give a new time or a shift in hours and minutes, not both." }
        val day = asked.date ?: date
        val time = asked.time ?: start
        require(time != null || shift.minutes == 0L && "duration" !in args) { "Specify a start time first." }
        val moved = day.atTime(time ?: LocalTime.MIDNIGHT).plusMonths(shift.months).plusDays(shift.days).plusMinutes(shift.minutes)
        val duration = minutes(args) ?: if (allDay && time != null) 60 else minutes
        val changed = copy(
            title = args["title"]?.jsonPrimitive?.content?.trim() ?: title, date = moved.toLocalDate(),
            start = if (time == null) null else moved.toLocalTime(), minutes = duration,
            location = if ("location" in args) place(args) else location,
        )
        require(changed != this) { "No change requested for $title." }
        return changed.checked()
    }

    // Keep invalid values out of both the preview and the provider.
    private fun checked(): CalendarEvent {
        require(title.isNotBlank()) { "Give the event a title." }
        require(minutes in 1..1440) { "Duration must be 1 to 1440 minutes." }
        require(rule != repeats["weekdays"] || date.dayOfWeek.value <= 5) { "Choose a weekday for the first event." }
        return this
    }

    companion object {
        // An event without a start is an appointment whose time is missing. All day has to be said.
        fun create(args: JsonObject, now: ZonedDateTime): CalendarEvent {
            val asked = resolveWhen(args.text("when"), now.toLocalDate())
            require(asked.delay == null) { "Not saved: give the date and the time, not a delay." }
            require(asked.allDay || asked.time != null) { "Not saved: ask the user for the time, or write all day after the date." }
            val date = requireNotNull(asked.date) { "Not saved: give the date too, e.g. today 3pm." }
            val time = asked.time
            require(time != null || "duration" !in args) { "A duration needs a start time." }
            val minutes = if (time == null) 1440 else minutes(args) ?: 60
            return CalendarEvent(args.text("title").trim(), date, time, minutes,
                args.find("repeat")?.let(repeats::getValue), now.zone, place(args)).checked()
        }

        // Calendars keep whole minutes.
        private fun minutes(args: JsonObject): Int? = args.find("duration")?.let(::resolveDuration)?.let {
            require(it.seconds % 60 == 0L) { "Give the duration in whole minutes." }
            it.toMinutes().toInt()
        }

        // An empty location removes it.
        private fun place(args: JsonObject) = args["location"]?.jsonPrimitive?.content?.trim()?.ifEmpty { null }
    }
}
