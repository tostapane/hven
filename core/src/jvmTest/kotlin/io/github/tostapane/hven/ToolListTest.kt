// The tool lists under comparison: they must say the same about every tool, and differ only where the experiment says so.
package io.github.tostapane.hven

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolListTest {
    private val tools = Tool.load(resource("tools.json"))
    private val bike = "\n\nUser: I finally fixed my bike!\nAssistant: Nice! What was wrong with it?\n"

    private fun system(prompt: PromptVariant, thinking: Boolean = false): String {
        ModelConfig.prompt = prompt
        return Lfm25(thinking).systemTurn(tools)
    }

    // The part after the heading.
    private fun list(prompt: PromptVariant) = system(prompt).substringAfter("\nList of tools:").removeSuffix("<|im_end|>\n").trim()

    @After fun reset() { ModelConfig.prompt = PromptVariant.A }

    // What Hven and the baseline send hasn't moved by a byte.
    @Test
    fun theOldPromptsAreUnchanged() {
        for (prompt in PromptVariant.entries.filter { it.toolList == ToolList.NATIVE }) {
            val expected = "<|im_start|>system\n" + prompt.system + "\nList of tools: [" + tools.joinToString(", ") { promptJson(it.schema) } + "]<|im_end|>\n"
            assertEquals(expected, system(prompt))
        }
    }

    // Names, arguments, optional marks, types and choices, read back from each list and compared with the catalog.
    @Test
    fun everyListHasTheSameTools() {
        val catalog = tools.map { tool ->
            tool.name to tool.properties.map { (name, value) ->
                val schema = value.jsonObject
                val one = schema["items"]?.jsonObject ?: schema
                val choices = one["enum"]?.jsonArray?.joinToString("|") { it.jsonPrimitive.content }
                val type = choices ?: one.text("type")
                name + (if (name in tool.required) "" else "?") + ": " + if (one === schema) type else if (choices == null) "$type[]" else "($type)[]"
            }
        }
        fun signatures(lines: List<String>) = lines.map { it.substringBefore("(") to it.substringAfter("(").removeSuffix(")").split(", ").filter(String::isNotEmpty) }
        assertEquals(catalog, signatures(list(PromptVariant.F).lines()))
        assertEquals(catalog, signatures(list(PromptVariant.G).lines().map { it.substringBefore(" # ") }))
        assertEquals(tools.map { toolComments[it.name] }, list(PromptVariant.G).lines().map { it.substringAfter(" # ") })
    }

    // G is F with comments, and I is G with the example before the list. Thinking doesn't change the prompt.
    @Test
    fun theVariantsDifferOnlyWhereTheyShould() {
        val (f, g, i) = listOf(PromptVariant.F, PromptVariant.G, PromptVariant.I).map { system(it) }
        assertEquals(f, g.lines().joinToString("\n") { it.substringBefore(" # ") + if (" # " in it && it.endsWith("<|im_end|>")) "<|im_end|>" else "" })
        assertEquals(2, i.split(bike).size)
        assertEquals(g, i.replace(bike, ""))
        assertTrue(i.startsWith("<|im_start|>system\n" + PromptVariant.B.system + bike + "\nList of tools:"))
        for (prompt in PromptVariant.entries.filter { it.toolList != ToolList.NATIVE }) {
            assertTrue(prompt.system.startsWith(PromptVariant.B.system))
            assertEquals("", prompt.timeLine(java.time.LocalDateTime.of(2026, 12, 2, 10, 0)))
            assertEquals(system(prompt), system(prompt, thinking = true))
        }
    }

    @Test
    fun commentsAreShort() {
        assertEquals(tools.map { it.name }, toolComments.keys.toList())
        for ((name, comment) in toolComments) {
            assertTrue("$name: $comment", comment.split(" ").size in 5..8 && comment.endsWith(".") && comment.none { it.isDigit() || it == '"' })
        }
    }
}
