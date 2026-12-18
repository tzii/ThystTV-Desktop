package thysttv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

@OptIn(ExperimentalComposeUiApi::class)
class PlayerParityTest {
    @Test
    fun layoutConstrainedToFreeSpaceEvenWhenThereIsNone() {
        val origin = DesktopChatLayout()
        assertEquals(origin, origin.moved(Offset(10f, -10f), 0f, 0f))
        assertEquals(DesktopChatLayout(.75f, 1f), origin.moved(Offset(-10f, 500f), 40f, 100f))
        assertEquals(DesktopChatLayout(0f, 0f, 1.35f), DesktopChatLayout(-2f, -1f, 5f).bounded())
        assertEquals(DesktopChatLayout(1f, 1f, .70f), DesktopChatLayout(2f, 2f, 0f).bounded())
        assertEquals(origin, DesktopChatLayout(Float.NaN, Float.NEGATIVE_INFINITY, Float.NaN).bounded())
    }

    @Test
    fun modeChangesCoverStaleFramesAndPreserveTheSurface() {
        val mode = mutableStateOf("Video")
        val color = 0xff28bc74.toInt()
        val scene = ImageComposeScene(620, 560)
        var mounted = 0
        var disposed = 0
        try {
            scene.setContent {
                SpikeUi("Fixture", true, false, false, {}, {}, {}, {},
                    volume = 29, onVolume = {}, initialChatMode = "Off",
                    playbackMode = mode.value, onPlaybackMode = { mode.value = it },
                    chatTimestamps = true, chatFontScale = 17f / 13f,
                    showSleepTimer = true, sleepLabel = "1:23", onSleepTimer = {},
                ) {
                    DisposableEffect(Unit) {
                        mounted++
                        onDispose { disposed++ }
                    }
                    Box(it.background(Color(color)))
                }
            }
            for (choice in listOf("Video", "Audio only", "Chat only", "Video")) {
                mode.value = choice
                scene.render().use { rendered ->
                    requireNotNull(rendered.encodeToData()).use { encoded ->
                        val pixel = ImageIO.read(ByteArrayInputStream(encoded.bytes)).getRGB(310, 208)
                        if (choice == "Video") assertEquals(color, pixel)
                        else assertNotEquals(color, pixel, choice)
                    }
                }
                assertEquals(1, mounted)
                assertEquals(0, disposed)
            }
        } finally {
            scene.close()
        }
        assertEquals(1, disposed)
    }
}
