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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import kotlinx.coroutines.CompletableDeferred

class ToolPrompt(val request: ToolResult.Pending) {
    val answer = CompletableDeferred<Boolean>()
    var launched = false
}

// Only the Android grant counts. Returning from Settings retries the permission check once.
@Composable
fun ToolDialog(prompt: ToolPrompt) {
    val activity = LocalActivity.current ?: return
    val cancel: () -> Unit = { prompt.answer.complete(false) }
    when (val request = prompt.request) {
        is ToolResult.ChooseCalendar -> ChoiceDialog("Choose a calendar for this chat", null, request.calendars.values.toList(), cancel) {
            request.select(request.calendars.keys.elementAt(it))
            prompt.answer.complete(true)
        }
        is ToolResult.NeedsChoice -> ChoiceDialog("Choose the contact to save", request.summary, request.options, cancel) {
            request.select(it)
            prompt.answer.complete(true)
        }
        is ToolResult.NeedsConfirmation -> ConfirmDialog(request.summary, prompt, cancel)
        is ToolResult.NeedsApproval -> ConfirmDialog(request.summary, prompt, cancel)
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
            if (settings) AlertDialog(
                onDismissRequest = cancel,
                title = { Text(if (notifications) "Let Hven read notifications?" else "Permission unavailable") },
                text = {
                    Text(if (notifications) "Turn on Hven on the next screen. It reads notifications only when you ask, on this phone, and doesn't store them."
                        else "You can grant access in Hven’s app settings.")
                },
                confirmButton = {
                    TextButton(onClick = {
                        settings = false
                        val page = if (notifications) Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                            else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${activity.packageName}"))
                        try {
                            openSettings.launch(page)
                        } catch (e: ActivityNotFoundException) {
                            cancel()
                        }
                    }) { Text("Settings") }
                },
                dismissButton = { TextButton(onClick = cancel) { Text("Cancel") } },
            )
        }
    }
}

// One tap picks an option.
@Composable
private fun ChoiceDialog(title: String, summary: String?, options: List<String>, cancel: () -> Unit, pick: (Int) -> Unit) = AlertDialog(
    onDismissRequest = cancel,
    title = { Text(title) },
    text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            if (summary != null) Text(summary)
            options.forEachIndexed { index, option -> TextButton(onClick = { pick(index) }) { Text(option) } }
        }
    },
    confirmButton = {},
    dismissButton = { TextButton(onClick = cancel) { Text("Cancel") } },
)

@Composable
private fun ConfirmDialog(summary: String, prompt: ToolPrompt, cancel: () -> Unit) = AlertDialog(
    onDismissRequest = cancel,
    title = { Text("Confirm action") },
    text = { Text(summary, Modifier.verticalScroll(rememberScrollState())) },
    confirmButton = { TextButton(onClick = { prompt.answer.complete(true) }) { Text("Confirm") } },
    dismissButton = { TextButton(onClick = cancel) { Text("Cancel") } },
)
