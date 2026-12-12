// The volume in test messages, which must never reach the phone's audio, and the percentage to level conversion.
package io.github.tostapane.hven

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaToolsTest {
    private val media = MediaTools { error("Tests must not touch the phone's audio") }

    private fun volume(direction: String? = null, percent: Int? = null) = media.volume(direction, percent, preview = true)

    @Test
    fun testVolumeIsKeptUntilNewChat() {
        assertEquals("Media volume 80%.", volume(percent = 80).line)
        assertEquals(80, media.percent(preview = true))
        assertEquals("Media volume 90%.", volume("up").line)
        assertEquals("Media volume 100%.", volume("up").line)
        assertEquals("Media volume is already at its highest, 100%.", volume("up").line)
        for ((direction, percent) in listOf(null to null, "up" to 20, null to 101))
            assertTrue(volume(direction, percent) is ToolResult.Error)
        assertEquals(100, media.percent(preview = true))
        media.forget()
        assertEquals(50, media.percent(preview = true))
    }

    @Test
    fun percentToPhoneLevel() {
        assertEquals(listOf(0, 1, 8, 12, 15), listOf(0, 1, 50, 80, 100).map { volumeLevel(it, 0, 15) })
    }
}
