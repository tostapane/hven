// The computation tools, called as the model calls them. Here is Rome unless a test says otherwise.
package io.github.tostapane.hven

import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ComputeTest {
    private val tools = Tool.load(resource("tools.json"))

    private fun run(call: String, now: String = "2026-12-12T09:30", zone: String = "Europe/Rome"): String {
        val parsed = CallFormat.LFM.parse("<|tool_call_start|>[$call]<|tool_call_end|>", tools)!!
        val result = Compute.run(parsed, LocalDateTime.parse(now).atZone(ZoneId.of(zone)))
        return (if (result is ToolResult.Error) "Error: " else "") + result.line
    }

    private fun calculate(expression: String) = run("calculate(expression='$expression')").substringAfter(" = ")

    private fun assertError(result: String, about: String) = assertTrue(result, result.startsWith("Error: ") && about in result)

    @Test
    fun calculates() {
        val results = mapOf("84.60 / 3" to "28.2", "0.1 + 0.2" to "0.3", "100 / 3" to "33.333333", "100 / 3 * 3" to "100",
            "2 + 3 * (4 - 1)" to "11", "-(2 - 5) * 1000" to "3000", "84.60 * 15%" to "12.69", "1 / 8000000" to "0.000000125", "5 - 5" to "0",
            "1 / 3 * 3 - 1" to "0", "100000000000000000000 / 3 * 3 - 100000000000000000000" to "0")
        for ((expression, result) in results) assertEquals(result, calculate(expression))
    }

    @Test
    fun refusesExpressions() {
        for (zero in listOf("5 / (2 - 2)", "5 / (1 / 3 * 3 - 1)")) assertError(calculate(zero), "zero")
        for (unclear in listOf("100 + 15%", "100 - (15%)")) assertError(calculate(unclear), "percentage")
        for (invalid in listOf("2 +", "12 5", "1,200 * 2", "50 % 3", "two + 2", "3)")) assertError(calculate(invalid), "Can't compute")
        assertError(calculate("(2 + 3"), "closed")
        assertError(calculate("(".repeat(11) + "1" + ")".repeat(11)), "nested")
        assertError(calculate("1+".repeat(50) + "1"), "long")
    }

    @Test
    fun countsDays() {
        assertEquals("13 days until Friday 2026-12-25.", run("days_until(date='12-25')"))
        assertEquals("2 days until Wednesday 2028-03-01.", run("days_until(date='2028-03-01')", now = "2028-02-28T23:00"))
        assertEquals("Friday 2026-12-11 was 1 day ago.", run("days_until(date='2026-12-11')"))
        assertError(run("days_until(date='2027-02-29')"), "Can't read the date")
    }

    @Test
    fun converts() {
        assertEquals("350 fahrenheit = 176.67 celsius", run("convert(value=350, from_unit='fahrenheit', to_unit='celsius')"))
        assertEquals("-40 celsius = -40 fahrenheit", run("convert(value=-40, from_unit='celsius', to_unit='fahrenheit')"))
        assertEquals("5 mi = 8.05 km", run("convert(value=5, from_unit='mi', to_unit='km')"))
        assertEquals("1.234 kg = 1.234 kg", run("convert(value=1.234, from_unit='kg', to_unit='kg')"))
        assertError(run("convert(value=5, from_unit='kg', to_unit='km')"), "different things")
    }

    @Test
    fun tellsTimes() {
        assertEquals("Tokyo (Asia/Tokyo): Saturday 2026-12-12 17:30, 8 h ahead of here.", run("time_in(place='Tokyo')"))
        assertEquals("New Delhi (Asia/Kolkata): Saturday 2026-12-12 19:30, 4 h 30 min ahead of here, when it is 15:00 here today.",
            run("time_in(place='New Delhi', at='15:00')"))
        // New York changes its clocks before Rome: 5 hours apart instead of 6.
        assertTrue("5 h behind" in run("time_in(place='New York')", now = "2026-03-20T12:00"))
        assertError(run("time_in(place='Tokyo', at='02:30')", now = "2026-03-29T12:00"), "doesn't exist")
        val twice = run("time_in(place='Tokyo', at='02:30')", now = "2026-10-25T12:00").lines()
        assertTrue("09:30" in twice[0] && "first" in twice[0] && "10:30" in twice[1] && "second" in twice[1])
    }

    // The same instant is two different days in Rome and New York.
    @Test
    fun tellsTheDateAndTimeHere() {
        val call = ToolCall(tools.first { it.name == "current_datetime" }, JsonObject(emptyMap()))
        val rome = LocalDateTime.parse("2026-12-03T00:30:45").atZone(ZoneId.of("Europe/Rome"))
        assertEquals("Thursday 2026-12-03 00:30 Europe/Rome", Compute.run(call, rome).line)
        assertEquals("Wednesday 2026-12-02 18:30 America/New_York", Compute.run(call, rome.withZoneSameInstant(ZoneId.of("America/New_York"))).line)
    }

    @Test
    fun timesFromAnotherCity() {
        assertEquals("here (Europe/Rome): Saturday 2026-12-12 21:00, 6 h ahead of New York, when it is 15:00 in New York on Saturday 2026-12-12.",
            run("time_in(place='here', at='15:00', from='New York')"))
        // Today in the source city, which can be another day than here.
        assertTrue("Sunday 2026-12-13 01:00" in run("time_in(place='here', at='09:00', from='Tokyo')", now = "2026-12-12T23:00"))
        assertError(run("time_in(place='here', at='02:30', from='New York')", now = "2026-03-08T12:00"), "doesn't exist in New York")
        assertEquals(2, run("time_in(place='Tokyo', at='01:30', from='New York')", now = "2026-11-01T12:00").lines().size)
        assertError(run("time_in(place='here', from='New York')"), "Give at")
    }

    @Test
    fun findsCities() {
        assertEquals("America/Los_Angeles", zoneOf("Portland, Oregon").id)
        assertEquals("America/St_Johns", zoneOf("St. John's").id)
        assertEquals("America/Sao_Paulo", zoneOf("são paulo").id)
        assertError(run("time_in(place='Portland')"), "Portland Oregon, Portland Maine")
        for (unknown in listOf("Atlantis", "London, Ontario")) assertError(run("time_in(place='$unknown')"), "Unknown place")
        for (zone in cityZones.keys + sharedNames.values.flatMap { it.values }) ZoneId.of(zone)
    }
}
