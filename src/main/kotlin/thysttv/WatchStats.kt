package thysttv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

private const val MAX_WATCH_MS = 100L * 366 * 24 * 60 * 60 * 1_000
private const val DETAIL_DAYS = 366L
// Stable IDs only: user filenames, paths, channel URLs and account details must not reach disk.
private val sources = linkedMapOf(
    "live-demo" to "Signal check",
    "vod-demo" to "Replay lab",
    "local-file" to "Local files",
    "twitch-live" to "Twitch live",
    "twitch-video" to "Twitch videos",
    "twitch-clip" to "Twitch clips",
)
/** The second file version ends here. New sources are only ever added at the end. */
private const val V2_SOURCES = 3

internal enum class StatsRange(val label: String, val days: Int?) {
    WEEK("7 days", 7), MONTH("30 days", 30), ALL("All time", null)
}

internal data class WatchDay(
    val totals: Map<String, Long> = emptyMap(),
    val hours: List<Long> = List(24) { 0L },
) {
    fun plus(id: String, hour: Int, duration: Long): WatchDay {
        val updated = hours.toMutableList()
        updated[hour] += duration
        return WatchDay(totals + (id to (totals[id] ?: 0L) + duration), updated)
    }
}

internal data class WatchSummary(
    val bySource: Map<String, Long>,
    val byDay: Map<LocalDate, Long>,
    val byHour: List<Long>,
    val currentStreak: Int,
    val bestStreak: Int,
) {
    val totalMillis = bySource.values.sum()
    val unallocatedMillis = totalMillis - byDay.values.sum()
    val peakHour = byHour.indices.maxByOrNull { byHour[it] }?.takeIf { byHour[it] > 0L }
}

/** Real, monotonic playing time only. Local dates are captured at playback, not when reading stats. */
class WatchStats internal constructor(
    private val elapsed: Map<String, Long>,
    internal val days: Map<LocalDate, WatchDay>,
) {
    constructor() : this(emptyMap(), emptyMap())

    val totalMillis: Long get() = elapsed.values.sum()
    fun millisFor(item: DemoItem): Long = millisFor(item.id)
    internal fun millisFor(id: String): Long = elapsed[id] ?: 0L

    fun add(item: DemoItem, watchedMillis: Long): WatchStats =
        addAt(item, watchedMillis, Instant.now(), ZoneId.systemDefault())

    internal fun addAt(item: DemoItem, watchedMillis: Long, end: Instant, zone: ZoneId): WatchStats {
        if (item.id !in sources || watchedMillis <= 0L || watchedMillis > MAX_WATCH_MS - totalMillis) return this
        // Allocation uses a half-open interval. A stop at midnight belongs to the preceding day.
        val endMs = end.toEpochMilli()
        val lastDay = Instant.ofEpochMilli(endMs - 1).atZone(zone).toLocalDate()
        val earliest = maxOf(days.keys.maxOrNull() ?: lastDay, lastDay).minusDays(DETAIL_DAYS - 1)
        val retained = days.filterKeys { it >= earliest }.toMutableMap()
        var cursor = maxOf(endMs - watchedMillis, earliest.atStartOfDay(zone).toInstant().toEpochMilli())
        // Step on the time line: repeated DST hours count twice in the same local bucket.
        while (cursor < endMs) {
            val local = Instant.ofEpochMilli(cursor).atZone(zone)
            val date = local.toLocalDate()
            // Compute the next wall-clock hour with the offset currently in effect. If a
            // transition happens sooner (including a 30-minute DST change), split there.
            val nextHour = local.toOffsetDateTime().truncatedTo(ChronoUnit.HOURS).plusHours(1)
                .toInstant().toEpochMilli()
            val transition = zone.rules.nextTransition(local.toInstant())?.instant?.toEpochMilli()
            val next = minOf(nextHour, endMs, transition ?: Long.MAX_VALUE)
            retained[date] = (retained[date] ?: WatchDay()).plus(item.id, local.hour, next - cursor)
            cursor = next
        }
        return WatchStats(elapsed + (item.id to millisFor(item) + watchedMillis), retained)
    }

    internal fun summary(range: StatsRange, today: LocalDate): WatchSummary {
        val from = today.minusDays((range.days?.toLong() ?: DETAIL_DAYS) - 1)
        val included = days.filterKeys { it in from..today }.toSortedMap()
        val bySource = if (range == StatsRange.ALL) elapsed else sources.keys.associateWith { key ->
            included.values.sumOf { it.totals[key] ?: 0L }
        }
        val byDay = included.mapValues { it.value.totals.values.sum() }
        val byHour = List(24) { hour -> included.values.sumOf { it.hours[hour] } }
        var previous: LocalDate? = null
        var latest = 0
        var best = 0
        for (day in included.keys) {
            latest = if (day == previous?.plusDays(1)) latest + 1 else 1
            previous = day
            best = maxOf(best, latest)
        }
        val current = if (previous != null && previous >= today.minusDays(1)) latest else 0
        return WatchSummary(bySource, byDay, byHour, current, best)
    }

    override fun equals(other: Any?) = other is WatchStats && elapsed == other.elapsed && days == other.days
    override fun hashCode() = 31 * elapsed.hashCode() + days.hashCode()
}

class WatchStatsStore(private val path: Path = defaultPath()) {
    fun load(): WatchStats {
        val empty = WatchStats()
        return try {
            if (!Files.isRegularFile(path)) return empty
            val bytes = Files.newInputStream(path).use { it.readNBytes(MAX_BYTES + 1) }
            if (bytes.size > MAX_BYTES) return empty
            val lines = bytes.toString(Charsets.UTF_8).lines()
            val legacy = lines.first() == LEGACY
            if (legacy && (bytes.size > 4096 || lines.size > DemoLibrary.items.size + 1)) return empty
            val known = if (lines.first() == HEADER_V2) sources.keys.take(V2_SOURCES) else sources.keys.toList()
            if (!legacy && ((lines.first() != HEADER && lines.first() != HEADER_V2) || lines.size > DETAIL_DAYS + sources.size + 1)) return empty
            val totals = mutableMapOf<String, Long>()
            val days = mutableMapOf<LocalDate, WatchDay>()
            for (line in lines.drop(1)) {
                if (!legacy && line.startsWith("@")) {
                    val date = LocalDate.parse(line.substringBefore('=').drop(1))
                    if (date.year !in 1..9999 || date in days || days.size >= DETAIL_DAYS) return empty
                    val values = line.substringAfter('=', "").split(',').map {
                        it.toLongOrNull()?.takeIf { n -> n in 0..MAX_WATCH_MS } ?: return empty
                    }
                    if (values.size != known.size + 24) return empty
                    val dayTotals = known.zip(values).toMap().filterValues { it > 0 }
                    val hours = values.takeLast(24)
                    if (dayTotals.isEmpty() || dayTotals.values.sum() != hours.sum()) return empty
                    days[date] = WatchDay(dayTotals, hours)
                } else {
                    val id = line.substringBefore('=')
                    if (id !in known || (legacy && id !in DemoLibrary.ids) || id in totals) return empty
                    val ms = line.substringAfter('=', "").toLongOrNull() ?: return empty
                    if (ms <= 0 || ms > MAX_WATCH_MS - totals.values.sum()) return empty
                    totals[id] = ms
                }
            }
            for (id in sources.keys) {
                if (days.values.sumOf { it.totals[id] ?: 0L } > (totals[id] ?: 0L)) return empty
            }
            // Legacy totals have no timestamps. Never infer a streak or a day from the migration.
            WatchStats(totals, days)
        } catch (_: IOException) {
            empty
        } catch (_: SecurityException) {
            empty
        } catch (_: DateTimeException) {
            empty
        }
    }

    @Synchronized
    fun save(stats: WatchStats): Boolean {
        return try {
            val parent = path.toAbsolutePath().parent ?: return false
            Files.createDirectories(parent)
            val snapshot = buildString {
                append(HEADER)
                for (id in sources.keys) {
                    val elapsed = stats.millisFor(id)
                    if (elapsed > 0) append("\n$id=$elapsed")
                }
                stats.days.toSortedMap().forEach { (day, data) ->
                    val cells = sources.keys.map { data.totals[it] ?: 0L } + data.hours
                    append("\n@$day=").append(cells.joinToString(","))
                }
            }
            if (snapshot.length > MAX_BYTES) return false
            val temp = Files.createTempFile(parent, ".stats-", ".tmp")
            try {
                Files.writeString(temp, snapshot)
                try {
                    Files.move(temp, path, ATOMIC_MOVE, REPLACE_EXISTING)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(temp, path, REPLACE_EXISTING)
                }
                true
            } finally {
                Files.deleteIfExists(temp)
            }
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private companion object {
        const val LEGACY = "thysttv-local-watch-stats/1"
        const val HEADER_V2 = "thysttv-local-watch-stats/2"
        const val HEADER = "thysttv-local-watch-stats/3"
        const val MAX_BYTES = 160 * 1024

        fun defaultPath(): Path {
            val local = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }
            val dir = if (local != null) Path.of(local, "ThystTV-Preview")
                else Path.of(System.getProperty("user.home"), ".thysttv-preview")
            return dir.resolve("watch-stats-v1.txt")
        }
    }
}

internal fun watchDuration(millis: Long): String {
    val seconds = millis / 1_000
    return when {
        millis <= 0 -> "No data"
        seconds == 0L -> "<1 s"
        seconds < 60 -> "$seconds s"
        seconds < 3_600 -> "${seconds / 60} min ${seconds % 60} s"
        else -> "${seconds / 3_600} h ${seconds / 60 % 60} min ${seconds % 60} s"
    }
}

@Composable
internal fun WatchStatsDialog(stats: WatchStats, twitch: TwitchWatchLog, onClear: () -> Unit, onDismiss: () -> Unit) {
    var clearing by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Local watch time") },
        text = { WatchStatsContent(stats, twitch = twitch) },
        dismissButton = {
            if (stats.totalMillis > 0) TextButton(onClick = { if (clearing) { onClear(); clearing = false } else clearing = true }) {
                Text(if (clearing) "Delete all watch time?" else "Clear")
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}

@Composable
internal fun WatchStatsContent(stats: WatchStats, today: LocalDate = LocalDate.now(), twitch: TwitchWatchLog = TwitchWatchLog()) {
    var range by remember { mutableStateOf(StatsRange.ALL) }
    val data = remember(stats, range, today) { stats.summary(range, today) }
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography
    Column(
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (item in StatsRange.entries) {
                val selected = range == item
                Box(
                    Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                        .background(if (selected) colors.primary else colors.surfaceVariant)
                        .selectable(selected, role = Role.RadioButton) { range = item }
                        .heightIn(min = 40.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(item.label, style = style.labelLarge, color = if (selected) colors.onPrimary else colors.onSurfaceVariant)
                }
            }
        }
        if (data.totalMillis == 0L) {
            Text("No watch time in this range.", fontWeight = FontWeight.SemiBold)
        } else {
            Text(watchDuration(data.totalMillis), style = style.headlineSmall)
            if (data.byDay.isNotEmpty()) {
                val activeDays = if (data.byDay.size == 1) "1 active day" else "${data.byDay.size} active days"
                Text("$activeDays   ·   Streak ${data.currentStreak}   ·   Best ${data.bestStreak}",
                    style = style.bodyMedium)
                val peak = data.peakHour!!
                Text("Peak hour   %02d:00   ·   %s".format(Locale.ROOT, peak, watchDuration(data.byHour[peak])),
                    style = style.labelLarge)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    data.byHour.forEachIndexed { hour, elapsed ->
                        val label = "%02d:00: %s".format(Locale.ROOT, hour, watchDuration(elapsed))
                        val strength = elapsed.toFloat() / data.byHour[peak]
                        Box(Modifier.weight(1f).height(24.dp).clip(RoundedCornerShape(3.dp))
                            .background(if (elapsed == 0L) colors.surfaceVariant else colors.primary.copy(alpha = .35f + .65f * strength))
                            .semantics { contentDescription = label })
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    for (label in listOf("00", "06", "12", "18", "23")) Text(label, style = style.labelSmall)
                }
                range.days?.let { period ->
                    Text("Daily average   ${watchDuration((data.totalMillis / period).coerceAtLeast(1L))}", style = style.bodySmall)
                }
                HorizontalDivider()
                Text("Most recent days", style = style.labelLarge)
                val dateFormat = DateTimeFormatter.ofPattern("EEE, d MMM", Locale.ENGLISH)
                for ((date, millis) in data.byDay.entries.toList().takeLast(7).asReversed()) {
                    StatLine(date.format(dateFormat), millis)
                }
                WatchRanking("Most watched channels", remember(twitch, range, today) { twitch.top(range, today, categories = false) })
                WatchRanking("Most watched categories", remember(twitch, range, today) { twitch.top(range, today, categories = true) })
            }
            HorizontalDivider()
            Text("Playback by source", style = style.labelLarge)
            for ((id, millis) in data.bySource.entries.sortedByDescending { it.value }) {
                if (millis > 0) StatLine(sources.getValue(id), millis)
            }
            if (data.unallocatedMillis > 0L) {
                Text("${watchDuration(data.unallocatedMillis)} of this total has no recent date detail.", style = style.bodySmall)
            }
        }
        Text("Only time playing in this app. Browser playback is excluded. Daily detail and streaks cover at most the last 366 days.",
            style = style.bodySmall, color = colors.onSurfaceVariant)
    }
}

@Composable
private fun StatLine(label: String, elapsed: Long) {
    Row(Modifier.fillMaxWidth()) {
        Text(label, modifier = Modifier.weight(1f).padding(end = 8.dp))
        Text(watchDuration(elapsed), fontWeight = FontWeight.SemiBold)
    }
}
