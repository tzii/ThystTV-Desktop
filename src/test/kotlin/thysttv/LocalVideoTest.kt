package thysttv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.openani.mediamp.MediaStatus
import org.openani.mediamp.mpv.MPVHandle
import org.openani.mediamp.mpv.MpvMediampPlayer
import org.openani.mediamp.playUri
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.*

class LocalVideoTest {
    private val mp4Header = "\u0000\u0000\u0000\u0018ftypisom".toByteArray()

    private inline fun withTemporaryDirectory(run: (Path) -> Unit) {
        val root = Files.createTempDirectory("thyst-local-test")
        try { run(root) } finally { root.toFile().deleteRecursively() }
    }

    @Test fun rejectsShortcutsAndRenamedPlaylists() = withTemporaryDirectory { dir ->
        val shortcut = Files.write(dir.resolve("link.url"), mp4Header)
        val redirected = Files.writeString(dir.resolve("playlist.mp4"), "#EXTM3U\nhttps://example.com/stream.ts")
        val empty = Files.createFile(dir.resolve("empty.mkv"))
        for (path in listOf(dir, shortcut, redirected, empty)) {
            assertFailsWith<IllegalArgumentException> { LocalVideo.open(path) }
        }
    }

    @Test fun resumeSurvivesReopeningWithoutRecordingPathsAndResetsOnReplacement() = withTemporaryDirectory { dir ->
        val movie = Files.write(dir.resolve("My #1 è.MP4"), mp4Header)
        val video = LocalVideo.open(movie)
        assertTrue(video.uri.endsWith("My%20%231%20%C3%A8.MP4"))
        assertEquals("local-file", video.asItem().id)
        val path = dir.resolve("resume.txt")
        assertTrue(LocalResumeStore(path).save(video, 4_000L, 30_000L))
        val snapshot = Files.readString(path)
        assertTrue(snapshot.matches(Regex("[0-9a-f]{64}=4000")))
        val fresh = LocalResumeStore(path)
        assertEquals(4_000L, fresh.positionFor(LocalVideo.open(movie)))
        assertFalse(fresh.save(video, 200L, 0L))
        assertEquals(4_000L, fresh.positionFor(video))
        Files.write(movie, mp4Header + byteArrayOf(1))
        assertEquals(0L, fresh.positionFor(LocalVideo.open(movie)))
        assertTrue(fresh.save(video, 0L, 0L, ended = true))
        assertEquals(0L, fresh.positionFor(video))
    }

    @Test fun boundedResumeListAndNearEndClearing() = withTemporaryDirectory { dir ->
        val path = dir.resolve("resume.txt")
        val store = LocalResumeStore(path)
        val videos = (0..64).map { LocalVideo.open(Files.write(dir.resolve("movie-$it.mp4"), mp4Header)) }
        for (video in videos) assertTrue(store.save(video, 8_000L, 30_000L))
        assertEquals(64, Files.readAllLines(path).size)
        assertEquals(0L, store.positionFor(videos.first()))
        assertEquals(8_000L, store.positionFor(videos.last()))
        assertTrue(store.save(videos.last(), 28_000L, 30_000L))
        assertEquals(0L, store.positionFor(videos.last()))
        Files.writeString(path, "bad".repeat(4096))
        assertEquals(0L, store.positionFor(videos[10]))
    }

    @Test fun restartClearsOldResumeOnlyAtMatchingReadyAndOnlyOnce() {
        val gate = RestartCheckpoint()
        val previous = DemoLibraryState(resumeMillis = 15_000L)
        gate.request(8L)
        assertFalse(gate.consume(7L, true))
        assertFalse(gate.consume(8L, false))
        assertEquals(15_000L, previous.resumeFor(DemoLibrary.vod))
        val restarted = if (gate.consume(8L, true)) previous.withProgress(DemoLibrary.vod, 0L) else previous
        assertEquals(0L, restarted.resumeFor(DemoLibrary.vod))
        assertFalse(gate.consume(8L, true))
    }

    @Test fun keyboardSeekNeverWrapsOrEscapesClip() {
        assertEquals(0L, skipTarget(1_000L, 30_000L, false))
        assertEquals(15_000L, skipTarget(5_000L, 30_000L, true))
        assertEquals(30_000L, skipTarget(25_000L, 30_000L, true))
        assertEquals(Long.MAX_VALUE, skipTarget(Long.MAX_VALUE - 100, Long.MAX_VALUE, true))
        assertNull(skipTarget(-1, 30_000, false))
        assertNull(skipTarget(1_000, 0, true))
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun localPlaybackNeverInsertsSimulatedChat() {
        val scene = ImageComposeScene(960, 780)
        val videoArgb = 0xff28bc74.toInt()
        val chatArgb = 0xffed2398.toInt()
        try {
            for (selected in listOf(false, true)) {
                scene.setContent {
                    SpikeUi("Local video", true, false, false, {}, {}, {}, {}, localFile = true,
                        liveChatTitle = if (selected) "Live · room" else null,
                        liveChat = if (selected) ({ Box(it.background(Color(chatArgb))) }) else null,
                    ) { Box(it.background(Color(videoArgb))) }
                }
                scene.render().use { rendered ->
                    requireNotNull(rendered.encodeToData()).use { encoded ->
                        val pixels = ImageIO.read(ByteArrayInputStream(encoded.bytes))
                        assertEquals(videoArgb, pixels.getRGB(100, 400))
                        assertEquals(if (selected) chatArgb else videoArgb, pixels.getRGB(880, 400))
                    }
                }
            }
        } finally { scene.close() }
    }

    /** Optional native integration: use a local ~30 s clip, ideally with Unicode/space/# in its name. */
    @Test fun optionallyPlaySelectedFileAndRestorePosition() {
        val path = System.getenv("THYSTTV_LOCAL_SMOKE_VIDEO") ?: return
        val video = LocalVideo.open(Path.of(path))
        withTemporaryDirectory { dir ->
            val store = LocalResumeStore(dir.resolve("resume.txt"))
            runBlocking {
                withContext(Dispatchers.Main) {
                    MpvMediampPlayer.prepareLibraries()
                    val player = MpvMediampPlayer(Any(), coroutineContext) { it.option("ao", "null") }
                    try {
                        withTimeout(15_000) {
                            val handle = player.impl as MPVHandle
                            configureMediaSource(handle, bundled = false)
                            assertEquals("no", handle.getPropertyString("access-references"))
                            assertEquals("no", handle.getPropertyString("autoload-files"))
                            player.playUri(video.uri, startPositionMillis = 4_000)
                            assertEquals(MediaStatus.Ready, player.state.value.mediaStatus)
                            val position = player.currentPositionMillis.first { it >= 5_000 }
                            val duration = player.mediaProperties.first { (it?.durationMillis ?: 0L) >= 20_000L }!!.durationMillis!!
                            player.pause()
                            assertTrue(store.save(video, position, duration))
                            player.stopPlayback()
                            val reopen = LocalVideo.open(Path.of(path))
                            val resume = store.positionFor(reopen)
                            assertEquals(position, resume)
                            player.playUri(reopen.uri, startPositionMillis = resume)
                            player.currentPositionMillis.first { it >= position + 500 }
                            player.seekTo(12_000)
                            player.currentPositionMillis.first { it >= 12_500 }
                            player.pause()
                            player.stopPlayback()
                            configureMediaSource(handle, bundled = true)
                            assertEquals("yes", handle.getPropertyString("access-references"))
                            Fixture.open().use { fixture ->
                                player.playUri(fixture.uriFor("vod.m3u8"), startPositionMillis = 0)
                                player.currentPositionMillis.first { it >= 500 }
                                player.stopPlayback()
                            }
                        }
                    } finally { player.close() }
                }
            }
        }
    }
}
