package thysttv

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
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

    /** A Twitch stream starts with the chat docked, which fullscreen has no room for. */
    @Test
    fun fullscreenChatHasTheSavedBackground() {
        fun besideTheMessages(saved: String): Int {
            val scene = ImageComposeScene(960, 780)
            try {
                scene.setContent {
                    SpikeUi("Fixture", true, false, true, {}, {}, {}, {}, initialChatMode = saved, defaultDocked = true) { Box(it.background(Color.Green)) }
                }
                return scene.render().use { image -> requireNotNull(image.encodeToData()).use { ImageIO.read(ByteArrayInputStream(it.bytes)).getRGB(953, 400) } }
            } finally { scene.close() }
        }
        assertEquals(0xff00ff00.toInt(), besideTheMessages("Clear"))
        assertEquals(3, listOf("Clear", "Shade", "Solid").map(::besideTheMessages).toSet().size)
    }

    /** The rewind bar appears after a while. It must not push buttons out of the window. */
    @Test
    fun everyButtonOfALiveStreamIsInsideTheWindow() {
        // As wide as the app's own buttons for a channel: Channels, Follow, Channel page, Record, Viewers, Twitch chat, Spoilers.
        val channel = listOf(76, 61, 103, 63, 68, 90, 70)
        fun bottoms(width: Int, height: Int, window: LiveWindow): List<Int> {
            val media = TwitchMedia(TwitchPlay(HelixItem(HelixKind.STREAM, "1", "Stream", login = "channel", live = true)))
            media.window = window
            media.captioned = true
            val places = mutableMapOf<Int, androidx.compose.ui.geometry.Rect>()
            val scene = ImageComposeScene(width, height)
            try {
                scene.setContent {
                    SpikeUi("Fixture", true, false, false, {}, {}, {}, {}, localFile = true, speed = 1f, onSpeed = {},
                        rewind = if (media.rewinds) ({ LiveRewind(media) {} }) else null,
                        extraControls = {
                            TwitchControls(media, {}, {}, onFromStart = {}, onGoLive = null, onTwitchPlayer = null) {
                                channel.forEachIndexed { i, wide ->
                                    Box(Modifier.size(wide.dp, 38.dp).onGloballyPositioned {
                                        places[i] = androidx.compose.ui.geometry.Rect(it.positionInRoot(), it.size.toSize())
                                    })
                                }
                            }
                        }) { Box(it.background(Color.Green)) }
                }
                scene.render().close()
            } finally { scene.close() }
            assertEquals(channel.size, places.size)
            for (place in places.values) assertTrue(place.left >= 0 && place.right <= width && place.bottom <= height, "$place in $width×$height")
            return places.values.map { it.bottom.toInt() }.distinct()
        }
        val behind = LiveWindow(0, 600_000, 300_000)
        assertTrue(LiveWindow().availableMillis < 20_000)
        for (window in listOf(LiveWindow(), behind)) assertEquals(1, bottoms(1144, 712, window).size, "One line in the window's first size")
        bottoms(800, 712, behind)
        bottoms(560, 600, behind)
    }

    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    @Test
    fun hiddenFullscreenControlsComeBackForTheKeyboard() {
        val time = TestTime()
        val scene = ImageComposeScene(960, 780, coroutineContext = time)
        val tabs = mutableIntStateOf(0)
        try {
            scene.setContent {
                SpikeUi("Fixture", true, false, true, {}, {}, {}, {}, localFile = true, tabs = tabs.intValue) { Box(it.background(Color.Green)) }
            }
            // The bottom edge is under the controls, or black around the video.
            fun draw() = scene.render(time.now * 1_000_000).use { image ->
                requireNotNull(image.encodeToData()).use { ImageIO.read(ByteArrayInputStream(it.bytes)).getRGB(480, 775) } }
            fun shown(): Int { repeat(2) { draw(); time.pass(16) }; return draw() }
            // The controls hide after three seconds.
            fun rest(millis: Long) { time.pass(millis); shown() }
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

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun theWheelOverTheVideoChangesTheVolumeAndTheKeyHidesTheChat() {
        val time = TestTime()
        val scene = ImageComposeScene(1200, 780, coroutineContext = time)
        val keys = mutableIntStateOf(0)
        val volume = mutableIntStateOf(50)
        var chats = 0
        fun draw() = repeat(6) { scene.render(time.now * 1_000_000).close(); time.pass(16) }
        fun scroll(delta: Float, ctrl: Boolean = false) {
            scene.sendPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Scroll, androidx.compose.ui.geometry.Offset(300f, 300f),
                scrollDelta = androidx.compose.ui.geometry.Offset(0f, delta), keyboardModifiers = androidx.compose.ui.input.pointer.PointerKeyboardModifiers(isCtrlPressed = ctrl))
            draw()
        }
        try {
            scene.setContent {
                SpikeUi("Fixture", true, false, false, {}, {}, {}, {}, volume = volume.intValue, onVolume = { volume.intValue = it }, chatKeys = keys.intValue,
                    defaultDocked = true, liveChat = { DisposableEffect(Unit) { chats++; onDispose { chats-- } } }) { Box(it.background(Color.Green)) }
            }
            draw()
            scroll(-1f)
            assertEquals(55, volume.intValue)
            scroll(2f)
            assertEquals(45, volume.intValue)
            scroll(-1f, ctrl = true)
            assertEquals(45, volume.intValue, "With Ctrl it zooms")
            assertEquals(1, chats)
            keys.intValue++
            draw(); time.pass(1_000); draw()
            assertEquals(0, chats)
            keys.intValue++
            draw(); time.pass(1_000); draw()
            assertEquals(1, chats)
        } finally { scene.close() }
    }
}
