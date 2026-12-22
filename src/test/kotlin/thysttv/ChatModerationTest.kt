package thysttv

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.io.IOException
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChatModerationTest {
    private fun session(scopes: Set<String> = MODERATOR_SCOPES) = TwitchSession("client", "access", "903", "mod", scopes, Long.MAX_VALUE)
    private class Asked(val method: String, val uri: URI, val body: String?)

    private fun run(draft: String, session: TwitchSession = session(), replies: (Asked) -> HelixReply): Pair<ChatSendResult, List<Asked>> = runBlocking {
        val asked = mutableListOf<Asked>()
        val act = assertNotNull(ChatCommand.read(draft).act, draft)
        moderateChat(session, "52", act) { _, method, uri, body -> Asked(method, uri, body).let { asked += it; replies(it) } } to asked
    }

    private val works: (Asked) -> HelixReply = { if (it.uri.path.endsWith("/users")) HelixReply(200, """{"data":[{"id":"77","login":"someone"}]}""") else HelixReply(204) }

    @Test fun aTimeoutNamesThePersonTheTimeAndTheReason() {
        val (result, asked) = run("/timeout @someone 1h being  rude", replies = works)
        assertEquals("someone is timed out for 1 h.", assertIs<ChatSendResult.Done>(result).text)
        assertEquals(listOf("GET", "POST"), asked.map { it.method })
        assertEquals("https://api.twitch.tv/helix/moderation/bans?broadcaster_id=52&moderator_id=903", asked[1].uri.toString())
        assertEquals("""{"data":{"user_id":"77","duration":3600,"reason":"being rude"}}""", asked[1].body)
    }

    @Test fun onlyBanLeavesTheTimeOut() {
        assertEquals("""{"data":{"user_id":"77"}}""", run("/ban someone", replies = works).second[1].body)
        for (draft in listOf("/timeout someone soon", "/timeout someone 0", "/timeout someone -5", "/timeout someone 3w", "/timeout someone 10x", "/timeout", "/timeout some.one"))
            assertNull(ChatCommand.read(draft).act, draft)
        assertTrue("600" in run("/timeout someone", replies = works).second[1].body.orEmpty())
    }

    @Test fun roomCommandsSendWhatTheyName() {
        fun body(draft: String) = run(draft, replies = works).second.single().also { assertEquals("PATCH", it.method) }.body
        assertEquals("""{"slow_mode":true,"slow_mode_wait_time":30}""", body("/slow"))
        assertEquals("""{"slow_mode":true,"slow_mode_wait_time":120}""", body("/slow 2m"))
        assertEquals("""{"slow_mode":false}""", body("/slowoff"))
        assertEquals("""{"follower_mode":true,"follower_mode_duration":0}""", body("/followers"))
        assertEquals("""{"follower_mode":true,"follower_mode_duration":10}""", body("/followers 10"))
        assertEquals("""{"follower_mode":true,"follower_mode_duration":10080}""", body("/followers 1w"))
        assertEquals("""{"emote_mode":true}""", body("/EmoteOnly"))
        for (draft in listOf("/slow 1", "/slow 500", "/followers soon", "/followers 200d")) assertNull(ChatCommand.read(draft).act, draft)
    }

    @Test fun otherCommands() {
        val clear = run("/clear", replies = works).second.single()
        assertEquals("DELETE" to "broadcaster_id=52&moderator_id=903", clear.method to clear.uri.query)
        val unban = run("/unban someone", replies = works).second[1]
        assertEquals("DELETE" to "broadcaster_id=52&moderator_id=903&user_id=77", unban.method to unban.uri.query)
        assertEquals("""{"message":"hello all","color":"blue"}""", run("/announceblue hello all", replies = works).second.single().body)
        assertNull(ChatCommand.read("/clear someone").act)
        assertEquals("/timeout name 10m reason", ChatCommand.read("/time").problem)
        assertNotNull(ChatCommand.read("/raid someone").problem)
    }

    @Test fun refusalsAndLostAnswersAreSaidAndNothingIsRepeated() {
        fun said(status: Int, message: String = "") = run("/ban someone") { if (it.uri.path.endsWith("/users")) works(it) else HelixReply(status, """{"message":"$message"}""") }
        assertEquals("someone is banned already.", assertIs<ChatSendResult.Rejected>(said(400, "The user specified in the user_id field is already banned.").first).text)
        assertEquals("Only moderators of this channel can do this.", assertIs<ChatSendResult.Rejected>(said(403).first).text)
        assertIs<ChatSendResult.AwaitingConfirmation>(said(500).first)
        val (lost, asked) = run("/clear") { throw IOException("gone") }
        assertIs<ChatSendResult.AwaitingConfirmation>(lost)
        assertEquals(1, asked.size)
        val nobody = run("/ban someone") { HelixReply(200, """{"data":[]}""") }
        assertIs<ChatSendResult.Rejected>(nobody.first)
        assertEquals(1, nobody.second.size)
    }

    @Test fun nothingIsAskedWithoutThePermission() {
        val (result, asked) = run("/ban someone", session(setOf(CHAT_WRITE_SCOPE)), works)
        assertEquals(MODERATE_SIGN_IN, assertIs<ChatSendResult.Rejected>(result).text)
        assertTrue(asked.isEmpty())
        assertTrue(signInScopes(true, true).none { it in MODERATOR_SCOPES })
        assertTrue(signInScopes(true, false, true).none { it in MODERATOR_SCOPES })
        assertTrue(signInScopes(true, true, true).containsAll(MODERATOR_SCOPES))
    }

    @Test fun moderatorsCannotTurnOnThemselvesOrTheOwner() {
        val moderator = ChatModerator(session(), "52") { ChatSendResult.Done(it.done) }
        fun line(user: String) = TwitchChatLine("m", user, "Someone", "hi", null, null, null)
        assertTrue(moderator.over(line("77")))
        assertFalse(moderator.over(line("903")))
        assertFalse(moderator.over(line("52")))
        assertFalse(moderator.over(line("77").copy(notice = true)))
    }

    @Test fun whereTheAccountModeratesIsReadPageByPage() = runBlocking {
        val asked = mutableListOf<String>()
        val helix = TwitchHelix("client", "access", "903") { uri, _, _ ->
            asked += uri.query
            HelixReply(200, if ("after=" in uri.query) """{"data":[{"broadcaster_id":"52"}],"pagination":{}}""" else """{"data":[{"broadcaster_id":"51"}],"pagination":{"cursor":"next"}}""")
        }
        assertTrue(helix.moderates("52"))
        assertEquals(2, asked.size)
        assertFalse(helix.moderates("99"))
    }

    @Test fun commandsAreSuggestedOnlyToThoseWhoCanUseThem() {
        assertEquals(listOf("/timeout"), chatCompletions("/ti", emptyList(), emptyList(), commands = true))
        assertTrue(chatCompletions("/ti", emptyList(), emptyList()).isEmpty())
        assertTrue(chatCompletions("/timeout s", emptyList(), emptyList(), commands = true).isEmpty())
    }

    @Test fun aConversationIsFoundFromAnyOfItsMessages() {
        fun line(id: String, reply: ChatQuote? = null) = TwitchChatLine(id, "1", "A", id, null, null, null, reply = reply)
        val first = line("first"); val other = line("other")
        val second = line("second", ChatQuote("a", "A", "first", "first", "first"))
        val third = line("third", ChatQuote("a", "A", "second", "second", "first"))
        val lines = listOf(first, other, second, third)
        for (from in listOf(first, second, third)) assertEquals(listOf("first", "second", "third"), chatThread(from, lines).map { it.id })
        assertEquals(listOf("second", "third"), chatThread(third, lines - first).map { it.id })
        assertEquals(listOf("other"), chatThread(other, lines).map { it.id })
    }

    @Test fun repliesAndNoticesAreReadFromTheChat() {
        val room = IrcRoom("sample")
        val apply = { raw: String -> assertTrue(room.apply(assertNotNull(parseIrc(raw)))) }
        apply("@id=b;user-id=2;display-name=B;reply-parent-msg-id=a;reply-thread-parent-msg-id=root;reply-parent-display-name=A;reply-parent-user-login=a;reply-parent-msg-body=hey :b!b@b PRIVMSG #sample :@A yes")
        apply("@id=c;user-id=3;login=c;msg-id=resub;system-msg=C\\ssubscribed. :tmi.twitch.tv USERNOTICE #sample")
        val (reply, sub) = room.snapshot()
        assertEquals(ChatQuote("a", "A", "hey", "a", "root"), reply.reply)
        assertTrue(sub.passing && sub.notice)
        assertFalse(reply.passing)
    }

    @Test fun emotesTellWhereTheyComeFrom() = runBlocking {
        assertEquals(EmoteService.SevenTv to "https://7tv.app/emotes/01ABC", emotePage("https://cdn.7tv.app/emote/01ABC/2x.webp"))
        assertEquals(EmoteService.BetterTtv to "https://betterttv.com/emotes/5f", emotePage("https://cdn.betterttv.net/emote/5f/2x"))
        assertNull(emotePage("https://elsewhere.example/emote/5f/2x"))
        val asked = mutableListOf<String>()
        val gql = TwitchGql { asked += it; HelixReply(200, """{"data":{"emote":{"type":"SUBSCRIPTIONS","subscriptionTier":"TIER_2","owner":{"login":"sample","displayName":"Sample"}}}}""") }
        assertEquals("For subscribers of Sample, tier 2", emoteOriginText(gql.emoteOrigin("emotesv2_abc")))
        assertEquals("emotesv2_abc", Json.parseToJsonElement(asked.single()).jsonObject["variables"]!!.jsonObject["id"].toString().trim('"'))
        assertEquals("Twitch emote for everyone", emoteOriginText(EmoteOrigin("GLOBALS", "", "", "")))
        assertEquals("Twitch emote", emoteOriginText(null))
        val text = "hi KEKW wide"
        val span = ChatPictureSpan(3, 12, listOf(ChatEmoteSpan(3, 7, "u1", "u1"), ChatEmoteSpan(8, 12, "u2", "u2", true)))
        val picks = span.picks(text, ChatAssets(channel = mapOf("KEKW" to ChatEmote("u1"))), null)
        assertEquals(listOf("KEKW" to "{0} emote of this channel", "wide" to "{0} emote for everyone"), picks.map { it.name to it.scope })
    }
}
