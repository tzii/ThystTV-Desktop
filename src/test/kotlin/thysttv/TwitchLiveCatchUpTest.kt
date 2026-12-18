package thysttv

import kotlinx.coroutines.runBlocking
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TwitchLiveCatchUpTest {
    private val seen = mutableListOf<URI>()
    private val live = HelixItem(HelixKind.STREAM, "101", "Example", broadcasterId = "20", login = "creator", live = true)
    private val current = """{"id":"101","user_id":"20","user_login":"creator","user_name":"Creator"}"""

    private fun archive(id: Int, stream: Int, owner: Int = 20, visibility: String = "public", kind: String = "archive", time: String = "1h23m45s") =
        """{"id":"$id","stream_id":"$stream","user_id":"$owner","user_login":"creator","type":"$kind","viewable":"$visibility","duration":"$time","url":"https://elsewhere.invalid/"}"""

    private fun api(vararg responses: String) = TwitchHelix("application", "fictional-token", "88") { uri, _, _ ->
        seen += uri
        HelixReply(200, """{"data":[${responses[seen.lastIndex]}],"pagination":{"cursor":"not-used"}}""")
    }

    @Test fun exactPublicArchiveOnlyAndRequestedPosition() = runBlocking {
        val matching = archive(501, 101)
        val fromAnotherBroadcast = archive(502, 100)
        val fromAnotherBroadcaster = archive(503, 101, owner = 21)
        val nonPublic = archive(504, 101, visibility = "private")
        val highlight = archive(505, 101, kind = "highlight")
        val noTime = archive(506, 101, time = "unknown")
        val recorded = assertNotNull(api(current, listOf(fromAnotherBroadcast, fromAnotherBroadcaster, nonPublic,
            highlight, noTime, matching).joinToString(","), current).liveArchive(live))
        assertEquals("101", recorded.streamId)
        assertEquals("501", recorded.item.id)
        assertEquals("https://www.twitch.tv/videos/501", recorded.item.url)
        assertEquals(5_025_000L, recorded.durationMillis)
        assertEquals(0L, recorded.startMillis(null))
        assertEquals(4_845_000L, recorded.startMillis(180_000))
        assertTrue(recorded.covers(180_000))
        assertFalse(recorded.covers(5_025_001))
        assertEquals(listOf("/helix/streams", "/helix/videos", "/helix/streams"), seen.map(URI::getPath))
        assertEquals("user_id=20&first=1", seen[0].rawQuery)
        assertEquals("user_id=20&sort=time&type=archive&first=8", seen[1].rawQuery)
    }

    @Test fun noArchiveGuessOrAdditionalFetchWhenSelectedStreamIsStale() = runBlocking {
        assertNull(api(current.replace("101", "102")).liveArchive(live))
        assertEquals(1, seen.size)
        seen.clear()
        assertNull(api("").liveArchive(live.copy(kind = HelixKind.CHANNEL, id = "20")))
        assertEquals(1, seen.size)
        seen.clear()
        assertNull(api(current, archive(501, 100)).liveArchive(live))
        assertEquals(2, seen.size)
    }

    @Test fun liveSearchCardResolvesActiveIdButNotOfflineCard() = runBlocking {
        val channel = live.copy(kind = HelixKind.CHANNEL, id = "20")
        assertEquals("101", api(current, archive(501, 101), current).liveArchive(channel)?.streamId)
        seen.clear()
        assertNull(api().liveArchive(channel.copy(live = false)))
        assertTrue(seen.isEmpty())
    }

    @Test fun exactSelectedArchiveCanBeOfferedJustAfterTheStreamEnds() = runBlocking {
        val recorded = assertNotNull(api("", archive(501, 101), "").liveArchive(live))
        assertEquals("501", recorded.item.id)
        assertEquals(3, seen.size)
    }

    @Test fun newlyStartedStreamInvalidatesResultBeforeItCanReplaceThePlayer() = runBlocking {
        val restarted = current.replace("101", "102")
        assertNull(api(current, archive(501, 101), restarted).liveArchive(live))
        assertEquals(3, seen.size)
    }

    @Test fun exactArchiveWithNoDurationOffersFromStartButDoesNotGuessOffsets() = runBlocking {
        val archive = assertNotNull(api(current, archive(501, 101, time = "0s"), current).liveArchive(live))
        assertEquals(0L, archive.startMillis(null))
        assertFalse(archive.covers(30_000L))
    }

    @Test fun verifiesHumanReadableDurationBounds() {
        assertEquals(10_000L, parseTwitchVodDuration("10s"))
        assertEquals(60_000L, parseTwitchVodDuration("1m"))
        assertEquals(604_800_000L, parseTwitchVodDuration("168h"))
        for (invalid in listOf(null, "", "0s", "-1s", "10m60s", "99x1s", "169h", "1h\n"))
            assertNull(parseTwitchVodDuration(invalid))
    }
}
