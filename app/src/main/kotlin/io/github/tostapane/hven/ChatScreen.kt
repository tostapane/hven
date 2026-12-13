// The chat screen: the model on top, the conversation or the empty observatory, and the line to write on.
package io.github.tostapane.hven

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.KeyboardOptions

private val MARGIN = 20.dp

private enum class Open { MODELS, NUMBERS, MEMORY, FOLDERS }

// onDashboard: during a benchmark the chat can only be read, and this goes back to the dashboard.
@Composable
fun ChatScreen(chat: ChatViewModel, onDashboard: (() -> Unit)? = null) = HvenTheme {
    val colors = MaterialTheme.colorScheme
    var draft by rememberSaveable { mutableStateOf("") }
    var sheet by rememberSaveable { mutableStateOf<Open?>(null) }
    CompositionLocalProvider(LocalContentColor provides colors.onBackground, LocalTextStyle provides MaterialTheme.typography.bodyLarge) {
        Column(Modifier.fillMaxSize().background(colors.background).windowInsetsPadding(WindowInsets.safeDrawing)) {
            TopBar(chat, onDashboard, onOpen = { sheet = it })
            if (chat.temporary) Strip("Temporary chat. Hven doesn't use or save memories here.")
            if (chat.asksFirst) Strip("This chat contains shared text, so Hven asks before every action.")
            if (chat.messages.isEmpty()) {
                Observatory(chat.stage, chat.progress, chat.status, chat.modelsFolder, { sheet = Open.MODELS }, chat::retry, chat::findModels, Modifier.weight(1f))
            } else {
                Conversation(chat, Modifier.weight(1f))
            }
            if (chat.status.isNotEmpty() && chat.stage != Stage.FAILED) {
                Text(chat.status, Modifier.padding(horizontal = MARGIN, vertical = 4.dp), colors.error, style = MaterialTheme.typography.bodyMedium)
            }
            Numbers(chat.stats) { sheet = Open.NUMBERS }
            if (onDashboard == null) {
                chat.attachment?.let { Attachment(it, chat::removeAttachment) }
                Composer(draft, if (chat.attachment == null) "Ask Hven" else "What should Hven do with it?", { draft = it },
                    generating = chat.generating, canSend = chat.ready && draft.isNotBlank(),
                    onSend = { chat.send(draft); draft = "" }, onStop = chat::stop)
            }
        }
        if (onDashboard == null) {
            OpenSheet(chat, sheet) { sheet = null }
            chat.prompt?.let { key(it) { ToolQuestion(it) } }
        }
    }
}

@Composable
private fun OpenSheet(chat: ChatViewModel, sheet: Open?, close: () -> Unit) {
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) chat.addFolder(tree)
    }
    if (sheet != null) Sheet(close) {
        when (sheet) {
            Open.MODELS -> ModelsPage(chat.models, chat.modelFileName, chat.messages.isNotEmpty(), chat.showReasoning,
                onSwitch = { chat.switchTo(it); close() }, onShowReasoning = chat::showReasoning, onClose = close)
            Open.NUMBERS -> NumbersPage(chat::details)
            Open.MEMORY -> MemoryPage(chat.memories, chat.memoryError, chat::editMemory, chat::forgetMemories)
            Open.FOLDERS -> FoldersPage(chat.folders, { pickFolder.launch(null) }, chat::removeFolder)
        }
    }
}

@Composable
private fun TopBar(chat: ChatViewModel, onDashboard: (() -> Unit)?, onOpen: (Open) -> Unit) = Row(
    Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically,
) {
    if (onDashboard != null) BarButton(Icons.back, "Dashboard", onClick = onDashboard) else Menu(chat, onOpen)
    val name = chat.modelFileName?.let { shownName(it).first.replace(Regex(""" A\d+B$"""), "") }
    Row(
        Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
            .clickable(enabled = onDashboard == null && chat.models.isNotEmpty(), onClickLabel = "Choose a model", role = Role.Button) { onOpen(Open.MODELS) }
            .heightIn(min = 48.dp),
        Arrangement.Center, Alignment.CenterVertically,
    ) {
        Text(name ?: "Choose a model", maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
        if (onDashboard == null) Icon(Icons.open, null, Modifier.padding(start = 2.dp).size(18.dp), MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (onDashboard == null) BarButton(Icons.newChat, "New chat", chat.ready && (chat.messages.isNotEmpty() || chat.temporary)) { chat.newChat() }
    else Spacer(Modifier.size(48.dp))
}

@Composable
private fun BarButton(icon: ImageVector, name: String, enabled: Boolean = true, onClick: () -> Unit) =
    IconButton(onClick, enabled = enabled) { Icon(icon, name, Modifier.size(24.dp)) }

@Composable
private fun Menu(chat: ChatViewModel, onOpen: (Open) -> Unit) = Box {
    var open by remember { mutableStateOf(false) }
    @Composable fun item(text: String, icon: ImageVector, enabled: Boolean = true, onClick: () -> Unit) = DropdownMenuItem(
        { Text(text, style = MaterialTheme.typography.bodyLarge) }, { open = false; onClick() }, Modifier.heightIn(min = 52.dp),
        leadingIcon = { Icon(icon, null, Modifier.size(22.dp)) }, enabled = enabled, contentPadding = PaddingValues(start = 16.dp, end = 28.dp),
    )
    BarButton(Icons.menu, "Menu") { open = true }
    DropdownMenu(open, { open = false }, shape = RoundedCornerShape(14.dp), containerColor = MaterialTheme.colorScheme.surfaceContainer) {
        item("Temporary chat", Icons.clock, chat.ready) { chat.newChat(temporaryChat = true) }
        item("Memory", Icons.memory, !chat.generating) { chat.readMemories(); onOpen(Open.MEMORY) }
        item("Folders", Icons.folder) { onOpen(Open.FOLDERS) }
    }
}

// What is different about this chat, until a new one.
@Composable
private fun Strip(text: String) = Column(Modifier.fillMaxWidth().padding(horizontal = MARGIN)) {
    Text(text, Modifier.padding(vertical = 8.dp), MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
    Hairline()
}

// The messages. New text stays in view unless the user scrolled away from it; then an arrow goes back to it.
@Composable
private fun Conversation(chat: ChatViewModel, modifier: Modifier) = Box(modifier.fillMaxWidth()) {
    val list = rememberLazyListState()
    var follow by remember { mutableStateOf(true) }
    LaunchedEffect(list) {
        snapshotFlow { list.isScrollInProgress to list.canScrollForward }.collect { (moving, more) -> if (moving) follow = !more }
    }
    LaunchedEffect(chat.messages.size) { follow = true }
    val height by remember { derivedStateOf { list.layoutInfo.viewportSize.height } }
    LaunchedEffect(chat.messages.lastOrNull(), height) { if (follow) list.toEnd() }
    LazyColumn(
        Modifier.fillMaxSize(), list, PaddingValues(start = MARGIN, end = MARGIN, top = 12.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(22.dp),
    ) {
        chat.messages.forEachIndexed { index, message ->
            if (index == chat.firstKnown && index > 0) item("forgotten") { ForgottenLine() }
            item(index) { if (message.fromUser) UserMessage(message) else ModelMessage(message, chat.showReasoning) }
        }
        item("end") { Spacer(Modifier.size(1.dp)) }
    }
    if (!follow && list.canScrollForward) Box(
        Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp).size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainer)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape).clickable(role = Role.Button) { follow = true },
        Alignment.Center,
    ) { Icon(Icons.latest, "Latest message", Modifier.size(20.dp)) }
    LaunchedEffect(follow) { if (follow) list.toEnd() }
}

private suspend fun LazyListState.toEnd() = scrollToItem(maxOf(layoutInfo.totalItemsCount - 1, 0))

// One quiet line. A tap shows every number.
@Composable
private fun Numbers(stats: List<Pair<String, String>>, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().clickable(onClickLabel = "All numbers", role = Role.Button, onClick = onClick).padding(horizontal = MARGIN, vertical = 9.dp),
    Arrangement.SpaceBetween,
) {
    val style = MaterialTheme.typography.labelMedium
    for ((name, value) in stats) Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(name, color = MaterialTheme.colorScheme.onSurfaceVariant, style = style)
        Text(value, style = style)
    }
}

// Shared text that goes with the next message.
@Composable
private fun Attachment(shared: SharedText, onRemove: () -> Unit) = Row(
    Modifier.fillMaxWidth().padding(horizontal = 12.dp).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.secondaryContainer)
        .padding(start = 16.dp, top = 4.dp, bottom = 4.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
        Text(shared.start(), maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
        if (shared.cut) Text("Only the first $READ_LIMIT characters", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
    }
    BarButton(Icons.close, "Remove the shared text", onClick = onRemove)
}

// Where the user writes: up to five lines, then it scrolls. The next message can be written while Hven answers.
@Composable
private fun Composer(
    text: String, hint: String, onText: (String) -> Unit, generating: Boolean, canSend: Boolean, onSend: () -> Unit, onStop: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val touch = remember { MutableInteractionSource() }
    val focused by touch.collectIsFocusedAsState()
    Row(
        Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 10.dp)
            .border(1.dp, if (focused) colors.primary else colors.outline, RoundedCornerShape(26.dp)).padding(start = 20.dp, end = 2.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        BasicTextField(
            text, onText, Modifier.weight(1f).padding(vertical = 13.dp), textStyle = LocalTextStyle.current.copy(color = colors.onBackground),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences), maxLines = 5, interactionSource = touch,
            cursorBrush = SolidColor(colors.primary),
        ) { field ->
            Box {
                if (text.isEmpty()) Text(hint, color = colors.onSurfaceVariant)
                field()
            }
        }
        val active = generating || canSend
        Box(
            Modifier.size(51.dp).clip(CircleShape).clickable(active, role = Role.Button, onClick = if (generating) onStop else onSend), Alignment.Center,
        ) {
            Box(Modifier.size(40.dp).background(if (generating) colors.error else if (canSend) colors.primary else colors.surfaceVariant, CircleShape), Alignment.Center) {
                Icon(if (generating) Icons.stop else Icons.send, if (generating) "Stop" else "Send", Modifier.size(22.dp),
                    if (active) colors.onPrimary else colors.outline)
            }
        }
    }
}
