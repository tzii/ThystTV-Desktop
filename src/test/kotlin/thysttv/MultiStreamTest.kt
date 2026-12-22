package thysttv

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.*
import kotlin.test.*

class MultiPlacesTest {
    private val stage = IntSize(1600, 900)

    private fun check(places: List<IntRect>, stage: IntSize) {
        for (place in places) assertTrue(place.left >= 0 && place.top >= 0 && place.right <= stage.width + 1 && place.bottom <= stage.height + 1, "$place on $stage")
        for ((i, one) in places.withIndex()) for (other in places.drop(i + 1)) assertFalse(one.overlaps(other), "$one and $other")
    }

    @Test fun everyLookFitsEveryStage() {
        for (size in listOf(stage, IntSize(2560, 1440), IntSize(1000, 1300), IntSize(560, 300), IntSize(3440, 1000)))
            for (look in MultiLook.entries) for (count in 1..4) for (large in 0 until count) {
                val places = multiPlaces(count, look, large, size, 4)
                assertEquals(count, places.size)
                check(places, size)
                if (look == MultiLook.Focus) assertTrue(places.all { fitted(it.width, it.height).width <= fitted(places[large].width, places[large].height).width })
            }
        assertTrue(multiPlaces(2, MultiLook.Grid, 0, IntSize.Zero, 4).isEmpty())
    }

    @Test fun picturesAreAsLargeAsTheyCanBe() {
        assertEquals(listOf(2 to 0, 802 to 0, 2 to 452, 802 to 452), multiPlaces(4, MultiLook.Grid, 0, stage, 4).map { it.left to it.top })
        // No bars between the rows of a high window.
        multiPlaces(4, MultiLook.Grid, 0, IntSize(1600, 1400), 4).let { assertEquals(4, it[2].top - it[0].bottom) }
        // Next to each other in a wide window, one above the other in a high one.
        assertEquals(1, multiPlaces(2, MultiLook.Grid, 0, IntSize(3000, 900), 4).map { it.top }.distinct().size)
        assertEquals(2, multiPlaces(2, MultiLook.Grid, 0, IntSize(900, 1200), 4).map { it.top }.distinct().size)
        // The third stands in the middle of its row.
        multiPlaces(3, MultiLook.Grid, 0, stage, 4)[2].let { assertEquals(it.left, stage.width - it.right) }
    }
}

class WorthLoadingTest {
    private fun quality(name: String, height: Int?, rate: Long = 1) = TwitchQuality(name, "https://x/$name", height, bitrate = rate, audioOnly = height == null)
    private val all = listOf(quality("1080p60", 1080), quality("720p60", 720), quality("720p", 720), quality("480p", 480), quality("360p", 360), quality("160p", 160), quality(AUDIO_QUALITY, null))
    private fun best(pixels: Int, most: Int = 0) = worthLoading(all, pixels, most).first().name

    @Test fun aSmallPictureLoadsLess() {
        assertEquals("1080p60", best(1440))
        assertEquals("1080p60", best(840))
        assertEquals("720p60", best(747))
        assertEquals("480p", best(480))
        assertEquals("360p", best(300))
        assertEquals("160p", best(90))
    }

    @Test fun theViewersLimitCounts() {
        assertEquals("480p", best(1440, 480))
        assertEquals("360p", best(300, 480))
        assertEquals("1080p60", worthLoading(all.take(1), 300, 480).single().name)
        assertEquals(AUDIO_QUALITY, worthLoading(all.takeLast(1), 300).single().name)
    }
}

@OptIn(InternalCoroutinesApi::class, ExperimentalCoroutinesApi::class)
class StreamTileTest {
    private class FakeDeck(var card: Boolean?, val fails: () -> Boolean) : StreamDeck {
        val played = mutableListOf<String>()
        override fun hardware() = card
        var heard = 0; var paused = false; var ended = false; var stopped = false; var closed = false
        override suspend fun play(address: String) { check(!closed); played += address; stopped = false; paused = false; ended = false; delay(1_000); if (fails()) error("no") }
        override fun pause(paused: Boolean) { this.paused = paused }
        override fun sound(volume: Int, even: Boolean) { check(!closed); heard = volume }
        override fun lost() = ended
        override fun loading() = false
        override fun loadedMillis() = 0L
        override fun captions(wanted: Boolean) {}
        override fun stop() { stopped = true; heard = 0 }
        override fun close() { closed = true }
    }

    /** Runs with a clock that only moves when nothing is left to do. */
    private class Time : CoroutineDispatcher(), Delay {
        var now = 0L
        private var order = 0L
        private val due = java.util.PriorityQueue<Triple<Long, Long, Runnable>>(compareBy({ it.first }, { it.second }))
        override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) { due += Triple(now, order++, block) }
        override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
            due += Triple(now + timeMillis, order++, Runnable { with(continuation) { resumeUndispatched(Unit) } })
        }
        override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: kotlin.coroutines.CoroutineContext): DisposableHandle {
            val entry = Triple(now + timeMillis, order++, block); due += entry
            return DisposableHandle { due -= entry }
        }
        fun pass(millis: Long) {
            val end = now + millis
            Snapshot.sendApplyNotifications()
            while (true) {
                val next = due.peek()?.takeIf { it.first <= end } ?: break
                due.poll(); now = maxOf(now, next.first); next.third.run()
                Snapshot.sendApplyNotifications()
            }
            now = end
        }
    }

    private val time = Time()
    private val scope = CoroutineScope(time + SupervisorJob())
    private val made = mutableListOf<FakeDeck>()
    private var failing = false
    private var card: Boolean? = true
    private var offline = false
    private val decks = StreamDecks { FakeDeck(card) { failing }.also { made += it } }
    private val streams = TwitchStreams(proxy = { PlaylistProxy() }, get = { HelixReply(if (offline) 404 else 200, listOf(1080, 720, 480, 360).joinToString("\n", "#EXTM3U\n") {
        "#EXT-X-STREAM-INF:BANDWIDTH=${it * 1000},RESOLUTION=1x$it,FRAME-RATE=60\nhttps://video.example/$it.m3u8" }) },
        gql = TwitchGql { HelixReply(200, """{"data":{"streamPlaybackAccessToken":{"value":"{}","signature":"s"}}}""") })
    private val multi = MultiStream(scope, decks) { StreamTile(TwitchMedia(it.play, streams, { time.now }), decks) { time.now } }
    private fun item(login: String) = HelixItem(HelixKind.STREAM, login, login, broadcasterId = "1", login = login, live = true)
    private val StreamTile.deck get() = shown as FakeDeck?

    @AfterTest fun end() { multi.close(); scope.cancel() }

    private fun open(vararg names: String, pixels: Int = 700): List<StreamTile> {
        multi.set(80, false, false, 0)
        val tiles = names.map { assertNotNull(multi.add(item(it))) }
        tiles.forEach { it.pixels = pixels }
        time.pass(1_500)
        return tiles
    }

    @Test fun onlyOneIsHeard() {
        val (a, b) = open("a", "b")
        assertEquals(listOf(80, 0), listOf(a, b).map { it.deck!!.heard })
        multi.activate(b)
        time.pass(10)
        assertEquals(listOf(0, 80), listOf(a, b).map { it.deck!!.heard })
        assertEquals("720p60", b.quality?.name)
        assertNull(multi.add(item("A")), "The same channel twice")
        open("c", "d")
        assertNull(multi.add(item("e")), "Too many")
    }

    @Test fun aStreamThatLostTheGraphicsCardStartsAgain() {
        val (tile) = open("a")
        time.pass(5_000)
        val first = tile.deck!!
        first.card = null
        time.pass(5_000)
        assertSame(first, tile.deck)
        first.card = false
        time.pass(5_000)
        val second = tile.deck!!
        assertNotSame(first, second)
        assertTrue(first.stopped)
        // Not over and over, and not at all where the card can't play it to begin with.
        time.pass(3_000)
        second.card = false
        time.pass(30_000)
        assertSame(second, tile.deck)
        time.pass(40_000)
        assertNotSame(second, tile.deck)
    }

    @Test fun theDecoderStartsAgainAtMostOnceAMinute() {
        var now = 0L
        val watch = DecoderWatch { now }
        fun ask(decoder: String?, times: Int = 1) = (1..times).count { now += 1_000; watch.lost(onGraphicsCard(decoder)) }
        assertEquals(0, ask("no", 5), "It never was on the graphics card")
        assertEquals(0, ask("d3d11va") + ask("no") + ask("d3d11va") + ask(null, 5), "Only for a moment, or without a picture")
        assertEquals(1, ask("no", 50))
        assertEquals(1, ask("d3d11va-copy", 50))
        watch.opened()
        assertEquals(0, ask("no", 100))
    }

    @Test fun aCardThatCannotPlayItIsLeftAlone() {
        card = false
        val (tile) = open("a")
        val deck = tile.deck
        time.pass(200_000)
        assertSame(deck, tile.deck)
        assertEquals(1, made.sumOf { it.played.size })
    }

    @Test fun anotherSizeLoadsAnotherQualityBehindThePicture() {
        val (a) = open("a", pixels = 300)
        val small = a.deck!!
        a.pixels = 1000
        time.pass(1_000)
        assertNull(a.coming, "The window may still be changing")
        time.pass(1_000)
        assertNotNull(a.coming)
        assertSame(small, a.shown)
        assertEquals(80, small.heard)
        time.pass(1_500)
        assertEquals("1080p60", a.quality?.name)
        assertNull(a.coming)
        assertTrue(small.stopped && !small.closed)
        assertEquals(80, a.deck!!.heard)
        // The first player is used again instead of a third one.
        a.pixels = 300
        time.pass(9_000)
        assertSame(small, a.shown)
        assertEquals(2, made.size)
    }

    @Test fun aFailedChangeKeepsThePicture() {
        val (a) = open("a", pixels = 300)
        val small = a.deck!!
        failing = true
        a.pixels = 1000
        time.pass(5_000)
        assertSame(small, a.shown)
        assertNull(a.problem)
        failing = false
        time.pass(70_000)
        assertEquals("1080p60", a.quality?.name)
    }

    @Test fun aBrokenStreamComesBack() {
        val (a) = open("a")
        a.deck!!.ended = true
        time.pass(3_000)
        assertEquals("720p60", a.quality?.name)
        assertFalse(a.deck!!.ended)
        offline = true
        a.deck!!.ended = true
        time.pass(3_000)
        assertNull(a.shown)
        assertEquals("This channel is offline.", a.problem)
        offline = false
        a.reload()
        time.pass(2_000)
        assertNotNull(a.shown)
        assertNull(a.problem)
    }

    @Test fun askingAgainWhileItLoadsIsNotForgotten() {
        failing = true
        val (a) = open("a")
        time.pass(40_000)
        while (a.coming == null) time.pass(100)
        val before = made.sumOf { it.played.size }
        a.reload()
        time.pass(1_000)
        assertEquals(before + 1, made.sumOf { it.played.size }, "At once and not after half a minute")
        failing = false
        time.pass(1_100)
        assertNotNull(a.shown)
        // Nor is it done twice.
        val loads = made.sumOf { it.played.size }
        a.reload()
        time.pass(1_200)
        a.reload()
        time.pass(10_000)
        assertEquals(loads + 1, made.sumOf { it.played.size })
    }

    @Test fun aShortPauseGoesOnAndALongOneStartsAtNow() {
        val (a, b) = open("a", "b")
        val first = a.deck!!
        multi.pause(true)
        time.pass(5_000)
        assertTrue(first.paused && b.deck!!.paused)
        multi.pause(false)
        time.pass(100)
        assertFalse(first.paused)
        assertEquals(1, first.played.size)
        multi.pause(true)
        time.pass(60_000)
        multi.pause(false)
        time.pass(1_500)
        assertEquals(4, made.sumOf { it.played.size })
        assertFalse(a.deck!!.paused)
    }

    @Test fun unseenStreamsRestButTheHeardOneGoesOn() {
        val (a, b) = open("a", "b")
        multi.rest(true)
        time.pass(1_500)
        assertNotNull(a.shown)
        assertNull(b.shown)
        multi.rest(false)
        time.pass(1_500)
        assertNotNull(b.shown)
    }

    @Test fun removingAndReplacingLeavesNothingBehind() {
        val (a, b) = open("a", "b")
        multi.remove(a)
        time.pass(100)
        assertSame(b, multi.active)
        assertEquals(80, b.deck!!.heard)
        multi.replace(b, item("c"))
        time.pass(1)
        multi.tiles.single().pixels = 700
        time.pass(2_000)
        assertEquals("c", multi.active?.item?.login)
        assertEquals(80, multi.active!!.deck!!.heard)
        multi.close()
        assertTrue(made.all { it.closed })
        time.pass(5_000)
    }

    @Test fun leavingWhileAnotherQualityLoadsClosesBothPlayers() {
        val (a, b) = open("a", "b", pixels = 300)
        a.pixels = 1000
        b.pixels = 1000
        while (a.coming == null || b.coming == null) time.pass(100)
        multi.remove(a)
        time.pass(1)
        assertNull(a.shown ?: a.coming)
        assertEquals(1, made.count { !it.closed && it !== b.shown && it !== b.coming }, "One is kept for later")
        multi.close()
        time.pass(5_000)
        assertTrue(made.all { it.closed })
    }

    @Test fun replacingOneThatIsNotHeardKeepsTheSound() {
        val (a, b) = open("a", "b")
        multi.activate(b)
        multi.replace(a, item("c"))
        time.pass(10)
        assertSame(b, multi.active)
        assertEquals(80, b.deck!!.heard)
    }

    @Test fun aTakenOverPlayerIsReplacedByOneThatKeepsLess() {
        multi.set(80, false, false, 0)
        val media = TwitchMedia(TwitchPlay(item("a")), streams, { time.now })
        val rich = FakeDeck(true) { false }
        multi.adopt(media, rich)
        multi.active!!.pixels = 700
        time.pass(100)
        assertSame<Any?>(rich, multi.active!!.shown)
        assertEquals(80, rich.heard)
        time.pass(70_000)
        assertNotSame<Any?>(rich, multi.active!!.shown)
        assertTrue(rich.stopped)
    }
}
