// Calendar arithmetic shared by Android and the benchmark. Timed events use local wall
// time. Android stores all-day dates at midnight UTC, even on a phone in another zone.
package io.github.tostapane.hven

import java.time.*
import java.time.format.TextStyle
import java.util.Locale
import kotlinx.serialization.json.*

internal val repeats = mapOf(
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

    // Show enough detail for the model and the confirmation card to distinguish matches.
    fun describe(): String {
        val day = date.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH)
        val time = if (allDay) "all day" else "$start, $minutes min"
        val repeat = rule?.let { r -> repeats.entries.find { it.value == r }?.key ?: r }
        // A location can come from someone else's invitation: one line, and not a whole page of directions.
        val place = location?.replace(Regex("\\s+"), " ")?.take(200)
        return "$title, $day $date $time" + (repeat?.let { ", repeats $it" } ?: "") + (place?.let { ", at $it" } ?: "")
    }

    // Apply either a replacement or a relative shift to each field.
    fun edit(args: JsonObject): CalendarEvent {
        require("shift_days" !in args || "date" !in args) { "Give a date or a day shift." }
        require("shift_minutes" !in args || "start" !in args) { "Give a start time or a minute shift." }
        val day = args["date"]?.let { LocalDate.parse(it.jsonPrimitive.content) } ?: date
        val time = args["start"]?.let { LocalTime.parse(it.jsonPrimitive.content) } ?: start
        require(time != null || "shift_minutes" !in args && "duration_minutes" !in args) { "Specify a start time first." }
        val moved = day.atTime(time ?: LocalTime.MIDNIGHT)
            .plusDays(args["shift_days"]?.jsonPrimitive?.long ?: 0)
            .plusMinutes(args["shift_minutes"]?.jsonPrimitive?.long ?: 0)
        val duration = args["duration_minutes"]?.jsonPrimitive?.int ?: if (allDay && time != null) 60 else minutes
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
        // Without a start time the event occupies its entire date.
        fun create(args: JsonObject): CalendarEvent {
            val time = args["start"]?.let { LocalTime.parse(it.jsonPrimitive.content) }
            require(time != null || "duration_minutes" !in args) { "A duration needs a start time." }
            val minutes = if (time == null) 1440 else args["duration_minutes"]?.jsonPrimitive?.int ?: 60
            return CalendarEvent(args.text("title").trim(), LocalDate.parse(args.text("date")), time, minutes,
                args["repeat"]?.let { repeats.getValue(it.jsonPrimitive.content) }, location = place(args)).checked()
        }

        // An empty location removes it.
        private fun place(args: JsonObject) = args["location"]?.jsonPrimitive?.content?.trim()?.ifEmpty { null }
    }
}
