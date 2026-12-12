// Hven's tool catalog and the common, typed call passed to Android.
// Only the public schema goes into prompts. The hven fields control execution.
package io.github.tostapane.hven

import kotlinx.serialization.json.*

class Tool(source: JsonObject) {
    val schema = JsonObject(source - "hven")
    val name = schema.text("name")
    val parameters = schema.getValue("parameters").jsonObject
    val properties = parameters.getValue("properties").jsonObject
    val required = parameters.getValue("required").jsonArray.map { it.jsonPrimitive.content }
    private val options = source.getValue("hven").jsonObject
    val action = when (options.text("kind")) {
        "read" -> false
        "action" -> true
        else -> error("Unknown tool kind for $name")
    }
    val permissions = options["permissions"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
    val confirm = options["confirm"]?.jsonPrimitive?.boolean ?: false
    private val allowEmpty = options["allowEmpty"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
    val requireOne = options["requireOne"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty() // at least one of these

    // True if an empty list or text means something for this argument: it removes what was there.
    fun canBeEmpty(argument: String) = argument in allowEmpty

    companion object {
        // Preserve declaration order, including the order of optional arguments.
        fun load(text: String) = Json.parseToJsonElement(text).jsonArray.map { Tool(it.jsonObject) }
    }
}

data class ToolCall(val tool: Tool, val args: JsonObject) {
    val name get() = tool.name
}

// Required string fields in the schema.
fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

// Qwen and LFM templates use the spaces produced by Python's json.dumps.
fun promptJson(value: JsonElement): String = when (value) {
    is JsonObject -> value.entries.joinToString(", ", "{", "}") { (k, v) -> "${JsonPrimitive(k)}: ${promptJson(v)}" }
    is JsonArray -> value.joinToString(", ", "[", "]", transform = ::promptJson)
    else -> value.toString()
}

// A complete call in one of the three grammars. Match every argument, including quoted commas and lists.
enum class CallFormat(pattern: String, val quote: String, separator: String) {
    QWEN("""<tool_call>\n<function=(\w+)>\n(.*)</function>\n</tool_call>""", "", ""),
    GEMMA("""<\|tool_call>call:(\w+)\{(.*)\}<tool_call\|>""", "<|\"|>", ":"),
    LFM("""<\|tool_call_start\|>\[(\w+)\((.*)\)\]<\|tool_call_end\|>""", "'", "=");

    private val call = Regex(pattern + "\\s*$", RegexOption.DOT_MATCHES_ALL)
    private val scalar = """(?:<\|"\|>[^<\n]*<\|"\|>|"[^"\n]*"|'[^'\n]*'|-?\d+(?:\.\d+)?|true|false)"""
    private val argument = if (quote.isEmpty()) Regex("""<parameter=(\w+)>\n([^<\n]*)\n</parameter>\n""")
        else Regex("""(\w+)$separator($scalar|\[(?:$scalar(?:, ?$scalar)*)?\])""")
    private val item = Regex(scalar)

    // Only trusted status strings go here. The next user turn supplies the closing marker.
    fun receipt(tool: String, status: String) = when (this) {
        QWEN -> "<|im_end|>\n<|im_start|>user\n<tool_response>\n$status\n</tool_response>"
        LFM -> "<|im_end|>\n<|im_start|>tool\n$status"
        GEMMA -> "<|tool_response>response:$tool{value:$quote$status$quote}<tool_response|>"
    }

    // Incomplete, unknown or malformed calls must never reach an action.
    fun parse(answer: String, tools: List<Tool>): ToolCall? {
        val (name, body) = call.find(answer)?.destructured ?: return null
        val tool = tools.find { it.name == name } ?: return null
        val args = mutableMapOf<String, JsonElement>()
        var pos = 0
        while (pos < body.length) {
            if (pos > 0 && this != QWEN) {
                if (body[pos++] != ',') return null
                if (body.getOrNull(pos) == ' ') pos++
            }
            val match = argument.matchAt(body, pos) ?: return null
            val (key, raw) = match.destructured
            val schema = tool.properties[key]?.jsonObject ?: return null
            if (key in args) return null
            args[key] = when (schema.text("type")) {
                "array" -> list(schema.getValue("items").jsonObject, raw)?.takeIf { it.isNotEmpty() || tool.canBeEmpty(key) } ?: return null
                else -> primitive(schema, raw, false)?.takeIf { it.content.isNotEmpty() || tool.canBeEmpty(key) } ?: return null
            }
            pos = match.range.last + 1
        }
        if (!args.keys.containsAll(tool.required) || tool.requireOne.isNotEmpty() && tool.requireOne.none { it in args }) return null
        return ToolCall(tool, JsonObject(args))
    }

    // A list in brackets. One choice can also stand alone: days="weekdays".
    private fun list(items: JsonObject, raw: String): JsonArray? {
        if (!raw.startsWith('[')) return if ("enum" in items) primitive(items, raw, false)?.let { JsonArray(listOf(it)) } else null
        if (!raw.endsWith(']')) return null
        val values = raw.drop(1).dropLast(1)
        val elements = mutableListOf<JsonElement>()
        var offset = 0
        while (values.isNotEmpty()) {
            val value = item.matchAt(values, offset) ?: return null
            elements += primitive(items, value.value, true) ?: return null
            offset = value.range.last + 1
            if (offset == values.length) break
            if (values[offset++] != ',') return null
            if (values.getOrNull(offset) == ' ') offset++
        }
        return JsonArray(elements)
    }

    // Keep numbers and booleans typed, even when the wire format is XML.
    private fun primitive(schema: JsonObject, raw: String, inList: Boolean): JsonPrimitive? {
        val result = when (schema.text("type")) {
            "integer" -> JsonPrimitive(raw.toIntOrNull() ?: return null)
            "number" -> JsonPrimitive(raw.toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null)
            "boolean" -> JsonPrimitive(raw.toBooleanStrictOrNull() ?: return null)
            "string" -> {
                val delimiter = when {
                    this == QWEN && !inList -> ""
                    this == GEMMA -> quote
                    this == LFM && raw.startsWith("'") -> "'"
                    else -> "\""
                }
                if (!raw.startsWith(delimiter) || !raw.endsWith(delimiter)) return null
                JsonPrimitive(raw.removeSurrounding(delimiter))
            }
            else -> return null
        }
        return result.takeUnless { schema["enum"]?.jsonArray?.contains(it) == false }
    }
}
