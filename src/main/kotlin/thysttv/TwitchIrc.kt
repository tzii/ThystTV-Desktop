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
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

private val ircOrigin = URI("wss://irc-ws.chat.twitch.tv")
private val ircLogin = Regex("[a-z0-9_]{1,25}")
private const val IRC_LINES = 300
private val roomModes = listOf("slow", "followers-only", "subs-only", "emote-only", "r9k")
private val ircRoomRun = AtomicLong()

internal sealed interface ChatModerationEvent {
    data class DeleteMessage(val id: String) : ChatModerationEvent
    data class ClearUser(val userId: String) : ChatModerationEvent
    data object ClearRoom : ChatModerationEvent
}

/** "45 s", "10 min", "2 h" or "7 days". */
internal fun spokenSeconds(seconds: Long): String = when {
    seconds < 60 -> tr("{0} s", seconds)
    seconds < 3_600 -> tr("{0} min", seconds / 60)
    seconds < 48 * 3_600 -> tr("{0} h", seconds / 3_600)
    else -> tr("{0} days", seconds / 86_400)
}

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

/**
 * One room's visible messages. A deleted message stays known, so a late copy can't bring it back. With [keepRemoved]
 * it also stays in the list, marked, and timeouts and bans are announced.
 */
internal class IrcRoom(
    private val channel: String,
    private val keepRemoved: Boolean = false,
    private val onModeration: (ChatModerationEvent) -> Unit = {},
) {
    private val runId = ircRoomRun.incrementAndGet()
    private val rows = ArrayDeque<TwitchChatLine>()
    private val seen = LinkedHashSet<String>()
    private var notices = 0L
    private val modes = HashMap<String, Int>()
    fun snapshot(): List<TwitchChatLine> = rows.toList()

    fun rules(): List<String> = buildList {
        val slow = modes["slow"] ?: 0
        val followers = modes["followers-only"] ?: -1
        if (slow > 0) add(tr("Slow mode: {0}", spokenSeconds(slow.toLong())))
        if (followers >= 0) add(if (followers == 0) tr("Followers only") else tr("Followers only, for {0} or longer", spokenSeconds(followers * 60L)))
        if (modes["subs-only"] == 1) add(tr("Subscribers only"))
        if (modes["emote-only"] == 1) add(tr("Emotes only"))
        if (modes["r9k"] == 1) add(tr("No repeated messages"))
    }

    private fun mark(id: String): Boolean {
        if (!seen.add(id)) return false
        if (seen.size > 4096) seen.remove(seen.first())
        return true
    }

    private fun add(line: TwitchChatLine): Boolean {
        if (!mark(line.id) || rows.any { it.id == line.id }) return false
        if (rows.size >= IRC_LINES) rows.removeFirst()
        rows.addLast(line)
        return true
    }

    /** A history provider can supply old chat text, never live account activity. */
    fun history(message: IrcMessage) = apply(IrcMessage(
        message.tags - "room-id" - "source-room-id", message.prefix, message.command, message.params,
    ))

    /** True when the visible lines changed. */
    fun apply(message: IrcMessage): Boolean {
        if (message.params.firstOrNull()?.equals("#$channel", true) != true) return false
        return when (message.command) {
            "PRIVMSG" -> line(message)?.let(::add) == true
            "USERNOTICE" -> {
                val tags = message.tags
                val streak = if (tags["msg-id"] == "viewermilestone" && tags["msg-param-category"] == "watch-streak")
                    tags["msg-param-value"].chatCount() else null
                val text = milestoneText(chatText(tags["system-msg"].orEmpty()).trim(),
                    chatName(tags["display-name"]) ?: chatName(tags["login"]), streak).orEmpty()
                val messageId = tags["id"]?.takeIf { it.length in 1..160 }
                val id = messageId ?: "notice-$runId-${notices++}"
                val announced = text.isNotEmpty() &&
                    add(TwitchChatLine("system:$id", "", "", text, sentAt(message), null, null, notice = true,
                        activity = messageId?.let { TwitchChatActivity.from(tags["user-id"], tags["source-room-id"] ?: tags["room-id"], streak) },
                        passing = streak == null && tags["msg-id"] != "announcement"))
                val typed = message.params.size > 1 && line(message)?.let(::add) == true
                announced || typed
            }
            "CLEARMSG" -> {
                val id = message.tags["target-msg-id"] ?: return false
                mark(id)
                onModeration(ChatModerationEvent.DeleteMessage(id))
                mark("system:$id")
                rows.takeAway(keepRemoved) { it.id == id || it.id == "system:$id" }
            }
            "CLEARCHAT" -> {
                if (message.params.size < 2) {
                    onModeration(ChatModerationEvent.ClearRoom)
                    rows.takeAway(keepRemoved) { true } or announce(message, tr("A moderator cleared the chat."))
                } else {
                    val user = message.tags["target-user-id"]?.takeIf { it.isNotEmpty() } ?: return false
                    val name = chatName(message.params[1]) ?: return false
                    val seconds = message.tags["ban-duration"]?.toLongOrNull()
                    onModeration(ChatModerationEvent.ClearUser(user))
                    rows.takeAway(keepRemoved) { it.userId == user || it.activity?.userId == user } or
                        announce(message, if (seconds == null) tr("{0} was banned.", name) else tr("{0} was timed out for {1}.", name, spokenSeconds(seconds)))
                }
            }
            // The first one lists every mode, later ones only what changed.
            "ROOMSTATE" -> {
                var changed = false
                for (mode in roomModes) message.tags[mode]?.toIntOrNull()?.let { if (modes.put(mode, it) != it) changed = true }
                changed
            }
            else -> false
        }
    }

    private fun announce(message: IrcMessage, text: String) = keepRemoved &&
        add(TwitchChatLine("notice-$runId-${notices++}", "", "", text, sentAt(message), null, null, notice = true))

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
        val parent = message.tags["reply-parent-user-login"].orEmpty()
        val reply = (chatName(message.tags["reply-parent-display-name"]) ?: chatName(parent))
            ?.let { ChatQuote(parent.take(64), it, chatText(message.tags["reply-parent-msg-body"].orEmpty()),
                message.tags["reply-parent-msg-id"].orEmpty().take(160), message.tags["reply-thread-parent-msg-id"].orEmpty().take(160)) }
        val bits = message.tags["bits"].chatCount()
        return TwitchChatLine(id, message.tags["user-id"].orEmpty(), author, text, sentAt(message),
            chatColor(message.tags["color"]), chatRole(badges.map { it.substringBefore('/') }),
            emotes(message.tags["emotes"].orEmpty(), text), badges = badges, login = message.prefix.substringBefore('!').take(64), reply = reply,
            activity = TwitchChatActivity.from(message.tags["user-id"], message.tags["source-room-id"] ?: message.tags["room-id"], bits = bits),
            label = chatLabel(message.tags["first-msg"] == "1", message.tags["msg-id"] == "highlighted-message",
                !message.tags["custom-reward-id"].isNullOrEmpty(), bits))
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
    IrcRoom(login.lowercase()).also { room -> raw.forEach { parseIrc(it)?.let(room::history) } }.snapshot()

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
    keepRemoved: Boolean = false,
    onModeration: (ChatModerationEvent) -> Unit = {},
): Flow<TwitchChatState> = channelFlow {
    val channel = login.lowercase()
    if (!ircLogin.matches(channel)) {
        send(TwitchChatState(tr("Channel unavailable."), stopped = true))
        return@channelFlow
    }
    val room = IrcRoom(channel, keepRemoved, onModeration)
    fun state(status: String, online: Boolean = false, stopped: Boolean = false) = TwitchChatState(status, room.snapshot(), online, stopped, room.rules())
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
                            "366", "ROOMSTATE" -> if (room.apply(message) or !joined) {
                                joined = true
                                // New messages wait in the connection meanwhile, so none are missing in between.
                                if (!started) { started = true; earlier { history(channel) }?.forEach { old -> parseIrc(old)?.let(room::history) } }
                                changed = true
                            }
                            "NOTICE" -> if (!joined && message.tags["msg-id"] in setOf("msg_channel_suspended", "msg_banned", "tos_ban")) {
                                send(state(tr("Chat isn’t available for this channel."), stopped = true))
                                return@channelFlow
                            }
                            else -> if (room.apply(message)) changed = true
                        }
                    }
                    if (changed) send(state(if (joined) tr("Connected") else tr("Connecting…"), online = joined))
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
            send(state(tr("Connection lost. Check your network and retry."), stopped = true))
            return@channelFlow
        }
        send(state(tr("Reconnecting…")))
        delay(retryMillis * (1L shl (failures - 1).coerceIn(0, 4)))
    }
}.flowOn(Dispatchers.IO).conflate()
