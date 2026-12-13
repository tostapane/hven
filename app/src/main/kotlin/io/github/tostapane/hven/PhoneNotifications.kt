// Reads the notifications on the phone when the user asks, and only then: Hven connects to Android's listener,
// reads once and disconnects. Nothing is stored.
package io.github.tostapane.hven

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

private const val CONNECT_SECONDS = 2L

// Android calls this once connected. Without a waiting request (too late, or Android connected it on its own)
// it only disconnects. The lock keeps a new request from meeting a connection that is closing.
class NotificationReader : NotificationListenerService() {
    override fun onListenerConnected(): Unit = synchronized(lock) {
        val request = waiting
        waiting = null
        try {
            request?.complete(activeNotifications ?: emptyArray())
        } catch (e: RuntimeException) {
            request?.completeExceptionally(e)
        } finally {
            val _ = runCatching { requestUnbind() } // fails if access was just revoked: Android disconnects it then
        }
    }

    companion object {
        private val lock = Any()
        private var waiting: CompletableFuture<Array<StatusBarNotification>>? = null

        // Call from the model thread: waits for the connection, which arrives on the main thread. Null on failure.
        fun read(context: Context): Array<StatusBarNotification>? {
            val request = CompletableFuture<Array<StatusBarNotification>>()
            return try {
                synchronized(lock) {
                    waiting = request
                    requestRebind(ComponentName(context, NotificationReader::class.java))
                }
                request.get(CONNECT_SECONDS, TimeUnit.SECONDS)
            } catch (e: TimeoutException) {
                null
            } catch (e: ExecutionException) {
                null
            } catch (e: SecurityException) {
                null
            } finally {
                synchronized(lock) { if (waiting === request) waiting = null }
            }
        }
    }
}

class PhoneNotifications(private val context: Context) : Notifications {
    // One malformed notification must not hide the others.
    override fun read(): List<Notice>? = NotificationReader.read(context)?.mapNotNull { runCatching { notice(it) }.getOrNull() }

    // Null for what isn't news: Hven's own, summaries of a group, ongoing ones (music, downloads) and empty ones.
    private fun notice(item: StatusBarNotification): Notice? {
        val notification = item.notification
        if (item.packageName == context.packageName || item.isOngoing) return null
        if (notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
        val title = notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return null
        val manager = context.packageManager
        val app = runCatching { manager.getApplicationLabel(manager.getApplicationInfo(item.packageName, 0)).toString() }
        return Notice(app.getOrDefault(item.packageName), title, text,
            LocalDateTime.ofInstant(Instant.ofEpochMilli(item.postTime), ZoneId.systemDefault()))
    }
}
