package thysttv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Density
import androidx.compose.ui.use
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class ChatHighlightsTest {
    private val pages = AtomicInteger()
    private val requests = AtomicInteger()
    private var broken = false
    private fun line(id: Int, second: Int) = TwitchChatLine("m$id", "1", "bob", "x", null, null, null, replayPositionMs = second * 1_000L, login = "bob")

    /** Twitch's pages hold 55 messages and start a little before what was asked for. */
    private fun chat(length: Int, rate: (Int) -> Int): List<TwitchChatLine> {
        var id = 0
        return (0 until length).flatMap { second -> List(rate(second)) { line(id++, second) } }
    }
    private fun highlights(chat: List<TwitchChatLine>) = highlights { offset ->
        val from = (chat.indexOfFirst { it.replayPositionMs!! >= offset * 1_000 }.let { if (it < 0) chat.size else it } - 3).coerceAtLeast(0)
        VodCommentPage(chat.drop(from).take(55), (from + 55).takeIf { it < chat.size }?.toString())
    }
    private fun highlights(page: (Long) -> VodCommentPage?) = ChatHighlights(1, ChatPace(most = 100_000), pages = { offsets ->
        requests.incrementAndGet()
        pages.addAndGet(offsets.size)
        if (broken) throw HelixException("gone")
        offsets.map(page)
    })
    private fun saved(chat: List<TwitchChatLine>) = ChatHighlights(saved = { chat.asSequence().map { it.replayPositionMs!! } })
    private fun ChatHighlights.found(length: Int) = runBlocking { load(length * 1_000L); state.value }

    @Test fun findsWhereABigChatWentWildWithoutReadingItAll() {
        // Five hours, twice as busy in the second half, which must not count as a moment by itself.
        val length = 18_000
        val wild = listOf(3_600 until 3_690, 12_000 until 12_090)
        val chat = chat(length) { second -> (if (second < length / 2) 3 else 6) * if (wild.any { second in it }) 5 else 1 }
        val found = highlights(chat).found(length)
        assertEquals(2, found.moments.size, "${found.moments}")
        for ((moment, range) in found.moments.zip(wild)) {
            assertTrue(moment.positionMillis / 1_000 in range.first - 60..range.first + 60, "$moment")
            assertTrue(moment.times in 4f..6f, "$moment")
        }
        assertEquals(1f, found.done)
        assertEquals(240, found.curve.size)
        assertTrue(found.curve.all { it in 0f..1f })
        assertTrue(pages.get() <= 701, "${pages.get()} pages, all of it would be ${chat.size / 55}")
        assertTrue(requests.get() <= 90, "${requests.get()} requests")
    }

    @Test fun aQuietChatIsReadWhole() {
        val chat = chat(7_200) { if (it in 5_000 until 5_040) 1 else if (it % 60 == 0) 1 else 0 }
        val found = highlights(chat).found(7_200)
        assertEquals(1, found.moments.size, "${found.moments}")
        assertTrue(found.moments.single().positionMillis in 4_940_000..5_000_000)
        assertTrue(pages.get() < 25, "${pages.get()}")
    }

    @Test fun pendingPagesDoNotGrowTheFirstBatches() = runBlocking {
        val pending = CompletableDeferred<Unit>()
        val initial = java.util.concurrent.ConcurrentLinkedQueue<Int>()
        val highlights = ChatHighlights(pace = ChatPace(most = 100_000)) { offsets ->
            // Hold all four workers at their first request after the single probe.
            if (offsets.first() > 0 && !pending.isCompleted) {
                initial.add(offsets.size)
                if (initial.size == 4) pending.complete(Unit)
                pending.await()
            }
            offsets.map { VodCommentPage(listOf(line(it.toInt(), it.toInt())), "more") }
        }
        withTimeout(5_000) { highlights.load(3_600_000) }
        assertEquals(listOf(1, 1, 1, 1), initial.toList())
    }

    @Test fun anEvenChatAndTheHellosAtTheStartAreNoHighlights() {
        val found = highlights(chat(7_200) { if (it < 90) 20 else 2 }).found(7_200)
        assertEquals(emptyList(), found.moments)
        assertTrue(found.curve.isNotEmpty())
    }

    @Test fun aChatThatIsOverBeforeAPageIsStillCounts() {
        val found = highlights(chat(3_600) { if (it in 1_800 until 1_860) 50 else 12 }).found(3_600)
        assertEquals(1f, found.done)
        assertTrue(found.moments.single().positionMillis in 1_740_000..1_810_000, "${found.moments}")
    }

    @Test fun withoutChatThereIsNothing() {
        val found = highlights(emptyList()).found(3_600)
        assertEquals(ChatHighlights.State(done = 1f, lengthMillis = 3_600_000), found)
        assertTrue(pages.get() <= 12, "${pages.get()}")
    }

    @Test fun givesUpWhenTwitchDoesntAnswerAndGoesOnLater() {
        broken = true
        val highlights = highlights(chat(7_200) { 3 })
        assertTrue(highlights.found(7_200).failed)
        assertTrue(requests.get() <= 24, "${requests.get()}")
        broken = false
        val found = highlights.found(7_200)
        assertFalse(found.failed)
        assertEquals(1f, found.done)
        val asked = pages.get()
        highlights.found(7_200)
        assertEquals(asked, pages.get(), "Nothing is read twice")
    }

    @Test fun aPageThatIsMissingInAnAnswerIsAskedForAgain() {
        val chat = chat(3_600) { if (it in 2_000 until 2_040) 12 else 3 }
        val refused = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
        val found = highlights { offset ->
            // Every page fails once, and one of them always.
            if (offset == 1_000L || refused.add(offset)) null
            else VodCommentPage(chat.dropWhile { it.replayPositionMs!! < offset * 1_000 }.take(55), "more")
        }.found(3_600)
        assertFalse(found.failed)
        assertEquals(1f, found.done, "One gap doesn't matter")
        assertTrue(found.moments.single().positionMillis in 1_940_000..2_010_000, "${found.moments}")
    }

    @Test fun emptyPagesOfABusyTwitchAreNoSilence() {
        val chat = chat(3_600) { if (it in 2_000 until 2_040) 12 else 3 }
        val whole = highlights(chat).found(3_600)
        val refused = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
        val found = highlights { offset ->
            if (offset % 60 != 0L && refused.add(offset)) VodCommentPage(emptyList(), null)
            else (chat.indexOfFirst { it.replayPositionMs!! >= offset * 1_000 } - 3).coerceAtLeast(0).let { VodCommentPage(chat.drop(it).take(55), "more") }
        }.found(3_600)
        assertTrue(refused.size > 20, "${refused.size}")
        assertEquals(whole, found)
    }

    @Test fun onlySoManyPagesAreAskedForInAWhile() = runBlocking {
        val pace = ChatPace(most = 6, withinMillis = 200)
        val began = System.nanoTime()
        repeat(3) { pace.take(4) }
        assertTrue((System.nanoTime() - began) / 1_000_000 in 199..5_000)
    }

    @Test fun aSavedChatIsThereAtOnce() {
        val found = saved(chat(3_600) { if (it in 2_000 until 2_040) 6 else 1 }).found(3_600)
        assertTrue(found.moments.single().positionMillis in 1_960_000..2_000_000)
        assertEquals(1f, found.done)
    }

    @Test fun aBurstOfOneSecondIsNotLostBetweenPages() {
        val found = highlights(chat(3_600) { if (it == 125) 60 else 0 }).found(3_600)
        assertTrue(found.moments.single().busiestMillis in 123_000L..125_000L, "${found.moments}")
    }

    @Test fun momentsOfAVeryLongRecordingAreWhereTheyWereSeen() {
        val length = 172_660
        val found = saved(chat(length) { if (it >= length - 6) 30 else if (it % 20 == 0) 1 else 0 }).found(length)
        assertTrue(found.moments.last().busiestMillis in (length - 6) * 1_000L until length * 1_000L, "${found.moments}")
    }

    @Test fun aRecordingThatGrewIsReadOn() {
        val chat = chat(7_200) { if (it in 5_000 until 5_060) 20 else 2 }
        val highlights = highlights(chat)
        assertEquals(3_600_000L, highlights.found(3_600).lengthMillis)
        val before = pages.get()
        val found = highlights.found(7_200)
        assertEquals(1, found.moments.size, "${found.moments}")
        assertTrue(pages.get() - before <= 190, "Only the new half: ${pages.get() - before}")
    }

    @Test fun chatThatArrivesLateInAGrowingRecordingIsFound() {
        val whole = chat(5_400) { if (it in 3_400 until 3_440) 12 else 1 }
        var there = whole.filter { it.replayPositionMs!! < 3_300_000 }
        val highlights = highlights { offset ->
            val from = (there.indexOfFirst { it.replayPositionMs!! >= offset * 1_000 }.let { if (it < 0) there.size else it } - 3).coerceAtLeast(0)
            VodCommentPage(there.drop(from).take(55), (from + 55).takeIf { it < there.size }?.toString())
        }
        assertEquals(emptyList(), highlights.found(3_600).moments)
        there = whole
        assertEquals(1, highlights.found(5_400).moments.size)
    }

    @Test fun theOrderIsCoarseFirstAndLeavesNothingOut() {
        for (count in listOf(1, 7, 16, 700)) assertEquals((0 until count).toList(), ChatHighlights.coarseFirst(count).sorted())
        assertEquals(listOf(0, 16, 32), ChatHighlights.coarseFirst(40).take(3))
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun theCurveIsOnTheSeekBarUnlessSpoilersAreHidden() {
        val highlights = saved(chat(7_200) { second -> 2 + second / 1_800 + if (second in 3_000 until 3_060 || second in 5_500 until 5_580) 14 else 0 })
        runBlocking { highlights.load(7_200_000) }
        fun draw(shield: Boolean, with: ChatHighlights?) = ImageComposeScene(1100, 700, Density(1f)) {
            SpikeUi("Recording", true, false, false, {}, {}, {}, {}, positionMillis = 2_400_000, durationMillis = 7_200_000, onSeek = {},
                spoilerShield = shield, localFile = true, highlights = with, chapters = listOf("Chess" to 0L, "Just Chatting" to 4_000_000L), onChapter = {}) { Box(it.background(Color(0xff28bc74))) }
        }.use { it.render().encodeToData()!!.bytes }
        val shown = draw(false, highlights)
        System.getenv("THYSTTV_REVIEW")?.let { Files.write(Path.of(it, "highlights.png"), shown) }
        // The button is there in both, so only the curve makes the difference.
        assertFalse(shown.contentEquals(draw(false, saved(emptyList()))))
        assertContentEquals(draw(true, null), draw(true, highlights))
        System.getenv("THYSTTV_REVIEW")?.let { folder ->
            ImageComposeScene(320, 260, Density(1f)) { MaterialLook { Column { HighlightsList(highlights.state.value, {}) {} } } }
                .use { Files.write(Path.of(folder, "list.png"), it.render().encodeToData()!!.bytes) }
        }
    }
}

@androidx.compose.runtime.Composable
private fun MaterialLook(content: @androidx.compose.runtime.Composable () -> Unit) =
    androidx.compose.material3.MaterialTheme(colorScheme = LocalLook.current.scheme) { Box(Modifier.background(LocalLook.current.raised)) { content() } }
