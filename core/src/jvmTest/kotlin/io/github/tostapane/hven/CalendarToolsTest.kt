// The calendar tools on the made-up calendar, from the model's call to its reply, and the search for free time.
package io.github.tostapane.hven

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CalendarToolsTest {
    private val tools = Tool.load(resource("tools.json"))
    private val rome = ZoneId.of("Europe/Rome")
    private val now = LocalDateTime.of(2026, 12, 2, 10, 0).atZone(rome) // a Wednesday
    private val calendar = CalendarTools(simulatedPhone { now }.calendar)

    // Says yes to every dialog.
    private fun run(call: String): String {
        val result = calendar.run(CallFormat.LFM.parse("<|tool_call_start|>[$call]<|tool_call_end|>", tools)!!, askFirst = false, Trace(), now)
        return ((if (result is ToolResult.NeedsConfirmation) result.execute() else result) as ToolResult.Finished).line
    }

    @Test
    fun findsASlotAndFillsIt() {
        val search = "find_free_time(duration='1h', date='tomorrow')"
        assertEquals("""Free for at least 60 min, between 09:00 and 18:00:
            |Thursday 2026-12-03 09:45 to 12:30
            |Thursday 2026-12-03 16:00 to 18:00""".trimMargin(), run(search))
        assertTrue(run("add_event(title='Dentist', date='2026-12-03', start='4:30pm')").startsWith("Added: id 1: Dentist"))
        assertEquals("Thursday 2026-12-03 09:45 to 12:30", run(search).lines().drop(1).single())
        assertTrue(run("find_free_time(duration='30m', date='next monday')").startsWith("No free time"))
        assertTrue("Busy all day Monday 2026-12-07: Conference" in run("find_free_time(duration='30m', date='next monday')"))
        assertTrue("2026-12-05 09:00 to 18:00" in run("find_free_time(duration='9h', date='this weekend')"))
    }

    @Test
    fun editsKeepTheLocationUnlessAsked() {
        assertTrue("at Trattoria da Enzo" in run("find_events(date='tomorrow', query='lunch')"))
        run("edit_events(ids=[1], shift='+30m')")
        assertTrue(run("find_events(date='tomorrow', query='lunch')").let { "13:00" in it && "Trattoria" in it })
        run("edit_events(ids=[2], location='')")
        assertEquals("Thursday 2026-12-03:\nid 3: Lunch with Anna, Thursday 2026-12-03 13:00, 60 min", run("find_events(date='tomorrow', query='lunch')"))
    }

    @Test
    fun repeatsLikeARealCalendar() {
        fun count(query: String, to: String) = run("find_events(date='today', until='$to', query='$query')").lines().count { "id " in it }
        assertEquals(8, count("standup", "2026-12-11"))
        run("add_event(title='Rent', date='2026-12-31', start='all day', repeat='monthly')")
        assertEquals(3, count("rent", "2027-04-15")) // December, January, March: no 31st in February
        run("delete_events(ids=[2], date='2026-12-03')")
        assertEquals(7, count("standup", "2026-12-11"))
        run("find_events(date='2026-12-11', query='gym')")
        val gym = run("find_events(date='2026-12-11', query='gym')").substringAfter("id ").substringBefore(":")
        run("edit_events(ids=[$gym], shift='+1d')")
        assertTrue("Saturday 2026-12-05" in run("find_events(date='2026-12-05', query='gym')"))
    }

    // The occurrence the user saw lands where the reply says, and the rest of the series follows it.
    @Test
    fun movesSeriesByMonths() {
        var id = 0
        // Adds a series, finds one occurrence, edits it, and lists when the series then happens.
        fun dates(start: String, repeat: String, seen: String, change: String): String {
            val title = "Series${++id}"
            val add = "add_event(title='$title', date='$start', start='9am', repeat='$repeat')"
            if ("in the past" in run(add)) {
                calendar.beginTurn()
                run(add)
            }
            val found = run("find_events(date='$seen', query='$title')").substringAfter("id ").substringBefore(":")
            val reply = run("edit_events(ids=[$found], $change)")
            if (!reply.startsWith("Updated")) return reply
            return Regex("id .*?day (\\S+)").findAll(run("find_events(date='2027-01-01', until='2027-04-30', query='$title')")).joinToString(" ") { it.groupValues[1] }
        }
        assertEquals("2027-02-15 2027-03-15 2027-04-15", dates("2027-01-15", "monthly", "2027-02-15", "shift='+1mo'"))
        assertEquals("2027-01-18 2027-02-18 2027-03-18 2027-04-18", dates("2027-01-15", "monthly", "2027-02-15", "date='2027-02-18'"))
        assertEquals("2027-03-10", dates("2026-02-10", "yearly", "2027-02-10", "shift='+1mo'"))
        assertEquals("2027-01-31 2027-03-31", dates("2027-01-31", "monthly", "2027-03-31", "start='8am'"))
        // Weekly series keep the weekday the user saw.
        assertTrue(dates("2027-01-06", "weekly", "2027-02-03", "shift='+1mo'").startsWith("2027-02-03 2027-02-10"))
        // April 30 would need a February 30.
        assertTrue("starts in is shorter" in dates("2027-01-31", "monthly", "2027-03-31", "shift='+1mo'"))
    }

    // Today at 10:00: what started before is past, what starts now isn't, and today's all-day events never are.
    @Test
    fun knowsWhatHasPassed() {
        fun refused(event: String) = "in the past" in run("add_event(title='x', $event)")
        for (event in listOf("date='today', start='all day'", "date='today', start='10:00'", "date='today', start='6pm'")) assertEquals(event, false, refused(event))
        for (event in listOf("date='yesterday', start='all day'", "date='2022-01-25', start='3pm'", "date='today', start='9:59'")) assertEquals(event, true, refused(event))
    }

    // The reply names the days it searched, also when they are empty.
    @Test
    fun searchesPeriods() {
        val week = run("find_events(date='next week')").lines()
        assertEquals("Monday 2026-12-07 to Sunday 2026-12-13:", week.first())
        assertTrue(week.any { "Conference, Monday 2026-12-07" in it } && week.any { "standup, Friday 2026-12-11" in it })
        assertEquals("No events, Sunday 2026-12-06.", run("find_events(date='sunday')"))
        assertTrue("not both" in run("find_events(date='next week', until='12-20')"))
        assertTrue("is before the first" in run("find_events(date='next monday', until='friday')"))
    }

    // The event is saved before the calendar stops answering: reporting a failure would invite a duplicate.
    @Test
    fun savedEvenIfReadingBackFails() {
        var saved = 0
        val phone = object : CalendarSource by simulatedPhone({ now }).calendar {
            override fun occurrences(first: LocalDate, last: LocalDate) = error("Calendar provider unavailable")
            override fun add(calendar: Long, event: CalendarEvent) = 50L.also { saved++ }
        }
        val call = CallFormat.LFM.parse("<|tool_call_start|>[add_event(title='Dentist', date='2026-12-03', start='all day')]<|tool_call_end|>", tools)!!
        assertEquals("Added: id 1: Dentist, Thursday 2026-12-03 all day", (CalendarTools(phone).run(call, askFirst = false, Trace(), now) as ToolResult.Success).line)
        assertEquals(1, saved)
    }

    // Refused changes are an error the model can react to. Any other failure may have saved some of them.
    @Test
    fun refusedAndUnknownChanges() {
        for ((answer, expected) in listOf<Pair<() -> Boolean, String>>({ false } to "Error", { error("The calendar app crashed") } to "Final")) {
            val phone = object : CalendarSource by simulatedPhone({ now }).calendar {
                override fun apply(changes: List<CalendarChange>) = answer()
            }
            val calendar = CalendarTools(phone)
            fun run(call: String) = calendar.run(CallFormat.LFM.parse("<|tool_call_start|>[$call]<|tool_call_end|>", tools)!!, askFirst = false, Trace(), now)
            assertTrue(run("find_events(date='tomorrow', query='lunch')") is ToolResult.Success)
            val result = (run("delete_events(ids=[1])") as ToolResult.NeedsConfirmation).execute()
            assertEquals(expected, result::class.simpleName)
        }
    }

    // As Android's calendar does: a batch that fails in the middle changes nothing.
    @Test
    fun simulatedBatchIsAllOrNothing() {
        val simulated = simulatedPhone { now }.calendar
        val day = now.toLocalDate()
        fun titles() = simulated.occurrences(day, day.plusDays(60)).map { "${it.event.title} ${it.event.date}" }
        val before = titles()
        val lunch = simulated.occurrences(day, day.plusDays(1)).first { it.event.title == "Lunch with Anna" }
        val delete = CalendarChange(lunch, null)
        assertEquals(false, simulated.apply(listOf(delete, delete)))
        assertEquals(before, titles())
        // January 31 can't move to a February 30, so this change throws after the first one worked.
        val rent = CalendarEvent("Rent", LocalDate.of(2027, 1, 31), null, 1440, repeats["monthly"], rome)
        simulated.add(1, rent)
        val march = LocalDate.of(2027, 3, 31).let { simulated.occurrences(it, it) }.single { it.event.title == "Rent" }
        val impossible = CalendarChange(march, march.event.copy(date = LocalDate.of(2027, 4, 30)))
        val saved = titles()
        assertTrue(runCatching { simulated.apply(listOf(delete, impossible)) }.isFailure)
        assertEquals(saved, titles())
        assertTrue(simulated.apply(listOf(delete)))
        assertEquals(saved.size - 1, titles().size)
    }

    private fun gaps(now: String, window: Window, minutes: Int, vararg events: Pair<String, Int>): List<String> {
        val found = events.map { (start, length) ->
            val at = LocalDateTime.parse(start)
            val event = CalendarEvent("x", at.toLocalDate(), at.toLocalTime(), length, zone = rome)
            Found(1, "", event, event.begin, true, event.begin, event.end)
        }
        val today = LocalDateTime.parse(now).atZone(rome)
        return freeGaps(found, today.toLocalDate(), today.toLocalDate(), window, minutes, today).map { "${it.start.toLocalTime()}-${it.end.toLocalTime()}" }
    }

    @Test
    fun freeGapEdges() {
        val day = Window(null, null)
        val overlapping = arrayOf("2026-12-02T10:00" to 120, "2026-12-02T10:30" to 30, "2026-12-02T13:00" to 300)
        assertEquals(listOf("09:00-10:00", "12:00-13:00"), gaps("2026-12-02T07:00", day, 60, *overlapping))
        assertEquals(emptyList<String>(), gaps("2026-12-02T07:00", day, 61, *overlapping))
        assertEquals(listOf("12:01-13:00"), gaps("2026-12-02T12:01", day, 59, *overlapping))
        assertEquals(listOf("12:02-13:00"), gaps("2026-12-02T12:01:30", day, 58, *overlapping))
        assertEquals(listOf("19:00-00:00"), gaps("2026-12-02T07:00", Window(LocalTime.of(19, 0), null), 300))
        assertEquals(listOf("00:00-09:00"), gaps("2026-12-02T00:00", Window(null, LocalTime.of(9, 0)), 60))
        assertTrue(runCatching { Window(LocalTime.of(22, 0), LocalTime.of(2, 0)) }.isFailure)
        // On 2027-03-28 the hour after 02:00 doesn't exist: 01:00 to 04:00 is only two hours.
        val night = Window(LocalTime.of(1, 0), LocalTime.of(4, 0))
        assertEquals(1, gaps("2027-03-28T00:00", night, 120).size)
        assertEquals(0, gaps("2027-03-28T00:00", night, 121).size)
    }
}
