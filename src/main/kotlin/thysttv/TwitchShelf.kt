package thysttv

import kotlinx.serialization.json.*
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** Channels followed, videos saved and recent history kept on this computer, with or without an account. */
internal data class TwitchShelf(
    val follows: List<HelixItem> = emptyList(),
    val saved: List<HelixItem> = emptyList(),
    val history: List<HelixItem> = emptyList(),
) {
    fun isFollowing(item: HelixItem) = item.broadcasterId.isNotBlank() && follows.any { it.id == item.broadcasterId }
    fun isSaved(item: HelixItem) = saved.any { it.kind == item.kind && it.id == item.id }

    fun toggleFollow(item: HelixItem): TwitchShelf {
        if (item.broadcasterId.isBlank() || item.login.isBlank()) return this
        if (isFollowing(item)) return copy(follows = follows.filterNot { it.id == item.broadcasterId })
        // A video's title isn't the channel's name, so fall back to the login for those.
        val name = if (item.kind == HelixKind.CHANNEL || item.kind == HelixKind.STREAM) item.title else item.login
        val channel = HelixItem(HelixKind.CHANNEL, item.broadcasterId, name, "@${item.login}", item.broadcasterId, item.login,
            thumbnail = if (item.kind == HelixKind.CHANNEL) item.thumbnail else "", url = "https://www.twitch.tv/${item.login}")
        return copy(follows = (listOf(channel) + follows).take(MAX_FOLLOWS))
    }

    fun toggleSaved(item: HelixItem): TwitchShelf = when {
        isSaved(item) -> copy(saved = saved.filterNot { it.kind == item.kind && it.id == item.id })
        item.kind == HelixKind.VIDEO || item.kind == HelixKind.CLIP -> copy(saved = (listOf(item) + saved).take(MAX_ITEMS))
        else -> this
    }

    fun watched(item: HelixItem): TwitchShelf {
        // A channel is listed once, however many of its broadcasts were watched.
        val entry = if (item.kind == HelixKind.STREAM || item.kind == HelixKind.CHANNEL)
            item.copy(kind = HelixKind.CHANNEL, id = item.broadcasterId, live = false, viewers = null) else item
        if (entry.id.isBlank()) return this
        return copy(history = (listOf(entry) + history.filterNot { it.kind == entry.kind && it.id == entry.id }).take(MAX_ITEMS))
    }

    companion object {
        const val MAX_FOLLOWS = 1_000
        const val MAX_ITEMS = 300
    }
}

internal class TwitchShelfStore(private val file: Path = defaultPath()) {
    fun load(): TwitchShelf = try {
        if (!Files.isRegularFile(file)) TwitchShelf()
        else {
            val bytes = Files.newInputStream(file).use { it.readNBytes(MAX_BYTES + 1) }
            if (bytes.size > MAX_BYTES) TwitchShelf() else read(bytes.toString(Charsets.UTF_8))
        }
    } catch (_: IOException) { TwitchShelf() } catch (_: SecurityException) { TwitchShelf() } catch (_: IllegalArgumentException) { TwitchShelf() }

    @Synchronized
    fun save(shelf: TwitchShelf): Boolean = try {
        val parent = Files.createDirectories(file.toAbsolutePath().parent)
        val temp = Files.createTempFile(parent, ".twitch-shelf-", ".tmp")
        try {
            Files.writeString(temp, write(shelf))
            try { Files.move(temp, file, ATOMIC_MOVE, REPLACE_EXISTING) }
            catch (_: AtomicMoveNotSupportedException) { Files.move(temp, file, REPLACE_EXISTING) }
        } finally { Files.deleteIfExists(temp) }
        true
    } catch (_: IOException) { false } catch (_: SecurityException) { false }

    private fun write(shelf: TwitchShelf) = buildJsonObject {
        put("format", FORMAT)
        for ((name, items) in listOf("follows" to shelf.follows, "saved" to shelf.saved, "history" to shelf.history))
            putJsonArray(name) { items.forEach { add(write(it)) } }
    }.toString()

    private fun write(item: HelixItem) = buildJsonObject {
        put("kind", item.kind.name)
        put("id", item.id)
        put("title", item.title)
        put("subtitle", item.subtitle)
        put("channelId", item.broadcasterId)
        put("login", item.login)
        put("thumbnail", item.thumbnail)
        item.vodDurationMillis?.let { put("duration", it) }
        if (item.gameId.isNotEmpty()) put("gameId", item.gameId)
        if (item.gameName.isNotEmpty()) put("gameName", item.gameName)
        if (item.sourceVodId.isNotEmpty()) { put("vodId", item.sourceVodId); put("vodOffset", item.sourceOffsetMillis) }
    }

    private fun read(text: String): TwitchShelf {
        val root = Json.parseToJsonElement(text) as? JsonObject ?: return TwitchShelf()
        if ((root["format"] as? JsonPrimitive)?.contentOrNull != FORMAT) return TwitchShelf()
        fun items(name: String, limit: Int) = (root[name] as? JsonArray).orEmpty().mapNotNull(::readItem)
            .distinctBy { it.kind to it.id }.take(limit)
        return TwitchShelf(items("follows", TwitchShelf.MAX_FOLLOWS).filter { it.kind == HelixKind.CHANNEL },
            items("saved", TwitchShelf.MAX_ITEMS), items("history", TwitchShelf.MAX_ITEMS))
    }

    /** The file can be edited by hand, so every value is checked like a network response. */
    private fun readItem(element: JsonElement): HelixItem? {
        val row = element as? JsonObject ?: return null
        fun text(key: String, limit: Int = 500) = (row[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
            .take(limit).filterNot(Char::isISOControl)
        fun number(key: String) = (row[key] as? JsonPrimitive)?.longOrNull
        val kind = HelixKind.entries.find { it.name == text("kind") } ?: return null
        val id = text("id").takeIf { idPattern.matches(it) } ?: return null
        val login = text("login").takeIf { loginPattern.matches(it) } ?: return null
        val thumbnail = text("thumbnail", 2048).takeIf { url -> runCatching { isThumbnailUri(java.net.URI(url)) }.getOrDefault(false) }.orEmpty()
        return HelixItem(kind, id, text("title").ifBlank { login }, text("subtitle"), text("channelId", 20).filter(Char::isDigit), login,
            thumbnail = thumbnail, url = when (kind) {
                HelixKind.VIDEO -> "https://www.twitch.tv/videos/$id"
                HelixKind.CLIP -> "https://clips.twitch.tv/$id"
                else -> "https://www.twitch.tv/$login"
            }, vodDurationMillis = number("duration")?.takeIf { it in 1..TWITCH_MAX_RESUME_MS },
            gameId = text("gameId", 20), gameName = text("gameName"),
            sourceVodId = text("vodId", 20).filter(Char::isDigit), sourceOffsetMillis = number("vodOffset")?.coerceIn(0, TWITCH_MAX_RESUME_MS) ?: 0)
    }

    private companion object {
        const val FORMAT = "thysttv-twitch-shelf/1"
        const val MAX_BYTES = 4 * 1024 * 1024
        val idPattern = Regex("[A-Za-z0-9_-]{1,160}")
        val loginPattern = Regex("[a-z0-9_]{1,25}")

        fun defaultPath(): Path {
            val local = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }
            val dir = if (local != null) Path.of(local, "ThystTV-Preview") else Path.of(System.getProperty("user.home"), ".thysttv-preview")
            return dir.resolve("twitch-shelf-v1.json")
        }
    }
}
