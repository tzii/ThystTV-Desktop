package thysttv

import java.nio.file.Files
import java.time.LocalDate
import kotlin.test.*

class TwitchWatchLogTest {
    private val today = LocalDate.of(2026, 12, 18)
    private fun stream(id: String, name: String, game: String = "1", gameName: String = "Chess") =
        HelixItem(HelixKind.STREAM, "s$id", name, broadcasterId = id, login = name.lowercase(), gameId = game, gameName = gameName)

    @Test fun ranksChannelsAndCategoriesWithinTheRange() {
        val log = TwitchWatchLog()
            .add(stream("1", "Alpha"), 60_000, today.minusDays(40))
            .add(stream("1", "Alpha"), 5_000, today)
            .add(stream("2", "Beta", "2", "Racing"), 20_000, today.minusDays(6))
            .add(stream("1", "AlphaRenamed", "2", "Racing"), 1_000, today)
        assertEquals(listOf("AlphaRenamed" to 66_000L, "Beta" to 20_000L), log.top(StatsRange.ALL, today, categories = false))
        assertEquals(listOf("Beta" to 20_000L, "AlphaRenamed" to 6_000L), log.top(StatsRange.WEEK, today, categories = false))
        assertEquals(listOf("Racing" to 21_000L, "Chess" to 5_000L), log.top(StatsRange.WEEK, today, categories = true))
    }

    @Test fun videosCountForTheirChannelAndBadValuesAreIgnored() {
        val video = HelixItem(HelixKind.VIDEO, "9", "A video title", broadcasterId = "1", login = "alpha")
        val log = TwitchWatchLog().add(stream("1", "alpha"), 2_000, today).add(video, 3_000, today)
        assertEquals(listOf("alpha" to 5_000L), log.top(StatsRange.ALL, today, categories = false))
        assertEquals(listOf("Chess" to 2_000L), log.top(StatsRange.ALL, today, categories = true))
        for (bad in listOf(0L, -1L, Long.MAX_VALUE)) assertSame(log, log.add(video, bad, today))
    }

    @Test fun timeAcrossMidnightCountsForBothDays() {
        val log = TwitchWatchLog().add(stream("1", "Alpha"), 5 * 60_000, today.atTime(0, 2))
        assertEquals(mapOf(today.minusDays(1) to 180_000L, today to 120_000L), log.days.mapValues { it.value.single().millis })
        val noon = TwitchWatchLog().add(stream("1", "Alpha"), 5 * 60_000, today.atTime(12, 0))
        assertEquals(setOf(today), noon.days.keys)
        for (bad in listOf(0L, -1L, Long.MAX_VALUE)) assertTrue(TwitchWatchLog().add(stream("1", "Alpha"), bad, today.atTime(0, 2)).days.isEmpty())
    }

    @Test fun keepsOneYearAndSurvivesARestart() {
        var log = TwitchWatchLog()
        for (day in 0L..370L) log = log.add(stream("1", "Alpha"), 1_000, today.minusDays(370 - day))
        assertEquals(TwitchWatchLog.DAYS, log.days.size)
        assertTrue(today in log.days)
        val dir = Files.createTempDirectory("thysttv-watch")
        try {
            val store = TwitchWatchLogStore(dir.resolve("watch.json"))
            assertTrue(store.save(log))
            assertEquals(log, store.load())
            Files.writeString(dir.resolve("watch.json"), """{"format":"thysttv-twitch-watch/1","days":{"2026-13-01":[],"2026-12-18":[{"n":"ok","ms":5},{"n":"","ms":5},{"n":"x","ms":-5},7]}}""")
            assertEquals(listOf("ok" to 5L), store.load().top(StatsRange.ALL, today, categories = false))
        } finally { dir.toFile().deleteRecursively() }
    }
}
