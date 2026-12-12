// Where the calendar tools read and save events: the phone's calendars (CalendarContract), or the made-up one
// that tests use (TestCalendar.kt).
package io.github.tostapane.hven

import android.content.ContentProviderOperation
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.provider.CalendarContract
import android.provider.CalendarContract.Attendees
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

// One occurrence of an event. begin and end are the real moments, seriesStart the first occurrence. Not busy: the
// event is marked as free, or the user declined it.
data class Found(
    val id: Long, val calendar: String, val event: CalendarEvent, val seriesStart: Long, val writable: Boolean,
    val begin: Long, val end: Long, val busy: Boolean = true,
)

// Changes the event or whole series to another, or deletes it (to = null), on one day only if day is given.
class CalendarChange(val found: Found, val to: CalendarEvent?, val day: LocalDate? = null) {
    val retimed get() = to != null && to.copy(title = found.event.title, location = found.event.location) != found.event

    // The new first occurrence, so that the one the user saw lands on the date they confirmed. Months differ in length:
    // monthly and yearly series count back in months, the others move by the same number of days.
    fun seriesBegin(): Long {
        val event = found.event
        val moved = to!!.date
        val first = Instant.ofEpochMilli(found.seriesStart).atZone(if (event.allDay) ZoneOffset.UTC else event.zone).toLocalDate()
        if (event.rule != repeats["monthly"] && event.rule != repeats["yearly"]) {
            return to.copy(date = first.plusDays(ChronoUnit.DAYS.between(event.date, moved))).begin
        }
        val months = ChronoUnit.MONTHS.between(first, event.date)
        val newFirst = moved.minusMonths(months)
        require(newFirst.plusMonths(months) == moved) {
            "Can't move this series to day ${moved.dayOfMonth}: the month it starts in is shorter. Edit it in the calendar app."
        }
        return to.copy(date = newFirst).begin
    }
}

interface CalendarSource {
    // Every occurrence that touches these days, in order. Fails if the calendar can't be read.
    fun occurrences(first: LocalDate, last: LocalDate): List<Found>
    // The calendars that take new events, with the name to show.
    fun calendars(): Map<Long, String>
    // Null if it wasn't saved.
    fun add(calendar: Long, event: CalendarEvent): Long?
    // All or nothing.
    fun apply(changes: List<CalendarChange>)
}

class PhoneCalendar(private val resolver: ContentResolver) : CalendarSource {
    // Instances expands repeats and exceptions. Cover both local and UTC days, then filter each in its zone.
    override fun occurrences(first: LocalDate, last: LocalDate): List<Found> {
        val local = ZoneId.systemDefault()
        val uri = Instances.CONTENT_URI.buildUpon()
        ContentUris.appendId(uri, first.minusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
        ContentUris.appendId(uri, last.plusDays(2).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
        val columns = arrayOf(Instances.EVENT_ID, Instances.TITLE, Instances.BEGIN, Instances.END, Instances.ALL_DAY,
            Instances.RRULE, Instances.DTSTART, Instances.CALENDAR_DISPLAY_NAME, Instances.CALENDAR_ACCESS_LEVEL, Instances.RDATE,
            Instances.EVENT_LOCATION, Instances.AVAILABILITY, Instances.SELF_ATTENDEE_STATUS)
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
                    it.getString(5) ?: it.getString(9), location = it.getString(10)?.trim()?.ifEmpty { null })
                val busy = it.getInt(11) != Events.AVAILABILITY_FREE && it.getInt(12) != Attendees.ATTENDEE_STATUS_DECLINED
                result += Found(it.getLong(0), it.getString(7).orEmpty(), event, it.getLong(6),
                    it.getInt(8) >= Calendars.CAL_ACCESS_CONTRIBUTOR, begin, end, busy)
            }
        }
        return result.sortedWith(compareBy({ it.event.date }, { it.event.start }))
    }

    // Only visible calendars that allow new events are offered as destinations.
    override fun calendars(): Map<Long, String> {
        val columns = arrayOf(Calendars._ID, Calendars.CALENDAR_DISPLAY_NAME, Calendars.ACCOUNT_NAME)
        val filter = "${Calendars.VISIBLE}=1 AND ${Calendars.CALENDAR_ACCESS_LEVEL}>=${Calendars.CAL_ACCESS_CONTRIBUTOR}"
        val choices = mutableMapOf<Long, String>()
        resolver.query(Calendars.CONTENT_URI, columns, filter, null, null)?.use {
            while (it.moveToNext()) choices[it.getLong(0)] = "${it.getString(1).orEmpty()} · ${it.getString(2).orEmpty()}"
        }
        return choices
    }

    override fun add(calendar: Long, event: CalendarEvent): Long? {
        val values = times(event)
        values.put(Events.TITLE, event.title)
        values.put(Events.EVENT_LOCATION, event.location)
        values.put(Events.CALENDAR_ID, calendar)
        return resolver.insert(Events.CONTENT_URI, values)?.let(ContentUris::parseId)
    }

    // A recurring series stores a duration instead of an end timestamp.
    private fun times(event: CalendarEvent) = ContentValues().apply {
        put(Events.DTSTART, event.begin)
        put(Events.ALL_DAY, if (event.allDay) 1 else 0)
        put(Events.EVENT_TIMEZONE, if (event.allDay) "UTC" else event.zone.id)
        if (event.rule == null) {
            put(Events.DTEND, event.end)
        } else {
            put(Events.RRULE, event.rule)
            put(Events.DURATION, if (event.allDay) "P1D" else "PT${event.minutes * 60}S")
        }
    }

    override fun apply(changes: List<CalendarChange>) {
        resolver.applyBatch(CalendarContract.AUTHORITY, ArrayList(changes.map(::operation)))
    }

    // Writes only what changed, so an edit of the title can't touch the location or the times.
    private fun operation(change: CalendarChange): ContentProviderOperation {
        val found = change.found
        val uri = ContentUris.withAppendedId(Events.CONTENT_URI, found.id)
        val to = change.to
        if (to == null && change.day != null) {
            return ContentProviderOperation.newInsert(ContentUris.withAppendedId(Events.CONTENT_EXCEPTION_URI, found.id))
                .withValue(Events.ORIGINAL_INSTANCE_TIME, found.begin)
                .withValue(Events.STATUS, Events.STATUS_CANCELED).build()
        }
        if (to == null) return ContentProviderOperation.newDelete(uri).withExpectedCount(1).build()
        val values = if (change.retimed) times(to) else ContentValues()
        if (change.retimed && to.rule != null) values.put(Events.DTSTART, change.seriesBegin())
        if (to.title != found.event.title) values.put(Events.TITLE, to.title)
        if (to.location != found.event.location) values.put(Events.EVENT_LOCATION, to.location)
        return ContentProviderOperation.newUpdate(uri).withValues(values).withExpectedCount(1).build()
    }
}
