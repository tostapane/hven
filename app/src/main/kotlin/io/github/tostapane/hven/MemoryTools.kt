// What the user asked Hven to remember: people, places, preferences and facts. It survives New chat.
// Nothing is saved or deleted without the user's yes, and the model sees a memory only by asking for it.
package io.github.tostapane.hven

import kotlinx.serialization.json.*

private const val MAX_MEMORIES = 20

private const val MAX_CONTACTS = 8

// The same limits as in tools.json, for text typed in the Memory screen.
internal const val MAX_KEY = 50
internal const val MAX_VALUE = 200

// The one preference a tool applies by itself (draft_message), and the values it accepts.
private const val MESSAGING_APP = "messaging app"
private val messagingApps = listOf("sms", "whatsapp", "telegram", "signal")

// Different words for the same relative, so "call mom" finds who was saved as mum.
private val relatives = mapOf(
    "mum" to "mom|mummy|mommy|mama|mother", "dad" to "daddy|papa|father",
    "grandma" to "granny|grandmother", "grandpa" to "granddad|grandad|grandfather",
).map { (name, others) -> Regex("\\b($others)(s?)\\b") to "$name$2" }

// Places a map can't know, as memoryKey writes them.
private val personalPlace = Regex("(the )?(home|house|work|office)|(mum|dad|grandma|grandpa)s( (home|house|place))?")

// modified: when it was last saved, in milliseconds. link: the Android contact a person is linked to.
data class Memory(
    val id: Long, val kind: String, val key: String, val value: String, val modified: Long = 0, val link: String? = null,
) {
    // "fact, dog's name: Luna"
    val line get() = "$kind, $key: $value" + if (kind == "person" && link == null) " (no linked contact)" else ""
}

// Where memories are kept (Store.kt). Both changes happen only if the old records are still as they were read.
interface Memories {
    fun memories(): List<Memory>
    fun save(old: Memory?, new: Memory): Boolean
    fun forget(items: List<Memory>): Boolean
}

// "My dog's name" and "Dogs name" are the same key, and so are "mum" and "mother".
internal fun memoryKey(text: String) = relatives.fold(normalize(text.replace(Regex("['’]"), "")).removePrefix("my ")) { key, (others, name) ->
    key.replace(others, name)
}

// The memories with this key, or else those with every word of the query in the key or the value.
internal fun matching(all: List<Memory>, query: String): List<Memory> {
    val key = memoryKey(query)
    return all.filter { memoryKey(it.key) == key }.ifEmpty {
        all.filter { memory -> key.split(' ').all { it in memoryKey("${memory.key} ${memory.value}") } }
    }
}

// people: the contacts matching a name, the exact name first. True: the made-up ones for tests.
// Every function takes the store to use, or null in a temporary chat, where memories don't exist.
class MemoryTools(private val people: (String, Boolean) -> List<Contact>) {
    val names = setOf("remember", "recall", "forget_memory")
    private val shown = mutableSetOf<Long>()

    // A new chat can't use old ids. The memories stay.
    fun forget() = shown.clear()

    // Tests use a table in memory and apply changes without a dialog.
    fun run(call: ToolCall, store: Memories?, preview: Boolean): ToolResult = try {
        when {
            store == null -> ToolResult.Error("Memories are off in this temporary chat. New chat turns them on.")
            call.name == "remember" -> remember(store, call.args, preview)
            call.name == "recall" -> recall(store, call.args["query"]?.jsonPrimitive?.content)
            else -> forget(store, call.args, preview)
        }
    } catch (e: RuntimeException) {
        storageError(e)
    }

    // The record other tools use for this exact key, e.g. the person "mum".
    fun find(store: Memories?, kind: String, key: String): Memory? =
        store?.memories()?.find { it.kind == kind && memoryKey(it.key) == memoryKey(key) }

    // The saved place a destination stands for. Null: it isn't one, so the maps app gets it as it is.
    fun place(store: Memories?, destination: String): Memory? {
        val saved = find(store, "place", destination)
        require(saved != null || !personalPlace.matches(memoryKey(destination))) {
            val places = store?.memories().orEmpty().filter { it.kind == "place" }.joinToString { it.key }
            (if (store == null) "Saved places are off in this temporary chat" else "No address saved for '$destination'") +
                ". Ask the user for the address." + if (places.isEmpty()) "" else " Saved places: $places."
        }
        return saved
    }

    fun messagingApp(store: Memories?): String? = find(store, "preference", MESSAGING_APP)?.value

    // Saves a new memory, or replaces the value of the one with the same kind and key.
    private fun remember(store: Memories, args: JsonObject, preview: Boolean): ToolResult {
        val old = find(store, args.text("kind"), args.text("key"))
        return save(store, old, (old ?: Memory(0, args.text("kind"), args.text("key").trim(), "")).copy(value = args.text("value").trim()), preview)
    }

    // A change typed in the Memory screen. Saving the form is the confirmation, except for a person, whose contact
    // the user still has to see.
    fun edit(store: Memories, old: Memory, key: String, value: String): ToolResult = try {
        val new = old.copy(key = oneLine(key, MAX_KEY), value = oneLine(value, MAX_VALUE))
        require(find(store, old.kind, new.key).let { it == null || it.id == old.id }) { "There is already a ${old.kind} called '${new.key}'." }
        val result = save(store, old, new, preview = false)
        if (result is ToolResult.NeedsConfirmation && old.kind != "person") result.execute() else result
    } catch (e: RuntimeException) {
        storageError(e)
    }

    private fun oneLine(text: String, limit: Int) = text.replace(Regex("\\s+"), " ").trim()
        .also { require(it.length <= limit) { "That text is longer than $limit characters." } }

    // A person is linked to the contact the dialog shows. If several match, tapping one of them saves it. Tests have
    // no dialog: the model has to ask, so guessing never works.
    private fun save(store: Memories, old: Memory?, wanted: Memory, preview: Boolean): ToolResult {
        require(memoryKey(wanted.key).isNotEmpty() && wanted.value.isNotBlank()) { "Give a key and a value." }
        val new = wanted.copy(value = value(wanted), link = null)
        val contacts = if (new.kind == "person") people(new.value, preview) else emptyList()
        require(contacts.size <= MAX_CONTACTS) { "Too many contacts match '${new.value}'. Ask for the full name." }
        require(!preview || contacts.size <= 1) { "Several contacts match '${new.value}': ${contacts.joinToString { it.name }}. Ask the user which one." }
        val choices = contacts.map { new.copy(value = it.name, link = it.link) }.ifEmpty { listOf(new) }
        if (choices.singleOrNull() == old) return ToolResult.Success("Already remembered: ${new.copy(link = old?.link).line}")

        var picked = 0
        val execute = attempt({ store.save(old, choices[picked]) }) { (if (old == null) "Remembered: " else "Changed: ") + choices[picked].line }
        val before = if (old == null) "Remember:\n" else "Change:\n${old.line}\n\nTo:\n"
        return when {
            preview -> execute()
            contacts.size > 1 -> ToolResult.NeedsChoice("$before${new.kind}, ${new.key}", contacts.map { it.line() }, { picked = it }, execute)
            else -> ToolResult.NeedsConfirmation(before + choices[0].line + contacts.joinToString("") { "\n\nContact:\n${it.line()}" }, execute)
        }
    }

    // A messaging app must be one draft_message can use. Anything else is free text.
    private fun value(memory: Memory): String {
        if (memory.kind != "preference" || memoryKey(memory.key) != MESSAGING_APP) return memory.value
        return requireNotNull(messagingApps.find { it == normalize(memory.value) }) { "The messaging app can be ${messagingApps.joinToString()}." }
    }

    // Newest first, with the ids forget_memory needs. Only a call without a query lists everything.
    private fun recall(store: Memories, query: String?): ToolResult {
        require(query == null || memoryKey(query).isNotEmpty()) { "Give words to look for, or omit query to list everything." }
        val all = store.memories().sortedByDescending { it.modified }
        val found = if (query == null) all else matching(all, query)
        if (found.isEmpty()) return ToolResult.Success(if (all.isEmpty()) "Nothing remembered yet." else "No memory matches '$query'.")
        val first = found.take(MAX_MEMORIES)
        shown += first.map { it.id }
        val more = if (found.size > MAX_MEMORIES) "\n${found.size - MAX_MEMORIES} more not shown. Give a query." else ""
        val several = if (query != null && found.size > 1) "\nSeveral memories match. Ask the user if it isn't clear which one." else ""
        return ToolResult.Success(first.joinToString("\n") { "id ${it.id}: ${it.line}" } + more + several)
    }

    private fun forget(store: Memories, args: JsonObject, preview: Boolean): ToolResult {
        val ids = args.getValue("ids").jsonArray.map { it.jsonPrimitive.long }.toSet()
        val items = store.memories().filter { it.id in ids && it.id in shown }
        require(items.size == ids.size) { "Unknown memory id. Use recall first." }
        return forget(store, items).let { if (preview) it.execute() else it }
    }

    // One dialog for all of them, also for the Memory screen.
    fun forget(store: Memories, items: List<Memory>) = ToolResult.NeedsConfirmation("Forget:\n" + items.joinToString("\n") { it.line },
        attempt({ store.forget(items) }) { "Forgot ${items.size} memory record(s)." })

    // What runs after the user's yes. write returns false if a record is no longer as the dialog showed it.
    private fun attempt(write: () -> Boolean, done: () -> String): () -> ToolResult.Finished = {
        try {
            if (write()) ToolResult.Success(done()) else ToolResult.Error("Not changed: the memory was different by then. Look it up again.")
        } catch (e: RuntimeException) {
            storageError(e)
        }
    }
}
