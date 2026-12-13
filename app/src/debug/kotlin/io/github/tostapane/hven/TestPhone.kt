// The phone that test messages use: the simulated one, only in debug builds.
package io.github.tostapane.hven

import java.time.ZonedDateTime

internal fun testPhone(clock: () -> ZonedDateTime): Phone = simulatedPhone(clock)
