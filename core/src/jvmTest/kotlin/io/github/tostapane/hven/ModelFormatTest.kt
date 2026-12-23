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
    private val tools = Tool.load(resource("tools.json"))
    private val sample = tools.filter { it.name in setOf("set_timer", "set_alarm", "find_files", "read_file") }
    private val now = LocalDateTime.of(2026, 12, 2, 10, 0)

    @Test
    fun qwenToolLinesAreUnchanged() {
        val expected = listOf(
            """{"type": "function", "function": {"name": "set_timer", "description": "Start a countdown in the clock app, e.g. for cooking. To be reminded of something, use add_reminder.", "parameters": {"type": "object", "properties": {"duration": {"type": "string", "description": "e.g. 1h30m or 45s"}, "label": {"type": "string", "maxLength": 50, "description": "What it is for, if the user says it"}}, "required": ["duration"]}}}""",
            """{"type": "function", "function": {"name": "set_alarm", "description": "Set an alarm in the clock app, less than 24 hours ahead. Ask if the time is missing.", "parameters": {"type": "object", "properties": {"when": {"type": "string", "description": "e.g. 7am or in 75 minutes"}, "days": {"type": "array", "items": {"type": "string", "enum": ["monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday", "daily", "weekdays", "weekends"]}, "description": "Repeat on these days. Omit to ring once"}}, "required": ["when"]}}}""",
            """{"type": "function", "function": {"name": "find_files", "description": "Find the user's own files, such as bills and documents, by name in the folders shared with Hven. Returns ids such as #2.", "parameters": {"type": "object", "properties": {"query": {"type": "string", "description": "Words from the file name"}}, "required": ["query"]}}}""",
            """{"type": "function", "function": {"name": "read_file", "description": "Read the start of one of the user's .txt or .md files, such as a bill.", "parameters": {"type": "object", "properties": {"file": {"type": "string", "description": "Words from its name, or its id such as #3"}}, "required": ["file"]}}}""",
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
            "<|tool>declaration:set_timer{description:<|\"|>Start a countdown in the clock app, e.g. for cooking. To be reminded of something, use add_reminder.<|\"|>,parameters:{properties:{duration:{description:<|\"|>e.g. 1h30m or 45s<|\"|>,type:<|\"|>STRING<|\"|>},label:{description:<|\"|>What it is for, if the user says it<|\"|>,type:<|\"|>STRING<|\"|>}},required:[<|\"|>duration<|\"|>],type:<|\"|>OBJECT<|\"|>}}<tool|>" +
            "<|tool>declaration:set_alarm{description:<|\"|>Set an alarm in the clock app, less than 24 hours ahead. Ask if the time is missing.<|\"|>,parameters:{properties:{days:{description:<|\"|>Repeat on these days. Omit to ring once<|\"|>,items:{enum:[<|\"|>monday<|\"|>,<|\"|>tuesday<|\"|>,<|\"|>wednesday<|\"|>,<|\"|>thursday<|\"|>,<|\"|>friday<|\"|>,<|\"|>saturday<|\"|>,<|\"|>sunday<|\"|>,<|\"|>daily<|\"|>,<|\"|>weekdays<|\"|>,<|\"|>weekends<|\"|>],type:<|\"|>STRING<|\"|>},type:<|\"|>ARRAY<|\"|>},when:{description:<|\"|>e.g. 7am or in 75 minutes<|\"|>,type:<|\"|>STRING<|\"|>}},required:[<|\"|>when<|\"|>],type:<|\"|>OBJECT<|\"|>}}<tool|>" +
            "<|tool>declaration:find_files{description:<|\"|>Find the user's own files, such as bills and documents, by name in the folders shared with Hven. Returns ids such as #2.<|\"|>,parameters:{properties:{query:{description:<|\"|>Words from the file name<|\"|>,type:<|\"|>STRING<|\"|>}},required:[<|\"|>query<|\"|>],type:<|\"|>OBJECT<|\"|>}}<tool|>" +
            "<|tool>declaration:read_file{description:<|\"|>Read the start of one of the user's .txt or .md files, such as a bill.<|\"|>,parameters:{properties:{file:{description:<|\"|>Words from its name, or its id such as #3<|\"|>,type:<|\"|>STRING<|\"|>}},required:[<|\"|>file<|\"|>],type:<|\"|>OBJECT<|\"|>}}<tool|><turn|>\n" +
            "<|turn>user\nDATES\n\nfind my tax return<turn|>\n<|turn>model\n<|tool_call>call:find_files{query:<|\"|>tax return<|\"|>}<tool_call|><|tool_response>response:find_files{value:<|\"|>1: Tax return 2025.txt (Documents/Taxes/)<|\"|>}<tool_response|>It's in Documents/Taxes.<turn|>\n" +
            "<|turn>user\nDATES\n\nthanks<turn|>\n<|turn>model\n"
        val expected = rendered.replace("SYSTEM", PromptVariant.A.system).replace("DATES", "Now: Wednesday 2026-12-02 10:00")
        assertEquals(expected, built)
    }

    @Test
    fun gemmaCallIsParsed() {
        val call = Gemma4.format.parse(
            "<|tool_call>call:add_event{duration:<|\"|>30m<|\"|>,title:<|\"|>Dentist, Dr. Rossi: checkup<|\"|>," +
                "when:<|\"|>this friday 10am<|\"|>}<tool_call|>",
            tools,
        )!!
        assertEquals("add_event", call.name)
        assertEquals(
            mapOf("duration" to "30m", "title" to "Dentist, Dr. Rossi: checkup", "when" to "this friday 10am"),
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
        val rendered = "<|startoftext|><|im_start|>system\nSYSTEM\nList of tools: [{\"name\": \"set_timer\", \"description\": \"Start a countdown in the clock app, e.g. for cooking. To be reminded of something, use add_reminder.\", \"parameters\": {\"type\": \"object\", \"properties\": {\"duration\": {\"type\": \"string\", \"description\": \"e.g. 1h30m or 45s\"}, \"label\": {\"type\": \"string\", \"maxLength\": 50, \"description\": \"What it is for, if the user says it\"}}, \"required\": [\"duration\"]}}, {\"name\": \"set_alarm\", \"description\": \"Set an alarm in the clock app, less than 24 hours ahead. Ask if the time is missing.\", \"parameters\": {\"type\": \"object\", \"properties\": {\"when\": {\"type\": \"string\", \"description\": \"e.g. 7am or in 75 minutes\"}, \"days\": {\"type\": \"array\", \"items\": {\"type\": \"string\", \"enum\": [\"monday\", \"tuesday\", \"wednesday\", \"thursday\", \"friday\", \"saturday\", \"sunday\", \"daily\", \"weekdays\", \"weekends\"]}, \"description\": \"Repeat on these days. Omit to ring once\"}}, \"required\": [\"when\"]}}, {\"name\": \"find_files\", \"description\": \"Find the user's own files, such as bills and documents, by name in the folders shared with Hven. Returns ids such as #2.\", \"parameters\": {\"type\": \"object\", \"properties\": {\"query\": {\"type\": \"string\", \"description\": \"Words from the file name\"}}, \"required\": [\"query\"]}}, {\"name\": \"read_file\", \"description\": \"Read the start of one of the user's .txt or .md files, such as a bill.\", \"parameters\": {\"type\": \"object\", \"properties\": {\"file\": {\"type\": \"string\", \"description\": \"Words from its name, or its id such as #3\"}}, \"required\": [\"file\"]}}]<|im_end|>\n" +
            "<|im_start|>user\nDATES\n\nfind my tax return<|im_end|>\n<|im_start|>assistant\n<|tool_call_start|>[find_files(query='tax return')]<|tool_call_end|><|im_end|>\n<|im_start|>tool\n1: Tax return 2025.txt (Documents/Taxes/)<|im_end|>\n<|im_start|>assistant\nIt's in Documents/Taxes.<|im_end|>\n<|im_start|>user\nDATES\n\nthanks<|im_end|>\n<|im_start|>assistant\n"
        val expected = rendered.replace("SYSTEM", PromptVariant.A.system).replace("DATES", "Now: Wednesday 2026-12-02 10:00")
        assertEquals(expected, built)
    }

    @Test
    fun lfmCallIsParsed() {
        val call = Lfm25(thinking = false).format.parse(
            "<think>The user wants an event.</think><|tool_call_start|>[add_event(title=\"Dentist, Dr. Rossi: checkup\", " +
                "when='this friday 10am', duration='30m')]<|tool_call_end|>",
            tools,
        )!!
        assertEquals("add_event", call.name)
        assertEquals(
            mapOf("title" to "Dentist, Dr. Rossi: checkup", "when" to "this friday 10am", "duration" to "30m"),
            call.args.mapValues { it.value.jsonPrimitive.content },
        )
    }

    // LFM must keep quoted punctuation intact and never interpret service codes as numbers.
    @Test
    fun messageDraft() {
        val text = """<|tool_call_start|>[draft_message(to="+1 (202) 555-0142", text="I'm late, sorry!", app="sms")]<|tool_call_end|>"""
        val call = CallFormat.LFM.parse(text, tools)!!
        assertEquals("I'm late, sorry!", call.args.text("text"))
        assertEquals("+1 (202) 555-0142", call.args.text("to"))
        assertEquals(null, CallFormat.LFM.parse(text.replace("sms", "unknown"), tools))
    }

    // Only edit_reminder takes an empty list, in every format: it stops a reminder from repeating.
    @Test
    fun emptyDaysStopRepeating() {
        fun calls(tool: String, first: String) = mapOf(
            CallFormat.QWEN to "<tool_call>\n<function=$tool>\n<parameter=$first>\ngym\n</parameter>\n<parameter=when>\n9am\n</parameter>\n" +
                "<parameter=days>\n[]\n</parameter>\n</function>\n</tool_call>",
            CallFormat.LFM to "<|tool_call_start|>[$tool($first='gym', when='9am', days=[])]<|tool_call_end|>",
            CallFormat.GEMMA to "<|tool_call>call:$tool{days:[],$first:<|\"|>gym<|\"|>,when:<|\"|>9am<|\"|>}<tool_call|>",
        )
        for ((format, text) in calls("edit_reminder", "reminder")) assertEquals(emptySet<Any>(), weekdays(format.parse(text, tools)!!.args))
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
        val qwen = "<tool_call>\n<function=set_alarm>\n<parameter=when>\n7am\n</parameter>\n<parameter=days>\nweekdays\n</parameter>\n</function>\n</tool_call>"
        val calls = mapOf(CallFormat.QWEN to qwen, CallFormat.LFM to "<|tool_call_start|>[set_alarm(when='7am', days='weekdays')]<|tool_call_end|>",
            CallFormat.GEMMA to "<|tool_call>call:set_alarm{days:<|\"|>weekdays<|\"|>,when:<|\"|>7am<|\"|>}<tool_call|>")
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

    // These have no parameters. Gemma's template then leaves the properties out.
    @Test
    fun toolWithoutParameters() {
        for (name in listOf("phone_status", "current_datetime")) {
            val calls = mapOf(CallFormat.QWEN to "<tool_call>\n<function=$name>\n</function>\n</tool_call>",
                CallFormat.LFM to "<|tool_call_start|>[$name()]<|tool_call_end|>", CallFormat.GEMMA to "<|tool_call>call:$name{}<tool_call|>")
            for ((format, text) in calls) assertEquals(name, format.parse(text, tools)?.name)
            val declaration = Gemma4.declaration(tools.first { it.name == name })
            assertEquals("parameters:{type:<|\"|>OBJECT<|\"|>}}", declaration.substringAfter("<|\"|>,"))
        }
    }

    // Example chats, as Qwen's and Liquid's templates render them (jinja2, 2026-12-22; Hven's memory also keeps Qwen's empty reasoning).
    @Test
    fun exampleChats() {
        val shown = CallFormat.LFM.parse("<|tool_call_start|>[show_list(list='packing')]<|tool_call_end|>", tools)
        val examples = listOf(Example("what else do I pack", "Socks.", shown, "packing: socks"), Example("nice day", "It is!"))
        val think = "<think>\n\n</think>\n\n"
        try {
            ModelConfig.prompt = PromptVariant.B
            assertEquals("<|im_start|>user\nwhat else do I pack<|im_end|>\n<|im_start|>assistant\n$think<tool_call>\n<function=show_list>\n<parameter=list>\npacking\n" +
                "</parameter>\n</function>\n</tool_call><|im_end|>\n<|im_start|>user\n<tool_response>\npacking: socks\n</tool_response><|im_end|>\n<|im_start|>assistant\n" +
                "${think}Socks.<|im_end|>\n<|im_start|>user\nnice day<|im_end|>\n<|im_start|>assistant\n${think}It is!<|im_end|>\n", Qwen35.write(examples))
            assertEquals("<|im_start|>user\nwhat else do I pack<|im_end|>\n<|im_start|>assistant\n<|tool_call_start|>[show_list(list='packing')]<|tool_call_end|><|im_end|>\n" +
                "<|im_start|>tool\npacking: socks<|im_end|>\n<|im_start|>assistant\nSocks.<|im_end|>\n<|im_start|>user\nnice day<|im_end|>\n" +
                "<|im_start|>assistant\nIt is!<|im_end|>\n", Lfm25(thinking = true).write(examples))
        } finally {
            ModelConfig.prompt = PromptVariant.A
        }
    }

    // A call written as the model writes it reads back as the same call, with every kind of argument.
    @Test
    fun writtenCallsReadBack() {
        for (text in listOf("read_notifications()", "add_to_list(list='picnic', items=['limes', 'ice'])", "volume(percent=30)", "add_note(text='I'll call')")) {
            val call = CallFormat.LFM.parse("<|tool_call_start|>[$text]<|tool_call_end|>", tools)!!
            for (config in listOf(Qwen35, Lfm25(thinking = true))) assertEquals(call, config.format.parse(config.write(call), tools))
        }
    }
}
