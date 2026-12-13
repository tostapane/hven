// What the user asked Hven to remember: people, places, preferences and facts. It survives New chat.
// Nothing is saved or deleted without the user's yes, and the model sees a memory only by asking for it.
package io.github.tostapane.hven

import kotlinx.serialization.json.*

private const val MAX_MEMORIES = 20

private const val MAX_CONTACTS = 8

// The same limits as in tools.json, for text typed in the Memory screen.
const val MAX_KEY = 50
const val MAX_VALUE = 200

// The one preference a tool applies by itself (draft_message), and the apps it can use.
private const val MESSAGING_APP = "messaging app"
internal val messagingApps = listOf("sms", "whatsapp", "telegram", "signal")

// Different words for the same relative, so "call mom" finds who was saved as mum.
private val relatives = mapOf(
    "mum" to "mom|mummy|mommy|mama|mother", "dad" to "daddy|papa|father",
    "grandma" to "granny|grandmother", "grandpa" to "granddad|grandad|grandfather",
).map { (name, others) -> Regex("\\b($others)(s?)\\b") to "$name$2" }

// Places a map can't know, as memoryKey writes them.
private val personalPlace = Regex("(the )?(home|house|work|office)|(mum|dad|grandma|grandpa)s( (home|house|place))?")

// modified: when it was last saved, in milliseconds. link: the contact a person is linked to.
data class Memory(
    val id: Long, val kind: String, val key: String, val value: String, val modified: Long = 0, val link: String? = null,
) {
    // "fact, dog's name: Luna"
    val line get() = "$kind, $key: $value" + if (kind == "person" && link == null) " (no linked contact)" else ""
}

// "My dog's name" and "Dogs name" are the same key, and so are "mum" and "mother".
fun memoryKey(text: String) = relatives.fold(normalize(text.replace(Regex("['’]"), "")).removePrefix("my ")) { key, (others, name) ->
    key.replace(others, name)
}

// The memories with this key, or else those with every word of the query in the key or the value.
internal fun matching(all: List<Memory>, query: String): List<Memory> {
    val key = memoryKey(query)
    return all.filter { memoryKey(it.key) == key }.ifEmpty {
        all.filter { memory -> key.split(' ').all { it in memoryKey("${memory.key} ${memory.value}") } }
    }
}

// One per chat: only the ids it has shown can be forgotten. The Memory screen has its own.
// store: null in a temporary chat, where memories don't exist.
class MemoryTools(private val store: Memories?, private val people: ContactSource) {
    private val shown = mutableSetOf<Long>()
    private val saved get() = requireNotNull(store) { "Memories are off in this temporary chat. New chat turns them on." }

    // In a temporary chat it fails here, before looking up contacts or asking anything.
    fun run(call: ToolCall): ToolResult = try {
        saved
        when (call.name) {
            "remember" -> remember(call.args)
            "recall" -> recall(call.args["query"]?.jsonPrimitive?.content)
            else -> forget(call.args)
        }
    } catch (e: RuntimeException) {
        storageError(e)
    }

    // The record other tools use for this exact key, e.g. the person "mum".
    fun find(kind: String, key: String): Memory? =
        store?.memories()?.find { it.kind == kind && memoryKey(it.key) == memoryKey(key) }

    // The saved place a destination stands for. Null: it isn't one, so the maps app gets it as it is.
    fun place(destination: String): Memory? {
        val place = find("place", destination)
        require(place != null || !personalPlace.matches(memoryKey(destination))) {
            val places = store?.memories().orEmpty().filter { it.kind == "place" }.joinToString { it.key }
            (if (store == null) "Saved places are off in this temporary chat" else "No address saved for '$destination'") +
                ". Ask the user for the address." + if (places.isEmpty()) "" else " Saved places: $places."
        }
        return place
    }

    fun messagingApp(): String? = find("preference", MESSAGING_APP)?.value

    // Saves a new memory, or replaces the value of the one with the same kind and key.
    private fun remember(args: JsonObject): ToolResult {
        val old = find(args.text("kind"), args.text("key"))
        return save(old, (old ?: Memory(0, args.text("kind"), args.text("key").trim(), "")).copy(value = args.text("value").trim()))
    }

    // A change typed in the Memory screen. Saving the form is the confirmation, except for a person, whose contact
    // the user still has to see.
    fun edit(old: Memory, key: String, value: String): ToolResult = try {
        val new = old.copy(key = oneLine(key, MAX_KEY), value = oneLine(value, MAX_VALUE))
        require(find(old.kind, new.key).let { it == null || it.id == old.id }) { "There is already a ${old.kind} called '${new.key}'." }
        val result = save(old, new)
        if (result is ToolResult.NeedsConfirmation && old.kind != "person") result.execute() else result
    } catch (e: RuntimeException) {
        storageError(e)
    }

    private fun oneLine(text: String, limit: Int) = text.replace(Regex("\\s+"), " ").trim()
        .also { require(it.length <= limit) { "That text is longer than $limit characters." } }

    // A person is linked to the contact the dialog shows. If several match, tapping one of them saves it.
    private fun save(old: Memory?, wanted: Memory): ToolResult {
        require(memoryKey(wanted.key).isNotEmpty() && wanted.value.isNotBlank()) { "Give a key and a value." }
        val new = wanted.copy(value = value(wanted), link = null)
        val contacts = if (new.kind == "person") people.search(new.value) else emptyList()
        require(contacts.size <= MAX_CONTACTS) { "Too many contacts match '${new.value}'. Ask for the full name." }
        val choices = contacts.map { new.copy(value = it.name, link = it.link) }.ifEmpty { listOf(new) }
        if (old != null && choices.singleOrNull() == old) return ToolResult.Success("Already remembered: ${new.copy(link = old.link).line}")

        var picked = 0
        val execute = attempt({ saved.save(old, choices[picked]) }) { (if (old == null) "Remembered: " else "Changed: ") + choices[picked].line }
        val before = if (old == null) "Remember:\n" else "Change:\n${old.line}\n\nTo:\n"
        return if (contacts.size > 1) {
            ToolResult.NeedsChoice("$before${new.kind}, ${new.key}", contacts.map { it.line() }, { picked = it },
                "Several contacts match '${new.value}': ${contacts.joinToString { it.name }}. Ask the user which one.", execute)
        } else {
            ToolResult.NeedsConfirmation(before + choices[0].line + contacts.joinToString("") { "\n\nContact:\n${it.line()}" }, execute)
        }
    }

    // A messaging app must be one draft_message can use. Anything else is free text.
    private fun value(memory: Memory): String {
        if (memory.kind != "preference" || memoryKey(memory.key) != MESSAGING_APP) return memory.value
        return requireNotNull(messagingApps.find { it == normalize(memory.value) }) { "The messaging app can be ${messagingApps.joinToString()}." }
    }

    // Newest first, with the ids forget_memory needs. Only a call without a query lists everything.
    private fun recall(query: String?): ToolResult {
        require(query == null || memoryKey(query).isNotEmpty()) { "Give words to look for, or omit query to list everything." }
        val all = saved.memories().sortedByDescending { it.modified }
        val found = if (query == null) all else matching(all, query)
        if (found.isEmpty()) return ToolResult.Success(if (all.isEmpty()) "Nothing remembered yet." else "No memory matches '$query'.")
        val first = found.take(MAX_MEMORIES)
        shown += first.map { it.id }
        val more = if (found.size > MAX_MEMORIES) "\n${found.size - MAX_MEMORIES} more not shown. Give a query." else ""
        val several = if (query != null && found.size > 1) "\nSeveral memories match. Ask the user if it isn't clear which one." else ""
        return ToolResult.Success(first.joinToString("\n") { "id ${it.id}: ${it.line}" } + more + several)
    }

    private fun forget(args: JsonObject): ToolResult {
        val ids = args.getValue("ids").jsonArray.map { it.jsonPrimitive.long }.toSet()
        val items = saved.memories().filter { it.id in ids && it.id in shown }
        require(items.size == ids.size) { "Unknown memory id. Use recall first." }
        return forget(items)
    }

    // One dialog for all of them, also for the Memory screen.
    fun forget(items: List<Memory>) = ToolResult.NeedsConfirmation("Forget:\n" + items.joinToString("\n") { it.line },
        attempt({ saved.forget(items) }) { "Forgot ${items.size} memory record(s)." })

    // What runs after the user's yes. write returns false if a record is no longer as the dialog showed it.
    private fun attempt(write: () -> Boolean, done: () -> String): () -> ToolResult.Finished = {
        try {
            if (write()) ToolResult.Success(done()) else ToolResult.Error("Not changed: the memory was different by then. Look it up again.")
        } catch (e: RuntimeException) {
            storageError(e)
        }
    }

    companion object {
        val names = setOf("remember", "recall", "forget_memory")
    }
}
