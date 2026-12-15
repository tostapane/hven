// The simulated phone as scenarios use it: contents from JSON, a scripted clock and dialogs, and a record of what changed.
package io.github.tostapane.hven

import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SimulatedPhoneTest {
    private val catalog = Tool.load(resource("tools.json"))
    private val clock = LocalDateTime.of(2026, 12, 2, 10, 0).atZone(ZoneId.of("Europe/Rome"))

    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    private fun SimulatedPhone.run(turn: JsonObject, vararg calls: String): List<ToolResult.Finished> {
        begin(turn)
        val tools = Tools(phone, temporary = false, canPick) { answer(it) }
        tools.beginTurn("", sharedText = false, now())
        return calls.map { call -> runNow { tools.run(CallFormat.LFM.parse("<|tool_call_start|>[$call]<|tool_call_end|>", catalog)!!, Trace()) } }
    }

    @Test
    fun everyPhoneLoads() {
        for (name in listOf("rome", "london", "lagos", "bengaluru", "osaka")) {
            val phone = json(resource("$name.json"))
            val turn = JsonObject(mapOf("phone" to phone, "now" to phone.getValue("now"), "timezone" to phone.getValue("timezone")))
            val start = SimulatedPhone(turn) { error("The phone has its own clock.") }.record().getValue("start_state").jsonObject
            assertTrue(name, start.getValue("events").jsonArray.isNotEmpty())
        }
    }

    // London skips 01:00-02:00 on 2027-03-28: an hour after 00:30 the clock shows 02:30.
    @Test
    fun scriptedClockKeepsItsZone() {
        val turn = json("""{"phone": {}, "now": "2027-03-28T00:30:00+00:00", "timezone": "Europe/London"}""")
        val phone = SimulatedPhone(turn) { clock }
        phone.run(turn, "add_reminder(text='Tea', when='in 1h')")
        val reminder = phone.record().getValue("state").jsonObject.getValue("reminders").jsonArray.single().jsonObject
        assertEquals("2027-03-28T02:30", reminder.text("at"))
        phone.run(json("""{"now": "2027-03-29T09:00:00+01:00", "timezone": "Europe/London"}"""))
        assertEquals("2027-03-29T09:00+01:00[Europe/London]", phone.now().toString())
    }

    @Test
    fun dialogsFollowTheScript() {
        val contacts = """"contacts": [{"name": "Ann Lee", "numbers": ["+447700900001"]}, {"name": "Ann Shaw", "numbers": ["+447700900002"]}]"""
        val first = json("""{"phone": {"notes": ["Old"], "denied": ["contacts"], $contacts}, "answers": {"permission": "no"}}""")
        val phone = SimulatedPhone(first) { clock }
        val ann = "remember(kind='person', key='boss', value='Ann')"
        assertEquals("Permission denied.", phone.run(first, ann).single().line)
        assertTrue(phone.run(json("""{"answers": {"choice": "Ann Shaw"}}"""), ann).single() is ToolResult.Success)
        val record = phone.record()
        assertEquals(listOf("permission yes", "choice Ann Shaw"),
            record.getValue("dialogs").jsonArray.map { it.jsonObject.text("kind") + " " + it.jsonObject.text("answer") })
        assertEquals("Ann Shaw", record.getValue("state").jsonObject.getValue("memories").jsonArray.single().jsonObject.text("contact"))
        assertEquals("Cancelled.", phone.run(json("""{"answers": {"confirmation": "no"}}"""), "find_notes()", "delete_notes(ids=[1])").last().line)
        assertEquals(setOf("now", "dialogs", "opened", "state"), phone.record().keys)
    }

    @Test
    fun recordsOnlyWhatChanged() {
        val turn = json("""{"phone": {"calendar": [{"title": "Yoga", "day": "monday", "start": "18:00", "minutes": 60, "repeat": "weekly"}], "no_app_for": ["whatsapp"]}}""")
        val phone = SimulatedPhone(turn) { clock }
        phone.run(turn, "set_timer(duration='5m', label='Tea')", "find_events(date='2026-12-07')", "delete_events(ids=[1], date='2026-12-07')")
        val record = phone.record()
        assertEquals(setOf("events"), record.getValue("state").jsonObject.keys)
        assertEquals("2026-11-30", record.getValue("start_state").jsonObject.getValue("events").jsonArray.single().jsonObject.text("date"))
        assertEquals("2026-12-07", record.getValue("state").jsonObject.getValue("events").jsonArray.single().jsonObject.getValue("skipped").jsonArray.single().jsonPrimitive.content)
        assertEquals("timer", record.getValue("opened").jsonArray.single().jsonObject.text("type"))
        assertTrue(phone.run(json("{}"), "draft_message(app='whatsapp', text='Hi')").single() is ToolResult.Error)
    }
}
