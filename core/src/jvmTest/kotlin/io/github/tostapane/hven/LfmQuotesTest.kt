// LFM calls with apostrophes, read by the parser. inference/grammar_test.cpp checks the same cases (lfm-quotes.tsv)
// against lfm25.gbnf, so the grammar and the parser agree on which calls run and where each argument ends. The last two
// tests are calls the grammar accepts and only the parser refuses.
package io.github.tostapane.hven

import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LfmQuotesTest {
    private val tools = Tool.load(resource("tools.json"))

    private fun parse(call: String) = CallFormat.LFM.parse("<|tool_call_start|>[$call]<|tool_call_end|>", tools)

    // Each line: the arguments as JSON, or "-" for a call that must not run, a tab, then the model's call.
    @Test
    fun apostrophes() {
        val lines = checkNotNull(javaClass.getResource("/lfm-quotes.tsv")).readText().lines().filter { it.isNotEmpty() }
        for (line in lines) {
            val (expected, call) = line.split("\t", limit = 2)
            assertEquals(call, expected, CallFormat.LFM.parse(call, tools)?.args?.toString() ?: "-")
        }
    }

    // A missing or spaced comma: the grammar reads one long value, the parser refuses the whole call. Written right,
    // the same calls are in lfm-quotes.tsv.
    @Test
    fun missingComma() {
        for (call in listOf("draft_message(to='Mum', text='I'll call' app='whatsapp')",
                            "draft_message(to='Mum', text='I'll call' app = 'whatsapp')",
                            "draft_message(to='Mum', text='I'll call' , app='whatsapp')",
                            "edit_reminder(reminder='Dentist', text='Pay' when='tomorrow')",
                            "add_to_list(list='shopping', items=['eggs' 'milk'])",
                            "add_to_list(list='shopping', items=['eggs' ,'milk'])")) {
            assertNull(call, parse(call))
        }
    }

    // add_note.text has maxLength 500, in characters. In single quotes the grammar lets 501 through ('l counts once there,
    // and so does a final apostrophe); the parser refuses them whole and never cuts.
    @Test
    fun noteLength() {
        val values = listOf("I'll " + "a".repeat(495) to true, "I'll " + "a".repeat(496) to false, "a".repeat(499) + "'" to true,
            "a".repeat(500) + "'" to false, "\uD83D\uDE00" + "a".repeat(499) to true, "\uD83D\uDE00" + "a".repeat(500) to false)
        for ((value, fits) in values) for (quote in listOf("'", "\"")) {
            val text = parse("add_note(text=$quote$value$quote)")?.args?.get("text")?.jsonPrimitive?.content
            assertEquals("$quote ${value.length}", if (fits) value else null, text)
        }
    }
}
