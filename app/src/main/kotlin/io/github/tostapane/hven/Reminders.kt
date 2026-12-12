// Rings the reminders. Android holds one alarm, for the next reminder. refresh() shows what is due and sets
// that alarm again. It runs when the alarm goes off, when reminders change, and after a restart, a clock
// change or a change in Hven's notification settings.
package io.github.tostapane.hven

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime

object Reminders {
    private const val CHANNEL = "reminders"

    // False if the user turned off Hven's notifications or just the Reminders category.
    fun canShow(context: Context): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Reminders", NotificationManager.IMPORTANCE_HIGH))
        return manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(CHANNEL).importance != NotificationManager.IMPORTANCE_NONE
    }

    // Android 12+ can refuse exact alarms: reminders then ring late.
    fun canBeExact(context: Context) = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

    // One clock reading splits due from upcoming, so none falls in between. Due ones stay saved until they can be
    // shown. Then a repeating one moves to its next time: if it was missed several times, it still rings once.
    @Synchronized
    fun refresh(context: Context, store: Store) {
        val now = ZonedDateTime.now()
        val due = store.all("reminder").filter { it.isDue(now) }
        if (due.isNotEmpty() && canShow(context)) {
            due.forEach { show(context, it) }
            // An edit saved since the read above wins.
            for (item in due) store.replace(item,
                if (item.days.isEmpty()) null else item.copy(at = nextTime(item.days, item.at!!.toLocalTime(), now)))
        }
        setAlarm(context, store.all("reminder").filter { !it.isDue(now) }.minOfOrNull { it.ringTime(now.zone) })
    }

    private fun show(context: Context, reminder: Saved) {
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle("Reminder")
            .setContentText(reminder.text)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(reminder.id.toInt(), notification)
    }

    // Replaces the previous alarm, or cancels it when no reminder is left.
    private fun setAlarm(context: Context, time: Long?) {
        val alarms = context.getSystemService(AlarmManager::class.java)
        val ring = PendingIntent.getBroadcast(context, 0, Intent(context, ReminderReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)
        if (time == null) return alarms.cancel(ring)
        if (canBeExact(context)) alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, ring)
        else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, ring)
    }
}

// A local time that a clock change skips rings an hour later, on that day only.
internal fun ringTime(at: LocalDateTime, zone: ZoneId) = at.atZone(zone).toInstant().toEpochMilli()

internal fun Saved.ringTime(zone: ZoneId) = moment?.toEpochMilli() ?: ringTime(at!!, zone)

// These compare real moments. Local times alone are wrong around a clock change.
internal fun Saved.isDue(now: ZonedDateTime) = ringTime(now.zone) <= now.toInstant().toEpochMilli()

internal fun LocalDateTime.ringsAfter(now: ZonedDateTime) = ringTime(this, now.zone) > now.toInstant().toEpochMilli()

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Store(context).use { Reminders.refresh(context, it) }
}
