package thysttv

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.*
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.time.Duration
import java.time.Instant
import kotlin.random.Random

private val ircOrigin = URI("wss://irc-ws.chat.twitch.tv")
private val ircLogin = Regex("[a-z0-9_]{1,25}")
private const val IRC_LINES = 300

internal class IrcMessage(val tags: Map<String, String>, val prefix: String, val command: String, val params: List<String>)

/** IRCv3 message with tags. Malformed input gives null instead of an exception. */
internal fun parseIrc(line: String): IrcMessage? {
    var rest = line.trimEnd('\r', '\n')
    val tags = HashMap<String, String>()
    if (rest.startsWith("@")) {
        val end = rest.indexOf(' ')
        if (end < 0) return null
        for (tag in rest.substring(1, end).split(';')) tags[tag.substringBefore('=')] = unescapeTag(tag.substringAfter('=', ""))
        rest = rest.substring(end + 1).trimStart()
    }
    var prefix = ""
    if (rest.startsWith(":")) {
        val end = rest.indexOf(' ')
        if (end < 0) return null
        prefix = rest.substring(1, end)
        rest = rest.substring(end + 1).trimStart()
    }
    val trailing = rest.indexOf(" :")
    val words = (if (trailing < 0) rest else rest.substring(0, trailing)).split(' ').filter { it.isNotEmpty() }
    val command = words.firstOrNull() ?: return null
    return IrcMessage(tags, prefix, command, words.drop(1) + if (trailing < 0) emptyList() else listOf(rest.substring(trailing + 2)))
}

private fun unescapeTag(value: String): String {
    if ('\\' !in value) return value
    return buildString(value.length) {
        var index = 0
        while (index < value.length) {
            val char = value[index++]
            if (char != '\\') append(char)
            else if (index < value.length) append(when (val escaped = value[index++]) {
                's' -> ' '
                ':' -> ';'
                'r' -> '\r'
                'n' -> '\n'
                else -> escaped
            })
        }
    }
}

/** One room's visible messages. A deleted message stays known, so a late copy can't bring it back. */
internal class IrcRoom(private val channel: String) {
    private val rows = ArrayDeque<TwitchChatLine>()
    private val seen = LinkedHashSet<String>()
    private var notices = 0L
    fun snapshot(): List<TwitchChatLine> = rows.toList()

    private fun add(line: TwitchChatLine): Boolean {
        if (!seen.add(line.id) || rows.any { it.id == line.id }) return false
        if (seen.size > 4096) seen.remove(seen.first())
        if (rows.size >= IRC_LINES) rows.removeFirst()
        rows.addLast(line)
        return true
    }

    /** True when the visible lines changed. */
    fun apply(message: IrcMessage): Boolean {
        if (message.params.firstOrNull()?.equals("#$channel", true) != true) return false
        return when (message.command) {
            "PRIVMSG" -> line(message)?.let(::add) == true
            "USERNOTICE" -> {
                val text = chatText(message.tags["system-msg"].orEmpty()).trim()
                val id = message.tags["id"]?.takeIf { it.length in 1..160 } ?: "notice-${notices++}"
                val announced = text.isNotEmpty() &&
                    add(TwitchChatLine("system:$id", "", "", text, sentAt(message), null, null, notice = true))
                val typed = message.params.size > 1 && line(message)?.let(::add) == true
                announced || typed
            }
            "CLEARMSG" -> {
                val id = message.tags["target-msg-id"] ?: return false
                seen.add(id)
                rows.removeAll { it.id == id }
            }
            "CLEARCHAT" -> {
                if (message.params.size < 2) rows.isNotEmpty().also { rows.clear() }
                else {
                    val user = message.tags["target-user-id"]?.takeIf { it.isNotEmpty() } ?: return false
                    rows.removeAll { it.userId == user }
                }
            }
            else -> false
        }
    }

    private fun sentAt(message: IrcMessage): Instant? =
        message.tags["tmi-sent-ts"]?.toLongOrNull()?.takeIf { it in 1..253_402_300_799_000L }?.let(Instant::ofEpochMilli)

    private fun line(message: IrcMessage): TwitchChatLine? {
        val id = message.tags["id"]?.takeIf { it.length in 1..160 } ?: return null
        val raw = message.params.getOrNull(1) ?: return null
        // "/me" messages are wrapped; their emote positions count from inside the wrapper.
        val text = chatText(if (raw.startsWith("\u0001ACTION ")) raw.substring(8).removeSuffix("\u0001") else raw)
        if (text.isBlank()) return null
        val author = chatName(message.tags["display-name"]) ?: chatName(message.prefix.substringBefore('!')) ?: return null
        val badges = message.tags["badges"].orEmpty().split(',').filter { '/' in it && it.length <= 120 }.take(12)
        return TwitchChatLine(id, message.tags["user-id"].orEmpty(), author, text, sentAt(message),
            chatColor(message.tags["color"]), chatRole(badges.map { it.substringBefore('/') }),
            emotes(message.tags["emotes"].orEmpty(), text), badges = badges)
    }

    /** "id:first-last,first-last/id:…" with inclusive positions counted in Unicode characters. */
    private fun emotes(tag: String, text: String): List<ChatEmoteSpan> {
        if (tag.isEmpty()) return emptyList()
        val characters = text.codePointCount(0, text.length)
        val found = mutableListOf<ChatEmoteSpan>()
        for (entry in tag.split('/')) {
            val id = entry.substringBefore(':')
            if (chatEmoteUrl(id) == null) continue
            for (range in entry.substringAfter(':', "").split(',')) {
                val first = range.substringBefore('-').toIntOrNull() ?: continue
                val last = range.substringAfter('-', "").toIntOrNull() ?: continue
                if (first !in 0..last || last >= characters) continue
                found += ChatEmoteSpan(text.offsetByCodePoints(0, first), text.offsetByCodePoints(0, last + 1), id)
            }
        }
        var end = 0
        return found.sortedBy { it.start }
            .filter { span -> (span.start >= end).also { if (it) end = span.end } }.take(MAX_LINE_EMOTES)
    }
}

internal val chatClient by lazy {
    HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).followRedirects(HttpClient.Redirect.NEVER).build()
}

/** Messages sent shortly before joining, from the same public service the Android app uses. */
internal suspend fun recentMessages(login: String): List<String> {
    val reply = webRequest(URI("https://recent-messages.robotty.de/api/v2/recent-messages/$login?limit=100&hide_moderated_messages=true"))
    if (reply.status != 200) return emptyList()
    return ((Json.parseToJsonElement(reply.body) as? JsonObject)?.get("messages") as? JsonArray).orEmpty()
        .mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content }
}

internal fun chatLines(login: String, raw: List<String>): List<TwitchChatLine> =
    IrcRoom(login.lowercase()).also { room -> raw.forEach { parseIrc(it)?.let(room::apply) } }.snapshot()

/** Earlier messages are optional: a slow or failing service must not hold up live chat for long. */
internal suspend fun <T> earlier(load: suspend () -> T): T? = try {
    withTimeoutOrNull(3_000) { load() }
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

/** Live chat without an account. Nothing is sent except the join and keepalive replies. */
internal fun anonymousChat(
    login: String,
    connect: () -> IrcSocket = { JdkChatSocket(chatClient, ircOrigin) },
    history: suspend (String) -> List<String> = { emptyList() },
    silenceMillis: Long = 60_000L,
    pongMillis: Long = 10_000L,
    retryMillis: Long = 1_000L,
): Flow<TwitchChatState> = channelFlow {
    val channel = login.lowercase()
    if (!ircLogin.matches(channel)) {
        send(TwitchChatState("Channel unavailable.", stopped = true))
        return@channelFlow
    }
    val room = IrcRoom(channel)
    var failures = 0
    var started = false
    while (isActive) {
        var joined = false
        val since = System.nanoTime()
        try {
            connect().use { socket ->
                socket.send("CAP REQ :twitch.tv/tags twitch.tv/commands")
                socket.send("NICK justinfan${Random.nextInt(1000, 10_000)}")
                socket.send("JOIN #$channel")
                while (true) {
                    var frame = withTimeoutOrNull(silenceMillis) { socket.frames.receive() }
                    if (frame == null) {
                        socket.send("PING")
                        frame = withTimeoutOrNull(pongMillis) { socket.frames.receive() } ?: throw IOException("Chat timed out")
                    }
                    var changed = false
                    for (raw in frame.lineSequence()) {
                        val message = parseIrc(raw) ?: continue
                        when (message.command) {
                            "PING" -> socket.send("PONG :${message.params.lastOrNull().orEmpty()}")
                            "RECONNECT" -> throw IOException("Chat is moving")
                            "366", "ROOMSTATE" -> if (!joined) {
                                joined = true
                                // New messages wait in the connection meanwhile, so none are missing in between.
                                if (!started) { started = true; earlier { history(channel) }?.forEach { old -> parseIrc(old)?.let(room::apply) } }
                                changed = true
                            }
                            "NOTICE" -> if (!joined && message.tags["msg-id"] in setOf("msg_channel_suspended", "msg_banned", "tos_ban")) {
                                send(TwitchChatState("Chat isn’t available for this channel.", room.snapshot(), stopped = true))
                                return@channelFlow
                            }
                            else -> if (room.apply(message)) changed = true
                        }
                    }
                    if (changed) send(TwitchChatState(if (joined) "Connected" else "Connecting…", room.snapshot(), online = joined))
                }
            }
        } catch (e: CancellationException) {
            // A socket that closed itself also surfaces as a cancellation; only a cancelled flow may end here.
            ensureActive()
        } catch (_: ClosedReceiveChannelException) {
        } catch (_: Exception) {
        }
        ensureActive()
        // A connection that lasted counts as a fresh start, so a long stream can't use up its retries.
        failures = if (joined && System.nanoTime() - since > 60_000_000_000L) 1 else failures + 1
        if (failures > 8) {
            send(TwitchChatState("Connection lost. Check your network and retry.", room.snapshot(), stopped = true))
            return@channelFlow
        }
        send(TwitchChatState("Reconnecting…", room.snapshot()))
        delay(retryMillis * (1L shl (failures - 1).coerceIn(0, 4)))
    }
}.flowOn(Dispatchers.IO).conflate()
