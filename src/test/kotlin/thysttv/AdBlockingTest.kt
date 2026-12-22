package thysttv

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.*

class AdBlockingTest {
    private val clean = "#EXTM3U\n#EXTINF:2.000,live\nhttps://video.ttvnw.net/1.ts\n"
    private val withAd = "#EXTM3U\n#EXT-X-DATERANGE:ID=\"stitched-ad-1\",CLASS=\"twitch-stitched-ad\",DURATION=30.0\n#EXTINF:2.000,\nhttps://video.ttvnw.net/ad.ts\n"
    private fun master(from: String) = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1,RESOLUTION=1280x720,FRAME-RATE=60.000\nhttps://$from/720.m3u8\n"
    private val token = """{"data":{"streamPlaybackAccessToken":{"signature":"sig","value":"token"}}}"""
    private val asked = CopyOnWriteArrayList<String>()

    /** Every server lists its own media playlist, so that a test can decide what each one plays. */
    private fun streams(proxy: PlaylistProxy, server: (String) -> HelixReply = { HelixReply(200, master("$it.ttvnw.net")) }, media: (String) -> String = { clean }) =
        TwitchStreams(TwitchGql { HelixReply(200, token) }, { proxy }) { uri ->
            asked += uri.host
            when {
                uri.host == "usher.ttvnw.net" -> HelixReply(200, master("twitch.ttvnw.net"))
                uri.path == "/720.m3u8" -> HelixReply(200, media(uri.host.removeSuffix(".ttvnw.net")))
                else -> server(uri.host)
            }
        }

    @Test fun aChosenServerIsUsedAndTwitchIsNotAsked() = runBlocking {
        val server = AdServer.all[2]
        val found = streams(PlaylistProxy(blockAds = true, server = server.id)).liveSource("Sample") { error("It worked") }
        assertEquals(server, found.server)
        assertEquals("https://${server.host}.ttvnw.net/720.m3u8", found.qualities.single().url)
        assertEquals(setOf(server.host, "${server.host}.ttvnw.net"), asked.toSet())
        assertEquals("/live/sample", server.addressFor("Sample").path)
    }

    @Test fun serversThatFailPlayAdsOrLeadElsewhereAreSkipped() = runBlocking {
        val (broken, ads, foreign, good) = AdServer.all.map { it.host }
        val streams = streams(PlaylistProxy(blockAds = true), { host ->
            when (host) { broken -> HelixReply(500, ""); foreign -> HelixReply(200, master("video.example")); else -> HelixReply(200, master("$host.ttvnw.net")) }
        }, { if (it == ads) withAd else clean })
        // The rest is avoided, so the good one is the only answer whichever worked before.
        assertEquals(good, streams.liveSource("sample", setOf(AdServer.all.last().id)) { error("It worked") }.server?.host)
        assertFalse("video.example" in asked)
    }

    @Test fun twitchPlaysWhenNoServerIsLeft() = runBlocking {
        var told = 0
        val found = streams(PlaylistProxy(blockAds = true)).liveSource("sample", AdServer.all.map { it.id }.toSet()) { told++ }
        assertNull(found.server)
        assertEquals("https://twitch.ttvnw.net/720.m3u8", found.qualities.single().url)
        assertEquals(1, told)
        assertEquals(listOf("usher.ttvnw.net"), asked)
    }

    @Test fun nothingGoesThroughAServerUnlessAskedFor() = runBlocking {
        assertNull(streams(PlaylistProxy()).liveSource("sample") { error("Nothing failed") }.server)
        assertEquals(listOf("usher.ttvnw.net"), asked)
    }

    @Test fun aServerThatDoesNotAnswerOnlyCostsItsHeadStart() = runBlocking {
        val never = CompletableDeferred<Unit>()
        assertEquals("second", firstAnswer(listOf("dead", "second"), headStart = 50, limit = 5_000) { if (it == "dead") { never.await(); null } else it })
        assertNull(firstAnswer(listOf("a", "b"), headStart = 5_000, limit = 5_000) { null }, "Two quick failures don’t wait for the head start")
        assertNull(firstAnswer(listOf("dead"), headStart = 10, limit = 80) { delay(60_000); it })
    }

    @Test fun anAdThatGetsThroughLeadsToTheNextServer() = runBlocking {
        var playing = clean
        val media = TwitchMedia(TwitchPlay(HelixItem(HelixKind.STREAM, "1", "Sample", login = "sample", live = true)), streams(PlaylistProxy(blockAds = true), media = { playing }))
        media.source("")
        val first = assertNotNull(media.server)
        assertFalse(media.adGotThrough())
        playing = withAd
        assertTrue(media.adGotThrough())
        playing = clean
        media.avoidServer(); media.expire(); media.source("")
        assertNotEquals(first, media.server)
        assertNull(media.notice)
    }

    @Test fun onlyTwitchsOwnMarkCountsAsAnAd() {
        assertTrue(hasAd(withAd))
        assertFalse(hasAd(clean + "#EXT-X-DATERANGE:ID=\"source-1\",CLASS=\"twitch-stream-source\",X-TV-TWITCH-STREAM-SOURCE=\"live\"\n"))
    }

    @Test fun switchingOffAlsoStopsTheOwnAddressButKeepsIt() {
        val own = PlaylistProxy(useAddress = true, address = "https://lists.example/\$channel")
        assertTrue(own.blocking)
        assertEquals(PlaylistProxy(address = own.address), own.withBlocking(false))
        val chosen = PlaylistProxy(blockAds = true, server = AdServer.all[1].id)
        assertEquals(chosen, PlaylistProxies.read(PlaylistProxies.write(chosen)))
        assertEquals("", PlaylistProxies.read(PlaylistProxies.write(chosen.copy(server = "gone")))!!.server)
        assertEquals(PlaylistProxy(host = "h"), PlaylistProxies.read("""{"format":"thysttv-playlist-proxy/1","host":"h"}"""), "Saved before ad blocking existed")
    }
}
