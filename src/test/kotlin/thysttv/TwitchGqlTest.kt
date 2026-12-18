package thysttv

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.io.IOException
import java.net.URI
import kotlin.test.*

class TwitchGqlTest {
    private val requests = mutableListOf<JsonObject>()
    private fun gql(vararg replies: String) = replies.iterator().let { next ->
        TwitchGql { body -> requests += Json.parseToJsonElement(body).jsonObject; HelixReply(200, next.next()) }
    }

    private val master = """
        #EXTM3U
        #EXT-X-STREAM-INF:BANDWIDTH=8534030,RESOLUTION=1920x1080,CODECS="avc1.64002A,mp4a.40.2",FRAME-RATE=60.000,STABLE-VARIANT-ID="1080p60",IVS-NAME="1080p60",IVS-VARIANT-SOURCE="source"
        https://video.example.ttvnw.net/source.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=160000,CODECS="mp4a.40.2",STABLE-VARIANT-ID="audio_only",IVS-NAME="Audio Only"
        https://video.example.ttvnw.net/audio.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=1427999,RESOLUTION=852x480,CODECS="avc1.4D401F,mp4a.40.2",FRAME-RATE=30.000,STABLE-VARIANT-ID="480p30"
        https://video.example.ttvnw.net/480.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=3422999,RESOLUTION=1280x720,CODECS="avc1.4D401F,mp4a.40.2",FRAME-RATE=60.000,STABLE-VARIANT-ID="720p60"
        https://video.example.ttvnw.net/720.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=1,RESOLUTION=284x160,FRAME-RATE=30.000
        http://insecure.example/160.m3u8
    """.trimIndent()

    @Test fun qualitiesAreOrderedLabelledAndHttpsOnly() {
        val found = parseQualities(master)
        assertEquals(listOf("1080p60", "720p60", "480p", AUDIO_QUALITY), found.map { it.name })
        assertTrue(found[0].source)
        assertTrue(found.last().audioOnly)
        assertFalse(found.toString().contains("http"), "Playlist URLs carry a token")
        assertTrue(parseQualities("<html>").isEmpty())
        // An old recording names its source "chunked" and leaves out the frame rate.
        val old = parseQualities("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1,RESOLUTION=1280x720,VIDEO=\"720p60\"\nhttps://a.example/v.m3u8")
        assertEquals("720p60", old.single().name)
    }

    @Test fun preferredQualityFallsBackToTheNextSmallerOne() {
        val found = parseQualities(master)
        assertEquals("1080p60", pickQuality(found, null)?.name)
        assertEquals("480p", pickQuality(found, "480p")?.name)
        assertEquals("720p60", pickQuality(found, "900p60")?.name)
        assertEquals("480p", pickQuality(found, "160p")?.name, "Never falls back to audio for a small video")
        assertNull(pickQuality(emptyList(), "720p"))
    }

    @Test fun playbackErrorsAreReadableAndNeverExposeTheToken() = runBlocking {
        val token = """{"data":{"streamPlaybackAccessToken":{"signature":"SIGNATURE","value":"SECRET"},"videoPlaybackAccessToken":{"signature":"SIGNATURE","value":"SECRET"}}}"""
        suspend fun message(reply: HelixReply, live: Boolean) = assertFailsWith<PlaybackUnavailable> {
            TwitchStreams(gql(token)) { reply }.run { if (live) live("sample") else video("42") }
        }.message.orEmpty()
        assertEquals("This channel is offline.", message(HelixReply(404, ""), true))
        assertTrue("subscribers" in message(HelixReply(403, """[{"error_code":"vod_manifest_restricted"}]"""), false))
        assertTrue("region" in message(HelixReply(403, """[{"error_code":"content_geoblocked"}]"""), true))
        val failure = assertFailsWith<PlaybackUnavailable> { TwitchStreams(gql(token)) { throw IOException("https://usher/?token=SECRET") }.live("sample") }
        assertFalse("SECRET" in failure.message.orEmpty())
        assertFailsWith<PlaybackUnavailable> { TwitchStreams(gql("""{"data":{"streamPlaybackAccessToken":null}}""")).live("sample") }
        Unit
    }

    @Test fun playlistRequestCarriesTheTokenOnlyToTwitchsPlaylistHost() = runBlocking {
        var requested: URI? = null
        val token = """{"data":{"streamPlaybackAccessToken":{"signature":"s+g","value":"{\"a\":1}"}}}"""
        TwitchStreams(gql(token)) { requested = it; HelixReply(200, master) }.live("Sample")
        val uri = assertNotNull(requested)
        assertEquals("usher.ttvnw.net", uri.host)
        assertTrue(uri.path.endsWith("/sample.m3u8"))
        assertTrue("sig=s%2Bg" in uri.rawQuery && "token=%7B%22a%22%3A1%7D" in uri.rawQuery)
        assertEquals("sample", requests.single()["variables"]!!.jsonObject["login"]!!.jsonPrimitive.content)
    }

    @Test fun recordedChatKeepsOrderEmotesBadgesAndTheNextPage() = runBlocking {
        val page = gql("""{"data":{"video":{"comments":{"pageInfo":{"hasNextPage":true},"edges":[
            {"cursor":"c1","node":{"id":"1","contentOffsetSeconds":12,"commenter":{"id":"9","login":"viewer","displayName":"Viewer"},
             "message":{"userColor":"#FF0000","userBadges":[{"setID":"moderator","version":"1"}],
              "fragments":[{"text":"hi ","emote":null},{"text":"Kappa","emote":{"emoteID":"25"}}]}}},
            {"cursor":"c2","node":{"id":"2","contentOffsetSeconds":13,"commenter":null,"message":{"fragments":[{"text":"gone"}]}}}
        ]}}}}""").comments("42", offsetSeconds = 12)
        val (first, second) = page.lines
        assertEquals("hi Kappa", first.text)
        assertEquals(listOf(ChatEmoteSpan(3, 8, "25")), first.emotes)
        assertEquals("MOD", first.badge)
        assertEquals(12_000L, first.replayPositionMs)
        assertEquals("Deleted user", second.author)
        assertEquals("c2", page.next)
        assertEquals(VodCommentPage(emptyList(), null), gql("""{"data":{"video":{"comments":null}}}""").comments("42", 0))
    }

    @Test fun chaptersAreNamedAndOrderedAndASingleOneIsLeftOut() = runBlocking {
        fun moments(vararg nodes: String) = """{"data":{"video":{"moments":{"edges":[${nodes.joinToString(",") { """{"node":$it}""" }}]}}}}"""
        val chess = """{"positionMilliseconds":60000,"description":"x","details":{"game":{"displayName":"Chess"}}}"""
        val talk = """{"positionMilliseconds":0,"description":"Just Chatting","details":{}}"""
        assertEquals(listOf(TwitchChapter("Just Chatting", 0), TwitchChapter("Chess", 60_000)),
            gql(moments(chess, talk, """{"positionMilliseconds":null,"description":"y"}""")).chapters("99"))
        assertEquals(emptyList(), gql(moments(talk)).chapters("99"))
        assertEquals(emptyList(), gql("""{"data":{"video":null}}""").chapters("99"))
    }

    @Test fun recordingMustBelongToTheSameBroadcast() = runBlocking {
        val reply = """{"data":{"user":{"stream":{"id":"7","archiveVideo":{"id":"99","lengthSeconds":600}}}}}"""
        assertEquals(TwitchRecording("99", 600_000), gql(reply).recording("sample", "7"))
        assertEquals(TwitchRecording("99", 600_000), gql(reply).recording("sample", null))
        assertNull(gql(reply).recording("sample", "8"))
        assertNull(gql("""{"data":{"user":{"stream":{"id":"7","archiveVideo":null}}}}""").recording("sample", "7"))
    }

    @Test fun identifiersAreValidatedBeforeAnythingIsSent() = runBlocking {
        for (bad in listOf("", "../x", "a b", "12\"}")) {
            assertFailsWith<HelixException> { gql().videos(bad) }
            assertFailsWith<HelixException> { gql().liveToken(bad) }
        }
        assertFailsWith<PlaybackUnavailable> { gql().clipQualities("a/b") }
        assertTrue(requests.isEmpty())
    }
}
