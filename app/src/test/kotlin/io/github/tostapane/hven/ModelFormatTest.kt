// Checks that each model's chat format matches its official chat template, character for character.
// Expected strings: rendered by the templates themselves with jinja2 (Gemma 4: chat_template.jinja of
// google/gemma-4-E2B-it, 2026-07-09; LFM2.5: chat_template.jinja of LiquidAI/LFM2.5-8B-A1B, 2026-12-03),
// or Qwen's tool lines as written by hand from its template before ModelConfig had renderers.
package io.github.tostapane.hven

import java.time.LocalDateTime
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

class ModelFormatTest {
    private val tools = Tool.load(java.io.File("src/main/assets/tools.json").readText())
    private val sample = tools.filter { it.name in setOf("set_timer", "set_alarm", "find_files", "read_file") }
    private val now = LocalDateTime.of(2026, 12, 2, 10, 0)

    @Test
    fun qwenToolLinesAreUnchanged() {
        val expected = listOf(
            """{"type": "function", "function": {"name": "set_timer", "description": "Start a countdown timer for a duration.", "parameters": {"type": "object", "properties": {"duration": {"type": "string", "description": "e.g. 1h30m or 45s"}, "label": {"type": "string", "maxLength": 50, "description": "What it is for, if the user says it"}}, "required": ["duration"]}}}""",
            """{"type": "function", "function": {"name": "set_alarm", "description": "Set an alarm that rings at a time of day.", "parameters": {"type": "object", "properties": {"time": {"type": "string"}, "days": {"type": "array", "items": {"type": "string", "enum": ["monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday", "daily", "weekdays", "weekends"]}, "description": "Repeat on these days. Omit to ring once"}}, "required": ["time"]}}}""",
            """{"type": "function", "function": {"name": "find_files", "description": "Find files by name in the folders the user shared with Hven. Returns numbered matches with their folder.", "parameters": {"type": "object", "properties": {"query": {"type": "string", "description": "Words from the file name"}}, "required": ["query"]}}}""",
            """{"type": "function", "function": {"name": "read_file", "description": "Read the start of a .txt or .md file found by find_files.", "parameters": {"type": "object", "properties": {"id": {"type": "integer", "description": "The number find_files gave the file"}}, "required": ["id"]}}}""",
        )
        assertEquals(expected, sample.map(Qwen35::json))
    }

    // A whole chat as Hven builds it, piece by piece, against the template's rendering of the same chat:
    // system turn, a message, the model's call, the tool result, the model's answer, a second message.
    @Test
    fun gemmaChatMatchesTemplate() {
        val first = Gemma4.turn("find my tax return", isFirstTurn = true, now)
        val result = Gemma4.toolResponse("find_files", "1: Tax return 2025.txt (Documents/Taxes/)", isLast = false)
        val second = Gemma4.turn("thanks", isFirstTurn = false, now)
        val built = "<bos>" + Gemma4.systemTurn(sample) +
            first.before + first.userText + first.after +
            "<|tool_call>call:find_files{query:<|\"|>tax return<|\"|>}<tool_call|>" +
            result.before + result.userText + result.after +
            "It's in Documents/Taxes." +
            second.before + second.userText + second.after
        val rendered = "<bos><|turn>system\nSYSTEM" +
            "<|tool>declaration:set_timer{description:<|\"|>Start a countdown timer for a duration.<|\"|>,parameters:{properties:{duration:{description:<|\"|>e.g. 1h30m or 45s<|\"|>,type:<|\"|>STRING<|\"|>},label:{description:<|\"|>What it is for, if the user says it<|\"|>,type:<|\"|>STRING<|\"|>}},required:[<|\"|>duration<|\"|>],type:<|\"|>OBJECT<|\"|>}}<tool|>" +
            "<|tool>declaration:set_alarm{description:<|\"|>Set an alarm that rings at a time of day.<|\"|>,parameters:{properties:{days:{description:<|\"|>Repeat on these days. Omit to ring once<|\"|>,items:{enum:[<|\"|>monday<|\"|>,<|\"|>tuesday<|\"|>,<|\"|>wednesday<|\"|>,<|\"|>thursday<|\"|>,<|\"|>friday<|\"|>,<|\"|>saturday<|\"|>,<|\"|>sunday<|\"|>,<|\"|>daily<|\"|>,<|\"|>weekdays<|\"|>,<|\"|>weekends<|\"|>],type:<|\"|>STRING<|\"|>},type:<|\"|>ARRAY<|\"|>},time:{type:<|\"|>STRING<|\"|>}},required:[<|\"|>time<|\"|>],type:<|\"|>OBJECT<|\"|>}}<tool|>" +
            "<|tool>declaration:find_files{description:<|\"|>Find files by name in the folders the user shared with Hven. Returns numbered matches with their folder.<|\"|>,parameters:{properties:{query:{description:<|\"|>Words from the file name<|\"|>,type:<|\"|>STRING<|\"|>}},required:[<|\"|>query<|\"|>],type:<|\"|>OBJECT<|\"|>}}<tool|>" +
            "<|tool>declaration:read_file{description:<|\"|>Read the start of a .txt or .md file found by find_files.<|\"|>,parameters:{properties:{id:{description:<|\"|>The number find_files gave the file<|\"|>,type:<|\"|>INTEGER<|\"|>}},required:[<|\"|>id<|\"|>],type:<|\"|>OBJECT<|\"|>}}<tool|><turn|>\n" +
            "<|turn>user\nDATES\n\nfind my tax return<turn|>\n<|turn>model\n<|tool_call>call:find_files{query:<|\"|>tax return<|\"|>}<tool_call|><|tool_response>response:find_files{value:<|\"|>1: Tax return 2025.txt (Documents/Taxes/)<|\"|>}<tool_response|>It's in Documents/Taxes.<turn|>\n" +
            "<|turn>user\nDATES\n\nthanks<turn|>\n<|turn>model\n"
        val expected = rendered.replace("SYSTEM", ModelConfig.SYSTEM_PROMPT).replace("DATES", "Now: Wednesday 2026-12-02 10:00")
        assertEquals(expected, built)
    }

    @Test
    fun gemmaCallIsParsed() {
        val call = Gemma4.format.parse(
            "<|tool_call>call:add_event{date:<|\"|>this friday<|\"|>,duration:<|\"|>30m<|\"|>," +
                "start:<|\"|>10am<|\"|>,title:<|\"|>Dentist, Dr. Rossi: checkup<|\"|>}<tool_call|>",
            tools,
        )!!
        assertEquals("add_event", call.name)
        assertEquals(
            mapOf("date" to "this friday", "duration" to "30m", "start" to "10am", "title" to "Dentist, Dr. Rossi: checkup"),
            call.args.mapValues { it.value.jsonPrimitive.content },
        )
    }

    // LFM2.5 prints exactly the template's chat (the template drops earlier reasoning, and Hven's answers here have
    // none). Thinking off prints the same chat: it only bans the two think tokens.
    @Test
    fun lfmChatMatchesTemplate() {
        val lfm = Lfm25(thinking = true)
        val first = lfm.turn("find my tax return", isFirstTurn = true, now)
        val result = lfm.toolResponse("find_files", "1: Tax return 2025.txt (Documents/Taxes/)", isLast = false)
        val second = lfm.turn("thanks", isFirstTurn = false, now)
        val built = "<|startoftext|>" + lfm.systemTurn(sample) +
            first.before + first.userText + first.after +
            "<|tool_call_start|>[find_files(query='tax return')]<|tool_call_end|>" +
            result.before + result.userText + result.after +
            "It's in Documents/Taxes." +
            second.before + second.userText + second.after
        val rendered = "<|startoftext|><|im_start|>system\nSYSTEM\nList of tools: [{\"name\": \"set_timer\", \"description\": \"Start a countdown timer for a duration.\", \"parameters\": {\"type\": \"object\", \"properties\": {\"duration\": {\"type\": \"string\", \"description\": \"e.g. 1h30m or 45s\"}, \"label\": {\"type\": \"string\", \"maxLength\": 50, \"description\": \"What it is for, if the user says it\"}}, \"required\": [\"duration\"]}}, {\"name\": \"set_alarm\", \"description\": \"Set an alarm that rings at a time of day.\", \"parameters\": {\"type\": \"object\", \"properties\": {\"time\": {\"type\": \"string\"}, \"days\": {\"type\": \"array\", \"items\": {\"type\": \"string\", \"enum\": [\"monday\", \"tuesday\", \"wednesday\", \"thursday\", \"friday\", \"saturday\", \"sunday\", \"daily\", \"weekdays\", \"weekends\"]}, \"description\": \"Repeat on these days. Omit to ring once\"}}, \"required\": [\"time\"]}}, {\"name\": \"find_files\", \"description\": \"Find files by name in the folders the user shared with Hven. Returns numbered matches with their folder.\", \"parameters\": {\"type\": \"object\", \"properties\": {\"query\": {\"type\": \"string\", \"description\": \"Words from the file name\"}}, \"required\": [\"query\"]}}, {\"name\": \"read_file\", \"description\": \"Read the start of a .txt or .md file found by find_files.\", \"parameters\": {\"type\": \"object\", \"properties\": {\"id\": {\"type\": \"integer\", \"description\": \"The number find_files gave the file\"}}, \"required\": [\"id\"]}}]<|im_end|>\n" +
            "<|im_start|>user\nDATES\n\nfind my tax return<|im_end|>\n<|im_start|>assistant\n<|tool_call_start|>[find_files(query='tax return')]<|tool_call_end|><|im_end|>\n<|im_start|>tool\n1: Tax return 2025.txt (Documents/Taxes/)<|im_end|>\n<|im_start|>assistant\nIt's in Documents/Taxes.<|im_end|>\n<|im_start|>user\nDATES\n\nthanks<|im_end|>\n<|im_start|>assistant\n"
        val expected = rendered.replace("SYSTEM", ModelConfig.SYSTEM_PROMPT).replace("DATES", "Now: Wednesday 2026-12-02 10:00")
        assertEquals(expected, built)
    }

    @Test
    fun lfmCallIsParsed() {
        val call = Lfm25(thinking = false).format.parse(
            "<think>The user wants an event.</think><|tool_call_start|>[add_event(title=\"Dentist, Dr. Rossi: checkup\", " +
                "date='this friday', start=\"10am\", duration='30m')]<|tool_call_end|>",
            tools,
        )!!
        assertEquals("add_event", call.name)
        assertEquals(
            mapOf("title" to "Dentist, Dr. Rossi: checkup", "date" to "this friday", "start" to "10am", "duration" to "30m"),
            call.args.mapValues { it.value.jsonPrimitive.content },
        )
    }

    // LFM must keep quoted punctuation intact and never interpret service codes as numbers.
    @Test
    fun messageDraft() {
        val text = """<|tool_call_start|>[draft_message(number="+1 (202) 555-0142", text="I'm late, sorry!", app="sms")]<|tool_call_end|>"""
        val call = CallFormat.LFM.parse(text, tools)!!
        assertEquals("I'm late, sorry!", call.args.text("text"))
        assertEquals("+12025550142", phoneNumber(call.args.text("number")))
        assertEquals(null, phoneNumber("*123#"))
        assertEquals(null, phoneNumber("Marco"))
        assertEquals(null, CallFormat.LFM.parse(text.replace("sms", "unknown"), tools))
    }

    // List names match loosely.
    @Test
    fun listNames() = assertEquals(listOf("todo", "todo", "shopping"), listOf("To-do", "todo list", "Shopping List").map(::listKey))

    // Only edit_reminder takes an empty list, in every format: it stops a reminder from repeating.
    @Test
    fun emptyDaysStopRepeating() {
        fun calls(tool: String, id: String) = mapOf(
            CallFormat.QWEN to "<tool_call>\n<function=$tool>\n<parameter=$id>\n3\n</parameter>\n<parameter=days>\n[]\n</parameter>\n</function>\n</tool_call>",
            CallFormat.LFM to "<|tool_call_start|>[$tool($id=3, days=[])]<|tool_call_end|>",
            CallFormat.GEMMA to "<|tool_call>call:$tool{days:[],$id:3}<tool_call|>",
        )
        for ((format, text) in calls("edit_reminder", "id")) assertEquals(emptySet<Any>(), weekdays(format.parse(text, tools)!!.args))
        for ((format, text) in calls("add_reminder", "text")) assertEquals(null, format.parse(text, tools))
    }

    @Test
    fun timerCalls() {
        fun calls(name: String, qwen: String, lfm: String, gemma: String) = mapOf(
            CallFormat.QWEN to "<tool_call>\n<function=$name>\n$qwen</function>\n</tool_call>",
            CallFormat.LFM to "<|tool_call_start|>[$name($lfm)]<|tool_call_end|>",
            CallFormat.GEMMA to "<|tool_call>call:$name{$gemma}<tool_call|>",
        )
        val labelled = calls("set_timer", "<parameter=duration>\n1h30m\n</parameter>\n<parameter=label>\npasta\n</parameter>\n",
            "duration='1h30m', label='pasta'", "duration:<|\"|>1h30m<|\"|>,label:<|\"|>pasta<|\"|>")
        for ((format, text) in labelled) {
            assertEquals("pasta", format.parse(text, tools)!!.args.text("label"))
            assertEquals("1h30m", format.parse(text, tools)!!.args.text("duration"))
        }
        // A label alone isn't a timer.
        val labelOnly = calls("set_timer", "<parameter=label>\npasta\n</parameter>\n", "label='pasta'", "label:<|\"|>pasta<|\"|>")
        for ((format, text) in labelOnly) assertEquals(null, format.parse(text, tools))
        for (name in listOf("stop_ringing_timers", "show_timers")) for ((format, text) in calls(name, "", "", "")) {
            assertEquals(name, format.parse(text, tools)!!.name)
        }
    }

    // One choice can stand without brackets. Other lists can't.
    @Test
    fun oneChoiceForAList() {
        val qwen = "<tool_call>\n<function=set_alarm>\n<parameter=time>\n7am\n</parameter>\n<parameter=days>\nweekdays\n</parameter>\n</function>\n</tool_call>"
        val calls = mapOf(CallFormat.QWEN to qwen, CallFormat.LFM to "<|tool_call_start|>[set_alarm(time='7am', days='weekdays')]<|tool_call_end|>",
            CallFormat.GEMMA to "<|tool_call>call:set_alarm{days:<|\"|>weekdays<|\"|>,time:<|\"|>7am<|\"|>}<tool_call|>")
        for ((format, text) in calls) {
            assertEquals(5, weekdays(format.parse(text, tools)!!.args)!!.size)
            assertEquals(null, format.parse(text.replace("weekdays", "someday"), tools))
        }
        assertEquals(null, CallFormat.LFM.parse("<|tool_call_start|>[delete_notes(ids=3)]<|tool_call_end|>", tools))
    }

    // Only edit_events takes an empty text: it removes the location.
    @Test
    fun emptyLocationRemovesIt() {
        val qwen = "<tool_call>\n<function=edit_events>\n<parameter=ids>\n[3]\n</parameter>\n<parameter=location>\n\n</parameter>\n</function>\n</tool_call>"
        val calls = mapOf(CallFormat.QWEN to qwen, CallFormat.LFM to "<|tool_call_start|>[edit_events(ids=[3], location='')]<|tool_call_end|>",
            CallFormat.GEMMA to "<|tool_call>call:edit_events{ids:[3],location:<|\"|><|\"|>}<tool_call|>")
        for ((format, text) in calls) {
            assertEquals("", format.parse(text, tools)!!.args.text("location"))
            assertEquals(null, format.parse(text.replace("location", "title"), tools))
        }
    }

    // phone_status has no parameters. Gemma's template then leaves the properties out.
    @Test
    fun toolWithoutParameters() {
        val calls = mapOf(CallFormat.QWEN to "<tool_call>\n<function=phone_status>\n</function>\n</tool_call>",
            CallFormat.LFM to "<|tool_call_start|>[phone_status()]<|tool_call_end|>", CallFormat.GEMMA to "<|tool_call>call:phone_status{}<tool_call|>")
        for ((format, text) in calls) assertEquals("phone_status", format.parse(text, tools)?.name)
        val declaration = Gemma4.declaration(tools.first { it.name == "phone_status" })
        assertEquals("parameters:{type:<|\"|>OBJECT<|\"|>}}", declaration.substringAfter("<|\"|>,"))
    }

    // Calls use the same typed arguments across models. Partial calls cannot dispatch.
    @Test
    fun typedCalls() {
        val catalog = Tool.load("""[{"name":"test","parameters":{"properties":{
            "ids":{"type":"array","items":{"type":"integer"}},"on":{"type":"boolean"},"x":{"type":"number"}
        },"required":["ids","on","x"]},"hven":{"kind":"action"}}]""")
        val examples = mapOf(
            CallFormat.QWEN to "<tool_call>\n<function=test>\n<parameter=ids>\n[2, 3]\n</parameter>\n" +
                "<parameter=on>\ntrue\n</parameter>\n<parameter=x>\n-1.5\n</parameter>\n</function>\n</tool_call>",
            CallFormat.LFM to "<|tool_call_start|>[test(ids=[2, 3], on=true, x=-1.5)]<|tool_call_end|>",
            CallFormat.GEMMA to "<|tool_call>call:test{ids:[2,3],on:true,x:-1.5}<tool_call|>",
        )
        for ((format, text) in examples) {
            assertEquals("""{"ids":[2,3],"on":true,"x":-1.5}""", format.parse(text, catalog)!!.args.toString())
            assertEquals(null, format.parse(text.dropLast(1), catalog))
            assertEquals(null, format.parse(text, tools))
        }
    }
}
