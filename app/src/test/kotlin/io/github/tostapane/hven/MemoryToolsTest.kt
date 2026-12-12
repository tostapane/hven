// Remembering, recalling and forgetting: nothing changes without a yes, or if a record changed in the meantime.
package io.github.tostapane.hven

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryToolsTest {
    private val tools = Tool.load(java.io.File("src/main/assets/tools.json").readText())
    private val contacts = mutableListOf<Contact>()
    private val memory = MemoryTools { name, _ -> contacts.filter { normalize(name) in normalize(it.name) } }

    // Stands in for the SQLite table, with the same rules.
    private val store = object : Memories {
        val rows = mutableListOf<Memory>()
        var clock = 0L
        override fun memories() = rows.toList()
        override fun save(old: Memory?, new: Memory): Boolean {
            if (old != null && !rows.remove(old)) return false
            clock++
            return rows.add(new.copy(id = old?.id ?: clock, modified = clock))
        }
        override fun forget(items: List<Memory>) = rows.containsAll(items) && rows.removeAll(items)
    }

    private fun run(text: String, preview: Boolean = false) =
        memory.run(CallFormat.LFM.parse("<|tool_call_start|>[$text]<|tool_call_end|>", tools)!!, store, preview)

    private fun line(result: ToolResult) = (result as ToolResult.Finished).line

    private fun ask(text: String) = run(text) as ToolResult.NeedsConfirmation

    private fun remember(kind: String, key: String, value: String) =
        ask("remember(kind='$kind', key=\"$key\", value='$value')")

    @Test
    fun savesOnlyAfterYes() {
        val save = remember("fact", "dog's name", "Luna")
        assertEquals("Remember:\nfact, dog's name: Luna", save.summary)
        assertTrue(store.rows.isEmpty())
        assertEquals("Remembered: fact, dog's name: Luna", save.execute().line)
        assertEquals("Already remembered: fact, dog's name: Luna", line(run("remember(kind='fact', key='My dogs name', value='Luna')")))

        val update = remember("fact", "Dogs name", "Bella")
        assertEquals("Change:\nfact, dog's name: Luna\n\nTo:\nfact, dog's name: Bella", update.summary)
        update.execute()
        assertEquals(listOf("fact, dog's name: Bella"), store.rows.map { it.line })
    }

    @Test
    fun refusesStaleChanges() {
        remember("fact", "shoe size", "42").execute()
        run("recall()")
        val update = remember("fact", "shoe size", "43")
        val delete = ask("forget_memory(ids=[1])")
        remember("fact", "shoe size", "44").execute()
        for (stale in listOf(update, delete)) assertTrue(stale.execute() is ToolResult.Error)
        assertEquals("44", store.rows.single().value)
    }

    @Test
    fun recallsByKeyThenByWords() {
        assertEquals("Nothing remembered yet.", line(run("recall(query='home')")))
        remember("place", "home", "Via Roma 1, Milano").execute()
        remember("fact", "home Wi-Fi name", "Casa").execute()
        remember("person", "mum", "Maria Rossi").execute()
        assertEquals(line(run("recall(query='mum')")), line(run("recall(query='my mother')")))
        assertEquals("id 1: place, home: Via Roma 1, Milano", line(run("recall(query='Home')")))
        assertEquals("id 3: person, mum: Maria Rossi (no linked contact)", line(run("recall(query='rossi maria')")))
        assertEquals("No memory matches 'cat'.", line(run("recall(query='cat')")))
        assertEquals(listOf("id 2", "id 1", "Several memories match. Ask the user if it isn't clear which one."),
            line(run("recall(query='ho')")).lines().map { it.substringBefore(":") })
        assertEquals(3, line(run("recall()")).lines().size)
        for (empty in listOf("---", " ", "'")) assertTrue(run("recall(query=\"$empty\")") is ToolResult.Error)
    }

    // Only ids recalled in this chat, all in one dialog.
    @Test
    fun forgetsWhatWasShown() {
        remember("fact", "shoe size", "42").execute()
        remember("fact", "shirt size", "M").execute()
        assertTrue(run("forget_memory(ids=[1])") is ToolResult.Error)
        run("recall()")
        assertTrue(run("forget_memory(ids=[1, 9])") is ToolResult.Error)
        val delete = ask("forget_memory(ids=[1, 2])")
        assertEquals("Forget:\nfact, shoe size: 42\nfact, shirt size: M", delete.summary)
        assertEquals(2, store.rows.size)
        delete.execute()
        assertTrue(store.rows.isEmpty())
        memory.forget()
        assertTrue(run("forget_memory(ids=[1])") is ToolResult.Error)
    }

    private fun contact(name: String, number: String) = Contact(name, "link $number").apply { numbers += number }

    // The dialog shows who it is. A name saved without a contact gets its link only through a dialog.
    @Test
    fun linksAPersonToTheConfirmedContact() {
        remember("person", "mum", "Maria Rossi").execute()
        assertEquals(null, memory.find(store, "person", "mother")!!.link)
        contacts += contact("Maria Rossi", "+391")
        val link = remember("person", "mom", "Maria")
        assertEquals("Change:\nperson, mum: Maria Rossi (no linked contact)\n\nTo:\nperson, mum: Maria Rossi\n\n" +
            "Contact:\nMaria Rossi: phone +391, email none", link.summary)
        link.execute()
        assertEquals("link +391", memory.find(store, "person", "mother")!!.link)
        assertEquals("Already remembered: person, mum: Maria Rossi", line(run("remember(kind='person', key='mum', value='Maria Rossi')")))

        contacts += contact("Maria Rossi", "+392")
        val choice = remember("person", "mum", "Maria Rossi") as ToolResult.NeedsChoice
        assertEquals(listOf("Maria Rossi: phone +391, email none", "Maria Rossi: phone +392, email none"), choice.options)
        choice.select(1)
        assertEquals("Changed: person, mum: Maria Rossi", choice.execute().line)
        assertEquals("link +392", store.rows.single().link)
    }

    @Test
    fun resolvesPlacesAndTheMessagingApp() {
        fun place(destination: String) = runCatching { memory.place(store, destination)?.value }.getOrElse { it.message }
        assertEquals("No address saved for 'home'. Ask the user for the address.", place("home"))
        remember("place", "home", "Via Roma 1, Milano").execute()
        assertEquals("Via Roma 1, Milano", place("My home"))
        assertEquals("No address saved for 'mom's house'. Ask the user for the address. Saved places: home.", place("mom's house"))
        for (other in listOf("Home Depot", "Louvre")) assertEquals(null, place(other))

        assertEquals(null, memory.messagingApp(store))
        assertTrue(run("remember(kind='preference', key='messaging app', value='Messenger')") is ToolResult.Error)
        remember("preference", "Messaging app", "WhatsApp").execute()
        assertEquals("whatsapp", memory.messagingApp(store))
    }

    // The form is the confirmation. A person still shows the contact, and two keys can't become one.
    @Test
    fun editsFromTheMemoryScreen() {
        remember("fact", "shoe size", "42").execute()
        remember("fact", "shirt size", "M").execute()
        remember("person", "mum", "Maria").execute()
        fun edit(index: Int, key: String, value: String) = memory.edit(store, store.memories().sortedBy { it.id }[index], key, value)
        assertEquals("Changed: fact, shoes: 43 EU", line(edit(0, "shoes", " 43\nEU ")))
        assertEquals("There is already a fact called 'Shoes'.", line(edit(1, "Shoes", "M")))
        assertTrue(edit(1, "shirt size", " ") is ToolResult.Error)
        contacts += contact("Maria Rossi", "+391")
        assertTrue(edit(2, "mum", "Maria") is ToolResult.NeedsConfirmation)
        memory.forget(store, store.memories()).execute()
        assertTrue(store.rows.isEmpty())
    }

    @Test
    fun temporaryChatHasNoMemories() {
        for (text in listOf("remember(kind='place', key='home', value='Rome')", "recall()", "forget_memory(ids=[1])")) {
            val call = CallFormat.LFM.parse("<|tool_call_start|>[$text]<|tool_call_end|>", tools)!!
            assertTrue(memory.run(call, null, preview = false) is ToolResult.Error)
        }
        assertEquals(null, memory.find(null, "person", "mum"))
        assertEquals(null, memory.messagingApp(null))
        assertEquals("Saved places are off in this temporary chat. Ask the user for the address.", runCatching { memory.place(null, "home") }.exceptionOrNull()!!.message)
    }

    // As in a test on the phone: made-up contacts, no dialog. Saved as mum, Maria wins over the contact called Mom.
    @Test
    fun findsASavedRelative() {
        val finder = ContactTools(TestContacts)
        val tests = MemoryTools(finder::search)
        fun save(value: String) = line(tests.run(CallFormat.LFM.parse(
            "<|tool_call_start|>[remember(kind='person', key='mum', value='$value')]<|tool_call_end|>", tools)!!, store, preview = true))
        fun find(name: String) = finder.find(name, tests.find(store, "person", name), preview = true).line
        assertEquals("Mom: phone +393331112222, email none", find("mom"))
        assertEquals("Several contacts match 'Rossi': Maria Rossi, Marco Rossi. Ask the user which one.", save("Rossi"))
        assertTrue(store.rows.isEmpty())
        assertEquals("Remembered: person, mum: Maria Rossi", save("Maria"))
        assertEquals("mum is Maria Rossi: phone +393401110011, email maria.rossi@example.com", find("mom"))
        store.rows[0] = store.rows[0].copy(link = "test:gone")
        assertTrue("is gone" in find("mum"))
        save("Nobody")
        assertTrue("not linked to a contact" in find("mum"))
        assertEquals(2, find("giulia").lines().size)
    }

    // Tests have nobody to ask.
    @Test
    fun testsSaveAtOnce() {
        assertEquals("Remembered: fact, shoe size: 42", line(run("remember(kind='fact', key='shoe size', value='42')", preview = true)))
    }
}
