// What a timer or alarm call asks for. The host hands it to the clock app (PhoneApps.kt on Android).
package io.github.tostapane.hven

import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import kotlinx.serialization.json.JsonObject

private val everyDay = DayOfWeek.entries.toSet()

// At most 24 h: AlarmClock accepts no more.
fun timerSeconds(args: JsonObject) = resolveDuration(args.text("duration")).seconds.toInt()
    .also { require(it <= 86400) { "A timer can last up to 24 hours." } }

fun timerLabel(args: JsonObject) = args.find("label")?.trim().orEmpty()

// "Timer: 1 h 30 min, pasta"
fun timerText(args: JsonObject) = "Timer: ${durationText(timerSeconds(args))}" + timerLabel(args).let { if (it.isEmpty()) "" else ", $it" }

// What the clock app gets: a time of day, and the weekdays it repeats on. moment: exactly when a delay or a given day has to ring.
class Alarm(val time: LocalTime, val days: Set<DayOfWeek>, val moment: ZonedDateTime?)

// The phone can't do a valid request. The message is for the user and ends the turn, so the model can't do something else instead.
class NotPossible(message: String) : Exception(message)

// now: the reference time of the turn, so "in 75 minutes" counts from the user's message. Alarms ring on whole minutes: a delay is
// rounded up, never early. The clock app picks the day, the next one with that time, so a delay or a given day has to agree with it.
fun resolveAlarm(args: JsonObject, now: ZonedDateTime): Alarm {
    val at = resolveWhen(args.text("when"), now.toLocalDate())
    val days = weekdays(args).orEmpty()
    require(at.delay != null || at.time != null) { "The time is missing: ask the user." }
    require(days.isEmpty() || at.delay == null && at.date == null) { "A repeating alarm needs only a time, e.g. 7am. Leave out days to ring once." }
    val delay = at.delay ?: Duration.ZERO
    val moment = if (at.time == null) now.plus(delay).plusNanos(59_999_999_999).truncatedTo(ChronoUnit.MINUTES)
        else (at.date ?: return Alarm(at.time, days, null)).atTime(at.time).atZone(now.zone)
    require(moment > now) { "That time has already passed." }
    val rings = nextTime(everyDay, moment.toLocalTime(), now).atZone(now.zone)
    if (delay >= Duration.ofDays(1) || !rings.isEqual(moment)) {
        throw NotPossible("No alarm was set. The clock app can't ring then: it only takes a time of day, less than 24 hours ahead. " +
            "Do you want a reminder for ${dayText(moment.toLocalDate())} ${moment.toLocalTime()} instead?")
    }
    return Alarm(moment.toLocalTime(), days, moment)
}

// "Alarm: 07:00 every Monday, Friday", "Alarm: 11:15" or, if it rings after midnight, "Alarm: 00:30 tomorrow"
fun alarmText(alarm: Alarm, now: ZonedDateTime) = "Alarm: ${alarm.time}" + when {
    alarm.days.isNotEmpty() -> " ${repeatText(alarm.days)}"
    nextTime(everyDay, alarm.time, now).toLocalDate() > now.toLocalDate() -> " tomorrow"
    else -> ""
}

// e.g. "1 h 30 min", "10 min", "45 s".
private fun durationText(totalSeconds: Int): String =
    listOf(totalSeconds / 3600 to "h", totalSeconds % 3600 / 60 to "min", totalSeconds % 60 to "s")
        .filter { it.first > 0 }
        .joinToString(" ") { "${it.first} ${it.second}" }
