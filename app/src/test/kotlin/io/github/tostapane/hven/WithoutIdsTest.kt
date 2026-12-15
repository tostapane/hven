// Checks what a step shows the user: Hven's ids go, the user's own text stays.
package io.github.tostapane.hven

import org.junit.Assert.assertEquals
import org.junit.Test

class WithoutIdsTest {
    @Test
    fun onlyHvensIds() {
        val notes = numbered(1, "Room #3: paint") + "\n" + numbered(2, "Shed\n#4: second coat")
        assertEquals("Room #3: paint\nShed\n  #4: second coat", withoutIds("find_notes", ToolResult.Success(notes)))
        val file = "#1: Agenda\n#2: Budget"
        assertEquals(file, withoutIds("read_file", ToolResult.Success(file)))
        assertEquals("a.txt (Documents/)", withoutIds("read_file", ToolResult.Error("#1: a.txt (Documents/)")))
    }
}
