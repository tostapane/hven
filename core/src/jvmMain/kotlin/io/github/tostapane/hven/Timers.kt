// What a timer or alarm call asks for. The host hands it to the clock app (PhoneApps.kt on Android).
package io.github.tostapane.hven

import kotlinx.serialization.json.JsonObject

// At most 24 h: AlarmClock accepts no more.
fun timerSeconds(args: JsonObject) = resolveDuration(args.text("duration")).seconds.toInt()
    .also { require(it <= 86400) { "A timer can last up to 24 hours." } }

fun timerLabel(args: JsonObject) = args.find("label")?.trim().orEmpty()

// "Timer: 1 h 30 min, pasta"
fun timerText(args: JsonObject) = "Timer: ${durationText(timerSeconds(args))}" + timerLabel(args).let { if (it.isEmpty()) "" else ", $it" }

// "Alarm: 07:00 every weekday"
fun alarmText(args: JsonObject) =
    "Alarm: ${resolveTime(args.text("time"))}" + weekdays(args).orEmpty().let { if (it.isEmpty()) "" else " ${repeatText(it)}" }

// e.g. "1 h 30 min", "10 min", "45 s".
private fun durationText(totalSeconds: Int): String =
    listOf(totalSeconds / 3600 to "h", totalSeconds % 3600 / 60 to "min", totalSeconds % 60 to "s")
        .filter { it.first > 0 }
        .joinToString(" ") { "${it.first} ${it.second}" }
