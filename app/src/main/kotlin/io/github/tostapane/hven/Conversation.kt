// The messages: the user's on parchment, the model's straight on the page, with its steps as quiet lines in between.
package io.github.tostapane.hven

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private val BUBBLE = RoundedCornerShape(20.dp, 20.dp, 5.dp, 20.dp)

@Composable
internal fun UserMessage(message: Message) = Column(
    Modifier.fillMaxWidth().wrapContentWidth(Alignment.End).fillMaxWidth(0.82f).wrapContentWidth(Alignment.End)
        .clip(BUBBLE).background(MaterialTheme.colorScheme.primaryContainer).padding(horizontal = 16.dp, vertical = 11.dp),
    Arrangement.spacedBy(8.dp),
) {
    SelectionContainer { Text(message.text, color = MaterialTheme.colorScheme.onPrimaryContainer) }
    if (message.shared != null) Quote(MaterialTheme.colorScheme.outline) {
        Text(message.shared, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodyMedium)
    }
}

// A model's reply. A tap on "Thinking…" shows the reasoning of this reply only.
@Composable
internal fun ModelMessage(message: Message, showReasoning: Boolean) {
    var peek by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp)) {
        for (part in message.parts) when (part) {
            is Part.Reasoning -> if (showReasoning || peek) Reasoning(part)
            is Part.Step -> StepLine(part)
            is Part.Answer -> SelectionContainer { Answer(part.text) }
            is Part.Note -> Aside(part.text)
        }
        if (message.status != null) {
            val thinking = (message.parts.lastOrNull() as? Part.Reasoning)?.finished == false
            Aside(message.status, if (thinking && !showReasoning) Modifier.clickable { peek = !peek } else Modifier)
        }
    }
}

@Composable
internal fun Aside(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier, MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.aside)

// Text behind a thin line on the left.
@Composable
private fun Quote(line: Color, content: @Composable () -> Unit) = Row(Modifier.height(IntrinsicSize.Min)) {
    Spacer(Modifier.fillMaxHeight().width(1.dp).background(line))
    Column(Modifier.padding(start = 14.dp)) { content() }
}

// Open while the model reasons, folded once it's done.
@Composable
private fun Reasoning(part: Part.Reasoning) {
    var open by rememberSaveable(part.finished) { mutableStateOf(!part.finished) }
    Column {
        if (part.finished) Foldable("Thinking", open) { open = !open }
        if (open) Quote(MaterialTheme.colorScheme.outline) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (paragraph in part.text.split("\n\n")) {
                    Text(paragraph, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
private fun Foldable(text: String, open: Boolean, onClick: () -> Unit) = Row(
    Modifier.heightIn(min = 36.dp).clickable(onClick = onClick), verticalAlignment = Alignment.CenterVertically,
) {
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
    Icon(Icons.open, if (open) "Close" else "Open", Modifier.padding(start = 2.dp).size(18.dp).rotate(if (open) 180f else 0f), MaterialTheme.colorScheme.outline)
}

// One tool call. A tap shows what it found.
@Composable
private fun StepLine(step: Part.Step) {
    val colors = MaterialTheme.colorScheme
    val text = toolText(step.tool)
    var open by rememberSaveable { mutableStateOf(false) }
    Column {
        Row(
            Modifier.heightIn(min = 32.dp).clickable(enabled = step.result.isNotEmpty()) { open = !open },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(text.icon, null, Modifier.size(20.dp), if (step.state == StepState.FAILED) colors.error else colors.primary)
            Text(when (step.state) {
                StepState.RUNNING -> "${text.doing}…"
                StepState.DONE -> text.done
                StepState.FAILED -> "${text.doing} didn't work"
                StepState.CANCELLED -> "${text.doing}: cancelled"
            }, Modifier.padding(start = 10.dp).weight(1f, fill = false), colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            if (step.result.isNotEmpty()) {
                Icon(Icons.open, if (open) "Close" else "Details", Modifier.padding(start = 2.dp).size(18.dp).rotate(if (open) 180f else 0f), colors.outline)
            }
        }
        if (open) Text(step.result, Modifier.padding(start = 30.dp, top = 2.dp), colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
    }
}

// The answer as blocks. While it's being written only the last block changes, so only that one is drawn again.
@Composable
private fun Answer(markdown: String) = Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    for (block in remember(markdown) { blocks(markdown) }) AnswerBlock(block)
}

@Composable
private fun AnswerBlock(block: Block) {
    val text = remember(block.text) { styled(block.text) }
    when (block.kind) {
        Block.Kind.PARAGRAPH -> Text(text)
        Block.Kind.HEADING -> Text(text, Modifier.padding(top = 4.dp), fontWeight = FontWeight.SemiBold)
        Block.Kind.ITEM -> Row(Modifier.padding(start = (block.level * 20).dp)) {
            Text(block.marker, Modifier.widthIn(min = 22.dp).padding(end = 8.dp), MaterialTheme.colorScheme.onSurfaceVariant)
            Text(text)
        }
        Block.Kind.CODE -> Text(
            block.text,
            Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant)
                .horizontalScroll(rememberScrollState()).padding(14.dp),
            fontFamily = FontFamily.Monospace, softWrap = false, style = MaterialTheme.typography.bodyMedium,
        )
    }
}

// Where the model's memory of the chat begins.
@Composable
internal fun ForgottenLine() = Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp), Alignment.CenterHorizontally) {
    Hairline()
    Text("Hven can only use the messages below this line", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
}
