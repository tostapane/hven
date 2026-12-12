// Keeps text from other people from causing actions. Notifications block every action until the user's next message.
// Shared text makes every action wait for the user's approval until New chat, because the text stays in the chat.
package io.github.tostapane.hven

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

internal class Guard {
    enum class Verdict { RUN, ASK, BLOCKED }

    var readNotifications = false
    var sharedText = false

    // The block comes first: no approval can lift it. Tools with their own confirmation don't ask twice, and tests
    // only simulate actions, so they don't ask at all.
    fun check(tool: Tool, preview: Boolean, approved: Boolean) = when {
        !tool.action -> Verdict.RUN
        readNotifications -> Verdict.BLOCKED
        sharedText && !preview && !approved && !tool.confirm -> Verdict.ASK
        else -> Verdict.RUN
    }
}

// Exactly what will run. details replaces the arguments when they don't say it all, e.g. only a file's id.
internal fun approvalText(call: ToolCall, details: String? = null) = "${label(call.name)}\n\n${details ?: argumentsText(call.args)}"

internal fun argumentsText(args: JsonObject) = args.entries.joinToString("\n") { (key, value) ->
    val shown = if (value is JsonArray) value.joinToString { it.jsonPrimitive.content } else value.jsonPrimitive.content
    "${label(key)}: $shown"
}

private fun label(name: String) = name.replace('_', ' ').replaceFirstChar { it.uppercase() }
