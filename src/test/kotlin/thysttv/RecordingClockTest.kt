package thysttv

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
        clock.sent(61_250_000, known = true)
        time += 600
        assertEquals(61_251_000, play(61_250_000 + ahead, 1))
        assertEquals(ahead, clock.ahead)
    }

    @Test fun crossingAGapOrStallingIsNoProgress() {
        clock.sent(0)
        time += 600
        assertEquals(7_000, play(0, 7))
        assertEquals(7_000 + 1_000, play(7_000 + 120_000, 1).also { time += 100 }, "The clock jumped two minutes")
        assertEquals(120_000, clock.ahead)
        time += 20_000
        assertEquals(8_100, clock.update(128_100), "Waited for data")
    }

    @Test fun openingMayReportTheStartFirst() {
        clock.sent(50_000)
        time += 600
        clock.update(0)
        time += 600
        assertEquals(51_000, play(50_000, 1))
        assertEquals(0, clock.ahead)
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
