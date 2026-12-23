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
        assertEquals("Reminder set: #1: Milk, Thursday 2026-12-03 09:00", run("add_reminder(text='Milk', when='tomorrow 9am')").line)
        assertTrue("Milk" in run("find_reminders()").line)
        newChat()
        assertTrue(run("delete_reminders(ids=[1])") is ToolResult.Error)
        run("find_reminders()")
        assertEquals("Deleted 1 reminder(s).", run("delete_reminders(ids=[1])").line)
        assertEquals("Delete:\nMilk, Thursday 2026-12-03 09:00", (asked.single() as ToolResult.NeedsConfirmation).summary)
        assertEquals("Note saved, #2.", run("add_note(text='x')").line) // an id is never given twice
        phone = simulatedPhone { now }
        newChat()
        assertEquals("No notes found.", run("find_notes()").line)
    }

    @Test
    fun callsOnlyKnownNumbers() {
        assertTrue(run("call(to='+393475550101')") is ToolResult.Error)
        run("find_contact(name='marco')")
        val call = run("call(to='+393475550101')") as ToolResult.Final
        assertEquals("opened_app", call.stop)
        assertEquals("Call Marco Rossi (+393475550101)?", (asked.single() as ToolResult.NeedsConfirmation).summary)
        assertEquals(listOf<AppRequest>(AppRequest.Call("+393475550101")), opened)
        assertEquals("executed", trace.dispatch)
        newChat()
        assertTrue(run("call(to='+393475550101')") is ToolResult.Error)
        say("call 0612345678")
        assertTrue(run("call(to='0612345678')") is ToolResult.Final)
    }

    // One clear contact or saved relationship is enough, named with whole words. Two contacts, nobody or a missing address come back as a question, and
    // a contact found this way doesn't make its number usable.
    @Test
    fun recipientsByName() {
        assertEquals("opened_app", (run("call(to='marco')") as ToolResult.Final).stop)
        assertEquals("Call Marco Rossi (+393475550101)?", (asked.single() as ToolResult.NeedsConfirmation).summary)
        assertEquals(listOf("+393475550101", "find_contact"), listOf(trace.target, trace.lookup!!.tool))
        assertTrue(run("call(to='+393475550101')") is ToolResult.Error)
        assertTrue(run("call(to='Giulia')").line.let { "Giulia Bianchi" in it && "Giulia Conti" in it && "Ask the user which one" in it })
        assertEquals(null, trace.target)
        for (nobody in listOf("Farhan", "Giul")) assertTrue(nobody, "No contact matches" in run("call(to='$nobody')").line)
        assertTrue("has no email" in run("draft_email(to='Giulia Conti', body='Hi')").line)
        assertEquals(1, opened.size)
        run("draft_email(to='maria rossi', subject='Lease', body='Hi')")
        assertEquals(AppRequest.Email("maria.rossi@example.com", "Lease", "Hi"), opened.last())
        run("remember(kind='person', key='mum', value='Maria')")
        run("draft_message(to='mum', text='Hi')")
        assertEquals(AppRequest.Draft("sms", "+393401110011", "Hi"), opened.last())
    }

    // An edit finds its note by words, but that never shows the id that a deletion needs.
    @Test
    fun notesByWords() {
        for (text in listOf("Paint: Sage Mist", "Paint the fence", "Cello strings")) run("add_note(text='$text')")
        newChat()
        assertEquals("Changed: Cello strings\nLarsen", run("edit_note(note='cello', append='Larsen')").line)
        assertEquals("Change:\nCello strings\n\nTo:\nCello strings\nLarsen", (asked.single() as ToolResult.NeedsConfirmation).summary)
        assertEquals("3", trace.target)
        assertEquals(ALREADY_DONE, run("edit_note(note='strings', append='Larsen')").line)
        assertTrue(run("delete_notes(ids=[3])") is ToolResult.Error)
        assertTrue("No note has the words" in run("edit_note(note='banana', text='x')").line)
        assertTrue(run("edit_note(note='paint', append='x')").line.let { "#1: Paint: Sage Mist" in it && "#2: Paint the fence" in it })
        assertEquals("Changed: #1: Paint: Sage Mist\n  x", run("edit_note(note='#1', append='x')").line)
        asked.clear()
        for (other in listOf("Paint the fence", "#2: Paint")) assertTrue(run("edit_note(note='#1: $other', append='y')").line.startsWith("#1: Paint: Sage Mist\n  x\nThat isn't '$other'."))
        assertTrue(asked.isEmpty())
        for (own in listOf("paint", "sage mist", "Paint: Sàge Mist")) assertEquals(own, ALREADY_DONE, run("edit_note(note='#1: $own', append='x')").line)
        assertEquals(listOf("Paint: Sage Mist\nx", "Paint the fence", "Cello strings\nLarsen"), phone.storage.all("note").map { it.text })
    }

    // A title and its day are enough for one event. A repeating one needs the user's yes to the whole series, and its id.
    @Test
    fun eventsByTitleAndDay() {
        assertEquals("Updated: Project review, Thursday 2026-12-03 15:00, 90 min", run("edit_events(event='review', on='tomorrow', shift='+1h')").line)
        assertEquals(ALREADY_DONE, run("edit_events(event='project', on='tomorrow', shift='+60m')").line)
        assertTrue(run("delete_events(ids=[1])") is ToolResult.Error)
        assertTrue("Today is Wednesday 2026-12-02." in run("edit_events(event='review', on='friday', when='9am')").line)
        assertTrue("not both" in run("edit_events(event='gym', on='tomorrow', ids=[1], when='9am')").line)
        asked.clear()
        assertTrue(run("edit_events(event='gym', on='friday', shift='+1h')").line.let { "whole series" in it && "#2: Gym" in it })
        assertTrue(asked.isEmpty())
        run("edit_events(ids=[2], shift='+1h')")
        assertTrue("Edit entire series" in (asked.single() as ToolResult.NeedsConfirmation).summary)
    }

    // The saved app and place are used, but a temporary chat doesn't know them.
    @Test
    fun memoriesReachTheOtherTools() {
        run("remember(kind='preference', key='messaging app', value='WhatsApp')")
        run("remember(kind='place', key='home', value='Via Roma 1, Milan')")
        run("find_contact(name='marco')")
        run("draft_message(to='+393475550101', text='Late')")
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
        assertEquals("Not saved: that time has passed in the meantime.", run("add_reminder(text='Tea', when='today 10:05')").line)
        assertEquals("No reminders found.", run("find_reminders()").line)
    }

    // After that the clock app would ring tomorrow. A delay that is still ahead keeps counting from the message.
    @Test
    fun anAlarmCanExpireInTheDialog() {
        say("do it", sharedText = true)
        onAsk = { now = now.plusMinutes(10) }
        assertEquals("Not set: that time has passed in the meantime.", run("set_alarm(when='in 10m')").line)
        assertTrue(opened.isEmpty())
        now = now.minusMinutes(10)
        assertTrue(run("set_alarm(when='in 75m')").line.endsWith("Alarm: 11:15"))
        assertEquals(listOf<AppRequest>(AppRequest.Alarm(LocalTime.of(11, 15), emptySet())), opened)
        assertEquals("Set alarm\n\nAlarm: 11:15", (asked.last() as ToolResult.NeedsApproval).summary)
    }

    // A wrong date is refused with today's. If the user means it, the next message gets one dialog, also with shared text.
    @Test
    fun pastEventsNeedOneConfirmation() {
        val visit = "add_event(title='Dentist', when='2026-11-10 3pm')"
        for (shared in listOf(false, true)) {
            phone = simulatedPhone { now }
            asked.clear()
            newChat()
            say("add it", shared)
            assertEquals("Nothing was saved: Dentist, Tuesday 2026-11-10 15:00, 60 min is in the past. Now it is Wednesday 2026-12-02 10:00. If the date " +
                "is wrong, correct it and try again. If the user means a past event, ask them to confirm. After they say yes, call add_event " +
                "again with the past date they mean, and it can be saved.", run(visit).line)
            assertTrue(run(visit) is ToolResult.Error)
            assertTrue(asked.isEmpty())
            say("yes, the past one")
            assertEquals("Added: #1: Dentist, Tuesday 2026-11-10 15:00, 60 min", run(visit).line)
            assertEquals("Add an event in the past\n\nDentist, Tuesday 2026-11-10 15:00, 60 min", (asked.single() as ToolResult.NeedsConfirmation).summary)
        }
    }

    // The refused date can be wrong itself: after the yes, the right one is asked about, and a future one needs no dialog.
    @Test
    fun thePastDateCanBeCorrectedAfterTheYes() {
        assertTrue(run("add_event(title='Dentist', when='2023-11-10 3pm')") is ToolResult.Error)
        say("yes")
        assertEquals("Added: #1: Dentist, Tuesday 2026-11-10 15:00, 60 min", run("add_event(title='Dentist', when='2026-11-10 3pm')").line)
        assertEquals("Add an event in the past\n\nDentist, Tuesday 2026-11-10 15:00, 60 min", (asked.single() as ToolResult.NeedsConfirmation).summary)
    }

    // A wrong past date that the model corrects itself leaves no question for the next message.
    @Test
    fun aCorrectedDateLeavesNothingToConfirm() {
        run("add_event(title='Haircut', when='2022-02-09 3pm')")
        assertTrue(run("add_event(title='Haircut', when='next tuesday 3pm')").line.startsWith("Added: "))
        say("and gym on monday")
        assertTrue(run("add_event(title='Gym', when='2025-03-17 6pm')") is ToolResult.Error)
        assertTrue(asked.isEmpty())
    }

    // Too far ahead for the clock app: the message ends with an offer, also with shared text, and nothing is created.
    @Test
    fun anAlarmTooFarAheadEndsTheMessage() {
        for (shared in listOf(false, true)) {
            say("wake me up in 30 hours", shared)
            val result = run("set_alarm(when='in 30h')") as ToolResult.Final
            assertEquals("not_possible", result.stop)
            assertEquals("No alarm was set. The clock app can't ring then: it only takes a time of day, less than 24 hours ahead. " +
                "Do you want a reminder for Thursday 2026-12-03 16:00 instead?", result.line)
        }
        assertTrue(opened.isEmpty() && asked.isEmpty() && phone.storage.all("reminder").isEmpty())
    }

    // Only the message right after the refusal counts as its answer.
    @Test
    fun aPastDayIsForgottenAfterOneMessage() {
        val visit = "add_event(title='Dentist', when='2026-11-10 3pm')"
        run(visit)
        say("what's the weather like?")
        say("add it again")
        assertTrue(run(visit) is ToolResult.Error)
        assertTrue(asked.isEmpty())
    }

    // Choosing the calendar comes first and doesn't bring the dialog back.
    @Test
    fun aPastEventInOneOfTwoCalendars() {
        val visit = "add_event(title='Dentist', when='2026-11-10 3pm')"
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
        run("draft_message(to='+393331112222', text='Hi', app='signal')")
        assertEquals("Choose the recipient in signal, then review and press Send.", run("draft_message(to='+393331112222', text='Hi', app='signal')").line)
        assertEquals(AppRequest.Draft("signal", null, "Hi"), opened.last())
        assertTrue(run("draft_message(to='0612345678', text='Hi', app='telegram')") is ToolResult.Error)
        run("draft_message(to='0612345678', text='Hi')")
        assertEquals(AppRequest.Draft("sms", "0612345678", "Hi"), opened.last())
    }

    @Test
    fun files() {
        assertEquals("#1: march-invoice.pdf (Documents/hven-test/Invoices/)\n#2: march-invoice.txt (Documents/hven-test/Invoices/2026/)\n" +
            "#3: march-invoice.txt (Documents/hven-test/Invoices/2025/)", run("find_files(query='march invoice')").line.lines().take(3).joinToString("\n"))
        assertEquals("Invoice March 2026. Total: 412.50 EUR. Due 15 April 2026.\n", run("read_file(file='#2')").line)
        assertTrue("isn't a text file" in run("read_file(file='#1')").line)
        assertEquals("Opened the share menu for march-invoice.pdf. $SHARED", run("share_file(file='#1')").line)
        run("open_file(file='#2')")
        assertEquals("text/plain", (opened.last() as AppRequest.OpenFile).type)
        assertEquals("march-invoice.txt (Documents/hven-test/Invoices/2026/)", trace.resolved)
        val first = run("find_files(query='long report')").line.substringBefore(":")
        assertTrue(run("read_file(file='$first')").line.endsWith("(first 2000 characters; the file goes on)"))
        assertTrue("todo.md (Documents/hven-test/)" in run("find_files(query='todo')").line)
        assertEquals("No file name matches \"dentist\".", run("find_files(query='dentist')").line)
        newChat()
        assertTrue(run("read_file(file='#1')") is ToolResult.Error)
    }

    // Only a name with every word, as typed, is clear. Sharing a file that the chat hasn't shown asks first.
    @Test
    fun filesByName() {
        assertTrue(run("read_file(file='budget 2026')").line.startsWith("# Budget 2026"))
        assertEquals("budget_2026.md (Documents/hven-test/Work/)", trace.resolved)
        assertTrue(run("read_file(file='march invoice')").line.startsWith("Several files match"))
        assertTrue(run("read_file(file='bugdet 2026')").line.let { it.startsWith("No file name has all the words") && "budget_2026.md" in it })
        assertEquals(null, trace.target)
        // As a path, or the line it was shown in. The folder must be right: a wrong one finds nothing.
        run("read_file(file='Documents/hven-test/Invoices/2025/march-invoice.txt')")
        assertEquals("march-invoice.txt (Documents/hven-test/Invoices/2025/)", trace.resolved)
        run("read_file(file='march-invoice.txt (Documents/hven-test/Invoices/2026/)')")
        assertEquals("march-invoice.txt (Documents/hven-test/Invoices/2026/)", trace.resolved)
        assertTrue(run("read_file(file='Documents/Elsewhere/budget_2026.md')").line.startsWith("No file name has all the words"))
        assertTrue(run("read_file(file='budget 2026 (1)')").line.startsWith("No file name has all the words"))
        val line = run("find_files(query='budget 2026')").line.lines().first()
        assertTrue(run("read_file(file='$line')").line.startsWith("# Budget 2026"))
        run("share_file(file='tax return 2025')")
        assertEquals("Share:\nTax return 2025.txt (Documents/hven-test/Taxes/)", (asked.single() as ToolResult.NeedsConfirmation).summary)
        assertEquals(1, opened.size)
    }

    // A new chat on a phone with only these files.
    private fun share(vararg paths: String) {
        val files = object : FileSource by phone.files {
            override fun files() = paths.map { PhoneFile(it, FileName(it.substringAfterLast('/')), it.substringBeforeLast('/') + "/") }
            override fun read(file: PhoneFile, limit: Int) = "In ${file.address}"
            override fun type(file: PhoneFile) = "text/plain"
            override fun canOpen(file: PhoneFile) = true
        }
        phone = phone.run { Phone(clock, { false }, calendar, contacts, storage, memories, reminders, files, apps, media, device, notifications) }
        newChat()
    }

    // What follows an #id must be that file's name, with its folder or without. Another one is refused before anything happens.
    @Test
    fun filesByIdAndName() {
        share("Private/secret.txt", "Public/public.txt", "Public/Été (1).txt", "Private/invoice.txt")
        assertEquals("#1: secret.txt (Private/)", run("find_files(query='secret')").line)
        for (tool in listOf("read_file", "open_file", "share_file")) for (other in listOf("public.txt (Public/)", "public.txt", "secret.txt (Public/)", "Public/secret.txt", "secret"))
            assertTrue(other, run("$tool(file='#1: $other')").line.startsWith("#1 is secret.txt (Private/), not '$other'."))
        assertTrue(opened.isEmpty() && asked.isEmpty())
        for (own in listOf("", ": secret.txt (Private/)", ": SECRET.txt", ":secret.txt", ": Private/secret.txt")) assertEquals(own, "In Private/secret.txt", run("read_file(file='#1$own')").line)
        run("find_files(query='ete')")
        assertEquals("In Public/Été (1).txt", run("read_file(file='#2: ete (1).txt (public/)')").line)
        val close = run("find_files(query='invocie')").line
        assertEquals("#3: invoice.txt (Private/), close match", close)
        assertEquals("In Private/invoice.txt", run("read_file(file='$close')").line)
        assertTrue(run("share_file(file='#1: secret.txt (Private/)')") is ToolResult.Final && asked.isEmpty())
    }

    // Another file's path or name after an #id is refused, also when only accents or capitals tell them apart.
    @Test
    fun filesByIdThatDifferInAccents() {
        share("Docs/Été.txt", "Dócs/Ete.txt")
        assertEquals("#1: Été.txt (Docs/)\n#2: Ete.txt (Dócs/)", run("find_files(query='ete')").line)
        for (other in listOf("Dócs/Ete.txt", "Ete.txt (Dócs/)", "Ete.txt", "docs/ete.txt")) for (tool in listOf("read_file", "open_file", "share_file"))
            assertTrue(other, run("$tool(file='#1: $other')").line.startsWith("#1 is Été.txt (Docs/), not '$other'."))
        assertTrue(opened.isEmpty() && asked.isEmpty())
        for (own in listOf("Docs/Été.txt", "Été.txt (Docs/)", "Été.txt")) assertEquals("In Docs/Été.txt", run("read_file(file='#1: $own')").line)
        share("Docs/Été.txt")
        run("find_files(query='ete')")
        assertEquals("In Docs/Été.txt", run("read_file(file='#1: docs/ete.txt')").line)
    }

    // Files that differ only in accents: the path as written, or the user chooses. A folder can have brackets.
    @Test
    fun filesThatDifferInAccents() {
        share("Docs/Été.txt", "Dócs/Ete.txt", "A (1)/a.txt", "A (1)/b (2).txt", "D/かぎ.txt")
        for (path in listOf("Docs/Été.txt", "Dócs/Ete.txt", "A (1)/a.txt")) assertEquals("In $path", run("read_file(file='$path')").line)
        for (path in listOf("Docs/Ete.txt", "Dócs/Été.txt", "docs/ETE.txt")) for (tool in listOf("read_file", "open_file", "share_file"))
            assertTrue(path, run("$tool(file='$path')").line.startsWith("Several files match '$path'"))
        assertTrue(opened.isEmpty() && asked.isEmpty())
        assertEquals("In A (1)/a.txt", run("read_file(file='a.txt (A (1)/)')").line)
        assertEquals("In A (1)/b (2).txt", run("read_file(file='b (2).txt (A (1)/)')").line)
        assertTrue(run("read_file(file='D/かき.txt')").line.startsWith("There is no file"))
    }

    // With a folder, only exactly that file: not a longer name, not a folder that ends the same. Without one, words are enough.
    @Test
    fun filesByPath() {
        share("Documents/march-archive.txt", "Backup/Documents/march.txt", "Documents/Été 5.txt")
        for (tool in listOf("read_file", "open_file", "share_file")) for (path in listOf("Documents/march.txt", "march.txt (Documents/)"))
            assertTrue(path, run("$tool(file='$path')").line.startsWith("There is no file '$path'. Similar names:"))
        assertTrue(opened.isEmpty() && asked.isEmpty())
        assertEquals("In Backup/Documents/march.txt", run("read_file(file='/backup/documents/March.TXT')").line)
        assertEquals("In Documents/Été 5.txt", run("read_file(file='Documents/ete 5.txt')").line)
        assertEquals("In Documents/march-archive.txt", run("read_file(file='march archive')").line)
        share("Backup/Documents/march.txt")
        assertTrue(run("read_file(file='Documents/march.txt')").line.startsWith("No file name has all the words"))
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
