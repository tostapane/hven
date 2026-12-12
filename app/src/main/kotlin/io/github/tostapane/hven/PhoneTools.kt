// The phone's status, the flashlight and the settings pages. Nothing here needs the user's permission.
// Apps can't switch Wi-Fi, Bluetooth and the like themselves, so open_settings only opens the right page.
package io.github.tostapane.hven

import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Environment
import android.os.StatFs
import android.provider.Settings

private const val TEST_STATUS =
    "Battery 80%, not charging. Wi-Fi on. Bluetooth off. Do not disturb off. Media volume 50%. Free storage 23 GB."

class PhoneTools(private val context: Context) {
    private val panels = mapOf(
        "wifi" to Settings.ACTION_WIFI_SETTINGS,
        "bluetooth" to Settings.ACTION_BLUETOOTH_SETTINGS,
        "dnd" to Settings.ACTION_ZEN_MODE_PRIORITY_SETTINGS,
        "airplane" to Settings.ACTION_AIRPLANE_MODE_SETTINGS,
        "location" to Settings.ACTION_LOCATION_SOURCE_SETTINGS,
        "battery" to Settings.ACTION_BATTERY_SAVER_SETTINGS,
        "display" to Settings.ACTION_DISPLAY_SETTINGS,
        "sound" to Settings.ACTION_SOUND_SETTINGS,
    )

    fun settings(panel: String) = PhoneIntent(Intent(panels.getValue(panel)), "Opening the $panel settings. The user makes the change there.")

    // Each reading is taken on its own: one that fails is "unknown" and the others still show.
    fun status(preview: Boolean): ToolResult.Finished {
        if (preview) return ToolResult.Success(TEST_STATUS)
        val battery = context.getSystemService(BatteryManager::class.java)
        val level = read { battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 0..100 }?.let { "$it%" } }
        val charging = runCatching { if (battery.isCharging) "charging" else "not charging" }.getOrDefault("charging unknown")
        val wifi = read { onOff(context.getSystemService(WifiManager::class.java).isWifiEnabled) }
        val bluetooth = read { onOff(context.getSystemService(BluetoothManager::class.java).adapter.isEnabled) }
        val dnd = read {
            when (context.getSystemService(NotificationManager::class.java).currentInterruptionFilter) {
                NotificationManager.INTERRUPTION_FILTER_UNKNOWN -> null
                NotificationManager.INTERRUPTION_FILTER_ALL -> "off"
                else -> "on"
            }
        }
        val volume = read {
            val audio = context.getSystemService(AudioManager::class.java)
            "${audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}%"
        }
        val storage = read { "${StatFs(Environment.getDataDirectory().path).availableBytes / 1_000_000_000} GB" }
        return ToolResult.Success("Battery $level, $charging. Wi-Fi $wifi. Bluetooth $bluetooth. Do not disturb $dnd. " +
            "Media volume $volume. Free storage $storage.")
    }

    private fun read(reading: () -> String?) = runCatching(reading).getOrNull() ?: "unknown"

    private fun onOff(on: Boolean) = if (on) "on" else "off"

    // Android turns the light off when Hven's process ends.
    fun flashlight(on: Boolean, preview: Boolean): ToolResult.Finished {
        if (!preview) try {
            val cameras = context.getSystemService(CameraManager::class.java)
            val camera = cameras.cameraIdList.firstOrNull {
                cameras.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return ToolResult.Error("This phone has no flashlight.")
            cameras.setTorchMode(camera, on)
        } catch (e: CameraAccessException) {
            return ToolResult.Error("Couldn't switch the flashlight: the camera may be in use.")
        } catch (e: IllegalArgumentException) {
            return ToolResult.Error("Couldn't switch the flashlight: the camera is no longer available.")
        }
        return ToolResult.Success("Flashlight ${onOff(on)}.")
    }
}
