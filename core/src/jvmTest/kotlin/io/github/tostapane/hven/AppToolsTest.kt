// Choosing an app by name: open only a clear match, otherwise say what the choices are.
package io.github.tostapane.hven

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppToolsTest {
    private val apps = listOf(App("Signal", "org.signal"), App("Firefox", "org.firefox"), App("Maps", "com.maps"), App("Organic Maps", "app.organic"),
        App("YT Music", "com.yt"), App("Samsung Music", "com.sec"), App("Calendar", "com.samsung.calendar"), App("Calendar", "com.google.calendar"))

    private fun choose(query: String) = runCatching { chooseApp(query, apps).packageName }.getOrElse { it.message!! }

    @Test
    fun opensOnlyAClearMatch() {
        assertEquals("org.signal", choose("signal"))
        assertEquals("com.maps", choose("Maps"))
        assertEquals("app.organic", choose("organic"))
        assertEquals("com.google.calendar", choose("com.google.calendar"))
        assertEquals("com.google.calendar", choose("Calendar (com.google.calendar)"))
        assertEquals("Several apps match 'music': YT Music, Samsung Music. Ask the user which one.", choose("music"))
        assertTrue("Calendar (com.samsung.calendar), Calendar (com.google.calendar)" in choose("calendar"))
        assertEquals("No app called 'Signla'. Similar names: Signal.", choose("Signla"))
        assertEquals("No app called 'Netflix'.", choose("Netflix"))
        assertEquals("No app called 'X'.", choose("X"))
        assertEquals("No app called 'fire'. Similar names: Firefox.", choose("fire"))
    }
}
