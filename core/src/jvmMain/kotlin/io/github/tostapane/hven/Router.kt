// Tool routing, an experiment on unwanted actions and tool confusion (documentation/CURRENT.md): which tools the model
// can call during one user message. Selectors are zero-argument calls, from tool_groups.json, that show tools. They
// never reach the phone. The router keeps no state: the agent keeps what was chosen, and forgets it at every message.
package io.github.tostapane.hven

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// DIRECT: every tool, as before. GROUPED: ten selectors, each showing one group in place of the last.
// GATEWAY: one selector, use_tools(), that shows every tool.
enum class ToolRouting { DIRECT, GROUPED, GATEWAY }

// What the model reads when it selects the group already shown.
const val ALREADY_SHOWN = "These tools are already available: call one of them, or answer the user."

class Router(val routing: ToolRouting, private val catalog: List<Tool>, groupsText: String = resource("tool_groups.json")) {
    private val file = Json.parseToJsonElement(groupsText).jsonObject
    private val gateway = selector(file.getValue("gateway").jsonObject)
    private val groups = file.getValue("groups").jsonArray.map { it.jsonObject }.associate { group ->
        selector(group) to group.getValue("tools").jsonArray.map { name -> catalog.single { it.name == name.jsonPrimitive.content } }
    }

    // The selectors of this mode.
    val selectors = when (routing) {
        ToolRouting.DIRECT -> emptyList()
        ToolRouting.GROUPED -> groups.keys.toList()
        ToolRouting.GATEWAY -> listOf(gateway)
    }

    init {
        val names = catalog.map { it.name } + groups.keys.map { it.name } + gateway.name
        require(groups.values.flatten().sortedBy { it.name } == catalog.sortedBy { it.name } && names.toSet().size == names.size) {
            "Every tool must be in exactly one group of tool_groups.json, and a selector can't share a name."
        }
    }

    // What the system turn lists.
    val menu get() = if (routing == ToolRouting.DIRECT) catalog else selectors

    // What can be called once `chosen` was selected in this message, or before any selection (null).
    fun available(chosen: Tool?): List<Tool> = when (routing) {
        ToolRouting.DIRECT -> catalog
        ToolRouting.GROUPED -> selectors + groups[chosen].orEmpty()
        ToolRouting.GATEWAY -> if (chosen == null) selectors else catalog
    }

    // Whether the tool is a selector of any mode.
    fun isSelector(tool: Tool) = tool == gateway || tool in groups

    // Any tool or selector by name, available or not.
    fun find(name: String) = (catalog + groups.keys + gateway).find { it.name == name }

    // The tools that selecting `selector` shows.
    fun shows(selector: Tool) = if (selector == gateway) catalog else groups.getValue(selector)

    // The result of selecting `selector` after `chosen`. definitions: the tools as the model's system turn shows them.
    fun select(selector: Tool, chosen: Tool?, definitions: (List<Tool>) -> String): ToolResult.Finished {
        if (selector == chosen) return ToolResult.Error(ALREADY_SHOWN)
        val replaces = if (routing == ToolRouting.GROUPED) " Selecting another group replaces them." else ""
        return ToolResult.Success("These tools are available until the user's next message.$replaces\n" + definitions(shows(selector)))
    }

    companion object {
        // The model's grammar, allowing only these tools: its rule "calls" is rewritten (scripts/grammar.py).
        fun grammar(base: String, tools: List<Tool>): String {
            val lines = base.lines()
            require(lines.count { it.startsWith("calls ::= ") } == 1) { "The grammar has no single rule \"calls\"." }
            val calls = "calls ::= " + tools.joinToString(" | ") { it.name.replace('_', '-') }
            return lines.joinToString("\n") { if (it.startsWith("calls ::= ")) calls else it }
        }

        // A selector as a tool: its name, its description and no arguments.
        private fun selector(source: JsonObject) = Tool(Json.parseToJsonElement(
            """{"name": ${source.getValue("name")}, "description": ${source.getValue("description")}, """ +
                """"parameters": {"type": "object", "properties": {}, "required": []}, "hven": {"kind": "read"}}""").jsonObject)
    }
}
