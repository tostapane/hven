// The release app has no simulation, so a test message can't run: better to fail than to use the real phone.
package io.github.tostapane.hven

import java.time.ZonedDateTime
import kotlinx.serialization.json.JsonObject

@Suppress("UNUSED_PARAMETER")
internal class TestPhone(first: JsonObject, clock: () -> ZonedDateTime) {
    val phone: Phone get() = missing()
    val canPick = false
    fun now(): ZonedDateTime = missing()
    fun begin(turn: JsonObject): Unit = missing()
    fun answer(request: ToolResult.Pending): Boolean = missing()
    fun record(): JsonObject = missing()

    init { missing() }

    private fun missing(): Nothing = error("Only the debug app has a simulated phone.")
}
