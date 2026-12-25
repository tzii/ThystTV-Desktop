package thysttv

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.*
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Codec
import org.jetbrains.skia.Data
import java.net.URI

/** [overlay] emotes are drawn on top of the one before them, like a hat. */
@Immutable
internal data class ChatEmote(val url: String, val overlay: Boolean = false) {
    /** Twitch has a still and a moving picture of each emote under different addresses. */
    fun shownUrl(animated: Boolean) = if (animated) url.replace("/static/", "/default/") else url
}

/** Public emotes and badges for one channel. Names are matched against whole words in a message. */
@Immutable
internal data class ChatAssets(
    val emotes: Map<String, ChatEmote> = emptyMap(), val badges: Map<String, String> = emptyMap(),
    /** The channel's own 7TV emotes, which can change while it is live. They are part of [emotes] and win there. */
    val sevenTv: SevenTvSet? = null, private val others: Map<String, ChatEmote> = emotes,
    /** The channel's own emotes from the other services. */
    private val channel: Map<String, ChatEmote> = emptyMap(),
) {
    val channelEmotes: Map<String, ChatEmote> get() = channel + sevenTv?.emotes.orEmpty()
    fun with(set: SevenTvSet) = copy(emotes = others + set.emotes, sevenTv = set)
}

private val imageHosts = setOf("static-cdn.jtvnw.net", "cdn.7tv.app", "cdn.betterttv.net", "cdn.frankerfacez.com")

internal fun isChatImage(url: String): Boolean = url.length <= 512 && runCatching {
    URI(url).let { it.scheme == "https" && it.rawAuthority in imageHosts && it.rawQuery == null && it.rawFragment == null }
}.getOrDefault(false)

private fun JsonElement?.obj() = this as? JsonObject
private fun JsonElement?.list(): List<JsonElement> = (this as? JsonArray).orEmpty()
private fun JsonElement?.text() = (this as? JsonPrimitive)?.contentOrNull

/** An emote under a name that can be typed, if its image comes from a known place. */
internal fun chatEmote(name: String?, url: String?, overlay: Boolean = false): Pair<String, ChatEmote>? =
    if (name != null && url != null && name.length in 1..100 && name.none(Char::isWhitespace) && isChatImage(url)) name to ChatEmote(url, overlay) else null

/** BetterTTV doesn't say which emotes go on top of others; these are its own. */
private val betterTtvOverlays = setOf("IceCold", "SoSnowy", "SantaHat", "TopHat", "CandyCane", "ReinDeer", "cvHazmat", "cvMask")

internal fun betterTtvEmotes(root: JsonElement?): Map<String, ChatEmote> {
    val rows = if (root is JsonArray) root.list() else root.obj()?.get("sharedEmotes").list() + root.obj()?.get("channelEmotes").list()
    return rows.mapNotNull { row ->
        val name = row.obj()?.get("code").text()
        chatEmote(name, "https://cdn.betterttv.net/emote/${row.obj()?.get("id").text()}/2x.webp", name in betterTtvOverlays)
    }.toMap()
}

internal fun frankerFaceZEmotes(root: JsonElement?): Map<String, ChatEmote> = buildMap {
    val sets = root.obj()?.get("sets").obj() ?: return@buildMap
    // The global response also lists sets that only some users can send.
    val shown = root.obj()?.get("default_sets").list().mapNotNull { it.text() }.ifEmpty { sets.keys }
    for (key in shown) for (row in sets[key].obj()?.get("emoticons").list()) {
        val emote = row.obj() ?: continue
        val urls = emote["animated"].obj() ?: emote["urls"].obj() ?: continue
        val url = (urls["2"] ?: urls["1"]).text() ?: continue
        chatEmote(emote["name"].text(), if (url.startsWith("//")) "https:$url" else url)?.let { (name, image) -> put(name, image) }
    }
}

internal suspend fun publicJson(url: String): JsonElement? =
    webRequest(URI(url), limit = 12 * 1024 * 1024).takeIf { it.status == 200 }?.let { Json.parseToJsonElement(it.body) }

enum class EmoteService(val label: String) { SevenTv("7TV"), BetterTtv("BTTV"), FrankerFaceZ("FFZ") }

/** Load every source at once. One that fails or is slow only costs its own emotes. */
internal suspend fun loadChatAssets(
    channelId: String,
    services: Set<EmoteService>,
    get: suspend (String) -> JsonElement? = ::publicJson,
    badges: suspend (String) -> Map<String, String> = { TwitchGql().badges(it) },
): ChatAssets = coroutineScope {
    if (!Regex("[0-9]{1,20}").matches(channelId)) return@coroutineScope ChatAssets()
    fun <T> source(service: EmoteService? = null, load: suspend () -> T) = async(Dispatchers.Default) {
        try {
            if (service == null || service in services) withTimeoutOrNull(15_000) { load() } else null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }
    val everywhere = listOf(
        source(EmoteService.FrankerFaceZ) { frankerFaceZEmotes(get("https://api.frankerfacez.com/v1/set/global")) },
        source(EmoteService.BetterTtv) { betterTtvEmotes(get("https://api.betterttv.net/3/cached/emotes/global")) },
        source(EmoteService.SevenTv) { sevenTvEmotes(get("https://7tv.io/v3/emote-sets/global")) },
    )
    val here = listOf(
        source(EmoteService.FrankerFaceZ) { frankerFaceZEmotes(get("https://api.frankerfacez.com/v1/room/id/$channelId")) },
        source(EmoteService.BetterTtv) { betterTtvEmotes(get("https://api.betterttv.net/3/cached/users/twitch/$channelId")) },
    )
    val sevenTv = source(EmoteService.SevenTv) { sevenTvChannel(channelId, get) }
    val shown = source { badges(channelId) }
    // Channel sets come last, so they replace a global emote with the same name.
    fun List<Map<String, ChatEmote>?>.merged() = buildMap { for (found in this@merged) if (found != null) putAll(found) }
    val channel = here.awaitAll().merged()
    val everything = everywhere.awaitAll().merged() + channel
    val others = ChatAssets(everything, shown.await().orEmpty(), others = everything, channel = channel)
    sevenTv.await()?.let(others::with) ?: others
}

/** Add third-party emotes to the words Twitch hasn't already marked. */
internal fun withThirdPartyEmotes(text: String, native: List<ChatEmoteSpan>, emotes: Map<String, ChatEmote>): List<ChatEmoteSpan> {
    if (emotes.isEmpty()) return native
    val result = native.toMutableList()
    var start = 0
    while (start < text.length && result.size < MAX_LINE_EMOTES) {
        if (text[start].isWhitespace()) {
            start++
            continue
        }
        var end = start
        while (end < text.length && !text[end].isWhitespace()) end++
        val emote = emotes[text.substring(start, end)]
        if (emote != null && native.none { it.start < end && start < it.end }) result += ChatEmoteSpan(start, end, emote.url, emote.url, emote.overlay)
        start = end
    }
    return if (result.size == native.size) native else result.sortedBy { it.start }
}

/** Decoded frames with their end times. A still image has one frame. */
internal class ChatImage(val frames: List<ImageBitmap>, private val ends: IntArray) {
    val animated get() = frames.size > 1
    val ratio = frames[0].width.toFloat() / frames[0].height
    val bytes = frames.sumOf { it.width.toLong() * it.height * 4 }

    fun frameAt(millis: Long): ImageBitmap {
        if (!animated) return frames[0]
        val index = ends.binarySearch((millis % ends.last()).toInt() + 1)
        return frames[if (index >= 0) index else -index - 1]
    }
}

internal object ChatImages {
    private const val MAX_BYTES = 2 * 1024 * 1024
    private const val ONE_IMAGE = 6L * 1024 * 1024
    private const val ALL_IMAGES = 96L * 1024 * 1024
    private val slots = Semaphore(6)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val loading = HashMap<String, Deferred<ChatImage?>>()
    private val cache = LinkedHashMap<String, ChatImage>(256, .75f, true)
    private val failed = HashMap<String, Long>()
    private const val RETRY_NANOS = 60_000_000_000L
    private var cached = 0L

    fun cached(url: String): ChatImage? = synchronized(cache) { cache[url] }

    suspend fun load(url: String): ChatImage? {
        if (!isChatImage(url)) return null
        val job = synchronized(cache) {
            if (cache.containsKey(url)) return cache[url]
            failed[url]?.let { if (System.nanoTime() - it < RETRY_NANOS) return null }
            loading.getOrPut(url) { scope.async { fetch(url) } }
        }
        return job.await()
    }

    private suspend fun fetch(url: String): ChatImage? {
        val image = try {
            slots.withPermit { webBytes(URI(url), MAX_BYTES)?.let(::decode) }
        } catch (_: Exception) {
            null
        }
        synchronized(cache) {
            loading.remove(url)
            if (image == null) {
                // Remember a failure for a while, so one missing image isn't requested for every message.
                if (failed.size > 2_000) failed.clear()
                failed[url] = System.nanoTime()
                return null
            }
            failed.remove(url)
            cache[url] = image
            cached += image.bytes
            val oldest = cache.entries.iterator()
            while ((cached > ALL_IMAGES || cache.size > 2_000) && oldest.hasNext()) {
                cached -= oldest.next().value.bytes
                oldest.remove()
            }
        }
        return image
    }

    internal fun decode(bytes: ByteArray): ChatImage? = Data.makeFromBytes(bytes).use { data ->
        Codec.makeFromData(data).use { codec ->
            if (codec.width !in 1..512 || codec.height !in 1..512) return null
            val size = codec.width.toLong() * codec.height * 4
            // Very long animations keep their first frames instead of using unbounded memory.
            val count = codec.frameCount.coerceAtLeast(1).coerceAtMost((ONE_IMAGE / size).toInt().coerceAtLeast(1))
            val infos = if (count > 1) codec.framesInfo else emptyArray()
            val frames = ArrayList<Bitmap>(count)
            val ends = IntArray(count)
            var clock = 0
            for (index in 0 until count) {
                val bitmap = Bitmap()
                // Most frames only hold what changed. Without the frame below it, each would be drawn again from the first one on.
                val below = infos.getOrNull(index)?.requiredFrame ?: -1
                val pixels = if (below in 0 until index) frames[below].readPixels() else null
                if (pixels != null) {
                    bitmap.installPixels(codec.imageInfo, pixels, codec.imageInfo.minRowBytes)
                    codec.readPixels(bitmap, index, below)
                } else {
                    bitmap.allocPixels(codec.imageInfo)
                    codec.readPixels(bitmap, index)
                }
                bitmap.setImmutable()
                frames += bitmap
                // Browsers show frames of 10 ms or less for 100 ms.
                clock += (if (count > 1) infos[index].duration else 100).let { if (it <= 10) 100 else it }
                ends[index] = clock
            }
            ChatImage(frames.map { it.asComposeImageBitmap() }, ends)
        }
    }
}
