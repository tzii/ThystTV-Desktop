package thysttv

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
        val endMs = end.toEpochMilli()
        val lastDay = Instant.ofEpochMilli(endMs - 1).atZone(zone).toLocalDate()
        val earliest = maxOf(days.keys.maxOrNull() ?: lastDay, lastDay).minusDays(DETAIL_DAYS - 1)
        val retained = days.filterKeys { it >= earliest }.toMutableMap()
        var cursor = maxOf(endMs - watchedMillis, earliest.atStartOfDay(zone).toInstant().toEpochMilli())
        while (cursor < endMs) {
            val local = Instant.ofEpochMilli(cursor).atZone(zone)
            val date = local.toLocalDate()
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

/** Human-readable duration for UI cards without noisy trailing "0 s" or "0 min" components. */
internal fun watchDurationClean(millis: Long): String {
    val seconds = millis / 1_000
    return when {
        millis <= 0 -> "No data"
        seconds == 0L -> "<1 s"
        seconds < 60 -> "$seconds s"
        seconds < 3_600 -> {
            val m = seconds / 60
            val s = seconds % 60
            if (s == 0L) "$m min" else "$m min $s s"
        }
        else -> {
            val h = seconds / 3_600
            val m = seconds / 60 % 60
            if (m == 0L) "$h h" else "$h h $m min"
        }
    }
}

/** Full-page Watch Stats dashboard rendered directly inside the Amethyst Stage shell. */
@Composable
internal fun WatchStatsView(
    stats: WatchStats,
    twitch: TwitchWatchLog,
    onClear: () -> Unit,
    today: LocalDate = LocalDate.now(),
    onClose: (() -> Unit)? = null,
) {
    val look = LocalLook.current
    var range by remember { mutableStateOf(StatsRange.ALL) }
    var menuOpen by remember { mutableStateOf(false) }
    var confirmingClear by remember { mutableStateOf(false) }

    if (confirmingClear) {
        AlertDialog(
            onDismissRequest = { confirmingClear = false },
            title = { Text("Clear all watch stats?") },
            text = { Text("This deletes all recorded local watch time, daily history, and channel rankings on this PC.") },
            confirmButton = {
                TextButton(onClick = { confirmingClear = false; onClear() }) {
                    Text("Clear all", color = look.warning)
                }
            },
            dismissButton = { TextButton(onClick = { confirmingClear = false }) { Text("Cancel") } },
        )
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(look.page)) {
        val gutter = if (maxWidth < 640.dp) 14.dp else 28.dp
        val wide = maxWidth >= 760.dp
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().height(48.dp).padding(horizontal = gutter),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("Watch stats", Modifier.weight(1f), color = look.text, style = ThystType.heading)
                TSegmentedControl(
                    options = StatsRange.entries,
                    selected = range,
                    label = { it.label },
                    compact = true,
                    onSelect = { range = it },
                )
                if (stats.totalMillis > 0) {
                    Box {
                        TIconButton(TIcon.More, "Watch stats options", size = 32.dp, iconSize = 17.dp) { menuOpen = true }
                        DropdownMenu(menuOpen, { menuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text("Clear all watch history…", color = look.warning) },
                                onClick = { menuOpen = false; confirmingClear = true },
                            )
                        }
                    }
                }
                onClose?.let { TButton("Done", ButtonVariant.Secondary, compact = true, onClick = it) }
            }
            HorizontalDivider(color = look.line)

            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = gutter, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                WatchStatsDashboardBody(stats = stats, range = range, today = today, twitch = twitch, wide = wide)
            }
        }
    }
}

@Composable
internal fun WatchStatsDialog(stats: WatchStats, twitch: TwitchWatchLog, onClear: () -> Unit, onDismiss: () -> Unit) {
    var clearing by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Watch stats", style = ThystType.heading) },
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
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val wide = maxWidth >= 680.dp
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            TSegmentedControl(
                options = StatsRange.entries,
                selected = range,
                label = { it.label },
                fillWidth = true,
                onSelect = { range = it },
            )
            WatchStatsDashboardBody(stats = stats, range = range, today = today, twitch = twitch, wide = wide)
        }
    }
}

@Composable
private fun WatchStatsDashboardBody(
    stats: WatchStats,
    range: StatsRange,
    today: LocalDate,
    twitch: TwitchWatchLog,
    wide: Boolean,
) {
    val look = LocalLook.current
    val data = remember(stats, range, today) { stats.summary(range, today) }
    val topChannels = remember(twitch, range, today) { twitch.top(range, today, categories = false) }
    val topCategories = remember(twitch, range, today) { twitch.top(range, today, categories = true) }

    if (data.totalMillis == 0L) {
        TSectionCard(title = "No watch time recorded", subtitle = "Time spent playing streams, videos, or local files in ThystTV will appear here.") {}
    } else {
        // KPI Hero Row
        val activeDays = if (data.byDay.size == 1) "1 day" else "${data.byDay.size} days"
        val peak = data.peakHour
        val avgMillis = range.days?.let { (data.totalMillis / it).coerceAtLeast(1L) }
            ?: data.byDay.size.takeIf { it > 0 }?.let { data.totalMillis / it }

        if (wide) {
            val topChannel = topChannels.firstOrNull()
            val topShare = topChannel?.let { ((it.second.toDouble() / data.totalMillis.coerceAtLeast(1L)) * 100).toInt() }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                MetricTile(
                    label = "TOTAL WATCH TIME",
                    value = watchDurationClean(data.totalMillis),
                    detail = avgMillis?.let { "${watchDurationClean(it)} daily avg" } ?: range.label,
                    accent = true,
                    modifier = Modifier.weight(1f),
                )
                MetricTile(
                    label = "WATCH STREAK",
                    value = "${data.currentStreak} ${if (data.currentStreak == 1) "day" else "days"}",
                    detail = "Personal best: ${data.bestStreak} ${if (data.bestStreak == 1) "day" else "days"}",
                    modifier = Modifier.weight(1f),
                )
                MetricTile(
                    label = if (topChannel != null) "TOP CHANNEL" else "ACTIVE DAYS",
                    value = topChannel?.first ?: activeDays,
                    detail = topChannel?.let { "${watchDurationClean(it.second)} · $topShare% of total" } ?: range.label,
                    modifier = Modifier.weight(1f),
                )
                MetricTile(
                    label = "PEAK HOUR",
                    value = peak?.let { "%02d:00".format(Locale.ROOT, it) } ?: "—",
                    detail = peak?.let { watchDurationClean(data.byHour[it]) } ?: "No hourly data",
                    modifier = Modifier.weight(1f),
                )
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    MetricTile(
                        label = "TOTAL TIME",
                        value = watchDurationClean(data.totalMillis),
                        detail = avgMillis?.let { "${watchDurationClean(it)} / day" } ?: range.label,
                        accent = true,
                        modifier = Modifier.weight(1f),
                    )
                    MetricTile(
                        label = "STREAK",
                        value = "${data.currentStreak} d",
                        detail = "Best ${data.bestStreak} d · $activeDays",
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        // 24-Hour Activity Bar Chart with clean rounded y-axis scale and matching 00:00–23:00 hour ticks
        if (data.byDay.isNotEmpty() && peak != null) {
            val peakValue = data.byHour[peak].coerceAtLeast(1L)
            val axisMax = niceAxisCeiling(peakValue)
            TSectionCard(
                title = "Activity by hour of day",
                subtitle = "Peak at %02d:00 (%s)".format(Locale.ROOT, peak, watchDurationClean(peakValue)),
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Bottom) {
                    Column(
                        Modifier.height(88.dp).widthIn(min = 42.dp),
                        verticalArrangement = Arrangement.SpaceBetween,
                        horizontalAlignment = Alignment.End,
                    ) {
                        Text(watchDurationClean(axisMax), color = look.quiet, style = ThystType.caption, maxLines = 1)
                        Text(watchDurationClean(axisMax / 2L), color = look.quiet, style = ThystType.caption, maxLines = 1)
                        Text("0", color = look.quiet, style = ThystType.caption, maxLines = 1)
                    }
                    Box(Modifier.weight(1f).height(88.dp)) {
                        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceBetween) {
                            HorizontalDivider(color = look.line.copy(alpha = 0.5f))
                            HorizontalDivider(color = look.line.copy(alpha = 0.5f))
                            HorizontalDivider(color = look.line)
                        }
                        Row(
                            Modifier.fillMaxSize(),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.Bottom,
                        ) {
                            data.byHour.forEachIndexed { hour, elapsed ->
                                val label = "%02d:00: %s".format(Locale.ROOT, hour, watchDurationClean(elapsed))
                                val fraction = (elapsed.toFloat() / axisMax).coerceIn(0f, 1f)
                                val barColor = when {
                                    elapsed == 0L -> look.control
                                    hour == peak -> look.accent
                                    else -> look.accent.copy(alpha = 0.35f + 0.45f * fraction)
                                }
                                Box(
                                    Modifier
                                        .weight(1f)
                                        .fillMaxHeight(if (elapsed == 0L) 0.06f else (0.10f + 0.90f * fraction))
                                        .clip(ThystShape.xs)
                                        .background(barColor)
                                        .semantics { contentDescription = label },
                                )
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(start = 50.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    for (label in listOf("00:00", "06:00", "12:00", "18:00", "23:00")) {
                        Text(label, color = look.quiet, style = ThystType.caption)
                    }
                }
            }
        }

        // Lower breakdown cards
        val recentEntries = data.byDay.entries.toList().takeLast(7).asReversed()
        val sourceEntries = data.bySource.entries.filter { it.value > 0 }.sortedByDescending { it.value }

        if (wide) {
            // Top paired row (Top channels + Recent days) locked to equal height so card bottoms align pixel-for-pixel
            if (topChannels.isNotEmpty() || recentEntries.isNotEmpty()) {
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    if (topChannels.isNotEmpty()) {
                        TSectionCard(title = "Top channels", modifier = Modifier.weight(1f).fillMaxHeight()) {
                            WatchRanking("", topChannels, showAvatars = true)
                        }
                    }
                    if (recentEntries.isNotEmpty()) {
                        TSectionCard(title = "Recent days", modifier = Modifier.weight(1f).fillMaxHeight()) {
                            val maxDay = recentEntries.maxOf { it.value }.coerceAtLeast(1L)
                            val dateFormat = DateTimeFormatter.ofPattern("EEE, d MMM", Locale.ENGLISH)
                            for ((date, millis) in recentEntries) {
                                StatBarLine(date.format(dateFormat), millis, maxDay)
                            }
                        }
                    }
                }
            }
            if (topCategories.isNotEmpty() || sourceEntries.isNotEmpty()) {
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    if (topCategories.isNotEmpty()) {
                        TSectionCard(title = "Top categories", modifier = Modifier.weight(1f).fillMaxHeight()) {
                            WatchRanking("", topCategories)
                        }
                    }
                    if (sourceEntries.isNotEmpty()) {
                        TSectionCard(title = "Playback by source", modifier = Modifier.weight(1f).fillMaxHeight()) {
                            val maxSrc = sourceEntries.maxOf { it.value }.coerceAtLeast(1L)
                            for ((id, millis) in sourceEntries) {
                                StatBarLine(sources.getValue(id), millis, maxSrc)
                            }
                        }
                    }
                }
            }
        } else {
            if (recentEntries.isNotEmpty()) {
                TSectionCard(title = "Recent days") {
                    val maxDay = recentEntries.maxOf { it.value }.coerceAtLeast(1L)
                    val dateFormat = DateTimeFormatter.ofPattern("EEE, d MMM", Locale.ENGLISH)
                    for ((date, millis) in recentEntries) {
                        StatBarLine(date.format(dateFormat), millis, maxDay)
                    }
                }
            }
            if (topChannels.isNotEmpty()) {
                TSectionCard(title = "Top channels") {
                    WatchRanking("", topChannels, showAvatars = true)
                }
            }
            if (topCategories.isNotEmpty()) {
                TSectionCard(title = "Top categories") {
                    WatchRanking("", topCategories)
                }
            }
            if (sourceEntries.isNotEmpty()) {
                TSectionCard(title = "Playback by source") {
                    val maxSrc = sourceEntries.maxOf { it.value }.coerceAtLeast(1L)
                    for ((id, millis) in sourceEntries) {
                        StatBarLine(sources.getValue(id), millis, maxSrc)
                    }
                }
            }
        }

        if (data.unallocatedMillis > 0L) {
            Text(
                "${watchDurationClean(data.unallocatedMillis)} of this total has no recent date detail.",
                color = look.quiet,
                style = ThystType.caption,
            )
        }
    }
    Text(
        "Only time playing inside ThystTV Desktop is counted locally. Browser playback is excluded. Daily detail and streaks cover the last 366 days.",
        color = look.quiet,
        style = ThystType.caption,
    )
}

/** Round an hourly chart peak up to a clean human-readable ceiling (e.g. 30 min, 1 h, 2 h, 3 h, 4 h). */
private fun niceAxisCeiling(peakMillis: Long): Long {
    val minutes = ((peakMillis + 59_999L) / 60_000L).coerceAtLeast(1L)
    val niceMinutes = when {
        minutes <= 10L -> 10L
        minutes <= 30L -> ((minutes + 9L) / 10L) * 10L
        minutes <= 60L -> 60L
        minutes <= 240L -> ((minutes + 59L) / 60L) * 60L
        else -> ((minutes + 119L) / 120L) * 120L
    }
    return niceMinutes * 60_000L
}

@Composable
private fun MetricTile(
    label: String,
    value: String,
    detail: String,
    modifier: Modifier = Modifier,
    accent: Boolean = false,
) {
    val look = LocalLook.current
    Column(
        modifier
            .clip(ThystShape.lg)
            .background(if (accent) look.highlight else look.card)
            .border(1.dp, if (accent) look.accent.copy(alpha = 0.4f) else look.line, ThystShape.lg)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(label, color = if (accent) look.accent else look.quiet, style = ThystType.overline, maxLines = 1)
        Text(value, color = look.text, style = ThystType.metric, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(detail, color = look.quiet, style = ThystType.caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun StatBarLine(label: String, elapsed: Long, maxValue: Long) {
    val look = LocalLook.current
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, color = look.text, style = ThystType.bodySmall, modifier = Modifier.weight(1f).padding(end = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(watchDurationClean(elapsed), color = look.text, style = ThystType.tabular.copy(fontWeight = FontWeight.SemiBold), maxLines = 1)
        }
        Box(Modifier.fillMaxWidth().height(5.dp).clip(ThystShape.pill).background(look.control)) {
            Box(
                Modifier
                    .fillMaxWidth((elapsed.toFloat() / maxValue).coerceIn(0.02f, 1f))
                    .fillMaxHeight()
                    .clip(ThystShape.pill)
                    .background(look.accent.copy(alpha = 0.85f)),
            )
        }
    }
}
