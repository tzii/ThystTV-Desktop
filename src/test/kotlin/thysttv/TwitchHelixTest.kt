package thysttv

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TwitchHelixTest {
    private val stream = """{"id":"100","user_id":"44","user_name":"Straße","user_login":"StraSSe","title":"Live!","game_name":"Chess","viewer_count":0,"thumbnail_url":"https://static-cdn.jtvnw.net/previews-ttv/live_user_strasse-{width}x{height}.jpg"}"""
    private val game = """{"id":"3","name":"Chess","box_art_url":"https://static-cdn.jtvnw.net/ttv-boxart/3-{width}x{height}.jpg"}"""
    private val seen = mutableListOf<URI>()

    private fun client(vararg replies: HelixReply) = TwitchHelix("app", "private-test-token", "777") { uri, client, token ->
        assertEquals("api.twitch.tv", uri.rawAuthority)
        assertEquals("https", uri.scheme)
        assertEquals("app", client)
        assertEquals("private-test-token", token)
        assertFalse(uri.toString().contains(token))
        seen.add(uri)
        replies[seen.lastIndex]
    }

    private fun page(rows: String, cursor: String? = null): HelixReply {
        val pagination = if (cursor != null) """{"cursor":"$cursor"}""" else "{}"
        return HelixReply(200, """{"data":[$rows],"pagination":$pagination}""")
    }

    @Test fun followingHandlesOpaqueCursorMovingDuplicatesAndRepeatedCursor() = runBlocking {
        val next = stream.replace("\"100\"", "\"101\"").replace("\"44\"", "\"45\"")
        val results = client(page(stream, "cursor+/=&"), page("$stream,$next", "cursor+/=&")).following()
        assertEquals(listOf("100","101"), results.map { it.id })
        val first = results.first()
        assertTrue(first.live)
        assertEquals(0, first.viewers)
        assertEquals("Straße", first.title)
        assertEquals("Chess · Live!", first.subtitle)
        assertEquals("44", first.broadcasterId)
        assertEquals("https://www.twitch.tv/strasse", first.url)
        assertTrue(first.thumbnail.endsWith("-320x180.jpg"))
        assertEquals("/helix/streams/followed", seen[0].path)
        assertEquals("user_id=777&first=100", seen[0].rawQuery)
        assertEquals("user_id=777&first=100&after=cursor%2B%2F%3D%26", seen[1].rawQuery)
    }

    @Test fun followedChannelIsNotClaimedLiveAndPaginationBudgetIsEnforced() = runBlocking {
        val row = """{"broadcaster_id":"44","broadcaster_login":"Swift","broadcaster_name":"Swift","is_live":true}"""
        val account = client(page(row, "one"), page("", "two"), page(row, "three")).followedChannels().single()
        assertEquals(HelixKind.CHANNEL, account.kind)
        assertEquals("swift", account.login)
        assertFalse(account.live)
        assertEquals("44", account.broadcasterId)
        assertEquals(3, seen.size)
        assertEquals("/helix/channels/followed", seen.first().path)
        assertTrue(seen.all { it.rawQuery.contains("user_id=777") })
    }

    @Test fun gamesAndStreamsDrillDownUseCategoryFilterAndBudget() = runBlocking {
        val api = client(page(game, "cursor"), page(game, "next"), page(stream), page(stream))
        val category = api.games().single()
        assertTrue(category.thumbnail.endsWith("180x240.jpg"))
        assertNull(category.url)
        assertEquals(HelixKind.GAME, category.kind)
        assertTrue(api.popular(category.id).single().live)
        assertEquals(HelixKind.STREAM, api.popular().single().kind)
        assertEquals("/helix/games/top", seen.first().path)
        assertEquals("/helix/streams", seen[2].path)
        assertEquals("game_id=3&first=30", seen[2].rawQuery)
        assertEquals("first=30", seen[3].rawQuery)
    }

    @Test fun searchesEncodeUnicodeAmpersandsAndSpacesAndRespectEmptyInput() = runBlocking {
        val result = """{"id":"99","display_name":"Fab","broadcaster_login":"fab","game_name":"Chess","is_live":true}"""
        val api = client(page(result), page(game))
        assertTrue(api.search(" ").isEmpty())
        val account = api.search(" café & music ").single()
        assertEquals("99", account.id)
        assertEquals("https://www.twitch.tv/fab", account.url)
        assertTrue(account.live)
        assertEquals(HelixKind.GAME, api.searchGames("Chess").single().kind)
        assertEquals("/helix/search/channels", seen[0].path)
        assertEquals("query=caf%C3%A9%20%26%20music&first=30", seen[0].rawQuery)
        assertEquals("/helix/search/categories", seen[1].path)
    }

    @Test fun videosAndClipsUseCanonicalUrlsNotRemoteRedirects() = runBlocking {
        val video = """{"id":"300","user_id":"44","user_login":"foo","url":"https://unsafe.example","title":"Series","created_at":"2026-01-02T03:04:05Z","thumbnail_url":"https://static-cdn.jtvnw.net/cf/%{width}x%{height}.jpg"}"""
        val clip = """{"id":"A_fine-Clip","broadcaster_id":"44","broadcaster_name":"Foo","title":"Finale","url":"file:///evil","thumbnail_url":"https://static-cdn.jtvnw.net.evil.example/a.jpg"}"""
        val api = client(page(video), page(clip))
        val vod = api.videos("44").single()
        assertEquals(HelixKind.VIDEO, vod.kind)
        assertEquals("https://www.twitch.tv/videos/300", vod.url)
        assertEquals("foo · 2026-01-02", vod.subtitle)
        assertEquals("https://static-cdn.jtvnw.net/cf/320x180.jpg", vod.thumbnail)
        val highlight = api.clips("44").single()
        assertEquals(HelixKind.CLIP, highlight.kind)
        assertEquals("https://clips.twitch.tv/A_fine-Clip", highlight.url)
        assertEquals("", highlight.thumbnail)
        assertEquals("user_id=44&sort=time&first=30", seen[0].rawQuery)
        assertEquals("broadcaster_id=44&first=30", seen[1].rawQuery)
    }

    @Test fun malformedRowsAreSkippedAndSensitiveValuesStayOutOfFailures() = runBlocking {
        val badName = stream.replace("StraSSe", "bad/name")
        val api = client(page("$badName,{},1,$stream"), HelixReply(200, "private-test-token"),
            HelixReply(200, """{"data":false}"""))
        assertEquals(1, api.popular().size)
        repeat(2) {
            val failure = assertFailsWith<HelixException> { api.games() }
            assertFalse(failure.stackTraceToString().contains("private-test-token"))
        }
        assertFalse(api.toString().contains("private-test-token"))
    }

    @Test fun statusAndTransportFailuresDoNotLeakOrRetry() = runBlocking {
        for (code in listOf(401, 403, 429, 503, 302)) {
            seen.clear()
            val error = assertFailsWith<HelixException> {
                client(HelixReply(code, "private-test-token")).following()
            }
            assertEquals(code, error.status)
            assertFalse(error.stackTraceToString().contains("private-test-token"))
            assertEquals(1, seen.size)
        }
        val badNetwork = TwitchHelix("app", "token", "1") { _, _, _ -> error("private-test-token") }
        val failure = assertFailsWith<HelixException> { badNetwork.following() }
        assertNull(failure.status)
        assertFalse(failure.stackTraceToString().contains("private-test-token"))
    }

    @Test fun cancellationPropagatesWithoutBeingConvertedToConnectionFailure() {
        val cancelled = TwitchHelix("app", "token", "1") { _, _, _ -> throw CancellationException() }
        assertFailsWith<CancellationException> { runBlocking { cancelled.games() } }
    }

    @Test fun invalidInputNeverLeavesTheDevice() = runBlocking {
        val api = client()
        assertFailsWith<HelixException> { api.videos("123&secret=456") }
        assertFailsWith<HelixException> { api.clips("bad") }
        assertFailsWith<HelixException> { api.search("x".repeat(151)) }
        assertFailsWith<HelixException> { api.popular("1/2") }
        assertTrue(seen.isEmpty())
    }
}
