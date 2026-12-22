package thysttv

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Flow

internal const val CHAT_WRITE_SCOPE = "user:write:chat"
internal const val CHAT_DRAFT_LIMIT = 500
private const val REPLY_LIMIT = 16_384
private val channelId = Regex("[0-9]{1,32}")

internal fun chatMessageError(message: String): String? = when {
    message.isBlank() -> tr("Type a message first.")
    // Bound UTF-16 units conservatively, without clipping a surrogate pair.
    message.length > CHAT_DRAFT_LIMIT -> tr("Keep chat messages to 500 characters.")
    message.trimStart().startsWith('/') -> MODERATE_SIGN_IN
    message.any { it.isISOControl() || it == '\u2028' || it == '\u2029' } ->
        tr("Chat messages must fit on one line.")
    else -> null
}

internal sealed interface ChatSendResult {
    data object Sent : ChatSendResult
    /** A moderator command worked. */
    data class Done(val text: String) : ChatSendResult
    data class Rejected(val text: String) : ChatSendResult
    // Do not invite a replay: the server may have sent or held the message.
    data class AwaitingConfirmation(val text: String) : ChatSendResult
}

internal class ChatSendReply(val status: Int, val json: String)
internal fun interface ChatSendTransport {
    suspend fun post(session: TwitchSession, body: String): ChatSendReply
}

private object TwitchChatSender : ChatSendTransport {
    private val endpoint = URI("https://api.twitch.tv/helix/chat/messages")
    private val client by lazy {
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build()
    }

    override suspend fun post(session: TwitchSession, body: String): ChatSendReply {
        val request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(10))
            .header("Client-Id", session.clientId)
            .header("Authorization", "Bearer " + session.accessToken)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build()
        return suspendCancellableCoroutine { continuation ->
            val call = client.sendAsync(request) { info ->
                if (info.statusCode() == 200) LimitedChatReply()
                else HttpResponse.BodySubscribers.replacing("")
            }
            continuation.invokeOnCancellation { call.cancel(true) }
            call.whenComplete { response, failure ->
                continuation.resumeWith(
                    if (failure != null) Result.failure(IllegalStateException("Chat delivery unconfirmed"))
                    else Result.success(ChatSendReply(response.statusCode(), response.body()))
                )
            }
        }
    }
}

private class LimitedChatReply : HttpResponse.BodySubscriber<String> {
    private val body = CompletableFuture<String>()
    private val bytes = ByteArrayOutputStream()
    private lateinit var subscription: Flow.Subscription

    override fun getBody() = body
    override fun onSubscribe(subscription: Flow.Subscription) {
        this.subscription = subscription
        subscription.request(1)
    }
    override fun onNext(chunk: List<ByteBuffer>) {
        for (buffer in chunk) {
            if (buffer.remaining() > REPLY_LIMIT - bytes.size()) {
                subscription.cancel()
                body.completeExceptionally(IllegalStateException("Chat reply too large"))
                return
            }
            val part = ByteArray(buffer.remaining())
            buffer.get(part)
            bytes.write(part)
        }
        subscription.request(1)
    }
    override fun onError(error: Throwable) {
        body.completeExceptionally(IllegalStateException("Chat reply unavailable"))
    }
    override fun onComplete() {
        body.complete(bytes.toString(Charsets.UTF_8))
    }
}

private fun unconfirmed() = ChatSendResult.AwaitingConfirmation(
    tr("Delivery not confirmed. Check chat before sending again.")
)

/** The newest sign-in of this account, if it can still be used for [scope]. Call it while holding the grant's lock. */
internal fun TwitchSession.usable(scope: String): TwitchSession? {
    val current = grant.latest ?: this
    return current.takeUnless {
        grant.signedOut || grant.pending != null || it.userId != userId || !channelId.matches(it.userId) ||
            it.expiresAtMillis <= System.currentTimeMillis() || scope !in it.scopes || scope !in scopes
    }
}

internal suspend fun sendTwitchChatMessage(
    session: TwitchSession,
    broadcasterId: String,
    draft: String,
    transport: ChatSendTransport = TwitchChatSender,
    /** The message this one answers. */
    replyTo: String? = null,
): ChatSendResult {
    if (!channelId.matches(broadcasterId)) return ChatSendResult.Rejected(tr("This chat room is unavailable."))
    val message = draft.trim()
    chatMessageError(draft)?.let { return ChatSendResult.Rejected(it) }
    return session.grant.mutex.withLock {
        val current = session.usable(CHAT_WRITE_SCOPE)
            ?: return@withLock ChatSendResult.Rejected(tr("Sign in with permission to send chat messages."))
        currentCoroutineContext().ensureActive()
        val body = buildJsonObject {
            put("broadcaster_id", broadcasterId)
            put("sender_id", current.userId)
            put("message", message)
            if (replyTo != null) put("reply_parent_message_id", replyTo)
        }.toString()
        // One POST per explicit user action. No auto-retry, refresh/replay,
        // queue, echoed line, pin, or app-token-only routing override.
        val reply = try {
            withTimeoutOrNull(12_000) { transport.post(current, body) } ?: return@withLock unconfirmed()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return@withLock unconfirmed()
        }
        decodeChatSendReply(reply.status, reply.json)
    }
}

internal fun decodeChatSendReply(status: Int, json: String): ChatSendResult {
    if (status != 200) return when (status) {
        400, 404, 422 -> ChatSendResult.Rejected(tr("Twitch rejected this message or room."))
        401 -> ChatSendResult.Rejected(tr("Your chat session expired. Sign in again."))
        403 -> ChatSendResult.Rejected(tr("This account can't send messages to this room."))
        429 -> ChatSendResult.Rejected(tr("Chat rate limit reached. Wait before sending again."))
        else -> unconfirmed()
    }
    if (json.length !in 2..REPLY_LIMIT) return unconfirmed()
    val result = try {
        val root = Json.parseToJsonElement(json) as? JsonObject ?: return unconfirmed()
        (root["data"] as? JsonArray)?.singleOrNull() as? JsonObject ?: return unconfirmed()
    } catch (_: IllegalArgumentException) {
        return unconfirmed()
    }
    val rawSent = result["is_sent"] as? JsonPrimitive ?: return unconfirmed()
    if (rawSent.isString) return unconfirmed()
    return when (rawSent.booleanOrNull) {
        true -> ChatSendResult.Sent
        false -> when ((result["drop_reason"] as? JsonObject)?.get("code")?.let { it as? JsonPrimitive }?.content) {
            "automod_held" -> ChatSendResult.AwaitingConfirmation(tr("Twitch AutoMod is holding this message for review."))
            "msg_duplicate", "unique_mode" -> ChatSendResult.Rejected(tr("Twitch blocked a duplicate message."))
            "slow_mode" -> ChatSendResult.Rejected(tr("Slow mode is on. Wait before sending again."))
            "emote_only_mode" -> ChatSendResult.Rejected(tr("This room is in emote-only mode."))
            "followers_only_mode" -> ChatSendResult.Rejected(tr("This room only allows followers to chat."))
            "subs_only_mode" -> ChatSendResult.Rejected(tr("This room only allows subscribers to chat."))
            "user_banned", "user_timed_out" -> ChatSendResult.Rejected(tr("This account can't chat in this room right now."))
            "user_warned" -> ChatSendResult.Rejected(tr("Acknowledge your chat warning on Twitch first."))
            "verified_account", "verified_phone_number" -> ChatSendResult.Rejected(tr("Twitch requires a verified account for this room."))
            else -> ChatSendResult.Rejected(tr("Twitch didn't send this message."))
        }
        else -> unconfirmed()
    }
}
