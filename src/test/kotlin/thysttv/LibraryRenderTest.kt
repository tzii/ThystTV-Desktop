package thysttv

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class LibraryRenderTest {
    @Test fun rendersLibraryWithSavedAndResumeItems() {
        val scene = ImageComposeScene(1160, 750)
        try {
            scene.setContent {
                LibraryUi(DemoLibrary.items, setOf(DemoLibrary.live.id),
                    mapOf(DemoLibrary.vod.id to 12_000L), { _, _ -> }, {},
                    spoilerShield = true, onSettings = {}, onStats = {}, onTwitch = {})
            }
            scene.render().use { rendered ->
                requireNotNull(rendered.encodeToData()).use { encoded ->
                    val bytes = encoded.bytes
                    assertTrue(bytes.size > 10_000, "Expected a populated library image")
                    System.getenv("THYSTTV_SCREENSHOT_DIR")?.let { directory ->
                        Files.write(Files.createDirectories(Path.of(directory)).resolve("ThystTV-Desktop-library.png"), bytes)
                    }
                }
            }
        } finally {
            scene.close()
        }
    }
}
