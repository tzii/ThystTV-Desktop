package thysttv

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.IOException
import java.net.URI

private val sevenTvId = Regex("[A-Za-z0-9]{1,40}")
private val twitchId = Regex("[0-9]{1,20}")

private fun JsonElement?.at(key: String) = (this as? JsonObject)?.get(key)
private fun JsonElement?.rows(): List<JsonElement> = (this as? JsonArray).orEmpty()
private fun JsonElement?.text() = (this as? JsonPrimitive)?.contentOrNull
private fun JsonElement?.id() = text()?.takeIf(sevenTvId::matches)

/** One entry of an emote set, under the name the channel gave it. */
private fun sevenTvEmote(entry: JsonElement?): Pair<String, ChatEmote>? {
    val host = entry.at("data").at("host") ?: return null
    val files = host.at("files").rows().mapNotNull { it.at("name").text() }
    val file = if (files.isEmpty()) "2x.webp" else listOf("2x.webp", "1x.webp", "3x.webp", "4x.webp").firstOrNull { it in files } ?: return null
    val overlay = ((entry.at("flags") as? JsonPrimitive)?.intOrNull ?: 0) and 1 != 0
    return chatEmote(entry.at("name").text(), "https:${host.at("url").text()}/$file", overlay)
}

internal fun sevenTvEmotes(root: JsonElement?): Map<String, ChatEmote> =
    (root.at("emote_set").takeIf { it is JsonObject } ?: root).at("emotes").rows().mapNotNull(::sevenTvEmote).toMap()

/** The emotes a channel chose on 7TV. [owner] is the channel's 7TV account. */
@Immutable
internal data class SevenTvSet(val id: String, val owner: String?, val emotes: Map<String, ChatEmote>)

internal suspend fun sevenTvChannel(channelId: String, get: suspend (String) -> JsonElement?): SevenTvSet? {
    val user = get("https://7tv.io/v3/users/twitch/$channelId")
    val id = user.at("emote_set").at("id").id() ?: user.at("emote_set_id").id() ?: return null
    // 7TV can name a channel's set without including its emotes.
    val emotes = sevenTvEmotes(user).ifEmpty { sevenTvEmotes(get("https://7tv.io/v3/emote-sets/$id")) }
    return SevenTvSet(id, user.at("user").at("id").id(), emotes)
}

/** What an "emote_set.update" event does to a set: emotes can be added, removed or renamed. */
internal fun sevenTvChange(emotes: Map<String, ChatEmote>, body: JsonElement?): Map<String, ChatEmote> {
    fun entries(list: String, value: String) = body.at(list).rows().filter { it.at("key").text() == "emotes" }.map { it.at(value) }
    val gone = (entries("pulled", "old_value") + entries("updated", "old_value")).mapNotNull { it.at("name").text() }
    val new = (entries("pushed", "value") + entries("updated", "value")).mapNotNull(::sevenTvEmote)
    return emotes - gone.toSet() + new
}

/** Keeps a channel's 7TV emotes current while it is being watched. Emits the whole set after every change. */
internal fun sevenTvUpdates(
    channelId: String,
    first: SevenTvSet,
    connect: () -> IrcSocket = { JdkChatSocket(chatClient, URI("wss://events.7tv.io/v3")) },
    get: suspend (String) -> JsonElement? = ::publicJson,
    retryMillis: Long = 5_000,
): Flow<SevenTvSet> = flow {
    var set = first
    var failures = 0
    var missed = false
    while (true) {
        val since = System.nanoTime()
        try {
            connect().use { socket ->
                // The server names its heartbeat interval when the connection opens. Three missed ones mean it is gone.
                var silence = 60_000L
                fun subscribe(type: String, id: String) = socket.send(buildJsonObject {
                    put("op", SUBSCRIBE)
                    putJsonObject("d") { put("type", type); putJsonObject("condition") { put("object_id", id) } }
                }.toString())
                while (true) {
                    val frame = withTimeoutOrNull(silence) { socket.frames.receiveCatching().getOrNull() } ?: throw IOException("Disconnected")
                    val message = try { Json.parseToJsonElement(frame) } catch (_: IllegalArgumentException) { continue }
                    val data = message.at("d")
                    when ((message.at("op") as? JsonPrimitive)?.intOrNull) {
                        HELLO -> {
                            (data.at("heartbeat_interval") as? JsonPrimitive)?.longOrNull?.let { silence = it.coerceIn(5_000, 120_000) * 3 }
                            if (missed) {
                                // Something may have changed while the connection was down.
                                sevenTvChannel(channelId, get)?.let { missed = false; if (it != set) { set = it; emit(set) } }
                            }
                            subscribe("emote_set.update", set.id)
                            set.owner?.let { subscribe("user.update", it) }
                        }
                        DISPATCH -> when (data.at("type").text()) {
                            "emote_set.update" -> if (data.at("body").at("id").text() == set.id) {
                                val emotes = sevenTvChange(set.emotes, data.at("body"))
                                if (emotes != set.emotes) { set = set.copy(emotes = emotes); emit(set) }
                            }
                            // The channel may have switched to another set.
                            "user.update" -> sevenTvChannel(channelId, get)?.let {
                                if (it.id != set.id) { set = it; subscribe("emote_set.update", it.id); emit(set) }
                            }
                        }
                        RECONNECT, CLOSING -> throw IOException("Asked to reconnect")
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            missed = true
            // Only a connection that lasted counts as working, so a server that hangs up after its greeting isn't asked all the time.
            if (System.nanoTime() - since > 60_000_000_000) failures = 0
            delay(retryMillis * (1L shl failures.coerceAtMost(6)))
            failures++
        }
    }
}.flowOn(Dispatchers.IO)

private const val DISPATCH = 0
private const val HELLO = 1
private const val RECONNECT = 4
private const val CLOSING = 7
private const val SUBSCRIBE = 35

internal sealed interface PaintLayer {
    data class Solid(val color: Color) : PaintLayer
    /** [stops] are in order, from 0 to 1. [angle] is as in CSS: 0 points up and 90 to the right. */
    data class Linear(val angle: Float, val repeating: Boolean, val stops: List<Pair<Float, Color>>) : PaintLayer
    data class Radial(val circle: Boolean, val repeating: Boolean, val stops: List<Pair<Float, Color>>) : PaintLayer
    data class Picture(val url: String) : PaintLayer
}

internal data class PaintShadow(val offset: Offset, val blur: Float, val color: Color)

/** The colors 7TV shows a name in. */
@Immutable
internal data class NamePaint(val layers: List<PaintLayer>, val shadows: List<PaintShadow>)

@Immutable
internal data class SevenTvStyle(val paint: NamePaint?, val badge: String?, val emotes: Map<String, ChatEmote>)

private fun rgba(value: String?): Color? =
    value?.takeIf { Regex("#[0-9A-Fa-f]{8}").matches(it) }?.drop(1)?.toLong(16)?.let { Color((it ushr 8 or (it and 0xFF shl 24)).toInt()) }

private fun JsonElement?.number(limit: Float) = (this as? JsonPrimitive)?.floatOrNull?.takeIf { it.isFinite() }?.coerceIn(-limit, limit) ?: 0f

internal fun namePaint(root: JsonElement?): NamePaint? {
    val paint = root.at("id").id() ?: return null
    val layers = root.at("data").at("layers").rows().take(8).mapNotNull { layer ->
        val type = layer.at("ty")
        val repeating = (type.at("repeating") as? JsonPrimitive)?.booleanOrNull == true
        var last = 0f
        // As in CSS, a stop never lies before the one listed above it.
        val stops = type.at("stops").rows().take(40).mapNotNull { stop ->
            rgba(stop.at("color").at("hex").text())?.let { color -> last = maxOf(last, stop.at("at").number(1f)); last to color }
        }
        when (type.at("__typename").text()) {
            "PaintLayerTypeSingleColor" -> rgba(type.at("color").at("hex").text())?.let(PaintLayer::Solid)
            "PaintLayerTypeLinearGradient" -> if (stops.isEmpty()) null else PaintLayer.Linear(type.at("angle").number(3600f), repeating, stops)
            "PaintLayerTypeRadialGradient" -> if (stops.isEmpty()) null else PaintLayer.Radial(type.at("shape").text() != "ELLIPSE", repeating, stops)
            "PaintLayerTypeImage" -> layer.at("id").id()?.let { PaintLayer.Picture("https://cdn.7tv.app/paint/$paint/layer/$it/1x.webp") }
            else -> null
        }
    }
    val shadows = root.at("data").at("shadows").rows().take(6).mapNotNull { shadow ->
        rgba(shadow.at("color").at("hex").text())?.let { PaintShadow(Offset(shadow.at("offsetX").number(12f), shadow.at("offsetY").number(12f)), shadow.at("blur").number(12f).coerceAtLeast(0f), it) }
    }
    return if (layers.isEmpty()) null else NamePaint(layers, shadows)
}

/**
 * Name paints, badges and personal emotes of the people in chat. 7TV is asked once for each person, many at a time.
 * It gets the Twitch user numbers of people whose messages are shown, and the viewer’s own when they can write in that chat.
 */
internal class SevenTvPeople(
    private val scope: CoroutineScope,
    private val post: suspend (String) -> JsonElement? = { body ->
        webRequest(URI("https://7tv.io/v4/gql"), body = body, limit = 4 shl 20).takeIf { it.status == 200 }?.let { Json.parseToJsonElement(it.body) }
    },
    private val gapMillis: Long = 1_500,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val styles = mutableStateMapOf<String, SevenTvStyle>()
    private val paints = HashMap<String, NamePaint?>() // Only used by work(), which never runs twice at once.
    private val askAgain = LinkedHashMap<String, Long>()
    private val waiting = LinkedHashSet<String>()
    private var working = false

    /** Reading this in a composable also shows the style once it arrives. */
    operator fun get(userId: String): SevenTvStyle? = styles[userId]

    fun seen(userIds: Collection<String>) = synchronized(waiting) {
        for (id in userIds) if (twitchId.matches(id) && (askAgain[id] ?: Long.MIN_VALUE) <= clock()) {
            askAgain.remove(id) // Back in at the end, so the people seen longest ago are forgotten first.
            askAgain[id] = clock() + FRESH
            waiting += id
        }
        if (waiting.isEmpty() || working) return@synchronized
        working = true
        scope.launch { work() }
    }

    private suspend fun work() {
        while (true) {
            val batch = synchronized(waiting) {
                // In a very busy chat the newest people are the ones still on screen.
                while (waiting.size > MAX_WAITING) waiting.first().let { waiting.remove(it); askAgain.remove(it) }
                waiting.take(BATCH).also { waiting.removeAll(it.toSet()); if (it.isEmpty()) working = false }
            }
            if (batch.isEmpty()) return
            val found = ask(people(batch), "users")
            val wanted = found?.values.orEmpty().mapNotNull { it.at("style").at("activePaintId").id() }.distinct()
            if (paints.size > MAX_KNOWN) paints.clear()
            for (ids in wanted.filter { it !in paints }.chunked(PAINTS)) {
                delay(gapMillis)
                ask(paints(ids), "paints")?.let { answer -> for (id in ids) paints[id] = namePaint(answer["p$id"]) }
            }
            val forgotten = mutableListOf<String>()
            synchronized(waiting) {
                for (id in batch) if (found == null || found["u$id"].at("style").at("activePaintId").id().let { it != null && it !in paints }) askAgain[id] = clock() + AFTER_FAILURE
                while (askAgain.size > MAX_KNOWN) forgotten += askAgain.keys.first().also(askAgain::remove)
            }
            Snapshot.withMutableSnapshot {
                if (found != null) for (id in batch) style(found["u$id"])?.let { styles[id] = it } ?: styles.remove(id)
                forgotten.forEach(styles::remove)
            }
            delay(gapMillis)
        }
    }

    private suspend fun ask(body: String, part: String): JsonObject? =
        try { post(body).at("data").at(part) as? JsonObject } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    private fun style(user: JsonElement?): SevenTvStyle? {
        val paint = paints[user.at("style").at("activePaintId").id()]
        val badge = user.at("style").at("activeBadgeId").id()?.let { "https://cdn.7tv.app/badge/$it/2x.webp" }
        val emotes = user.at("personalEmoteSet").at("emotes").at("items").rows().mapNotNull { item ->
            val id = item.at("emote").at("id").id() ?: return@mapNotNull null
            chatEmote(item.at("alias").text(), "https://cdn.7tv.app/emote/$id/2x.webp", (item.at("flags").at("zeroWidth") as? JsonPrimitive)?.booleanOrNull == true)
        }.toMap()
        return if (paint == null && badge == null && emotes.isEmpty()) null else SevenTvStyle(paint, badge, emotes)
    }

    companion object {
        // 7TV turns down bigger questions as too complex, at 30 to 35 people.
        private const val BATCH = 25
        private const val PAINTS = 10
        private const val MAX_WAITING = 200
        private const val MAX_KNOWN = 5_000
        private const val FRESH = 30 * 60_000L
        private const val AFTER_FAILURE = 2 * 60_000L

        /** Shared, so switching between channels doesn't ask for the same people again. */
        val shared by lazy { SevenTvPeople(CoroutineScope(SupervisorJob() + Dispatchers.Default)) }

        private const val PERSON = "{ style { activeBadgeId activePaintId } " +
            "personalEmoteSet { emotes(page: 1, perPage: 100) { items { alias flags { zeroWidth } emote { id } } } } }"
        private const val PAINT = "{ id data { " +
            "layers { id ty { __typename " +
            "... on PaintLayerTypeSingleColor { color { hex } } " +
            "... on PaintLayerTypeLinearGradient { angle repeating stops { at color { hex } } } " +
            "... on PaintLayerTypeRadialGradient { shape repeating stops { at color { hex } } } } } " +
            "shadows { offsetX offsetY blur color { hex } } } }"

        private fun people(ids: List<String>) =
            query(ids.joinToString(" ", "{ users { ", " } } fragment P on User $PERSON") { "u$it: userByConnection(platform: TWITCH, platformId: \"$it\") { ...P }" })
        private fun paints(ids: List<String>) =
            query(ids.joinToString(" ", "{ paints { ", " } } fragment P on Paint $PAINT") { "p$it: paint(id: \"$it\") { ...P }" })
        private fun query(text: String): String = buildJsonObject { put("query", text) }.toString()
    }
}
