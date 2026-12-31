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
    @Test fun nativeHandoffCarriesTheCurrentRecordingClockAndCatchUpContext() {
        val play = TwitchPlay(video, startMillis = 45_000, returnLive = stream)
        val moved = assertNotNull(play.watchSelection(130_500, hidden = false))
        assertEquals(130_500L, moved.explicitStartMs)
        assertEquals(stream, moved.returnLive)
        assertEquals("https://www.twitch.tv/videos/12345", moved.target.url.url)
        assertEquals(0L, play.handoffPosition(0, hidden = false))
        assertEquals(45_000L, play.handoffPosition(null, hidden = false))
        assertNull(play.handoffPosition(130_500, hidden = true))
        assertNull(play.handoffPosition(-1, hidden = false))
        assertNull(play.handoffPosition(Long.MAX_VALUE, hidden = false))
        assertNull(TwitchPlay(stream).watchSelection(45_000, hidden = false)?.explicitStartMs)
        assertNull(TwitchPlay(video.copy(id = "123?token=bad")).watchSelection(0, hidden = false))
    }

    @Test fun aShieldedHandoffCannotRecoverATimestampFromAnyResumeSource() {
        val play = TwitchPlay(video, startMillis = 45_000)
        val hidden = assertNotNull(play.watchSelection(130_500, hidden = true))
        assertTrue(hidden.suppressResume)
        assertFalse(hidden.allowsFolder)
        assertNull(hidden.explicitStartMs)
        for (page in listOf(false, true)) {
            assertNull(hidden.startPosition(null, null, page) { error("must not read the local checkpoint") })
            assertNull(hidden.startPosition(null, 95_000, page) { error("must not read the local checkpoint") })
        }
        val normal = TwitchWatchSelection(video, hidden.target)
        assertEquals(95_000L, normal.startPosition(null, null, page = false) { 95_000L })
    }

    @Test fun continuingFromNativeKeepsFolderWritesButUsesTheChosenStart() {
        for (at in listOf(0L, 65_000L)) {
            val selection = assertNotNull(TwitchPlay(video).watchSelection(at, hidden = false))
            assertTrue(selection.allowsFolder)
            assertEquals(at, selection.startPosition(selection.explicitStartMs, null, false) { error("stale save") })
        }
        val catchUp = assertNotNull(TwitchPlay(video, returnLive = stream).watchSelection(65_000, hidden = false))
        assertFalse(catchUp.allowsFolder)
        assertEquals(75_000L, catchUp.startPosition(null, 75_000, false) { error("stale save") })
    }

    @Test fun reloadingUsesTheNewRequestStartUntilItsClockIsReady() {
        val original = TwitchPlay(video, startMillis = 45_000)
        fun start(loaded: Boolean, ready: Boolean, position: Long?) = original.watchSelection(
            recordingHandoffClock(130_500, loaded, ready, position), hidden = false)?.explicitStartMs
        assertEquals(130_500L, start(false, true, 12_000))
        assertEquals(130_500L, start(true, false, 12_000))
        assertEquals(130_500L, start(true, true, null))
        assertEquals(131_000L, start(true, true, 131_000))
        assertEquals(0L, start(true, true, 0))
    }

    @Test fun pausedAtZeroSurvivesAQualityReloadAndImmediateHandoff() {
        val resume = 45 * 60_000L
        val reload = recordingReloadStart(resume, loaded = true, ready = true, position = 0L)
        assertEquals(0L, reload)
        val current = recordingHandoffClock(reload, loaded = false, ready = false, position = resume)
        assertEquals(0L, TwitchPlay(video).watchSelection(current, hidden = false)?.explicitStartMs)
        assertEquals(resume, recordingReloadStart(resume, loaded = false, ready = true, position = 0L))
        assertEquals(resume, recordingReloadStart(resume, loaded = true, ready = false, position = 0L))
        assertEquals(30_000L, recordingReloadStart(resume, loaded = true, ready = false, position = 30_000L))
    }

    @Test fun webHandoffUsesTheSelectedMomentWithoutAnAccountOrMediaUrl() = runBlocking {
        val urls = mutableListOf<String>()
        val browser = TwitchEmbedHost(browser = { urls.add(it.toString()) })
        val target = assertNotNull(TwitchEmbedTarget.from(video))
        assertTrue(browser.openBrowser(target, TwitchPlay(video).handoffPosition(130_500, false)))
        assertTrue(browser.openBrowser(target, TwitchPlay(video).handoffPosition(0, false)))
        assertTrue(browser.openBrowser(target, TwitchPlay(video).handoffPosition(130_500, true)))
        assertEquals(listOf("https://www.twitch.tv/videos/12345?t=130s",
            "https://www.twitch.tv/videos/12345?t=0s", "https://www.twitch.tv/videos/12345"), urls)
    }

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
