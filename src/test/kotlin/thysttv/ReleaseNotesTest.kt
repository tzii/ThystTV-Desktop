package thysttv

import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ReleaseNotesTest {
    @Test fun headingsEntriesAndParagraphsAreToldApart() {
        assertEquals(listOf(
            NoteBlock("New", heading = true),
            NoteBlock("One line that goes on"),
            NoteBlock("First", mark = "•"),
            NoteBlock("Below it", mark = "•", depth = 1),
            NoteBlock("Step", mark = "2."),
            NoteBlock("C# and 3.5 stay"),
        ), noteBlocks("## New\r\nOne line\nthat goes on\n\n- First\n  * Below it\n2. Step\n\n---\n\nC# and 3.5 stay\n"))
    }

    @Test fun boldCodeAndLinksLoseTheirMarks() {
        val text = noteText("**Zoom** with `Ctrl` and [the page](https://example.com/a), see https://example.com/b. 2 * 3 * 4, [x](javascript:1)", SpanStyle())
        assertEquals("Zoom with Ctrl and the page, see https://example.com/b. 2 * 3 * 4, [x](javascript:1)", text.text)
        assertEquals(FontWeight.SemiBold, text.spanStyles.first().item.fontWeight)
        assertEquals(listOf("https://example.com/a", "https://example.com/b"), text.getLinkAnnotations(0, text.length).map { (it.item as LinkAnnotation.Url).url })
        assertTrue(noteText("", SpanStyle()).text.isEmpty())
    }
}
