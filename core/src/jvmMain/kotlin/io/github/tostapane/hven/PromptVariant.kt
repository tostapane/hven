// The system prompts under comparison (evaluation/scripts/prompt_test.py). A is Hven's. B and C never show the model a date: the
// message has no time line and the formats have no example dates. Tools resolve dates from the same clock in all three.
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
        "Times: 7:30pm or 19:30. Durations: 1h30m, 45m."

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
    For the current date or time, use time_in with place="here".
""".trimIndent()

enum class PromptVariant(val system: String, private val showsTime: Boolean) {
    A(original("12-25, 2027-03-15"), showsTime = true),
    B(original("MM-DD, YYYY-MM-DD"), showsTime = false),
    C(rewritten, showsTime = false);

    // What goes before the user's message, e.g. "Now: Saturday 2026-12-12 14:30". In English, like the prompt.
    fun timeLine(now: LocalDateTime) =
        if (showsTime) "Now: ${dayText(now.toLocalDate())} ${now.toLocalTime().truncatedTo(ChronoUnit.MINUTES)}\n\n" else ""
}
