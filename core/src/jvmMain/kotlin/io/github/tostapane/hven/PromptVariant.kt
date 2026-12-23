// The prompts under comparison (evaluation/scripts/prompt_test.py). A is Hven's. B and C have no time line in the message, and no
// fixed example dates; C is rewritten. F, G and I are B with a shorter tool list, only for LFM (ToolList.kt). Results of the variants
// that were dropped: ../documentation/HVEN-PROMPT-*-RESULTS.md. Tools resolve dates from the same clock in all of them.
package io.github.tostapane.hven

import java.time.LocalDateTime
import java.time.temporal.ChronoUnit

// What TimeWords.kt reads, explained once for all tools. Kept short: the model reads the prompt at the start of every
// chat, and small models act out every sentence. The current time isn't here: this text is cached.
private fun original(fixedDates: String) =
    "You are Hven, a private assistant that runs offline on the user's phone. Answer directly and briefly. " +
        "When a request has several parts, open other apps last.\n" +
        "Tools take dates and times as the user says them and work out the rest. " +
        "Dates: today, tomorrow, friday, this friday, next friday (next week), +2w, $fixedDates. " +
        "Periods, only for searches: this weekend, next week, next month. " +
        "Times: 7:30pm or 19:30. Durations: 1h30m, 45m. " +
        "When: a date, a time or both (tomorrow 9am, friday all day), or a delay (in 90 minutes)."

private val rewritten = """
    You are Hven, a private AI assistant running offline on the user's phone.
    Answer naturally, directly and briefly.
    Use tools only when the user's request requires them.
    For greetings and ordinary conversation, reply directly.
    Never perform an action the user did not request.
    Ask for clarification when essential information is missing and no tool can find it.
    Never claim an action succeeded unless the tool confirms it.
    When a request has several parts, open other apps last.

    Pass dates and times to tools in these forms. The tools resolve them, so never calculate a date yourself.
    Dates: today, tomorrow, friday, this friday, next friday (next week), +2w, MM-DD, YYYY-MM-DD.
    Periods, only for searches: this weekend, next week, next month.
    Times: 7:30pm or 19:30. Durations: 1h30m, 45m.
    When: a date, a time or both (tomorrow 9am, friday all day), or a delay (in 90 minutes).
    For the current date or time, use time_in with place="here".
""".trimIndent()

// The whole system prompt of a message that can't act, when the gate wipes the tools (Gate in Agent.kt). The gate can be wrong,
// so Hven must not say that it did something.
const val ONLY_TALKING = "You are Hven, a private assistant that runs offline on the user's phone. Answer directly and briefly. " +
    "In this reply you can only talk: you can't act on the phone or look anything up. Never say that you did."

// Shows a chat where nothing has to be done.
private const val CHATTING = "\n\nUser: I finally fixed my bike!\nAssistant: Nice! What was wrong with it?\n"

enum class PromptVariant(val system: String, private val showsTime: Boolean, val toolList: ToolList = ToolList.NATIVE) {
    A(original("12-25, 2027-03-15"), showsTime = true),
    B(original("MM-DD, YYYY-MM-DD"), showsTime = false),
    C(rewritten, showsTime = false),
    F(B.system, showsTime = false, ToolList.SIGNATURES),
    G(B.system, showsTime = false, ToolList.COMMENTED),
    I(B.system + CHATTING, showsTime = false, ToolList.COMMENTED);

    // What goes before the user's message, e.g. "Now: Saturday 2026-12-12 14:30". In English, like the prompt.
    fun timeLine(now: LocalDateTime) =
        if (showsTime) "Now: ${dayText(now.toLocalDate())} ${now.toLocalTime().truncatedTo(ChronoUnit.MINUTES)}\n\n" else ""
}
