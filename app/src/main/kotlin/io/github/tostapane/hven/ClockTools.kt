// Builds timer and alarm Intents after checking the requested duration or time. The clock app keeps the timers:
// Android lets other apps start one, stop all the ringing ones and open the timers page, but not list or cancel them.
package io.github.tostapane.hven

import android.content.Intent
import android.provider.AlarmClock
import java.time.LocalTime
import kotlinx.serialization.json.*

object ClockTools {
    // Null if the duration is zero or longer than 24 h, the most AlarmClock accepts.
    fun timer(args: JsonObject): PhoneIntent? {
        val hours = args["hours"]?.jsonPrimitive?.intOrNull ?: 0
        val minutes = args["minutes"]?.jsonPrimitive?.intOrNull ?: 0
        val seconds = args["seconds"]?.jsonPrimitive?.intOrNull ?: 0
        val total = hours * 3600 + minutes * 60 + seconds
        if (total !in 1..86400) return null
        val intent = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, total)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, false)
        val label = args["label"]?.jsonPrimitive?.content?.trim().orEmpty()
        if (label.isNotEmpty()) intent.putExtra(AlarmClock.EXTRA_MESSAGE, label)
        return PhoneIntent(intent, "Timer: ${durationText(total)}" + if (label.isEmpty()) "" else ", $label")
    }

    // Without a timer's own address, which other apps can't get, the clock stops every ringing timer.
    fun stopRinging() = PhoneIntent(Intent(AlarmClock.ACTION_DISMISS_TIMER),
        "Asked the clock app to stop all ringing timers. Running timers go on. Hven can't see whether any was ringing.",
        details = "All timers that are ringing now")

    fun showTimers() = PhoneIntent(Intent(AlarmClock.ACTION_SHOW_TIMERS),
        "Opening the timers in the clock app. Nothing was stopped or cancelled: the user does that there. Hven can't see the timers.",
        details = "The clock app's timers page")

    // Null if hour or minute is out of range. Rings at the next time the clock shows hh:mm, or on the given weekdays.
    fun alarm(args: JsonObject): PhoneIntent? {
        val hour = args["hour"]?.jsonPrimitive?.intOrNull ?: return null
        val minute = args["minute"]?.jsonPrimitive?.intOrNull ?: return null
        if (hour !in 0..23 || minute !in 0..59) return null
        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, minute)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, false)
        val days = weekdays(args).orEmpty()
        // Android counts the days from Sunday = 1.
        if (days.isNotEmpty()) intent.putIntegerArrayListExtra(AlarmClock.EXTRA_DAYS, ArrayList(days.map { it.value % 7 + 1 }))
        return PhoneIntent(intent, "Alarm: ${LocalTime.of(hour, minute)}" + if (days.isEmpty()) "" else " ${repeatText(days)}")
    }

    // e.g. "1 h 30 min", "10 min", "45 s".
    private fun durationText(totalSeconds: Int): String =
        listOf(totalSeconds / 3600 to "h", totalSeconds % 3600 / 60 to "min", totalSeconds % 60 to "s")
            .filter { it.first > 0 }
            .joinToString(" ") { "${it.first} ${it.second}" }
}
