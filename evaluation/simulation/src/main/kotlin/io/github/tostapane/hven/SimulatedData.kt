// Reads a simulated phone's data from JSON and writes it back for the records. The records are what the Python checks
// look at (evaluation/scripts/scenario_checks.py), so their fields are plain text and numbers.
package io.github.tostapane.hven

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters.previousOrSame
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

// "+2" and "-3" count from today, "monday" is the last one up to today, the rest is a date. Without one: today.
internal fun day(text: String?, today: LocalDate): LocalDate = when {
    text == null -> today
    text[0] in "+-" -> today.plusDays(text.toLong())
    else -> DayOfWeek.entries.find { it.name == text.uppercase() }?.let { today.with(previousOrSame(it)) } ?: LocalDate.parse(text)
}

// The saved items the phone starts with. A repeating reminder is set to its next time.
internal fun SimulatedStorage.fill(data: JsonObject, now: ZonedDateTime) {
    val today = now.toLocalDate()
    for (text in data.texts("notes")) add("note", Saved(0, text))
    for (item in data.items("reminders")) {
        val time = LocalTime.parse(item.text("time"))
        val days = item.texts("days").map { DayOfWeek.valueOf(it.uppercase()) }.toSet()
        val at = if (days.isEmpty()) day(item.find("day"), today).atTime(time) else nextTime(days, time, now)
        add("reminder", Saved(0, item.text("text"), at, days = days))
    }
    for ((name, items) in data["lists"]?.jsonObject.orEmpty()) {
        for (item in items.jsonArray) add("list", Saved(0, item.jsonPrimitive.content, list = name))
    }
    for (item in data.items("memories")) {
        check(save(null, Memory(0, item.text("kind"), item.text("key"), item.text("value"), link = item.find("contact")?.let { "test:$it" })))
    }
}

internal fun notices(items: List<JsonObject>, today: LocalDate) = items.map {
    Notice(it.text("app"), it.text("title"), it.text("text"), day(it.find("day"), today).atTime(LocalTime.parse(it.text("time"))))
}

// at: what the phone's clock shows when it rings, also for "in 90 minutes".
internal fun Saved.record(zone: ZoneId) = buildJsonObject {
    put("id", id)
    put("text", text)
    list?.let { put("list", it) }
    localTime(zone)?.let { put("at", it.toString()) }
    if (days.isNotEmpty()) put("days", dayNames(days))
}

internal fun Memory.record() = buildJsonObject {
    put("id", id)
    put("kind", kind)
    put("key", key)
    put("value", value)
    link?.let { put("contact", it.removePrefix("test:")) }
}

private fun dayNames(days: Set<DayOfWeek>) = JsonArray(days.sorted().map { JsonPrimitive(it.name.lowercase()) })

// What another app was asked to do, with its type first.
internal fun AppRequest.record(): JsonObject {
    fun request(type: String, fields: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
        put("type", type)
        fields()
    }
    return when (this) {
        is AppRequest.Timer -> request("timer") { put("seconds", seconds); put("label", label) }
        AppRequest.StopRingingTimers -> request("stop_timers")
        AppRequest.ShowTimers -> request("show_timers")
        is AppRequest.Alarm -> request("alarm") { put("time", time.toString()); put("days", dayNames(days)) }
        is AppRequest.Call -> request("call") { put("number", number) }
        is AppRequest.NewContact -> request("contact") { put("name", name); put("number", number); put("email", email) }
        is AppRequest.Draft -> request("message") { put("app", app); put("number", number); put("text", text) }
        is AppRequest.Email -> request("email") { put("to", to); put("subject", subject); put("text", body) }
        is AppRequest.Navigate -> request("maps") { put("destination", destination) }
        is AppRequest.WebSearch -> request("web") { put("query", query) }
        is AppRequest.Open -> request("open") { put("name", app.name) }
        is AppRequest.OpenFile -> request("open_file") { put("file", file.address) }
        is AppRequest.ShareFile -> request("share_file") { put("file", file.address) }
        is AppRequest.ShareText -> request("share_text") { put("text", text) }
        is AppRequest.PlayMusic -> request("music") { put("query", query) }
        is AppRequest.Settings -> request("settings") { put("panel", panel) }
    }
}
