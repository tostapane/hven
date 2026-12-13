// What the model reads of the phone's notifications. The text comes from other people, so after a read every action is
// refused until the user's next message (Guard.kt).
package io.github.tostapane.hven

import java.time.LocalDate

private const val MAX_SHOWN = 10
private const val MAX_TITLE = 80
private const val MAX_TEXT = 200

// The newest ones, one per line, e.g. "Signal, Anna, 09:41: Still on for lunch?". Older days also show the date.
internal fun noticeLines(notices: List<Notice>, app: String?, today: LocalDate): String {
    val words = normalize(app.orEmpty()).split(' ').filter { it.isNotEmpty() }
    val found = notices.filter { normalize(it.app).split(' ').containsAll(words) }.sortedByDescending { it.time }
    if (found.isEmpty()) return if (words.isEmpty()) "No notifications." else "No notifications from $app."
    val lines = found.take(MAX_SHOWN).map {
        val day = if (it.time.toLocalDate() == today) "" else "${it.time.toLocalDate()} "
        val time = "%02d:%02d".format(it.time.hour, it.time.minute)
        "${oneLine(it.app, MAX_TITLE)}, ${oneLine(it.title, MAX_TITLE)}, $day$time: ${oneLine(it.text, MAX_TEXT)}"
    }
    return (lines + listOfNotNull("${found.size - MAX_SHOWN} older not shown.".takeIf { found.size > MAX_SHOWN })).joinToString("\n")
}

// No line breaks, so one notification can't pose as several, and no half emoji where the text is cut.
private fun oneLine(text: String, limit: Int): String {
    val line = text.replace(Regex("[\\p{Cc}\\p{Z}]+"), " ").trim()
    return if (line.length <= limit) line else line.take(limit).dropLastWhile { it.isHighSurrogate() } + "…"
}
