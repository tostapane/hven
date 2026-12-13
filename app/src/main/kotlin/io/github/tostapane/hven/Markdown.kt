// The little Markdown that models write: headings, lists, bold, italics and code. Anything else stays as it is.
package io.github.tostapane.hven

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle

// marker: "•" or "2." before a list item. level: how deep the item is.
internal data class Block(val kind: Kind, val text: String, val marker: String = "", val level: Int = 0) {
    enum class Kind { PARAGRAPH, HEADING, ITEM, CODE }
}

private val heading = Regex("""#{1,6}\s+(.+?)\s*#*""")
private val item = Regex("""(\s*)([-*•]|\d{1,3}[.)])\s+(.+)""")

// Splits a text into blocks. An unfinished text works too: only its last block changes when more arrives.
internal fun blocks(markdown: String): List<Block> {
    val blocks = mutableListOf<Block>()
    var code: MutableList<String>? = null
    var joined = false // the next line belongs to the last block
    for (line in markdown.lines()) {
        val open = code
        if (line.trimStart().startsWith("```")) {
            if (open != null) blocks += Block(Block.Kind.CODE, open.joinToString("\n"))
            code = if (open == null) mutableListOf() else null
            joined = false
            continue
        }
        if (open != null) { open += line; continue }
        val title = heading.matchEntire(line)
        val entry = item.matchEntire(line)
        when {
            line.isBlank() -> { joined = false; continue }
            title != null -> { blocks += Block(Block.Kind.HEADING, title.groupValues[1]); joined = false; continue }
            entry != null -> {
                val (space, marker, text) = entry.destructured
                blocks += Block(Block.Kind.ITEM, text, if (marker[0].isDigit()) marker else "•", minOf(space.length / 2, 3))
            }
            joined -> blocks += blocks.removeAt(blocks.lastIndex).let { it.copy(text = it.text + "\n" + line.trim()) }
            else -> blocks += Block(Block.Kind.PARAGRAPH, line.trim())
        }
        joined = true
    }
    code?.let { blocks += Block(Block.Kind.CODE, it.joinToString("\n")) }
    return blocks
}

private val style = Regex("""\*\*(.+?)\*\*|`([^`\n]+)`|(?<![\w*])\*(?![\s*])([^*\n]+?)(?<!\s)\*(?![\w*])|(?<!\w)_(?!\s)([^_\n]+?)(?<!\s)_(?!\w)""")

// Bold, italics and code inside a block. A sum like 3 * 4 * 5 isn't italics.
internal fun styled(text: String): AnnotatedString = buildAnnotatedString {
    var from = 0
    for (match in style.findAll(text)) {
        append(text.substring(from, match.range.first))
        val (bold, code, star, line) = match.destructured
        when {
            bold.isNotEmpty() -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(bold) }
            code.isNotEmpty() -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace)) { append(code) }
            else -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(star + line) }
        }
        from = match.range.last + 1
    }
    append(text.substring(from))
}
