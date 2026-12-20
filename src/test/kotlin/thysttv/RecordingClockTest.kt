package thysttv

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class RecordingClockTest {
    private var time = 0L
    private val clock = RecordingClock { time }

    /** Plays [seconds] from [player] on, as the player's clock counts them. Returns the last position. */
    private fun play(player: Long, seconds: Int): Long {
        var last = 0L
        for (step in 0..seconds * 10) { last = clock.update(player + step * 100); time += 100 }
        return last
    }

    @Test fun anOrdinaryRecordingFollowsThePlayer() {
        clock.sent(60_000)
        time += 3_000
        assertEquals(60_000, clock.update(60_000), "Loading")
        time += 8_000
        assertEquals(70_000, play(60_000, 10))
        // The player still reports where it was for a moment.
        clock.sent(80_000)
        time += 50
        assertEquals(80_000, clock.update(70_100))
        time += 5_000
        assertEquals(81_000, play(80_000, 1))
        clock.sent(71_000)
        time += 50
        assertEquals(71_000, clock.update(81_050))
        time += 600
        assertEquals(72_000, play(71_000, 1))
        assertEquals(0, clock.ahead)
    }

    @Test fun arrivingLaterThanAskedIsAGapInTheRecording() {
        clock.sent(61_258_000)
        time += 900
        assertEquals(61_258_000, clock.update(61_258_000))
        assertEquals(61_268_000, play(61_458_000, 10))
        assertEquals(200_000, clock.ahead)
        // Ten seconds back, on the recording's own timeline.
        clock.sent(61_258_000)
        time += 900
        assertEquals(61_259_000, play(61_458_100, 1))
        // Within what is loaded, the player is sent by its own clock.
        val ahead = clock.ahead
        assertEquals(ahead, clock.aheadAt(61_258_000))
        assertEquals(null, clock.aheadAt(61_250_000), "The gap can be in between")
        clock.sent(61_250_000, ahead, 61_250_000 + ahead)
        time += 600
        assertEquals(61_251_000, play(61_250_000 + ahead, 1))
        assertEquals(ahead, clock.ahead)
    }

    @Test fun crossingAGapOrStallingIsNoProgress() {
        clock.sent(0)
        time += 600
        assertEquals(7_000, play(0, 7))
        assertEquals(7_100 + 1_000, play(7_100 + 120_000, 1).also { time += 100 }, "The clock jumped two minutes")
        assertEquals(120_000, clock.ahead)
        time += 20_000
        assertEquals(8_200, clock.update(128_200), "Waited for data")
        assertEquals(null, clock.aheadAt(5_000))
        assertEquals(120_000, clock.aheadAt(7_500))
        assertEquals(8_500, clock.correct(128_200, 119_700))
        assertEquals(8_600, clock.update(128_300))
    }

    @Test fun aKnownGapShowsWhereThePlayerReallyIs() {
        clock.sent(21_000, ahead = 30_000)
        time += 3_000
        assertEquals(21_000, clock.update(21_000), "Loading")
        // Playback starts with the segment.
        assertEquals(16_000, clock.update(46_000))
        assertEquals(17_000, play(46_000, 1))
        assertEquals(30_000, clock.ahead)
    }

    /** One segment whose first picture is shown at [seconds]. */
    private fun segment(seconds: Double): ByteArray {
        val time = (seconds * 90_000).toLong()
        val sound = ByteArray(188).also { it[0] = 0x47; it[1] = 0x41; it[3] = 0x10; it[6] = 1; it[7] = 0xC0.toByte(); it[11] = 0x80.toByte() }
        val picture = ByteArray(188).also {
            it[0] = 0x47; it[1] = 0x41; it[3] = 0x30; it[4] = 7
            listOf(0, 0, 1, 0xE0, 0, 0, 0x80, 0xC0, 10, 0x31 or (time shr 29 and 14).toInt(), (time shr 22).toInt(), (time shr 14).toInt() or 1, (time shr 7).toInt(), (time shl 1).toInt() or 1)
                .forEachIndexed { i, value -> it[12 + i] = value.toByte() }
        }
        return sound + picture
    }

    private val marked = """
        #EXTM3U
        #EXTINF:10.0,
        0.ts
        #EXTINF:8.0,
        1.ts
        #EXT-X-DISCONTINUITY
        #EXTINF:10.0,
        2.ts
        #EXTINF:10.0,
        3.ts
        #EXT-X-DISCONTINUITY
        #EXTINF:10.0,
        4.ts
        #EXT-X-DISCONTINUITY
        #EXTINF:10.0,
        5.ts
    """.trimIndent()

    @Test fun readsGapsFromThePlaylistAndOneTimeStampForEachPart() = runBlocking<Unit> {
        val asked = mutableListOf<String>()
        val files = mapOf("0.ts" to segment(60.0), "2.ts" to segment(60.0 + 18 + 15), "4.ts" to ByteArray(188), "5.ts" to segment(4.0))
        fun reader(playlist: String): suspend (String, Int) -> ByteArray = { url, _ ->
            val name = url.substringAfterLast('/')
            asked += name
            if (name == "x.m3u8") playlist.toByteArray() else files[name] ?: throw java.io.IOException("No $name")
        }
        val gaps = assertNotNull(RecordingGaps.of("https://cdn.example/x.m3u8", reader(marked)))
        assertEquals(listOf<Long?>(0, 15_000, 15_000, 0), listOf(17_999L, 18_000L, 37_999L, 0L).map { gaps.ahead(it) })
        assertEquals(listOf("x.m3u8", "0.ts", "2.ts"), asked)
        assertEquals(null, gaps.ahead(38_000), "No picture in it")
        assertEquals(null, gaps.ahead(48_000), "The clock started over")
        assertTrue(gaps.covers(57_999))
        assertFalse(gaps.covers(58_000), "Still running")
        assertEquals(listOf<Long?>(0, 15_000, null), listOf(17_900L, 18_100L + 15_000, 60_000L).map { gaps.aheadAfter(17_000, it) })
        asked.clear()
        val whole = assertNotNull(RecordingGaps.of("https://cdn.example/x.m3u8", reader("#EXTM3U\n#EXTINF:10.0,\n0.ts\n#EXTINF:10.0,\n1.ts\n#EXT-X-ENDLIST")))
        assertEquals(0, whole.ahead(15_000))
        assertTrue(whole.covers(99_000))
        assertEquals(listOf("x.m3u8"), asked)
        assertEquals(null, RecordingGaps.of("https://cdn.example/x.m3u8", reader("<html>")))
        assertEquals(null, RecordingGaps.of("https://cdn.example/missing.m3u8", reader(marked)))
    }

    @Test fun openingMayReportTheStartFirst() {
        clock.sent(50_000)
        time += 600
        clock.update(0)
        time += 600
        assertEquals(51_000, play(50_000, 1))
        assertEquals(0, clock.ahead)
    }

    @Test fun readsTheTimeOfMp4Segments() {
        fun box(name: String, vararg numbers: Int) = ByteArray(4) + name.toByteArray() + java.nio.ByteBuffer.allocate(numbers.size * 4).apply { numbers.forEach(::putInt) }.array()
        val init = box("moov") + box("mdhd", 0, 1, 2, 90_000, 5, 6, 7)
        assertEquals(3_000, fragmentTime(init, box("moof") + box("tfdt", 0, 270_000, 0)))
        assertEquals(-1L ushr 32, fragmentTime(box("mdhd", 0, 1, 2, 1_000, 5, 6, 7), box("tfdt", 0, -1, 0)))
        val late = box("mdhd", 1 shl 24, 0, 1, 0, 2, 1_000, 5)
        assertEquals((1L shl 32) + 7, fragmentTime(late, box("tfdt", 1 shl 24, 1, 7)))
        assertEquals(null, fragmentTime(init, box("moof")))
        assertEquals(null, fragmentTime(ByteArray(0), box("tfdt", 0, 1, 2)))
    }

    @Test fun knowsWhatIsInMemory() {
        val state = """{"cache-end":80.5,"seekable-ranges":[{"start":10.0,"end":20.0},{"start":60.0,"end":80.5}]}"""
        assertTrue(inMemory(state, 15_000))
        assertTrue(inMemory(state, 80_500))
        assertFalse(inMemory(state, 30_000))
        assertFalse(inMemory("{}", 1))
        assertFalse(inMemory(null, 1))
        assertFalse(inMemory("broken", 1))
    }
}
