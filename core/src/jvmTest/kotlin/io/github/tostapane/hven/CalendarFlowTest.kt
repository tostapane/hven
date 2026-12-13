// A whole calendar conversation, as on the phone: the agent loop, the decisions about dialogs, the calendar tools and the
// simulated phone. Only the model is scripted. Checks the calls, what the user was asked, the calendar and why it ended.
package io.github.tostapane.hven

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CalendarFlowTest {
    private val catalog = Tool.load(resource("tools.json"))
    private val now = LocalDateTime.of(2026, 12, 2, 10, 0).atZone(ZoneId.of("Europe/Rome")) // a Wednesday
    private val phone = simulatedPhone { now }
    private val agent = Agent(Lfm25(thinking = true), catalog, Limits())
    private val asked = mutableListOf<String>()
    private val traces = mutableListOf<Trace>()
    private var yes = true

    private val tools = Tools(phone, temporary = false, canPick = false) { request ->
        asked += (request as? ToolResult.NeedsApproval)?.summary ?: (request as ToolResult.NeedsConfirmation).summary
        yes
    }

    private fun call(text: String) = "<|tool_call_start|>[$text]<|tool_call_end|>"

    private fun send(message: String, model: Model, sharedText: SharedText? = null): Report {
        tools.beginTurn(message, sharedText != null, now)
        return runNow {
            agent.run(model, sharedText?.attachedTo(message) ?: message, now, { false }, {}) { tools.run(it, Trace().also(traces::add)) }
        }
    }

    private fun titles(day: String) = LocalDate.parse(day).let { phone.calendar.occurrences(it, it) }.map { it.event.title }

    // An invitation shared from another app: look at the day, ask before saving, and find the new event afterwards.
    @Test
    fun searchApproveWriteAndSearchAgain() {
        val model = Script(call("find_events(date='this friday')"), call("add_event(title='Dinner', date='this friday', start='8pm', duration='2h')"),
            call("find_events(date='this friday')"), "Dinner is in your calendar.")
        val report = send("Add this", model, sharedText(null, "Dinner on Friday at 8"))
        assertEquals("answered", report.stop)
        assertEquals(listOf("Add event\n\nDinner, Friday 2026-12-04 20:00, 120 min"), asked)
        val lines = report.attempts.map { it.result.line }
        assertTrue("Gym" in lines[0] && "Dinner" !in lines[0])
        assertEquals("Added: id 3: Dinner, Friday 2026-12-04 20:00, 120 min", lines[1])
        assertTrue("id 2: Gym" in lines[2] && "id 3: Dinner" in lines[2])
        assertEquals(listOf("Team standup", "Gym", "Dinner"), titles("2026-12-04"))
        assertEquals("Friday 2026-12-04", traces[0].resolved)
        // 20:00 in Rome, whatever the time zone of this computer.
        assertEquals("""{"title":"Dinner","begin_ms":1796410800000,"end_ms":1796418000000,"all_day":false}""", traces[1].event.toString())
        assertEquals(listOf("executed", "executed", "executed"), traces.map { it.dispatch })
    }

    @Test
    fun aNoChangesNothing() {
        yes = false
        val model = Script(call("find_events(date='this friday', query='gym')"), call("delete_events(ids=[1])"))
        val report = send("Delete my gym session on Friday", model)
        assertEquals("refused", report.stop)
        assertEquals("refused", traces.last().dispatch)
        assertEquals(listOf("Team standup", "Gym"), titles("2026-12-04"))
    }
}
