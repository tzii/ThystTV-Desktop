package thysttv

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.*

class ChatPeopleTest {
    private fun IrcRoom.accept(line: String) = apply(assertNotNull(parseIrc(line)))
    private fun said(id: String, text: String, user: String = "1", tags: String = "") =
        "@display-name=Viewer$user;id=$id;user-id=$user;$tags :viewer$user!viewer@viewer.tmi.twitch.tv PRIVMSG #sample :$text"

    @Test fun repliesAndSpecialMessagesKeepWhatTheyAreAbout() {
        val room = IrcRoom("sample")
        room.accept(said("a", "@Ann yes", tags = "reply-parent-msg-id=x;reply-parent-user-login=ann;reply-parent-display-name=Ann;reply-parent-msg-body=Are\\syou\\shere?;"))
        val reply = room.snapshot().single()
        assertEquals(ChatQuote("ann", "Ann", "Are you here?", "x"), reply.reply)
        assertEquals("viewer1", reply.login)
        assertNull(reply.label)
        for ((tag, label) in listOf("first-msg=1" to "First message here", "bits=100" to "Cheered 100 Bits", "msg-id=highlighted-message" to "Highlighted message",
            "custom-reward-id=r" to "Channel Points reward", "first-msg=0;bits=x" to null)) {
            room.accept(said(tag, "hi", tags = "$tag;"))
            assertEquals(label, room.snapshot().last().label)
        }
    }

    @Test fun roomRulesFollowEveryChange() {
        val room = IrcRoom("sample")
        assertTrue(room.accept("@emote-only=0;followers-only=10;r9k=0;slow=30;subs-only=0 :tmi.twitch.tv ROOMSTATE #sample"))
        assertEquals(listOf("Slow mode: 30 s", "Followers only, for 10 min or longer"), room.rules())
        assertTrue(room.accept("@slow=0 :tmi.twitch.tv ROOMSTATE #sample"))
        assertFalse(room.accept("@slow=0 :tmi.twitch.tv ROOMSTATE #sample"))
        assertTrue(room.accept("@followers-only=-1;subs-only=1;emote-only=1;r9k=1 :tmi.twitch.tv ROOMSTATE #sample"))
        assertEquals(listOf("Subscribers only", "Emotes only", "No repeated messages"), room.rules())
    }

    @Test fun removedMessagesStayMarkedOnlyWhenWanted() {
        val room = IrcRoom("sample", keepRemoved = true)
        room.accept(said("a", "one")); room.accept(said("b", "two", "2")); room.accept(said("c", "three"))
        assertTrue(room.accept("@target-msg-id=b :tmi.twitch.tv CLEARMSG #sample :two"))
        assertFalse(room.accept("@target-msg-id=b :tmi.twitch.tv CLEARMSG #sample :two"))
        assertTrue(room.accept("@ban-duration=600;target-user-id=1 :tmi.twitch.tv CLEARCHAT #sample :viewer1"))
        assertEquals(listOf("one" to true, "two" to true, "three" to true, "viewer1 was timed out for 10 min." to false), room.snapshot().map { it.text to it.removed })
        room.accept("@target-user-id=2 :tmi.twitch.tv CLEARCHAT #sample :viewer2")
        assertEquals("viewer2 was banned.", room.snapshot().last().text)
        assertFalse(room.accept(said("a", "one")), "A late copy doesn't come back unmarked")
        room.accept(":tmi.twitch.tv CLEARCHAT #sample")
        assertEquals("A moderator cleared the chat.", room.snapshot().last().text)
    }

    @Test fun signedInChatReadsRepliesAndLabelsToo() {
        val rows = TwitchChatBuffer("52", "903", keepRemoved = true)
        fun event(type: String, id: String, body: String) = rows.apply(Json.parseToJsonElement("""{"message_id":"ws-$type-$id"}""").jsonObject, Json.parseToJsonElement(
            """{"subscription":{"type":"$type","condition":{"broadcaster_user_id":"52","user_id":"903"}},"event":{"broadcaster_user_id":"52",$body}}""").jsonObject)
        assertTrue(event("channel.chat.message", "a", """"message_id":"a","chatter_user_id":"7","chatter_user_login":"ben","chatter_user_name":"Ben","message_type":"user_intro",
            "message":{"text":"hi"},"reply":{"parent_message_id":"x","parent_message_body":"Hello","parent_user_login":"ann","parent_user_name":"Ann"}"""))
        val line = rows.snapshot().single()
        assertEquals(Triple("ben", ChatQuote("ann", "Ann", "Hello", "x"), "First message here"), Triple(line.login, line.reply, line.label))
        assertTrue(event("channel.chat.message_delete", "a", """"message_id":"a""""))
        assertTrue(rows.snapshot().single().removed)
    }

    @Test fun findsNamesAndLinksWithoutFalseOnes() {
        for (text in listOf("hi @Viewer_1!", "viewer_1 hello", "ok (VIEWER_1)")) assertTrue(chatNames(text, "viewer_1"), text)
        for (text in listOf("viewer_12", "myviewer_1", "nobody")) assertFalse(chatNames(text, "viewer_1"), text)
        assertFalse(chatNames("anything", ""))
        fun links(text: String) = chatLinks(text).map { (range, url) -> text.substring(range) to url }
        assertEquals(listOf("https://a.example/x?y=1" to "https://a.example/x?y=1"), links("see https://a.example/x?y=1, ok"))
        assertEquals(listOf("clips.twitch.tv/Abc-1" to "https://clips.twitch.tv/Abc-1", "HTTP://b.example" to "HTTP://b.example"), links("clips.twitch.tv/Abc-1 and (HTTP://b.example)"))
        assertTrue(links("lol.ok 3.5 a@mail.com file://c.com/x javascript:alert(1) https://user:pw@evil.com https:// e.g. ...").isEmpty())
    }

    @Test fun sendsAReplyOnlyWhenAsked() = runBlocking {
        val session = TwitchSession("public-id", "placeholder-token", "903", "reader", setOf(CHAT_WRITE_SCOPE), Long.MAX_VALUE)
        val bodies = mutableListOf<JsonObject>()
        val wire = ChatSendTransport { _, body -> bodies += Json.parseToJsonElement(body).jsonObject; ChatSendReply(200, """{"data":[{"is_sent":true}]}""") }
        sendTwitchChatMessage(session, "52", "plain", wire)
        sendTwitchChatMessage(session, "52", "answer", wire, replyTo = "parent-id")
        assertEquals(listOf(null, "parent-id"), bodies.map { it["reply_parent_message_id"]?.jsonPrimitive?.content })
    }

    @Test fun readsPeopleAndViewerLists() = runBlocking {
        val asked = mutableListOf<JsonObject>()
        fun gql(reply: String) = TwitchGql { asked += Json.parseToJsonElement(it).jsonObject.getValue("variables").jsonObject; HelixReply(200, reply) }
        val person = assertNotNull(gql("""{"data":{"user":{"login":"ann","displayName":"Ann","createdAt":"2012-11-03T15:50:32.8Z","profileImageURL":"https://static-cdn.jtvnw.net/a.png"}}}""").person("", "Ann"))
        assertEquals(TwitchPerson("ann", "Ann", "https://static-cdn.jtvnw.net/a.png", Instant.parse("2012-11-03T15:50:32.8Z")), person)
        assertEquals(JsonNull to "ann", asked.single()["id"] to asked.single()["l"]?.jsonPrimitive?.content)
        assertNull(gql("""{"data":{"user":null}}""").person("12", ""))
        val viewers = assertNotNull(gql("""{"data":{"user":{"channel":{"chatters":{"count":5,"broadcasters":[{"login":"ann"}],"moderators":[],"vips":null,"viewers":[{"login":"b"},{"login":"b"},{"login":"no name"}]}}}}}""").viewers("ann"))
        assertEquals(ChannelViewers(5, listOf("Broadcaster" to listOf("ann"), "Viewers" to listOf("b"))), viewers)
        assertNull(gql("""{"data":{"user":{"channel":null}}}""").viewers("ann"))
    }

    @OptIn(ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
    @Test fun clickingAMessageOpensTheCardAndReplyFillsTheAnswer() {
        val lines = listOf(
            TwitchChatLine("a", "1", "Ann", "Is this the last boss? https://a.example/guide", null, null, null, login = "ann", label = "First message here"),
            TwitchChatLine("b", "2", "Ben", "@Ann no, there is one more", null, 0x1E90FF, null, login = "ben", reply = ChatQuote("ann", "Ann", "Is this the last boss?")),
            TwitchChatLine("c", "3", "Cleo", "reader did you see that", null, null, null, login = "cleo"),
            TwitchChatLine("d", "4", "Dan", "something rude", null, null, null, login = "dan", removed = true),
        )
        val composing = ChatComposing()
        val sent = mutableListOf<Pair<String, String?>>()
        val state = mutableStateOf(TwitchChatState("Connected", lines, true, rules = listOf("Slow mode: 30 s")))
        val scene = ImageComposeScene(400, 520)
        var frame = 0L
        fun draw(name: String? = null) { repeat(4) { scene.render(frame).use { image -> if (it == 3 && name != null) screenshot(name, image.encodeToData()!!.use { data -> data.bytes }) }; frame += 16_000_000 } }
        fun click(x: Float, y: Float) { for (type in listOf(PointerEventType.Press, PointerEventType.Release)) scene.sendPointerEvent(type, Offset(x, y), button = PointerButton.Primary); draw() }
        fun press(key: Key) { scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown)); scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp)); draw() }
        fun write(text: String) { text.forEach { scene.sendKeyEvent(KeyEvent(Key.Unknown, KeyEventType.Unknown, it.code, nativeEvent =
            java.awt.event.KeyEvent(javax.swing.JPanel(), java.awt.event.KeyEvent.KEY_TYPED, 0, 0, java.awt.event.KeyEvent.VK_UNDEFINED, it))) }; draw() }
        try {
            scene.setContent {
                TwitchChatContent(state.value, "sample", {}, {}, me = "reader", composing = composing, composer = {
                    TwitchChatComposer("reader", true, composing = composing, rules = state.value.rules) { sent += it to composing.reply?.id; ChatSendResult.Sent }
                })
            }
            draw("chat-replies.png")
            click(60f, 300f)
            draw("chat-person.png")
            press(Key.Escape)
            draw("chat-person-closed.png")
            composing.answer(lines[0])
            draw("chat-answering.png")
            write("yes")
            press(Key.Enter)
            assertEquals(listOf<Pair<String, String?>>("yes" to "a"), sent)
            assertNull(composing.reply, "The next message is an ordinary one again")
            composing.name("Ben")
            draw()
            press(Key.Enter)
            assertEquals<Pair<String, String?>>("@Ben" to null, sent.last())
            composing.answer(lines[1])
            draw()
            press(Key.Escape)
            assertNull(composing.reply)
        } finally { scene.close() }
    }

    @OptIn(ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
    @Test fun withoutAMessageBoxAReplyOpensItForOneMessage() {
        val line = TwitchChatLine("a", "1", "Ann", "hello", null, null, null, login = "ann")
        val composing = ChatComposing()
        val sent = mutableListOf<String>()
        var shown = false
        val scene = ImageComposeScene(400, 300)
        var frame = 0L
        fun draw() = repeat(4) { scene.render(frame).close(); frame += 16_000_000 }
        try {
            scene.setContent {
                TwitchChatContent(TwitchChatState("Connected", listOf(line), true), "sample", {}, {}, settings = DesktopSettings(chatInput = false), me = "reader", composing = composing, composer = {
                    DisposableEffect(Unit) { shown = true; onDispose { shown = false } }
                    TwitchChatComposer("reader", true, composing = composing) { sent += it; ChatSendResult.Sent }
                })
            }
            draw()
            assertFalse(shown)
            composing.answer(line)
            draw()
            assertTrue(shown)
            composing.draft = androidx.compose.ui.text.input.TextFieldValue("yes")
            draw()
            for (type in listOf(KeyEventType.KeyDown, KeyEventType.KeyUp)) scene.sendKeyEvent(KeyEvent(Key.Enter, type))
            draw()
            assertEquals(listOf("yes"), sent)
            assertFalse(shown, "It goes away again once the message is sent")
        } finally { scene.close() }
    }

    private fun screenshot(name: String, png: ByteArray) {
        val folder = System.getenv("THYSTTV_SCREENSHOT_DIR") ?: return
        Files.createDirectories(Path.of(folder))
        Files.write(Path.of(folder, name), png)
    }
}
