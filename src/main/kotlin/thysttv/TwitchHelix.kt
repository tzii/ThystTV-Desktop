package thysttv

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Instant
import javax.net.ssl.HttpsURLConnection

internal enum class HelixKind { STREAM, GAME, CHANNEL, VIDEO, CLIP }

internal data class HelixItem(
    val kind: HelixKind,
    val id: String,
    val title: String,
    val subtitle: String = "",
    val broadcasterId: String = "",
    val login: String = "",
    val viewers: Int? = null,
    val thumbnail: String = "",
    val live: Boolean = false,
    val url: String? = null,
    val archiveStreamId: String? = null,
    val vodDurationMillis: Long? = null,
    val gameId: String = "",
    val gameName: String = "",
    /** Where a clip was taken from, so its recorded chat can be shown. */
    val sourceVodId: String = "",
    val sourceOffsetMillis: Long = 0,
    /** When the stream started, or the video or clip was made. */
    val startedAt: Long? = null,
    /** When Twitch deletes this recording. */
    val expiresAt: Long? = null,
)

/** Only safe, local messages cross into the UI, never URLs, error bodies or credentials. */
internal class HelixException(message: String, val status: Int? = null) : Exception(message)

internal class HelixReply(val status: Int, val body: String = "")

private const val HELIX_MAX_PAGE_BYTES = 2 * 1024 * 1024
private val numericId = Regex("[0-9]{1,20}")
private val validLogin = Regex("[A-Za-z0-9_]{1,25}")

private fun invalidHelix(): Nothing = throw HelixException(tr("Twitch returned an unreadable response. Try again."))
private fun httpError(status: Int) = HelixException(
    when (status) {
        401 -> tr("Your Twitch session is no longer valid. Sign in again.")
        403 -> tr("Twitch denied access. Check this account’s permissions.")
        429 -> tr("Twitch’s request limit was reached. Wait a minute before retrying.")
        in 500..599 -> tr("Twitch is temporarily unavailable. Try again shortly.")
        else -> tr("Twitch couldn’t complete the request. Try again.")
    },
    status
)

private suspend fun helixGet(uri: URI, clientId: String, accessToken: String): HelixReply =
    runInterruptible(Dispatchers.IO) {
        val connection = uri.toURL().openConnection() as HttpsURLConnection
        try {
            // A redirect must never forward these headers outside api.twitch.tv.
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 8_000
            connection.readTimeout = 12_000
            connection.setRequestProperty("Client-Id", clientId)
            connection.setRequestProperty("Authorization", "Bearer $accessToken")
            connection.setRequestProperty("Accept", "application/json")
            val status = connection.responseCode
            if (status != 200) HelixReply(status)
            else {
                if (connection.contentLengthLong > HELIX_MAX_PAGE_BYTES) invalidHelix()
                val bytes = connection.inputStream.use { it.readNBytes(HELIX_MAX_PAGE_BYTES + 1) }
                if (bytes.size > HELIX_MAX_PAGE_BYTES) invalidHelix()
                HelixReply(status, bytes.toString(UTF_8))
            }
        } finally {
            connection.disconnect()
        }
    }

internal class TwitchEmote(val name: String, val emote: ChatEmote, val ownerId: String)

private const val MAX_EMOTE_PAGES = 40
/** Of 100. Twitch lets an account follow 2,000 channels, and some older ones follow more. */
private const val MAX_FOLLOW_PAGES = 40

/**
 * What only the account can see, read through Twitch's documented API. Everything public comes from [TwitchGql].
 * See https://dev.twitch.tv/docs/api/reference/
 */
internal class TwitchHelix(
    private val clientId: String,
    private val accessToken: String,
    private val userId: String,
    private val transport: suspend (URI, String, String) -> HelixReply = ::helixGet,
) {
    init {
        require(numericId.matches(userId) && clientId.isNotBlank() && accessToken.isNotBlank() &&
            clientId.all { it in '!'..'~' } && accessToken.all { it in '!'..'~' }) {
            tr("A validated Twitch account is required.")
        }
    }

    suspend fun following() = pages("streams/followed", mapOf("user_id" to userId), maxPages = MAX_FOLLOW_PAGES, parse = ::stream)

    suspend fun followedChannels() = pages("channels/followed", mapOf("user_id" to userId), maxPages = MAX_FOLLOW_PAGES, parse = ::channel)

    /** A manual check only; associate a public archive by exact stream and broadcaster IDs. */
    suspend fun liveArchive(selection: HelixItem): TwitchLiveArchive? {
        if (!selection.live || selection.kind !in setOf(HelixKind.STREAM, HelixKind.CHANNEL) ||
            !numericId.matches(selection.broadcasterId) || !validLogin.matches(selection.login)) return null
        val owner = selection.broadcasterId
        val selectedStreamId = if (selection.kind == HelixKind.STREAM) {
            selection.id.takeIf(numericId::matches) ?: return null
        } else null
        suspend fun activeStream() = pages("streams", mapOf("user_id" to owner), first = 1,
            maxPages = 1, parse = ::stream).singleOrNull()
        fun isSelectedOwner(stream: HelixItem) =
            stream.broadcasterId == owner && stream.login.equals(selection.login, ignoreCase = true)
        val before = activeStream()
        if (before != null && (!isSelectedOwner(before) || selectedStreamId != null && before.id != selectedStreamId)) return null
        // Only a card with the exact stream ID can resolve a just-published archive while offline.
        val streamId = selectedStreamId ?: before?.id ?: return null
        val archive = pages("videos", mapOf("user_id" to owner, "sort" to "time", "type" to "archive"),
            first = 8, maxPages = 1, parse = ::video).mapNotNull { item ->
            if (item.broadcasterId != owner || item.archiveStreamId != streamId) null
            else TwitchLiveArchive(item, streamId, item.vodDurationMillis ?: 0L)
        }.maxByOrNull { it.durationMillis } ?: return null
        // A newly started stream means this archive would replace the wrong broadcast.
        val after = activeStream()
        return archive.takeIf { after == null || isSelectedOwner(after) && after.id == streamId }
    }

    /** Emotes this account can send in [channelId]. Without [own] only Twitch's emotes for everyone, which any sign-in may read. */
    suspend fun emotes(channelId: String, own: Boolean): List<TwitchEmote> = withTimeoutOrNull(35_000) {
        val query = if (own) mutableMapOf("user_id" to userId, "broadcaster_id" to checkedId(channelId)) else mutableMapOf()
        val found = LinkedHashMap<String, TwitchEmote>()
        for (page in 1..MAX_EMOTE_PAGES) {
            val (rows, cursor) = page(if (own) "chat/emotes/user" else "chat/emotes/global", query)
            for (row in rows) {
                val emote = row as? JsonObject ?: continue
                // The old smileys have search patterns for names, and nobody looks those up.
                val (name, picture) = chatEmote(emote.str("name")?.takeIf { '\\' !in it }, emote.str("id")?.let(::chatEmoteUrl)) ?: continue
                found.putIfAbsent(name, TwitchEmote(name, picture, emote.id("owner_id").orEmpty()))
            }
            query["after"] = cursor?.takeIf { it != query["after"] } ?: break
        }
        found.values.toList()
    } ?: throw HelixException(tr("Twitch took too long to respond. Try again."))

    /** Whether this account is a moderator of the channel. */
    suspend fun moderates(channelId: String): Boolean {
        val query = mutableMapOf("user_id" to userId, "first" to "100")
        repeat(20) {
            val (rows, cursor) = page("moderation/channels", query)
            if (rows.any { (it as? JsonObject)?.id("broadcaster_id") == checkedId(channelId) }) return true
            query["after"] = cursor?.takeIf { it != query["after"] } ?: return false
        }
        return false
    }

    private fun checkedId(value: String): String {
        if (!numericId.matches(value)) throw HelixException(tr("Choose a valid Twitch channel or category."))
        return value
    }

    /** One answer: its rows and where the next page starts. */
    private suspend fun page(path: String, query: Map<String, String>): Pair<JsonArray, String?> {
        currentCoroutineContext().ensureActive()
        val encoded = query.entries.joinToString("&") { (k, v) ->
            "$k=" + URLEncoder.encode(v, UTF_8).replace("+", "%20")
        }
        val uri = URI.create("https://api.twitch.tv/helix/$path" + if (encoded.isEmpty()) "" else "?$encoded")
        val response = try {
            transport(uri, clientId, accessToken)
        } catch (e: CancellationException) {
            throw e
        } catch (e: HelixException) {
            throw e
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            throw HelixException(tr("Couldn’t reach Twitch. Check your connection and retry."))
        }
        currentCoroutineContext().ensureActive()
        if (response.status != 200) throw httpError(response.status)
        if (response.body.length > HELIX_MAX_PAGE_BYTES) invalidHelix()
        val root = try {
            Json.parseToJsonElement(response.body) as? JsonObject ?: invalidHelix()
        } catch (_: IllegalArgumentException) {
            invalidHelix()
        }
        return (root["data"] as? JsonArray ?: invalidHelix()) to
            (root["pagination"] as? JsonObject)?.str("cursor")?.takeIf { it.isNotBlank() && it.length <= 2048 }
    }

    private suspend fun pages(
        path: String,
        params: Map<String, String>,
        first: Int = 100,
        maxPages: Int = 3,
        parse: (JsonObject) -> HelixItem?,
    ): List<HelixItem> = withTimeoutOrNull(35_000) {
        val items = linkedMapOf<String, HelixItem>()
        val seen = mutableSetOf<String>()
        val query = params.toMutableMap().apply { put("first", first.toString()) }
        for (page in 1..maxPages) {
            val (rows, cursor) = page(path, query)
            if (rows.size > first) invalidHelix()
            for (row in rows) {
                val item = parse(row as? JsonObject ?: continue) ?: continue
                // Lists can shift underneath pagination (especially livestreams).
                items.putIfAbsent(item.id, item)
            }
            if (cursor == null || !seen.add(cursor)) break
            query["after"] = cursor
        }
        items.values.toList()
    } ?: throw HelixException(tr("Twitch took too long to respond. Try again."))

    private fun stream(row: JsonObject): HelixItem? {
        val id = row.id("id") ?: return null
        val user = row.id("user_id") ?: return null
        val login = row.login("user_login") ?: return null
        val url = TwitchLink.parse(login)?.url ?: return null
        return HelixItem(
            HelixKind.STREAM, id, row.label("user_name").ifBlank { login },
            details(row.label("game_name"), row.label("title")),
            user, login, row.count("viewer_count"), row.thumbnail(), live = true, url = url,
            gameId = row.id("game_id").orEmpty(), gameName = row.label("game_name"), startedAt = row.time("started_at")
        )
    }

    private fun channel(row: JsonObject): HelixItem? {
        val user = row.id("broadcaster_id") ?: return null
        val login = row.login("broadcaster_login") ?: return null
        val url = TwitchLink.parse(login)?.url ?: return null
        return HelixItem(HelixKind.CHANNEL, user, row.label("broadcaster_name").ifBlank { login }, "@$login", user, login, url = url)
    }

    private fun video(row: JsonObject): HelixItem? {
        val id = row.id("id") ?: return null
        val user = row.id("user_id") ?: return null
        val login = row.login("user_login") ?: return null
        return HelixItem(
            HelixKind.VIDEO, id, row.label("title").ifBlank { tr("Video {0}", id) },
            details(row.label("user_name").ifBlank { login }, row.label("created_at").take(10)),
            user, login, thumbnail = row.thumbnail(), url = "https://www.twitch.tv/videos/$id",
            archiveStreamId = row.id("stream_id").takeIf { row.str("type") == "archive" && row.str("viewable") == "public" },
            vodDurationMillis = parseTwitchVodDuration(row.str("duration")), startedAt = row.time("created_at"),
        )
    }
}

private fun details(vararg labels: String) = labels.filter { it.isNotBlank() }.joinToString(" · ")
private fun JsonObject.primitive(key: String) = get(key) as? JsonPrimitive
private fun JsonObject.str(key: String) = primitive(key)?.takeIf { it.isString }?.contentOrNull
private fun JsonObject.label(key: String) = str(key).orEmpty().take(500).filterNot(Char::isISOControl).trim()
private fun JsonObject.id(key: String) = str(key)?.takeIf(numericId::matches)
private fun JsonObject.login(key: String) = str(key)?.takeIf(validLogin::matches)?.lowercase()
private fun JsonObject.time(key: String) = str(key)?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
private fun JsonObject.count(key: String) = primitive(key)?.intOrNull?.takeIf { it >= 0 }

private fun JsonObject.thumbnail(): String {
    val raw = str("thumbnail_url") ?: return ""
    if (raw.length !in 1..2048) return ""
    val value = raw.replace("%{width}", "320").replace("%{height}", "180")
        .replace("{width}", "320").replace("{height}", "180")
    val uri = try { URI.create(value) } catch (_: IllegalArgumentException) { return "" }
    val host = uri.host?.lowercase() ?: return ""
    if (uri.scheme != "https" || uri.rawAuthority != host || uri.rawQuery != null || uri.rawFragment != null ||
        !(host.endsWith(".ttvnw.net") || host.endsWith(".jtvnw.net") || host.endsWith(".twitchcdn.net"))) return ""
    return value
}
