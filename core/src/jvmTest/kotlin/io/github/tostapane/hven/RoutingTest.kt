// Tool routing (Router.kt) with a scripted model: what each mode shows, switching groups, refused selections and calls,
// the reset at every message, a rebuild in the middle of one, and the grammars. Writes the grammars of every mode with
// their cases to build/routing-grammars/ for inference/grammar_test.cpp, which checks them with llama.cpp's matcher.
package io.github.tostapane.hven

import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoutingTest {
    private val tools = Tool.load(resource("tools.json"))
    private val lfm = Lfm25(thinking = true)
    private val now = LocalDateTime.of(2026, 12, 2, 10, 0).atZone(ZoneId.of("Europe/Rome"))
    private val ran = mutableListOf<String>()
    private val selectors = Router(ToolRouting.GROUPED, tools).selectors.map { it.name }

    private fun call(text: String) = "<|tool_call_start|>[$text]<|tool_call_end|>"

    private fun Agent.send(model: Model, message: String, result: (ToolCall) -> ToolResult.Finished = { ToolResult.Success("Result of ${it.name}.") }) =
        runNow { run(model, message, now, { false }, {}) { call -> ran += call.name; result(call) } }

    private fun agent(routing: ToolRouting, limits: Limits = Limits()) = Agent(lfm, tools, limits, routing)

    // The tools a group shows. Selectors are compared by identity, so find and shows use the same router.
    private fun group(name: String) = Router(ToolRouting.GROUPED, tools).let { router -> router.shows(router.find(name)!!).map { it.name } }

    @Test
    fun everyToolInOneGroup() {
        val router = Router(ToolRouting.GROUPED, tools)
        assertEquals(10, router.selectors.size)
        assertEquals(tools.map { it.name }.sorted(), router.selectors.flatMap { group(it.name) }.sorted())
        assertTrue(router.selectors.all { it.schema.text("description").startsWith("Shows the tools to ") && !it.action && it.properties.isEmpty() })
        assertTrue("\nalarm_tools() # Shows the tools to manage alarms" in ToolList.COMMENTED.render(router.selectors))
        assertEquals(listOf("use_tools"), Router(ToolRouting.GATEWAY, tools).menu.map { it.name })
        assertEquals(tools, Router(ToolRouting.DIRECT, tools).menu)
        val file = resource("tool_groups.json")
        for (broken in listOf(file.replace("\"set_timer\", ", ""), file.replace("\"navigate\"", "\"navigate\", \"set_timer\""),
                              file.replace("\"alarm_tools\"", "\"set_timer\""), file.replace("\"use_tools\"", "\"call\""))) {
            assertTrue(runCatching { Router(ToolRouting.DIRECT, tools, broken) }.isFailure)
        }
    }

    // Direct never touches the grammar and lists every tool, as before routing.
    @Test
    fun directIsUnchanged() {
        val model = Script(call("add_note(text='milk')"), "Saved.")
        val report = agent(ToolRouting.DIRECT).send(model, "note milk")
        assertEquals(listOf("answered", "Saved."), listOf(report.stop, report.answer))
        assertTrue(model.allowed.isEmpty() && report.routing.isEmpty())
        assertEquals(listOf("add_note"), ran)
    }

    @Test
    fun ordinaryReplyNeedsNoSelection() {
        val model = Script("<think>a remark</think>How lovely to meet her again!")
        val report = agent(ToolRouting.GROUPED).send(model, "I met my old teacher today")
        assertEquals("answered", report.stop)
        assertEquals(listOf(selectors), model.allowed)
        assertTrue(report.routing.isEmpty() && report.attempts.isEmpty())
    }

    // calendar_tools → find_events → communication_tools → draft_message → calendar_tools again → add_event.
    @Test
    fun switchesGroupsAndBack() {
        val model = Script(call("calendar_tools()"), call("find_events(date='tomorrow', query='dentist')"), call("communication_tools()"),
            call("draft_message(to='Mum', text='At 3pm')"), call("calendar_tools()"), call("add_event(title='Call Mum', when='friday 5pm')"), "Done.")
        val report = agent(ToolRouting.GROUPED).send(model, "find the dentist and text Mum")
        assertEquals(listOf("answered", "Done."), listOf(report.stop, report.answer))
        assertEquals(listOf("find_events", "draft_message", "add_event"), ran)
        assertEquals(listOf("calendar_tools", "communication_tools", "calendar_tools"), report.routing.map { it.name })
        assertEquals(listOf(null, "calendar_tools", "communication_tools"), report.routing.map { it.before })
        assertEquals(listOf(0, 2, 4), report.routing.map { it.write })
        assertEquals(group("calendar_tools"), report.routing[0].shown)
        assertEquals(listOf(selectors, selectors + group("calendar_tools"), selectors + group("calendar_tools"),
            selectors + group("communication_tools"), selectors + group("communication_tools"), selectors + group("calendar_tools"),
            selectors + group("calendar_tools")), model.allowed)
        assertTrue("Selecting another group replaces them." in model.context && "\"name\": \"find_events\"" in model.context)
        assertTrue(report.routing.all { it.tokens > 0 })
    }

    // Selecting the group already shown is a failed call, and so are calls to tools that aren't shown: neither runs.
    @Test
    fun refusesRepeatedSelectionsAndHiddenTools() {
        val model = Script(call("find_events(date='tomorrow', query='dentist')"), call("calendar_tools()"), call("calendar_tools()"), call("set_timer(duration='5m')"), "Sorry.")
        val report = agent(ToolRouting.GROUPED).send(model, "go")
        assertEquals(listOf("answered", "Sorry."), listOf(report.stop, report.answer))
        assertTrue(ran.isEmpty())
        assertEquals(listOf("find_events", "set_timer"), report.attempts.map { it.call.name })
        assertTrue(report.attempts.all { it.malformed && !it.ran && it.result.line == "Not run: ${it.call.name} isn't available now." })
        assertEquals(listOf(true, false), report.routing.map { it.result is ToolResult.Success })
        assertEquals(emptyList<String>(), report.routing[1].shown)
    }

    // use_tools() shows everything and then disappears: calling it again is a failed selection, not a phone call. The scripted
    // model counts characters, so the 48 definitions need a bigger context than tokens would.
    @Test
    fun gatewayOpensEveryTool() {
        val model = Script(call("use_tools()"), call("set_timer(duration='5m')"), call("use_tools()"), "Set.")
        val report = agent(ToolRouting.GATEWAY, Limits(context = 65_536)).send(model, "timer 5 minutes")
        assertEquals(listOf("answered", "Set."), listOf(report.stop, report.answer))
        assertEquals(listOf("set_timer"), ran)
        assertEquals(listOf(listOf("use_tools"), tools.map { it.name }, tools.map { it.name }, tools.map { it.name }), model.allowed)
        assertEquals(listOf("set_timer"), report.attempts.map { it.call.name })
        assertEquals(listOf(tools.map { it.name }, emptyList()), report.routing.map { it.shown })
        assertEquals("Not run: use_tools isn't available now.", report.routing[1].result.line)
        assertEquals(listOf("success", "error"), report.routing.map { it.record("", null).text("outcome") })
        assertFalse("Selecting another group" in model.context)
    }

    // A selector with arguments, or one this mode doesn't offer, is a failed selection: never a phone call, never shows tools.
    @Test
    fun brokenSelectorsAreRoutingFailures() {
        val model = Script(call("alarm_tools(x='1')"), call("use_tools()"), call("alarm_tools()"), call("set_timer(duration='5m')"), "Set.")
        val report = agent(ToolRouting.GROUPED).send(model, "timer 5 minutes")
        assertEquals(listOf("answered", "Set."), listOf(report.stop, report.answer))
        assertEquals(listOf("set_timer"), report.attempts.map { it.call.name })
        assertEquals(listOf("alarm_tools", "use_tools", "alarm_tools"), report.routing.map { it.name })
        assertEquals(listOf(unreadable("alarm_tools"), "Not run: use_tools isn't available now."), report.routing.take(2).map { it.result.line })
        assertEquals(listOf("error", "error", "success"), report.routing.map { it.record("", null).text("outcome") })
        assertEquals(listOf(emptyList(), emptyList(), group("alarm_tools")), report.routing.map { it.shown })
        assertEquals(listOf(selectors, selectors, selectors, selectors + group("alarm_tools"), selectors + group("alarm_tools")), model.allowed)
        assertEquals(listOf("set_timer"), ran)
    }

    // Each message starts again from the menu, also in the same chat.
    @Test
    fun resetsAtEveryMessage() {
        val model = Script(call("alarm_tools()"), call("set_timer(duration='5m')"), "Set.", call("set_timer(duration='9m')"), "Sorry.")
        val agent = agent(ToolRouting.GROUPED)
        agent.send(model, "timer 5 minutes")
        val second = agent.send(model, "and one for 9")
        assertEquals(listOf("set_timer"), ran)
        assertEquals(selectors, model.allowed[3])
        assertEquals(listOf(true), second.attempts.map { it.malformed })
    }

    // A rebuild in the middle of a message keeps what was selected.
    @Test
    fun rebuildKeepsTheSelection() {
        val model = Script("OK.", call("contact_tools()"), call("find_contact(name='Ann')"), call("find_contact(name='Bob')"), "Done.")
        val agent = agent(ToolRouting.GROUPED, Limits(context = 9000, historyTokens = 500))
        agent.send(model, "a".repeat(5000))
        val report = agent.send(model, "find Ann and Bob") { ToolResult.Success("z".repeat(1500)) }
        assertEquals("answered", report.stop)
        assertEquals(1, model.restarts)
        assertTrue(report.rebuild != null)
        assertEquals(listOf("find_contact", "find_contact"), ran)
        assertEquals(selectors + group("contact_tools"), model.allowed.last())
    }

    // Selectors count against the attempts.
    @Test
    fun selectorsCountAsAttempts() {
        val model = Script(call("contact_tools()"), call("find_contact(name='Ann')"), call("find_contact(name='Bob')"), "Done.")
        val report = agent(ToolRouting.GROUPED, Limits(attempts = 3)).send(model, "go")
        assertEquals(listOf("answered", "attempts"), listOf(report.stop, report.closedBy))
        assertEquals(1, model.context.split(ModelConfig.LAST_CALL).size - 1)
    }

    // Every mode's grammar for every format: only the calls rule changes, and it allows exactly the calls the parser takes.
    @Test
    fun grammars() {
        val grouped = Router(ToolRouting.GROUPED, tools)
        val gateway = Router(ToolRouting.GATEWAY, tools)
        val sets = mapOf(
            "direct" to tools, "grouped" to grouped.available(null), "grouped-alarm" to grouped.available(grouped.find("alarm_tools")),
            "gateway" to gateway.available(null), "gateway-open" to gateway.available(gateway.find("use_tools")),
        )
        val calls = listOf("set_timer" to ("duration" to "5m"), "phone_status" to null, "alarm_tools" to null, "use_tools" to null)
        val folder = File("build/routing-grammars").also { it.deleteRecursively(); it.mkdirs() }
        val ministral = ModelConfig.MODELS.getValue("ministral-14b-q4")
        for ((config, format) in listOf(Qwen35 to CallFormat.QWEN, Gemma4 to CallFormat.GEMMA, lfm to CallFormat.LFM, ministral to CallFormat.MINISTRAL)) {
            val base = resource(config.grammarFile)
            assertEquals(base, Router.grammar(base, tools))
            for ((set, allowed) in sets) {
                val grammar = Router.grammar(base, allowed)
                assertEquals(base.lines().filterNot { it.startsWith("calls ::= ") }, grammar.lines().filterNot { it.startsWith("calls ::= ") })
                val defined = grammar.lines().map { it.substringBefore(" ::= ") }.toSet()
                assertTrue(allowed.all { it.name.replace('_', '-') in defined })
                // Changes to an event need the event or its ids, whatever comes first.
                val time = "when" to "9am"
                val on = "on" to "friday"
                val event = "event" to "gym"
                val edits = listOf(listOf(time), listOf(on), listOf(on, time), listOf("title" to "x", time), listOf(time, event), listOf(on, event, time), listOf(event))
                val changes = if (set != "direct") emptyList() else edits.map { arguments ->
                    val text = written(format, "edit_events", *arguments.toTypedArray())
                    val runs = format.parse(text, allowed) != null
                    assertEquals(text, event in arguments, runs)
                    (if (runs) "{}" else "-") + "\t" + text.replace("\n", "\\n")
                }
                val cases = changes + calls.map { (name, argument) ->
                    val text = written(format, name, *listOfNotNull(argument).toTypedArray())
                    val runs = format.parse(text, allowed) != null
                    assertEquals("$set $text", allowed.any { it.name == name }, runs)
                    (if (runs) "{}" else "-") + "\t" + text.replace("\n", "\\n")
                }
                File(folder, "${config.grammarFile.removeSuffix(".gbnf")}-$set.gbnf").writeText(grammar)
                File(folder, "${config.grammarFile.removeSuffix(".gbnf")}-$set.tsv").writeText(cases.joinToString("\n", postfix = "\n"))
            }
        }
        assertNull(runCatching { Router.grammar("root ::= calls", tools) }.getOrNull())
    }

    // A call as each model writes it.
    private fun written(format: CallFormat, name: String, vararg arguments: Pair<String, String>) = when (format) {
        CallFormat.QWEN -> "<tool_call>\n<function=$name>\n" + arguments.joinToString("") { "<parameter=${it.first}>\n${it.second}\n</parameter>\n" } +
            "</function>\n</tool_call>"
        CallFormat.GEMMA -> "<|tool_call>call:$name{" + arguments.joinToString(",") { "${it.first}:<|\"|>${it.second}<|\"|>" } + "}<tool_call|>"
        CallFormat.LFM -> call("$name(" + arguments.joinToString(", ") { "${it.first}='${it.second}'" } + ")")
        CallFormat.MINISTRAL -> "[TOOL_CALLS]$name[ARGS]{" + arguments.joinToString(", ") { "\"${it.first}\": \"${it.second}\"" } + "}"
    }
}
