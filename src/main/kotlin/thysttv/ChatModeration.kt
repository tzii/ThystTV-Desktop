package thysttv

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

internal const val BAN_SCOPE = "moderator:manage:banned_users"
private const val DELETE_SCOPE = "moderator:manage:chat_messages"
private const val ROOM_SCOPE = "moderator:manage:chat_settings"
private const val ANNOUNCE_SCOPE = "moderator:manage:announcements"

/** Asked for only when the viewer wants to moderate. The last one tells in which channels they can. */
internal val MODERATOR_SCOPES = setOf(BAN_SCOPE, DELETE_SCOPE, ROOM_SCOPE, ANNOUNCE_SCOPE, "user:read:moderated_channels")

private const val MAX_TIMEOUT = 1_209_600L
private val room = Regex("[0-9]{1,20}")
private val person = Regex("[A-Za-z0-9_]{1,25}")

/** One thing a moderator does, as Twitch's documented API wants it. */
internal class ModeratorAct(
    val method: String, val path: String, val scope: String, val done: String, val body: JsonObject? = null,
    /** Who it is about. Twitch wants the number, which is looked up when only the name is known. */
    val login: String? = null, val userId: String? = null, val extra: Pair<String, String>? = null,
) {
    companion object {
        /** Without [seconds] it is for good. */
        fun ban(login: String, seconds: Long?, reason: String = "", userId: String? = null) = ModeratorAct(
            "POST", "moderation/bans", BAN_SCOPE, if (seconds == null) tr("{0} is banned.", login) else tr("{0} is timed out for {1}.", login, spokenSeconds(seconds)),
            buildJsonObject { if (seconds != null) put("duration", seconds); if (reason.isNotEmpty()) put("reason", reason) }, login, userId)

        fun unban(login: String, userId: String? = null) = ModeratorAct("DELETE", "moderation/bans", BAN_SCOPE, tr("{0} can chat again.", login), null, login, userId)
        fun delete(messageId: String) = ModeratorAct("DELETE", "moderation/chat", DELETE_SCOPE, tr("Message deleted."), extra = "message_id" to messageId)
    }
}

/** A command as it is typed: either what to do, or what is wrong with it. */
internal class ChatCommand private constructor(val act: ModeratorAct?, val problem: String?) {
    private class Kind(val name: String, val usage: String, val read: (List<String>) -> ChatCommand?)

    companion object {
        private fun does(act: ModeratorAct) = ChatCommand(act, null)
        private fun wrong(text: String) = ChatCommand(null, text)

        private fun name(word: String?) = word?.removePrefix("@")?.takeIf(person::matches)
        private fun setting(done: String, body: JsonObjectBuilder.() -> Unit) = does(ModeratorAct("PATCH", "chat/settings", ROOM_SCOPE, done, buildJsonObject(body)))

        private val kinds = listOf(
            Kind("timeout", "/timeout name 10m reason") { words ->
                val login = name(words.getOrNull(0))
                // Twitch bans for good without a duration, so one that can't be read must not be left out.
                val seconds = if (words.size < 2) 600L else seconds(words[1], 1)?.takeIf { it <= MAX_TIMEOUT }
                if (login == null) null else if (seconds == null) wrong(tr("Write a time such as 30s, 10m, 1h or 2d, up to 2 weeks."))
                else does(ModeratorAct.ban(login, seconds, words.drop(2).joinToString(" ")))
            },
            Kind("untimeout", "/untimeout name") { words -> name(words.singleOrNull())?.let { does(ModeratorAct.unban(it)) } },
            Kind("ban", "/ban name reason") { words -> name(words.getOrNull(0))?.let { does(ModeratorAct.ban(it, null, words.drop(1).joinToString(" "))) } },
            Kind("unban", "/unban name") { words -> name(words.singleOrNull())?.let { does(ModeratorAct.unban(it)) } },
            Kind("clear", "/clear") { words -> if (words.isEmpty()) does(ModeratorAct("DELETE", "moderation/chat", DELETE_SCOPE, tr("The chat is cleared."))) else null },
            Kind("slow", "/slow 30s") { words ->
                val seconds = if (words.isEmpty()) 30L else words.singleOrNull()?.let { seconds(it, 1) } ?: 0
                if (seconds in 3..120) setting(tr("Slow mode is on.")) { put("slow_mode", true); put("slow_mode_wait_time", seconds) } else wrong(tr("Slow mode can be 3 to 120 seconds."))
            },
            Kind("slowoff", "/slowoff") { setting(tr("Slow mode is off.")) { put("slow_mode", false) } },
            Kind("followers", "/followers 10m") { words ->
                val minutes = if (words.isEmpty()) 0L else words.singleOrNull()?.let { if (it == "0") 0 else seconds(it, 60)?.div(60) }
                if (minutes == null || minutes > 129_600) wrong(tr("Write how long they must have followed, such as 10m, 1h or 7d, up to 90 days."))
                else setting(tr("Only followers can chat.")) { put("follower_mode", true); put("follower_mode_duration", minutes) }
            },
            Kind("followersoff", "/followersoff") { setting(tr("Everyone can chat, not only followers.")) { put("follower_mode", false) } },
            Kind("subscribers", "/subscribers") { setting(tr("Only subscribers can chat.")) { put("subscriber_mode", true) } },
            Kind("subscribersoff", "/subscribersoff") { setting(tr("Everyone can chat, not only subscribers.")) { put("subscriber_mode", false) } },
            Kind("emoteonly", "/emoteonly") { setting(tr("Only emotes can be sent.")) { put("emote_mode", true) } },
            Kind("emoteonlyoff", "/emoteonlyoff") { setting(tr("Text can be sent again.")) { put("emote_mode", false) } },
            Kind("uniquechat", "/uniquechat") { setting(tr("Messages can’t be repeated.")) { put("unique_chat_mode", true) } },
            Kind("uniquechatoff", "/uniquechatoff") { setting(tr("Messages can be repeated.")) { put("unique_chat_mode", false) } },
        ) + listOf("", "blue", "green", "orange", "purple").map { color ->
            Kind("announce$color", "/announce$color message") { words ->
                if (words.isEmpty()) null else does(ModeratorAct("POST", "chat/announcements", ANNOUNCE_SCOPE, tr("Announced."),
                    buildJsonObject { put("message", words.joinToString(" ")); if (color.isNotEmpty()) put("color", color) }))
            }
        }

        val names: List<String> = kinds.map { "/" + it.name }

        fun read(draft: String): ChatCommand {
            val words = draft.trim().split(Regex("\\s+"))
            val typed = words[0].removePrefix("/")
            val kind = kinds.firstOrNull { it.name.equals(typed, true) } ?: return kinds.filter { typed.isNotEmpty() && it.name.startsWith(typed, true) }.take(3)
                .let { near -> wrong(if (near.isEmpty()) tr("ThystTV doesn’t know this command.") else near.joinToString("   ") { it.usage }) }
            return kind.read(words.drop(1)) ?: wrong(kind.usage)
        }

        /** "30s", "10m", "1h", "2d" or "1w", or a number of the usual unit, which has [plain] seconds. */
        fun seconds(text: String, plain: Long): Long? {
            val unit = when (text.lastOrNull()?.lowercaseChar()) { 's' -> 1L; 'm' -> 60L; 'h' -> 3_600L; 'd' -> 86_400L; 'w' -> 604_800L; in '0'..'9' -> plain; else -> return null }
            val number = if (text.last().isDigit()) text else text.dropLast(1)
            return number.takeIf { it.length in 1..8 && it.all { digit -> digit in '0'..'9' } }?.toLong()?.times(unit)?.takeIf { it > 0 }
        }
    }
}

internal fun interface ModeratorTransport {
    suspend fun send(session: TwitchSession, method: String, uri: URI, body: String?): HelixReply
}

private object HelixModerator : ModeratorTransport {
    private val client by lazy { HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build() }

    override suspend fun send(session: TwitchSession, method: String, uri: URI, body: String?): HelixReply = runInterruptible(Dispatchers.IO) {
        val request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).header("Client-Id", session.clientId)
            .header("Authorization", "Bearer " + session.accessToken).header("Content-Type", "application/json")
            .method(method, if (body == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(body)).build()
        val reply = client.send(request, HttpResponse.BodyHandlers.ofInputStream())
        HelixReply(reply.statusCode(), reply.body().use { it.readNBytes(16_384) }.toString(Charsets.UTF_8))
    }
}

/** Does it once. Like a message, it is never repeated by itself. */
internal suspend fun moderateChat(session: TwitchSession, broadcasterId: String, act: ModeratorAct, transport: ModeratorTransport = HelixModerator): ChatSendResult {
    if (!room.matches(broadcasterId)) return ChatSendResult.Rejected(tr("This chat room is unavailable."))
    return session.grant.mutex.withLock {
        val current = session.usable(act.scope) ?: return@withLock ChatSendResult.Rejected(MODERATE_SIGN_IN)
        currentCoroutineContext().ensureActive()
        fun uri(path: String, vararg query: Pair<String, String>) = URI("https://api.twitch.tv/helix/$path?" + query.joinToString("&") { (key, value) -> "$key=${encode(value)}" })
        try {
            val target = act.userId?.takeIf(room::matches) ?: act.login?.let { login ->
                val found = transport.send(current, "GET", uri("users", "login" to login), null)
                if (found.status != 200) return@withLock refusal(found, login)
                ((Json.parseToJsonElement(found.body) as? JsonObject)?.get("data") as? JsonArray)?.firstOrNull()?.let { (it as? JsonObject)?.get("id") as? JsonPrimitive }?.content?.takeIf(room::matches)
                    ?: return@withLock ChatSendResult.Rejected(tr("There is nobody called {0} on Twitch.", login))
            }
            val banning = act.method == "POST" && target != null
            val body = when { banning -> buildJsonObject { putJsonObject("data") { put("user_id", target); act.body?.forEach { (key, value) -> put(key, value) } } }; else -> act.body }
            val query = listOfNotNull("broadcaster_id" to broadcasterId, "moderator_id" to current.userId, act.extra, target?.takeIf { !banning }?.let { "user_id" to it })
            val reply = transport.send(current, act.method, uri(act.path, *query.toTypedArray()), body?.toString())
            if (reply.status in 200..299) ChatSendResult.Done(act.done) else refusal(reply, act.login)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ChatSendResult.AwaitingConfirmation(tr("Twitch didn’t confirm this. Check the chat before you try again."))
        }
    }
}

internal val MODERATE_SIGN_IN get() = tr("For moderator commands, sign in again and allow them.")

private fun refusal(reply: HelixReply, login: String?): ChatSendResult {
    val said = try { ((Json.parseToJsonElement(reply.body) as? JsonObject)?.get("message") as? JsonPrimitive)?.content.orEmpty() } catch (_: IllegalArgumentException) { "" }
    return ChatSendResult.Rejected(when (reply.status) {
        400 -> when {
            login != null && "already banned" in said -> tr("{0} is banned already.", login)
            login != null && "not banned" in said -> tr("{0} isn’t banned or timed out.", login)
            login != null && "may not be banned" in said -> tr("{0} can’t be banned or timed out.", login)
            else -> tr("Twitch didn’t accept this.")
        }
        401 -> tr("Your chat session expired. Sign in again.")
        403 -> tr("Only moderators of this channel can do this.")
        404 -> tr("This message is gone already, or too old to delete.")
        409 -> tr("Another moderator is doing something about this person right now.")
        429 -> tr("Twitch’s request limit was reached. Wait a minute before retrying.")
        else -> return ChatSendResult.AwaitingConfirmation(tr("Twitch didn’t confirm this. Check the chat before you try again."))
    })
}

/** Moderates one channel from the card about a person. */
internal class ChatModerator(
    private val session: TwitchSession, private val broadcasterId: String,
    private val run: suspend (ModeratorAct) -> ChatSendResult = { moderateChat(session, broadcasterId, it) },
) {
    /** Nobody can take the owner of the channel out of it, and doing it to oneself would only be a mistake. */
    fun over(line: TwitchChatLine) = !line.notice && line.userId.isNotEmpty() && line.userId != session.userId && line.userId != broadcasterId

    suspend fun act(act: ModeratorAct) = when (val result = run(act)) {
        ChatSendResult.Sent -> act.done
        is ChatSendResult.Done -> result.text
        is ChatSendResult.Rejected -> result.text
        is ChatSendResult.AwaitingConfirmation -> result.text
    }
}

/** Null where this account can't moderate, or wasn't signed in for it. */
@Composable
internal fun rememberModerator(session: TwitchSession?, broadcasterId: String): ChatModerator? {
    if (session == null || BAN_SCOPE !in session.scopes) return null
    val mine by produceState(session.userId == broadcasterId, session.userId, broadcasterId) {
        value = session.userId == broadcasterId || try {
            withContext(Dispatchers.IO) { TwitchHelix(session.clientId, session.accessToken, session.userId).moderates(broadcasterId) }
        } catch (_: HelixException) { false }
    }
    return if (mine) remember(session, broadcasterId) { ChatModerator(session, broadcasterId) } else null
}
