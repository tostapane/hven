// The volume tool on the simulated player and on one that refuses, the status line, and the percentage to level conversion.
package io.github.tostapane.hven

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaToolsTest {
    private val media = SimulatedMedia()

    private fun volume(direction: String? = null, percent: Int? = null) = media.change(direction, percent)

    @Test
    fun volumeIsReadBack() {
        assertEquals("Media volume 80%.", volume(percent = 80).line)
        assertEquals(80, media.percent())
        assertEquals("Media volume 90%.", volume("up").line)
        assertEquals("Media volume 100%.", volume("up").line)
        assertEquals("Media volume is already at its highest, 100%.", volume("up").line)
        for ((direction, percent) in listOf(null to null, "down" to 101, null to 101))
            assertTrue(volume(direction, percent) is ToolResult.Error)
        assertEquals(100, media.percent())
        assertEquals("Media volume 20%.", volume("down", 20).line) // "down to 20"
    }

    @Test
    fun refusedVolume() {
        val stuck = object : Media by media { override fun set(level: Int) {} }
        assertEquals("Android didn't allow that level. Media volume is 50%.", stuck.change(null, 80).line)
        val denied = object : Media by media { override fun step(up: Boolean) = throw SecurityException() }
        assertEquals("Android denied the volume change. Media volume is 50%.", denied.change("up", null).line)
    }

    @Test
    fun statusShowsWhatItCouldRead() {
        assertEquals("Battery 80%, not charging. Wi-Fi on. Bluetooth off. Do not disturb off. Media volume 50%. Free storage 23 GB.",
            statusText(SimulatedDevice().status(), media))
        val broken = object : Media by media { override fun level() = error("no audio") }
        assertEquals("Battery unknown, charging unknown. Wi-Fi unknown. Bluetooth unknown. Do not disturb unknown. Media volume unknown. Free storage unknown.",
            statusText(DeviceStatus(null, null, null, null, null, null), broken))
    }

    @Test
    fun percentToPhoneLevel() {
        assertEquals(listOf(0, 1, 8, 12, 15), listOf(0, 1, 50, 80, 100).map { volumeLevel(it, 0, 15) })
    }
}
