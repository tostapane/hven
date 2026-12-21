// Ministral 3's format, apart from the Qwen-syntax scripted solutions: the chat against its template, JSON calls (escapes,
// types, arrays, refusals) and tool routing in this format. Writes its call cases to build/ministral-calls.tsv for
// inference/grammar_test.cpp, which checks ministral3.gbnf takes exactly the calls the parser runs.
package io.github.tostapane.hven

import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MinistralFormatTest {
    private val tools = Tool.load(resource("tools.json"))
    private val sample = tools.filter { it.name in setOf("set_timer", "set_alarm", "find_files", "read_file") }
    private val ministral = ModelConfig.MODELS.getValue("ministral-14b-q4")

    private fun call(name: String, args: String = "{}") = "[TOOL_CALLS]$name[ARGS]$args"

    // Both files share one adapter; only the file differs. Qwen 9B is Qwen's adapter with another file.
    @Test
    fun keys() {
        val q3 = ModelConfig.MODELS.getValue("ministral-14b-q3")
        assertEquals("Ministral-3-14B-Instruct-2512-Q4_K_M.gguf" to "Ministral-3-14B-Instruct-2512-Q3_K_S.gguf", ministral.fileName to q3.fileName)
        assertEquals(ministral.systemTurn(sample) to ministral.temperature, q3.systemTurn(sample) to q3.temperature)
        val qwen9 = ModelConfig.MODELS.getValue("qwen-9b")
        assertEquals("Qwen3.5-9B-Q4_K_M.gguf", qwen9.fileName)
        assertEquals(Qwen35.systemTurn(sample), qwen9.systemTurn(sample))
        assertEquals(CallFormat.QWEN to Qwen35.grammarFile, qwen9.format to qwen9.grammarFile)
        assertEquals("Qwen3.5-2B-Q4_K_M.gguf", ModelConfig.MODELS.getValue("qwen").fileName)
    }

    // Expected: chat_template.jinja of the GGUF (the same as mistralai/Ministral-3-14B-Instruct-2512's for these turns),
    // rendered with jinja2 and transformers' tojson, 2026-12-20. A call, its result, an answer, a second message.
    @Test
    fun chatMatchesTemplate() {
        val now = LocalDateTime.of(2026, 12, 2, 10, 0)
        val first = ministral.turn("find my tax return", isFirstTurn = true, now)
        val result = ministral.toolResponse("find_files", "1: Tax return 2025.txt (Documents/Taxes/)", isLast = false)
        val second = ministral.turn("thanks", isFirstTurn = false, now)
        val built = "<s>" + ministral.systemTurn(sample) + first.before + first.userText + first.after +
            call("find_files", """{"query": "tax \"return\""}""") + result.before + result.userText + result.after +
            "It's in Documents/Taxes." + second.before + second.userText + second.after
        val rendered = "<s>[SYSTEM_PROMPT]__CONTENT__[/SYSTEM_PROMPT][AVAILABLE_TOOLS][{\"type\": \"function\", \"function\": {\"name\": \"set_timer\", \"description\": \"Start a countdown in the clock app, e.g. for cooking. To be reminded of something, use add_reminder.\", \"parameters\": {\"type\": \"object\", \"properties\": {\"duration\": {\"type\": \"string\", \"description\": \"e.g. 1h30m or 45s\"}, \"label\": {\"type\": \"string\", \"maxLength\": 50, \"description\": \"What it is for, if the user says it\"}}, \"required\": [\"duration\"]}}}, {\"type\": \"function\", \"function\": {\"name\": \"set_alarm\", \"description\": \"Set an alarm in the clock app, less than 24 hours ahead. Ask if the time is missing.\", \"parameters\": {\"type\": \"object\", \"properties\": {\"when\": {\"type\": \"string\", \"description\": \"e.g. 7am or in 75 minutes\"}, \"days\": {\"type\": \"array\", \"items\": {\"type\": \"string\", \"enum\": [\"monday\", \"tuesday\", \"wednesday\", \"thursday\", \"friday\", \"saturday\", \"sunday\", \"daily\", \"weekdays\", \"weekends\"]}, \"description\": \"Repeat on these days. Omit to ring once\"}}, \"required\": [\"when\"]}}}, {\"type\": \"function\", \"function\": {\"name\": \"find_files\", \"description\": \"Find the user's own files, such as bills and documents, by name in the folders shared with Hven. Returns ids such as #2.\", \"parameters\": {\"type\": \"object\", \"properties\": {\"query\": {\"type\": \"string\", \"description\": \"Words from the file name\"}}, \"required\": [\"query\"]}}}, {\"type\": \"function\", \"function\": {\"name\": \"read_file\", \"description\": \"Read the start of one of the user's .txt or .md files, such as a bill.\", \"parameters\": {\"type\": \"object\", \"properties\": {\"file\": {\"type\": \"string\", \"description\": \"Words from its name, or its id such as #3\"}}, \"required\": [\"file\"]}}}][/AVAILABLE_TOOLS]" +
            "[INST]DATES\n\nfind my tax return[/INST][TOOL_CALLS]find_files[ARGS]{\"query\": \"tax \\\"return\\\"\"}</s>[TOOL_RESULTS]1: Tax return 2025.txt (Documents/Taxes/)[/TOOL_RESULTS]It's in Documents/Taxes.</s>[INST]DATES\n\nthanks[/INST]"
        assertEquals(rendered.replace("__CONTENT__", PromptVariant.A.system).replace("DATES", "Now: Wednesday 2026-12-02 10:00"), built)
        assertTrue(ministral.toolResponse("x", "r", isLast = true).after.startsWith("\n" + ModelConfig.LAST_CALL))
    }

    // Each call with whether it runs. The grammar must agree on every one (grammar_test.cpp), so keys keep their declared order.
    private val cases = listOf(
        call("set_timer", """{"duration": "5m"}""") to true,
        call("set_timer", """{"duration":"1h30m","label":"pasta \"al dente\""}""") to true,
        call("add_note", """{"text": "caf\u00e9 \\ ok \/ done"}""") to true,
        call("delete_notes", """{"ids": [3, 12]}""") to true,
        call("set_alarm", """{"when": "7am", "days": ["monday", "friday"]}""") to true,
        call("set_alarm", """{"when": "7am", "days": "weekdays"}""") to true,
        call("volume", """{"percent": 30}""") to true,
        call("convert", """{"value": 2.5, "from_unit": "km", "to_unit": "mi"}""") to true,
        call("flashlight", """{"on": true}""") to true,
        call("edit_reminder", """{"reminder": "gym", "days": []}""") to true,
        call("show_timers") to true,
        call("volume", """{"percent": "30"}""") to false,
        call("volume", """{"percent": 30.5}""") to false,
        call("set_timer", """{"duration": 5}""") to false,
        call("flashlight", """{"on": "true"}""") to false,
        call("set_timer", """{"label": "tea"}""") to false,
        call("set_timer", """{"duration": "5m", "colour": "red"}""") to false,
        call("add_note", """{"text": ""}""") to false,
        call("add_reminder", """{"text": "gym", "when": "9am", "days": []}""") to false,
        call("set_alarm", """{"when": "7am", "days": ["someday"]}""") to false,
        call("set_timer", """{"duration": "5m", "label": "${"x".repeat(51)}"}""") to false,
        call("set_timer", """{"duration": "5m", "label": null}""") to false,
        call("set_timer", """{"duration": "5m"""") to false,
        call("no_such_tool") to false,
    )

    @Test
    fun callsAreParsed() {
        for ((text, runs) in cases) assertEquals(text, runs, CallFormat.MINISTRAL.parse(text, tools) != null)
        fun args(i: Int) = CallFormat.MINISTRAL.parse(cases[i].first, tools)!!.args
        assertEquals("pasta \"al dente\"", args(1).text("label"))
        assertEquals("café \\ ok / done", args(2).text("text"))
        assertEquals(JsonArray(listOf(JsonPrimitive(3), JsonPrimitive(12))), args(3)["ids"])
        assertEquals(JsonArray(listOf(JsonPrimitive("weekdays"))), args(5)["days"])
        assertEquals(JsonPrimitive(30), args(6)["percent"])
        assertEquals(JsonPrimitive(2.5), args(7)["value"])
        assertEquals(JsonPrimitive(true), args(8)["on"])
        // Plain chat and text around a call: a reply without a call has none; a call after some words still counts.
        assertNull(CallFormat.MINISTRAL.calledName("Sure, five minutes."))
        assertEquals("set_timer", CallFormat.MINISTRAL.parse("Starting it. " + cases[0].first, tools)!!.name)
        // Other formats' calls aren't Ministral's, and Ministral's aren't theirs.
        assertNull(CallFormat.MINISTRAL.calledName("<tool_call>\n<function=show_timers>\n</function>\n</tool_call>"))
        assertNull(CallFormat.QWEN.calledName(cases[10].first))
        File("build").mkdirs()
        File("build/ministral-calls.tsv").writeText(cases.joinToString("\n", postfix = "\n") { (text, runs) -> (if (runs) "{}" else "-") + "\t" + text })
    }

    // Grouped routing in this format: a selector opens its group, another replaces it, the next message starts again from
    // the selectors, and a selector called with arguments is a failed selection, not a phone call.
    @Test
    fun routing() {
        val ran = mutableListOf<String>()
        val now = LocalDateTime.of(2026, 12, 2, 10, 0).atZone(ZoneId.of("Europe/Rome"))
        val router = Router(ToolRouting.GROUPED, tools)
        val selectors = router.selectors.map { it.name }
        fun group(name: String) = router.shows(router.find(name)!!).map { it.name }
        val model = Script(call("calendar_tools"), call("find_events", """{"date": "tomorrow", "query": "dentist"}"""),
            call("communication_tools", """{"x": "1"}"""), call("communication_tools"), call("draft_message", """{"to": "Mum", "text": "At 3pm"}"""),
            "Done.", call("find_events", """{"date": "tomorrow"}"""), "Sorry.")
        val agent = Agent(ministral, tools, Limits(), ToolRouting.GROUPED)
        fun send(message: String) = runNow { agent.run(model, message, now, { false }, {}) { ran += it.name; ToolResult.Success("Result of ${it.name}.") } }
        val report = send("find the dentist and text Mum")
        assertEquals(listOf("answered", "Done."), listOf(report.stop, report.answer))
        assertEquals(listOf("find_events", "draft_message"), ran)
        assertEquals(listOf("calendar_tools", "communication_tools", "communication_tools"), report.routing.map { it.name })
        assertEquals(listOf(group("calendar_tools"), emptyList(), group("communication_tools")), report.routing.map { it.shown })
        assertEquals(listOf("find_events", "draft_message"), report.attempts.map { it.call.name })
        assertTrue("[TOOL_RESULTS]These tools are available until the user's next message." in model.context)
        assertTrue("\"name\": \"draft_message\"" in model.context)
        val next = send("and tomorrow?")
        assertEquals(listOf(selectors, selectors), model.allowed.takeLast(2))
        assertEquals(listOf(true), next.attempts.map { it.malformed })
        assertEquals(listOf("find_events", "draft_message"), ran)
    }
}
