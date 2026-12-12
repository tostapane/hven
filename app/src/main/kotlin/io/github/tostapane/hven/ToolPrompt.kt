// One outstanding decision belongs to the chat, so rotating the phone cannot
// repeat a permission request or execute the same confirmation twice.
package io.github.tostapane.hven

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
        is ToolResult.ChooseCalendar -> AlertDialog(
            onDismissRequest = cancel,
            title = { Text("Choose a calendar for this chat") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    for ((id, label) in request.calendars) {
                        TextButton(onClick = { request.select(id); prompt.answer.complete(true) }) { Text(label) }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = cancel) { Text("Cancel") } },
        )
        is ToolResult.NeedsConfirmation -> AlertDialog(
            onDismissRequest = cancel,
            title = { Text("Confirm action") },
            text = { Text(request.summary, Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = { prompt.answer.complete(true) }) { Text("Confirm") } },
            dismissButton = { TextButton(onClick = cancel) { Text("Cancel") } },
        )
        is ToolResult.NeedsPermission -> {
            var settings by rememberSaveable { mutableStateOf(false) }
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
                    permission.launch(request.permissions.toTypedArray())
                }
            }
            if (settings) AlertDialog(
                onDismissRequest = cancel,
                title = { Text("Permission unavailable") },
                text = { Text("You can grant access in Hven’s app settings.") },
                confirmButton = {
                    TextButton(onClick = {
                        settings = false
                        openSettings.launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:${activity.packageName}")))
                    }) { Text("Settings") }
                },
                dismissButton = { TextButton(onClick = cancel) { Text("Cancel") } },
            )
        }
    }
}
