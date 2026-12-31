package thysttv

import kotlinx.serialization.json.*
import java.nio.file.Path

/** Streams chosen by category, language and tags, kept under a [name]. */
internal data class SavedFilter(val name: String, val game: HelixItem?, val options: BrowseOptions) {
    val page get() = CatalogPage(if (game == null) TwitchSection.Popular else TwitchSection.Streams, game?.id.orEmpty(),
        game?.title ?: TwitchSection.Popular.label, options, game)
}

/** Channels followed, videos saved and recent history kept on this computer, with or without an account. */
internal data class TwitchShelf(
    val follows: List<HelixItem> = emptyList(),
    val saved: List<HelixItem> = emptyList(),
    val history: List<HelixItem> = emptyList(),
    /** Categories followed. Twitch lists an account's own only to its own apps. */
    val games: List<HelixItem> = emptyList(),
    val searches: List<String> = emptyList(),
    val filters: List<SavedFilter> = emptyList(),
    /** Channels whose streams aren't announced, by id. */
    val quiet: Set<String> = emptySet(),
    /** Channels of which every stream is recorded. */
    val recorded: List<HelixItem> = emptyList(),
    /** Planned streams to be reminded of. */
    val reminders: List<PlannedStream> = emptyList(),
    /** Channels shown first and large on Following, by id, in the order they were added. */
    val favorites: Set<String> = emptySet(),
    /** Only channels with a time limit need an entry. */
    val recordingLimits: Map<String, RecordingLimit> = emptyMap(),
) {
    fun isFollowing(item: HelixItem) = if (item.kind == HelixKind.GAME) games.any { it.id == item.id }
        else item.broadcasterId.isNotBlank() && follows.any { it.id == item.broadcasterId }
    fun isSaved(item: HelixItem) = saved.any { it.kind == item.kind && it.id == item.id }

    fun toggleFollow(item: HelixItem): TwitchShelf {
        if (item.kind == HelixKind.GAME) return if (isFollowing(item)) copy(games = games.filterNot { it.id == item.id })
            else copy(games = (listOf(item.copy(viewers = null)) + games).take(MAX_ITEMS))
        if (isFollowing(item)) return copy(follows = follows.filterNot { it.id == item.broadcasterId })
        return copy(follows = (listOf(channelOf(item) ?: return this) + follows).take(MAX_FOLLOWS))
    }

    fun toggleNotices(channelId: String) = copy(quiet = if (channelId in quiet) quiet - channelId else (quiet + channelId).toList().takeLast(MAX_FOLLOWS).toSet())

    fun toggleFavorite(channelId: String) = copy(favorites = if (channelId in favorites) favorites - channelId
        else (favorites + channelId).toList().takeLast(MAX_FOLLOWS).toSet())

    /** [rows] with the favorites in front, and otherwise as they were. */
    fun favoritesFirst(rows: List<HelixItem>): List<HelixItem> {
        val order = favorites.withIndex().associate { it.value to it.index }
        return rows.sortedBy { order[it.broadcasterId] ?: Int.MAX_VALUE }
    }

    fun toggleReminder(stream: PlannedStream) = copy(reminders = if (reminders.any { it.id == stream.id }) reminders.filterNot { it.id == stream.id }
        else (reminders + stream).takeLast(MAX_REMINDERS))

    fun records(channelId: String) = recorded.any { it.id == channelId }
    fun toggleRecorded(item: HelixItem): TwitchShelf {
        return withRecording(item, !records(item.broadcasterId), null)
    }

    fun withRecording(item: HelixItem, enabled: Boolean, limit: RecordingLimit?): TwitchShelf {
        val channel = channelOf(item) ?: return this
        val channels = when {
            !enabled -> recorded.filterNot { it.id == channel.id }
            records(channel.id) -> recorded
            else -> (recorded + channel).takeLast(MAX_RECORDED)
        }
        val limits = recordingLimits.filterKeys { id -> id != channel.id && channels.any { it.id == id } }
        return copy(recorded = channels, recordingLimits = if (enabled && limit != null) limits + (channel.id to limit) else limits)
    }

    fun searched(text: String) = copy(searches = (listOf(text) + searches.filterNot { it.equals(text, true) }).take(MAX_SEARCHES))
    fun keep(filter: SavedFilter) = copy(filters = (filters.filterNot { it.page == filter.page || it.name == filter.name } + filter).takeLast(MAX_FILTERS))

    fun toggleSaved(item: HelixItem): TwitchShelf = when {
        isSaved(item) -> copy(saved = saved.filterNot { it.kind == item.kind && it.id == item.id })
        item.kind == HelixKind.VIDEO || item.kind == HelixKind.CLIP -> copy(saved = (listOf(item) + saved).take(MAX_ITEMS))
        else -> this
    }

    fun watched(item: HelixItem): TwitchShelf {
        // A channel is listed once, however many of its broadcasts were watched.
        val entry = if (item.kind == HelixKind.STREAM || item.kind == HelixKind.CHANNEL)
            item.copy(kind = HelixKind.CHANNEL, id = item.broadcasterId, live = false, viewers = null, startedAt = null) else item
        if (entry.id.isBlank()) return this
        return copy(history = (listOf(entry) + history.filterNot { it.kind == entry.kind && it.id == entry.id }).take(MAX_ITEMS))
    }

    companion object {
        const val MAX_FOLLOWS = 1_000
        const val MAX_ITEMS = 300
        const val MAX_SEARCHES = 20
        const val MAX_FILTERS = 30
        const val MAX_RECORDED = 50
        const val MAX_REMINDERS = 100
    }
}

/** The channel a stream, video or clip belongs to. */
internal fun channelOf(item: HelixItem): HelixItem? {
    if (item.broadcasterId.isBlank() || item.login.isBlank()) return null
    // A video's title isn't the channel's name, so fall back to the login for those.
    val name = if (item.kind == HelixKind.CHANNEL || item.kind == HelixKind.STREAM) item.title else item.login
    return HelixItem(HelixKind.CHANNEL, item.broadcasterId, name, "@${item.login}", item.broadcasterId, item.login,
        thumbnail = if (item.kind == HelixKind.CHANNEL) item.thumbnail else "", url = "https://www.twitch.tv/${item.login}")
}

internal class TwitchShelfStore(private val file: Path = LocalData.path("twitch-shelf-v1.json")) {
    fun load(): TwitchShelf = LocalData.json(file, MAX_BYTES, FORMAT)?.let(::read) ?: TwitchShelf()

    @Synchronized
    fun save(shelf: TwitchShelf): Boolean = LocalData.write(file, write(shelf).toByteArray())

    private fun write(shelf: TwitchShelf) = buildJsonObject {
        put("format", FORMAT)
        for ((name, items) in listOf("follows" to shelf.follows, "saved" to shelf.saved, "history" to shelf.history, "games" to shelf.games, "recorded" to shelf.recorded))
            putJsonArray(name) { items.forEach { add(helixItemJson(it)) } }
        putJsonObject("recordingLimits") { shelf.recordingLimits.forEach { (id, limit) -> put(id, limit.minutes) } }
        putJsonArray("quiet") { shelf.quiet.forEach { add(it) } }
        putJsonArray("favorites") { shelf.favorites.forEach { add(it) } }
        putJsonArray("reminders") { shelf.reminders.forEach { add(it.json()) } }
        putJsonArray("searches") { shelf.searches.forEach { add(it) } }
        putJsonArray("filters") { shelf.filters.forEach { filter ->
            addJsonObject {
                put("name", filter.name)
                filter.game?.let { put("game", helixItemJson(it)) }
                put("sort", filter.options.streams.name)
                putJsonArray("languages") { filter.options.languages.forEach { add(it) } }
                putJsonArray("tags") { filter.options.tags.forEach { add(it) } }
            }
        } }
    }.toString()

    private fun read(root: JsonObject): TwitchShelf {
        fun items(name: String, limit: Int) = (root[name] as? JsonArray).orEmpty().mapNotNull(::helixItem)
            .distinctBy { it.kind to it.id }.take(limit)
        fun JsonObject.texts(name: String) = (get(name) as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf { text -> text.isString }?.content }
        fun channelIds(name: String) = root.texts(name).filter { it.length <= 20 && it.isNotEmpty() && it.all(Char::isDigit) }.take(TwitchShelf.MAX_FOLLOWS).toSet()
        val recorded = items("recorded", TwitchShelf.MAX_RECORDED).filter { it.kind == HelixKind.CHANNEL && it.broadcasterId.isNotBlank() && it.login.isNotBlank() }
        val limits = root["recordingLimits"] as? JsonObject
        return TwitchShelf(items("follows", TwitchShelf.MAX_FOLLOWS).filter { it.kind == HelixKind.CHANNEL },
            items("saved", TwitchShelf.MAX_ITEMS), items("history", TwitchShelf.MAX_ITEMS),
            items("games", TwitchShelf.MAX_ITEMS).filter { it.kind == HelixKind.GAME },
            root.texts("searches").map { it.filterNot(Char::isISOControl).trim().take(150) }.filter { it.isNotEmpty() }.distinct().take(TwitchShelf.MAX_SEARCHES),
            (root["filters"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull { row ->
                val name = (row["name"] as? JsonPrimitive)?.contentOrNull?.filterNot(Char::isISOControl)?.trim()?.take(120)?.ifEmpty { null } ?: return@mapNotNull null
                val game = row["game"]?.let { helixItem(it)?.takeIf { item -> item.kind == HelixKind.GAME } ?: return@mapNotNull null }
                SavedFilter(name, game, BrowseOptions(StreamOrder.entries.find { it.name == (row["sort"] as? JsonPrimitive)?.contentOrNull } ?: StreamOrder.Most,
                    row.texts("languages").filter { it in streamLanguages }.toSet(), row.texts("tags").filter(streamTag::matches).take(MAX_TAGS).toSet()))
            }.distinctBy { it.name }.take(TwitchShelf.MAX_FILTERS),
            channelIds("quiet"),
            recorded,
            (root["reminders"] as? JsonArray).orEmpty().mapNotNull(PlannedStream::of).distinctBy { it.id }.take(TwitchShelf.MAX_REMINDERS),
            channelIds("favorites"),
            recorded.mapNotNull { item ->
                RecordingLimit.of((limits?.get(item.id) as? JsonPrimitive)?.longOrNull)?.let { item.id to it }
            }.toMap())
    }

    private companion object {
        const val FORMAT = "thysttv-twitch-shelf/1"
        const val MAX_BYTES = 4 * 1024 * 1024
    }
}

private val idPattern = Regex("[A-Za-z0-9_-]{1,160}")
private val loginPattern = Regex("[a-z0-9_]{1,25}")

internal fun helixItemJson(item: HelixItem) = buildJsonObject {
    put("kind", item.kind.name)
    put("id", item.id)
    put("title", item.title)
    put("subtitle", item.subtitle)
    put("channelId", item.broadcasterId)
    put("login", item.login)
    put("thumbnail", item.thumbnail)
    item.vodDurationMillis?.let { put("duration", it) }
    item.expiresAt?.let { put("expires", it) }
    if (item.gameId.isNotEmpty()) put("gameId", item.gameId)
    if (item.gameName.isNotEmpty()) put("gameName", item.gameName)
    if (item.sourceVodId.isNotEmpty()) { put("vodId", item.sourceVodId); put("vodOffset", item.sourceOffsetMillis) }
}

/** The file can be edited by hand, so every value is checked like a network response. */
internal fun helixItem(element: JsonElement): HelixItem? {
    val row = element as? JsonObject ?: return null
    fun text(key: String, limit: Int = 500) = (row[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
        .take(limit).filterNot(Char::isISOControl)
    fun number(key: String) = (row[key] as? JsonPrimitive)?.longOrNull
    val kind = HelixKind.entries.find { it.name == text("kind") } ?: return null
    val id = text("id").takeIf { idPattern.matches(it) } ?: return null
    val game = kind == HelixKind.GAME
    val login = text("login").takeIf { loginPattern.matches(it) || game && it.isEmpty() } ?: return null
    val thumbnail = text("thumbnail", 2048).takeIf { url -> runCatching { isThumbnailUri(java.net.URI(url)) }.getOrDefault(false) }.orEmpty()
    return HelixItem(kind, id, text("title").ifBlank { login }, text("subtitle"), text("channelId", 20).filter(Char::isDigit), login,
        thumbnail = thumbnail, url = when (kind) {
            HelixKind.VIDEO -> "https://www.twitch.tv/videos/$id"
            HelixKind.CLIP -> "https://clips.twitch.tv/$id"
            HelixKind.GAME -> null
            else -> "https://www.twitch.tv/$login"
        }, vodDurationMillis = number("duration")?.takeIf { it in 1..TWITCH_MAX_RESUME_MS },
        gameId = text("gameId", 20), gameName = text("gameName"),
        sourceVodId = text("vodId", 20).filter(Char::isDigit), sourceOffsetMillis = number("vodOffset")?.coerceIn(0, TWITCH_MAX_RESUME_MS) ?: 0,
        expiresAt = number("expires")?.takeIf { it > 0 })
}
