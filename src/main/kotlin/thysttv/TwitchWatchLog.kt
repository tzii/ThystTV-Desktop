package thysttv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.*
import java.nio.file.Path
import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalDateTime

/** Playing time of one Twitch channel in one category on one day. */
internal data class TwitchWatchEntry(
    val channelId: String, val channel: String, val gameId: String, val game: String, val millis: Long,
)

/** Where Twitch watch time went. [WatchStats] holds the totals; this only says which channels and categories. */
internal class TwitchWatchLog(val days: Map<LocalDate, List<TwitchWatchEntry>> = emptyMap()) {
    fun add(item: HelixItem, millis: Long, day: LocalDate): TwitchWatchLog {
        if (millis <= 0 || millis > DAY_LIMIT || item.login.isBlank()) return this
        // A video or clip title is not the channel's name.
        val name = if (item.kind == HelixKind.STREAM || item.kind == HelixKind.CHANNEL) item.title else item.login
        val entries = days[day].orEmpty()
        val index = entries.indexOfFirst { it.channelId == item.broadcasterId && it.channel.equals(name, true) && it.gameId == item.gameId }
        val updated = if (index >= 0) entries.toMutableList().also { it[index] = it[index].copy(millis = it[index].millis + millis) }
            else if (entries.size >= ENTRIES) return this
            else entries + TwitchWatchEntry(item.broadcasterId, name.take(120), item.gameId, item.gameName.take(120), millis)
        val next = days + (day to updated)
        return TwitchWatchLog(if (next.size <= DAYS) next else next - next.keys.min())
    }

    /** Time watched up to [end]. The part before midnight counts for the day before. */
    fun add(item: HelixItem, millis: Long, end: LocalDateTime): TwitchWatchLog {
        if (millis > DAY_LIMIT) return this
        val before = (millis - end.toLocalTime().toNanoOfDay() / 1_000_000).coerceAtLeast(0)
        return add(item, before, end.toLocalDate().minusDays(1)).add(item, millis - before, end.toLocalDate())
    }

    /** Longest watched first. Names can change, so channels and categories are matched by their ID. */
    fun top(range: StatsRange, today: LocalDate, categories: Boolean, limit: Int = 8): List<Pair<String, Long>> {
        val from = range.days?.let { today.minusDays(it.toLong() - 1) } ?: LocalDate.MIN
        return days.entries.filter { it.key in from..today }.sortedBy { it.key }.flatMap { it.value }
            .filter { !categories || it.game.isNotBlank() }
            .groupBy { if (categories) it.gameId.ifBlank { it.game.lowercase() } else it.channelId.ifBlank { it.channel.lowercase() } }
            .map { (_, rows) -> (if (categories) rows.last().game else rows.last().channel) to rows.sumOf { it.millis } }
            .sortedByDescending { it.second }.take(limit)
    }

    override fun equals(other: Any?) = other is TwitchWatchLog && days == other.days
    override fun hashCode() = days.hashCode()

    companion object {
        const val DAYS = 366
        const val ENTRIES = 150
        private const val DAY_LIMIT = 24L * 60 * 60 * 1000
    }
}

internal class TwitchWatchLogStore(private val file: Path = LocalData.path("twitch-watch-v1.json")) {
    fun load(): TwitchWatchLog {
        val root = LocalData.json(file, MAX_BYTES, FORMAT)?.get("days") as? JsonObject ?: return TwitchWatchLog()
        val days = root.entries.mapNotNull { (key, rows) ->
            val day = try { LocalDate.parse(key) } catch (_: DateTimeException) { return@mapNotNull null }
            val entries = (rows as? JsonArray).orEmpty().mapNotNull(::read).take(TwitchWatchLog.ENTRIES)
            (day to entries).takeIf { entries.isNotEmpty() }
        }
        return TwitchWatchLog(days.sortedByDescending { it.first }.take(TwitchWatchLog.DAYS).toMap())
    }

    @Synchronized
    fun save(log: TwitchWatchLog): Boolean = LocalData.write(file, buildJsonObject {
        put("format", FORMAT)
        putJsonObject("days") {
            for ((day, entries) in log.days) putJsonArray(day.toString()) {
                for (entry in entries) addJsonObject {
                    put("c", entry.channelId); put("n", entry.channel); put("ms", entry.millis)
                    if (entry.gameId.isNotEmpty()) put("g", entry.gameId)
                    if (entry.game.isNotEmpty()) put("gn", entry.game)
                }
            }
        }
    }.toString().toByteArray().also { if (it.size > MAX_BYTES) return false })

    private fun read(element: JsonElement): TwitchWatchEntry? {
        val row = element as? JsonObject ?: return null
        fun text(key: String) = (row[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty().take(120).filterNot(Char::isISOControl)
        val millis = (row["ms"] as? JsonPrimitive)?.longOrNull?.takeIf { it in 1..24L * 60 * 60 * 1000 * 2 } ?: return null
        return TwitchWatchEntry(text("c").filter(Char::isDigit), text("n").ifBlank { return null }, text("g").filter(Char::isDigit), text("gn"), millis)
    }

    private companion object {
        const val FORMAT = "thysttv-twitch-watch/1"
        const val MAX_BYTES = 12 * 1024 * 1024
    }
}

@Composable
internal fun WatchRanking(title: String, rows: List<Pair<String, Long>>, showAvatars: Boolean = false) {
    if (rows.isEmpty()) return
    val look = LocalLook.current
    if (title.isNotBlank()) Text(title, color = look.text, style = ThystType.title)
    val most = rows.first().second.coerceAtLeast(1)
    for ((name, millis) in rows) Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (showAvatars) TChannelAvatar(name, size = 22.dp)
            Text(name, Modifier.weight(1f), color = look.text, style = ThystType.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(watchDurationClean(millis), color = look.text, style = ThystType.tabular.copy(fontWeight = FontWeight.SemiBold))
        }
        Box(Modifier.fillMaxWidth().height(5.dp).background(look.control, ThystShape.pill)) {
            Box(Modifier.fillMaxWidth((millis.toFloat() / most).coerceIn(.02f, 1f)).fillMaxHeight().background(look.accent, ThystShape.pill))
        }
    }
}
