// What the tools can reach: the real phone, or the simulation in tests. Every capability is required, so one that the
// simulation lacks doesn't compile instead of falling through to the user's data.
package io.github.tostapane.hven

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

class Phone(
    val clock: () -> ZonedDateTime,
    val permissions: Permissions,
    val calendar: CalendarSource,
    val contacts: ContactSource,
    val storage: Storage,
    val memories: Memories,
    val reminders: ReminderAlarms,
    val files: FileSource,
    val apps: Apps,
    val media: Media,
    val device: Device,
    val notifications: Notifications,
)

fun interface Permissions { fun granted(permission: String): Boolean }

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
    // All or nothing. False if the calendar refused them, so nothing changed.
    fun apply(changes: List<CalendarChange>): Boolean
}

// link: an address that still finds the contact after edits and syncs.
class Contact(val name: String, val link: String) {
    val numbers = linkedSetOf<String>()
    val emails = linkedSetOf<String>()

    // A short, unambiguous result, including contacts missing a phone number or email.
    fun line() = "$name: phone ${numbers.joinToString().ifEmpty { "none" }}, email ${emails.joinToString().ifEmpty { "none" }}"
}

// Only contacts with a number or an email. Throws IllegalArgumentException with a message for the model on failure.
interface ContactSource {
    fun contacts(wanted: (String) -> Boolean): List<Contact>
    fun linked(link: String): Contact? // null if it is gone
}

// Hven's own storage failed.
class StorageException(cause: Throwable? = null) : RuntimeException(cause)

// Notes, reminders and list items: kind is "note", "reminder" or "list". Throws StorageException.
interface Storage {
    fun all(kind: String): List<Saved> // oldest first
    fun add(kind: String, item: Saved): Saved // with its new id, which no other item ever had
    // Changes the item, or deletes it if new is null, only if it is still as it was read. False if it isn't.
    fun replace(old: Saved, new: Saved?): Boolean
    fun delete(items: List<Saved>)
}

// What the user asked to remember. Both changes happen only if the old records are still as they were read. Throws StorageException.
interface Memories {
    fun memories(): List<Memory>
    fun save(old: Memory?, new: Memory): Boolean // without old, only if no memory of this kind has the same key
    fun forget(items: List<Memory>): Boolean // all of them or none
}

interface ReminderAlarms {
    fun canShow(): Boolean // false if the user turned them off
    fun canBeExact(): Boolean
    fun refresh() // after a change: sets the alarm for the next reminder
}

// address: what the phone calls the file. folder: its path, for the user and the model.
class PhoneFile(val address: String, val name: FileName, val folder: String)

// The files of the folders the user shared.
interface FileSource {
    fun shared(): Boolean // whether the user shared any folder
    fun files(): List<PhoneFile> // from the last look at the folders
    fun newer(): List<PhoneFile>? // looks again. Null if the last look is recent
    fun type(file: PhoneFile): String? // null if it is gone
    fun canOpen(file: PhoneFile): Boolean
    fun read(file: PhoneFile, limit: Int): String? // at most limit characters. Null on failure
}

data class App(val name: String, val packageName: String, val activity: String = "")

// The other apps. open: null if the request went out, otherwise the error for the model.
interface Apps {
    fun installed(): List<App>
    fun open(request: AppRequest): String?
    suspend fun keptScreen(): Boolean // whether Hven is still on screen after a silent request
}

// The music player and its volume. Throws SecurityException if a change is denied.
interface Media {
    val min: Int
    val max: Int
    fun level(): Int
    fun set(level: Int)
    fun step(up: Boolean)
    fun press(button: String) // play, pause, next or previous. Nobody says whether the player reacted
}

// Null: this reading failed.
class DeviceStatus(
    val battery: Int?, val charging: Boolean?, val wifi: Boolean?, val bluetooth: Boolean?, val doNotDisturb: Boolean?, val freeGb: Long?,
)

interface Device {
    fun status(): DeviceStatus
    fun flashlight(on: Boolean): String? // null if it worked, otherwise the error for the model
}

class Notice(val app: String, val title: String, val text: String, val time: LocalDateTime)

// The notifications on screen now. Null on failure.
fun interface Notifications { fun read(): List<Notice>? }
