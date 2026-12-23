// The volume and the buttons of the music player, the phone's status and the flashlight.
package io.github.tostapane.hven

import kotlin.math.roundToInt

// The media volume in percent.
internal fun Media.percent() = (level() * 100f / max).roundToInt()

// One step up or down, or a percentage. The ringer stays as it is. The phone can refuse a change or allow only
// part of it (hearing protection, fixed volume), so the reply has the volume read back afterwards.
internal fun Media.change(asked: String?, percent: Int?): ToolResult.Finished {
    val direction = asked.takeIf { percent == null } // "down to 30": the percent says it all
    if ((direction == null) == (percent == null)) return ToolResult.Error("Give either a direction or a percent.")
    if (percent != null && percent !in 0..100) return ToolResult.Error("The percent must be from 0 to 100.")
    val before = level()
    val target = percent?.let { volumeLevel(it, min, max) }
    val up = direction == "up"
    try {
        if (target != null) set(target) else step(up)
    } catch (e: SecurityException) {
        return ToolResult.Error("Android denied the volume change. Media volume is ${percent()}%.")
    }
    val after = level()
    val now = percent()
    return when {
        target != null && after != target -> ToolResult.Error("Android didn't allow that level. Media volume is $now%.")
        target == null && after == before && before == (if (up) max else min) ->
            ToolResult.Success("Media volume is already at its ${if (up) "highest" else "lowest"}, $now%.")
        target == null && after == before -> ToolResult.Error("Android didn't change the media volume. It is $now%.")
        else -> ToolResult.Success("Media volume $now%.")
    }
}

// The phone's volume level closest to a percentage. Only 0% is silent.
internal fun volumeLevel(percent: Int, min: Int, max: Int) =
    if (percent == 0) min else (percent * max / 100f).roundToInt().coerceIn(maxOf(min, 1), max)

// Nobody says whether a player reacted to a button.
internal fun Media.control(action: String): ToolResult.Finished {
    press(action)
    return ToolResult.Success("Sent '$action' to the media player. Hven can't see whether it reacted.")
}

// A reading that failed is "unknown" and the others still show.
internal fun statusText(status: DeviceStatus, media: Media): String {
    fun onOff(on: Boolean?) = on?.let(::onOff) ?: "unknown"
    val charging = when (status.charging) { true -> "charging"; false -> "not charging"; null -> "charging unknown" }
    val volume = runCatching { "${media.percent()}%" }.getOrDefault("unknown")
    return "Battery ${status.battery?.let { "$it%" } ?: "unknown"}, $charging. Wi-Fi ${onOff(status.wifi)}. " +
        "Bluetooth ${onOff(status.bluetooth)}. Do not disturb ${onOff(status.doNotDisturb)}. " +
        "Media volume $volume. Free storage ${status.freeGb?.let { "$it GB" } ?: "unknown"}."
}

internal fun Device.switchLight(on: Boolean): ToolResult.Finished =
    flashlight(on)?.let { ToolResult.Error(it) } ?: ToolResult.Success("Flashlight ${onOff(on)}.")

private fun onOff(on: Boolean) = if (on) "on" else "off"
