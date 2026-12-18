package thysttv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock

@OptIn(ExperimentalComposeUiApi::class)
class TwitchPlaybackUiTest {
    @Test fun firstPartyVodStartUsesExplicitZeroThenObservedThenLocal() {
        assertEquals(0L, pickTwitchVodPageStart(0L, 15_000L) { error("must not read save") })
        assertEquals(8_000L, pickTwitchVodPageStart(null, 8_000L) { error("must not read save") })
        assertEquals(12_000L, pickTwitchVodPageStart(null, null) { 12_000L })
        assertEquals(TWITCH_MAX_RESUME_MS, pickTwitchVodPageStart(null, Long.MAX_VALUE) { 0L })
    }

    private val video = HelixItem(
        HelixKind.VIDEO, "12345", "Sample VoD", "Speedrun samples",
        broadcasterId = "12", login = "sample_channel",
        url = "https://not-twitch.example/12345",
    )
    private val stream = HelixItem(
        HelixKind.STREAM, "5678", "Sample Live", "Studio samples",
        broadcasterId = "12", login = "Sample_Channel", live = true,
    )

    @Test fun onlyCleanLiveAndVideoTargetsAreWatchable() {
        assertEquals("https://www.twitch.tv/videos/12345", TwitchWatchTarget.from(video)?.url?.url)
        assertEquals("sample_channel", TwitchWatchTarget.from(stream)?.value)
        assertEquals("https://www.twitch.tv/sample_channel", TwitchWatchTarget.from(stream)?.url?.url)
        assertNull(TwitchWatchTarget.from(video.copy(id = "1234?token=SECRET")))
        assertNull(TwitchWatchTarget.from(stream.copy(login = "https://unsafe.example/")))
        assertNull(TwitchWatchTarget.from(stream.copy(login = "LOGIN")))
        assertNull(TwitchWatchTarget.from(stream.copy(live = false)))
        assertNull(TwitchWatchTarget.from(stream.copy(kind = HelixKind.GAME)))
        assertNull(TwitchWatchTarget.from(video.copy(kind = HelixKind.CLIP)))
    }

    @Test fun queuedResetSurvivesBackAndCannotBeOverwrittenByPreviousRoute() = runBlocking {
        val dir = Files.createTempDirectory("thyst-vod-test-")
        val path = dir.resolve("resume")
        val user = TwitchSession("publicid", "sample-token", "123", "sample_account", emptySet(), 0)
        val other = TwitchSession("publicid", "sample-token", "456", "other_account", emptySet(), 0)
        try {
            val store = TwitchVodProgressStore(path)
            val manager = TwitchVodSessionProgress(this, store)
            assertTrue(store.save(user, video.id, 40_000L, 500_000L))
            assertTrue(store.save(other, video.id, 50_000L, 500_000L))
            val finalCheckpoint = CompletableDeferred<Unit>()
            val finishing = launch(start = CoroutineStart.UNDISPATCHED) {
                manager.gate.withLock {
                    finalCheckpoint.await()
                    store.save(user, video.id, 80_000L, 500_000L)
                }
            }
            val reset = manager.startOver(user, video.id)
            assertFalse(reset.isCompleted)
            // Back leaves without a new player's first position event.
            finalCheckpoint.complete(Unit)
            finishing.join()
            assertTrue(reset.await())
            assertEquals(0L, store.positionFor(user, video.id))
            assertEquals(50_000L, store.positionFor(other, video.id))
        } finally {
            Files.deleteIfExists(path)
            Files.delete(dir)
        }
    }

    @Test fun malformedEarlyAndTrailingEventsDoNotOverwriteProgress() {
        val checkpoint = TwitchResumeCheckpoint()
        checkpoint.update(40_000L, 500_000L)
        assertNull(checkpoint.point, "A seek echo is not evidence that the video played")
        checkpoint.playing()
        checkpoint.update(75_000L, null)
        assertNull(checkpoint.point, "Unknown duration cannot be persisted")
        checkpoint.update(75_000L, 500_000L)
        assertEquals(TwitchResumePoint(75_000L, 500_000L), checkpoint.point)
        checkpoint.update(0L, 500_000L)
        assertEquals(TwitchResumePoint(75_000L, 500_000L), checkpoint.point)
        checkpoint.update(650_000L, 500_000L)
        assertEquals(TwitchResumePoint(75_000L, 500_000L), checkpoint.point)
        checkpoint.ended()
        checkpoint.update(498_000L, 500_000L)
        assertTrue(checkpoint.completed)
        assertNull(checkpoint.point, "Ignore ticks arriving after completion")
    }

    @Test fun dockedChatDoesNotRemountTheVideoSurface() {
        val chatOpen = mutableStateOf(false)
        val selection = TwitchWatchSelection(stream, requireNotNull(TwitchWatchTarget.from(stream)))
        var mounted = 0
        var disposed = 0
        val scene = ImageComposeScene(1160, 670)
        try {
            scene.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    TwitchPlaybackContent(
                        selection, TwitchPlayerPresentation(TwitchPlayerPhase.PlayerReady),
                        DesktopSettings(), {}, {}, {},
                        chat = if (chatOpen.value) { slot ->
                            Box(slot.background(Color(0xFF27263C)), contentAlignment = Alignment.Center) {
                                Text("Sample live chat", color = Color(0xFFE0CEF8))
                            }
                        } else null,
                        onToggleChat = { chatOpen.value = !chatOpen.value },
                        inAppVideo = { slot ->
                            DisposableEffect(Unit) {
                                mounted++
                                onDispose { disposed++ }
                            }
                            Box(slot.background(Color(0xFF161A26)), contentAlignment = Alignment.Center) {
                                Text("Official player slot (mocked for layout test)", color = Color(0xFFE0CEF8))
                            }
                        },
                    )
                }
            }
            scene.render().close()
            chatOpen.value = true
            scene.render().close()
            scene.render().use { rendered ->
                System.getenv("THYSTTV_SCREENSHOT_DIR")?.let { dir ->
                    requireNotNull(rendered.encodeToData()).use { encoded ->
                        Files.write(Files.createDirectories(Path.of(dir)).resolve("ThystTV-docked-player-layout.png"),
                            encoded.bytes)
                    }
                }
            }
            assertEquals(1, mounted)
            assertEquals(0, disposed)
        } finally { scene.close() }
        assertEquals(1, disposed)
    }

    @Test fun rendersDetachedViewerAtMinimumAndWideSizes() {
        val selection = TwitchWatchSelection(video, requireNotNull(TwitchWatchTarget.from(video)))
        for ((w, h) in listOf(560 to 360, 1160 to 750)) {
            val scene = ImageComposeScene(w, h)
            try {
                scene.setContent {
                    MaterialTheme(colorScheme = darkColorScheme()) {
                        TwitchPlaybackContent(
                            selection, TwitchPlayerPresentation(TwitchPlayerPhase.Failed, "Sample host failure"),
                            DesktopSettings(spoilerShield = true), {}, {}, {},
                        )
                    }
                }
                scene.render().close()
                scene.render().use { rendered ->
                    requireNotNull(rendered.encodeToData()).use { encoded ->
                        assertTrue(encoded.bytes.size > 5000)
                        if (w == 1160) System.getenv("THYSTTV_SCREENSHOT_DIR")?.let { dir ->
                            Files.write(Files.createDirectories(Path.of(dir)).resolve("ThystTV-player-fallback.png"),
                                encoded.bytes)
                        }
                    }
                }
            } finally { scene.close() }
        }
    }
}
