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
    private val stream = """{"id":"100","user_id":"44","user_name":"Straße","user_login":"StraSSe","title":"Live!","game_name":"Chess","viewer_count":0,"started_at":"2026-01-02T03:04:05Z","thumbnail_url":"https://static-cdn.jtvnw.net/previews-ttv/live_user_strasse-{width}x{height}.jpg"}"""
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
        assertEquals(1_767_323_045_000, first.startedAt)
        assertTrue(first.thumbnail.endsWith("-320x180.jpg"))
        assertEquals("/helix/streams/followed", seen[0].path)
        assertEquals("user_id=777&first=100", seen[0].rawQuery)
        assertEquals("user_id=777&first=100&after=cursor%2B%2F%3D%26", seen[1].rawQuery)
    }

    @Test fun everyFollowedChannelIsReadUpToALimit() = runBlocking {
        fun rows(page: Int) = (1..100).joinToString(",") { """{"broadcaster_id":"${page * 1000 + it}","broadcaster_login":"c${page}_$it","broadcaster_name":"C"}""" }
        assertEquals(1_250, client(*Array(13) { page(if (it < 12) rows(it) else rows(it).split("},").take(50).joinToString("},") + "}", "p$it".takeIf { _ -> it < 12 }) }).followedChannels().size)
        assertEquals(13, seen.size)
        seen.clear()
        // A list that never ends doesn't keep the app busy for good.
        assertEquals(4_000, client(*Array(60) { page(rows(it), "p$it") }).followedChannels().size)
        assertEquals(40, seen.size)
    }

    @Test fun followedChannelIsNotClaimedLiveAndSeveralPagesAreRead() = runBlocking {
        val row = """{"broadcaster_id":"44","broadcaster_login":"Swift","broadcaster_name":"Swift","is_live":true}"""
        val account = client(page(row, "one"), page("", "two"), page(row)).followedChannels().single()
        assertEquals(HelixKind.CHANNEL, account.kind)
        assertEquals("swift", account.login)
        assertFalse(account.live)
        assertEquals("44", account.broadcasterId)
        assertEquals(3, seen.size)
        assertEquals("/helix/channels/followed", seen.first().path)
        assertTrue(seen.all { it.rawQuery.contains("user_id=777") })
    }

    @Test fun malformedRowsAreSkippedAndSensitiveValuesStayOutOfFailures() = runBlocking {
        val badName = stream.replace("StraSSe", "bad/name")
        val api = client(page("$badName,{},1,$stream"), HelixReply(200, "private-test-token"),
            HelixReply(200, """{"data":false}"""))
        assertEquals(1, api.following().size)
        repeat(2) {
            val failure = assertFailsWith<HelixException> { api.followedChannels() }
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
        assertFailsWith<CancellationException> { runBlocking { cancelled.following() } }
    }

    @Test fun invalidInputNeverLeavesTheDevice() = runBlocking {
        val api = client()
        for (bad in listOf("123&secret=456", "bad", "1/2")) assertFailsWith<HelixException> { api.emotes(bad, own = true) }
        assertTrue(seen.isEmpty())
    }
}
