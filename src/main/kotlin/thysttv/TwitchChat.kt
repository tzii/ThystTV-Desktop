package thysttv

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletionStage

private const val MESSAGE = "channel.chat.message"
private const val NOTICE = "channel.chat.notification"
private const val DELETE = "channel.chat.message_delete"
private const val USER_CLEAR = "channel.chat.clear_user_messages"
private const val ROOM_CLEAR = "channel.chat.clear"
private val chatEvents = listOf(MESSAGE, NOTICE, DELETE, USER_CLEAR, ROOM_CLEAR)
private val origin = URI("wss://eventsub.wss.twitch.tv/ws")
private val subscriptions = URI("https://api.twitch.tv/helix/eventsub/subscriptions")
private const val MAX_FRAME = 128 * 1024
private const val MAX_LINES = 300

internal data class TwitchChatLine(
    val id: String, val userId: String, val author: String, val text: String,
    val timestamp: Instant?, val color: Int?, val badge: String?,
    val emotes: List<ChatEmoteSpan> = emptyList(),
    val replayPositionMs: Long? = null,
    /** Twitch badge keys, "set/version". */
    val badges: List<String> = emptyList(),
    /** Subscriptions, raids and other channel events rather than something a viewer typed. */
    val notice: Boolean = false,
    val login: String = "",
    /** The message this one answers. */
    val reply: ChatQuote? = null,
    /** Why Twitch sets this message apart, such as a viewer's first one in this channel. */
    val label: String? = null,
    /** A sub, a gift, a raid or something like it, which a viewer may not want to see. */
    val passing: Boolean = false,
    /** Taken away by a moderator. Only kept when the viewer asked for that. */
    val removed: Boolean = false,
    val activity: TwitchChatActivity? = null,
)

/** [id] is the message that was answered, and [thread] the one that everything in the conversation goes back to. */
internal data class ChatQuote(val login: String, val author: String, val text: String, val id: String = "", val thread: String = "")

/** The conversation that [line] belongs to, as far as it is still known. */
internal fun chatThread(line: TwitchChatLine, lines: List<TwitchChatLine>): List<TwitchChatLine> {
    val start = line.reply?.thread?.ifEmpty { line.reply.id }?.ifEmpty { null } ?: line.id
    return lines.filter { !it.notice && (it.id == start || it.reply != null && (it.reply.thread == start || it.reply.id == start)) }.ifEmpty { listOf(line) }
}

internal fun chatLabel(first: Boolean, highlighted: Boolean, reward: Boolean, bits: Int?): String? = when {
    bits == 1 -> tr("Cheered 1 Bit")
    bits != null && bits > 0 -> tr("Cheered {0} Bits", bits)
    first -> tr("First message here")
    highlighted -> tr("Highlighted message")
    reward -> tr("Channel Points reward")
    else -> null
}

/** [url] is set only for images outside Twitch's own emote service. */
internal data class ChatEmoteSpan(val start: Int, val end: Int, val id: String, val url: String? = null, val overlay: Boolean = false)

internal const val MAX_LINE_EMOTES = 24

private val emoteId = Regex("[A-Za-z0-9_-]{1,96}")

internal fun chatEmoteUrl(id: String): String? =
    if (emoteId.matches(id)) "https://static-cdn.jtvnw.net/emoticons/v2/$id/static/dark/2.0" else null

/** Trust neither image URLs nor offsets supplied by chat. Discard inconsistent
 * fragments and display the original plain message, including emote names. */
internal fun chatEmoteSpans(message: JsonObject, text: String): List<ChatEmoteSpan> {
    val fragments = message["fragments"] as? JsonArray ?: return emptyList()
    if (fragments.size > 256) return emptyList()
    val result = mutableListOf<ChatEmoteSpan>()
    var offset = 0
    for (element in fragments) {
        val fragment = element as? JsonObject ?: return emptyList()
        val part = fragment.str("text") ?: return emptyList()
        if (!text.startsWith(part, offset)) return emptyList()
        if (fragment.str("type") == "emote" && part.isNotBlank() && result.size < MAX_LINE_EMOTES) {
            val id = fragment.obj("emote")?.str("id")
            if (id != null && emoteId.matches(id)) result.add(ChatEmoteSpan(offset, offset + part.length, id))
        }
        offset += part.length
    }
    return if (offset == text.length) result else emptyList()
}

internal data class TwitchChatState(
    val status: String = tr("Connecting…"),
    val lines: List<TwitchChatLine> = emptyList(),
    val online: Boolean = false,
    val stopped: Boolean = false,
    /** What limits who can write here, such as slow mode. */
    val rules: List<String> = emptyList(),
)

/**
 * The same chat, but messages come [millis] later, as they were shown then. What was written before joining, the
 * connection and the rules of the chat don't wait.
 */
internal fun Flow<TwitchChatState>.later(clock: () -> Long = { System.nanoTime() / 1_000_000L }, millis: () -> Long): Flow<TwitchChatState> = channelFlow {
    val waiting = Channel<Pair<Long, List<TwitchChatLine>>>(Channel.UNLIMITED)
    var now = TwitchChatState()
    var lines = emptyList<TwitchChatLine>()
    var joined = false
    launch {
        for ((at, next) in waiting) {
            while (true) {
                // A shorter delay counts at once.
                val left = at + millis() - clock()
                if (left <= 0) break
                delay(left.coerceAtMost(250))
            }
            lines = next
            send(now.copy(lines = next))
        }
    }
    collect { state ->
        val news = state.copy(lines = emptyList()) != now.copy(lines = emptyList())
        now = state
        if (!joined) {
            joined = state.online
            lines = state.lines
            send(state)
        } else {
            if (news) send(state.copy(lines = lines))
            waiting.send(clock() to state.lines)
        }
    }
    waiting.close()
}.conflate()

internal interface ChatSocket : AutoCloseable {
    val frames: ReceiveChannel<String>
}

internal interface IrcSocket : ChatSocket {
    fun send(text: String)
}

internal interface TwitchChatTransport {
    fun connect(uri: URI): ChatSocket
    suspend fun subscribe(session: TwitchSession, body: String): Int
}

// No OAuth material goes into websocket frames or query strings. The HTTP client
// never follows redirects with the Authorization header.
private object EventSubTransport : TwitchChatTransport {
    private val client by lazy {
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8))
            .followRedirects(HttpClient.Redirect.NEVER).build()
    }

    override fun connect(uri: URI): ChatSocket = JdkChatSocket(client, uri)

    override suspend fun subscribe(session: TwitchSession, body: String): Int {
        val request = HttpRequest.newBuilder(subscriptions)
            .timeout(Duration.ofSeconds(8)).header("Client-Id", session.clientId)
            .header("Authorization", "Bearer " + session.accessToken)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build()
        return suspendCancellableCoroutine { continuation ->
            val call = client.sendAsync(request, HttpResponse.BodyHandlers.discarding())
            continuation.invokeOnCancellation { call.cancel(true) }
            call.whenComplete { response, failure ->
                continuation.resumeWith(
                    if (failure != null) Result.failure(IOException(tr("Chat subscription unavailable")))
                    else Result.success(response.statusCode())
                )
            }
        }
    }
}

/** JDK WebSocket answers control pings itself. EventSub never sends frames; IRC sends its join and pongs. */
internal class JdkChatSocket(client: HttpClient, uri: URI) : IrcSocket, WebSocket.Listener {
    override val frames = Channel<String>(capacity = 1024)
    private val fragment = StringBuilder()
    @Volatile private var closed = false
    @Volatile private var socket: WebSocket? = null
    private val opening = client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(8))
        .buildAsync(uri, this).also { future ->
            future.whenComplete { _, failure -> if (failure != null) frames.close() }
        }

    private var sending: CompletionStage<WebSocket> = opening

    /** The JDK allows one outstanding send, so queue each after the previous one. */
    @Synchronized
    override fun send(text: String) {
        sending = sending.thenCompose { it.sendText(text, true) }
            .whenComplete { _, failure -> if (failure != null) frames.close() }
    }

    override fun onOpen(webSocket: WebSocket) {
        socket = webSocket
        if (closed) webSocket.abort() else webSocket.request(1)
    }

    override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
        if (closed || data.length > MAX_FRAME - fragment.length) {
            frames.close()
            webSocket.abort()
            return null
        }
        fragment.append(data)
        if (last) {
            val accepted = frames.trySend(fragment.toString()).isSuccess
            fragment.setLength(0)
            if (!accepted) {
                // Don't silently drop a reconnect, moderation or revocation message.
                frames.close()
                webSocket.abort()
                return null
            }
        }
        webSocket.request(1)
        return null
    }

    override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
        frames.close()
        return null
    }

    override fun onError(webSocket: WebSocket, error: Throwable) {
        frames.close()
    }

    override fun close() {
        closed = true
        frames.cancel()
        opening.cancel(true)
        socket?.abort()
    }
}

private fun JsonObject.obj(key: String) = this[key] as? JsonObject
private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
private val controls = Regex("[\\p{Cc}\\u202A-\\u202E\\u2066-\\u2069]")
private val colorHex = Regex("#[a-fA-F0-9]{6}")

/** One character in, one character out, so emote positions stay valid. */
internal fun chatText(raw: String): String = raw.take(2000).replace(controls, " ")
internal fun chatName(raw: String?): String? = raw?.take(64)?.replace(controls, "")?.trim()?.takeIf { it.isNotEmpty() }
internal fun chatColor(hex: String?): Int? = hex?.takeIf(colorHex::matches)?.drop(1)?.toIntOrNull(16)
internal fun chatRole(sets: Collection<String>): String? = when {
    "broadcaster" in sets -> "HOST"
    "moderator" in sets || "lead_moderator" in sets -> "MOD"
    "vip" in sets -> "VIP"
    "subscriber" in sets || "founder" in sets -> "SUB"
    else -> null
}

internal fun chatReconnectUri(raw: String?): URI? {
    if (raw == null || raw.length !in 1..8192) return null
    val uri = runCatching { URI(raw) }.getOrNull() ?: return null
    return uri.takeIf {
        it.scheme.equals("wss", true) && it.host.equals(origin.host, true) &&
            it.rawUserInfo == null && it.rawFragment == null && it.port in listOf(-1, 443)
    }
}

internal fun chatSubscription(type: String, room: String, user: String, socketId: String): String =
    buildJsonObject {
        put("type", type)
        put("version", "1")
        putJsonObject("condition") {
            put("broadcaster_user_id", room)
            put("user_id", user)
        }
        putJsonObject("transport") {
            put("method", "websocket")
            put("session_id", socketId)
        }
    }.toString()

/** Room-local, bounded, and never written to disk. A deletion keeps the message ID
 * in the replay filter so a delayed duplicate can't reinsert a removed line. */
internal class TwitchChatBuffer(private val room: String, private val user: String, private val keepRemoved: Boolean = false) {
    private val seen = LinkedHashSet<String>()
    private val rows = ArrayDeque<TwitchChatLine>()
    fun snapshot() = rows.toList()

    private fun mark(id: String): Boolean {
        if (!seen.add(id)) return false
        if (seen.size > 4096) seen.remove(seen.first())
        return true
    }

    fun apply(metadata: JsonObject, payload: JsonObject): Boolean {
        val subscription = payload.obj("subscription") ?: return false
        val condition = subscription.obj("condition") ?: return false
        val event = payload.obj("event") ?: return false
        val type = subscription.str("type") ?: return false
        if (type !in chatEvents || condition.str("user_id") != user ||
            condition.str("broadcaster_user_id") != room || event.str("broadcaster_user_id") != room
        ) return false
        val frameId = metadata.str("message_id")?.takeIf { it.length in 1..160 } ?: return false
        if (!mark("ws:$frameId")) return false
        when (type) {
            ROOM_CLEAR -> rows.takeAway(keepRemoved) { true }
            USER_CLEAR -> {
                val target = event.str("target_user_id") ?: return false
                rows.takeAway(keepRemoved) { it.userId == target || it.activity?.userId == target }
            }
            DELETE -> {
                val id = event.str("message_id")?.takeIf { it.length in 1..160 } ?: return false
                mark("line:$id")
                mark("line:system:$id")
                rows.takeAway(keepRemoved) { it.id == id || it.id == "system:$id" }
            }
            MESSAGE, NOTICE -> {
                val id = event.str("message_id")?.takeIf { it.length in 1..160 } ?: return false
                val timestamp = metadata.str("message_timestamp")?.let { runCatching { Instant.parse(it) }.getOrNull() }
                val streak = if (type == NOTICE && event.str("notice_type") == "watch_streak")
                    (event.obj("watch_streak")?.get("streak_count") as? JsonPrimitive)?.content.chatCount() else null
                val announced = type == NOTICE && milestoneText(
                    event.str("system_message")?.let(::chatText)?.trim(), chatName(event.str("chatter_user_name")), streak,
                )?.let { add(TwitchChatLine("system:$id", "", "", it, timestamp, null, null, notice = true,
                    activity = TwitchChatActivity.from(event.str("chatter_user_id"), event.str("source_broadcaster_user_id") ?: room, streak),
                    passing = streak == null && event.str("notice_type") !in setOf("announcement", "shared_chat_announcement"))) } == true
                val typed = typed(id, event, timestamp)?.let(::add) == true
                return announced || typed
            }
        }
        return true
    }

    private fun typed(id: String, event: JsonObject, timestamp: Instant?): TwitchChatLine? {
        val authorId = event.str("chatter_user_id")?.takeIf { it.length in 1..64 } ?: return null
        val author = (event.str("chatter_user_name") ?: event.str("chatter_user_login"))
            ?.take(64)?.replace(controls, "")?.takeIf { it.isNotBlank() } ?: return null
        val message = event.obj("message") ?: return null
        val text = message.str("text")?.take(2000)?.replace(controls, " ")?.takeIf { it.isNotBlank() } ?: return null
        val badges = (event["badges"] as? JsonArray)?.mapNotNull { row ->
            (row as? JsonObject)?.let { badge -> badge.str("set_id")?.let { "$it/${badge.str("id").orEmpty()}" } }
        }.orEmpty()
        val reply = event.obj("reply")?.let { parent ->
            val login = parent.str("parent_user_login").orEmpty()
            ChatQuote(login, chatName(parent.str("parent_user_name")) ?: login, chatText(parent.str("parent_message_body").orEmpty()),
                parent.str("parent_message_id").orEmpty().take(160), parent.str("thread_message_id").orEmpty().take(160))
        }
        val kind = event.str("message_type")
        val bits = (event.obj("cheer")?.get("bits") as? JsonPrimitive)?.content.chatCount()
        return TwitchChatLine(id, authorId, author, text, timestamp, chatColor(event.str("color")),
            chatRole(badges.map { it.substringBefore('/') }), chatEmoteSpans(message, text), badges = badges,
            login = event.str("chatter_user_login").orEmpty().take(64), reply = reply?.takeIf { it.author.isNotBlank() },
            activity = TwitchChatActivity.from(authorId, event.str("source_broadcaster_user_id") ?: room, bits = bits),
            label = chatLabel(kind == "user_intro", kind == "channel_points_highlighted", event.str("channel_points_custom_reward_id") != null, bits))
    }

    /** A long run of other events can push a line that is still visible out of [seen]. Never add the same key twice. */
    fun add(line: TwitchChatLine): Boolean {
        if (!mark("line:${line.id}") || rows.any { it.id == line.id }) return false
        if (rows.size >= MAX_LINES) rows.removeFirst()
        rows.addLast(line)
        return true
    }
}

/** Removes what a moderator took away, or only marks it. True when something changed. */
internal fun ArrayDeque<TwitchChatLine>.takeAway(keep: Boolean, which: (TwitchChatLine) -> Boolean): Boolean {
    if (!keep) return removeAll(which)
    var changed = false
    for (index in indices) {
        val line = this[index]
        if (line.removed || (line.notice && line.activity == null) || !which(line)) continue
        this[index] = line.copy(removed = true)
        changed = true
    }
    return changed
}

private class ChatStopped(val reason: String) : Exception()

private suspend fun subscribeRoom(transport: TwitchChatTransport, session: TwitchSession, room: String, socketId: String) {
    suspend fun add(type: String) {
        when (transport.subscribe(session, chatSubscription(type, room, session.userId, socketId))) {
            202 -> Unit
            401 -> throw ChatStopped(tr("Session expired. Sign in again to read chat."))
            403 -> throw ChatStopped(tr("Twitch didn’t allow this account to join this room."))
            429 -> throw ChatStopped(tr("Twitch chat limit reached. Try again later."))
            409, in 500..599 -> throw IOException(tr("Reconnect"))
            else -> throw ChatStopped(tr("Twitch couldn’t enable chat for this channel."))
        }
    }
    // Establish the mandatory primary subscription inside the welcome deadline.
    add(MESSAGE)
    coroutineScope { chatEvents.drop(1).forEach { type -> launch { add(type) } } }
}

internal fun twitchChat(
    session: TwitchSession, broadcasterId: String,
    transport: TwitchChatTransport = EventSubTransport,
    firstFrameTimeoutMillis: Long = 12_000L,
    retryDelayMillis: Long = 1_000L,
    keepRemoved: Boolean = false,
    history: suspend () -> List<TwitchChatLine> = { emptyList() },
): Flow<TwitchChatState> = flow {
    if ("user:read:chat" !in session.scopes) {
        emit(TwitchChatState(tr("Sign in with Read chat enabled."), stopped = true))
        return@flow
    }
    if (!Regex("[0-9]{1,32}").matches(broadcasterId)) {
        emit(TwitchChatState(tr("Channel unavailable."), stopped = true))
        return@flow
    }
    val buffer = TwitchChatBuffer(broadcasterId, session.userId, keepRemoved)
    var loaded = false
    var failures = 0
    fun now() = System.nanoTime() / 1_000_000L
    while (currentCoroutineContext().isActive) {
        var active: ChatSocket? = null
        var pending: ChatSocket? = null
        var started = now()
        var online = false
        // No exception text or raw payloads reach the UI.
        var stop: String? = null
        try {
            // Refreshes are serialized by the OAuth grant. Resolve the current
            // token before connecting, so the welcome deadline never waits on
            // a refresh. A handover reuses the server's existing subscriptions.
            val credential = session.grant.mutex.withLock {
                if (session.grant.signedOut) throw ChatStopped(tr("Signed out."))
                session.grant.latest ?: session
            }
            active = transport.connect(origin)
            var timeout = firstFrameTimeoutMillis
            var expires = now() + timeout
            var switchBy = Long.MAX_VALUE
            while (currentCoroutineContext().isActive) {
                val from = active
                val to = pending
                val remaining = (if (to == null) expires else switchBy) - now()
                val frame = withTimeoutOrNull(remaining) {
                    select<Pair<ChatSocket, String?>> {
                        to?.frames?.onReceiveCatching { to to it.getOrNull() }
                        from?.frames?.onReceiveCatching { from to it.getOrNull() }
                    }
                } ?: throw IOException(tr("Chat timed out"))
                val (source, raw) = frame
                if (raw == null) {
                    if (source === from && to != null) {
                        from.close()
                        active = null
                        continue
                    }
                    throw IOException(tr("Chat disconnected"))
                }
                val envelope = Json.parseToJsonElement(raw) as? JsonObject ?: continue
                val metadata = envelope.obj("metadata") ?: continue
                val payload = envelope.obj("payload") ?: continue
                val event = metadata.str("message_type")
                if ((source === to || !online) && event != "session_welcome") throw IOException("Expected welcome")
                when (event) {
                    "session_welcome" -> {
                        if (online && source !== to) continue
                        val welcome = payload.obj("session") ?: throw IOException("Missing welcome")
                        val socketId = welcome.str("id")?.takeIf { it.length in 1..256 } ?: throw IOException("Missing ID")
                        val seconds = (welcome["keepalive_timeout_seconds"] as? JsonPrimitive)?.intOrNull
                        if (seconds != null) timeout = seconds.coerceIn(10, 600) * 1_000L + 2_000L
                        expires = now() + timeout
                        if (source === to) {
                            // The old socket continues delivering until this welcome.
                            // Twitch moves the subscriptions, so never re-POST here.
                            active?.close()
                            active = source
                            pending = null
                        } else {
                            subscribeRoom(transport, credential, broadcasterId, socketId)
                            // New messages wait in the connection meanwhile, so none are missing in between.
                            if (!loaded) { loaded = true; earlier(history)?.forEach(buffer::add) }
                            started = now()
                            // Notifications/keepalives may already be queued while
                            // the remaining moderation subscriptions were accepted.
                            expires = started + timeout
                            online = true
                        }
                        emit(TwitchChatState(tr("Connected"), buffer.snapshot(), online = true))
                    }
                    "session_keepalive" -> expires = now() + timeout
                    "session_reconnect" -> if (to == null) {
                        val uri = chatReconnectUri(payload.obj("session")?.str("reconnect_url"))
                            ?: throw IOException("Invalid handover")
                        pending = transport.connect(uri)
                        switchBy = now() + firstFrameTimeoutMillis
                        emit(TwitchChatState(tr("Reconnecting…"), buffer.snapshot()))
                    }
                    "revocation" -> throw ChatStopped(tr("Twitch revoked chat access. Sign in again or choose another channel."))
                    "notification" -> {
                        expires = now() + timeout
                        if (buffer.apply(metadata, payload)) {
                            emit(TwitchChatState(if (to == null) tr("Connected") else tr("Reconnecting…"),
                                buffer.snapshot(), online = to == null))
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ChatStopped) {
            stop = error.reason
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            if (online && now() - started > 60_000) failures = 0
            failures++
            if (failures > 4) stop = tr("Connection lost. Check your network and retry.")
        } finally {
            pending?.close()
            active?.close()
        }
        if (stop != null) {
            emit(TwitchChatState(stop, stopped = true))
            return@flow
        }
        emit(TwitchChatState(tr("Reconnecting…"), buffer.snapshot()))
        delay(retryDelayMillis * (1L shl (failures - 1).coerceIn(0, 3)))
    }
}.flowOn(Dispatchers.IO).conflate()
