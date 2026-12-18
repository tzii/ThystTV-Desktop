package thysttv

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WatchStatsDashboardTest {
    private val today = LocalDate.of(2026, 12, 17)
    private fun WatchStats.watch(daysAgo: Long, ms: Long = 1_000L): WatchStats =
        addAt(DemoLibrary.live, ms, today.minusDays(daysAgo).atTime(12, 30).toInstant(ZoneOffset.UTC), ZoneOffset.UTC)

    private fun snapshot(block: (Path, WatchStatsStore) -> Unit) {
        val dir = Files.createTempDirectory("thyst-stats-dashboard-")
        try {
            val file = dir.resolve("watch-stats-v1.txt")
            block(file, WatchStatsStore(file))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun rollingRangesIncludeTodayAndBreakStreaksOnGapsNotRepeatedPlays() {
        val stats = WatchStats().watch(30).watch(29).watch(7).watch(6).watch(5).watch(2).watch(1).watch(1)
        val week = stats.summary(StatsRange.WEEK, today)
        assertEquals(5_000L, week.totalMillis)
        assertEquals(4, week.byDay.size)
        assertEquals(2, week.currentStreak)
        assertEquals(2, week.bestStreak)
        val month = stats.summary(StatsRange.MONTH, today)
        assertEquals(7_000L, month.totalMillis)
        assertEquals(3, month.bestStreak)
        assertEquals(8_000L, stats.summary(StatsRange.ALL, today).totalMillis)
        assertEquals(0, stats.summary(StatsRange.WEEK, today.plusDays(1)).currentStreak)
        assertEquals(3, stats.watch(0).summary(StatsRange.WEEK, today).currentStreak)
    }

    @Test fun midnightBoundaryUsesElapsedTimeNotTheDateOfTheStopEvent() {
        val midnight = today.atStartOfDay().toInstant(ZoneOffset.UTC)
        val yesterday = WatchStats().addAt(DemoLibrary.vod, 3_000, midnight, ZoneOffset.UTC)
        assertEquals(mapOf(today.minusDays(1) to 3_000L), yesterday.summary(StatsRange.WEEK, today).byDay)
        val split = WatchStats().addAt(DemoLibrary.vod, 3_000, midnight.plusMillis(600), ZoneOffset.UTC)
        val details = split.summary(StatsRange.ALL, today)
        assertEquals(mapOf(today.minusDays(1) to 2_400L, today to 600L), details.byDay)
        assertEquals(2_400L, details.byHour[23])
        assertEquals(600L, details.byHour[0])
        assertEquals(23, details.peakHour)
        assertEquals(3_000L, details.totalMillis)
    }

    @Test fun romeDstTransitionsNeverInventOrLoseTime() {
        val zone = ZoneId.of("Europe/Rome")
        fun around(instant: String): WatchSummary {
            val end = Instant.parse(instant)
            return WatchStats().addAt(DemoLibrary.vod, 7_200_000L, end, zone)
                .summary(StatsRange.ALL, end.atZone(zone).toLocalDate())
        }
        val spring = around("2026-03-29T02:00:00Z")
        assertEquals(3_600_000, spring.byHour[1])
        assertEquals(0, spring.byHour[2])
        assertEquals(3_600_000, spring.byHour[3])
        val fall = around("2026-10-25T02:00:00Z")
        assertEquals(7_200_000, fall.byHour[2])
        assertEquals(7_200_000, fall.byHour.sum())
    }

    @Test fun partialHourDstSplitsAtTheNextLocalHour() {
        // Lord Howe jumps from 01:59 to 02:30, not 03:00. End local time is 03:30.
        val zone = ZoneId.of("Australia/Lord_Howe")
        val end = Instant.parse("2026-10-03T16:30:00Z")
        val details = WatchStats().addAt(DemoLibrary.vod, 3_600_000L, end, zone)
            .summary(StatsRange.ALL, end.atZone(zone).toLocalDate())
        assertEquals(1_800_000L, details.byHour[2])
        assertEquals(1_800_000L, details.byHour[3])
    }

    @Test fun v1HistoryHasNoFabricatedDateAndLocalFilesAreAnonymous() = snapshot { file, store ->
        Files.writeString(file, "thysttv-local-watch-stats/1\nlive-demo=8000\nvod-demo=1000")
        val old = store.load()
        assertEquals(9_000, old.totalMillis)
        assertEquals(0L, old.summary(StatsRange.MONTH, today).totalMillis)
        val local = DemoLibrary.vod.copy(id = "local-file", title = "PRIVATE RECORDING.mkv", channel = "Secret name")
        val updated = old.addAt(local, 10_000, today.atTime(12, 0).toInstant(ZoneOffset.UTC), ZoneOffset.UTC)
        assertTrue(store.save(updated))
        assertEquals(updated, store.load())
        assertFalse(Files.readString(file).contains("PRIVATE"))
        assertFalse(Files.readString(file).contains("Secret"))
        assertEquals(9_000, updated.summary(StatsRange.ALL, today).unallocatedMillis)
        assertEquals(10_000, updated.summary(StatsRange.WEEK, today).totalMillis)
    }

    @Test fun dailyRetentionLeavesAllTimeTotalsUntouched() = snapshot { _, store ->
        val stats = WatchStats().watch(366).watch(365).watch(0)
        assertEquals(3_000L, stats.totalMillis)
        assertEquals(2, stats.days.size)
        assertTrue(store.save(stats))
        assertEquals(stats, store.load())
        assertEquals(1_000L, stats.summary(StatsRange.ALL, today).unallocatedMillis)
    }

    @Test fun rejectMismatchedDuplicatedAndCorruptDailyRecords() = snapshot { file, store ->
        val day = "@2026-12-17=9,0,0,9" + ",0".repeat(23)
        val header = "thysttv-local-watch-stats/2\nlive-demo=9"
        for (text in listOf(
            "$header\n$day\n$day", "$header\n${day.replace("17=", "99=")}",
            "$header\n${day.replace("9,0,0,9", "8,0,0,9")}",
            "$header\n${day.replace("9,0,0,9", "10,0,0,10")}",
            "$header\n${day.replace("9,0,0,9", "9,0,0,-1")}",
            "$header\n$day,0", "$header\n@2026-12-17=9", "x".repeat(165_000)
        )) {
            Files.writeString(file, text)
            assertEquals(WatchStats(), store.load())
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun renderNarrowAndWideDashboardWithDeterministicTestData() {
        val stats = WatchStats().watch(5, 460_000).watch(2, 1_500).watch(1, 25_100).watch(0, 3_812_500)
        for (width in listOf(300, 470)) {
            val scene = ImageComposeScene(width, 630)
            try {
                scene.setContent {
                    MaterialTheme(colorScheme = darkColorScheme()) {
                        Surface { WatchStatsContent(stats, today) }
                    }
                }
                scene.render().use { rendered ->
                    requireNotNull(rendered.encodeToData()).use { encoded ->
                        assertTrue(encoded.bytes.size > 6_000)
                        if (width == 470) System.getenv("THYSTTV_SCREENSHOT_DIR")?.let { output ->
                            Files.write(Files.createDirectories(Path.of(output)).resolve("ThystTV-Stats-test-data.png"), encoded.bytes)
                        }
                    }
                }
            } finally {
                scene.close()
            }
        }
    }
}
