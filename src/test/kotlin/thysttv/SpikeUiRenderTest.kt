package thysttv

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Density
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import org.jetbrains.skia.Image as SkiaImage

/** Offscreen Skia check; not a media decode, OS window, or GPU smoke test. */
@OptIn(ExperimentalComposeUiApi::class)
class SpikeUiRenderTest {
    @Test
    fun chatCompositesOverAContainedVideoAtTwoDensities() {
        val videoArgb = 0xff28bc74.toInt()
        for (scale in listOf(1f, 1.5f)) {
            val scene = ImageComposeScene((960 * scale).toInt(), (780 * scale).toInt(), Density(scale))
            try {
                scene.setContent {
                    SpikeUi("Fixture", true, false, false, {}, {}, {}, {}) {
                        Box(it.background(Color(videoArgb)))
                    }
                }
                scene.render().use { rendered ->
                    requireNotNull(rendered.encodeToData()).use { encoded ->
                        val pixels = ImageIO.read(ByteArrayInputStream(encoded.bytes))
                        fun at(x: Int, y: Int) = pixels.getRGB((x * scale).toInt(), (y * scale).toInt())
                        assertEquals(0xff000000.toInt(), at(80, 72), "Letterbox must remain black")
                        assertEquals(videoArgb, at(80, 400), "Unobscured portion of the video")
                        assertNotEquals(videoArgb, at(880, 400), "Shade chat must composite over video")
                        assertNotEquals(0xff000000.toInt(), at(880, 400), "The chat is not a black letterbox")
                    }
                }
            } finally {
                scene.close()
            }
        }
    }

    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    @Test
    fun hiddenFullscreenControlsComeBackForTheKeyboard() {
        val scene = ImageComposeScene(960, 780)
        val tabs = mutableIntStateOf(0)
        try {
            scene.setContent {
                SpikeUi("Fixture", true, false, true, {}, {}, {}, {}, localFile = true, tabs = tabs.intValue) { Box(it.background(Color.Green)) }
            }
            // The bottom edge is under the controls, or black around the video.
            var frame = 0L
            fun shown() = scene.render(frame++ * 16_000_000).use { image ->
                requireNotNull(image.encodeToData()).use { ImageIO.read(ByteArrayInputStream(it.bytes)).getRGB(480, 775) } }
            // The controls hide after three seconds of real time.
            fun rest(millis: Long) { Thread.sleep(millis); shown() }
            val controls = shown()
            rest(1_000)
            assertEquals(controls, shown())
            rest(2_600)
            assertNotEquals(controls, shown(), "Hidden while nothing happens")
            tabs.intValue++
            shown()
            assertEquals(controls, shown())
            // Using them keeps them.
            scene.sendKeyEvent(KeyEvent(Key.Tab, KeyEventType.KeyDown))
            repeat(4) {
                rest(1_000)
                scene.sendKeyEvent(KeyEvent(Key.Tab, KeyEventType.KeyDown))
                shown()
            }
            assertEquals(controls, shown())
        } finally { scene.close() }
    }

    @Test
    fun liveChatStaysMountedWhenMovingBetweenVideoAndChatOnly() {
        val scene = ImageComposeScene(960, 780)
        val mode = mutableStateOf("Video")
        var mounts = 0
        var removals = 0
        try {
            scene.setContent {
                SpikeUi("Fixture", true, false, false, {}, {}, {}, {},
                    playbackMode = mode.value, liveChat = {
                        DisposableEffect(Unit) {
                            mounts++
                            onDispose { removals++ }
                        }
                    }) { Box(it) }
            }
            scene.render().close()
            mode.value = "Audio only"
            scene.render().close()
            mode.value = "Chat only"
            scene.render().close()
            mode.value = "Video"
            scene.render().close()
            assertEquals(1, mounts)
            assertEquals(0, removals)
        } finally {
            scene.close()
        }
        assertEquals(1, removals)
    }

    @Test
    fun optionallyRenderFixtureStillForReview() {
        val destination = System.getenv("THYSTTV_SCREENSHOT_DIR") ?: return
        val input = requireNotNull(System.getenv("THYSTTV_SCREENSHOT_STILL")) {
            "THYSTTV_SCREENSHOT_STILL must name the extracted fixture PNG or JPEG"
        }
        val directory = Files.createDirectories(Path.of(destination))
        SkiaImage.makeFromEncoded(Files.readAllBytes(Path.of(input))).use { fixture ->
            val bitmap = fixture.toComposeImageBitmap()
            val scene = ImageComposeScene(1160, 750)
            try {
                scene.setContent {
                    SpikeUi("Fixture still preview", true, false, false, {}, {}, {}, {},
                        volume = 29, onVolume = {}, chatTimestamps = true, onPlaybackMode = {},
                        showSleepTimer = true, onSleepTimer = {}, onChatLayout = {}) {
                        Image(bitmap, "Authorized test pattern", it, contentScale = ContentScale.Fit)
                    }
                }
                scene.render().use { rendered ->
                    requireNotNull(rendered.encodeToData()).use { encoded ->
                        Files.write(directory.resolve("ThystTV-Compose-preview.png"), encoded.bytes)
                    }
                }
            } finally {
                scene.close()
            }
        }
    }
}
