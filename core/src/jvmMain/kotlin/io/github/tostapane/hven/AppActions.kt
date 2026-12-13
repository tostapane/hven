// What Hven asks other apps to do: the clock, the maps, the browser, the music player, the settings and any app by name.
// Only describes the request. The host opens it (Phone.apps), and the simulation keeps a record instead.
package io.github.tostapane.hven

import java.time.DayOfWeek
import java.time.LocalTime
import java.time.ZonedDateTime
import kotlinx.serialization.json.JsonObject

private const val MAX_APPS = 5

// The clock app never says whether it did it.
private const val SENT = "Asked the clock app. Hven can't see whether it did it. "

sealed interface AppRequest {
    data class Timer(val seconds: Int, val label: String) : AppRequest
    data object StopRingingTimers : AppRequest
    data object ShowTimers : AppRequest
    data class Alarm(val time: LocalTime, val days: Set<DayOfWeek>) : AppRequest
    data class Call(val number: String) : AppRequest
    data class NewContact(val name: String, val number: String, val email: String?) : AppRequest
    data class Draft(val app: String, val number: String?, val text: String) : AppRequest // without a number the user picks the chat
    data class Email(val to: String, val subject: String, val body: String) : AppRequest
    data class Navigate(val destination: String) : AppRequest
    data class WebSearch(val query: String) : AppRequest
    data class Open(val app: App) : AppRequest
    data class OpenFile(val file: PhoneFile, val type: String) : AppRequest
    data class ShareFile(val file: PhoneFile) : AppRequest
    data class ShareText(val text: String) : AppRequest
    data class PlayMusic(val query: String) : AppRequest
    data class Settings(val panel: String) : AppRequest
}

// line: what the model reads once it's done. details: what the approval dialog shows when the call's arguments don't say
// it all (see approvalText). silent: the other app shows nothing, so Hven can go on if it does. before: too late from then on.
class AppAction(
    val request: AppRequest, val line: String, val confirmation: String? = null, val details: String? = null, val silent: Boolean = false,
    val before: ZonedDateTime? = null,
)

// The clock app keeps the timers: other apps can start one, stop all the ringing ones and open the timers page, but not
// list or cancel them.
internal object ClockTools {
    fun timer(args: JsonObject) = AppAction(AppRequest.Timer(timerSeconds(args), timerLabel(args)), SENT + timerText(args),
        details = timerText(args), silent = true)

    fun stopRinging() = AppAction(AppRequest.StopRingingTimers,
        "Asked the clock app to stop all ringing timers. Running timers go on. Hven can't see whether any was ringing.",
        details = "All timers that are ringing now", silent = true)

    fun showTimers() = AppAction(AppRequest.ShowTimers,
        "Opening the timers in the clock app. Nothing was stopped or cancelled: the user does that there. Hven can't see the timers.",
        details = "The clock app's timers page")

    // Rings the next time the clock shows that time, or on the given weekdays.
    fun alarm(args: JsonObject, now: ZonedDateTime): AppAction {
        val alarm = resolveAlarm(args, now)
        val text = alarmText(alarm, now)
        return AppAction(AppRequest.Alarm(alarm.time, alarm.days), SENT + text, details = text, silent = true, before = alarm.moment)
    }
}

internal fun openApp(name: String, apps: List<App>): AppAction {
    val app = chooseApp(name, apps)
    return AppAction(AppRequest.Open(app), "Opening ${app.name}.", details = app.name)
}

// place: the saved place the destination stands for.
internal fun navigate(args: JsonObject, place: Memory?): AppAction {
    val destination = place?.value ?: args.filled("destination")
    return AppAction(AppRequest.Navigate(destination),
        "Opening the maps app on '$destination'" + (place?.let { " (${it.key})" } ?: "") + ". The user starts the route there.",
        details = place?.let { "Destination: ${it.value} (${it.key})" })
}

internal fun webSearch(args: JsonObject) = args.filled("query").let {
    AppAction(AppRequest.WebSearch(it), "Opening a web search for '$it' in the browser. Hven can't see the results.")
}

// Any kind of music: the player decides whether the words are an artist, a song, an album or a genre.
internal fun playMusic(args: JsonObject) = args.filled("query").let {
    AppAction(AppRequest.PlayMusic(it), "Asked the music app to play '$it'. Hven can't see whether it started.")
}

internal fun openSettings(panel: String) =
    AppAction(AppRequest.Settings(panel), "Opening the $panel settings. The user makes the change there.")

internal fun shareText(args: JsonObject): AppAction {
    val text = args.text("text")
    require(text.isNotBlank()) { "Give the text." }
    return AppAction(AppRequest.ShareText(text), "Opened the share menu for the text. $SHARED")
}

internal const val SHARED = "The user picks the app and the recipient there. Hven can't see whether it was sent."

private fun JsonObject.filled(key: String) = text(key).trim().also { require(it.isNotEmpty()) { "Give the $key." } }

// The only app with this name, or else the only one with all these whole words ("X" isn't Firefox). Otherwise an
// error with the choices or similar names. The package tells apart apps with the same name, and works as a name.
internal fun chooseApp(query: String, apps: List<App>): App {
    val name = normalize(query)
    require(name.isNotEmpty()) { "Give an app name." }
    val parts = query.split(' ', '(', ')')
    apps.find { it.packageName in parts }?.let { return it }
    val matches = apps.filter { normalize(it.name) == name }
        .ifEmpty { apps.filter { normalize(it.name).split(' ').containsAll(name.split(' ')) } }
    matches.singleOrNull()?.let { return it }
    if (matches.isEmpty()) {
        val similar = rank(query, apps) { FileName(it.name) }.take(MAX_APPS).joinToString { it.item.name }
        throw IllegalArgumentException("No app called '$query'." + if (similar.isEmpty()) "" else " Similar names: $similar.")
    }
    val shown = matches.take(MAX_APPS).joinToString { app ->
        app.name + if (matches.count { it.name == app.name } > 1) " (${app.packageName})" else ""
    }
    val more = if (matches.size > MAX_APPS) " and ${matches.size - MAX_APPS} more" else ""
    throw IllegalArgumentException("Several apps match '$query': $shown$more. Ask the user which one.")
}
