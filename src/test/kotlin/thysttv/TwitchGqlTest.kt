package thysttv

import kotlinx.coroutines.delay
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

    private val videoToken = """{"data":{"videoPlaybackAccessToken":{"signature":"s","value":"v"}}}"""
    private val progressive = master.replace("#EXTM3U", "#EXTM3U\n#EXT-X-SESSION-DATA:DATA-ID=\"weaver_cluster\",VALUE=\"one\"")

    @Test fun progressiveVideoAsksOnceForTheOtherMasterOfTheSameRecording() = runBlocking {
        val full = master.replace("video.example", "other.example")
        val replies = listOf(progressive, full).iterator()
        val result = TwitchStreams(gql(videoToken, videoToken)) { uri ->
            assertEquals("/vod/v2/42.m3u8", uri.path)
            HelixReply(200, replies.next())
        }.video("42")
        assertEquals(parseQualities(full), result)
        val variables = requests.map { it["variables"]!!.jsonObject }
        assertEquals(listOf("web", "android"), variables.map { it["platform"]!!.jsonPrimitive.content })
        assertTrue(variables.all { it["vodID"]!!.jsonPrimitive.content == "42" })
    }

    @Test fun aSecondShortMasterOrFailedAlternativeKeepsTheOriginalAndCancellationPropagates() = runBlocking {
        val first = progressive.replace("weaver_cluster", "ELASTIC-WEAVER")
        val audio = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1,CODECS=\"mp4a.40.2\"\nhttps://audio.example/list"
        for (next in listOf(HelixReply(200, progressive.replace("video.example", "other.example")),
            HelixReply(403, "[]"), HelixReply(200, "bad playlist"), HelixReply(200, audio), null)) {
            var count = 0
            val result = TwitchStreams(gql(videoToken, videoToken)) {
                if (++count == 1) HelixReply(200, first) else next ?: throw IOException()
            }.video("42")
            assertEquals(2, count)
            assertEquals(parseQualities(first), result)
        }
        var asked = false
        assertFailsWith<kotlinx.coroutines.CancellationException> {
            TwitchStreams(gql(videoToken, videoToken)) {
                if (asked) throw kotlinx.coroutines.CancellationException("Changed channel")
                asked = true
                HelixReply(200, first)
            }.video("42")
        }
        Unit
    }

    @Test fun normalAndRestrictedRecordingsAreNeverRetried() = runBlocking {
        assertEquals(parseQualities(master), TwitchStreams(gql(videoToken)) { HelixReply(200, master) }.video("42"))
        assertFailsWith<PlaybackUnavailable> {
            TwitchStreams(gql(videoToken)) { HelixReply(403, progressive) }.video("42")
        }
        assertEquals(2, requests.size)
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

    @Test fun similarChannelsAreTheLiveOnesTwitchSuggestsForAChannel() = runBlocking {
        val side = """{"data":{"sideNav":{"sections":{"edges":[
            {"node":{"id":"popular-section","content":{"edges":[{"node":{"broadcaster":{"id":"9"}}}]}}},
            {"node":{"id":"provider-side-nav-similar-streamer-currently-watching-1","content":{"edges":[
                {"node":{"broadcaster":{"id":"1"}}},{"node":{"broadcaster":{"id":"2"}}},{"node":{"title":"a video"}}]}}}]}}}}"""
        fun user(id: String, login: String) = """{"stream":{"id":"5$id","viewersCount":$id,"broadcaster":{"id":"$id","login":"$login","displayName":"$login","broadcastSettings":{"title":"Hello"}}}}"""
        val found = gql(side, """{"data":{"users":[${user("1", "sample")},${user("2", "friend")},{"stream":null}]}}""").similar("Sample")
        assertEquals(listOf("friend"), found.map { it.login }, "Not the channel itself, nor what is popular anyway")
        assertEquals(listOf("1", "2"), requests.last()["variables"]!!.jsonObject["ids"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("sample", requests.first()["variables"]!!.jsonObject["input"]!!.jsonObject["contextChannelName"]!!.jsonPrimitive.content)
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

    @Test fun severalPagesOfChatComeInOneRequest(): Unit = runBlocking {
        fun page(id: Int) = """{"data":{"video":{"comments":{"edges":[{"node":{"id":"$id","contentOffsetSeconds":$id,"message":{"fragments":[{"text":"x"}]}}}]}}}}"""
        val asked = mutableListOf<JsonArray>()
        var reply = """[${page(20)},{"errors":[{"message":"service timeout"}],"data":{"video":{"comments":null}}},${page(60)}]"""
        val gql = TwitchGql { body -> asked += Json.parseToJsonElement(body).jsonArray; HelixReply(200, reply) }
        val pages = gql.commentPages("42", listOf(20, 40, 60))
        assertEquals(listOf("20", null, "60"), pages.map { it?.lines?.single()?.id }, "What couldn't be read must not look like silence")
        assertEquals(listOf("20", "40", "60"), asked.single().map { it.jsonObject["variables"]!!.jsonObject["contentOffsetSeconds"]!!.jsonPrimitive.content })
        reply = "[${page(20)}]"
        assertFailsWith<HelixException> { gql.commentPages("42", listOf(20, 40)) }
        reply = """{"error":"Bad Request"}"""
        assertFailsWith<HelixException> { gql.commentPages("42", listOf(20)) }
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

    private fun sent(index: Int = requests.lastIndex) = requests[index]["variables"]!!.jsonObject
    private fun streamRow(id: String, cursor: String?) = """{"cursor":${cursor?.let { "\"$it\"" }},"node":{"id":"$id","createdAt":"2026-01-02T03:04:05Z","viewersCount":12,
        "broadcaster":{"id":"4$id","login":"Sample$id","displayName":"Sample","broadcastSettings":{"title":"Live"}}}}"""

    @Test fun listsGoOnFromTheLastRowUntilTwitchSaysThereIsNoMore() = runBlocking {
        fun page(more: Boolean, vararg rows: String) = """{"data":{"streams":{"edges":[${rows.joinToString(",")}],"pageInfo":{"hasNextPage":$more}}}}"""
        val api = gql(page(true, streamRow("1", null), streamRow("2", "c2")), page(false, streamRow("3", "c3")))
        val chosen = BrowseOptions(StreamOrder.Recent, setOf("EN", "DE"), setOf("Speedrun"), clips = ClipPeriod.Day)
        val first = api.streams(options = chosen)
        assertEquals(listOf("1", "2"), first.items.map { it.id })
        assertEquals(1_767_323_045_000, first.items.first().startedAt)
        assertEquals("c2", first.next)
        assertEquals(Json.parseToJsonElement("""{"sort":"RECENT","broadcasterLanguages":["EN","DE"],"freeformTags":["Speedrun"]}"""), sent()["o"])
        assertEquals(JsonNull, sent()["a"])
        assertNull(api.streams(options = chosen, after = first.next).next)
        assertEquals("c2", sent()["a"]!!.jsonPrimitive.content)
    }

    /** Twitch sometimes answers with an error and no list, which is not the same as an empty one. */
    @Test fun aListThatFailsIsAskedForAgainAndThenReported() = runBlocking<Unit> {
        val failed = """{"errors":[{"message":"service error"}],"data":{"streams":null}}"""
        val empty = """{"data":{"streams":{"edges":[],"pageInfo":{"hasNextPage":false}}}}"""
        assertTrue(gql(failed, empty).streams().items.isEmpty())
        assertEquals(2, requests.size)
        assertEquals("Twitch couldn’t load this list. Try again.", assertFailsWith<HelixException> { gql(failed, failed).streams() }.message)
        assertTrue(gql("""{"data":{"game":null}}""").streams("7").items.isEmpty(), "A category that is gone")
        requests.clear()
        val broken = """{"errors":[{"message":"service error"}],"data":{"game":null}}"""
        assertFailsWith<HelixException> { gql(broken, broken).streams("7") }
        assertEquals(2, requests.size)
        val noChannels = """{"errors":[{"message":"service error"}],"data":{"users":null}}"""
        assertFailsWith<HelixException> { gql(noChannels).newVideos(listOf("44")) }
        assertFailsWith<HelixException> { gql(noChannels).live(listOf("44")) }
    }

    @Test fun videosClipsAndSearchesUseTheirOwnOptions() = runBlocking {
        val node = """"title":"Finale","createdAt":"2026-01-02T03:04:05Z","viewCount":1234,"game":{"id":"3","displayName":"Chess"}"""
        val owner = """{"id":"44","login":"sample","displayName":"Sample"}"""
        val options = BrowseOptions(languages = setOf("DE"), videos = VideoOrder.Views, type = VideoType.Highlights, clips = ClipPeriod.Week)
        val video = gql("""{"data":{"game":{"videos":{"edges":[{"cursor":"x","node":{"id":"9","lengthSeconds":60,"deletedAt":"2026-01-16T03:04:05Z",$node,"owner":$owner}}],"pageInfo":{"hasNextPage":true}}}}}""")
            .gameVideos("3", options).run { assertEquals("x", next); items.single() }
        assertEquals(listOf("9", "44", "sample", "3"), listOf(video.id, video.broadcasterId, video.login, video.gameId))
        assertEquals(14 * 86_400_000L, video.expiresAt!! - video.startedAt!!)
        assertEquals(listOf(1234L, 60_000L), listOf(video.viewers?.toLong(), video.vodDurationMillis))
        assertEquals(listOf("\"VIEWS\"", "[\"HIGHLIGHT\"]", "[\"DE\"]"), listOf("s", "t", "l").map { sent()[it].toString() })
        val clip = gql("""{"data":{"user":{"id":"44","login":"sample","displayName":"Sample","clips":{"edges":[{"cursor":"x","node":{"slug":"Fine-Clip",$node}}]}}}}""").clips("44", options)
        assertEquals("sample", clip.items.single().login)
        assertNull(clip.next)
        assertEquals("LAST_WEEK", sent()["p"]!!.jsonPrimitive.content)
        val found = gql("""{"data":{"searchFor":{"videos":{"cursor":"Mg==","pageInfo":{"hasNextPage":true},"items":[{"id":"9",$node,"owner":$owner},{"id":"8",$node}]}}}}""").searchVideos(" chess ")
        assertEquals(listOf("9"), found.items.map { it.id }, "A video without its channel can't be shown")
        assertEquals("Mg==", found.next)
        assertEquals("chess", sent()["q"]!!.jsonPrimitive.content)
        assertFailsWith<HelixException> { gql().team("../x") }
        Unit
    }

    @Test fun newVideosOfSeveralChannelsComeNewestFirst() = runBlocking {
        fun user(id: Int, day: String) = """{"id":"$id","login":"c$id","displayName":"C$id","videos":{"edges":[{"node":{"id":"$id$id","title":"V","createdAt":"${day}T00:00:00Z"}}]}}"""
        val found = gql("""{"data":{"users":[${user(1, "2026-01-01")},null,${user(2, "2026-02-01")},{"id":"3","login":"c3","videos":null}]}}""").newVideos(listOf("1", "2", "3", "bad", "1"))
        assertEquals(listOf("22", "11"), found.map { it.id })
        assertEquals("""["1","2","3"]""", sent()["ids"].toString())
    }

    @Test fun manyChannelsAreAskedAboutInGroupsAFewAtATime() = runBlocking {
        var busy = 0
        var most = 0
        val asked = mutableListOf<List<String>>()
        val api = TwitchGql { body ->
            busy++
            most = maxOf(most, busy)
            val ids = Json.parseToJsonElement(body).jsonObject["variables"]!!.jsonObject["ids"]!!.jsonArray.map { it.jsonPrimitive.content }
            asked += ids
            delay(20)
            busy--
            HelixReply(200, """{"data":{"users":[${ids.joinToString(",") { """{"id":"$it","login":"c$it","displayName":"C","lastBroadcast":{"startedAt":"2026-01-01T00:00:00Z"},
                "videos":{"edges":[{"node":{"id":"$it","title":"V","createdAt":"2026-01-01T00:00:00Z"}}]}}""" }}]}}""")
        }
        val channels = (1..1_050).map(Int::toString)
        assertEquals(channels.toSet(), api.lastLive(channels).keys)
        assertEquals(4, most)
        asked.clear()
        assertEquals(150, api.newVideos(channels).size)
        assertEquals(channels, asked.flatten().sortedBy(String::toInt), "Channels after the first 300 count too")
    }

    @Test fun aboutPageKeepsOnlySafeAddresses() = runBlocking {
        val about = assertNotNull(gql("""{"data":{"user":{"id":"44","login":"sample","displayName":"Sample","description":"Hello\nthere","createdAt":"2016-01-02T03:04:05Z",
            "followers":{"totalCount":1234},"lastBroadcast":{"startedAt":"2026-01-02T03:04:05Z"},"roles":{"isAffiliate":false,"isPartner":true},
            "channel":{"socialMedias":[{"title":"Site","url":"https://example.com/a"},{"title":"Bad","url":"javascript:alert(1)"},{"title":"","url":"https://example.com/b"}]},
            "panels":[{"title":"Rules","description":"Be **kind**","imageURL":"https://panels.twitch.tv/panel-1-image","linkURL":"file:///c:/x"},
                {"title":null,"description":null,"imageURL":"http://example.com/x.png"},{},
                {"title":"","description":"","imageURL":"https://panels.twitch.tv/panel-2-image","linkURL":"http://example.com/shop"}],
            "primaryTeam":{"name":"team-one","displayName":"Team One"}}}}""").about("44"))
        assertEquals("Hello\nthere", about.description)
        assertEquals("Twitch Partner", about.role)
        assertEquals(1234L, about.followers)
        assertEquals(listOf("Site" to "https://example.com/a", "https://example.com/b" to "https://example.com/b"), about.links)
        assertEquals(listOf("https://panels.twitch.tv/panel-1-image" to null, "https://panels.twitch.tv/panel-2-image" to "http://example.com/shop"),
            about.panels.map { it.picture to it.link })
        assertEquals("team-one" to "Team One", about.team)
        assertNull(gql("""{"data":{"user":null}}""").about("44"))
        assertEquals("Rules\nBe kind, see the site https://example.com/a and https://example.com/b",
            plainPanel("## Rules\nBe **kind**, see [the site](https://example.com/a) and [https://example.com/b](https://example.com/b)"))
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
