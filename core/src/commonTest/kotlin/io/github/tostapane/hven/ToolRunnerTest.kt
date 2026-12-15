// Checks what the user has to allow before a tool runs, with a scripted host in place of the phone.
package io.github.tostapane.hven

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val CALENDAR = "android.permission.WRITE_CALENDAR"
private const val CONTACTS = "android.permission.READ_CONTACTS"

class ToolRunnerTest {
    private val tools = Tool.load("""[
        {"name":"find_files","parameters":{"properties":{},"required":[]},"hven":{"kind":"read"}},
        {"name":"read_notifications","parameters":{"properties":{},"required":[]},"hven":{"kind":"read"}},
        {"name":"web_search","parameters":{"properties":{},"required":[]},"hven":{"kind":"action"}},
        {"name":"add_event","parameters":{"properties":{},"required":[]},"hven":{"kind":"action","permissions":["$CALENDAR"]}},
        {"name":"call","parameters":{"properties":{"to":{"type":"string"}},"required":["to"]},"hven":{"kind":"action","confirm":true}},
        {"name":"remember","parameters":{"properties":{"kind":{"type":"string"}},"required":["kind"]},"hven":{"kind":"action","confirm":true}}
    ]""")
    private val allowed = mutableSetOf<String>()
    private val asked = mutableListOf<ToolResult.Pending>()
    private val ran = mutableListOf<String>()
    private var answer: (ToolResult.Pending) -> Boolean = { true }
    private var outcome: (String) -> ToolResult = { ToolResult.Success("Done.") }
    private var onScreen = true
    private var trace = Trace()

    private var runner = runner()

    // As Tools does: with askFirst it returns what would run, and runs it after the yes.
    private fun runner(temporary: Boolean = false, canPick: Boolean = true) = ToolRunner(
        temporary, canPick,
        granted = { it in allowed },
        ask = { asked += it; answer(it) },
        keptScreen = { onScreen },
        execute = { call, askFirst, _ ->
            fun execute() = outcome(call.name).also { ran += call.name }
            if (askFirst) ToolResult.NeedsApproval(call.name) { execute() } else execute()
        },
    )

    private fun run(call: String): ToolResult.Finished {
        trace = Trace()
        return runNow { runner.run(CallFormat.LFM.parse("<|tool_call_start|>[$call]<|tool_call_end|>", tools)!!, trace) }
    }

    private fun check(expected: String, result: ToolResult.Finished) =
        assertEquals(expected, result::class.simpleName + ": " + result.line + ((result as? ToolResult.Final)?.let { " ${it.stop}" } ?: ""))

    @Test
    fun permissions() {
        answer = { false }
        check("Final: Permission denied. refused", run("add_event()"))
        assertEquals("refused", trace.dispatch)
        answer = { true } // the user says yes, but Android still doesn't grant it
        check("Final: Permission denied. refused", run("add_event()"))
        assertTrue(ran.isEmpty())
        answer = { request -> allowed += (request as ToolResult.NeedsPermission).permissions; true }
        check("Success: Done.", run("add_event()"))
        assertEquals("Done.", trace.resolved)
        asked.clear()
        check("Success: Done.", run("add_event()"))
        assertTrue(asked.isEmpty())
    }

    // Remembering a person links a contact, except in a temporary chat, which saves nothing.
    @Test
    fun rememberingAPersonReadsContacts() {
        check("Success: Done.", run("remember(kind='fact')"))
        assertTrue(asked.isEmpty())
        run("remember(kind='person')")
        assertEquals(listOf(CONTACTS), (asked.single() as ToolResult.NeedsPermission).permissions)
        asked.clear()
        runner = runner(temporary = true)
        run("remember(kind='person')")
        assertTrue(asked.isEmpty())
    }

    // A name is looked up in the contacts. A number isn't.
    @Test
    fun onlyNamesReadContacts() {
        run("call(to='+39 333 1112222')")
        assertTrue(asked.isEmpty())
        run("call(to='Marco')")
        assertEquals(listOf(CONTACTS), (asked.single() as ToolResult.NeedsPermission).permissions)
    }

    // Lasts for the whole chat: only New chat lifts it.
    @Test
    fun sharedTextAsksBeforeActions() {
        runner.beginTurn(sharedText = true)
        runner.beginTurn(sharedText = false)
        check("Success: Done.", run("find_files()"))
        assertTrue(asked.isEmpty())
        answer = { false }
        check("Final: Cancelled. refused", run("web_search()"))
        assertEquals(listOf("find_files"), ran)
        answer = { true }
        check("Success: Done.", run("web_search()"))
        assertTrue(asked.all { it is ToolResult.NeedsApproval })
        asked.clear()
        runner = runner()
        run("web_search()")
        assertTrue(asked.isEmpty())
    }

    // Until the user's next message, and no dialog can lift it.
    @Test
    fun notificationsBlockActions() {
        run("read_notifications()")
        assertTrue(run("web_search()") is ToolResult.Error)
        assertEquals("blocked", trace.dispatch)
        check("Success: Done.", run("find_files()"))
        assertTrue(asked.isEmpty())
        assertEquals(listOf("read_notifications", "find_files"), ran)
        runner.beginTurn(sharedText = false)
        check("Success: Done.", run("web_search()"))
    }

    @Test
    fun confirmations() {
        var saved = 0
        outcome = { ToolResult.NeedsConfirmation("Save?") { saved++; ToolResult.Success("Saved.") } }
        answer = { false }
        check("Final: Cancelled. refused", run("web_search()"))
        assertEquals(0, saved)
        answer = { true }
        check("Success: Saved.", run("web_search()"))
        assertEquals(1, saved)
    }

    // After the calendar is chosen the call runs again, without asking for the same approval twice.
    @Test
    fun choosingACalendar() {
        allowed += CALENDAR
        runner.beginTurn(sharedText = true)
        var calendar: Long? = null
        outcome = { if (calendar == null) ToolResult.ChooseCalendar(mapOf(7L to "Work")) { calendar = it } else ToolResult.Success("Added to $calendar.") }
        answer = { request -> if (request is ToolResult.ChooseCalendar) request.select(7); true }
        check("Success: Added to 7.", run("add_event()"))
        assertEquals(listOf("NeedsApproval", "ChooseCalendar"), asked.map { it::class.simpleName })
        calendar = null
        answer = { it !is ToolResult.ChooseCalendar }
        check("Final: Calendar selection cancelled. refused", run("add_event()"))
    }

    // A scripted user can't tap one of the options: the model gets the question instead.
    @Test
    fun choosingAnOption() {
        var picked = -1
        outcome = { ToolResult.NeedsChoice("Which Anna?", listOf("Anna A", "Anna B"), { picked = it }, "Ask which Anna.") { ToolResult.Success("Saved $picked.") } }
        answer = { (it as ToolResult.NeedsChoice).select(1); true }
        check("Success: Saved 1.", run("web_search()"))
        asked.clear()
        runner = runner(canPick = false)
        check("Error: Ask which Anna.", run("web_search()"))
        assertTrue(asked.isEmpty())
    }

    // A silent request goes on only if the other app showed nothing.
    @Test
    fun silentRequests() {
        outcome = { ToolResult.Sent("Asked the clock app.") }
        check("Success: Asked the clock app.", run("web_search()"))
        onScreen = false
        check("Final: Asked the clock app. opened_app", run("web_search()"))
    }
}
