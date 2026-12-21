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
    // The same call twice in one message makes sense: "skip two songs".
    val repeatable = options["repeatable"]?.jsonPrimitive?.boolean ?: false
    private val allowEmpty = options["allowEmpty"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
    val requireOne = options["requireOne"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty() // at least one of these

    // True if an empty list or text means something for this argument: it removes what was there.
    fun canBeEmpty(argument: String) = argument in allowEmpty

    companion object {
        // Preserve declaration order, including the order of optional arguments.
        fun load(text: String) = Json.parseToJsonElement(text).jsonArray.map { Tool(it.jsonObject) }

        // Stands for a name no tool has (name is \w+), so that a call to it can be refused and recorded.
        fun unknown(name: String) = Tool(Json.parseToJsonElement(
            """{"name": "$name", "parameters": {"properties": {}, "required": []}, "hven": {"kind": "read"}}""").jsonObject)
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

// A complete call in one of the four grammars. Match every argument, including quoted commas and lists.
enum class CallFormat(pattern: String, val quote: String, separator: String) {
    QWEN("""<tool_call>\n<function=(\w+)>\n([\s\S]*)</function>\n</tool_call>""", "", ""),
    GEMMA("""<\|tool_call>call:(\w+)\{([\s\S]*)\}<tool_call\|>""", "<|\"|>", ":"),
    LFM("""<\|tool_call_start\|>\[(\w+)\(([\s\S]*)\)\]<\|tool_call_end\|>""", "'", "="),
    MINISTRAL("""\[TOOL_CALLS\](\w+)\[ARGS\](\{[\s\S]*\})""", "\"", ":");

    private val call = Regex(pattern + "\\s*$")
    // In single quotes an apostrophe is text unless , ) or ] follows (lfm25.gbnf): 'I'll call', 'the Joneses''.
    private val scalar = """(?:<\|"\|>[^<\n]*<\|"\|>|"[^"\n]*"|'(?:[^'\n]|'(?=[^',)\]\n]))*'?'|-?\d+(?:\.\d+)?|true|false)"""
    private val argument = if (quote.isEmpty()) Regex("""<parameter=(\w+)>\n([^<\n]*)\n</parameter>\n""")
        else Regex("""(\w+)$separator($scalar|\[(?:$scalar(?:, ?$scalar)*)?\])""")
    private val item = Regex(scalar)
    // In a single-quoted LFM value, an apostrophe followed by another value or argument, maybe after spaces or a spaced
    // comma, means a broken separator: 'I'll call' app = 'whatsapp', 'I'll call' , app='whatsapp', ['eggs' 'milk'].
    // Prose rarely has an apostrophe before word= or another quote.
    private val missingComma = Regex("""'\s*,?\s*(\w+\s*=|')""")

    // The tool named by a whole call at the end of the answer, valid or not. Null: the answer has no call.
    fun calledName(answer: String) = call.find(answer)?.groupValues?.get(1)

    // Incomplete, unknown or malformed calls must never reach an action.
    fun parse(answer: String, tools: List<Tool>): ToolCall? {
        val (name, body) = call.find(answer)?.destructured ?: return null
        val tool = tools.find { it.name == name } ?: return null
        if (this == MINISTRAL) return json(body, tool)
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
        return complete(tool, args)
    }

    // The call, if it has every required argument.
    private fun complete(tool: Tool, args: Map<String, JsonElement>): ToolCall? {
        if (!args.keys.containsAll(tool.required) || tool.requireOne.isNotEmpty() && tool.requireOne.none { it in args }) return null
        return ToolCall(tool, JsonObject(args))
    }

    // Ministral's arguments are one JSON object: escapes are decoded, then the values meet the same rules as in the other formats.
    private fun json(body: String, tool: Tool): ToolCall? {
        val given = runCatching { Json.parseToJsonElement(body) }.getOrNull() as? JsonObject ?: return null
        val args = mutableMapOf<String, JsonElement>()
        for ((key, value) in given) {
            val schema = tool.properties[key]?.jsonObject ?: return null
            args[key] = if (schema.text("type") == "array") {
                val items = schema.getValue("items").jsonObject
                val values = value as? JsonArray ?: JsonArray(listOf(value)).takeIf { "enum" in items } ?: return null
                JsonArray(values.map { typed(items, it) ?: return null }).takeIf { it.isNotEmpty() || tool.canBeEmpty(key) } ?: return null
            } else {
                typed(schema, value)?.takeIf { it.content.isNotEmpty() || tool.canBeEmpty(key) } ?: return null
            }
        }
        return complete(tool, args)
    }

    // A JSON value of the declared type: a string only where the schema says string, an integer without a fraction.
    private fun typed(schema: JsonObject, value: JsonElement): JsonPrimitive? {
        val primitive = value as? JsonPrimitive ?: return null
        if (primitive is JsonNull || primitive.isString != (schema.text("type") == "string")) return null
        if (!primitive.isString) return primitive(schema, primitive.content, false)
        val max = schema["maxLength"]?.jsonPrimitive?.int
        if (max != null && primitive.content.count { !it.isLowSurrogate() } > max) return null
        return primitive.takeUnless { schema["enum"]?.jsonArray?.contains(it) == false }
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
                val text = raw.removeSurrounding(delimiter)
                if (this == LFM && !lfmFits(schema, text, delimiter)) return null
                JsonPrimitive(text)
            }
            else -> return null
        }
        return result.takeUnless { schema["enum"]?.jsonArray?.contains(it) == false }
    }

    // What lfm25.gbnf can't check: a declared maxLength in characters (an apostrophe and the next character count as one
    // repetition there), and a missing comma between single-quoted values. Never cut: a value that doesn't fit fails.
    private fun lfmFits(schema: JsonObject, text: String, delimiter: String): Boolean {
        val max = schema["maxLength"]?.jsonPrimitive?.int
        if (max != null && text.count { !it.isLowSurrogate() } > max) return false
        return delimiter != "'" || !missingComma.containsMatchIn(text)
    }
}
