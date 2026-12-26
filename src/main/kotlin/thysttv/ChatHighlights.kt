package thysttv

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Where the chat of a recording was busiest. A big channel's chat is far too much to read whole, so it is sampled all
 * over the recording: a page tells how fast people wrote at one point. A quiet chat comes in few pages anyway and is
 * read completely that way.
 */
@Stable
internal class ChatHighlights private constructor(
    private val saved: (() -> Sequence<Long>)?, private val retryMillis: Long, private val pace: ChatPace,
    private val pages: suspend (List<Long>) -> List<VodCommentPage?>,
) {
    /** A chat that is on this PC: when its messages were written. */
    constructor(saved: () -> Sequence<Long>) : this(saved, 0, ChatPace.shared, { emptyList() })
    /** [pages] gives the pages at these offsets in the same order, with null for one that couldn't be read. */
    constructor(retryMillis: Long = 3_000, pace: ChatPace = ChatPace.shared, pages: suspend (offsetSeconds: List<Long>) -> List<VodCommentPage?>) :
        this(null, retryMillis, pace, pages)

    /** [positionMillis] is a little before people reacted at [busiestMillis]. They wrote [times] as much as around then. */
    data class Moment(val positionMillis: Long, val times: Float, val busiestMillis: Long)
    data class State(
        /** How busy the chat was from the start to the end, each from 0 to 1. */
        val curve: List<Float> = emptyList(),
        val moments: List<Moment> = emptyList(),
        val done: Float = 0f,
        val failed: Boolean = false,
        /** How much of the recording this is about. */
        val lengthMillis: Long = 0,
    )
    val state = MutableStateFlow(State())

    /** Grows whenever the viewer asks for them. Nothing is read before. */
    var asked by mutableIntStateOf(0)
        private set
    fun ask() { asked++ }

    private val lock = Any()
    /** Messages in every second of the recording, or -1 where that isn't known. */
    private var seconds = IntArray(0)

    /** Reads what isn't known yet. It goes on where it was when it was stopped. */
    suspend fun load(lengthMillis: Long): Unit = withContext(Dispatchers.Default) {
        val length = (lengthMillis / 1_000).coerceIn(1, TWITCH_MAX_RESUME_MS / 1_000).toInt()
        val step = maxOf(LEAST_STEP, length / MOST_PAGES + 1)
        synchronized(lock) {
            val known = seconds.size
            if (known < length) {
                // The chat of a stream that goes on may not have been there up to its end, so the silence there is looked at again.
                val until = seconds.indexOfLast { it > 0 } + 1
                seconds = seconds.copyOf(length).also { it.fill(-1, until) }
            }
            if (saved != null) {
                seconds.fill(0)
                for (at in saved()) (at / 1_000).toInt().takeIf { it in seconds.indices }?.let { seconds[it]++ }
            }
        }
        state.value = look(length, step)
        val order = coarseFirst((length + step - 1) / step).iterator()
        val answered = AtomicInteger()
        /** In-flight pages may already cover the rest of a quiet chat. Grow batches only as answers arrive. */
        fun claim(): List<Int> = synchronized(lock) {
            val most = (1 + answered.get() / AT_ONCE).coerceAtMost(TOGETHER)
            buildList {
                while (size < most && order.hasNext()) {
                    val from = order.next() * step
                    if (rate(from, minOf(from + step, length)) == null) add(from)
                }
            }
        }
        val failures = AtomicInteger()
        suspend fun next(): Boolean {
            val wanted = claim().ifEmpty { return false }
            val received = read(wanted) { state.value = look(length, step) }
            answered.addAndGet(received)
            if (received > 0) failures.set(0) else failures.incrementAndGet()
            return failures.get() < MOST_FAILURES
        }
        // The first page alone, because it tells whether there is a chat at all.
        if (next()) coroutineScope { repeat(AT_ONCE) { launch { while (failures.get() < MOST_FAILURES && next()) {} } } }
        // A few gaps don't matter, because the curve goes on between its neighbours.
        state.value = look(length, step).let { if (failures.get() >= MOST_FAILURES) it.copy(failed = true) else it.copy(done = 1f) }
    }

    /** Asks up to three times for what is missing. Returns the number of pages received. */
    private suspend fun read(wanted: List<Int>, changed: () -> Unit): Int {
        var missing = wanted
        for (attempt in 0..2) {
            if (attempt > 0) delay(retryMillis shl (attempt - 1))
            pace.take(missing.size)
            val pages = try { pages(missing.map { it.toLong() }) } catch (_: HelixException) { continue }
            missing = synchronized(lock) { missing.filterIndexed { i, from -> !take(from, pages.getOrNull(i)) } }
            changed()
            if (missing.isEmpty()) break
        }
        return wanted.size - missing.size
    }

    /**
     * Whether this is an answer. Twitch gives the last messages even for a time after them, so where a chat has any, an
     * empty page is no silence: Twitch was asked too much, which it doesn't say.
     */
    private fun take(from: Int, page: VodCommentPage?): Boolean {
        if (page == null || page.lines.isEmpty() && seconds.any { it > 0 }) return false
        add(from, page)
        return true
    }

    /** A page starts at or before what was asked for. Its first and last second can go on in other pages. */
    private fun add(asked: Int, page: VodCommentPage) {
        val at = page.lines.mapNotNull { line -> line.replayPositionMs?.let { (it / 1_000).toInt() } }.sorted()
        if (at.isEmpty()) { if (page.next == null) fill(asked, seconds.size); return }
        val first = at.first()
        val last = at.last()
        val from = minOf(asked, if (first == 0) 0 else first + 1)
        val until = if (page.next == null) seconds.size else last
        if (until > from) {
            fill(from, until)
            for (second in at) if (second in from until minOf(until, seconds.size)) seconds[second]++
        }
        // More may have come in the first and last second, but a burst in one of them must not get lost.
        for (second in setOf(first, last)) if (second in seconds.indices) {
            val seen = at.count { it == second }
            if (seen >= at.size.toFloat() / (last - first + 1)) seconds[second] = maxOf(seconds[second], seen)
        }
        // So busy that the page was over at once. How fast it filled still tells how busy it was there.
        val pace = at.filter { it >= asked }.ifEmpty { at }.groupingBy { it }.eachCount().values.max()
        for (second in asked until minOf(asked + LEAST_KNOWN, seconds.size)) if (seconds[second] < 0) seconds[second] = pace
    }

    private fun fill(from: Int, until: Int) { for (second in from.coerceAtLeast(0) until until.coerceAtMost(seconds.size)) seconds[second] = 0 }

    /** Messages a second and how many seconds that comes from, or null when too little is known. */
    private fun rate(from: Int, until: Int): Pair<Float, Int>? {
        var known = 0
        var messages = 0
        for (second in from until until) if (seconds[second] >= 0) { known++; messages += seconds[second] }
        return if (known < minOf(LEAST_KNOWN, until - from)) null else messages.toFloat() / known to known
    }

    private fun look(length: Int, step: Int): State = synchronized(lock) {
        val parts = List((length + step - 1) / step) { rate(it * step, minOf((it + 1) * step, length)) }
        val known = parts.indices.filter { parts[it] != null }
        val done = known.size.toFloat() / parts.size
        if (known.all { parts[it]!!.first == 0f }) return@synchronized State(done = done, lengthMillis = length * 1_000L)
        val rates = FloatArray(parts.size)
        var after = 0
        for (i in parts.indices) {
            while (after < known.size && known[after] < i) after++
            val right = known.getOrNull(after)
            val left = if (right == i) i else known.getOrNull(after - 1)
            rates[i] = when {
                left == null -> parts[right!!]!!.first
                right == null || left == right -> parts[left]!!.first
                else -> (parts[left]!!.first * (right - i) + parts[right]!!.first * (i - left)) / (right - left)
            }
        }

        // Chats grow and shrink over hours, so a moment is compared with what was usual around it.
        val around = (AROUND / step).coerceAtLeast(2)
        class Peak(val part: Int, val times: Float, val score: Float)
        val peaks = known.mapNotNull { i ->
            val (rate, seen) = parts[i]!!
            if (i * step < GREETINGS) return@mapNotNull null
            val near = rates.copyOfRange((i - around).coerceAtLeast(0), (i + around + 1).coerceAtMost(rates.size)).also { it.sort() }
            val usual = maxOf(near[near.size / 2], 1f / step)
            val expected = usual * seen
            // A few messages more are chance, above all in a small chat.
            if (rate < usual * 1.6f || (rate - usual) * seen < 4 * sqrt(expected + 1)) null
            else Peak(i, rate / usual, (rate - usual) / sqrt(usual + .05f))
        }.sortedByDescending { it.score }
        val most = (length / 600).coerceIn(3, MOST_MOMENTS)
        val chosen = ArrayList<Peak>()
        for (peak in peaks) if (chosen.size < most && chosen.none { abs(it.part - peak.part) * step < APART }) chosen += peak

        val points = minOf(CURVE, rates.size)
        val rough = List(points) { p -> (p * rates.size / points until maxOf((p + 1) * rates.size / points, p * rates.size / points + 1)).maxOf { rates[it] } }
        // One raid or giveaway must not flatten everything else.
        val top = rough.sorted().let { minOf(it.last(), maxOf(it[it.size / 2] * 6, it[it.size * 9 / 10])) }.coerceAtLeast(.0001f)
        State(rough.map { (it / top).coerceAtMost(1f) }, chosen.sortedBy { it.part }.map {
            val at = busiest(it.part * step, minOf((it.part + 1) * step, length))
            Moment((at - LEAD).coerceAtLeast(0) * 1_000L, it.times, at * 1_000L)
        }, done, lengthMillis = length * 1_000L)
    }

    /** Where the busiest few seconds begin. A part of a long recording can be minutes, of which only some were seen. */
    private fun busiest(from: Int, until: Int): Int =
        (from..maxOf(from, until - LEAST_KNOWN)).maxBy { start -> (start until minOf(start + LEAST_KNOWN, until)).sumOf { seconds[it].coerceAtLeast(0) } }

    companion object {
        /** Requests at once. */
        private const val AT_ONCE = 4
        /** Pages in one request. Twitch refuses 40. */
        private const val TOGETHER = 10
        private const val MOST_FAILURES = 4
        private const val MOST_PAGES = 700
        private const val MOST_MOMENTS = 10
        private const val CURVE = 240
        // All in seconds.
        private const val LEAST_STEP = 20
        private const val LEAST_KNOWN = 3
        private const val AROUND = 900
        private const val APART = 120
        /** Everybody says hello at the start. */
        private const val GREETINGS = 120
        /** People write after something happened. */
        private const val LEAD = 25

        /** Every 16th first, then what is between them, so that the whole curve is there soon and gets finer. */
        internal fun coarseFirst(count: Int): List<Int> = buildList(count) {
            addAll(0 until count step 16)
            for (gap in listOf(8, 4, 2, 1)) addAll(gap until count step gap * 2)
        }
    }
}

/**
 * Twitch gives out about 70 to 100 pages of recorded chat in ten seconds. After that they are empty for a while, for the
 * chat next to the video too, so this stays below it and leaves some for that one.
 */
internal class ChatPace(private val most: Int = 60, private val withinMillis: Long = 10_000, private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private val turn = Mutex()
    private val taken = ArrayDeque<Long>()

    /** Waits until [pages] more may be asked for. */
    suspend fun take(pages: Int) = turn.withLock {
        repeat(pages) {
            while (true) {
                val now = clock()
                while (taken.isNotEmpty() && now - taken.first() >= withinMillis) taken.removeFirst()
                if (taken.size < most) { taken.addLast(now); break }
                delay(withinMillis - (now - taken.first()))
            }
        }
    }

    companion object { val shared = ChatPace() }
}

/** Asks for the highlights when it is first opened, and lists them. */
@Composable
internal fun HighlightsButton(highlights: ChatHighlights, onJump: (Long) -> Unit) {
    val state by highlights.state.collectAsState()
    var open by remember { mutableStateOf(false) }
    Box {
        TIconButton(TIcon.Stats, tr("Highlights"), active = highlights.asked > 0, size = 32.dp, iconSize = 17.dp, strokeWidth = 2.0f) {
            if (highlights.asked == 0) highlights.ask()
            open = true
        }
        DropdownMenu(open, { open = false }) {
            HighlightsList(state, retry = { highlights.ask() }) { open = false; onJump(it) }
        }
    }
}

@Composable
internal fun HighlightsList(state: ChatHighlights.State, retry: () -> Unit, onJump: (Long) -> Unit) {
    val look = LocalLook.current
    val note = Modifier.widthIn(max = 280.dp).padding(horizontal = 12.dp, vertical = 6.dp)
    Text(tr("Highlights"), note, color = look.text, style = ThystType.title)
    Text(when {
        state.failed -> tr("The chat couldn’t be read.")
        state.done < 1f -> tr("Reading the chat… {0}%", (state.done * 100).toInt())
        state.curve.isEmpty() -> tr("This recording has no chat.")
        state.moments.isEmpty() -> tr("The chat was about the same all the time.")
        else -> tr("When people wrote the most")
    }, note, color = look.quiet, style = ThystType.caption)
    if (state.failed) DropdownMenuItem({ Text(tr("Retry")) }, retry, MenuRow)
    for (moment in state.moments) DropdownMenuItem(
        { Text(clockText(moment.positionMillis) + "   " + tr("{0}× the usual chat", "%.1f".format(textLocale, moment.times)), style = ThystType.bodySmall) },
        { onJump(moment.positionMillis) }, MenuRow,
    )
}
