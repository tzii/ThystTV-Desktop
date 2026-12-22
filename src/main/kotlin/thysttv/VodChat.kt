package thysttv

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Recorded chat that follows the playhead. Pausing, buffering, speed changes and seeks need no
 * special handling: what is visible depends only on the current position. Call from one thread.
 */
internal class VodChat(
    private val growing: Boolean = false,
    private val page: suspend (offsetSeconds: Long?, cursor: String?) -> VodCommentPage,
) {
    private val rows = ArrayList<TwitchChatLine>()
    private val ids = HashSet<String>()
    /** Everything between these positions is loaded. Nothing is loaded while [through] is negative. */
    private var from = 0L
    private var through = -1L
    private var cursor: String? = null
    private var checkedAt = 0L
    private var window = -1 to -1
    private var status = tr("Loading chat…")
    private val current = MutableStateFlow(TwitchChatState(status))
    val state: StateFlow<TwitchChatState> = current

    suspend fun follow(position: () -> Long): Unit = coroutineScope {
        launch { load(position) }
        while (true) {
            publish(position())
            delay(200)
        }
    }

    /** The playhead is outside what is loaded and paging there would take too long. */
    private fun outside(at: Long) = through < 0 || at < from || (cursor != null && at > through + JUMP)

    private suspend fun load(position: () -> Long) {
        var failures = 0
        while (true) {
            val at = position().coerceAtLeast(0)
            val next = cursor
            val restart = outside(at)
            // After a jump, start a little earlier so the view isn't empty.
            val offset = when {
                restart -> (at / 1000 - CONTEXT_SECONDS).coerceAtLeast(0)
                through >= at + AHEAD || next != null -> null
                growing && now() - checkedAt > REFRESH -> through / 1000
                else -> null
            }
            if (offset == null && (next == null || through >= at + AHEAD)) {
                delay(250)
                continue
            }
            try {
                val result = if (offset != null) page(offset, null) else page(null, next)
                if (restart) {
                    rows.clear()
                    ids.clear()
                    window = -1 to -1
                    from = checkNotNull(offset) * 1000
                    through = from
                }
                checkedAt = now()
                add(result)
                failures = 0
                status = READY
                publish(position())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failures++
                status = tr("Couldn’t load chat. Retrying…")
                delay((1_000L shl (failures - 1).coerceAtMost(4)).coerceAtMost(15_000L))
            }
        }
    }

    private fun add(result: VodCommentPage) {
        for (line in result.lines) {
            val at = line.replayPositionMs ?: continue
            if (!ids.add(line.id)) continue
            // Twitch orders comments; keep that order even where two carry the same second.
            val last = rows.lastOrNull()?.replayPositionMs ?: 0L
            rows += if (at < last) line.copy(replayPositionMs = last) else line
        }
        rows.firstOrNull()?.replayPositionMs?.let { from = minOf(from, it) }
        rows.lastOrNull()?.replayPositionMs?.let { through = maxOf(through, it) }
        cursor = result.next
        if (cursor == null && !growing) through = Long.MAX_VALUE
        if (rows.size > KEEP) {
            val dropped = rows.subList(0, rows.size - KEEP)
            dropped.forEach { ids.remove(it.id) }
            dropped.clear()
            // Seeking back past this point loads that part again.
            from = (rows.first().replayPositionMs ?: 0L) + 1
            window = -1 to -1
        }
    }

    private fun publish(at: Long) {
        val end = if (outside(at)) 0 else count(at)
        val next = maxOf(0, end - VISIBLE) to end
        if (next == window && current.value.status == status) return
        window = next
        current.value = TwitchChatState(status, rows.subList(next.first, next.second).toList(), online = status == READY)
    }

    /** How many loaded messages were sent by this position. */
    private fun count(at: Long): Int {
        var low = 0
        var high = rows.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if ((rows[mid].replayPositionMs ?: 0L) <= at) low = mid + 1 else high = mid
        }
        return low
    }

    private fun now() = System.nanoTime() / 1_000_000L

    private companion object {
        val READY get() = tr("Chat replay")
        const val CONTEXT_SECONDS = 8L
        const val AHEAD = 30_000L
        const val JUMP = 60_000L
        const val REFRESH = 5_000L
        const val VISIBLE = 300
        const val KEEP = 4_000
    }
}
