// Checks small texts of the tools: phone numbers, what a message draft shows before it opens, and list names.
package io.github.tostapane.hven

import org.junit.Assert.assertEquals
import org.junit.Test

class ToolTextTest {
    // Service codes and names are never dialed.
    @Test
    fun phoneNumbers() {
        assertEquals("+12025550142", phoneNumber("+1 (202) 555-0142"))
        for (other in listOf("*123#", "Marco")) assertEquals(null, phoneNumber(other))
    }

    @Test
    fun drafts() {
        assertEquals("App: whatsapp\nTo: Anna +39333\nText: Hi", draftDetails("whatsapp", "+39333", "Anna", "Hi"))
        for (number in listOf("+39333", null)) assertEquals("App: signal\nTo: you choose in the app\nText: Hi", draftDetails("signal", number, "Anna", "Hi"))
    }

    // List names match loosely.
    @Test
    fun listNames() = assertEquals(listOf("todo", "todo", "shopping"), listOf("To-do", "todo list", "Shopping List").map(::listKey))
}
