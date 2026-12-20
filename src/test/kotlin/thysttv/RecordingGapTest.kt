package thysttv

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.*
import org.junit.Assume.assumeTrue
import org.openani.mediamp.mpv.MPVHandle
import org.openani.mediamp.mpv.MpvMediampPlayer
import org.openani.mediamp.playUri
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Plays a recording in which the streamer's connection dropped, from a server that can be slow. */
class RecordingGapTest {
    /** The video and sound of [packets] (MPEG-TS) as if they had been recorded [millis] later. */
    private fun later(packets: ByteArray, millis: Long): ByteArray {
        val out = packets.copyOf()
        fun byte(at: Int) = out[at].toLong() and 255
        for (start in out.indices step 188) {
            val extra = byte(start + 3).toInt() and 0x20 != 0
            if (extra && byte(start + 4) > 0 && byte(start + 5).toInt() and 0x10 != 0) {
                val at = start + 6
                val time = ((byte(at) shl 25) or (byte(at + 1) shl 17) or (byte(at + 2) shl 9) or (byte(at + 3) shl 1) or (byte(at + 4) shr 7)) + millis * 90
                for (i in 0..3) out[at + i] = (time shr (25 - 8 * i)).toByte()
                out[at + 4] = ((time and 1 shl 7) or (byte(at + 4) and 0x7F)).toByte()
            }
            val body = start + 4 + if (extra) 1 + byte(start + 4).toInt() else 0
            if (byte(start + 1).toInt() and 0x40 == 0 || body + 19 > start + 188 || byte(body) != 0L || byte(body + 1) != 0L || byte(body + 2) != 1L) continue
            val times = when (byte(body + 7).toInt() shr 6) { 2 -> 1; 3 -> 2; else -> 0 }
            for (n in 0 until times) {
                val at = body + 9 + 5 * n
                val time = ((byte(at) shr 1 and 7 shl 30) or (byte(at + 1) shl 22) or (byte(at + 2) shr 1 shl 15) or (byte(at + 3) shl 7) or (byte(at + 4) shr 1)) + millis * 90
                out[at] = ((byte(at) and 0xF1) or (time shr 30 and 7 shl 1)).toByte()
                out[at + 1] = (time shr 22).toByte()
                out[at + 2] = ((time shr 15 and 0x7F shl 1) or 1).toByte()
                out[at + 3] = (time shr 7).toByte()
                out[at + 4] = ((time and 0x7F shl 1) or 1).toByte()
            }
        }
        return out
    }

    /** Half a minute of recording, of which everything from [AT] on was recorded [GAP] later. */
    private fun file(name: String): ByteArray {
        val bytes = RecordingGapTest::class.java.getResourceAsStream("/fixture/$name")!!.use { it.readBytes() }
        val first = "vodsegment%02d.ts".format(AT / 2_000)
        return when {
            name.endsWith(".ts") -> if (name >= first) later(bytes, GAP) else bytes
            else -> bytes.decodeToString().replace(Regex("(#EXTINF.*\\s+$first)"), "#EXT-X-DISCONTINUITY\n$1").toByteArray()
        }
    }

    private inner class Server : AutoCloseable {
        @Volatile var delayMillis = 0L
        private val threads = Executors.newCachedThreadPool()
        private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            executor = threads
            createContext("/") { exchange ->
                val name = exchange.requestURI.path.trim('/')
                val bytes = file(name)
                if (name.endsWith(".ts")) Thread.sleep(delayMillis)
                runCatching { exchange.use { it.sendResponseHeaders(200, bytes.size.toLong()); it.responseBody.write(bytes) } }
            }
            start()
        }
        val playlist = "http://127.0.0.1:${server.address.port}/vod.m3u8"
        override fun close() { server.stop(0); threads.shutdownNow() }
    }

    private inner class Watching(private val media: TwitchMedia, private val player: MpvMediampPlayer, private val scope: CoroutineScope) {
        private val handle = player.impl as MPVHandle
        /** As Main.kt does. */
        val job = scope.launch { player.currentPositionMillis.collect { media.reached(it) } }

        /** Where the player really is. Null when it isn't past [AT] and not before it either, so it says where it was sent. */
        private fun real() = player.currentPositionMillis.value.let { clock -> if (clock < AT) clock else if (clock < AT + GAP) null else clock - GAP }

        suspend fun until(position: Long) = withTimeout(15_000) { while ((real() ?: 0) < position) delay(50) }

        fun seek(target: Long) = media.seek(scope, handle, target)

        /** Waits until the player has arrived and plays, then compares. [early] when it may start with the segment. */
        suspend fun check(what: String, target: Long, early: Boolean = false) {
            val began = System.nanoTime()
            val shown = mutableListOf<Long>()
            withTimeout(15_000) {
                do { delay(50); shown += media.position.value }
                while (handle.getPropertyBooleanOrNull("seeking") == true || media.position.value < target + 200 || real() == null)
            }
            delay(300)
            val real = assertNotNull(real())
            println("$what: asked $target, is at $real, shown ${media.position.value}, after ${(System.nanoTime() - began) / 1_000_000} ms")
            assertTrue(shown.all { it in target - 60..target + 1_500 }, "$what: never shows anything else, but $shown")
            assertTrue(abs(real - media.position.value) < if (early) 2_200 else 100, "$what: shows ${media.position.value} at $real")
            assertTrue(real in target - (if (early) 2_000 else 60)..target + 2_000, "$what: asked $target, is at $real")
        }
    }

    private fun play(findGaps: suspend (String) -> RecordingGaps?, run: suspend CoroutineScope.(Server, TwitchMedia, MpvMediampPlayer) -> Unit) {
        assumeTrue("Set THYSTTV_NATIVE_SMOKE=1 to decode natively", System.getenv("THYSTTV_NATIVE_SMOKE") == "1")
        Server().use { server ->
            runBlocking {
                withContext(Dispatchers.Main) {
                    // Without a window, AWT would end the player's thread whenever it is idle.
                    val awake = launch { while (true) delay(200) }
                    preparePlayer()
                    val player = MpvMediampPlayer(Any(), coroutineContext) { it.option("ao", "null") }
                    val recording = HelixItem(HelixKind.VIDEO, "1", "Recording", vodDurationMillis = 30_000)
                    val token = """{"data":{"videoPlaybackAccessToken":{"value":"{}","signature":"x"}}}"""
                    val master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1,RESOLUTION=640x360\nhttps://recording.test/vod.m3u8\n"
                    val media = TwitchMedia(TwitchPlay(recording), TwitchStreams(TwitchGql { HelixReply(200, token) }) { HelixReply(200, master) }, findGaps = findGaps)
                    try {
                        withTimeout(60_000) {
                            configureNetworkPlayback(player.impl as MPVHandle, media.play)
                            media.source("")
                            run(server, media, player)
                        }
                    } finally { player.close(); awake.cancel() }
                }
            }
        }
    }

    private val jumps = listOf("back across it" to 12_000L, "forward across it" to 19_000L, "back before the start" to 5_000L,
        "far forward" to 21_000L, "back a little" to 17_000L, "far back" to 1_000L, "to the gap" to 14_000L)

    @Test fun landsWhereAsked() = play({ url -> RecordingGaps.of(url) { file, _ -> file(file.substringAfterLast('/')) } }) { server, media, player ->
        for (slow in listOf(0L, 700L)) {
            println("== each part takes $slow ms")
            server.delayMillis = slow
            val start = if (slow == 0L) 12_500L else 17_000L
            media.opened(start)
            player.playUri(server.playlist, startPositionMillis = start)
            val watching = Watching(media, player, this)
            media.look(player.impl as MPVHandle, start)
            watching.check("opened", start)
            if (start < AT) {
                watching.until(AT + 500)
                watching.check("played across the gap", AT)
            }
            for ((what, target) in jumps) {
                watching.seek(target)
                watching.check(what, target)
            }
            watching.job.cancel()
            player.stopPlayback()
        }
    }

    /** When Twitch's playlist or the time stamps can't be read, only what has been played tells about gaps. */
    @Test fun landsCloseWithoutKnowingTheGaps() = play({ null }) { server, media, player ->
        media.opened(12_500)
        player.playUri(server.playlist, startPositionMillis = 12_500)
        val watching = Watching(media, player, this)
        watching.until(AT + 500)
        // It can't know about a gap that is loaded but hasn't been played.
        for ((what, target) in jumps.filter { it.second <= 12_000 }) {
            watching.seek(target)
            watching.check(what, target, early = true)
        }
        watching.job.cancel()
    }

    private companion object {
        const val AT = 14_000L
        const val GAP = 30_000L
    }
}
