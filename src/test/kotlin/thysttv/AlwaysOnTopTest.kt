package thysttv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.graphics.Color
import java.awt.event.KeyEvent
import java.nio.file.Files
import kotlin.test.*

class AlwaysOnTopTest {
    @Test fun windowAlwaysOnTopFollowsModeAndNeverStaysOverFullscreen() {
        assertFalse(windowAlwaysOnTop(mini = false, fullscreen = false, miniOnTop = true, pinned = false))
        assertTrue(windowAlwaysOnTop(mini = false, fullscreen = false, miniOnTop = false, pinned = true))
        assertTrue(windowAlwaysOnTop(mini = true, fullscreen = false, miniOnTop = true, pinned = false))
        assertFalse(windowAlwaysOnTop(mini = true, fullscreen = false, miniOnTop = false, pinned = true))
        assertFalse(windowAlwaysOnTop(mini = false, fullscreen = true, miniOnTop = true, pinned = true))
        assertFalse(windowAlwaysOnTop(mini = true, fullscreen = true, miniOnTop = true, pinned = true))
    }

    @Test fun miniOnTopDefaultsTrueAndRoundTripsInSettings() {
        val dir = Files.createTempDirectory("thysttv-ontop-test-")
        try {
            val store = DesktopSettingsStore(dir.resolve("settings-v1.txt"))
            assertTrue(store.load().miniOnTop)
            assertTrue(store.save(DesktopSettings(miniOnTop = false)))
            assertFalse(store.load().miniOnTop)
            assertTrue(store.save(DesktopSettings(miniOnTop = true)))
            assertTrue(store.load().miniOnTop)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun pinShortcutDefaultsToTAndCanBeChanged() {
        assertEquals(KeyEvent.VK_T, Shortcut.Pin.usual)
        assertEquals(Shortcut.Pin, ShortcutKeys().of(KeyEvent.VK_T))
        val moved = ShortcutKeys().with(Shortcut.Pin, KeyEvent.VK_Y)
        assertEquals(Shortcut.Pin, moved.of(KeyEvent.VK_Y))
        assertNull(moved.of(KeyEvent.VK_T))
    }

    @Test fun olderSavedShortcutUsingTIsPreservedAndUnbindsPin() {
        val restored = ShortcutKeys.read("Full:${KeyEvent.VK_T},Mute:${KeyEvent.VK_U}")
        assertEquals(KeyEvent.VK_T, restored.key(Shortcut.Full))
        assertEquals(KeyEvent.VK_U, restored.key(Shortcut.Mute))
        assertEquals(0, restored.key(Shortcut.Pin))
        assertEquals(Shortcut.Full, restored.of(KeyEvent.VK_T))
        // Real duplicates still reset.
        assertEquals(ShortcutKeys(), ShortcutKeys.read("Full:${KeyEvent.VK_T},Mute:${KeyEvent.VK_T}"))
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun pinControlRendersInWindowedNarrowAndMiniPlayer() {
        for ((size, mini, onTop) in listOf(
            Triple(960 to 640, false, false),
            Triple(960 to 640, false, true),
            Triple(560 to 420, false, false),
            Triple(560 to 420, false, true),
            Triple(460 to 280, true, false),
            Triple(460 to 280, true, true),
        )) {
            val scene = ImageComposeScene(size.first, size.second)
            try {
                scene.setContent {
                    SpikeUi(
                        status = "Live stream",
                        playing = true,
                        muted = false,
                        fullscreen = false,
                        onPlayPause = {},
                        onMute = {},
                        onFullscreen = {},
                        onRestart = {},
                        volume = 80,
                        onVolume = {},
                        speed = 1f,
                        onSpeed = {},
                        onToggleSpoilers = {},
                        showSleepTimer = true,
                        onSleepTimer = {},
                        mini = mini,
                        onMini = {},
                        alwaysOnTop = onTop,
                        onAlwaysOnTop = {},
                    ) { Box(it.background(Color.Black)) }
                }
                scene.render().close()
            } finally {
                scene.close()
            }
        }
    }
}
