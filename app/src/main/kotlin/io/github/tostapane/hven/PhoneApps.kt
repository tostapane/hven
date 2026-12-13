// Opens other apps for the tools: turns each request (AppActions.kt in core) into an Android Intent and launches it.
// The only place that starts another app for the model. It is never part of a test.
package io.github.tostapane.hven

import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import android.provider.ContactsContract.Contacts
import android.provider.ContactsContract.Intents.Insert
import android.provider.MediaStore
import android.provider.Settings
import kotlinx.coroutines.delay

private const val SEARCH_URL = "https://duckduckgo.com/?q="
private const val SETTLE_MS = 500L // Android hides Hven well within this when another app opens

private val messengers = mapOf("whatsapp" to "com.whatsapp", "telegram" to "org.telegram.messenger", "signal" to "org.thoughtcrime.securesms")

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

class PhoneApps(private val context: Context) : Apps {
    // Every app in the launcher except Hven. The manifest's <queries> makes them visible.
    override fun installed(): List<App> {
        val manager = context.packageManager
        return manager.queryIntentActivities(launcherIntent(), 0).map { it.activityInfo }
            .filter { it.packageName != context.packageName }
            .map { App(it.loadLabel(manager).toString(), it.packageName, it.name) }
    }

    override fun open(request: AppRequest): String? = try {
        context.startActivity(intent(request).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        null
    } catch (e: ActivityNotFoundException) {
        "No app on this phone can handle that request."
    } catch (e: SecurityException) {
        "Android denied access."
    }

    // Waits to see whether the other app left Hven on screen, or showed something of its own.
    override suspend fun keptScreen(): Boolean {
        delay(SETTLE_MS)
        repeat(10) { if (!MainActivity.onScreen) delay(SETTLE_MS) }
        return MainActivity.onScreen
    }

    private fun launcherIntent() = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)

    private fun intent(request: AppRequest): Intent = when (request) {
        is AppRequest.Timer -> Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, request.seconds)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            .apply { if (request.label.isNotEmpty()) putExtra(AlarmClock.EXTRA_MESSAGE, request.label) }
        // Without a timer's own address, which other apps can't get, the clock stops every ringing timer.
        AppRequest.StopRingingTimers -> Intent(AlarmClock.ACTION_DISMISS_TIMER)
        AppRequest.ShowTimers -> Intent(AlarmClock.ACTION_SHOW_TIMERS)
        // Android counts the days from Sunday = 1.
        is AppRequest.Alarm -> Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, request.time.hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, request.time.minute)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            .apply { if (request.days.isNotEmpty()) putIntegerArrayListExtra(AlarmClock.EXTRA_DAYS, ArrayList(request.days.map { it.value % 7 + 1 })) }
        is AppRequest.Call -> Intent(Intent.ACTION_CALL, Uri.fromParts("tel", request.number, null))
        is AppRequest.NewContact -> Intent(Intent.ACTION_INSERT, Contacts.CONTENT_URI)
            .putExtra(Insert.NAME, request.name).putExtra(Insert.PHONE, request.number)
            .apply { request.email?.let { putExtra(Insert.EMAIL, it) } }
        is AppRequest.Draft -> draft(request)
        is AppRequest.Email -> email(request)
        is AppRequest.Navigate -> Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(request.destination)))
        is AppRequest.WebSearch -> Intent(Intent.ACTION_VIEW, Uri.parse(SEARCH_URL + Uri.encode(request.query)))
        is AppRequest.Open -> launcherIntent().setClassName(request.app.packageName, request.app.activity)
        // The app that opens or receives the file may read this one file only.
        is AppRequest.OpenFile -> Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(request.file.address), request.type)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        is AppRequest.ShareFile -> shareFile(request.file)
        is AppRequest.ShareText -> chooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, request.text))
        is AppRequest.PlayMusic -> Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
            .putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
            .putExtra(SearchManager.QUERY, request.query)
        is AppRequest.Settings -> Intent(panels.getValue(request.panel))
    }

    // Pin chat links to the requested app so a browser never receives private draft text.
    private fun draft(request: AppRequest.Draft): Intent {
        val (app, number, text) = request
        if (app == "sms") return Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${number.orEmpty()}"))
            .putExtra("sms_body", text).putExtra(Intent.EXTRA_TEXT, text)
        val target = messengers.getValue(app)
        if (number == null) return Intent(Intent.ACTION_SEND).setPackage(target).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        val digits = number.removePrefix("+")
        val base = if (app == "whatsapp") "https://wa.me/$digits" else "tg://resolve?phone=$digits"
        return Intent(Intent.ACTION_VIEW, Uri.parse(base).buildUpon().appendQueryParameter("text", text).build()).setPackage(target)
    }

    // Use mailto so only mail applications handle this draft.
    private fun email(request: AppRequest.Email): Intent {
        val (to, subject, body) = request
        val uri = Uri.parse("mailto:${Uri.encode(to, "@")}?subject=${Uri.encode(subject)}&body=${Uri.encode(body)}")
        return Intent(Intent.ACTION_SENDTO, uri).putExtra(Intent.EXTRA_SUBJECT, subject).putExtra(Intent.EXTRA_TEXT, body)
            .apply { if (to.isNotEmpty()) putExtra(Intent.EXTRA_EMAIL, arrayOf(to)) }
    }

    private fun shareFile(file: PhoneFile): Intent {
        val uri = Uri.parse(file.address)
        val type = runCatching { context.contentResolver.getType(uri) }.getOrNull() ?: "application/octet-stream"
        val send = Intent(Intent.ACTION_SEND).setType(type).putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri(file.name.original, uri)
        return chooser(send)
    }

    // Android's share menu, without Hven itself.
    private fun chooser(send: Intent) = Intent.createChooser(send, null)
        .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(context, MainActivity::class.java)))
}
