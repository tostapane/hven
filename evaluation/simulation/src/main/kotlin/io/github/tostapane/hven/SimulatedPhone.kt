// The made-up phone that tests and benchmarks use, on the laptop and in debug builds: no real data, no other apps. Its
// contents are JSON (evaluation/phones/). It also plays the user in the dialogs and notes what every message changed.
package io.github.tostapane.hven

import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

private val rome by lazy { Json.parseToJsonElement(resource("rome.json")).jsonObject }

// What a phone's "denied" list can name, besides files and reminders, which aren't Android permissions.
private val permissions = mapOf(
    "contacts" to listOf("READ_CONTACTS"), "calendar" to listOf("READ_CALENDAR", "WRITE_CALENDAR"), "calls" to listOf("CALL_PHONE"),
    "notifications" to listOf("POST_NOTIFICATIONS"), "notification_access" to listOf("BIND_NOTIFICATION_LISTENER_SERVICE"),
)

internal fun JsonObject.items(key: String) = this[key]?.jsonArray.orEmpty().map { it.jsonObject }
internal fun JsonObject.texts(key: String) = this[key]?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
internal fun JsonObject.flag(key: String) = this[key]?.jsonPrimitive?.boolean ?: false

// A new default phone, where the user allowed everything. clock sets its time: the same time gives the same data.
fun simulatedPhone(clock: () -> ZonedDateTime) = SimulatedPhone(JsonObject(emptyMap()), clock).phone

// first: the test message that starts this phone. Its fields are in HVEN-BENCHMARK.md: "phone" holds the contents (without
// it, the default phone), "now" and "timezone" the time (without them, the host's clock).
class SimulatedPhone(first: JsonObject, private val hostClock: () -> ZonedDateTime) {
    private val data = first["phone"]?.jsonObject ?: rome
    private var time = time(first)
    private val denied = data.texts("denied").toMutableSet()
    private val storage = SimulatedStorage()
    private val calendar = SimulatedCalendar(now(), data.items("calendar"), data.texts("calendars").ifEmpty { listOf("Test") })
    private val apps = SimulatedApps(data.texts("apps"), data.texts("no_app_for"))
    private val device = SimulatedDevice(data["device"]?.jsonObject ?: JsonObject(emptyMap()))
    private val media = SimulatedMedia(data["device"]?.jsonObject?.find("volume")?.toInt() ?: 50)
    val phone = Phone(
        clock = ::now,
        permissions = { wanted -> denied.none { name -> permissions[name].orEmpty().any { wanted.endsWith(".$it") } } },
        calendar = calendar,
        contacts = SimulatedContacts(data.items("contacts")),
        storage = storage,
        memories = storage,
        reminders = SilentAlarms { "reminders" !in denied },
        files = SimulatedFiles(data.items("files")) { "files" !in denied },
        apps = apps,
        media = media,
        device = device,
        notifications = { notices(data.items("notifications"), now().toLocalDate()) },
    )

    // Only a scenario can tap one of several options. For the other tests the model has to ask.
    val canPick = "phone" in first
    private var turn = first
    private val dialogs = mutableListOf<JsonObject>()
    private var opened = 0 // how many app requests earlier messages made
    private var before: JsonObject
    private var recorded = false

    init {
        storage.fill(data, now())
        before = state()
    }

    fun now() = time ?: hostClock()

    private fun time(turn: JsonObject) = turn.find("now")?.let {
        OffsetDateTime.parse(it).atZoneSameInstant(ZoneId.of(turn.text("timezone")))
    }

    // The next message. The clock moves only if it says so.
    fun begin(turn: JsonObject) {
        this.turn = turn
        time = time(turn) ?: time
        dialogs.clear()
        opened = apps.opened.size
    }

    // Plays the user in a dialog, as the message's "answers" script it. Without a script: yes, but no choice is tapped.
    fun answer(request: ToolResult.Pending): Boolean {
        val (kind, text) = when (request) {
            is ToolResult.NeedsPermission -> "permission" to request.permissions.joinToString()
            is ToolResult.NeedsChoice -> "choice" to (listOf(request.summary) + request.options).joinToString("\n")
            is ToolResult.NeedsConfirmation -> "confirmation" to request.summary
            is ToolResult.NeedsApproval -> "approval" to request.summary
            is ToolResult.ChooseCalendar -> "calendar" to request.calendars.values.joinToString()
        }
        val script = if (turn.flag("refuse")) "no" else turn["answers"]?.jsonObject?.find(kind)
        val yes = when {
            script == "no" -> false
            request is ToolResult.NeedsChoice -> pick(request.options.withIndex().filter { script != null && script in it.value }) { request.select(it.index) }
            request is ToolResult.ChooseCalendar -> pick(request.calendars.entries.filter { it.value == (script ?: it.value) }.take(1)) { request.select(it.key) }
            else -> true
        }
        if (yes && request is ToolResult.NeedsPermission) {
            denied.removeAll { name -> permissions[name].orEmpty().any { allowed -> request.permissions.any { it.endsWith(".$allowed") } } }
        }
        dialogs += buildJsonObject {
            put("kind", kind)
            put("text", text)
            put("answer", if (!yes) "no" else script ?: "yes")
            put("scripted", script != null)
        }
        return yes
    }

    private fun <T> pick(matches: List<T>, select: (T) -> Unit) = (matches.size == 1).also { if (it) select(matches[0]) }

    // What the last message did: the dialogs, the requests to other apps and every part of the phone that changed. The
    // first one also holds how the phone was, so later states follow from the records alone.
    fun record() = buildJsonObject {
        val after = state()
        put("now", now().toString())
        put("dialogs", JsonArray(dialogs.toList()))
        put("opened", JsonArray(apps.opened.drop(opened).map(AppRequest::record)))
        if (!recorded) put("start_state", before)
        put("state", JsonObject(after.filter { (name, value) -> before[name] != value }))
        before = after
        recorded = true
    }

    private fun state() = buildJsonObject {
        put("events", calendar.record())
        for (kind in listOf("note", "reminder", "list")) put("${kind}s", JsonArray(storage.all(kind).map { it.record(now().zone) }))
        put("memories", JsonArray(storage.memories().map(Memory::record)))
        put("volume", media.level())
        put("pressed", words(media.pressed))
        put("light", device.light)
        put("denied", words(denied))
    }
}

internal fun words(texts: Iterable<String>): JsonElement = JsonArray(texts.map(::JsonPrimitive))

// Reminders are saved but never ring.
private class SilentAlarms(private val allowed: () -> Boolean) : ReminderAlarms {
    override fun canShow() = allowed()
    override fun canBeExact() = true
    override fun refresh() {}
}

private class SimulatedContacts(people: List<JsonObject>) : ContactSource {
    private val people = people.map { person ->
        Contact(person.text("name"), "test:${person.text("name")}").apply {
            numbers += person.texts("numbers")
            emails += person.texts("emails")
        }
    }

    override fun contacts(wanted: (String) -> Boolean) = people.filter { wanted(it.name) }

    override fun linked(link: String) = people.find { it.link == link }
}

// Opens nothing and keeps what it was asked to open. missing: requests that no app on this phone can handle, by the
// type in the records (AppRequest.record) or the messaging app.
class SimulatedApps(private val names: List<String>, private val missing: List<String>) : Apps {
    val opened = mutableListOf<AppRequest>()

    override fun installed() = names.map { App(it, "test." + it.lowercase().replace(" ", "")) }

    override fun open(request: AppRequest): String? {
        val record = request.record()
        if (record.text("type") in missing || record.find("app") in missing) return "No app on this phone can handle that request."
        opened += request
        return null
    }

    override suspend fun keptScreen() = true
}

class SimulatedMedia(private var level: Int = 50) : Media {
    val pressed = mutableListOf<String>()
    override val min = 0
    override val max = 100
    override fun level() = level
    override fun set(level: Int) { this.level = level }
    override fun step(up: Boolean) { level = (level + if (up) 10 else -10).coerceIn(min, max) }
    override fun press(button: String) { pressed += button }
}

class SimulatedDevice(private val data: JsonObject = JsonObject(emptyMap())) : Device {
    var light = false
        private set

    private fun on(key: String, default: Boolean) = data.find(key)?.toBoolean() ?: default

    override fun status() = DeviceStatus(battery = data.find("battery")?.toInt() ?: 80, charging = on("charging", false), wifi = on("wifi", true),
        bluetooth = on("bluetooth", false), doNotDisturb = on("dnd", false), freeGb = data.find("free_gb")?.toLong() ?: 23)

    override fun flashlight(on: Boolean): String? {
        light = on
        return null
    }
}
