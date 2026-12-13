// The user's real phone, as the tools see it. The simulated one is in the simulation module.
package io.github.tostapane.hven

import android.Manifest
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

fun androidPhone(context: Context, files: PhoneFiles): Phone {
    val store = Store(context)
    return Phone(
        clock = ModelConfig::now,
        permissions = { granted(context, it) },
        calendar = PhoneCalendar(context.contentResolver),
        contacts = PhoneContacts(context.contentResolver),
        storage = store,
        memories = store,
        reminders = PhoneAlarms(context, store),
        files = files,
        apps = PhoneApps(context),
        media = PhoneMedia(context),
        device = PhoneDevice(context),
        notifications = PhoneNotifications(context),
    )
}

// Before Android 13 notifications need no permission, but the user can still turn them off.
// Access to other apps' notifications is a switch in Android's settings, not a normal permission.
private fun granted(context: Context, permission: String): Boolean {
    val manager = context.getSystemService(NotificationManager::class.java)
    return when (permission) {
        Manifest.permission.POST_NOTIFICATIONS -> manager.areNotificationsEnabled()
        Manifest.permission.BIND_NOTIFICATION_LISTENER_SERVICE ->
            manager.isNotificationListenerAccessGranted(ComponentName(context, NotificationReader::class.java))
        else -> context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }
}
