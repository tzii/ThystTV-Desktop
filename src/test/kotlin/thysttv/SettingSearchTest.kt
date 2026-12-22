package thysttv

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class SettingSearchTest {
    private fun SemanticsNode.all(): List<SemanticsNode> = listOf(this) + children.flatMap { it.all() }

    @Test fun onlyMatchingSettingsAreShownWithTheirGroup() {
        val scene = androidx.compose.ui.ImageComposeScene(1000, 800, Density(1f))
        try {
            scene.setContent { DesktopSettingsView(DesktopSettings(), {}, ads = { SettingSwitch("Block ads on live streams", false) {} }) }
            var at = 0L
            fun settle() = repeat(5) { at += 16_000_000L; scene.render(at).close() }
            fun nodes() = scene.semanticsOwners.first().unmergedRootSemanticsNode.all()
            fun texts() = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
            fun search(text: String) {
                nodes().first { it.config.getOrNull(SemanticsActions.SetText) != null }.config[SemanticsActions.SetText].action!!(AnnotatedString(text))
                settle()
            }
            settle()
            assertTrue("Theme" in texts())
            search("emote size")
            assertEquals(1, texts().count { it == "Emote size" })
            assertTrue("Emotes" in texts() && "Theme" !in texts() && "Volume" !in texts())
            search("ads")
            assertTrue("Block ads on live streams" in texts())
            search("dark")
            assertTrue("Theme" in texts())
            search("zzz")
            assertTrue("No setting is called that." in texts())
            search("")
            assertTrue("Theme" in texts() && "Emote size" !in texts())
        } finally { scene.close() }
    }
}
