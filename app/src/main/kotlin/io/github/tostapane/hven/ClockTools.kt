// Builds timer and alarm Intents after checking the requested duration or time. The clock app keeps the timers:
// Android lets other apps start one, stop all the ringing ones and open the timers page, but not list or cancel them.
package io.github.tostapane.hven

import android.content.Intent
import android.provider.AlarmClock
import kotlinx.serialization.json.JsonObject

object ClockTools {
    // At most 24 h: AlarmClock accepts no more.
    fun timer(args: JsonObject): PhoneIntent {
        val total = resolveDuration(args.text("duration")).seconds.toInt()
        require(total <= 86400) { "A timer can last up to 24 hours." }
        val intent = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, total)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, false)
        val label = args.find("label")?.trim().orEmpty()
        if (label.isNotEmpty()) intent.putExtra(AlarmClock.EXTRA_MESSAGE, label)
        val line = "Timer: ${durationText(total)}" + if (label.isEmpty()) "" else ", $label"
        return PhoneIntent(intent, line, details = line)
    }

    // Without a timer's own address, which other apps can't get, the clock stops every ringing timer.
    fun stopRinging() = PhoneIntent(Intent(AlarmClock.ACTION_DISMISS_TIMER),
        "Asked the clock app to stop all ringing timers. Running timers go on. Hven can't see whether any was ringing.",
        details = "All timers that are ringing now")

    fun showTimers() = PhoneIntent(Intent(AlarmClock.ACTION_SHOW_TIMERS),
        "Opening the timers in the clock app. Nothing was stopped or cancelled: the user does that there. Hven can't see the timers.",
        details = "The clock app's timers page")

    // Rings the next time the clock shows that time, or on the given weekdays.
    fun alarm(args: JsonObject): PhoneIntent {
        val time = resolveTime(args.text("time"))
        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, time.hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, time.minute)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, false)
        val days = weekdays(args).orEmpty()
        // Android counts the days from Sunday = 1.
        if (days.isNotEmpty()) intent.putIntegerArrayListExtra(AlarmClock.EXTRA_DAYS, ArrayList(days.map { it.value % 7 + 1 }))
        val line = "Alarm: $time" + if (days.isEmpty()) "" else " ${repeatText(days)}"
        return PhoneIntent(intent, line, details = line)
    }

    // e.g. "1 h 30 min", "10 min", "45 s".
    private fun durationText(totalSeconds: Int): String =
        listOf(totalSeconds / 3600 to "h", totalSeconds % 3600 / 60 to "min", totalSeconds % 60 to "s")
            .filter { it.first > 0 }
            .joinToString(" ") { "${it.first} ${it.second}" }
}
