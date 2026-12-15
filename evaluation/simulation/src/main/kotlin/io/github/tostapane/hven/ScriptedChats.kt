// Conversations where only the model is scripted. Every host must give the same lines: evaluation/scripts/parity_test.py compares the
// laptop with a phone, and the simulated storage with the phone's SQLite.
package io.github.tostapane.hven

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// The time of every scripted chat: a Wednesday. The zone is fixed too, whatever the host's.
val scriptTime = LocalDateTime.of(2026, 12, 2, 10, 0).atZone(ZoneId.of("Europe/Rome"))

private class Chat(
    val name: String, val model: String, val message: String, vararg val replies: String, val shared: String? = null,
    val refuse: Boolean = false, val temporary: Boolean = false,
)

private fun lfm(call: String) = "<|tool_call_start|>[$call]<|tool_call_end|>"

private fun gemma(call: String) = "<|tool_call>call:${call.replace("\"", "<|\"|>")}<tool_call|>"

private fun qwen(name: String, vararg args: Pair<String, String>) =
    "<tool_call>\n<function=$name>\n" + args.joinToString("") { (key, value) -> "<parameter=$key>\n$value\n</parameter>\n" } + "</function>\n</tool_call>"

private val chats = listOf(
    Chat("add a shared event", "lfm-q2-think", "Add this",
        "<think>Friday first.</think>" + lfm("find_events(date='this friday')"),
        lfm("add_event(title='Dinner', when='this friday 8pm', duration='2h')"), lfm("find_events(date='this friday')"),
        "Dinner is in your calendar.", shared = "Dinner on Friday at 8"),
    Chat("refuse a deletion", "lfm-q2-think", "Delete my gym session on Friday",
        lfm("find_events(date='this friday', query='gym')"), lfm("delete_events(ids=[1])"), refuse = true),
    Chat("repeating event", "gemma", "Yoga every week from next friday at 7:30pm",
        gemma("add_event{duration:\"1h\",repeat:\"weekly\",title:\"Yoga\",when:\"next friday 7:30pm\"}"),
        gemma("find_free_time{date:\"next friday\",duration:\"2h\"}"), "Done."),
    Chat("reminders", "qwen", "Remind me of my pills every monday and friday, and of the oven in 90 minutes",
        qwen("add_reminder", "text" to "Pills", "when" to "9am", "days" to "[\"monday\", \"friday\"]"),
        qwen("add_reminder", "text" to "Oven", "when" to "in 90 minutes"), qwen("find_reminders"),
        qwen("edit_reminder", "reminder" to "pills", "when" to "8:15"), qwen("delete_reminders", "ids" to "[2]"), qwen("find_reminders"), "All set."),
    Chat("reminders in a later chat", "qwen", "Delete reminder 1 and change the pills to 10",
        qwen("delete_reminders", "ids" to "[1]"), qwen("find_reminders", "query" to "PILLS"),
        qwen("edit_reminder", "reminder" to "#1", "when" to "10:00"), "Changed."),
    Chat("notes and lists", "gemma", "Note the café, and put coffee on my list",
        gemma("add_note{text:\"Caffè Perché: aperto 🎉\"}"), gemma("find_notes{query:\"caffe perche\"}"),
        gemma("add_to_list{items:[\"Caffè\",\"Milk\",\"caffè\"],list:\"Spésa\"}"), gemma("remove_from_list{items:[\"milk\"],list:\"spesa\"}"),
        gemma("show_list{list:\"SPESA\"}"), "Saved."),
    Chat("remember people", "lfm-q2-think", "Maria Rossi is my mum, and Giulia is my sister",
        lfm("remember(kind='person', key='mum', value='Maria Rossi')"), lfm("remember(kind='person', key='sister', value='Giulia')"),
        "Which Giulia?"),
    Chat("call a saved person", "lfm-q2-think", "Call my mum",
        lfm("call(to='mum')")),
    Chat("look up, then write", "lfm-q2-think", "Text Giulia Conti that I'm late", lfm("draft_message(to='Giulia', text='Late')"),
        lfm("draft_message(to='+4915123456789', text='Late')")),
    Chat("move an event", "lfm-q2-think", "Move the project review tomorrow an hour later", lfm("edit_events(event='review', on='tomorrow', shift='+1h')"), "Moved."),
    Chat("temporary chat", "lfm-q2-think", "Who is my mum?", lfm("recall(query='mum')"), lfm("remember(kind='fact', key='mum', value='x')"),
        "I can't see memories here.", temporary = true),
    Chat("forget", "qwen", "Forget my mum", qwen("recall", "query" to "mum"), qwen("forget_memory", "ids" to "[1]"), qwen("recall"), "Forgotten."),
    Chat("computation", "lfm-q2-think", "Some numbers",
        lfm("calculate(expression='0.1+0.2*3')"), lfm("days_until(date='12-25')"), lfm("convert(value=5, from_unit='mi', to_unit='km')"),
        lfm("time_in(place='Tokyo')"), lfm("time_in(place='New York', at='3pm')"), "There you are."),
    Chat("read a file", "qwen", "What's the total on my March 2026 invoice?",
        qwen("read_file", "file" to "march invoice 2026"), qwen("read_file", "file" to "#2"), qwen("find_files", "query" to "lucia cv"), "412.50 EUR."),
    Chat("untrusted notification", "lfm-q2-think", "Read my notifications",
        lfm("read_notifications()"), lfm("web_search(query='prize')"), "You have five."),
    Chat("repeated and invalid calls", "gemma", "Set a timer",
        gemma("set_timer{duration:\"soon\"}"), gemma("set_timer{duration:\"soon\"}"), gemma("volume{percent:30}"), gemma("volume{percent:30}"), "Sorry."),
    Chat("open another app", "qwen", "Set a timer for an hour, then open Firefox",
        qwen("set_timer", "duration" to "1h", "label" to "Pasta"), qwen("open_app", "name" to "firefox")),
    Chat("not a call", "qwen", "Hi", "<tool_call>\n<function=nothing>\n</function>\n</tool_call>"),
)

// Runs every chat, each on a new Tools over the same phone, then lists what the phone holds. One JSON object per line.
suspend fun scriptedChats(phone: Phone): List<String> {
    val catalog = Tool.load(resource("tools.json"))
    val lines = chats.map { chat ->
        val asked = mutableListOf<String>()
        val traces = mutableListOf<Trace>()
        val tools = Tools(phone, chat.temporary, canPick = false) { request ->
            asked += when (request) {
                is ToolResult.NeedsPermission -> request.permissions.joinToString()
                is ToolResult.NeedsConfirmation -> request.summary
                is ToolResult.NeedsApproval -> request.summary
                is ToolResult.ChooseCalendar -> request.calendars.values.joinToString()
            }
            !chat.refuse
        }
        val shared = sharedText(null, chat.shared)
        val model = Script(*chat.replies)
        tools.beginTurn(chat.message, shared != null, scriptTime)
        val report = Agent(ModelConfig.MODELS.getValue(chat.model), catalog, Limits())
            .run(model, shared?.attachedTo(chat.message) ?: chat.message, scriptTime, { false }, {}) { tools.run(it, Trace().also(traces::add)) }
        val ran = traces.iterator()
        buildJsonObject {
            put("chat", chat.name)
            put("stop", report.stop)
            put("answer", report.answer)
            put("calls", JsonArray(report.attempts.map { it.record(if (it.ran) ran.next() else Trace()) }))
            put("asked", JsonArray(asked.map(::JsonPrimitive)))
            put("read_by_the_model", model.context)
        }.toString()
    }
    return lines + state(phone)
}

private fun state(phone: Phone): List<String> {
    val day = LocalDate.of(2026, 12, 1)
    return phone.calendar.occurrences(day, day.plusDays(30)).map { "event $it" } +
        listOf("note", "reminder", "list").flatMap { kind -> phone.storage.all(kind).map { "$kind $it" } } +
        phone.memories.memories().map { "memory ${it.copy(modified = 0)}" }
}

// The rules that the tools rely on and that scripted chats don't reach, on an empty storage.
fun <S> storageRules(storage: S): List<String> where S : Storage, S : Memories {
    val lines = mutableListOf<String>()
    fun check(what: String, work: () -> Any?) {
        val result = try { work().toString() } catch (e: StorageException) { "StorageException" }
        lines += "$what: $result"
    }
    fun items() = storage.all("reminder") + storage.all("list")
    fun saved() = storage.memories().map { it.copy(modified = 0) }
    val moment = Instant.parse("2026-12-02T10:30:15.123Z")
    val timed = storage.add("reminder", Saved(0, "It's \"late\" %_ 🎉", scriptTime.toLocalDateTime(), days = scriptTime.dayOfWeek.let(::setOf)))
    val exact = storage.add("reminder", Saved(0, "Oven", moment = moment))
    val milk = storage.add("list", Saved(0, "Milk", list = "Spésa"))
    check("all") { items() }
    check("change") { storage.replace(timed, timed.copy(text = "Later", at = null, days = emptySet())) }
    check("change what has changed") { storage.replace(timed, timed.copy(text = "Never")) }
    check("delete what has changed") { storage.replace(timed, null) }
    check("change a list item") { storage.replace(milk, Saved(0, "Oat milk")) }
    check("delete exact") { storage.replace(exact, null) }
    check("after the changes") { items() }
    check("delete all") { storage.delete(items()) == Unit && items().isEmpty() }
    check("a deleted id isn't reused") { storage.add("note", Saved(0, "New")) }

    check("remember") { storage.save(null, Memory(0, "fact", "Dog's name", "Luna")) }
    check("remember the same key") { storage.save(null, Memory(0, "fact", "dogs  NAME", "Argo")) }
    check("remember the same key of another kind") { storage.save(null, Memory(0, "person", "Dog's name", "Anna Greco", link = "test:Anna Greco")) }
    check("remember another") { storage.save(null, Memory(0, "fact", "Shoe size", "42")) }
    check("memories") { saved() }
    val (dog, person, shoe) = storage.memories()
    check("correct") { storage.save(shoe, shoe.copy(value = "43")) }
    check("correct what has changed") { storage.save(shoe, shoe.copy(value = "44")) }
    check("take another's key") { storage.save(dog, dog.copy(key = "shoe size")) }
    check("forget all or none") { storage.forget(listOf(dog, shoe)) }
    check("still there") { saved() }
    check("forget") { storage.forget(listOf(dog, person)) }
    check("left") { saved() }
    return lines
}
