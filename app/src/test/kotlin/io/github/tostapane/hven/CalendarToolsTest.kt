// The calendar tools on the made-up calendar, from the model's call to its reply, and the search for free time.
package io.github.tostapane.hven

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class CalendarToolsTest {
    private val tools = Tool.load(java.io.File("src/main/assets/tools.json").readText())
    private val rome = ZoneId.of("Europe/Rome")
    private lateinit var calendar: CalendarTools

    // Any use of the phone's calendar fails the test.
    private object NoPhone : CalendarSource {
        override fun occurrences(first: LocalDate, last: LocalDate) = throw AssertionError()
        override fun calendars() = throw AssertionError()
        override fun add(calendar: Long, event: CalendarEvent) = throw AssertionError()
        override fun apply(changes: List<CalendarChange>) = throw AssertionError()
    }

    @Before
    fun start() {
        ModelConfig.clock = LocalDateTime.of(2026, 12, 2, 10, 0) // a Wednesday
        calendar = CalendarTools(NoPhone)
    }

    @After
    fun end() { ModelConfig.clock = null }

    private fun run(call: String) =
        (calendar.run(CallFormat.LFM.parse("<|tool_call_start|>[$call]<|tool_call_end|>", tools)!!, true, null) as ToolResult.Finished).line

    @Test
    fun findsASlotAndFillsIt() {
        val search = "find_free_time(duration_minutes=60, from_date='2026-12-03')"
        assertEquals("""Free for at least 60 min, between 09:00 and 18:00:
            |Thursday 2026-12-03 09:45 to 12:30
            |Thursday 2026-12-03 16:00 to 18:00""".trimMargin(), run(search))
        assertTrue(run("add_event(title='Dentist', date='2026-12-03', start='16:30', duration_minutes=60)").startsWith("Added: id 1: Dentist"))
        assertEquals("Thursday 2026-12-03 09:45 to 12:30", run(search).lines().drop(1).single())
        assertTrue(run("find_free_time(duration_minutes=30, from_date='2026-12-07')").startsWith("No free time"))
        assertTrue("Busy all day Monday 2026-12-07: Conference" in run("find_free_time(duration_minutes=30, from_date='2026-12-07')"))
        assertTrue("2026-12-05 09:00 to 18:00" in run("find_free_time(duration_minutes=540, from_date='2026-12-05')"))
    }

    @Test
    fun editsKeepTheLocationUnlessAsked() {
        assertTrue("at Trattoria da Enzo" in run("find_events(from_date='2026-12-03', query='lunch')"))
        run("edit_events(ids=[1], shift_minutes=30)")
        assertTrue(run("find_events(from_date='2026-12-03', query='lunch')").let { "13:00" in it && "Trattoria" in it })
        run("edit_events(ids=[2], location='')")
        assertEquals("id 3: Lunch with Anna, Thursday 2026-12-03 13:00, 60 min", run("find_events(from_date='2026-12-03', query='lunch')"))
    }

    @Test
    fun repeatsLikeARealCalendar() {
        fun count(query: String, to: String) = run("find_events(from_date='2026-12-02', to_date='$to', query='$query')").lines().count { "id " in it }
        assertEquals(8, count("standup", "2026-12-11"))
        run("add_event(title='Rent', date='2026-12-31', repeat='monthly')")
        assertEquals(3, count("rent", "2027-04-15")) // December, January, March: no 31st in February
        run("delete_events(ids=[2], date='2026-12-03')")
        assertEquals(7, count("standup", "2026-12-11"))
        run("find_events(from_date='2026-12-11', query='gym')")
        val gym = run("find_events(from_date='2026-12-11', query='gym')").substringAfter("id ").substringBefore(":")
        run("edit_events(ids=[$gym], shift_days=1)")
        assertTrue("Saturday 2026-12-05" in run("find_events(from_date='2026-12-05', query='gym')"))
    }

    // The event is saved before the calendar stops answering: reporting a failure would invite a duplicate.
    @Test
    fun savedEvenIfReadingBackFails() {
        var saved = 0
        val phone = object : CalendarSource by TestCalendar(LocalDate.of(2026, 12, 2)) {
            override fun occurrences(first: LocalDate, last: LocalDate) = error("Calendar provider unavailable")
            override fun add(calendar: Long, event: CalendarEvent) = 50L.also { saved++ }
        }
        val call = CallFormat.LFM.parse("<|tool_call_start|>[add_event(title='Dentist', date='2026-12-03')]<|tool_call_end|>", tools)!!
        assertEquals("Added: id 1: Dentist, Thursday 2026-12-03 all day", (CalendarTools(phone).run(call, false, null) as ToolResult.Success).line)
        assertEquals(1, saved)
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
