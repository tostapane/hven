// When reminders ring: new ones, repeating ones after they rang, and what an edit keeps.
package io.github.tostapane.hven

import java.time.DayOfWeek.*
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

class RemindersTest {
    private val tools = Tool.load(resource("tools.json"))
    private val rome = ZoneId.of("Europe/Rome")
    private val now = LocalDateTime.of(2026, 12, 2, 10, 0).atZone(rome) // a Wednesday

    // The time and days after a call, or null if it is refused.
    private fun at(args: String, old: Saved? = null): String? {
        val tool = if (old == null) "add_reminder(text='Pizza', $args)" else "edit_reminder(reminder='#1', $args)"
        val call = CallFormat.LFM.parse("<|tool_call_start|>[$tool]<|tool_call_end|>", tools)!!
        return runCatching { schedule(call.args, now, old ?: Saved(0, "Pizza")) }.getOrNull()
            ?.let { "${it.localTime(rome)} ${it.days.joinToString { day -> day.name.take(3) }}".trim() }
    }

    @Test
    fun newReminders() {
        assertEquals("2026-12-02T10:12", at("when='in 12m'"))
        assertEquals("2026-12-03T09:00", at("when='2026-12-03 09:00'"))
        assertEquals("2026-12-04T09:00 WED, FRI", at("when='09:00', days=['friday', 'wednesday']"))
        assertEquals("2026-12-02T18:00 WED", at("when='18:00', days=['wednesday']"))
        assertEquals("2026-12-14T09:00 MON", at("when='2026-12-10 09:00', days=['monday']"))
        // Only a time: the next time the clock shows it.
        assertEquals("2026-12-02T18:00", at("when='18:00'"))
        assertEquals("2026-12-03T09:00", at("when='9am'"))
        for (bad in listOf("when='2026-12-02 09:00'", "when='2026-12-03'", "when='2026-12-03 all day'", "when='monday', days=['monday']", "when='in 12m', days=['monday']")) assertEquals(null, at(bad))
    }

    // Seconds show only when there are some.
    @Test
    fun secondsAreShown() {
        fun shown(args: String, now: java.time.ZonedDateTime) = schedule(
            CallFormat.LFM.parse("<|tool_call_start|>[add_reminder(text='Tea', $args)]<|tool_call_end|>", tools)!!.args, now, Saved(0, "Tea")).describe(rome)
        assertEquals("Tea, Wednesday 2026-12-02 10:01:30", shown("when='in 90s'", now))
        assertEquals("Tea, Wednesday 2026-12-02 10:12", shown("when='in 12m'", now))
        assertEquals("Tea, Wednesday 2026-12-02 10:12:17", shown("when='in 12m'", now.plusSeconds(17)))
        assertEquals("Tea, every Friday, next Friday 2026-12-04 09:00", shown("when='9am', days=['friday']", now.plusSeconds(17)))
    }

    // After ringing late or missing several, the next time is always ahead.
    @Test
    fun nextTimes() {
        val nine = LocalTime.of(9, 0)
        assertEquals("2026-12-09T09:00", nextTime(setOf(WEDNESDAY), nine, now).toString())
        assertEquals("2026-12-03T09:00", nextTime(entries.toSet(), nine, now).toString())
    }

    // On 2027-03-28 02:00 becomes 03:00, so 02:30 rings at 03:30, not when something refreshes the alarm at 03:05.
    // On 2027-10-31 03:00 becomes 02:00, so 02:30 comes twice and rings only the first time.
    @Test
    fun clockChanges() {
        val halfPastTwo = LocalTime.of(2, 30)
        val spring = LocalDate.of(2027, 3, 28)
        fun rings(time: String) = !spring.atTime(halfPastTwo).ringsAfter(spring.atTime(LocalTime.parse(time)).atZone(rome))
        assertEquals(listOf(false, false, true), listOf("01:59", "03:05", "03:30").map(::rings))
        assertEquals("2027-03-28T02:30", nextTime(entries.toSet(), halfPastTwo, spring.atTime(3, 5).atZone(rome)).toString())
        val secondPass = LocalDate.of(2027, 10, 31).atTime(2, 10).atZone(rome).withLaterOffsetAtOverlap()
        assertEquals("2027-11-01T02:30", nextTime(entries.toSet(), halfPastTwo, secondPass).toString())
    }

    // "In 90 minutes" takes 90 minutes, also when the clock goes back on the way or the phone changes time zone.
    @Test
    fun relativeTimesAreExact() {
        val start = LocalDate.of(2027, 10, 31).atTime(1, 40).atZone(rome)
        val call = CallFormat.LFM.parse("<|tool_call_start|>[add_reminder(text='Pizza', when='in 90m')]<|tool_call_end|>", tools)!!
        val pizza = schedule(call.args, start, Saved(0, "Pizza"))
        for (zone in listOf(rome, ZoneId.of("America/New_York")))
            assertEquals(90 * 60_000L, pizza.ringTime(zone) - start.toInstant().toEpochMilli())
        assertEquals("2027-10-31T02:10", pizza.localTime(rome).toString())
    }

    @Test
    fun editsKeepTheRest() {
        val once = Saved(1, "Gym", LocalDateTime.of(2026, 12, 11, 9, 0))
        val weekly = Saved(1, "Gym", LocalDateTime.of(2026, 12, 4, 9, 0), days = setOf(FRIDAY))
        val later = weekly.copy(at = LocalDateTime.of(2027, 1, 8, 9, 0))
        assertEquals("2026-12-11T09:00", at("text='Run'", once))
        assertEquals("2026-12-11T18:00", at("when='18:00'", once))
        assertEquals("2026-12-14T09:00 MON", at("days=['monday']", once))
        assertEquals("2026-12-04T18:00 FRI", at("when='18:00'", weekly))
        assertEquals("2026-12-03T09:00 THU", at("days=['thursday']", weekly))
        assertEquals("2026-12-18T09:00 FRI", at("when='2026-12-12'", weekly))
        assertEquals("2026-12-04T09:00", at("days=[]", weekly))
        assertEquals("2026-12-02T10:30", at("days=[], when='in 30m'", weekly))
        assertEquals(null, at("when='in 30m'", weekly))
        assertEquals("2027-01-08T18:00 FRI", at("when='18:00'", later))
    }
}
