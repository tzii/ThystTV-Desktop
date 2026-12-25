package thysttv

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerEventType
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.Json
import kotlin.test.*

class NativeChatTest {
    private fun IrcRoom.accept(line: String) = apply(assertNotNull(parseIrc(line)))
    private fun message(id: String, text: String, user: String = "1", tags: String = "") =
        "@badges=moderator/1,subscriber/12;color=#FF0000;display-name=View\\ser;id=$id;user-id=$user;tmi-sent-ts=1000;$tags :viewer!viewer@viewer.tmi.twitch.tv PRIVMSG #sample :$text"

    @Test fun messagesKeepEmotePositionsAcrossEmojiAndActions() {
        val room = IrcRoom("sample")
        assertTrue(room.accept(message("a", "👋 Kappa Kappa", tags = "emotes=25:2-6,8-12;")))
        val line = room.snapshot().single()
        assertEquals(listOf("Kappa", "Kappa"), line.emotes.map { line.text.substring(it.start, it.end) })
        assertEquals("View er", line.author)
        assertEquals("MOD", line.badge)
        assertEquals(listOf("moderator/1", "subscriber/12"), line.badges)
        assertTrue(room.accept(message("b", "\u0001ACTION Kappa waves\u0001", tags = "emotes=25:0-4;")))
        assertEquals("Kappa waves", room.snapshot().last().text)
        assertTrue(room.accept(message("c", "short", tags = "emotes=25:2-60,x-1,4-2/b?d:0-1;")))
        assertTrue(room.snapshot().last().emotes.isEmpty(), "Positions outside the text are ignored")
    }

    @Test fun moderationRemovesMessagesAndLateCopiesStayRemoved() {
        val room = IrcRoom("sample")
        room.accept(message("a", "one")); room.accept(message("b", "two", user = "2")); room.accept(message("c", "three"))
        assertFalse(room.accept(message("a", "one")), "Duplicates are ignored")
        assertFalse(room.accept(message("z", "elsewhere").replace("#sample", "#other")))
        assertTrue(room.accept("@target-msg-id=b :tmi.twitch.tv CLEARMSG #sample :two"))
        assertFalse(room.accept(message("b", "two", user = "2")))
        assertTrue(room.accept("@ban-duration=10;target-user-id=1 :tmi.twitch.tv CLEARCHAT #sample :viewer"))
        assertTrue(room.snapshot().isEmpty())
        assertTrue(room.accept("@id=n;system-msg=Viewer\\ssubscribed! :tmi.twitch.tv USERNOTICE #sample"))
        assertEquals("Viewer subscribed!", room.snapshot().single().run { assertTrue(notice); text })
    }

    private class FakeSocket : IrcSocket {
        override val frames = Channel<String>(Channel.UNLIMITED)
        val sent = Channel<String>(Channel.UNLIMITED)
        override fun send(text: String) { sent.trySend(text) }
        override fun close() { frames.cancel() }
    }

    @Test fun joinsAnonymouslyAnswersPingsAndReconnectsWithoutRepeatingLines() = runBlocking {
        withTimeout(10_000) {
            val sockets = Channel<FakeSocket>(Channel.UNLIMITED)
            val states = Channel<TwitchChatState>(Channel.UNLIMITED)
            var joined = false
            val job = launch {
                anonymousChat("Sample", { FakeSocket().also(sockets::trySend) }, { joined = true; listOf(message("old", "earlier")) }, retryMillis = 5)
                    .collect { states.send(it) }
            }
            suspend fun until(check: (TwitchChatState) -> Boolean): TwitchChatState { while (true) states.receive().let { if (check(it)) return it } }
            val first = sockets.receive()
            assertTrue(first.sent.receive().startsWith("CAP REQ"))
            assertTrue(first.sent.receive().matches(Regex("NICK justinfan[0-9]{4}")))
            assertEquals("JOIN #sample", first.sent.receive())
            assertFalse(joined, "Nothing can be missed between the earlier messages and joining")
            first.frames.send(":tmi.twitch.tv 366 x #sample :End\r\nPING :tmi.twitch.tv\r\n${message("a", "hello")}\r\n")
            assertEquals("PONG :tmi.twitch.tv", first.sent.receive())
            assertEquals(listOf("earlier", "hello"), until { it.online && it.lines.size == 2 }.lines.map { it.text })
            first.frames.close()
            val second = sockets.receive()
            second.frames.send("@x=1 :tmi.twitch.tv ROOMSTATE #sample\r\n${message("a", "hello")}\r\n${message("b", "again")}")
            assertEquals(listOf("earlier", "hello", "again"), until { it.online && it.lines.size == 3 }.lines.map { it.text })
            job.cancelAndJoin()
        }
    }

    @Test fun silentConnectionIsReplacedAndGivesUpEventually() = runBlocking {
        withTimeout(10_000) {
            var opened = 0
            val states = anonymousChat("sample", { opened++; FakeSocket() }, silenceMillis = 5, pongMillis = 5, retryMillis = 0).toList()
            assertTrue(states.last().stopped)
            assertEquals(9, opened)
            assertTrue(anonymousChat("not a channel", { error("never opened") }).first().stopped)
        }
    }

    private fun line(second: Int) = TwitchChatLine("m$second", "", "viewer", "at $second", null, null, null, replayPositionMs = second * 1000L)

    /** One comment a second, ten to a page. */
    private class Recording(private val length: Int, private val line: (Int) -> TwitchChatLine) {
        val offsets = mutableListOf<Long>()
        var pages = 0
        fun page(offset: Long?, cursor: String?): VodCommentPage {
            pages++
            offset?.let(offsets::add)
            val start = offset?.toInt() ?: cursor!!.toInt()
            val end = minOf(start + 10, length)
            return VodCommentPage((start until end).map(line), if (end < length) end.toString() else null)
        }
    }

    @Test fun recordedChatFollowsSeeksInBothDirectionsWithoutRepeatingLines() = runBlocking {
        withTimeout(15_000) {
            val recording = Recording(4_000, ::line)
            var position = 20_500L
            val chat = VodChat { offset, cursor -> recording.page(offset, cursor) }
            val job = launch { chat.follow { position } }
            suspend fun shows(second: Int): TwitchChatState = chat.state.first { it.lines.lastOrNull()?.text == "at $second" }
            assertEquals(12, shows(20).lines.first().text.removePrefix("at ").toInt(), "Starts with a little context")
            position = 25_000
            shows(25)
            val loaded = recording.pages
            position = 18_000
            shows(18)
            assertEquals(loaded, recording.pages, "Going back within loaded chat needs no request")
            position = 3_000_000
            shows(3_000).lines.let { lines -> assertEquals(lines.size, lines.map { it.id }.distinct().size) }
            position = 5_000
            shows(5)
            assertEquals(listOf(12L, 2_992L, 0L), recording.offsets)
            position = 3_999_900
            shows(3_999)
            job.cancelAndJoin()
        }
    }

    @Test fun recordedChatRecoversFromAFailedRequest() = runBlocking {
        withTimeout(10_000) {
            var calls = 0
            val chat = VodChat { offset, _ -> if (calls++ == 0) error("offline") else VodCommentPage(listOf(line(offset!!.toInt())), null) }
            val job = launch { chat.follow { 0L } }
            chat.state.first { "Retrying" in it.status }
            assertEquals("at 0", chat.state.first { it.lines.isNotEmpty() }.lines.single().text)
            job.cancelAndJoin()
        }
    }

    @Test fun emoteSourcesAreReadAndOtherHostsRejected() = runBlocking {
        val replies = mapOf(
            "https://api.frankerfacez.com/v1/set/global" to """{"default_sets":[3],"sets":{"3":{"emoticons":[{"name":"ZreknarF","urls":{"1":"https://cdn.frankerfacez.com/emote/1/1"}}]},"9":{"emoticons":[{"name":"Hidden","urls":{"1":"https://cdn.frankerfacez.com/emote/9/1"}}]}}}""",
            "https://api.betterttv.net/3/cached/emotes/global" to """[{"id":"abc","code":"Shared"},{"id":"../x?y","code":"Bad"}]""",
            "https://7tv.io/v3/users/twitch/5" to """{"emote_set_id":"SET1"}""",
            "https://7tv.io/v3/emote-sets/SET1" to """{"emotes":[{"name":"Shared","data":{"host":{"url":"//cdn.7tv.app/emote/x","files":[{"name":"1x.avif"},{"name":"2x.webp"}]}}},
                {"name":"Elsewhere","data":{"host":{"url":"//evil.example/emote/x","files":[]}}}]}""",
        )
        val assets = loadChatAssets("5", EmoteService.entries.toSet(), { url -> replies[url]?.let(Json::parseToJsonElement) ?: error("offline") }, { mapOf("vip/1" to "https://static-cdn.jtvnw.net/badges/v1/x/2") })
        assertEquals(mapOf("ZreknarF" to "https://cdn.frankerfacez.com/emote/1/1", "Shared" to "https://cdn.7tv.app/emote/x/2x.webp"), assets.emotes.mapValues { it.value.url })
        assertEquals(1, assets.badges.size)
        assertTrue(loadChatAssets("5", emptySet(), { error("not requested") }, { emptyMap() }).emotes.isEmpty())
        assertEquals(setOf("Shared"), loadChatAssets("5", setOf(EmoteService.BetterTtv), { url -> assertTrue("betterttv" in url); replies[url]?.let(Json::parseToJsonElement) }, { emptyMap() }).emotes.keys)
        val text = "Shared Kappa Shared, Shared"
        val spans = withThirdPartyEmotes(text, listOf(ChatEmoteSpan(7, 12, "25")), assets.emotes)
        assertEquals(listOf(0 to 6, 7 to 12, 21 to 27), spans.map { it.start to it.end })
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun chatFollowsNewMessagesUntilTheReaderScrollsUp() {
        fun lines(count: Int) = List(count) { TwitchChatLine("m$it", "1", "viewer$it", "Message number $it", null, null, null) }
        fun ImageComposeScene.pixels(at: Long) = render(at).use { image -> assertNotNull(image.encodeToData()).use { it.bytes.toList() } }
        val shown = mutableStateOf(lines(30))
        val live = ImageComposeScene(320, 280)
        val fresh = ImageComposeScene(320, 280)
        try {
            live.setContent { TwitchChatContent(TwitchChatState("Live", shown.value, true), "sample", {}, {}, compact = true) }
            live.pixels(0)
            for (count in 31..45) { shown.value = lines(count); live.pixels((count - 30) * 16_000_000L) }
            fresh.setContent { TwitchChatContent(TwitchChatState("Live", lines(45), true), "sample", {}, {}, compact = true) }
            assertEquals(fresh.pixels(0), live.pixels(400_000_000L), "The newest message stays in view")

            live.sendPointerEvent(PointerEventType.Scroll, Offset(150f, 150f), scrollDelta = Offset(0f, -5f), timeMillis = 500)
            for (step in 0..40) live.pixels(500_000_000L + step * 16_000_000L)
            val reading = live.pixels(1_300_000_000L)
            assertNotEquals(fresh.pixels(0), reading, "Scrolled up")
            shown.value = lines(46)
            live.pixels(1_400_000_000L)
            assertEquals(reading, live.pixels(1_500_000_000L), "A new message leaves the reader in place")
        } finally { live.close(); fresh.close() }
    }

    @Test fun emotesAndNamesAreSuggestedForTheWordBeingTyped() {
        val emotes = listOf("catJAM", "peepoCat", "Catge", "OMEGALUL")
        val said = listOf("Anna", "anton", "Ben", "Anna").mapIndexed { i, name -> TwitchChatLine("$i", "$i", name, "hi", null, null, null) }
        assertEquals(listOf("Catge", "catJAM", "peepoCat"), chatCompletions("nice :cat", emotes, said))
        assertEquals(emptyList(), chatCompletions("nice :c", emotes, said), "One letter matches too much")
        assertEquals(listOf("@Anna", "@anton"), chatCompletions("hello @an", emotes, said), "The latest to write comes first")
        assertEquals(emptyList(), chatCompletions("@Anna", emotes, said).filter { it == "@Anna" }, "Already complete")
        assertEquals(emptyList(), chatCompletions("cat", emotes, said))
        assertEquals(emptyList(), chatCompletions("@anna ", emotes, said))
    }

    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    @Test fun tabTakesTheFirstSuggestion() {
        fun ImageComposeScene.press(key: Key) = sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown))
        // Text fields take characters from the AWT event inside.
        fun ImageComposeScene.write(text: String) = text.forEach { sendKeyEvent(KeyEvent(Key.Unknown, KeyEventType.Unknown, it.code, nativeEvent =
            java.awt.event.KeyEvent(javax.swing.JPanel(), java.awt.event.KeyEvent.KEY_TYPED, 0, 0, java.awt.event.KeyEvent.VK_UNDEFINED, it))) }
        fun ImageComposeScene.click(x: Float, y: Float) = listOf(PointerEventType.Press, PointerEventType.Release).forEach {
            sendPointerEvent(it, Offset(x, y), button = androidx.compose.ui.input.pointer.PointerButton.Primary) }
        val sent = mutableListOf<String>()
        val scene = ImageComposeScene(400, 240)
        try {
            scene.setContent { TwitchChatComposer("viewer", true, listOf(EmoteGroup("Others", mapOf("catJAM" to ChatEmote("offline"))))) { sent += it; ChatSendResult.Sent } }
            scene.render(0).close()
            scene.click(80f, 29f)
            scene.render(16_000_000).close()
            scene.write("so :ca")
            scene.render(32_000_000).close()
            assertTrue(scene.press(Key.Tab))
            scene.render(48_000_000).close()
            scene.write("wow")
            scene.render(64_000_000).close()
            scene.click(382f, 29f)
            scene.render(80_000_000).close()
            assertEquals(listOf("so catJAM wow"), sent)
        } finally { scene.close() }
    }

    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    @Test fun anUnconfirmedMessageCanBeSentAgain() {
        val sent = mutableListOf<String>()
        val scene = ImageComposeScene(400, 240)
        fun click(x: Float) {
            for (type in listOf(PointerEventType.Press, PointerEventType.Release))
                scene.sendPointerEvent(type, Offset(x, 29f), button = androidx.compose.ui.input.pointer.PointerButton.Primary)
        }
        try {
            scene.setContent { TwitchChatComposer("viewer", true) {
                sent += it
                if (sent.size == 1) ChatSendResult.AwaitingConfirmation("Delivery not confirmed.") else ChatSendResult.Sent
            } }
            scene.render(0).close()
            click(80f)
            scene.render(16_000_000).close()
            scene.sendKeyEvent(KeyEvent(Key.Unknown, KeyEventType.Unknown, 'x'.code, nativeEvent =
                java.awt.event.KeyEvent(javax.swing.JPanel(), java.awt.event.KeyEvent.KEY_TYPED, 0, 0, java.awt.event.KeyEvent.VK_UNDEFINED, 'x')))
            scene.render(32_000_000).close()
            fun enter(step: Int) { scene.sendKeyEvent(KeyEvent(Key.Enter, KeyEventType.KeyDown)); scene.render(step * 16_000_000L).close() }
            for (step in 3..5) enter(step)
            assertEquals(listOf("x"), sent, "Enter sends, but holding it doesn't repeat an unconfirmed message")
            for (step in 6..8) { click(382f); scene.render(step * 16_000_000L).close() }
            assertEquals(listOf("x", "x"), sent, "Sent again once, and the field is empty after that")
        } finally { scene.close() }
    }

    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    @Test fun writingAMessageDoesNotTriggerPlaybackShortcuts() {
        fun ImageComposeScene.press(key: Key, ctrl: Boolean = false) = sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown, isCtrlPressed = ctrl))
        val scene = ImageComposeScene(320, 200)
        try {
            scene.setContent { TwitchChatComposer("viewer", true) { ChatSendResult.Sent } }
            scene.render(0).close()
            assertFalse(scene.press(Key.F), "Nothing is being written yet")
            for (type in listOf(PointerEventType.Press, PointerEventType.Release))
                scene.sendPointerEvent(type, Offset(80f, 29f), button = androidx.compose.ui.input.pointer.PointerButton.Primary)
            scene.render(16_000_000).close()
            for (key in listOf(Key.F, Key.M, Key.K, Key.J, Key.L, Key.Spacebar)) assertTrue(scene.press(key), "$key stays in the text field")
            assertFalse(scene.press(Key.Escape))
            assertFalse(scene.press(Key.F11))
            assertFalse(scene.press(Key.O, ctrl = true))
        } finally { scene.close() }
    }

    @Test fun animationPicksTheFrameForTheTime() {
        // Two frames of one pixel: 50 ms red, then 100 ms blue.
        val gif = java.util.Base64.getDecoder().decode(
            "R0lGODlhAQABAPAAAP8AAAAA/yH5BAAFAAAALAAAAAABAAEAAAICRAEAIfkEAAoAAAAsAAAAAAEAAQAAAgJMAQA7")
        val image = assertNotNull(ChatImages.decode(gif))
        assertEquals(2, image.frames.size)
        assertSame(image.frames[0], image.frameAt(0))
        assertSame(image.frames[0], image.frameAt(49))
        assertSame(image.frames[1], image.frameAt(50))
        assertSame(image.frames[1], image.frameAt(149))
        assertSame(image.frames[0], image.frameAt(150))
    }

    @Test fun framesThatOnlyHoldWhatChangedAreWhole() {
        // Four frames of 4x4 pixels. The later ones change 2x2 of them, one has holes and one is taken away again.
        val gif = java.util.Base64.getDecoder().decode(
            "R0lGODlhBAAEAPEAAAAAAP8AAAD/AAAA/yH5BAUFAAAALAAAAAAEAAQAAAIKTJgwYcKECQECBQAh+QQFBQAAACwBAAEAAgACAAACAxQIFQAh+QQJBQAAACwCAAAAAgACAAACA9y4FQAh+QQFBQAAACwAAAIAAgACAAACA5QoFQA7")
        val frames = assertNotNull(ChatImages.decode(gif)).frames
        org.jetbrains.skia.Codec.makeFromData(org.jetbrains.skia.Data.makeFromBytes(gif)).use { codec ->
            assertEquals(4, frames.size)
            assertTrue(codec.framesInfo.any { it.requiredFrame >= 0 }, "They build on each other")
            for ((index, frame) in frames.withIndex()) {
                val alone = org.jetbrains.skia.Bitmap().apply { allocPixels(codec.imageInfo) }
                codec.readPixels(alone, index)
                fun pixels(image: androidx.compose.ui.graphics.ImageBitmap) = IntArray(16).also { image.readPixels(it) }.toList()
                assertEquals(pixels(alone.asComposeImageBitmap()), pixels(frame), "Frame $index")
            }
            assertEquals(4, frames.map { frame -> IntArray(16).also { frame.readPixels(it) }.toList() }.distinct().size)
        }
    }
}

class ChatArrivalsTest {
    private fun line(id: Int) = TwitchChatLine("$id", "1", "author", "text", null, null, null)

    @Test
    fun messagesGoTenSecondsAfterTheyCame() {
        var now = 1_000L
        val arrivals = ChatArrivals { now }
        val first = (1..3).map(::line)
        arrivals.see(first)
        now += 20_000
        assertTrue(first.all { arrivals.gone(it.id) })
        assertNull(arrivals.next(first))
        val more = first + line(4)
        arrivals.see(more)
        now += 4_000
        val latest = more + line(5)
        arrivals.see(latest)
        assertFalse(arrivals.gone("4"))
        assertEquals(6_000, arrivals.next(latest))
        now += 6_000
        assertTrue(arrivals.gone("4"))
        assertFalse(arrivals.gone("5"))
        assertEquals(4_000, arrivals.next(latest))
    }

    @Test
    fun aRowKeepsItsShadeWhenOthersComeAndGo() {
        val arrivals = ChatArrivals { 0 }
        val lines = (1..600).map(::line)
        arrivals.see(lines.take(4))
        assertEquals(listOf(false, true, false, true), lines.take(4).map { arrivals.odd(it.id) })
        for (end in 5..600) arrivals.see(lines.subList((end - 100).coerceAtLeast(0), end))
        assertTrue(arrivals.odd("600"))
        assertFalse(arrivals.odd("599"))
        assertFalse(arrivals.odd("1"), "Forgotten by now")
    }
}
