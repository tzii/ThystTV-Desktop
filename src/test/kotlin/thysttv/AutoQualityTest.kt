package thysttv

import kotlin.test.*

class AutoQualityTest {
    private val all = listOf(1080 to 6_000_000L, 720 to 3_000_000L, 480 to 1_400_000L, 160 to 230_000L)
        .map { (height, rate) -> TwitchQuality("${height}p", "u$height", height, 30, bitrate = rate) } + TwitchQuality(AUDIO_QUALITY, "a", audioOnly = true, bitrate = 160_000)
    private var now = 0L
    private val auto = AutoQuality { now }
    private var playing = all.first()
    // A player at the newest part of a live stream: there is never more to load than what was broadcast.
    private var position = 0.0
    private var end = 4_000.0
    private var edge = 4_000.0
    private var loading = false

    /** Plays for [seconds] over a connection with [speed], and reopens the stream at each change as the app does. */
    private fun play(seconds: Int, speed: Long, qualities: List<TwitchQuality> = all): List<String> = buildList {
        repeat(seconds * 2) {
            now += 500
            edge += 500
            end = (end + 500.0 * speed / (playing.bitrate ?: 1_000_000)).coerceAtMost(edge)
            if (!loading) position = (position + 500).coerceAtMost(end)
            loading = if (loading) end - position < 1_000 else end - position <= 0
            if (auto.watch(playing, qualities, loading, end.toLong())) {
                playing = auto.pick(qualities)!!
                add(playing.name)
                auto.opened()
                position = edge - 4_000
                end = edge - 2_000
                loading = false
            }
        }
    }

    @Test fun startsWithTheBestAndStaysThere() {
        assertEquals("1080p", auto.pick(all)?.name)
        assertEquals(emptyList(), play(600, 7_000_000), "Also when the connection is only a little faster than the stream")
    }

    @Test fun goesDownToWhatTheConnectionCanDo() {
        assertEquals(listOf("480p"), play(40, 2_000_000))
        assertEquals("480p", auto.pick(all)?.name, "The next stream starts there too")
    }

    @Test fun aShortInterruptionOrALostConnectionIsNotTheQualitysFault() {
        play(20, 20_000_000)
        assertEquals(emptyList(), play(10, 0))
        assertEquals(emptyList(), play(30, 20_000_000))
        assertEquals(emptyList(), play(120, 0))
    }

    @Test fun aDipOfAFewSecondsKeepsTheQuality() {
        // Only two seconds are loaded, as right after a change.
        position = 2_000.0
        play(20, 20_000_000)
        assertEquals(emptyList(), play(4, 2_000_000) + play(60, 20_000_000), "A third of the speed for a moment")
        position = end - 2_000
        assertEquals(emptyList(), play(2, 0) + play(10, 20_000_000) + play(2, 0) + play(60, 20_000_000), "Two short dropouts")
    }

    @Test fun goesUpStepByStepAndWaitsLongerAfterAFailure() {
        play(40, 2_000_000)
        assertEquals("480p", playing.name)
        // 720p doesn't work yet, so each attempt comes later than the one before.
        val attempts = play(600, 2_000_000)
        assertTrue(attempts.count { it == "720p" } in 2..4, "$attempts")
        assertEquals("480p", attempts.last())
        assertEquals(listOf("720p", "1080p"), play(1_200, 9_000_000))
        assertEquals("1080p", auto.pick(all)?.name)
    }

    @Test fun neverPicksSoundOnlyAndKeepsTheLowestPicture() {
        playing = all[3]
        assertEquals(emptyList(), play(30, 100_000))
        assertEquals("720p", pickQuality(all, "720p60")?.name)
        assertEquals("1080p", pickQuality(all, BEST_QUALITY)?.name)
        assertEquals(BEST_QUALITY, DesktopSettings(quality = BEST_QUALITY).normalized().quality)
    }

    @Test fun aSourceThatNeedsLessThanASmallerPictureDoesNotReopenForEver() {
        val odd = listOf(all[0].copy(bitrate = 4_000_000), all[1].copy(bitrate = 4_500_000), all[2], all[3].copy(bitrate = null))
        playing = odd[0]
        assertEquals(listOf("480p"), play(40, 2_000_000, odd))
        assertEquals(listOf("1080p"), play(600, 20_000_000, odd))
    }

    @Test fun aPauseIsNotSteadyPlayback() {
        play(40, 2_000_000)
        play(5, 9_000_000)
        now += 600_000
        assertEquals(emptyList(), play(15, 9_000_000))
        assertEquals("720p", play(40, 9_000_000).first())
    }
}
