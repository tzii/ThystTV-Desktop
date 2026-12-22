package thysttv

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentSkipListMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * The whole chat of a recording, for looking something up in it. A saved one is there at once. Twitch only gives out the
 * chat of its videos page by page, so that is read in several places at the same time, and what was found so far shows.
 */
internal class ChatSearch private constructor(private val saved: List<TwitchChatLine>?, private val page: (suspend (Long?, String?) -> VodCommentPage)?, private val retryMillis: Long = 1_000) {
    constructor(saved: List<TwitchChatLine>) : this(saved, null)
    constructor(retryMillis: Long = 1_000, page: suspend (offsetSeconds: Long?, cursor: String?) -> VodCommentPage) : this(null, page, retryMillis)

    /** How much of the chat was read, from 0 to 1, and whether some of it is missing. [step] grows with every page. */
    data class Progress(val done: Float, val step: Int = 0, val gaps: Boolean = false)
    val progress = MutableStateFlow(Progress(if (saved != null) 1f else 0f))

    /** By where in the video they begin. A list is replaced, never changed, so that it is only searched again when there is more in it. */
    private val parts = ConcurrentSkipListMap<Long, List<TwitchChatLine>>().apply { saved?.let { put(0, it) } }
    private val finished = HashSet<Long>()
    private val count = AtomicLong()

    /** Reads everything up to [lengthMillis] that isn't there yet. It goes on where it was when it was stopped. */
    suspend fun load(lengthMillis: Long): Unit = withContext(Dispatchers.Default) {
        val page = page ?: return@withContext
        val all = (0 until (lengthMillis.coerceAtLeast(1) + PART - 1) / PART).toList()
        val next = AtomicInteger()
        var gaps = false
        coroutineScope {
            repeat(AT_ONCE) {
                launch {
                    while (true) {
                        val part = all.getOrNull(next.getAndIncrement())?.times(PART) ?: break
                        if (synchronized(finished) { part in finished }) continue
                        val whole = count.get() < MOST && read(page, part)
                        synchronized(finished) {
                            if (whole) finished += part else gaps = true
                            progress.update { Progress(finished.size.toFloat() / all.size, it.step + 1, gaps) }
                        }
                    }
                }
            }
        }
        progress.update { it.copy(done = 1f, step = it.step + 1, gaps = gaps) }
    }

    private suspend fun read(page: suspend (Long?, String?) -> VodCommentPage, start: Long): Boolean {
        val rows = ArrayList<TwitchChatLine>()
        val ids = HashSet<String>()
        var cursor: String? = null
        do {
            val found = try { retry { if (cursor == null) page(start / 1_000, null) else page(null, cursor) } } catch (_: HelixException) { return false }
            var past = false
            for (line in found.lines) {
                val at = line.replayPositionMs ?: continue
                if (at >= start + PART) past = true
                // Only what is searched and shown is kept, because this can be hundreds of thousands of messages.
                else if (at >= start && ids.add(line.id)) rows += line.copy(emotes = emptyList(), badges = emptyList(), reply = null)
            }
            count.addAndGet(rows.size - (parts[start]?.size ?: 0).toLong())
            parts[start] = rows.toList()
            progress.update { it.copy(step = it.step + 1) }
            cursor = found.next
        } while (cursor != null && !past && count.get() < MOST)
        return cursor == null || count.get() < MOST
    }

    private suspend fun <T> retry(block: suspend () -> T): T {
        repeat(3) { attempt -> try { return block() } catch (_: HelixException) { delay(retryMillis shl attempt) } }
        return block()
    }

    /** Remembers what was found in each part, because parts keep growing while the words stay the same. */
    inner class Finder(words: String, private val sieve: ChatSieve) {
        private val words = words.trim()
        private val found = HashMap<Long, Pair<List<TwitchChatLine>, List<TwitchChatLine>>>()

        /** At most [MOST_FOUND], the first ones of the video. Nothing after [until] is told. */
        fun find(until: Long): List<TwitchChatLine> {
            val result = ArrayList<TwitchChatLine>()
            for ((start, rows) in parts) {
                if (start > until || result.size >= MOST_FOUND) break
                val known = found[start]?.takeIf { it.first === rows }
                    ?: (rows to sieve.shown(rows.filter { !it.notice && (it.text.contains(words, true) || it.author.contains(words, true) || it.login.contains(words, true)) })).also { found[start] = it }
                for (line in known.second) if ((line.replayPositionMs ?: 0) <= until && result.size < MOST_FOUND) result += line
            }
            return result
        }
    }

    companion object {
        const val PART = 600_000L
        const val MOST_FOUND = 1_000
        /** Twitch answers this many without a pause, and more wouldn't make it much faster. */
        private const val AT_ONCE = 4
        private const val MOST = 600_000
    }
}

/** The button above a recorded chat that opens the search. */
internal class ChatSearchSwitch(val open: Boolean, val toggle: () -> Unit)
internal val LocalChatSearch = compositionLocalOf<ChatSearchSwitch?> { null }

/** Takes the place of the chat while something is looked up in it. */
@Composable
internal fun ChatSearchPanel(
    search: ChatSearch, lengthMillis: Long, position: StateFlow<Long>?,
    /** Under the Spoiler Shield nothing is told about the rest of the video. */
    shielded: Boolean, onJump: (Long) -> Unit, modifier: Modifier = Modifier, rules: ChatRulesStore = ChatRulesStore.shared,
) {
    val look = LocalLook.current
    var words by remember(search) { mutableStateOf("") }
    val asked = words.trim().takeIf { it.length >= 2 }
    var found by remember(search) { mutableStateOf<List<TwitchChatLine>?>(null) }
    val progress by search.progress.collectAsState()
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    val place = LocalChatPlace.current
    SideEffect { place.fade?.empty = false }
    // The length of a stream that goes on grows, but what is asked for now is what is there now.
    val length by rememberUpdatedState(lengthMillis)
    if (asked != null) LaunchedEffect(search) { search.load(length) }
    val shielding by rememberUpdatedState(shielded)
    LaunchedEffect(search, asked, rules.rules) {
        if (asked == null) { found = null; return@LaunchedEffect }
        delay(150)
        val finder = search.Finder(asked, ChatSieve(rules.rules))
        val reached = (position ?: MutableStateFlow(0L)).map { if (shielding) it / 1_000 * 1_000 else Long.MAX_VALUE }.distinctUntilChanged()
        combine(search.progress, reached) { _, until -> until }.conflate().collect { until ->
            found = withContext(Dispatchers.Default) { finder.find(until) }
            // Everything that comes in meanwhile is one change.
            delay(300)
        }
    }
    Column(modifier.fillMaxSize().clip(ThystShape.sm).background(if (place.floats) look.page.copy(alpha = .94f) else Color.Transparent).padding(6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TwitchInput(words, tr("Find in this chat"), Modifier.fillMaxWidth().focusRequester(focus), { words = it.take(100) }) {}
        val rows = found
        val reading = progress.done < 1f && asked != null
        Text(when {
            asked == null -> tr("A word or a name. Click a message to go there.")
            rows == null -> tr("Searching…")
            reading -> tr("{0} found, {1}% searched", rows.size, (progress.done * 100).toInt())
            rows.isEmpty() -> tr("Nobody wrote that.")
            rows.size >= ChatSearch.MOST_FOUND -> tr("The first {0}", rows.size)
            else -> tr("{0} found", rows.size)
        } + (if (progress.gaps && !reading && asked != null) " " + tr("A part of the chat couldn’t be read.") else "") +
            (if (shielded && asked != null) " " + tr("Only up to where you are, because of the Spoiler Shield.") else ""), color = look.quiet, style = ThystType.caption)
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            items(rows.orEmpty(), key = { it.id }) { line -> FoundMessage(line, asked.orEmpty()) { onJump(line.replayPositionMs ?: 0) } }
        }
    }
}

@Composable
private fun FoundMessage(line: TwitchChatLine, words: String, onClick: () -> Unit) {
    val look = LocalLook.current
    val text = remember(line, words, look) {
        buildAnnotatedString {
            withStyle(SpanStyle(color = look.quiet)) { append(timeLabel(line.replayPositionMs ?: 0)); append("  ") }
            withStyle(SpanStyle(color = look.readable(Color((line.color ?: defaultNameColor(line.author)) or 0xff000000.toInt())), fontWeight = FontWeight.SemiBold)) { append(line.author) }
            append("  ")
            val at = line.text.indexOf(words, ignoreCase = true).takeIf { words.isNotEmpty() } ?: -1
            // A long message shows from a little before the word.
            val from = if (at > 80) at - 40 else 0
            if (from > 0) append("…")
            if (at < 0) append(line.text) else {
                append(line.text, from, at)
                withStyle(SpanStyle(background = look.accent.copy(alpha = .35f))) { append(line.text, at, at + words.length) }
                append(line.text, at + words.length, line.text.length)
            }
        }
    }
    Text(text, Modifier.fillMaxWidth().clip(ThystShape.xs).clickable(onClickLabel = tr("Go there"), onClick = onClick).padding(horizontal = 6.dp, vertical = 5.dp),
        color = look.text, style = ThystType.bodySmall, maxLines = 4, overflow = TextOverflow.Ellipsis)
}
