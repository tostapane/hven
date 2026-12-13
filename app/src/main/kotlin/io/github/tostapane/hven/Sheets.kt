// The sheets that slide up from the bottom: models, numbers, folders, and the one decision Hven waits for.
package io.github.tostapane.hven

import android.net.Uri
import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import java.util.Locale

// Swiping a sheet down, or a tap outside, closes it.
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun Sheet(onClose: () -> Unit, page: @Composable () -> Unit) = ModalBottomSheet(
    onDismissRequest = onClose,
    sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp),
    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    contentColor = MaterialTheme.colorScheme.onSurface,
    dragHandle = { Box(Modifier.padding(top = 12.dp).size(32.dp, 2.dp).background(MaterialTheme.colorScheme.outline)) },
) { page() }

// What is inside a sheet.
@Composable
internal fun SheetPage(title: String, content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 20.dp),
) {
    Text(title, Modifier.padding(bottom = 12.dp), style = MaterialTheme.typography.headlineSmall)
    content()
}

@Composable
internal fun Hairline(modifier: Modifier = Modifier) = HorizontalDivider(modifier, 1.dp, MaterialTheme.colorScheme.outlineVariant)

// A quieter explanation under a title.
@Composable
internal fun Explanation(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier, MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)

@Composable
internal fun MainButton(text: String, modifier: Modifier = Modifier, destructive: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Button(onClick, modifier.heightIn(min = 48.dp), enabled, colors = ButtonDefaults.buttonColors(
        containerColor = if (destructive) colors.error else colors.primary, contentColor = if (destructive) colors.onError else colors.onPrimary,
    )) { Text(text) }
}

@Composable
internal fun QuietButton(text: String, modifier: Modifier = Modifier, destructive: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    TextButton(onClick, modifier.heightIn(min = 48.dp), enabled, colors = ButtonDefaults.textButtonColors(
        contentColor = if (destructive) colors.error else colors.primary,
    )) { Text(text) }
}

// The two answers of a decision, the safe one first.
@Composable
private fun Answers(no: String, yes: String, destructive: Boolean, onNo: () -> Unit, onYes: () -> Unit) = Row(
    Modifier.fillMaxWidth().padding(top = 24.dp), Arrangement.spacedBy(12.dp),
) {
    QuietButton(no, Modifier.weight(1f), onClick = onNo)
    MainButton(yes, Modifier.weight(1f), destructive, onClick = onYes)
}

// "LFM2.5 8B-A1B" to "LFM2.5 8B A1B", and "q4_0-it" to "Q4_0".
internal fun shownName(fileName: String): Pair<String, String> =
    modelName(fileName).let { (name, quantization) -> name.replace('-', ' ') to quantization.removeSuffix("-it").uppercase(Locale.US) }

// The installed models, each file once. A chat in progress closes with a switch, so that asks first.
@Composable
internal fun ModelsPage(
    models: List<InstalledModel>, active: String?, chatOpen: Boolean, showReasoning: Boolean,
    onSwitch: (ModelConfig) -> Unit, onShowReasoning: (Boolean) -> Unit, onClose: () -> Unit,
) {
    var chosen by remember { mutableStateOf<ModelConfig?>(null) }
    chosen?.let { model ->
        SheetPage("Start a new chat?") {
            Explanation("Switching to ${shownName(model.fileName).first} closes this chat. Your memories and the text you are writing stay.")
            Answers("Cancel", "Switch", destructive = false, onNo = { chosen = null }, onYes = { onSwitch(model) })
        }
        return
    }
    SheetPage("Model") {
        for (model in models.sortedByDescending { it.config.fileName == active }) {
            val (name, quantization) = shownName(model.config.fileName)
            val isActive = model.config.fileName == active
            Row(
                Modifier.fillMaxWidth().clickable(role = Role.Button) {
                    if (isActive) onClose() else if (chatOpen) chosen = model.config else onSwitch(model.config)
                }.padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(name, style = MaterialTheme.typography.titleMedium)
                    Text("$quantization, ${"%.2f GB".format(Locale.US, model.bytes / 1e9)}",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                }
                if (isActive) Icon(Icons.check, "In use", Modifier.size(22.dp), MaterialTheme.colorScheme.primary)
            }
            Hairline()
        }
        Row(
            Modifier.fillMaxWidth().padding(top = 12.dp).toggleable(showReasoning, role = Role.Switch, onValueChange = onShowReasoning).padding(vertical = 8.dp),
            Arrangement.spacedBy(16.dp), Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Show thinking", style = MaterialTheme.typography.titleMedium)
                Explanation("Only changes what you see, not how the model works.")
            }
            Switch(showReasoning, null, colors = SwitchDefaults.colors(
                uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant, uncheckedBorderColor = MaterialTheme.colorScheme.outline,
                uncheckedThumbColor = MaterialTheme.colorScheme.outline,
            ))
        }
    }
}

// Every number, read again each second while the sheet is open.
@Composable
internal fun NumbersPage(read: () -> List<SettingsGroup>) {
    var groups by remember { mutableStateOf(read()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            groups = read()
        }
    }
    SheetPage("Numbers") {
        for (group in groups) {
            Text(group.title, Modifier.padding(top = 12.dp, bottom = 4.dp), style = MaterialTheme.typography.titleLarge)
            for ((name, value) in group.rows) {
                Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), Arrangement.spacedBy(16.dp)) {
                    Text(name, Modifier.weight(1f), MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                    Text(value, textAlign = TextAlign.End, style = MaterialTheme.typography.labelMedium)
                }
            }
            Hairline(Modifier.padding(top = 8.dp))
        }
    }
}

// The folders Hven may search. Android's own picker adds one.
@Composable
internal fun FoldersPage(folders: List<Uri>, onAdd: () -> Unit, onRemove: (Uri) -> Unit) = SheetPage("Folders") {
    Explanation("Hven can search and read the text files in these folders. Removing a folder here doesn't touch your files.",
        Modifier.padding(bottom = 8.dp))
    for (folder in folders) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(folderName(folder), Modifier.weight(1f).padding(vertical = 12.dp))
            QuietButton("Remove") { onRemove(folder) }
        }
        Hairline()
    }
    MainButton("Add a folder", Modifier.fillMaxWidth().padding(top = 20.dp), onClick = onAdd)
}

// How a decision is asked: a short question, exactly what will happen, and a button that names the action.
internal class Question(val title: String, val details: String, val button: String, val destructive: Boolean = false)

// summary: what the tool shows before acting. approval: it asks only because this chat contains shared text.
internal fun question(summary: String, approval: Boolean): Question {
    val first = summary.lineSequence().first()
    val details = withoutIds(summary.substringAfter('\n', "")).trim()
    val verb = first.substringBefore(' ').removeSuffix(":")
    return when {
        approval -> Question("$first?", details, "Allow")
        verb == "Call" -> Question("Start this call?", first.removePrefix("Call ").removeSuffix("?"), "Call")
        verb in setOf("Delete", "Forget", "Change", "Edit", "Remember") -> Question(
            if (first.endsWith(":")) "$verb this?" else "$first?", details,
            if (verb == "Delete" || verb == "Forget") verb else "Save", destructive = verb == "Delete" || verb == "Forget",
        )
        else -> Question("Go ahead?", withoutIds(summary), "Confirm")
    }
}

// Waits for one clear yes. The first 0.4 s don't count: the sheet may have slid under a finger that was tapping.
@Composable
internal fun QuestionPage(question: Question, onNo: () -> Unit, onYes: () -> Unit) {
    val opened = remember { SystemClock.uptimeMillis() }
    SheetPage(question.title) {
        if (question.details.isNotEmpty()) Text(question.details)
        Answers("Cancel", question.button, question.destructive, onNo) { if (SystemClock.uptimeMillis() - opened > 400) onYes() }
    }
}

// One tap picks an option.
@Composable
internal fun ChoicePage(title: String, summary: String?, options: List<String>, onNo: () -> Unit, onPick: (Int) -> Unit) {
    val opened = remember { SystemClock.uptimeMillis() }
    SheetPage(title) {
        if (summary != null) Explanation(withoutIds(summary), Modifier.padding(bottom = 8.dp))
        options.forEachIndexed { index, option ->
            Text(option, Modifier.fillMaxWidth().clickable(role = Role.Button) { if (SystemClock.uptimeMillis() - opened > 400) onPick(index) }
                .padding(vertical = 14.dp))
            Hairline()
        }
        QuietButton("Cancel", Modifier.align(Alignment.CenterHorizontally).padding(top = 12.dp), onClick = onNo)
    }
}
