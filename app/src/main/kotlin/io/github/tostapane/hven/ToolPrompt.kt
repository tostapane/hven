// One outstanding decision belongs to the chat, so rotating the phone cannot
// repeat a permission request or execute the same confirmation twice.
package io.github.tostapane.hven

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import kotlinx.coroutines.CompletableDeferred

class ToolPrompt(val request: ToolResult.Pending) {
    val answer = CompletableDeferred<Boolean>()
    var launched = false
}

// Only the Android grant counts. Returning from Settings retries the permission check once.
@Composable
fun ToolQuestion(prompt: ToolPrompt) {
    val activity = LocalActivity.current ?: return
    val cancel: () -> Unit = { prompt.answer.complete(false) }
    when (val request = prompt.request) {
        is ToolResult.ChooseCalendar -> Sheet(cancel) {
            ChoicePage("Which calendar?", "For this chat.", request.calendars.values.toList(), cancel) {
                request.select(request.calendars.keys.elementAt(it))
                prompt.answer.complete(true)
            }
        }
        is ToolResult.NeedsChoice -> Sheet(cancel) {
            ChoicePage("Which contact?", request.summary, request.options, cancel) {
                request.select(it)
                prompt.answer.complete(true)
            }
        }
        is ToolResult.NeedsConfirmation -> Sheet(cancel) {
            QuestionPage(question(request.summary, approval = false), cancel) { prompt.answer.complete(true) }
        }
        is ToolResult.NeedsApproval -> Sheet(cancel) {
            QuestionPage(question(request.summary, approval = true), cancel) { prompt.answer.complete(true) }
        }
        is ToolResult.NeedsPermission -> {
            // Notification access has no Android prompt: explain it and go straight to its settings page.
            val notifications = Manifest.permission.BIND_NOTIFICATION_LISTENER_SERVICE in request.permissions
            var settings by rememberSaveable { mutableStateOf(notifications && !prompt.launched) }
            val openSettings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
                prompt.answer.complete(true)
            }
            val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
                val granted = request.permissions.all { results[it] == true }
                if (results.any { (name, ok) -> !ok && !activity.shouldShowRequestPermissionRationale(name) }) settings = true
                else prompt.answer.complete(granted)
            }
            LaunchedEffect(prompt) {
                if (!prompt.launched) {
                    prompt.launched = true
                    if (!notifications) permission.launch(request.permissions.toTypedArray())
                }
            }
            val ask = if (notifications) Question("Let Hven read notifications?",
                "Turn on Hven on the next screen. It reads notifications only when you ask, on this phone, and doesn't store them.", "Open settings")
                else Question("Permission needed", "Android no longer asks for this one. You can allow it in Hven's settings.", "Open settings")
            if (settings) Sheet(cancel) {
                QuestionPage(ask, cancel) {
                    settings = false
                    val page = if (notifications) Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                        else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${activity.packageName}"))
                    try {
                        openSettings.launch(page)
                    } catch (e: ActivityNotFoundException) {
                        cancel()
                    }
                }
            }
        }
    }
}
