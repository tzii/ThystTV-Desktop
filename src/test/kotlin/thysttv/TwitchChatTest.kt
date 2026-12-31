package thysttv

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.*

class TwitchChatTest {
    private val session = TwitchSession("public-id", "test-token", "903", "reader",
        setOf("user:read:chat"), Long.MAX_VALUE)

    private class Socket : ChatSocket {
        override val frames = Channel<String>(Channel.UNLIMITED)
        val closed = AtomicBoolean()
        fun emit(frame: String) { check(frames.trySend(frame).isSuccess) }
        override fun close() { closed.set(true); frames.close() }
    }

    private class Wire(val status: Int = 202) : TwitchChatTransport {
        val sockets = CopyOnWriteArrayList<Socket>()
        val endpoints = CopyOnWriteArrayList<URI>()
        val subscriptions = CopyOnWriteArrayList<JsonObject>()
        val usedRefresh = AtomicBoolean(false)
        override fun connect(uri: URI): ChatSocket {
            endpoints.add(uri)
            return Socket().also(sockets::add)
        }
        override suspend fun subscribe(session: TwitchSession, body: String): Int {
            check(session.userId == "903")
            if (session.accessToken == "rotated") usedRefresh.set(true)
            subscriptions.add(Json.parseToJsonElement(body).jsonObject)
            return status
        }
        suspend fun awaitSocket(index: Int = 0): Socket {
            withTimeout(3_000) { while (sockets.size <= index) delay(5) }
            return sockets[index]
        }
    }

    private fun welcome(id: String) = """{"metadata":{"message_type":"session_welcome"},
        "payload":{"session":{"id":"$id","status":"connected","keepalive_timeout_seconds":10}}}"""

    private fun event(
        id: String, frameId: String = "ws-$id", type: String = "channel.chat.message",
        userId: String = "903", room: String = "52", authorId: String = "46",
    ) = """{"metadata":{"message_type":"notification","message_id":"$frameId",
        "message_timestamp":"2026-12-17T10:15:33.123456789Z"},"payload":{"subscription":{
        "type":"$type","condition":{"user_id":"$userId","broadcaster_user_id":"$room"}},
        "event":{"broadcaster_user_id":"$room","chatter_user_id":"$authorId","message_id":"$id",
        "target_user_id":"$authorId","chatter_user_name":"Alba","color":"#11AAFF",
        "badges":[{"set_id":"moderator"}],"message":{"text":"Hello 👋"}}}}"""

    private fun TwitchChatBuffer.accept(input: String): Boolean {
        val frame = Json.parseToJsonElement(input).jsonObject
        return apply(frame.getValue("metadata").jsonObject, frame.getValue("payload").jsonObject)
    }

    @Test fun sharedStreaksAndCheersComeFromLiveServerFieldsForTheCurrentAccountAndRoomOnly() {
        val rows = TwitchChatBuffer("52", "903")
        val streak = event("streak", type = "channel.chat.notification", authorId = "903")
            .replace("\"badges\"", """"notice_type":"watch_streak","watch_streak":{"streak_count":7,"channel_points_awarded":450},"badges"""")
            .replace("Hello 👋", "")
        assertTrue(rows.accept(streak))
        assertFalse(rows.accept(streak.replace("ws-streak", "ws-retry")))
        val notice = rows.snapshot().single()
        assertFalse(notice.passing)
        assertEquals("Alba shared a watch streak of 7 streams", notice.text)
        fun cheer(id: String, extra: String = "") = event(id, authorId = "903").replace("\"badges\"",
            """${extra}"message_type":"user_intro","cheer":{"bits":125},"badges"""")
        assertTrue(rows.accept(cheer("cheer")))
        assertEquals("Cheered 125 Bits", rows.snapshot().last().label)
        assertTrue(rows.accept(cheer("shared", """"source_broadcaster_user_id":"72",""").replace("125", "500")))
        assertTrue(rows.accept(event("fake", authorId = "903").replace("Hello 👋", "Cheer9000")))
        val lines = rows.snapshot()
        assertEquals(TwitchChatActivity("903", "52", 7, 125), TwitchChatActivity.recent(lines, "903", "52"))
        assertNull(TwitchChatActivity.recent(lines, "46", "52"))
        assertNull(TwitchChatActivity.recent(lines, null, "52"))
        assertNull(TwitchChatActivity.recent(lines, "903", "99"))
        assertNull(TwitchChatActivity.recent(lines.map { it.copy(removed = true) }, "903", "52"))
        assertTrue(rows.accept(event("streak", frameId = "remove", type = "channel.chat.message_delete")))
        assertEquals(TwitchChatActivity("903", "52", bits = 125), TwitchChatActivity.recent(rows.snapshot(), "903", "52"))
        assertFalse(rows.accept(streak.replace("ws-streak", "ws-after-removal")))
    }

    @Test fun aSingleBitAndFirstStreamKeepTheirOwnUnits() {
        assertEquals("Cheered 1 Bit", chatLabel(true, false, false, 1))
        assertEquals("Ada shared a watch streak of 1 stream", milestoneText(null, "Ada", 1))
        assertEquals("Your last shared streak here · 1 stream  ·  Your last Cheer here · 1 Bit",
            TwitchChatActivity("903", "52", streak = 1, bits = 1).description())
    }

    @Test fun ircReceiptsExcludeThirdPartyHistoryAndKeepTypedMilestoneText() {
        val raw = listOf(
            "@id=s;room-id=52;user-id=903;display-name=Ada;msg-id=viewermilestone;msg-param-category=watch-streak;msg-param-value=5 :tmi.twitch.tv USERNOTICE #room :Hi",
            "@id=c;room-id=52;user-id=903;display-name=Ada;bits=120;first-msg=1 :ada!a@b PRIVMSG #room :Hello",
            "@id=z;room-id=52;user-id=903;display-name=Ada;bits=-10 :ada!a@b PRIVMSG #room :Cheer900",
        )
        val room = IrcRoom("room")
        raw.forEach { assertTrue(room.apply(assertNotNull(parseIrc(it)))) }
        val rows = room.snapshot()
        assertEquals(listOf("Ada shared a watch streak of 5 streams", "Hi", "Hello", "Cheer900"), rows.map { it.text })
        assertEquals(TwitchChatActivity("903", "52", 5, 120), TwitchChatActivity.recent(rows, "903", "52"))
        assertNull(TwitchChatActivity.recent(chatLines("room", raw), "903", "52"))
        assertTrue(room.apply(assertNotNull(parseIrc("@target-msg-id=s :tmi.twitch.tv CLEARMSG #room :Hi"))))
        assertTrue(room.apply(assertNotNull(parseIrc(raw.first().replace("id=s;", "")))))
        assertEquals(TwitchChatActivity("903", "52", bits = 120), TwitchChatActivity.recent(room.snapshot(), "903", "52"))
        val kept = IrcRoom("room", keepRemoved = true)
        raw.forEach { kept.apply(assertNotNull(parseIrc(it))) }
        assertTrue(kept.apply(assertNotNull(parseIrc("@target-user-id=903 :tmi.twitch.tv CLEARCHAT #room :ada"))))
        assertNull(TwitchChatActivity.recent(kept.snapshot(), "903", "52"))
        assertTrue(kept.snapshot().first().removed)
    }

    @Test fun checksScopeAndChannelBeforeOpeningSockets() = runBlocking {
        val wire = Wire()
        val noScope = TwitchSession("client", "test-token", "903", "reader", emptySet(), Long.MAX_VALUE)
        assertTrue(twitchChat(noScope, "52", wire).single().stopped)
        assertTrue(twitchChat(session, "not-a-number", wire).single().stopped)
        assertTrue(wire.sockets.isEmpty())
    }

    @Test fun boundsMessagesDeduplicatesAndRejectsOtherRooms() {
        val rows = TwitchChatBuffer("52", "903")
        assertFalse(rows.accept(event("a", userId = "10")))
        assertFalse(rows.accept(event("b", room = "99")))
        assertTrue(rows.accept(event("c")))
        assertFalse(rows.accept(event("c")))
        assertFalse(rows.accept(event("c", frameId = "new-delivery")))
        val line = rows.snapshot().single()
        assertEquals("Hello 👋", line.text)
        assertEquals(Instant.parse("2026-12-17T10:15:33.123456789Z"), line.timestamp)
        assertEquals(0x11aaff, line.color)
        assertEquals("MOD", line.badge)
        assertEquals("Alba", line.author)
        repeat(340) { rows.accept(event(it.toString())) }
        assertEquals(300, rows.snapshot().size)
        assertEquals("40", rows.snapshot().first().id)
        assertEquals("339", rows.snapshot().last().id)
    }

    @Test fun visibleKeysStayUniqueWhenModerationFloodEvictsReplayIds() {
        val rows = TwitchChatBuffer("52", "903")
        assertTrue(rows.accept(event("keep")))
        repeat(2100) { rows.accept(event("deleted-$it", type = "channel.chat.message_delete")) }
        assertFalse(rows.accept(event("keep", "duplicate-frame")))
        assertEquals("keep", rows.snapshot().single().id)
    }

    @Test fun honorsRoomUserAndMessageModerationAndIgnoresDelayedDuplicate() {
        val rows = TwitchChatBuffer("52", "903")
        rows.accept(event("one"))
        rows.accept(event("two"))
        rows.accept(event("three", authorId = "32"))
        rows.accept(event("one", "delete", type = "channel.chat.message_delete"))
        assertFalse(rows.accept(event("one", "new-frame")))
        assertEquals(listOf("two", "three"), rows.snapshot().map { it.id })
        rows.accept(event("clear-user", type = "channel.chat.clear_user_messages"))
        assertEquals("three", rows.snapshot().single().id)
        rows.accept(event("clear", type = "channel.chat.clear"))
        assertTrue(rows.snapshot().isEmpty())
    }

    @Test fun showsSubscriptionsAndRaidsWithTheMessageTypedAlong() {
        val rows = TwitchChatBuffer("52", "903")
        fun notice(id: String, system: String) = event(id, type = "channel.chat.notification").replace("\"message_id\":\"$id\",\n", "\"message_id\":\"$id\",\"system_message\":\"$system\",\n")
        assertTrue(rows.accept(notice("sub", "Alba subscribed for 5 months.")))
        assertFalse(rows.accept(notice("sub", "Alba subscribed for 5 months.").replace("ws-sub", "ws-again")))
        assertTrue(rows.accept(notice("raid", "12 raiders from Alba").replace("Hello 👋", "")))
        assertEquals(listOf("Alba subscribed for 5 months." to true, "Hello 👋" to false, "12 raiders from Alba" to true), rows.snapshot().map { it.text to it.notice })
    }

    @Test fun startsWithEarlierMessagesAndShowsEachOnce() = runBlocking {
        val wire = Wire()
        val state = MutableStateFlow(TwitchChatState())
        val earlier = listOf("@id=one;user-id=46;display-name=Alba :alba!a@b PRIVMSG #room :First", "@id=two;user-id=46;display-name=Alba :alba!a@b PRIVMSG #room :Second",
            "@id=x;user-id=46;display-name=Alba :alba!a@b PRIVMSG #other :Elsewhere")
        val asked = kotlinx.coroutines.CompletableDeferred<Unit>()
        val answer = kotlinx.coroutines.CompletableDeferred<Unit>()
        val job = launch { twitchChat(session, "52", wire, history = { asked.complete(Unit); answer.await(); chatLines("Room", earlier) }).collect { state.value = it } }
        try {
            val socket = wire.awaitSocket()
            assertFalse(asked.isCompleted, "Nothing can be missed between the earlier messages and joining")
            socket.emit(welcome("first"))
            withTimeout(3_000) { asked.await() }
            socket.emit(event("two"))
            socket.emit(event("three"))
            answer.complete(Unit)
            assertEquals(listOf("one", "two", "three"), withTimeout(3_000) { state.first { it.lines.size > 2 } }.lines.map { it.id })
        } finally { job.cancelAndJoin() }
        val failing = Wire()
        val next = launch { twitchChat(session, "52", failing, history = { error("offline") }).collect { state.value = it } }
        failing.awaitSocket()
        next.cancelAndJoin()
    }

    @Test fun nativeEmoteRangesRespectUnicodeAndDiscardBadFragments() {
        val message = Json.parseToJsonElement("""{"fragments":[
            {"type":"text","text":"👋 "},
            {"type":"emote","text":"Kappa","emote":{"id":"25"}},
            {"type":"text","text":" wow"}
        ]}""").jsonObject
        assertEquals(listOf(ChatEmoteSpan(3, 8, "25")), chatEmoteSpans(message, "👋 Kappa wow"))
        assertTrue(chatEmoteSpans(message, "👋 Kappa altered").isEmpty())
        assertEquals("https://static-cdn.jtvnw.net/emoticons/v2/25/static/dark/2.0", chatEmoteUrl("25"))
        assertNotNull(chatEmoteUrl("emotesv2_987ABC"))
        listOf("", "../bad", "a?b", "8/1", "a%2fb", "https://not-twitch.invalid", "0".repeat(97)).forEach {
            assertNull(chatEmoteUrl(it))
        }
    }

    @Test fun rejectsUnauthorizedReconnectEndpoints() {
        listOf("ws://eventsub.wss.twitch.tv", "wss://evil.invalid/",
            "wss://eventsub.wss.twitch.tv@evil.invalid/", "wss://eventsub.wss.twitch.tv:8080/",
            "wss://user@eventsub.wss.twitch.tv", "wss://eventsub.wss.twitch.tv.evil.invalid/",
            "wss://eventsub.wss.twitch.tv/ws#fragment", "not a uri", null).forEach {
            assertNull(chatReconnectUri(it))
        }
        val url = "wss://eventsub.wss.twitch.tv/ws?reconnect=opaque%2Fvalue"
        assertEquals(url, chatReconnectUri(url).toString())
    }

    @Test fun welcomeUsesCorrectConditionAndTransferDoesNotResubscribe() = runBlocking {
        val wire = Wire()
        val state = MutableStateFlow(TwitchChatState())
        val job = launch { twitchChat(session, "52", wire).collect { state.value = it } }
        try {
            val old = wire.awaitSocket()
            old.emit(welcome("first"))
            withTimeout(3_000) { state.first { it.online } }
            assertEquals(5, wire.subscriptions.size)
            val sub = wire.subscriptions.first()
            assertEquals("channel.chat.message", sub["type"]?.jsonPrimitive?.content)
            assertEquals("1", sub["version"]?.jsonPrimitive?.content)
            assertEquals("52", sub["condition"]?.jsonObject?.get("broadcaster_user_id")?.jsonPrimitive?.content)
            assertEquals("903", sub["condition"]?.jsonObject?.get("user_id")?.jsonPrimitive?.content)
            assertEquals("websocket", sub["transport"]?.jsonObject?.get("method")?.jsonPrimitive?.content)
            assertEquals("first", sub["transport"]?.jsonObject?.get("session_id")?.jsonPrimitive?.content)
            assertFalse(wire.subscriptions.toString().contains(session.accessToken))
            val target = "wss://eventsub.wss.twitch.tv/ws?reconnect=opaque"
            old.emit("""{"metadata":{"message_type":"session_reconnect"},"payload":{"session":{"reconnect_url":"$target"}}}""")
            val replacement = wire.awaitSocket(1)
            assertEquals(target, wire.endpoints[1].toString())
            assertFalse(old.closed.get())
            old.emit(event("handover"))
            withTimeout(3_000) { state.first { it.lines.size == 1 } }
            replacement.emit(welcome("second"))
            replacement.emit(event("handover"))
            replacement.emit(event("after"))
            val result = withTimeout(3_000) { state.first { it.lines.size == 2 } }
            assertEquals(listOf("handover", "after"), result.lines.map { it.id })
            assertTrue(old.closed.get())
            assertEquals(5, wire.subscriptions.size)
            assertTrue(result.online)
        } finally {
            job.cancelAndJoin()
        }
        assertTrue(wire.sockets.all { it.closed.get() })
        assertEquals(2, wire.sockets.size)
    }

    @Test fun droppedSocketResubscribesAndRevocationClearsHistory() = runBlocking {
        val wire = Wire()
        val state = MutableStateFlow(TwitchChatState())
        val job = launch { twitchChat(session, "52", wire, retryDelayMillis = 1).collect { state.value = it } }
        try {
            val first = wire.awaitSocket()
            first.emit(welcome("lost"))
            first.emit(event("before"))
            withTimeout(3_000) { state.first { it.online && it.lines.isNotEmpty() } }
            val refreshed = TwitchSession("public-id", "rotated", "903", "reader",
                setOf("user:read:chat"), Long.MAX_VALUE)
            refreshed.grant = session.grant
            session.grant.latest = refreshed
            first.frames.close()
            val next = wire.awaitSocket(1)
            next.emit(welcome("fresh"))
            next.emit(event("after"))
            withTimeout(3_000) { state.first { it.online && it.lines.size == 2 } }
            assertEquals(10, wire.subscriptions.size)
            assertTrue(wire.usedRefresh.get(), "After refresh reconnect must subscribe using current token")
            next.emit("""{"metadata":{"message_type":"revocation"},"payload":{"subscription":{"status":"chat_user_banned"}}}""")
            withTimeout(3_000) { job.join() }
            assertTrue(state.value.stopped)
            assertTrue(state.value.lines.isEmpty())
            assertTrue(wire.sockets.all { it.closed.get() })
        } finally { job.cancelAndJoin() }
    }

    @Test fun timeoutClosesAndStopsAfterBoundedRetries() = runBlocking {
        val wire = Wire()
        val status = withTimeout(3_000) {
            twitchChat(session, "52", wire, firstFrameTimeoutMillis = 20, retryDelayMillis = 1).last()
        }
        assertTrue(status.stopped)
        assertEquals(5, wire.sockets.size)
        assertTrue(wire.sockets.all { it.closed.get() })
    }

    @Test fun accessDeniedStopsWithoutLeakingOrRetry() = runBlocking {
        for (error in listOf(401, 403, 429)) {
            val wire = Wire(error)
            val result = async { twitchChat(session, "52", wire).last() }
            wire.awaitSocket().emit(welcome("one"))
            val state = withTimeout(3_000) { result.await() }
            assertTrue(state.stopped)
            assertFalse(state.status.contains(session.accessToken))
            assertTrue(wire.sockets.single().closed.get())
            assertEquals(1, wire.subscriptions.size)
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun nativePanelRendersAtCompactAndStandardSizesWithFixtureOnly() {
        val rows = TwitchChatBuffer("52", "903")
        repeat(12) { rows.accept(event("m$it")) }
        for (compact in listOf(false, true)) {
            val scene = ImageComposeScene(if (compact) 260 else 350, if (compact) 280 else 520)
            try {
                scene.setContent {
                    TwitchChatContent(TwitchChatState("Fixture chat", rows.snapshot(), online = true),
                        "Offline fixture", {}, {}, settings = DesktopSettings(timestamps = true), compact = compact)
                }
                scene.render().use { rendered ->
                    requireNotNull(rendered.encodeToData()).use { encoded ->
                        val bytes = encoded.bytes
                        assertTrue(bytes.size > 2000, "Expected rows and labels in a real Compose render")
                        System.getenv("THYSTTV_SCREENSHOT_DIR")?.let { directory ->
                            if (!compact) Files.write(Files.createDirectories(Path.of(directory))
                                .resolve("ThystTV-Desktop-chat-fixture.png"), bytes)
                        }
                    }
                }
            } finally { scene.close() }
        }
    }

    @Test
    fun aDelayedChatShowsMessagesLaterButItsStateAtOnce() {
        val time = TestTime()
        val source = Channel<TwitchChatState>(Channel.UNLIMITED)
        var wait = 10_000L
        var shown = TwitchChatState("none")
        val scope = CoroutineScope(time)
        scope.launch { source.consumeAsFlow().later({ time.now }) { wait }.collect { shown = it } }
        fun line(id: String) = TwitchChatLine(id, "1", "a", id, null, null, null)
        fun ids() = shown.lines.map { it.id }
        fun send(state: TwitchChatState) { source.trySend(state); time.pass(1) }
        try {
            send(TwitchChatState("Connecting"))
            assertEquals("Connecting", shown.status)
            // What was written before joining is there at once, and stays.
            send(TwitchChatState("Live", listOf(line("old")), online = true))
            assertEquals(listOf("old"), ids())
            time.pass(4_000)
            send(TwitchChatState("Live", listOf(line("old"), line("new")), online = true))
            time.pass(9_000)
            assertEquals(listOf("old"), ids())
            // Slow mode counts now, with the messages as they are shown.
            send(TwitchChatState("Live", listOf(line("old"), line("new")), online = true, rules = listOf("Slow")))
            assertEquals(listOf("Slow"), shown.rules)
            assertEquals(listOf("old"), ids())
            time.pass(1_500)
            assertEquals(listOf("old", "new"), ids())
            // A shorter delay releases what waits.
            send(TwitchChatState("Live", listOf(line("last")), online = true, rules = listOf("Slow")))
            time.pass(2_000)
            assertEquals(listOf("old", "new"), ids())
            wait = 0
            time.pass(300)
            assertEquals(listOf("last"), ids())
        } finally { scope.cancel() }
    }
}
