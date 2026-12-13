// What the model writes and the dates, times and durations Kotlin makes of it.
package io.github.tostapane.hven

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TimeWordsTest {
    private val tools = Tool.load(resource("tools.json"))
    private val rome = ZoneId.of("Europe/Rome")

    private fun args(call: String) = CallFormat.LFM.parse("<|tool_call_start|>[$call]<|tool_call_end|>", tools)!!.args

    private fun date(text: String, today: String) = resolveDate(text, LocalDate.parse(today)).toString()

    private fun dates(text: String, today: String) = resolveDates(text, LocalDate.parse(today)).let { "${it.start} ${it.endInclusive}" }

    private fun error(block: () -> Any?) = runCatching(block).exceptionOrNull().let {
        assertTrue("$it", it is IllegalArgumentException)
        it!!.message!!
    }

    // 2026-12-11 is a Friday.
    @Test
    fun weekdays() {
        for ((today, friday, thisOne, next) in listOf(
            listOf("2026-12-11", "2026-12-11", "2026-12-11", "2026-12-18"),
            listOf("2026-12-12", "2026-12-18", "2026-12-11", "2026-12-18"), // Saturday: this Friday is over
            listOf("2026-12-13", "2026-12-18", "2026-12-11", "2026-12-18"), // Sunday still belongs to the same week
            listOf("2026-12-14", "2026-12-18", "2026-12-18", "2026-12-25"),
            listOf("2026-12-28", "2027-01-01", "2027-01-01", "2027-01-08"),
        )) assertEquals(listOf(friday, thisOne, next), listOf("friday", "This Friday", "next friday").map { date(it, today) })
    }

    @Test
    fun otherDates() {
        val today = "2026-12-12"
        for ((text, expected) in mapOf("today" to today, "tomorrow" to "2026-12-13", "yesterday" to "2026-12-11", "+2d" to "2026-12-14",
            "+3w" to "2027-01-02", "-2mo" to "2026-10-12", "12-25" to "2026-12-25", "12-12" to today, "12-11" to "2027-12-11",
            "02-29" to "2028-02-29", "2027-03-15" to "2027-03-15")) assertEquals(text, expected, date(text, today))
        assertEquals("2027-02-28", date("+1mo", "2027-01-31"))
        assertEquals("2028-02-29", date("02-29", "2028-02-29"))
        for (bad in listOf("2027-02-29", "02-30", "13-01", "+2h", "+2", "soon", "", "next week")) error { date(bad, today) }
        assertTrue("more than one day" in error { date("next week", today) })
    }

    @Test
    fun periods() {
        assertEquals("2026-12-28 2027-01-03", dates("this week", "2026-12-31"))
        assertEquals("2027-01-04 2027-01-10", dates("next week", "2027-01-03"))
        assertEquals("2026-12-12 2026-12-13", dates("this weekend", "2026-12-13"))
        assertEquals("2026-12-19 2026-12-20", dates("next weekend", "2026-12-12"))
        assertEquals("2027-01-01 2027-01-31", dates("next month", "2026-12-31"))
        assertEquals("2028-02-01 2028-02-29", dates("this month", "2028-02-10"))
        assertEquals("2026-12-13 2026-12-13", dates("tomorrow", "2026-12-12"))
    }

    @Test
    fun times() {
        for ((text, expected) in mapOf("12am" to "00:00", "12pm" to "12:00", "12:30 AM" to "00:30", "7pm" to "19:00", "7:30 p.m." to "19:30",
            "7:30" to "07:30", "19:30" to "19:30", "0:05" to "00:05")) assertEquals(text, expected, resolveTime(text).toString())
        for (bad in listOf("24:00", "13pm", "0am", "7:60", "noonish")) error { resolveTime(bad) }
        assertTrue("morning or in the evening" in error { resolveTime("7") })
    }

    @Test
    fun durationsAndShifts() {
        for ((text, seconds) in mapOf("1h30m" to 5400L, "90m" to 5400L, "1h 5s" to 3605L, "45s" to 45L)) assertEquals(text, seconds, resolveDuration(text).seconds)
        for (bad in listOf("0m", "45", "2d", "1mo", "1h1h", "half an hour", "-5m")) error { resolveDuration(bad) }
        fun shift(text: String) = resolveShift(text).let { listOf(it.months, it.days, it.minutes) }
        assertEquals(listOf(0L, 14L, 0L), shift("+2w"))
        assertEquals(listOf(0L, 0L, -30L), shift("-30m"))
        assertEquals(listOf(-2L, 0L, 0L), shift("-2mo"))
        assertEquals(listOf(0L, 1L, 150L), shift("+1d2h30m"))
        for (bad in listOf("2w", "+10s", "+", "")) error { resolveShift(bad) }
    }

    // "in" counts from the message and rings once, on the whole minute that isn't early. The clock app has to pick the same day.
    @Test
    fun alarmsAfterADelay() {
        fun alarm(call: String, now: String = "2026-12-02T10:00") =
            LocalDateTime.parse(now).atZone(rome).let { alarmText(resolveAlarm(args("set_alarm($call)"), it), it) }
        assertEquals("Alarm: 11:15", alarm("in='75m'"))
        assertEquals("Alarm: 11:15", alarm("in='1h15m'"))
        assertEquals("Alarm: 11:16", alarm("in='75m'", "2026-12-02T10:00:01"))
        assertEquals("Alarm: 10:02", alarm("in='90s'"))
        assertEquals("Alarm: 00:30 tomorrow", alarm("in='1h'", "2026-12-31T23:30"))
        assertEquals("Alarm: 09:59 tomorrow", alarm("in='23h59m'"))
        assertEquals("Alarm: 07:00 tomorrow", alarm("time='7am'"))
        assertEquals("Alarm: 07:00 every Monday, Friday", alarm("time='7am', days=['monday', 'friday']"))
        // The clocks skip an hour on 2027-03-28. On 2026-10-25 they show 02:30 twice: the clock app would take the first.
        assertEquals("Alarm: 03:30", alarm("in='1h'", "2027-03-28T01:30"))
        assertTrue("clock app" in error { alarm("in='2h'", "2026-10-25T01:30") })
        for (late in listOf("24h", "23h59m30s", "48h")) assertTrue(late, "less than 24 hours" in error { alarm("in='$late'", "2026-12-02T10:00:40") })
        assertTrue("not both" in error { alarm("in='75m', time='11:15'") })
        assertTrue("Leave out days" in error { alarm("in='75m', days='daily'") })
    }

    // The examples of the design, from the call to what is saved.
    @Test
    fun calls() {
        val now = LocalDateTime.of(2026, 12, 12, 14, 30).atZone(rome) // a Saturday
        fun reminder(call: String) = schedule(args(call), now, Saved(0, "x")).let { "${it.localTime(rome)} ${it.days.size}" }
        assertEquals("2026-12-12T14:42 0", reminder("add_reminder(text='Pizza', in='12m')"))
        assertEquals("2026-12-14T18:00 5", reminder("add_reminder(text='Gym', time='6pm', days='weekdays')"))
        assertEquals("2026-12-12T18:00 2", reminder("add_reminder(text='Run', time='6pm', days=['weekends'])"))
        for (bad in listOf("date='tomorrow'", "in='12m', time='6pm'", "date='today', time='2pm'", "in='5m', days='daily'"))
            error { reminder("add_reminder(text='x', $bad)") }

        fun event(call: String) = CalendarEvent.create(args(call), now)
        val dentist = event("add_event(title='Dentist', date='next friday', start='3pm', duration='45m')")
        assertEquals("Dentist, Friday 2026-12-18 15:00, 45 min", dentist.describe())
        assertEquals("Trip, Sunday 2026-12-13 all day", event("add_event(title='Trip', date='tomorrow', start='all day')").describe())
        assertTrue("ask the user for the time" in error { event("add_event(title='Dentist', date='tomorrow')") })
        for (bad in listOf("duration='90s', start='3pm'", "start='all day', duration='1h'")) error { event("add_event(title='x', date='today', $bad)") }
        // The hour after 02:00 doesn't exist on 2027-03-28.
        error { event("add_event(title='x', date='2027-03-28', start='2:30')").begin }

        fun edit(change: String) = dentist.edit(args("edit_events(ids=[1], $change)"), now.toLocalDate()).describe()
        assertEquals("Dentist, Friday 2027-01-01 15:00, 45 min", edit("shift='+2w'"))
        assertEquals("Dentist, Saturday 2026-12-19 09:00, 45 min", edit("start='9am', shift='+1d'"))
        for (bad in listOf("date='today', shift='+1d'", "start='9am', shift='+1h'")) error { edit(bad) }
    }
}
