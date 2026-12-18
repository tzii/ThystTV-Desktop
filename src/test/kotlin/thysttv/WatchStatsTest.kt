package thysttv

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WatchStatsTest {
    private val live = DemoLibrary.live
    private val vod = DemoLibrary.vod

    private fun withSnapshot(block: (Path) -> Unit) {
        val root = Files.createTempDirectory("thysttv-stats-test-")
        try {
            block(root.resolve("stats.txt"))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun countsElapsedTimeAcrossPlaysWithoutClippingToMediaDuration() {
        val empty = WatchStats()
        val once = empty.add(live, 17_950L)
        val played = once.add(vod, 3_123L).add(live, 100L).add(vod, 800L)
        assertEquals(0L, empty.totalMillis)
        assertEquals(17_950L, once.totalMillis)
        assertEquals(18_050L, played.millisFor(live))
        assertEquals(3_923L, played.millisFor(vod))
        assertEquals(21_973L, played.totalMillis)
    }

    @Test fun invalidInputAndCounterOverflowNeverInflateTime() {
        val stats = WatchStats().add(vod, 123L)
        for (invalid in listOf(0L, -1L, Long.MIN_VALUE, Long.MAX_VALUE)) {
            assertEquals(stats, stats.add(live, invalid))
        }
        assertEquals(stats, stats.add(live.copy(id = "unknown"), 700L))
        assertEquals("No data", watchDuration(0L))
        assertEquals("<1 s", watchDuration(123L))
        assertEquals("1 min 2 s", watchDuration(62_111L))
        assertEquals("2 h 1 min 3 s", watchDuration(7_263_000L))
    }

    @Test fun snapshotsRoundTripAndReplaceRatherThanAccumulate() = withSnapshot { file ->
        val store = WatchStatsStore(file)
        val stats = WatchStats().add(live, 9_750L).add(vod, 14_850L)
        assertEquals(WatchStats(), store.load())
        assertTrue(store.save(stats))
        assertTrue(store.save(stats))
        assertEquals(stats, WatchStatsStore(file).load())
        assertTrue(store.save(WatchStats()))
        assertEquals(WatchStats(), store.load())
        assertEquals(1L, Files.list(file.parent).use { it.count() })
        assertFalse(WatchStatsStore(file.resolve("bad-parent")).save(stats))
    }

    @Test fun malformedOversizedDuplicateAndOutOfBoundsSnapshotsAreRejected() = withSnapshot { file ->
        val header = "thysttv-local-watch-stats/1"
        for (text in listOf(
            "", "unknown/2\nlive-demo=9999", "$header\nlive-demo=oops",
            "$header\nlive-demo=-1", "$header\nvod-demo=5\nvod-demo=6",
            "$header\nunknown=50", "$header\nvod-demo=${Long.MAX_VALUE}", "x".repeat(4097)
        )) {
            Files.writeString(file, text)
            assertEquals(WatchStats(), WatchStatsStore(file).load())
        }
    }
}
