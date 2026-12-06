// Checks that each model's chat format matches its official chat template, character for character.
// Expected strings: rendered by the templates themselves with jinja2 (Gemma 4: chat_template.jinja of
// google/gemma-4-E2B-it, 2026-07-09; LFM2.5: chat_template.jinja of LiquidAI/LFM2.5-8B-A1B, 2026-12-03),
// or Qwen's tool lines as written by hand from its template before ModelConfig had renderers.
package io.github.tostapane.hven

import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Test

class ModelFormatTest {
    private val now = LocalDateTime.of(2026, 12, 2, 10, 0)

    @Test
    fun qwenToolLinesAreUnchanged() {
        val expected = listOf(
            """{"type": "function", "function": {"name": "set_timer", "description": "Start a countdown timer for a duration.", "parameters": {"type": "object", "properties": {"hours": {"type": "integer"}, "minutes": {"type": "integer"}, "seconds": {"type": "integer"}}, "required": []}}}""",
            """{"type": "function", "function": {"name": "set_alarm", "description": "Set an alarm that rings at a time of day.", "parameters": {"type": "object", "properties": {"hour": {"type": "integer", "description": "0-23"}, "minute": {"type": "integer", "description": "0-59"}}, "required": ["hour", "minute"]}}}""",
            """{"type": "function", "function": {"name": "add_calendar_event", "description": "Add an event to the calendar.", "parameters": {"type": "object", "properties": {"title": {"type": "string"}, "date": {"type": "string", "description": "YYYY-MM-DD"}, "start": {"type": "string", "description": "HH:MM, 24-hour"}, "duration_minutes": {"type": "integer"}}, "required": ["title", "date", "start"]}}}""",
            """{"type": "function", "function": {"name": "find_files", "description": "Find files by name in the folders the user shared with Hven. Returns numbered matches with their folder.", "parameters": {"type": "object", "properties": {"query": {"type": "string", "description": "Words from the file name"}}, "required": ["query"]}}}""",
            """{"type": "function", "function": {"name": "read_file", "description": "Read the start of a .txt or .md file found by find_files.", "parameters": {"type": "object", "properties": {"id": {"type": "integer", "description": "The number find_files gave the file"}}, "required": ["id"]}}}""",
        )
        assertEquals(expected, ModelConfig.TOOLS.map(Qwen35::json))
    }

    // A whole chat as Hven builds it, piece by piece, against the template's rendering of the same chat:
    // system turn, a message, the model's call, the tool result, the model's answer, a second message.
    @Test
    fun gemmaChatMatchesTemplate() {
        val first = Gemma4.turn("find my tax return", isFirstTurn = true, now)
        val result = Gemma4.toolResponse("find_files", "1: Tax return 2025.txt (Documents/Taxes/)", isLast = false)
        val second = Gemma4.turn("thanks", isFirstTurn = false, now)
        val built = "<bos>" + Gemma4.systemTurn +
            first.before + first.userText + first.after +
            "<|tool_call>call:find_files{query:<|\"|>tax return<|\"|>}<tool_call|>" +
            result.before + result.userText + result.after +
            "It's in Documents/Taxes." +
            second.before + second.userText + second.after
        val rendered = "<bos><|turn>system\nSYSTEM" +
            "<|tool>declaration:set_timer{description:<|\"|>Start a countdown timer for a duration.<|\"|>,parameters:{properties:{hours:{type:<|\"|>INTEGER<|\"|>},minutes:{type:<|\"|>INTEGER<|\"|>},seconds:{type:<|\"|>INTEGER<|\"|>}},type:<|\"|>OBJECT<|\"|>}}<tool|>" +
            "<|tool>declaration:set_alarm{description:<|\"|>Set an alarm that rings at a time of day.<|\"|>,parameters:{properties:{hour:{description:<|\"|>0-23<|\"|>,type:<|\"|>INTEGER<|\"|>},minute:{description:<|\"|>0-59<|\"|>,type:<|\"|>INTEGER<|\"|>}},required:[<|\"|>hour<|\"|>,<|\"|>minute<|\"|>],type:<|\"|>OBJECT<|\"|>}}<tool|>" +
            "<|tool>declaration:add_calendar_event{description:<|\"|>Add an event to the calendar.<|\"|>,parameters:{properties:{date:{description:<|\"|>YYYY-MM-DD<|\"|>,type:<|\"|>STRING<|\"|>},duration_minutes:{type:<|\"|>INTEGER<|\"|>},start:{description:<|\"|>HH:MM, 24-hour<|\"|>,type:<|\"|>STRING<|\"|>},title:{type:<|\"|>STRING<|\"|>}},required:[<|\"|>title<|\"|>,<|\"|>date<|\"|>,<|\"|>start<|\"|>],type:<|\"|>OBJECT<|\"|>}}<tool|>" +
            "<|tool>declaration:find_files{description:<|\"|>Find files by name in the folders the user shared with Hven. Returns numbered matches with their folder.<|\"|>,parameters:{properties:{query:{description:<|\"|>Words from the file name<|\"|>,type:<|\"|>STRING<|\"|>}},required:[<|\"|>query<|\"|>],type:<|\"|>OBJECT<|\"|>}}<tool|>" +
            "<|tool>declaration:read_file{description:<|\"|>Read the start of a .txt or .md file found by find_files.<|\"|>,parameters:{properties:{id:{description:<|\"|>The number find_files gave the file<|\"|>,type:<|\"|>INTEGER<|\"|>}},required:[<|\"|>id<|\"|>],type:<|\"|>OBJECT<|\"|>}}<tool|><turn|>\n" +
            "<|turn>user\nDATES\n\nfind my tax return<turn|>\n<|turn>model\n<|tool_call>call:find_files{query:<|\"|>tax return<|\"|>}<tool_call|><|tool_response>response:find_files{value:<|\"|>1: Tax return 2025.txt (Documents/Taxes/)<|\"|>}<tool_response|>It's in Documents/Taxes.<turn|>\n" +
            "<|turn>user\nDATES\n\nthanks<turn|>\n<|turn>model\n"
        val expected = rendered.replace("SYSTEM", ModelConfig.SYSTEM_PROMPT).replace("DATES", ModelConfig.dateList(now))
        assertEquals(expected, built)
    }

    @Test
    fun gemmaCallIsParsed() {
        val call = Gemma4.parseToolCall(
            "<|tool_call>call:add_calendar_event{date:<|\"|>2026-12-04<|\"|>,duration_minutes:30," +
                "start:<|\"|>10:00<|\"|>,title:<|\"|>Dentist, Dr. Rossi: checkup<|\"|>}<tool_call|>"
        )!!
        assertEquals("add_calendar_event", call.name)
        assertEquals(
            mapOf("date" to "2026-12-04", "duration_minutes" to "30", "start" to "10:00", "title" to "Dentist, Dr. Rossi: checkup"),
            call.args,
        )
    }

    // LFM2.5 with thinking on prints exactly the template's chat (the template drops earlier reasoning, and Hven's
    // answers here have none). Thinking off only adds an empty <think></think> after each "assistant" line.
    @Test
    fun lfmChatMatchesTemplate() {
        val lfm = Lfm25(thinking = true)
        val first = lfm.turn("find my tax return", isFirstTurn = true, now)
        val result = lfm.toolResponse("find_files", "1: Tax return 2025.txt (Documents/Taxes/)", isLast = false)
        val second = lfm.turn("thanks", isFirstTurn = false, now)
        val built = "<|startoftext|>" + lfm.systemTurn +
            first.before + first.userText + first.after +
            "<|tool_call_start|>[find_files(query='tax return')]<|tool_call_end|>" +
            result.before + result.userText + result.after +
            "It's in Documents/Taxes." +
            second.before + second.userText + second.after
        val rendered = "<|startoftext|><|im_start|>system\nSYSTEM\nList of tools: [{\"name\": \"set_timer\", \"description\": \"Start a countdown timer for a duration.\", \"parameters\": {\"type\": \"object\", \"properties\": {\"hours\": {\"type\": \"integer\"}, \"minutes\": {\"type\": \"integer\"}, \"seconds\": {\"type\": \"integer\"}}, \"required\": []}}, {\"name\": \"set_alarm\", \"description\": \"Set an alarm that rings at a time of day.\", \"parameters\": {\"type\": \"object\", \"properties\": {\"hour\": {\"type\": \"integer\", \"description\": \"0-23\"}, \"minute\": {\"type\": \"integer\", \"description\": \"0-59\"}}, \"required\": [\"hour\", \"minute\"]}}, {\"name\": \"add_calendar_event\", \"description\": \"Add an event to the calendar.\", \"parameters\": {\"type\": \"object\", \"properties\": {\"title\": {\"type\": \"string\"}, \"date\": {\"type\": \"string\", \"description\": \"YYYY-MM-DD\"}, \"start\": {\"type\": \"string\", \"description\": \"HH:MM, 24-hour\"}, \"duration_minutes\": {\"type\": \"integer\"}}, \"required\": [\"title\", \"date\", \"start\"]}}, {\"name\": \"find_files\", \"description\": \"Find files by name in the folders the user shared with Hven. Returns numbered matches with their folder.\", \"parameters\": {\"type\": \"object\", \"properties\": {\"query\": {\"type\": \"string\", \"description\": \"Words from the file name\"}}, \"required\": [\"query\"]}}, {\"name\": \"read_file\", \"description\": \"Read the start of a .txt or .md file found by find_files.\", \"parameters\": {\"type\": \"object\", \"properties\": {\"id\": {\"type\": \"integer\", \"description\": \"The number find_files gave the file\"}}, \"required\": [\"id\"]}}]<|im_end|>\n" +
            "<|im_start|>user\nDATES\n\nfind my tax return<|im_end|>\n<|im_start|>assistant\n<|tool_call_start|>[find_files(query='tax return')]<|tool_call_end|><|im_end|>\n<|im_start|>tool\n1: Tax return 2025.txt (Documents/Taxes/)<|im_end|>\n<|im_start|>assistant\nIt's in Documents/Taxes.<|im_end|>\n<|im_start|>user\nDATES\n\nthanks<|im_end|>\n<|im_start|>assistant\n"
        val expected = rendered.replace("SYSTEM", ModelConfig.SYSTEM_PROMPT).replace("DATES", ModelConfig.dateList(now))
        assertEquals(expected, built)
    }

    @Test
    fun lfmCallIsParsed() {
        val call = Lfm25(thinking = false).parseToolCall(
            "<think>The user wants an event.</think><|tool_call_start|>[add_calendar_event(title=\"Dentist, Dr. Rossi: checkup\", " +
                "date='2026-12-04', start=\"10:00\", duration_minutes=30)]<|tool_call_end|>"
        )!!
        assertEquals("add_calendar_event", call.name)
        assertEquals(
            mapOf("title" to "Dentist, Dr. Rossi: checkup", "date" to "2026-12-04", "start" to "10:00", "duration_minutes" to "30"),
            call.args,
        )
    }
}
