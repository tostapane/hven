// A scripted model, for the tests and the scripted chats (ScriptedChats.kt).
package io.github.tostapane.hven

// Writes the replies in order. One character is one token, so the context is simply the text it holds.
class Script(private vararg val replies: String) : Model {
    private var next = 0
    override var hasTools = true
        private set
    var context = "SYSTEM"
    var restarts = 0
    val afterActions = mutableListOf<Boolean>() // for each reply, whether it followed an action that worked
    val template = StringBuilder() // the parts where control markers are real
    val blocked = mutableListOf<Boolean>() // each block(), only with a gate
    val allowed = mutableListOf<List<String>>() // the tools of each allow(), only with tool routing
    override val systemTokens get() = if (hasTools) "SYSTEM".length else "CHAT".length
    override fun used() = context.length
    override fun count(turn: ModelConfig.Turn) = (turn.before + turn.userText + turn.after).length
    override fun read(turn: ModelConfig.Turn) {
        template.append(turn.before).append(turn.after)
        context += turn.before + turn.userText + turn.after
    }
    override fun write(turn: ModelConfig.Turn, limit: Int, afterAction: Boolean, show: (String) -> Unit): Reply {
        read(turn)
        afterActions += afterAction
        val reply = replies[next++]
        context += reply.take(limit)
        return Reply(reply.take(limit), minOf(reply.length, limit), if (reply.length > limit) Ending.TOKEN_LIMIT else Ending.DONE)
    }
    override fun allow(tools: List<Tool>) {
        allowed += tools.map { it.name }
    }
    override fun block(on: Boolean) {
        blocked += on
    }
    override fun restart(tools: Boolean) {
        restarts++
        hasTools = tools
        context = if (tools) "SYSTEM" else "CHAT"
    }
}
