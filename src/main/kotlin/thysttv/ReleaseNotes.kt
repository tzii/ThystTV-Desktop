package thysttv

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp

/** One paragraph, heading or list entry. [mark] is what stands before an entry, "•" or a number. */
internal data class NoteBlock(val text: String, val heading: Boolean = false, val mark: String? = null, val depth: Int = 0)

private val headingLine = Regex("#{1,6}\\s+(.+?)\\s*#*")
private val entryLine = Regex("(\\s*)(?:([-*+])|(\\d{1,3})[.)])\\s+(.+)")
private val ruleLine = Regex("\\s*([-*_])(\\s*\\1){2,}\\s*")

/** The part of Markdown that release notes on GitHub use. Anything else stays as it was written. */
internal fun noteBlocks(notes: String): List<NoteBlock> = buildList {
    var open = false
    for (line in notes.lines()) {
        val heading = headingLine.matchEntire(line.trim())
        val entry = entryLine.matchEntire(line)
        when {
            line.isBlank() || ruleLine.matches(line) -> open = false
            heading != null -> { add(NoteBlock(heading.groupValues[1], heading = true)); open = false }
            entry != null -> {
                val (space, _, number, text) = entry.destructured
                add(NoteBlock(text.trim(), mark = if (number.isEmpty()) "•" else "$number.", depth = (space.length / 2).coerceAtMost(3)))
                open = true
            }
            // A line break inside a paragraph is only a space.
            open -> add(removeLast().let { it.copy(text = it.text + " " + line.trim()) })
            else -> { add(NoteBlock(line.trim())); open = true }
        }
    }
}

private val inline = Regex("""\*\*(.+?)\*\*|__(.+?)__|`([^`]+)`|\[([^\]]+)]\((https?://[^\s)]+)\)|(?<![\w*])\*([^\s*](?:[^*]*[^\s*])?)\*(?![\w*])|(https?://[^\s<>()]+[^\s<>().,;:!?])""")

internal fun noteText(text: String, link: SpanStyle, open: (String) -> Unit = ::openInBrowser): AnnotatedString = buildAnnotatedString {
    fun AnnotatedString.Builder.linked(url: String, shown: String) =
        if (!isWebUrl(url)) append(shown) else withLink(LinkAnnotation.Url(url, TextLinkStyles(link)) { open(url) }) { append(shown) }
    var end = 0
    for (found in inline.findAll(text)) {
        append(text.substring(end, found.range.first))
        val (strong, strongToo, code, label, address, slanted, bare) = found.destructured
        when {
            strong.isNotEmpty() || strongToo.isNotEmpty() -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(strong + strongToo) }
            code.isNotEmpty() -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace)) { append(code) }
            label.isNotEmpty() -> linked(address, label)
            slanted.isNotEmpty() -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(slanted) }
            else -> linked(bare, bare)
        }
        end = found.range.last + 1
    }
    append(text.substring(end))
}

@Composable
internal fun ReleaseNotes(notes: String, modifier: Modifier = Modifier) {
    val look = LocalLook.current
    val link = SpanStyle(color = look.accent, textDecoration = TextDecoration.Underline)
    val blocks = remember(notes, link) { noteBlocks(notes).map { it to noteText(it.text, link) } }
    Column(modifier, Arrangement.spacedBy(8.dp)) {
        for ((block, text) in blocks) when {
            block.heading -> Text(text, Modifier.padding(top = 4.dp).semantics { heading() }, color = look.text, style = ThystType.title)
            block.mark != null -> Row(Modifier.padding(start = (block.depth * 16).dp)) {
                Text(block.mark, Modifier.widthIn(min = 18.dp), color = look.quiet, style = ThystType.bodySmall)
                Text(text, color = look.text, style = ThystType.bodySmall)
            }
            else -> Text(text, color = look.text, style = ThystType.bodySmall)
        }
    }
}
