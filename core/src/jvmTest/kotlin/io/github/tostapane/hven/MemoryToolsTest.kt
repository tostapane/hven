// Remembering, recalling and forgetting: nothing changes without a yes, or if a record changed in the meantime.
package io.github.tostapane.hven

import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryToolsTest {
    private val tools = Tool.load(resource("tools.json"))
    private val contacts = mutableListOf<Contact>()

    private val store = SimulatedStorage()
    private val people = object : ContactSource {
        override fun contacts(wanted: (String) -> Boolean) = contacts.filter { wanted(it.name) }
        override fun linked(link: String) = contacts.find { it.link == link }
    }
    private val memory = MemoryTools(store, people)

    private fun call(text: String) = CallFormat.LFM.parse("<|tool_call_start|>[$text]<|tool_call_end|>", tools)!!

    private fun run(text: String) = memory.run(call(text))

    // Says yes to a change, which must work.
    private fun confirm(change: ToolResult) = assertTrue((change as ToolResult.NeedsConfirmation).execute() is ToolResult.Success)

    // Says yes to a dialog.
    private fun line(result: ToolResult) = ((if (result is ToolResult.NeedsConfirmation) result.execute() else result) as ToolResult.Finished).line

    private fun ask(text: String) = run(text) as ToolResult.NeedsConfirmation

    private fun remember(kind: String, key: String, value: String) =
        ask("remember(kind='$kind', key=\"$key\", value='$value')")

    @Test
    fun savesOnlyAfterYes() {
        val save = remember("fact", "dog's name", "Luna")
        assertEquals("Remember:\nfact, dog's name: Luna", save.summary)
        assertTrue(store.memories().isEmpty())
        assertEquals("Remembered: fact, dog's name: Luna", line(save))
        assertEquals("Already remembered: fact, dog's name: Luna", line(run("remember(kind='fact', key='My dogs name', value='Luna')")))

        val update = remember("fact", "Dogs name", "Bella")
        assertEquals("Change:\nfact, dog's name: Luna\n\nTo:\nfact, dog's name: Bella", update.summary)
        confirm(update)
        assertEquals(listOf("fact, dog's name: Bella"), store.memories().map { it.line })
    }

    @Test
    fun refusesStaleChanges() {
        confirm(remember("fact", "shoe size", "42"))
        run("recall()")
        val update = remember("fact", "shoe size", "43")
        val delete = ask("forget_memory(ids=[1])")
        confirm(remember("fact", "shoe size", "44"))
        for (stale in listOf(update, delete)) assertTrue(stale.execute() is ToolResult.Error)
        assertEquals("44", store.memories().single().value)
    }

    @Test
    fun recallsByKeyThenByWords() {
        assertEquals("Nothing remembered yet.", line(run("recall(query='home')")))
        confirm(remember("place", "home", "Via Roma 1, Milano"))
        confirm(remember("fact", "home Wi-Fi name", "Casa"))
        confirm(remember("person", "mum", "Maria Rossi"))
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
        confirm(remember("fact", "shoe size", "42"))
        confirm(remember("fact", "shirt size", "M"))
        assertTrue(run("forget_memory(ids=[1])") is ToolResult.Error)
        run("recall()")
        assertTrue(run("forget_memory(ids=[1, 9])") is ToolResult.Error)
        val delete = ask("forget_memory(ids=[1, 2])")
        assertEquals("Forget:\nfact, shoe size: 42\nfact, shirt size: M", delete.summary)
        assertEquals(2, store.memories().size)
        confirm(delete)
        assertTrue(store.memories().isEmpty())
        confirm(remember("fact", "shoe size", "42"))
        assertTrue(MemoryTools(store, people).run(call("forget_memory(ids=[3])")) is ToolResult.Error) // a new chat
    }

    private fun contact(name: String, number: String) = Contact(name, "link $number").apply { numbers += number }

    // The dialog shows who it is. A name saved without a contact gets its link only through a dialog.
    @Test
    fun linksAPersonToTheConfirmedContact() {
        confirm(remember("person", "mum", "Maria Rossi"))
        assertEquals(null, memory.find("person", "mother")!!.link)
        contacts += contact("Maria Rossi", "+391")
        val link = remember("person", "mom", "Maria")
        assertEquals("Change:\nperson, mum: Maria Rossi (no linked contact)\n\nTo:\nperson, mum: Maria Rossi\n\n" +
            "Contact:\nMaria Rossi: phone +391, email none", link.summary)
        confirm(link)
        assertEquals("link +391", memory.find("person", "mother")!!.link)
        assertEquals("Already remembered: person, mum: Maria Rossi", line(run("remember(kind='person', key='mum', value='Maria Rossi')")))

        contacts += contact("Maria Rossi", "+392")
        val choice = remember("person", "mum", "Maria Rossi") as ToolResult.NeedsChoice
        assertEquals(listOf("Maria Rossi: phone +391, email none", "Maria Rossi: phone +392, email none"), choice.options)
        choice.select(1)
        assertEquals("Changed: person, mum: Maria Rossi", line(choice))
        assertEquals("link +392", store.memories().single().link)
    }

    @Test
    fun resolvesPlacesAndTheMessagingApp() {
        fun place(destination: String) = runCatching { memory.place(destination)?.value }.getOrElse { it.message }
        assertEquals("No address saved for 'home'. Ask the user for the address.", place("home"))
        confirm(remember("place", "home", "Via Roma 1, Milano"))
        assertEquals("Via Roma 1, Milano", place("My home"))
        assertEquals("No address saved for 'mom's house'. Ask the user for the address. Saved places: home.", place("mom's house"))
        for (other in listOf("Home Depot", "Louvre")) assertEquals(null, place(other))

        assertEquals(null, memory.messagingApp())
        assertTrue(run("remember(kind='preference', key='messaging app', value='Messenger')") is ToolResult.Error)
        confirm(remember("preference", "Messaging app", "WhatsApp"))
        assertEquals("whatsapp", memory.messagingApp())
    }

    // The form is the confirmation. A person still shows the contact, and two keys can't become one.
    @Test
    fun editsFromTheMemoryScreen() {
        confirm(remember("fact", "shoe size", "42"))
        confirm(remember("fact", "shirt size", "M"))
        confirm(remember("person", "mum", "Maria"))
        fun edit(index: Int, key: String, value: String) = memory.edit(store.memories().sortedBy { it.id }[index], key, value)
        assertEquals("Changed: fact, shoes: 43 EU", line(edit(0, "shoes", " 43\nEU ")))
        assertEquals("There is already a fact called 'Shoes'.", line(edit(1, "Shoes", "M")))
        assertTrue(edit(1, "shirt size", " ") is ToolResult.Error)
        contacts += contact("Maria Rossi", "+391")
        assertTrue(edit(2, "mum", "Maria") is ToolResult.NeedsConfirmation)
        confirm(memory.forget(store.memories()))
        assertTrue(store.memories().isEmpty())
    }

    @Test
    fun temporaryChatHasNoMemories() {
        val temporary = MemoryTools(null, people)
        for (text in listOf("remember(kind='place', key='home', value='Rome')", "recall()", "forget_memory(ids=[1])")) {
            assertTrue(temporary.run(call(text)) is ToolResult.Error)
        }
        assertEquals(null, temporary.find("person", "mum"))
        assertEquals(null, temporary.messagingApp())
        assertEquals("Saved places are off in this temporary chat. Ask the user for the address.", runCatching { temporary.place("home") }.exceptionOrNull()!!.message)
    }

    // With the simulation's contacts. Saved as mum, Maria wins over the contact called Mom.
    @Test
    fun findsASavedRelative() {
        val simulated = simulatedPhone(ZonedDateTime::now).contacts
        val finder = ContactTools(simulated)
        val tests = MemoryTools(store, simulated)
        fun ask(value: String) = tests.run(call("remember(kind='person', key='mum', value='$value')"))
        fun save(value: String) = line(ask(value))
        fun find(name: String) = finder.find(name, tests.find("person", name)).line
        assertEquals("Mom: phone +393331112222, email none", find("mom"))
        assertEquals("Several contacts match 'Rossi': Maria Rossi, Marco Rossi. Ask the user which one.", (ask("Rossi") as ToolResult.NeedsChoice).question)
        assertTrue(store.memories().isEmpty())
        assertEquals("Remembered: person, mum: Maria Rossi", save("Maria"))
        assertEquals("mum is Maria Rossi: phone +393401110011, email maria.rossi@example.com", find("mom"))
        val mum = store.memories().single()
        assertTrue(store.save(mum, mum.copy(link = "test:gone")))
        assertTrue("is gone" in find("mum"))
        save("Nobody")
        assertTrue("not linked to a contact" in find("mum"))
        assertEquals(2, find("giulia").lines().size)
    }
}
