package thysttv

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlin.test.*

class ChannelEventsTest {
    private fun event(text: String, wall: Long = 0) = parseChannelEvent(Json.parseToJsonElement(text).jsonObject) { wall }
    private fun poll(status: String, id: String = "p", votes: Int = 3, left: Int = 60_000) = assertIs<ChannelEvent.Vote>(event(
        """{"type":"POLL_UPDATE","data":{"poll":{"poll_id":"$id","title":"Next game?","status":"$status","choices":[
           {"choice_id":"1","title":"Chess","votes":{"total":$votes}},{"choice_id":"2","title":"Go","votes":{"total":1}},{"choice_id":"3","title":""}],
           "votes":{"total":4},"remaining_duration_milliseconds":$left}}}"""))
    private fun raid(type: String, id: String = "r") =
        event("""{"type":"$type","raid":{"id":"$id","target_id":"42","target_login":"next_one","target_display_name":"Next One","viewer_count":1234}}""")

    @Test fun readsPollsPredictionsRaidsAndStreamChanges() {
        val poll = poll("ACTIVE")
        assertEquals(listOf("Chess" to 3L, "Go" to 1L), poll.choices.map { it.title to it.amount })
        assertEquals(60_000L, poll.leftMillis)
        val prediction = assertIs<ChannelEvent.Vote>(event("""{"type":"event-updated","data":{"event":{"id":"e","created_at":"1970-01-01T00:00:10.5Z",
            "prediction_window_seconds":120,"status":"RESOLVED","title":"Win?","winning_outcome_id":"b","outcomes":[
            {"id":"a","title":"Yes","total_points":5000000000,"total_users":2},{"id":"b","title":"No","total_points":1,"total_users":1}]}}}""", 30_500))
        assertTrue(prediction.prediction)
        assertEquals(100_000L, prediction.leftMillis)
        assertEquals("b", prediction.winner)
        assertEquals(5_000_000_000L, prediction.choices.first().amount)
        assertEquals(ChannelEvent.Raid("r", "42", "next_one", "Next One", 1234), raid("raid_update_v2"))
        assertIs<ChannelEvent.RaidGo>(raid("raid_go_v2"))
        assertEquals(ChannelEvent.RaidCancelled("r"), raid("raid_cancel_v2"))
        assertEquals(ChannelEvent.Viewers(11233), event("""{"type":"viewcount","server_time":1.5,"viewers":11233}"""))
        assertEquals(ChannelEvent.Details("New title", "509658", "Just Chatting"),
            event("""{"type":"broadcast_settings_update","status":"New\ttitle","game_id":509658,"game":"Just Chatting"}"""))
        assertEquals(ChannelEvent.Online(false), event("""{"type":"stream-down"}"""))
    }

    @Test fun ignoresWhatItCannotTrust() {
        assertNull(event("""{"type":"commercial","length":90}"""))
        assertNull(event("""{"type":"viewcount","viewers":-1}"""))
        assertNull(event("""{"type":"raid_update_v2","raid":{"id":"r","target_id":"42","target_login":"../evil"}}"""))
        assertNull(event("""{"type":"POLL_UPDATE","data":{"poll":{"title":"no id"}}}"""))
        assertNull(event("""{"data":[]}"""))
    }

    @Test fun cardsFollowTheSameRulesAsAndroid() {
        var time = 1_000L
        val now = ChannelNow { time }
        now.apply(poll("ACTIVE"))
        assertEquals(61_000L, now.poll.card?.endsAt)
        time += 5_000
        now.apply(poll("ACTIVE", votes = 9, left = 99_000))
        assertEquals(61_000L, now.poll.card?.endsAt, "A later update keeps the deadline")
        assertEquals(9L, now.poll.card?.item?.choices?.first()?.amount)
        now.poll.close()
        now.apply(poll("ACTIVE"))
        assertNull(now.poll.card, "A closed vote stays closed")
        now.apply(poll("COMPLETED"))
        val result = assertNotNull(now.poll.card, "The result shows even if the vote was closed")
        assertNull(result.endsAt)
        assertEquals(time + 20_000, result.until)
        now.poll.expire(result)
        assertNull(now.poll.card)
        now.apply(poll("ARCHIVED"))
        now.apply(poll("ACTIVE", id = "q"))
        assertNotNull(now.poll.card, "The next poll shows again")
    }

    @Test fun aClosedOrCancelledRaidDoesNotMoveTheViewer() {
        val now = ChannelNow { 0 }
        now.apply(raid("raid_update_v2")!!)
        assertNotNull(now.raid.card)
        now.raid.close()
        now.apply(raid("raid_go_v2")!!)
        assertNull(now.leaving)
        now.apply(raid("raid_update_v2", "s")!!)
        now.apply(raid("raid_cancel_v2", "s")!!)
        assertNull(now.raid.card)
        now.apply(raid("raid_update_v2", "t")!!)
        now.apply(raid("raid_go_v2", "t")!!)
        val target = assertNotNull(now.leaving).target()
        assertTrue(TwitchPlay.from(target)!!.live)
        assertEquals("next_one", target.login)
    }

    @Test fun changesReplaceWhatTheListSaid() {
        val now = ChannelNow { 0 }
        val item = HelixItem(HelixKind.STREAM, "1", "Channel", "Old title · Chess", "1", "channel", viewers = 5, live = true, gameId = "7", gameName = "Chess")
        assertEquals(item, now.current(item))
        now.apply(ChannelEvent.Details("New title", "8", "Go"))
        now.apply(ChannelEvent.Viewers(9))
        assertEquals(item.copy(subtitle = "New title · Go", gameId = "8", gameName = "Go", viewers = 9), now.current(item))
    }

    private class FakeSocket : IrcSocket {
        override val frames = Channel<String>(Channel.UNLIMITED)
        val sent = Channel<String>(Channel.UNLIMITED)
        override fun send(text: String) { sent.trySend(text) }
        override fun close() { frames.cancel() }
    }

    @Test fun subscribesAfterTheWelcomeSkipsRepeatsAndReconnects() = runBlocking {
        withTimeout(10_000) {
            val sockets = Channel<FakeSocket>(Channel.UNLIMITED)
            val found = async { channelEvents("42", { FakeSocket().also(sockets::trySend) }, retryMillis = 5).take(3).toList() }
            fun viewers(id: String, count: Int) = buildJsonObject {
                put("type", "notification"); put("id", id)
                putJsonObject("notification") { put("pubsub", """{"type":"viewcount","viewers":$count}""") }
            }.toString()
            val welcome = """{"type":"welcome","welcome":{"keepaliveSec":15}}"""
            suspend fun topics(socket: FakeSocket) = List(5) {
                Json.parseToJsonElement(socket.sent.receive()).jsonObject["subscribe"]!!.jsonObject["pubsub"]!!.jsonObject["topic"]!!.jsonPrimitive.content
            }
            val first = sockets.receive()
            assertTrue(first.sent.tryReceive().isFailure, "Nothing is sent before the welcome")
            first.frames.send(welcome)
            assertEquals(listOf("video-playback-by-id.42", "broadcast-settings-update.42", "raid.42", "polls.42", "predictions-channel-v1.42"), topics(first))
            for (frame in listOf("not json", viewers("a", 1), viewers("a", 1), viewers("b", 2), """{"type":"reconnect"}""")) first.frames.send(frame)
            val second = sockets.receive()
            second.frames.send(welcome)
            assertEquals(5, topics(second).size)
            second.frames.send(viewers("b", 2)); second.frames.send(viewers("c", 3))
            assertEquals(listOf(1, 2, 3), found.await().map { (it as ChannelEvent.Viewers).count })
        }
    }

    @Test fun anUnusableChannelConnectsNowhere() = runBlocking {
        assertEquals(emptyList(), channelEvents("", { error("No connection expected") }).toList())
    }
}
