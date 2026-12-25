package thysttv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.*
import java.io.IOException
import java.net.URI
import java.text.NumberFormat
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.math.roundToInt

private val hermesOrigin = URI("wss://hermes.twitch.tv/v1?clientId=$PUBLIC_CLIENT")
private val channelNumber = Regex("[0-9]{1,20}")
private val raidLogin = Regex("[A-Za-z0-9_]{1,25}")

/** [amount] counts votes in a poll and Channel Points in a prediction. */
internal data class VoteChoice(val id: String, val title: String, val amount: Long, val people: Long? = null)

/** What Twitch announces about a channel while it is being watched. */
internal sealed interface ChannelEvent {
    data class Viewers(val count: Int) : ChannelEvent
    data class Details(val title: String, val gameId: String, val game: String) : ChannelEvent
    data class Online(val live: Boolean) : ChannelEvent
    data class Raid(val id: String, val channelId: String, val login: String, val name: String, val viewers: Int) : ChannelEvent
    /** The raiding viewers are being moved now. */
    data class RaidGo(val raid: Raid) : ChannelEvent
    data class RaidCancelled(val id: String) : ChannelEvent
    data class Vote(
        val prediction: Boolean, val id: String, val title: String, val status: String, val choices: List<VoteChoice>,
        val winner: String? = null, val leftMillis: Long? = null,
    ) : ChannelEvent {
        val open get() = status == "ACTIVE"
    }
}

private fun JsonObject.obj(key: String) = get(key) as? JsonObject
private fun JsonObject.str(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.whole(key: String) = (get(key) as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0 }
private fun JsonObject.label(key: String) = str(key)?.let { chatText(it).trim().take(200) }.orEmpty()

private fun parsed(text: String?): JsonObject? =
    try { text?.let(Json::parseToJsonElement) as? JsonObject } catch (_: IllegalArgumentException) { null }

/** The message inside a notification, or null for anything this app doesn't show. */
internal fun parseChannelEvent(message: JsonObject, wallClock: () -> Long = System::currentTimeMillis): ChannelEvent? {
    val type = message.str("type") ?: return null
    message.obj("data")?.obj("poll")?.let { return vote(it, false, wallClock) }
    message.obj("data")?.obj("event")?.takeIf { it["outcomes"] is JsonArray }?.let { return vote(it, true, wallClock) }
    return when {
        type.startsWith("viewcount") -> message.whole("viewers")?.let { ChannelEvent.Viewers(it.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()) }
        type.startsWith("stream-up") -> ChannelEvent.Online(true)
        type.startsWith("stream-down") -> ChannelEvent.Online(false)
        type.startsWith("broadcast_settings_update") ->
            ChannelEvent.Details(message.label("status"), message.whole("game_id")?.takeIf { it > 0 }?.toString().orEmpty(), message.label("game"))
        type.startsWith("raid_") -> {
            val raid = message.obj("raid") ?: return null
            val id = raid.str("id")?.takeIf { it.isNotBlank() } ?: return null
            if (type.startsWith("raid_cancel")) return ChannelEvent.RaidCancelled(id)
            val login = raid.str("target_login")?.takeIf(raidLogin::matches) ?: return null
            val channel = raid.str("target_id")?.takeIf(channelNumber::matches) ?: return null
            val found = ChannelEvent.Raid(id, channel, login, raid.label("target_display_name").ifBlank { login },
                (raid.whole("viewer_count") ?: 0).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            when {
                type.startsWith("raid_go") -> ChannelEvent.RaidGo(found)
                type.startsWith("raid_update") -> found
                else -> null
            }
        }
        else -> null
    }
}

private fun vote(source: JsonObject, prediction: Boolean, wallClock: () -> Long): ChannelEvent.Vote? {
    val id = source.str(if (prediction) "id" else "poll_id")?.takeIf { it.isNotBlank() } ?: return null
    val choices = (source[if (prediction) "outcomes" else "choices"] as? JsonArray).orEmpty().take(20).mapNotNull { element ->
        val choice = element as? JsonObject ?: return@mapNotNull null
        val title = choice.label("title").ifBlank { return@mapNotNull null }
        if (prediction) VoteChoice(choice.str("id").orEmpty(), title, choice.whole("total_points") ?: 0, choice.whole("total_users") ?: 0)
        else VoteChoice(choice.str("choice_id").orEmpty(), title, choice.obj("votes")?.whole("total") ?: 0)
    }
    val left = if (!prediction) source.whole("remaining_duration_milliseconds") else {
        val made = source.str("created_at")?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
        val window = source.whole("prediction_window_seconds")
        if (made == null || window == null) null else made + window.coerceAtMost(86_400) * 1000 - wallClock()
    }
    return ChannelEvent.Vote(prediction, id, source.label("title"), source.str("status").orEmpty(), choices,
        source.str("winning_outcome_id")?.takeIf { it.isNotBlank() }, left?.coerceIn(0, 86_400_000))
}

private fun shortId() = UUID.randomUUID().toString().replace("-", "").take(21)

private fun subscribeMessage(topic: String) = buildJsonObject {
    put("type", "subscribe")
    put("id", shortId())
    putJsonObject("subscribe") {
        put("id", shortId())
        put("type", "pubsub")
        putJsonObject("pubsub") { put("topic", topic) }
    }
    put("timestamp", Instant.now().truncatedTo(ChronoUnit.MILLIS).toString())
}.toString()

/**
 * Polls, predictions, raids and changes to the stream, without an account. These are extras, so a lost connection is
 * retried quietly for as long as the stream is open.
 */
internal fun channelEvents(
    channelId: String,
    connect: () -> IrcSocket = { JdkChatSocket(chatClient, hermesOrigin) },
    firstMillis: Long = 15_000L,
    retryMillis: Long = 1_000L,
): Flow<ChannelEvent> = channelFlow {
    if (!channelNumber.matches(channelId)) return@channelFlow
    val handled = LinkedHashSet<String>()
    var failures = 0
    while (isActive) {
        val since = System.nanoTime()
        var welcomed = false
        try {
            connect().use { socket ->
                // Twitch says how often it will be heard from; a little longer than that means the connection died.
                var silence = firstMillis
                while (true) {
                    val frame = withTimeoutOrNull(silence) { socket.frames.receive() } ?: throw IOException(tr("Events timed out"))
                    val message = parsed(frame) ?: continue
                    when (message.str("type")) {
                        "welcome" -> if (!welcomed) {
                            welcomed = true
                            message.obj("welcome")?.whole("keepaliveSec")?.takeIf { it in 1..600 }?.let { silence = it * 1000 + 5_000 }
                            for (topic in listOf("video-playback-by-id", "broadcast-settings-update", "raid", "polls", "predictions-channel-v1"))
                                socket.send(subscribeMessage("$topic.$channelId"))
                        }
                        "reconnect" -> throw IOException(tr("Events are moving"))
                        "notification" -> {
                            val id = message.str("id")
                            if (id != null && !handled.add(id)) continue
                            if (handled.size > 200) handled.remove(handled.first())
                            parsed(message.obj("notification")?.str("pubsub"))?.let { parseChannelEvent(it) }?.let { send(it) }
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            // A socket that closed itself also surfaces as a cancellation; only a cancelled flow may end here.
            ensureActive()
        } catch (_: ClosedReceiveChannelException) {
        } catch (_: Exception) {
        }
        ensureActive()
        failures = if (welcomed && System.nanoTime() - since > 60_000_000_000L) 1 else failures + 1
        delay(retryMillis * (1L shl (failures - 1).coerceIn(0, 6)))
    }
}.flowOn(Dispatchers.IO)

/** A raid, poll or prediction on screen. [endsAt] closes the voting and [until] takes the card away. */
internal data class ChannelCard<out T>(val item: T, val endsAt: Long?, val until: Long)

/**
 * One card, with the same rules as ThystTV for Android: a new event clears an earlier dismissal, a result can show
 * again after the viewer closed the vote, and results leave by themselves.
 */
@Stable
internal class ChannelCardSlot<T : Any>(private val clock: () -> Long) {
    var card by mutableStateOf<ChannelCard<T>?>(null)
        private set
    private var id: String? = null
    private var dismissed = false
    private var endsAt: Long? = null

    fun open(id: String, item: T, leftMillis: Long? = null) {
        renew(id, leftMillis)
        // Updates stop when an event ends while the connection is down, so even an open card has a last moment.
        if (!dismissed) card = ChannelCard(item, endsAt, maxOf(endsAt ?: 0, clock()) + LOST_MS)
    }

    fun result(id: String, item: T, reopen: Boolean, shownMillis: Long = RESULT_MS) {
        renew(id, null)
        if (reopen) dismissed = false
        if (!dismissed) card = ChannelCard(item, null, clock() + shownMillis)
    }

    private fun renew(id: String, leftMillis: Long?) {
        if (id == this.id) return
        this.id = id
        dismissed = false
        endsAt = leftMillis?.takeIf { it >= 1_000 }?.let { clock() + it }
    }

    fun isDismissed(id: String) = id == this.id && dismissed
    fun close() { dismissed = true; card = null }
    fun cancel(id: String) { if (id == this.id) close() }
    /** Not a dismissal: a later update about the same event may show it again. */
    fun expire(shown: ChannelCard<*>) { if (card === shown) card = null }

    companion object {
        const val RESULT_MS = 20_000L
        const val LOST_MS = 120_000L
    }
}

/** What is known about the channel being watched, kept up to date while its stream is open. */
@Stable
internal class ChannelNow(val clock: () -> Long = { System.nanoTime() / 1_000_000L }) {
    var viewers by mutableStateOf<Int?>(null)
        private set
    var details by mutableStateOf<ChannelEvent.Details?>(null)
        private set
    private var live by mutableStateOf(true)
    /** When the stream started, if it wasn't known before or the channel went live again. */
    var startedAt by mutableStateOf<Long?>(null)
    /** Counts the times the channel went live while this was open. */
    var returns by mutableIntStateOf(0)
        private set
    /** Set when a raid leaves, until the player has dealt with it. */
    var leaving by mutableStateOf<ChannelEvent.Raid?>(null)
    val raid = ChannelCardSlot<ChannelEvent.Raid>(clock)
    val poll = ChannelCardSlot<ChannelEvent.Vote>(clock)
    val prediction = ChannelCardSlot<ChannelEvent.Vote>(clock)

    fun apply(event: ChannelEvent) {
        when (event) {
            is ChannelEvent.Viewers -> viewers = event.count
            is ChannelEvent.Details -> details = event
            is ChannelEvent.Online -> {
                live = event.live
                if (live) returns++ else viewers = null
            }
            is ChannelEvent.Raid -> raid.open(event.id, event)
            is ChannelEvent.RaidCancelled -> raid.cancel(event.id)
            // Closing the raid card means staying here.
            is ChannelEvent.RaidGo -> if (!raid.isDismissed(event.raid.id)) {
                raid.result(event.raid.id, event.raid, reopen = false, shownMillis = 60_000)
                leaving = event.raid
            }
            is ChannelEvent.Vote -> {
                val slot = if (event.prediction) prediction else poll
                when (event.status) {
                    "ACTIVE" -> slot.open(event.id, event, event.leftMillis)
                    "COMPLETED", "TERMINATED", "LOCKED", "CANCEL_PENDING", "RESOLVE_PENDING" -> slot.result(event.id, event, reopen = true)
                    "CANCELED", "RESOLVED" -> slot.result(event.id, event, reopen = false)
                    else -> slot.cancel(event.id)
                }
            }
        }
    }

    /** [item] with whatever changed since it was listed. */
    fun current(item: HelixItem): HelixItem = item.copy(
        subtitle = details?.let { listOf(it.title, it.game).filter(String::isNotBlank).joinToString(" · ") }?.ifBlank { null } ?: item.subtitle,
        gameId = details?.gameId?.ifBlank { null } ?: item.gameId,
        gameName = details?.game?.ifBlank { null } ?: item.gameName,
        viewers = viewers ?: item.viewers,
        startedAt = if (live) startedAt ?: item.startedAt else null,
    )
}

internal fun ChannelEvent.Raid.target() = HelixItem(HelixKind.STREAM, channelId, name, broadcasterId = channelId, login = login, live = true)

internal fun countdown(leftMillis: Long): String = ((leftMillis + 999) / 1000).coerceAtLeast(0).let { "${it / 60}:${(it % 60).toString().padStart(2, '0')}" }

private val cardPaper @Composable get() = LocalLook.current.text
private val cardQuiet @Composable get() = LocalLook.current.quiet
private val cardMint @Composable get() = LocalLook.current.good

/** Raid, poll and prediction cards, shown above the chat. Voting stays on Twitch, which needs its own sign-in. */
@Composable
internal fun ChannelCards(now: ChannelNow, votes: Boolean, onRaid: (ChannelEvent.Raid) -> Unit, onVote: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Expiring(now.raid, now.clock) { card, _ ->
            CardFrame(tr("Raiding {0} with {1} viewers", card.item.name, number(card.item.viewers.toLong())), null, now.raid::close) {
                TButton(tr("Watch {0}", card.item.name), ButtonVariant.Primary, compact = true, description = tr("Go to the raided channel")) { onRaid(card.item) }
            }
        }
        if (votes) for (slot in listOf(now.poll, now.prediction)) Expiring(slot, now.clock) { card, time -> VoteCard(card, time, slot::close, onVote) }
    }
}

@Composable
private fun <T : Any> Expiring(slot: ChannelCardSlot<T>, clock: () -> Long, content: @Composable (ChannelCard<T>, Long) -> Unit) {
    val card = slot.card ?: return
    var time by remember(card.endsAt) { mutableLongStateOf(clock()) }
    LaunchedEffect(card) {
        delay(card.until - clock())
        slot.expire(card)
    }
    LaunchedEffect(card.endsAt) {
        val end = card.endsAt ?: return@LaunchedEffect
        while (time < end) {
            delay(((end - clock()) % 1000).coerceAtLeast(20))
            time = clock()
        }
    }
    if (card.until > time) content(card, time)
}

@Composable
private fun VoteCard(card: ChannelCard<ChannelEvent.Vote>, time: Long, onClose: () -> Unit, onVote: () -> Unit) {
    val vote = card.item
    val total = vote.choices.sumOf { it.amount }
    val most = vote.choices.maxOfOrNull { it.amount } ?: 0
    val status = when {
        vote.open -> card.endsAt?.let { countdown(it - time) }
        !vote.prediction -> tr("Poll ended")
        vote.status == "LOCKED" -> tr("Locked")
        vote.status == "RESOLVED" || vote.status == "RESOLVE_PENDING" -> tr("Result")
        else -> tr("Refunded")
    }
    CardFrame("${if (vote.prediction) tr("Prediction") else tr("Poll")}: ${vote.title}", status, onClose) {
        Column(Modifier.fillMaxWidth().heightIn(max = 150.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            for (choice in vote.choices) {
                val share = if (total > 0) choice.amount.toDouble() / total else 0.0
                val won = if (vote.prediction) vote.winner != null && vote.winner == choice.id && status == tr("Result")
                    else !vote.open && most > 0 && choice.amount == most
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        if (won) TIconGlyph(TIcon.Check, cardMint, size = 13.dp)
                        Text(choice.title, Modifier.weight(1f), color = if (won) cardMint else cardPaper, style = ThystType.bodySmall,
                            fontWeight = if (won) FontWeight.SemiBold else FontWeight.Normal, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text("${(share * 100).roundToInt()}%  " + if (vote.prediction) tr("{0} points · {1}", number(choice.amount), number(choice.people ?: 0)) else number(choice.amount),
                            Modifier.padding(start = 6.dp), color = cardQuiet, style = ThystType.caption, maxLines = 1)
                    }
                    LinearProgressIndicator({ share.toFloat() }, Modifier.fillMaxWidth().height(3.dp), color = if (won) cardMint else LocalLook.current.accent,
                        trackColor = LocalLook.current.controlHover, gapSize = 0.dp, drawStopIndicator = {})
                }
            }
        }
        if (vote.open) TButton(if (vote.prediction) tr("Predict on Twitch") else tr("Vote on Twitch"), ButtonVariant.Subtle, compact = true, description = tr("Open Twitch’s own chat for this channel"), onClick = onVote)
    }
}

@Composable
private fun CardFrame(title: String, status: String?, onClose: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().clip(ThystShape.lg).background(LocalLook.current.control.copy(alpha = .94f)).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, Modifier.weight(1f), color = cardPaper, style = ThystType.label, maxLines = 3, overflow = TextOverflow.Ellipsis)
            status?.let { Text(it, color = cardMint, style = ThystType.caption.copy(fontWeight = FontWeight.SemiBold)) }
            TIconButton(TIcon.Close, tr("Close this card"), size = 26.dp, iconSize = 13.dp, onClick = onClose)
        }
        content()
    }
}

private fun number(value: Long): String = NumberFormat.getIntegerInstance().format(value)
