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
            |Thursday 2026-12-03 16:00 to 18:00
            |Today is Wednesday 2026-12-02.""".trimMargin(), run(search))
        assertTrue(run("add_event(title='Dentist', when='2026-12-03 4:30pm')").startsWith("Added: #1: Dentist"))
        assertEquals("Thursday 2026-12-03 09:45 to 12:30", run(search).lines()[1])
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
        assertEquals("Thursday 2026-12-03:\n#3: Lunch with Anna, Thursday 2026-12-03 13:00, 60 min\nToday is Wednesday 2026-12-02.", run("find_events(date='tomorrow', query='lunch')"))
    }

    @Test
    fun repeatsLikeARealCalendar() {
        fun count(query: String, to: String) = run("find_events(date='today', until='$to', query='$query')").lines().count { '#' in it }
        assertEquals(8, count("standup", "2026-12-11"))
        run("add_event(title='Rent', when='2026-12-31 all day', repeat='monthly')")
        assertEquals(3, count("rent", "2027-04-15")) // December, January, March: no 31st in February
        run("delete_events(ids=[2], date='2026-12-03')")
        assertEquals(7, count("standup", "2026-12-11"))
        run("find_events(date='2026-12-11', query='gym')")
        val gym = run("find_events(date='2026-12-11', query='gym')").substringAfter('#').substringBefore(":")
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
            val add = "add_event(title='$title', when='$start 9am', repeat='$repeat')"
            if ("in the past" in run(add)) {
                calendar.beginTurn()
                run(add)
            }
            val found = run("find_events(date='$seen', query='$title')").substringAfter('#').substringBefore(":")
            val reply = run("edit_events(ids=[$found], $change)")
            if (!reply.startsWith("Updated")) return reply
            return Regex("#.*?day (\\S+)").findAll(run("find_events(date='2027-01-01', until='2027-04-30', query='$title')")).joinToString(" ") { it.groupValues[1] }
        }
        assertEquals("2027-02-15 2027-03-15 2027-04-15", dates("2027-01-15", "monthly", "2027-02-15", "shift='+1mo'"))
        assertEquals("2027-01-18 2027-02-18 2027-03-18 2027-04-18", dates("2027-01-15", "monthly", "2027-02-15", "when='2027-02-18'"))
        assertEquals("2027-03-10", dates("2026-02-10", "yearly", "2027-02-10", "shift='+1mo'"))
        assertEquals("2027-01-31 2027-03-31", dates("2027-01-31", "monthly", "2027-03-31", "when='8am'"))
        // Weekly series keep the weekday the user saw.
        assertTrue(dates("2027-01-06", "weekly", "2027-02-03", "shift='+1mo'").startsWith("2027-02-03 2027-02-10"))
        // April 30 would need a February 30.
        assertTrue("starts in is shorter" in dates("2027-01-31", "monthly", "2027-03-31", "shift='+1mo'"))
    }

    // Today at 10:00: what started before is past, what starts now isn't, and today's all-day events never are.
    @Test
    fun knowsWhatHasPassed() {
        fun refused(event: String) = "in the past" in run("add_event(title='x', $event)")
        for (event in listOf("when='today all day'", "when='today 10:00'", "when='today 6pm'")) assertEquals(event, false, refused(event))
        for (event in listOf("when='yesterday all day'", "when='2022-01-25 3pm'", "when='today 9:59'")) assertEquals(event, true, refused(event))
    }

    // The reply names the days it searched, also when they are empty.
    @Test
    fun searchesPeriods() {
        val week = run("find_events(date='next week')").lines()
        assertEquals("Monday 2026-12-07 to Sunday 2026-12-13:", week.first())
        assertTrue(week.any { "Conference, Monday 2026-12-07" in it } && week.any { "standup, Friday 2026-12-11" in it })
        assertEquals("No events, Sunday 2026-12-06.\nToday is Wednesday 2026-12-02.", run("find_events(date='sunday')"))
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
        val call = CallFormat.LFM.parse("<|tool_call_start|>[add_event(title='Dentist', when='2026-12-03 all day')]<|tool_call_end|>", tools)!!
        assertEquals("Added: #1: Dentist, Thursday 2026-12-03 all day", (CalendarTools(phone).run(call, askFirst = false, Trace(), now) as ToolResult.Success).line)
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

    // Without a date, or on the wrong one, a search says where the event is. Half of the words are enough to suggest it.
    @Test
    fun findsWithoutTheDate() {
        assertTrue(run("find_events(query='lunch')").startsWith("Wednesday 2026-12-02 to Thursday 2027-12-02:\n#1: Lunch with Anna, Thursday 2026-12-03 12:30"))
        assertTrue(run("find_events(query='lunch', date='sunday')").startsWith("Not on Sunday 2026-12-06, but:\n#1: Lunch with Anna"))
        assertTrue("Lunch with Anna" in run("find_events(query='lunch Annabel')"))
        assertTrue(run("find_events(query='skydiving')").startsWith("No events"))
    }

    // A change needs every word of one event. On a wrong day nothing changes: the model hears where the event is.
    @Test
    fun changesByName() {
        assertTrue(run("edit_events(event='lunch', when='1pm')").startsWith("Updated: Lunch with Anna, Thursday 2026-12-03 13:00"))
        val elsewhere = run("edit_events(event='lunch', on='sunday', when='2pm')")
        assertTrue(elsewhere, "on Sunday 2026-12-06. Nothing was changed." in elsewhere && "It is here:\n#1: Lunch with Anna" in elsewhere)
        val half = run("edit_events(event='lunch with Marco', when='2pm')")
        assertTrue(half, half.startsWith("No event called 'lunch with Marco'") && "It is here" !in half)
        // An id with the name and the day it was shown with. Not with those of another event.
        assertTrue(run("edit_events(ids=[1], event='Lunch with Anna', on='tomorrow', when='2pm')").startsWith("Updated"))
        val id = run("find_events(query='lunch')").substringAfter('#').substringBefore(':')
        for (other in listOf("event='Dentist'", "on='sunday'")) assertTrue(run("edit_events(ids=[$id], $other, when='3pm')").startsWith("Give ids"))
    }

    // Part of a word finds events but changes none. Scripts without spaces have no whole words.
    @Test
    fun changesNeedWholeWords() {
        assertTrue("#1: Lunch with Anna" in run("find_events(query='unch')"))
        for (part in listOf("unch", "lunc", "lunch ann"))
            assertTrue(part, run("edit_events(event='$part', when='1pm')").startsWith("No event called '$part'"))
        assertTrue(run("edit_events(ids=[1], event='unch', when='1pm')").startsWith("Give ids"))
        run("add_event(title='歯医者の予約', when='tomorrow 5pm')")
        run("add_event(title='Déjeuner (Zoé)', when='tomorrow 6pm')")
        assertTrue(run("edit_events(event='予約', when='5:30pm')").startsWith("Updated: 歯医者の予約"))
        assertTrue(run("edit_events(event='dejeuner zoe', when='6:30pm')").startsWith("Updated: Déjeuner (Zoé)"))
        assertTrue(run("edit_events(ids=[1], event='LUNCH anna', when='1pm')").startsWith("Updated: Lunch with Anna"))
    }

    // Only Latin, Greek and Cyrillic accents can be left out. In other scripts a mark makes another word, and it can't be cut from its letter.
    @Test
    fun changesKeepMarks() {
        for ((title, other) in listOf("काम" to "कम", "かぎ" to "かき", "काम" to "का", "ที่" to "ที", "ශ්\u200dරී" to "ශ්", "\uD801\uDC2CZoe" to "zoe", "Съёмка" to "ёмк")) {
            assertTrue(run("add_event(title='$title', when='tomorrow 5pm')").startsWith("Added"))
            val id = run("find_events(query='$title')").substringAfter('#').substringBefore(':')
            assertTrue("$title $other", run("edit_events(event='$other', on='tomorrow', when='6pm')").startsWith("No event called"))
            assertTrue("$title $other", run("edit_events(ids=[$id], event='$other', when='6pm')").startsWith("Give ids"))
            assertTrue(title, run("edit_events(ids=[$id], event='$title', when='6pm')").startsWith("Updated: $title"))
        }
        for ((title, plain) in listOf("Съёмка" to "съемка", "Καφές" to "καφες", "東京ミーティング" to "ミーティング")) {
            run("add_event(title='$title (x)', when='friday 5pm')")
            assertTrue(title, run("edit_events(event='$plain', on='friday', when='6pm')").startsWith("Updated: $title"))
        }
    }
}
