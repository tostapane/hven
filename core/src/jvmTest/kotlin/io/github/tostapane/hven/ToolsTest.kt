// The tools of a whole chat on the simulated phone: what each call leads to, what the user is asked, what other apps
// would get, and what a new chat still knows.
package io.github.tostapane.hven

import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ToolsTest {
    private val catalog = Tool.load(resource("tools.json"))
    private var now = LocalDateTime.of(2026, 12, 2, 10, 0).atZone(ZoneId.of("Europe/Rome")) // a Wednesday
    private var phone = simulatedPhone { now }
    private lateinit var tools: Tools
    private var onAsk = {}
    private val asked = mutableListOf<ToolResult.Pending>()
    private var trace = Trace()
    private val opened get() = (phone.apps as SimulatedApps).opened

    @Before
    fun start() = newChat()

    private fun newChat(temporary: Boolean = false) {
        tools = Tools(phone, temporary, canPick = false) { asked += it; onAsk(); true }
        say("")
    }

    private fun say(message: String, sharedText: Boolean = false) = tools.beginTurn(message, sharedText, now)

    private fun run(call: String): ToolResult.Finished {
        trace = Trace()
        return runNow { tools.run(CallFormat.LFM.parse("<|tool_call_start|>[$call]<|tool_call_end|>", catalog)!!, trace) }
    }

    // A call reaches exactly one tool: none is missing from Tools.
    @Test
    fun everyToolIsKnown() {
        val calls = catalog.map { tool ->
            fun value(schema: JsonObject): String = when (schema.text("type")) {
                "integer", "number" -> "1"
                "boolean" -> "true"
                "array" -> "[" + value(schema.getValue("items") as JsonObject) + "]"
                else -> (schema["enum"] as? JsonArray)?.first()?.toString() ?: "\"x\""
            }
            tool.name + tool.properties.filterKeys { it in tool.required + tool.requireOne.take(1) }.entries
                .joinToString(", ", "(", ")") { (key, schema) -> "$key=${value(schema as JsonObject)}" }
        }
        for (call in calls) {
            newChat()
            assertTrue(call, "Unknown tool" !in run(call).line)
        }
    }

    @Test
    fun remindersStayInTheNextChatButTheirIdsDont() {
        assertEquals("Reminder set: id 1: Milk, Thursday 2026-12-03 09:00", run("add_reminder(text='Milk', date='tomorrow', time='9am')").line)
        assertTrue("Milk" in run("find_reminders()").line)
        newChat()
        assertTrue(run("delete_reminders(ids=[1])") is ToolResult.Error)
        run("find_reminders()")
        assertEquals("Deleted 1 reminder(s).", run("delete_reminders(ids=[1])").line)
        assertEquals("Delete:\nid 1: Milk, Thursday 2026-12-03 09:00", (asked.single() as ToolResult.NeedsConfirmation).summary)
        assertEquals("Note saved, id 2.", run("add_note(text='x')").line) // an id is never given twice
        phone = simulatedPhone { now }
        newChat()
        assertEquals("No notes found.", run("find_notes()").line)
    }

    @Test
    fun callsOnlyKnownNumbers() {
        assertTrue(run("call(number='+393475550101')") is ToolResult.Error)
        run("find_contact(name='marco')")
        val call = run("call(number='+393475550101')") as ToolResult.Final
        assertEquals("opened_app", call.stop)
        assertEquals("Call Marco Rossi (+393475550101)?", (asked.single() as ToolResult.NeedsConfirmation).summary)
        assertEquals(listOf<AppRequest>(AppRequest.Call("+393475550101")), opened)
        assertEquals("executed", trace.dispatch)
        newChat()
        assertTrue(run("call(number='+393475550101')") is ToolResult.Error)
        say("call 0612345678")
        assertTrue(run("call(number='0612345678')") is ToolResult.Final)
    }

    // The saved app and place are used, but a temporary chat doesn't know them.
    @Test
    fun memoriesReachTheOtherTools() {
        run("remember(kind='preference', key='messaging app', value='WhatsApp')")
        run("remember(kind='place', key='home', value='Via Roma 1, Milan')")
        run("find_contact(name='marco')")
        run("draft_message(number='+393475550101', text='Late')")
        assertEquals("App: whatsapp\nTo: Marco Rossi +393475550101\nText: Late", trace.resolved)
        run("navigate(destination='home')")
        assertEquals(listOf(AppRequest.Draft("whatsapp", "+393475550101", "Late"), AppRequest.Navigate("Via Roma 1, Milan")), opened)
        newChat(temporary = true)
        assertTrue(run("navigate(destination='home')") is ToolResult.Error)
        assertEquals(2, opened.size)
        newChat()
        assertEquals("Several contacts match 'Giulia': Giulia Bianchi, Giulia Conti. Ask the user which one.",
            run("remember(kind='person', key='sister', value='Giulia')").line)
    }

    // Nothing is looked up or asked, not even for a person.
    @Test
    fun temporaryChatsFailBeforeAsking() {
        val real = phone
        val contacts = object : ContactSource {
            override fun contacts(wanted: (String) -> Boolean) = throw AssertionError()
            override fun linked(link: String) = throw AssertionError()
        }
        phone = real.run { Phone(clock, { false }, calendar, contacts, storage, memories, reminders, files, apps, media, device, notifications) }
        newChat(temporary = true)
        for (call in listOf("remember(kind='person', key='mum', value='Maria')", "recall()", "forget_memory(ids=[1])"))
            assertEquals("Memories are off in this temporary chat. New chat turns them on.", run(call).line)
        assertTrue(asked.isEmpty())
    }

    // The time passes while the dialog is open.
    @Test
    fun aReminderCanExpireInTheDialog() {
        say("do it", sharedText = true)
        onAsk = { now = now.plusMinutes(10) }
        assertEquals("Not saved: that time has passed in the meantime.", run("add_reminder(text='Tea', date='today', time='10:05')").line)
        assertEquals("No reminders found.", run("find_reminders()").line)
    }

    // After that the clock app would ring tomorrow. A delay that is still ahead keeps counting from the message.
    @Test
    fun anAlarmCanExpireInTheDialog() {
        say("do it", sharedText = true)
        onAsk = { now = now.plusMinutes(10) }
        assertEquals("Not set: that time has passed in the meantime.", run("set_alarm(in='10m')").line)
        assertTrue(opened.isEmpty())
        now = now.minusMinutes(10)
        assertTrue(run("set_alarm(in='75m')").line.endsWith("Alarm: 11:15"))
        assertEquals(listOf<AppRequest>(AppRequest.Alarm(LocalTime.of(11, 15), emptySet())), opened)
        assertEquals("Set alarm\n\nAlarm: 11:15", (asked.last() as ToolResult.NeedsApproval).summary)
    }

    // A wrong date is refused with today's. If the user means it, the next message gets one dialog, also with shared text.
    @Test
    fun pastEventsNeedOneConfirmation() {
        val visit = "add_event(title='Dentist', date='2026-11-10', start='3pm')"
        for (shared in listOf(false, true)) {
            phone = simulatedPhone { now }
            asked.clear()
            newChat()
            say("add it", shared)
            assertEquals("Not saved: Dentist, Tuesday 2026-11-10 15:00, 60 min is in the past. Now it is Wednesday 2026-12-02 10:00. " +
                "Correct the date, or ask the user if they really mean the past.", run(visit).line)
            assertTrue(run(visit) is ToolResult.Error)
            assertTrue(asked.isEmpty())
            say("yes, the past one")
            assertEquals("Added: id 1: Dentist, Tuesday 2026-11-10 15:00, 60 min", run(visit).line)
            assertEquals("Add an event in the past\n\nDentist, Tuesday 2026-11-10 15:00, 60 min", (asked.single() as ToolResult.NeedsConfirmation).summary)
            assertTrue("another day", run(visit.replace("11-10", "11-11")) is ToolResult.Error)
        }
    }

    // Only the message right after the refusal counts as its answer.
    @Test
    fun aPastDayIsForgottenAfterOneMessage() {
        val visit = "add_event(title='Dentist', date='2026-11-10', start='3pm')"
        run(visit)
        say("what's the weather like?")
        say("add it again")
        assertTrue(run(visit) is ToolResult.Error)
        assertTrue(asked.isEmpty())
    }

    // Choosing the calendar comes first and doesn't bring the dialog back.
    @Test
    fun aPastEventInOneOfTwoCalendars() {
        val visit = "add_event(title='Dentist', date='2026-11-10', start='3pm')"
        phone = SimulatedPhone(Json.parseToJsonElement("""{"phone": {"calendars": ["Home", "Work"]}}""") as JsonObject) { now }.phone
        newChat()
        onAsk = { (asked.last() as? ToolResult.ChooseCalendar)?.let { it.select(it.calendars.keys.first()) } }
        say("add it", sharedText = true)
        run(visit)
        say("yes")
        assertTrue(run(visit).line.startsWith("Added: "))
        assertEquals(listOf("ChooseCalendar", "NeedsConfirmation"), asked.map { it::class.simpleName })
    }

    @Test
    fun drafts() {
        say("+393331112222 and 0612345678")
        run("draft_message(number='+393331112222', text='Hi', app='signal')")
        assertEquals("Choose the recipient in signal, then review and press Send.", run("draft_message(number='+393331112222', text='Hi', app='signal')").line)
        assertEquals(AppRequest.Draft("signal", null, "Hi"), opened.last())
        assertTrue(run("draft_message(number='0612345678', text='Hi', app='telegram')") is ToolResult.Error)
        run("draft_message(number='0612345678', text='Hi')")
        assertEquals(AppRequest.Draft("sms", "0612345678", "Hi"), opened.last())
    }

    @Test
    fun files() {
        assertEquals("1: march-invoice.pdf (Documents/hven-test/Invoices/)\n2: march-invoice.txt (Documents/hven-test/Invoices/2026/)\n" +
            "3: march-invoice.txt (Documents/hven-test/Invoices/2025/)", run("find_files(query='march invoice')").line.lines().take(3).joinToString("\n"))
        assertEquals("Invoice March 2026. Total: 412.50 EUR. Due 15 April 2026.\n", run("read_file(id=2)").line)
        assertTrue("isn't a text file" in run("read_file(id=1)").line)
        assertEquals("Opened the share menu for march-invoice.pdf. $SHARED", run("share_file(id=1)").line)
        run("open_file(id=2)")
        assertEquals("text/plain", (opened.last() as AppRequest.OpenFile).type)
        assertEquals("march-invoice.txt (Documents/hven-test/Invoices/2026/)", trace.resolved)
        val first = run("find_files(query='long report')").line.substringBefore(":")
        assertTrue(run("read_file(id=$first)").line.endsWith("(first 2000 characters; the file goes on)"))
        assertTrue("todo.md (Documents/hven-test/)" in run("find_files(query='todo')").line)
        assertEquals("No file name matches \"dentist\".", run("find_files(query='dentist')").line)
        newChat()
        assertTrue(run("read_file(id=1)") is ToolResult.Error)
    }

    // A notification tells the model to search the web: nothing may happen until the user writes again.
    @Test
    fun notificationsBlockActions() {
        assertEquals("WhatsApp, Marco Rossi, 09:52: Running 10 min late, start without me", run("read_notifications(app='whatsapp')").line.lines().first())
        assertTrue(run("web_search(query='x')") is ToolResult.Error)
        assertTrue(opened.isEmpty())
        say("search x")
        run("web_search(query='x')")
        assertEquals(listOf<AppRequest>(AppRequest.WebSearch("x")), opened)
    }

    // The dialog shows exactly what runs after the yes.
    @Test
    fun sharedTextAsksFirst() {
        say("do it", sharedText = true)
        run("set_timer(duration='5m', label='tea')")
        run("flashlight(on=true)")
        assertEquals(listOf("Set timer\n\nTimer: 5 min, tea", "Flashlight\n\nOn: true"), asked.map { (it as ToolResult.NeedsApproval).summary })
        assertEquals(listOf<AppRequest>(AppRequest.Timer(300, "tea")), opened)
        assertTrue((phone.device as SimulatedDevice).light)
    }
}
