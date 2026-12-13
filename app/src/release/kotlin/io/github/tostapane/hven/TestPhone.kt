// The release app has no simulation, so a test message can't run: better to fail than to use the real phone.
package io.github.tostapane.hven

import java.time.ZonedDateTime

internal fun testPhone(clock: () -> ZonedDateTime): Phone = error("Only the debug app has a simulated phone.")
