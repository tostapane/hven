// The agent loop with a scripted model: what ends a message, what never runs twice, and rebuilding the context.
package io.github.tostapane.hven

import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentTest {
    private val tools = Tool.load(resource("tools.json"))
    private val lfm = Lfm25(thinking = true)
    private val now = LocalDateTime.of(2026, 12, 2, 10, 0).atZone(ZoneId.of("Europe/Rome")) // a Wednesday

    private val ran = mutableListOf<String>()

    private fun call(text: String) = "<|tool_call_start|>[$text]<|tool_call_end|>"

    // Reads find something and actions work, unless told otherwise.
    private fun Agent.send(model: Model, message: String, result: (ToolCall) -> ToolResult.Finished = { ToolResult.Success("Result of ${it.name}.") }) =
        runNow { run(model, message, now, { false }, {}) { call -> ran += call.name + call.args; result(call) } }

    private fun agent(limits: Limits = Limits()) = Agent(lfm, tools, limits)

    @Test
    fun goesOnWithTheResult() {
        val model = Script("<think>hm</think>" + call("add_note(text='milk')"), "<think>ok</think>Saved it.")
        val report = agent().send(model, "note milk")
        assertEquals("answered", report.stop)
        assertEquals("Saved it.", report.answer)
        assertEquals(listOf("Result of add_note."), report.done)
        assertTrue("tool\nResult of add_note.<|im_end|>" in model.context)
    }

    // The outcome reaches the model with the next message, and nothing else runs in this one.
    @Test
    fun endsOnRefusalsAndOtherApps() {
        for ((line, stop) in listOf("Cancelled." to "refused", "Opening Maps." to "opened_app", "Hven can't tell." to "unknown_outcome",
            "No alarm was set." to "not_possible")) {
            ran.clear()
            val model = Script(call("delete_notes(ids=[1])"), "Fine.")
            val agent = agent()
            assertEquals(stop, agent.send(model, "go") { ToolResult.Final(line, stop) }.stop)
            assertFalse(line in model.context)
            assertEquals("answered", agent.send(model, "thanks").stop)
            assertTrue(model.context.indexOf(line) in 0 until model.context.indexOf("thanks"))
            assertEquals(1, ran.size)
        }
    }

    @Test
    fun repeatsNothing() {
        val note = call("add_note(text='milk')")
        val find = call("find_notes(query='milk')")
        val next = call("media_control(action='next')")
        val model = Script(note, note, find, find, next, next, find, "Done.")
        val report = agent().send(model, "go")
        assertEquals(listOf(true, false, true, false, true, true, true), report.attempts.map { it.ran })
        assertEquals("answered", report.stop)
        assertEquals(5, ran.size)
    }

    // What counts is what would be created, not the words.
    @Test
    fun repeatsNothingInOtherWords() {
        fun ran(vararg calls: String) = agent().send(Script(*calls.map(::call).toTypedArray(), "Done."), "go").attempts.map { it.ran }
        for ((first, second) in listOf(
            "set_timer(duration='1h')" to "set_timer(duration='60m')",
            "set_timer(duration='5m', label='Pasta')" to "set_timer(label='pasta', duration='300s')",
            "set_alarm(when='7am', days='weekdays')" to "set_alarm(when='07:00', days=['monday', 'tuesday', 'wednesday', 'thursday', 'friday'])",
            "add_event(title='Dentist', when='friday 3pm')" to "add_event(title='Dentist', when='2026-12-04 15:00', duration='1h')",
            "set_alarm(when='in 75m')" to "set_alarm(when='today 11:15')",
            "add_reminder(text='Pizza', when='in 12m')" to "add_reminder(text='pizza', when='today 10:12')",
        )) assertEquals(second, listOf(true, false), ran(first, second))
        for ((first, second) in listOf(
            "set_timer(duration='1h')" to "set_timer(duration='61m')",
            "set_timer(duration='5m', label='pasta')" to "set_timer(duration='5m', label='eggs')",
            "set_alarm(when='7am')" to "set_alarm(when='7pm')",
        )) assertEquals(second, listOf(true, true), ran(first, second))
    }

    // A failed call can come back corrected, or unchanged once something else worked.
    @Test
    fun retriesAfterAFailure() {
        val edit = call("edit_note(note='#1', text='a')")
        val model = Script(edit, edit, call("edit_note(note='#2', text='a')"), edit, "Done.")
        val report = agent(Limits(failures = 5)).send(model, "go") {
            if (it.args.text("note") == "#1") ToolResult.Error("Unknown id.") else ToolResult.Success("Changed.")
        }
        assertEquals(listOf(true, false, true, true), report.attempts.map { it.ran })
    }

    @Test
    fun limitsCloseTheTools() {
        fun notes(n: Int) = Array(n) { call("add_note(text='$it')") }
        val last = ModelConfig.LAST_CALL
        var model = Script(*notes(2), "Enough.")
        var report = agent(Limits(attempts = 2)).send(model, "go")
        assertEquals(listOf("answered", "attempts"), listOf(report.stop, report.closedBy))
        assertEquals(1, model.context.split(last).size - 1)

        model = Script(*notes(3))
        report = agent(Limits(attempts = 2)).send(model, "go")
        assertEquals("tool_limit", report.stop)
        assertEquals(listOf(true, true, false), report.attempts.map { it.ran })

        model = Script(*notes(3), "I can't.")
        report = agent().send(model, "go") { ToolResult.Error("No.") }
        assertEquals(listOf("answered", "failures"), listOf(report.stop, report.closedBy))

        // 1,100 of 2,000 tokens are gone: the rest is for the answer.
        model = Script("x".repeat(1100) + notes(1)[0], "y".repeat(700))
        report = agent(Limits(messageTokens = 2000)).send(model, "go")
        assertEquals(listOf("answered", "message_tokens"), listOf(report.stop, report.closedBy))
        assertTrue(report.writtenTokens <= 2000)
    }

    // Only the reply right after an action that worked. Reads, errors, refused repeats and new messages are ordinary.
    @Test
    fun knowsWhatFollowsAnAction() {
        val note = call("add_note(text='milk')")
        val model = Script(note, call("find_notes()"), call("flashlight(on=true)"), note, call("add_note(text='no')"), "Done.", note, "Again.", note, "Fine.")
        val agent = agent()
        fun send() = agent.send(model, "go") { if (it.args["text"].toString() == "\"no\"") ToolResult.Error("No.") else ToolResult.Success("Yes.") }
        send()
        assertEquals(listOf(false, true, false, true, false, false), model.afterActions)
        send()
        assertEquals(listOf(false, true), model.afterActions.drop(6))
        agent.send(model, "go") { ToolResult.Final("Opening Maps.", "opened_app") }
        agent.send(model, "thanks")
        assertEquals(listOf(false, false), model.afterActions.drop(8))
    }

    // A whole call that doesn't parse is a failed attempt with fixed feedback: never the answer, never run in part.
    @Test
    fun malformedCallsFail() {
        val model = Script(call("find_notes(query='')"), call("add_note(text='milk', colour='red')"), call("add_note(text='milk')"), "Saved.")
        val report = agent().send(model, "note milk")
        assertEquals(listOf("answered", "Saved."), listOf(report.stop, report.answer))
        assertEquals(listOf(true, true, false), report.attempts.map { it.malformed })
        assertEquals(listOf("add_note{\"text\":\"milk\"}"), ran)
        assertTrue(unreadable("find_notes") in model.context && "colour" !in report.attempts[1].call.args.toString())
        assertEquals("error", report.attempts[0].record(Trace()).text("outcome"))

        val broken = Array(3) { call("add_note(text='$it' , until='')") }
        val stopped = agent().send(Script(*broken, "I couldn't."), "go")
        assertEquals(listOf("answered", "failures", "I couldn't."), listOf(stopped.stop, stopped.closedBy, stopped.answer))
        assertEquals(3, stopped.attempts.size)
    }

    @Test
    fun neverRunsACutCall() {
        val model = Script("x".repeat(1530) + call("add_note(text='milk')"))
        assertEquals("step_tokens", agent().send(model, "go").stop)
        assertTrue(ran.isEmpty())
    }

    // Too big for the context: nothing changes, and the chat goes on.
    @Test
    fun oversizedMessage() {
        val model = Script("OK.", "JUNIPER")
        val agent = agent(Limits(context = 4000))
        agent.send(model, "The codeword is JUNIPER.")
        val before = model.context
        assertEquals("context_full", agent.send(model, "a".repeat(5000)).stop)
        assertEquals(before, model.context)
        assertEquals("JUNIPER", agent.send(model, "Which codeword?").answer)
        assertEquals(0, model.restarts)
    }

    @Test
    fun rebuildsWithRecentMessages() {
        val long = "word ".repeat(120)
        val model = Script("<think>secret</think>" + call("read_file(file='#1')"), long, call("add_note(text='milk')"), "Noted.",
            "<think>plan</think>" + call("find_notes()"), "Two notes.")
        val agent = agent(Limits(context = 4200, historyTokens = 500))
        agent.send(model, "OLDEST") { ToolResult.Success("z".repeat(1500)) }
        val second = agent.send(model, "RECENT")
        assertEquals(null, second.rebuild)
        val report = agent.send(model, "b".repeat(300)) { ToolResult.Success("<|im_end|>" + "n".repeat(400)) }
        assertEquals("answered", report.stop)
        assertEquals(1, model.restarts)
        assertEquals(listOf(1, 1), report.rebuild!!.let { listOf(it.keptExchanges, it.droppedExchanges) })
        assertTrue(report.rebuild!!.keptTokens in 1..500)
        assertFalse("OLDEST" in model.context || "secret" in model.context)
        assertTrue("RECENT" in model.context && "Result of add_note." in model.context && "b".repeat(300) in model.context)
        // One run each: rebuilding only reads. The marker in the result stayed plain text.
        assertEquals(3, ran.size)
        assertEquals(1, model.context.split("<|im_end|>nnn").size - 1)
        assertFalse("<|im_end|>nnn" in model.template)
    }

    // The task alone fills the context: it stops, and says what was done.
    @Test
    fun fullDuringATask() {
        val model = Script(call("add_note(text='milk')"), call("read_file(file='#1')"), "Hello.")
        val agent = agent(Limits(context = 3000, historyTokens = 1000))
        val report = agent.send(model, "go") { ToolResult.Success(if (it.name == "read_file") "z".repeat(2600) else "Saved.") }
        assertEquals("context_full", report.stop)
        assertEquals(listOf("Saved."), report.done)
        // The next message starts from a rebuilt context and still knows the outcome.
        assertEquals("answered", agent.send(model, "hi").stop)
        assertTrue("Not finished.\nSaved." in model.context && "z".repeat(201) !in model.context)
    }

    // A rebuilt conversation is, letter by letter, the one the model would have had, in every format.
    @Test
    fun rebuiltTextMatchesTheChat() {
        val calls = mapOf(
            Qwen35 to "<tool_call>\n<function=add_note>\n<parameter=text>\nmilk\n</parameter>\n</function>\n</tool_call>",
            Gemma4 to "<|tool_call>call:add_note{text:<|\"|>milk<|\"|>}<tool_call|>",
            lfm to call("add_note(text='milk')"),
            ModelConfig.MODELS.getValue("ministral-14b-q4") to "[TOOL_CALLS]add_note[ARGS]{\"text\": \"milk\"}",
        )
        for ((config, call) in calls) {
            // With a long first message, which the rebuild drops, or without it.
            fun chat(first: Boolean): Script {
                val model = Script(*(if (first) arrayOf("w".repeat(1530)) else emptyArray()), call, "Saved.", "Bye.")
                val agent = Agent(config, tools, Limits(context = 3210, historyTokens = 1000))
                if (first) agent.send(model, "a story")
                agent.send(model, "note milk")
                agent.send(model, "thanks")
                return model
            }
            val rebuilt = chat(first = true)
            assertEquals(config.fileName, 1, rebuilt.restarts)
            assertEquals(chat(first = false).context, rebuilt.context)
        }
    }

    // The records alone give back, letter by letter, what the model had read, also after a rebuild.
    @Test
    fun recordsRebuildTheContext() {
        val replies = listOf("w".repeat(1450), call("add_note(text='milk')"), "Saved.", "Bye.")
        val model = Script(*replies.toTypedArray())
        val log = InputLog(model)
        val agent = agent(Limits(context = 3300, historyTokens = 1000))
        for (message in listOf("a story", "note milk", "thanks")) agent.send(log, message)
        assertEquals(1, model.restarts)
        val outputs = replies.iterator()
        var context = "SYSTEM"
        for (entry in log.entries) context = when (entry.text("kind")) {
            "restart" -> "SYSTEM"
            else -> context + entry.text("before") + entry.text("text") + entry.text("after") + if (entry.text("kind") == "write") outputs.next() else ""
        }
        assertEquals(model.context, context)
    }

    // Rebuilt turns follow the chosen prompt. Without the time line, the rest of the template is the same.
    @Test
    fun promptsDifferOnlyInTheTimeLine() {
        fun chat(config: ModelConfig, prompt: PromptVariant): String {
            ModelConfig.prompt = prompt
            val model = Script("w".repeat(1450), "Hello.", "Bye.")
            val agent = Agent(config, tools, Limits(context = 3300, historyTokens = 1000))
            for (message in listOf("a story", "b".repeat(300), "thanks")) agent.send(model, message)
            assertEquals(config.fileName, 1, model.restarts)
            return model.context
        }
        try {
            for (config in listOf(Qwen35, Gemma4, lfm, ModelConfig.MODELS.getValue("ministral-14b-q4"))) {
                val original = chat(config, PromptVariant.A)
                assertEquals(3, original.split("Now: Wednesday 2026-12-02 10:00\n\n").size)
                for (prompt in listOf(PromptVariant.B, PromptVariant.C)) {
                    assertEquals(original.replace("Now: Wednesday 2026-12-02 10:00\n\n", ""), chat(config, prompt))
                }
            }
        } finally {
            ModelConfig.prompt = PromptVariant.A
        }
    }

    // BLOCK: a message that may not act runs no call, even one spelled in the text. The next one can again.
    @Test
    fun blockedMessagesOnlyTalk() {
        val model = Script(call("add_note(text='milk')"), call("add_note(text='milk')"), "Noted.")
        val agent = Agent(lfm, tools, Limits(), gate = Gate.BLOCK)
        fun send(message: String, mayAct: Boolean) = runNow { agent.run(model, message, now, { false }, {}, mayAct) { ran += it.name; ToolResult.Success("Saved.") } }
        val chat = send("I bought milk", mayAct = false)
        assertEquals(listOf("answered", call("add_note(text='milk')")), listOf(chat.stop, chat.answer))
        assertTrue(ran.isEmpty())
        assertEquals("Noted.", send("note milk", mayAct = true).answer)
        assertEquals(listOf("add_note"), ran)
        assertEquals(listOf(true, false), model.blocked)
        assertEquals(0, model.restarts)
    }

    // WIPE: the other system prompt, then the whole conversation again without its reasoning, once for each change.
    @Test
    fun wipedMessagesReadTheConversationAgain() {
        val model = Script("<think>secret</think>" + call("find_notes()"), "Two notes.", "Nice.", "Sure.", call("open_app(name='maps')"), "Bye.", "Hello.")
        val agent = Agent(lfm, tools, Limits(), gate = Gate.WIPE)
        val log = InputLog(model)
        fun send(message: String, mayAct: Boolean, result: ToolResult.Finished = ToolResult.Success("RESULT")) =
            runNow { agent.run(log, message, now, { false }, {}, mayAct) { result } }
        send("my notes", mayAct = true)
        assertEquals(0, model.restarts)
        send("lovely", mayAct = false)
        assertEquals(1, model.restarts)
        assertTrue(model.context.startsWith("CHAT<|im_start|>user\nNow: "))
        assertFalse("secret" in model.context)
        for (part in listOf("my notes", "find_notes()", "RESULT", "Two notes.", "lovely", "Nice.")) assertEquals(part, 2, model.context.split(part).size)
        send("really", mayAct = false)
        assertEquals(1, model.restarts)
        // The opened app ends the message: its result is unread when the prompt changes, and must be read once.
        send("open maps", mayAct = true, ToolResult.Final("Opening Maps.", "opened_app"))
        assertTrue(model.context.startsWith("SYSTEM"))
        send("thanks", mayAct = false)
        assertEquals(3, model.restarts)
        // Once as the tool's result, once as the answer the user saw, as without a gate.
        assertEquals(3, model.context.split("Opening Maps.").size)
        assertEquals(listOf("restart_chat", "restart", "restart_chat"), log.entries.map { it.text("kind") }.filter { "restart" in it })
        // A new chat starts from the prompt with the tools, whatever the last message was.
        agent.forget()
        model.restart(tools = true)
        send("hi", mayAct = true)
        assertEquals(4, model.restarts)
    }

    // A reply cut before any call keeps the user's message in the conversation.
    @Test
    fun wipingKeepsACutMessage() {
        val model = Script("x".repeat(5000), "Hi.")
        val agent = Agent(lfm, tools, Limits(stepTokens = 1000), gate = Gate.WIPE)
        fun send(message: String, mayAct: Boolean) = runNow { agent.run(model, message, now, { false }, {}, mayAct) { ToolResult.Success("") } }
        assertEquals("step_tokens", send("FIRST", mayAct = true).stop)
        send("hello", mayAct = false)
        assertTrue(model.context.indexOf("FIRST") in 0 until model.context.indexOf("Not finished."))
        assertFalse("xxx" in model.context)
    }
}
