package thysttv

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.openani.mediamp.MediaStatus
import org.openani.mediamp.mpv.MpvMediampPlayer
import org.openani.mediamp.playUri
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AuthorizedHlsDvrTest {
    private fun ts(number: Int) = ByteArray(3 * 188) { if (it % 188 == 0) 0x47 else number.toByte() }

    private fun playlist(path: Path, first: Int, last: Int, end: Boolean = false) {
        Files.writeString(path, buildString {
            appendLine("#EXTM3U")
            appendLine("#EXT-X-VERSION:3")
            appendLine("#EXT-X-TARGETDURATION:2")
            appendLine("#EXT-X-MEDIA-SEQUENCE:$first")
            for (i in first..last) {
                appendLine("#EXTINF:2.000,")
                appendLine("seg$i.ts")
            }
            if (end) appendLine("#EXT-X-ENDLIST")
        })
    }

    private fun request(url: String): Pair<Int, ByteArray> {
        val connection = URI.create(url).toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
        connection.connectTimeout = 1_000
        connection.readTimeout = 1_000
        return try {
            val code = connection.responseCode
            code to if (code == 200) connection.inputStream.use { it.readAllBytes() } else byteArrayOf()
        } finally { connection.disconnect() }
    }

    @Test fun rollingWindowServesRealSegmentsAndPinsReplayAcrossEviction() {
        val dir = Files.createTempDirectory("thysttv-dvr-test")
        val path = dir.resolve("live.m3u8")
        try {
            for (i in 0..7) Files.write(dir.resolve("seg$i.ts"), ts(i))
            playlist(path, 0, 3)
            val url = AuthorizedHlsDvr.open(path, retentionMillis = 8_000, maxBytes = ts(0).size * 4, pollMillis = null).use { dvr ->
                assertEquals(8_000L, dvr.status().availableMillis)
                assertTrue(dvr.status().ready)
                assertNull(dvr.rewind(8_001))
                val replay = assertNotNull(dvr.rewind(6_000))
                assertEquals(2_000L, replay.startMillis)
                assertEquals(8_000L, replay.availableMillis)
                val archived = request(replay.uri).second.decodeToString()
                assertTrue("#EXT-X-ENDLIST" in archived)
                assertTrue(request(dvr.liveUri).second.decodeToString().contains("#EXT-X-MEDIA-SEQUENCE:1"))
                assertFalse(request(dvr.liveUri).second.decodeToString().contains("#EXT-X-ENDLIST"))
                val first = URI.create(replay.uri).resolve("0.ts").toString()
                assertContentEquals(ts(0), request(first).second)
                for (i in 0..3) Files.delete(dir.resolve("seg$i.ts"))
                playlist(path, 4, 7)
                dvr.refresh()
                assertEquals(8_000L, dvr.status().availableMillis)
                assertTrue("#EXT-X-MEDIA-SEQUENCE:5" in request(dvr.liveUri).second.decodeToString())
                assertContentEquals(ts(0), request(first).second)
                val next = assertNotNull(dvr.rewind(4_000))
                assertNotEquals(replay.uri, next.uri)
                assertEquals(404, request(first).first)
                assertContentEquals(ts(4), request(URI.create(next.uri).resolve("4.ts").toString()).second)
                assertEquals(404, request(dvr.liveUri + "?outside=1").first)
                dvr.liveUri
            }
            assertFailsWith<IOException> { request(url) }
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun unsupportedRemoteEncryptedTraversalAndSymlinkSegmentsAreNeverRead() {
        val dir = Files.createTempDirectory("thysttv-dvr-invalid")
        val elsewhere = Files.createTempFile("thysttv-dvr-outside", ".ts")
        try {
            val path = dir.resolve("live.m3u8")
            Files.write(elsewhere, ts(7))
            val prefix = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n"
            for (unsupported in listOf(
                "#EXTINF:2,\nhttps://example.invalid/video.ts",
                "#EXTINF:2,\n../elsewhere.ts",
                "#EXT-X-KEY:METHOD=AES-128,URI=\"local.key\"\n#EXTINF:2,\nseg0.ts",
                "#EXT-X-BYTERANGE:188@0\n#EXTINF:2,\nseg0.ts",
                "#EXT-X-STREAM-INF:BANDWIDTH=200000\nother.m3u8",
            )) {
                Files.writeString(path, "$prefix$unsupported\n#EXT-X-ENDLIST\n")
                AuthorizedHlsDvr.open(path, pollMillis = null).use { dvr ->
                    assertFalse(dvr.status().ready)
                    assertEquals(404, request(dvr.liveUri).first)
                    assertNull(dvr.rewind(1))
                }
            }
            if (!System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
                Files.createSymbolicLink(dir.resolve("seg0.ts"), elsewhere)
                playlist(path, 0, 0, end = true)
                AuthorizedHlsDvr.open(path, pollMillis = null).use { dvr ->
                    assertFalse(dvr.status().ready)
                    assertEquals(0L, dvr.status().availableMillis)
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
            Files.deleteIfExists(elsewhere)
        }
    }

    @Test fun encoderRestartMaintainsSequenceAndDoesNotMixReplayWithPreviousSession() {
        val dir = Files.createTempDirectory("thysttv-dvr-restart")
        val path = dir.resolve("input.m3u8")
        try {
            for (i in listOf(0, 1, 2, 90, 91, 92)) Files.write(dir.resolve("seg$i.ts"), ts(i))
            playlist(path, 90, 92)
            AuthorizedHlsDvr.open(path, pollMillis = null).use { dvr ->
                assertTrue("#EXT-X-MEDIA-SEQUENCE:0" in request(dvr.liveUri).second.decodeToString())
                val old = assertNotNull(dvr.rewind(5_000))
                playlist(path, 0, 2)
                dvr.refresh()
                val after = request(dvr.liveUri).second.decodeToString()
                assertTrue("#EXT-X-MEDIA-SEQUENCE:3" in after)
                assertTrue("#EXT-X-DISCONTINUITY-SEQUENCE:1" in after)
                assertEquals(6_000L, dvr.status().availableMillis)
                assertContentEquals(ts(90), request(URI.create(old.uri).resolve("0.ts").toString()).second)
                assertContentEquals(ts(0), request(URI.create(dvr.liveUri).resolve("3.ts").toString()).second)
            }
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun optionalRealRewindAndReturnToNativeLiveTransport() {
        if (System.getenv("THYSTTV_NATIVE_SMOKE") != "1") return
        Fixture.open().use { fixture ->
            val bundled = Path.of(URI.create(fixture.uriFor("demo.m3u8")))
            val source = bundled.resolveSibling("capture.m3u8")
            // Publish the synthetic segments through a live (not ENDLIST) local encoder manifest.
            Files.write(source, Files.readAllLines(bundled).filterNot {
                it == "#EXT-X-ENDLIST" || it.startsWith("#EXT-X-PLAYLIST-TYPE:")
            })
            AuthorizedHlsDvr.open(source, pollMillis = null).use { dvr ->
                assertTrue(dvr.status().ready, "Bundled live window was not accepted")
                val replay = assertNotNull(dvr.rewind(14_000))
                runBlocking {
                    withContext(Dispatchers.Main) {
                        MpvMediampPlayer.prepareLibraries()
                        val player = MpvMediampPlayer(Any(), coroutineContext) { it.option("ao", "null") }
                        try {
                            withTimeout(12_000) {
                                player.playUri(dvr.liveUri)
                                assertEquals(MediaStatus.Ready, player.state.value.mediaStatus)
                                player.playUri(replay.uri, startPositionMillis = replay.startMillis)
                                assertEquals(MediaStatus.Ready, player.state.value.mediaStatus)
                                val pos = player.currentPositionMillis.first { it >= replay.startMillis + 300 }
                                assertTrue(pos in replay.startMillis + 300..replay.availableMillis)
                                player.seekTo(2_000)
                                player.currentPositionMillis.first { it in 2_000..3_500 }
                                player.playUri(dvr.liveUri)
                                assertEquals(MediaStatus.Ready, player.state.value.mediaStatus)
                            }
                        } finally { player.close() }
                    }
                }
            }
        }
    }
}
