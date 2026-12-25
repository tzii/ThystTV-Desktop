package thysttv

import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.abs

/**
 * Buffers live chat messages with monotonic timestamps so rewinding a live stream replays chat from the exact
 * playback point instead of spoiling live chat, and snaps straight back when returning to live.
 */
internal class LiveChatRewind(
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val wall: () -> Long = System::currentTimeMillis,
    private val maxBuffered: Int = MAX_BUFFERED,
    private val maxAgeMillis: Long = MAX_AGE_MS,
    /** How much later than it was written a message is shown. */
    private val delay: () -> Long = { 0L },
) {
    private class Entry(val at: Long, var line: TwitchChatLine)

    private val entries = ArrayDeque<Entry>()
    private val byId = HashMap<String, Entry>()
    /** Outlives [prune] so an old message still sitting in IRC's 300-line window is never re-added as new. */
    private val seen = LinkedHashSet<String>()
    private val pendingModeration = ConcurrentLinkedQueue<ChatModerationEvent>()
    private var keepRemoved = false
    private var expectingHistory = true
    private var started = false
    private var bufferedSince: Long? = null

    private var liveOffset: Long? = null
    private var prevEndMillis = -1L
    private var prevEndAt = 0L
    private var prevPositionMillis = -1L
    private var targetAt: Long? = null
    private var rewound = false

    /** Thread-safe hook for IRC moderation events arriving on the IO dispatcher. */
    fun enqueueModeration(event: ChatModerationEvent) {
        pendingModeration.add(event)
    }

    /** Call when the live chat flow restarts (retry or setting toggle). */
    fun resetConnection(keepRemoved: Boolean = this.keepRemoved) {
        this.keepRemoved = keepRemoved
        expectingHistory = true
        if (!keepRemoved) dropRemoved()
    }

    private fun markSeen(id: String): Boolean {
        if (!seen.add(id)) return false
        val limit = maxBuffered * 2
        while (seen.size > limit) seen.remove(seen.first())
        return true
    }

    private fun dropRemoved() {
        val iterator = entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.line.removed) {
                iterator.remove()
                byId.remove(entry.line.id)
            }
        }
    }

    private fun drainModeration(keepRemoved: Boolean) {
        while (true) {
            val event = pendingModeration.poll() ?: break
            when (event) {
                is ChatModerationEvent.DeleteMessage -> {
                    markSeen(event.id)
                    applyModeration(keepRemoved) { it.id == event.id }
                }
                is ChatModerationEvent.ClearUser -> applyModeration(keepRemoved) { it.userId == event.userId }
                ChatModerationEvent.ClearRoom -> applyModeration(keepRemoved) { true }
            }
        }
    }

    private fun applyModeration(keepRemoved: Boolean, predicate: (TwitchChatLine) -> Boolean) {
        if (!keepRemoved) {
            val iterator = entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (!entry.line.notice && predicate(entry.line)) {
                    iterator.remove()
                    byId.remove(entry.line.id)
                }
            }
        } else {
            for (entry in entries) {
                if (!entry.line.removed && !entry.line.notice && predicate(entry.line)) {
                    entry.line = entry.line.copy(removed = true)
                }
            }
        }
    }

    /** Records incoming live chat state, preserving older lines past IRC's 300-line window while reflecting moderation. */
    fun ingest(state: TwitchChatState, keepRemoved: Boolean) {
        this.keepRemoved = keepRemoved
        if (!keepRemoved) dropRemoved()
        drainModeration(keepRemoved)
        val now = clock()
        val nowWall = wall()
        if (!state.online) return
        if (!started && bufferedSince == null) bufferedSince = now

        val historyBatch = expectingHistory
        for (line in state.lines) {
            val existing = byId[line.id]
            if (existing != null) {
                if (existing.line != line) {
                    if (!keepRemoved && line.removed) {
                        entries.remove(existing)
                        byId.remove(line.id)
                    } else {
                        existing.line = line
                    }
                }
                continue
            }
            if (line.id in seen) continue
            val rawAt = if (historyBatch && line.timestamp != null) {
                val age = nowWall - line.timestamp.toEpochMilli()
                if (age > maxAgeMillis) {
                    markSeen(line.id)
                    continue
                }
                now - age.coerceAtLeast(0L)
            } else now
            markSeen(line.id)
            val at = maxOf(rawAt, entries.lastOrNull()?.at ?: Long.MIN_VALUE)
            val entry = Entry(at, line)
            entries.addLast(entry)
            byId[line.id] = entry
            val since = bufferedSince
            if (since == null || at < since) bufferedSince = at
        }

        prune(now)
        started = true
        expectingHistory = false
    }

    private fun prune(now: Long) {
        val cutoff = now - maxAgeMillis
        var pruned = false
        while (entries.size > maxBuffered || (entries.isNotEmpty() && entries.first().at < cutoff)) {
            val oldest = entries.removeFirst()
            byId.remove(oldest.line.id)
            pruned = true
        }
        if (pruned) {
            bufferedSince = entries.firstOrNull()?.at ?: now
        }
    }

    /** Call when playback reloads or leaves live window tracking so stale anchors are cleared. */
    fun clearWindow() {
        liveOffset = null
        prevEndMillis = -1L
        prevEndAt = 0L
        prevPositionMillis = -1L
        targetAt = null
        rewound = false
    }

    /**
     * Tracks the mapping between mpv's stream clock and our monotonic clock without HLS 2-second segment sawtooth
     * or late-segment drift. Call whenever [window] updates.
     */
    fun sync(window: LiveWindow) {
        if (!window.valid || window.endMillis <= 0L) return
        val now = clock()
        val offset = liveOffset
        val jumped = prevEndMillis >= 0L && (
            window.endMillis < prevEndMillis - JUMP_SLACK ||
                window.endMillis - prevEndMillis > (now - prevEndAt).coerceAtLeast(0L) + JUMP_THRESHOLD
            )
        if (offset == null || jumped) {
            liveOffset = now - window.endMillis
            prevEndMillis = window.endMillis
            prevEndAt = now
        } else if (window.endMillis > prevEndMillis) {
            // Within a continuous section, the minimum of (now - end) tracks the freshest segment arrival
            // and ignores stalled/late segments so chat never creeps ahead of the video.
            liveOffset = minOf(offset, now - window.endMillis)
            prevEndMillis = window.endMillis
            prevEndAt = now
        }
        val currentOffset = liveOffset ?: return
        val candidate = (window.positionMillis + currentOffset + LiveWindow.LIVE_SLACK).coerceAtMost(now)
        val sought = prevPositionMillis >= 0L && abs(window.positionMillis - prevPositionMillis) > SEEK_THRESHOLD
        val prevTarget = targetAt
        targetAt = if (!jumped && !sought && prevTarget != null && window.positionMillis >= prevPositionMillis && candidate < prevTarget) {
            prevTarget
        } else candidate
        prevPositionMillis = window.positionMillis

        // Hysteresis near LiveWindow.AT_LIVE avoids flickering between live and replay on each HLS segment.
        rewound = window.rewound(rewound)
    }

    /** Whether replay mode is currently active (sticky across invalid/fallback windows and buffered with hysteresis). */
    fun isRewound(window: LiveWindow?): Boolean = when {
        window == null -> false
        !window.valid -> rewound
        else -> window.rewound(rewound)
    }

    /** True when rewound earlier than any chat kept in memory. */
    fun beforeBuffer(window: LiveWindow): Boolean {
        if (!isRewound(window)) return false
        val at = (targetAt ?: return false) - delay()
        val since = bufferedSince ?: return false
        return at < since
    }

    /** Returns live [liveState] when at live, or the buffered chat slice up to the rewound playback timestamp. */
    fun snapshot(liveState: TwitchChatState, window: LiveWindow?): TwitchChatState {
        drainModeration(keepRemoved)
        if (!isRewound(window)) return liveState
        if (!started && !liveState.online) return liveState
        val at = (targetAt ?: (clock() - (window!!.behindMillis - LiveWindow.LIVE_SLACK).coerceAtLeast(0L))) - delay()
        val end = countUpTo(at)
        val start = maxOf(0, end - VISIBLE)
        val slice = if (start < end) List(end - start) { i -> entries[start + i].line } else emptyList()
        if (liveState.stopped) {
            return liveState.copy(lines = slice)
        }
        if (slice.isEmpty() && window != null && beforeBuffer(window)) {
            return TwitchChatState(tr("No chat was saved for this part of the stream."), emptyList(), online = false, stopped = false, rules = liveState.rules)
        }
        return TwitchChatState(tr("Chat replay"), slice, online = true, stopped = false, rules = liveState.rules)
    }

    private fun countUpTo(at: Long): Int {
        var low = 0
        var high = entries.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (entries[mid].at <= at) low = mid + 1 else high = mid
        }
        return low
    }

    companion object {
        const val MAX_BUFFERED = 20_000
        const val MAX_AGE_MS = 4L * 60 * 60 * 1_000
        const val EXIT_REWIND_MS = 10_000L
        private const val VISIBLE = 300
        private const val JUMP_SLACK = 1_500L
        private const val JUMP_THRESHOLD = 15_000L
        private const val SEEK_THRESHOLD = 2_500L
    }
}
