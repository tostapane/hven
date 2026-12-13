// The phone's readings, its flashlight, the media volume and the player's buttons. Nothing here needs the user's permission.
package io.github.tostapane.hven

import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.AudioManager.STREAM_MUSIC
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Environment
import android.os.StatFs
import android.view.KeyEvent

class PhoneDevice(private val context: Context) : Device {
    // Each reading is taken on its own, so one that fails doesn't hide the others.
    override fun status(): DeviceStatus {
        val battery = context.getSystemService(BatteryManager::class.java)
        return DeviceStatus(
            battery = read { battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 0..100 } },
            charging = read { battery.isCharging },
            wifi = read { context.getSystemService(WifiManager::class.java).isWifiEnabled },
            bluetooth = read { context.getSystemService(BluetoothManager::class.java).adapter.isEnabled },
            doNotDisturb = read {
                when (context.getSystemService(NotificationManager::class.java).currentInterruptionFilter) {
                    NotificationManager.INTERRUPTION_FILTER_UNKNOWN -> null
                    NotificationManager.INTERRUPTION_FILTER_ALL -> false
                    else -> true
                }
            },
            freeGb = read { StatFs(Environment.getDataDirectory().path).availableBytes / 1_000_000_000 },
        )
    }

    private fun <T> read(reading: () -> T?): T? = runCatching(reading).getOrNull()

    // Android turns the light off when Hven's process ends.
    override fun flashlight(on: Boolean): String? {
        try {
            val cameras = context.getSystemService(CameraManager::class.java)
            val camera = cameras.cameraIdList.firstOrNull {
                cameras.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return "This phone has no flashlight."
            cameras.setTorchMode(camera, on)
            return null
        } catch (e: CameraAccessException) {
            return "Couldn't switch the flashlight: the camera may be in use."
        } catch (e: IllegalArgumentException) {
            return "Couldn't switch the flashlight: the camera is no longer available."
        }
    }
}

class PhoneMedia(context: Context) : Media {
    private val audio = context.getSystemService(AudioManager::class.java)
    override val min get() = audio.getStreamMinVolume(STREAM_MUSIC)
    override val max get() = audio.getStreamMaxVolume(STREAM_MUSIC)

    override fun level() = audio.getStreamVolume(STREAM_MUSIC)

    override fun set(level: Int) = audio.setStreamVolume(STREAM_MUSIC, level, 0)

    override fun step(up: Boolean) = audio.adjustStreamVolume(STREAM_MUSIC, if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER, 0)

    // Android passes the button to the current or most recent player.
    override fun press(button: String) {
        val key = when (button) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            else -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
        }
        for (press in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) audio.dispatchMediaKeyEvent(KeyEvent(press, key))
    }
}
