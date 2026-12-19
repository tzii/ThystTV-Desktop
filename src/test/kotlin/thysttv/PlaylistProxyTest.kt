package thysttv

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** An HTTP proxy on this PC that wants a password. It connects for real only when [connects]. */
internal class TestProxy(private val connects: Boolean) : AutoCloseable {
    private val server = ServerSocket(0, 20, InetAddress.getLoopbackAddress())
    val port get() = server.localPort
    /** Every request line, with the password that came with it. */
    val asked = CopyOnWriteArrayList<Pair<String, String?>>()

    init {
        thread(isDaemon = true) { while (true) { val client = try { server.accept() } catch (_: IOException) { break }; thread(isDaemon = true) { client.use { try { serve(it) } catch (_: IOException) {} } } } }
    }

    private fun serve(client: Socket) {
        while (true) {
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) head.append(client.getInputStream().read().takeIf { it >= 0 }?.toChar() ?: return)
            val lines = head.lines()
            val login = lines.firstOrNull { it.startsWith("Proxy-Authorization: Basic ", true) }?.let { String(Base64.getDecoder().decode(it.substringAfterLast(' '))) }
            asked += lines.first() to login
            if (login != "viewer:p:ss") {
                client.getOutputStream().write("HTTP/1.1 407 Who are you\r\nProxy-Authenticate: Basic realm=\"test\"\r\nContent-Length: 0\r\n\r\n".toByteArray())
                continue
            }
            if (!connects) { client.getOutputStream().write("HTTP/1.1 502 No\r\nContent-Length: 0\r\n\r\n".toByteArray()); return }
            val (host, port) = lines.first().split(' ')[1].split(':')
            Socket(host, port.toInt()).use { site ->
                client.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n".toByteArray())
                thread(isDaemon = true) { try { client.getInputStream().copyTo(site.getOutputStream()) } catch (_: IOException) {}; runCatching { site.close() } }
                site.getInputStream().copyTo(client.getOutputStream())
            }
            return
        }
    }

    override fun close() = server.close()
}

class PlaylistProxyTest {
    private val token = """{"data":{"streamPlaybackAccessToken":{"signature":"sig","value":"token"}}}"""
    private val master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1,RESOLUTION=1280x720,FRAME-RATE=60.000\nhttps://video.example/720.m3u8\n"
    private val httpProxy = PlaylistProxy(proxyToken = true, proxyPlaylist = true, host = "proxy.example", port = 8080)
    private val direct = mutableListOf<URI>()
    private val proxied = mutableListOf<String>()

    private fun streams(proxy: PlaylistProxy, own: HelixReply = HelixReply(200, master)) = TwitchStreams(
        TwitchGql { direct += URI("https://gql.twitch.tv/gql"); HelixReply(200, token) }, { proxy },
        { TwitchGql { proxied += "gql.twitch.tv"; HelixReply(200, token) } }, { uri, _ -> proxied += uri.host; HelixReply(200, master) },
    ) { direct += it; if (it.host == "lists.example") own else HelixReply(200, master) }

    @Test fun ownAddressIsAskedInsteadOfTwitch() = runBlocking {
        val proxy = PlaylistProxy(useAddress = true, address = "https://lists.example/live/\$channel?q=1")
        val relative = HelixReply(200, master.replace("https://video.example/720.m3u8", "720.m3u8"))
        assertEquals("https://lists.example/live/720.m3u8", streams(proxy, relative).live("Sample") { error("It worked") }.single().url)
        assertEquals(listOf("https://lists.example/live/sample?q=1"), direct.map(URI::toString))
    }

    @Test fun twitchIsAskedWhenTheOwnAddressGivesNothing() = runBlocking {
        val proxy = PlaylistProxy(useAddress = true, address = "https://lists.example/\$channel")
        for (reply in listOf(HelixReply(500, ""), HelixReply(200, "<html>"))) {
            var failed = 0
            assertEquals("720p60", streams(proxy, reply).live("sample") { failed++ }.single().name)
            assertEquals(1, failed)
        }
        assertEquals(listOf("lists.example", "gql.twitch.tv", "usher.ttvnw.net"), direct.take(3).map { it.host })
    }

    @Test fun eachRequestGoesThroughTheHttpProxyOnlyWhenChosen() = runBlocking {
        streams(httpProxy).live("sample")
        assertEquals(listOf("gql.twitch.tv", "usher.ttvnw.net"), proxied)
        assertEquals(emptyList(), direct)
        streams(httpProxy.copy(proxyToken = false)).live("sample")
        assertEquals(listOf("gql.twitch.tv"), direct.map { it.host })
        proxied.clear(); direct.clear()
        streams(httpProxy.copy(proxyToken = false, proxyPlaylist = false)).live("sample")
        assertFailsWith<PlaybackUnavailable> { streams(httpProxy).clip("SomeClip") }
        assertEquals(emptyList(), proxied)
    }

    @Test fun thePasswordIsSentToTheProxyAndAFailureNamesIt() = runBlocking {
        TestProxy(connects = false).use { proxy ->
            val settings = PlaylistProxy(proxyToken = true, host = "127.0.0.1", port = proxy.port, user = "viewer", password = "p:ss")
            val failure = assertFailsWith<PlaybackUnavailable> { TwitchStreams(proxy = { settings }) { error("Not asked directly") }.live("sample") }
            assertTrue("HTTP proxy" in failure.message!!)
            assertEquals(listOf("CONNECT gql.twitch.tv:443 HTTP/1.1" to null, "CONNECT gql.twitch.tv:443 HTTP/1.1" to "viewer:p:ss"), proxy.asked.take(2))
        }
    }

    @Test fun mistakesAreExplained() {
        assertNull(PlaylistProxy(address = "nonsense", host = "a b").run { addressError ?: hostError }, "Nothing is used, so nothing is wrong")
        assertNotNull(PlaylistProxy(useAddress = true, address = "https://lists.example/live").addressError)
        assertNotNull(PlaylistProxy(useAddress = true, address = "http://lists.example/\$channel").addressError)
        assertNull(PlaylistProxy(useAddress = true, address = "https://lists.example/\$channel.m3u8").addressError)
        assertNull(httpProxy.hostError)
        for (bad in listOf(httpProxy.copy(host = "http://proxy.example"), httpProxy.copy(host = ""), httpProxy.copy(port = null), httpProxy.copy(port = 70_000))) {
            assertNotNull(bad.hostError); assertNull(bad.route)
        }
        assertFalse("secret" in httpProxy.copy(password = "secret").toString())
    }

    @Test fun settingsAreKeptEncrypted() {
        val path = Files.createTempDirectory("thysttv-proxy").resolve("proxy.bin")
        val file = SealedFile(path, { it.reversedArray() }, { it.reversedArray() })
        val all = httpProxy.copy(useAddress = true, address = "https://lists.example/\$channel", user = "viewer", password = "p\"ss")
        assertTrue(file.save { PlaylistProxies.write(all) })
        assertFalse("proxy.example" in Files.readString(path))
        assertEquals(all, file.load(64 * 1024, PlaylistProxies::read))
        Files.writeString(path, "damaged")
        assertNull(file.load(64 * 1024, PlaylistProxies::read))
        assertFalse("playlist-proxy-v1.bin" in Backup.NAMES)
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    @Test fun dialogRenders() {
        val scene = ImageComposeScene(760, 760)
        try {
            scene.setContent {
                CompositionLocalProvider(LocalLook provides Look.Dark) {
                    androidx.compose.material3.MaterialTheme(Look.Dark.scheme) { ProxyDialog(httpProxy.copy(port = null, user = "viewer", password = "secret"), { true }) {} }
                }
            }
            repeat(40) { scene.render(it * 16_000_000L).close() }
            scene.render(700_000_000).use { image ->
                val bytes = image.encodeToData()!!.use { it.bytes }
                assertTrue(bytes.size > 8_000)
                System.getenv("THYSTTV_SCREENSHOT_DIR")?.let { Files.write(Files.createDirectories(Path.of(it)).resolve("ThystTV-Desktop-proxy.png"), bytes) }
            }
        } finally { scene.close() }
    }
}
