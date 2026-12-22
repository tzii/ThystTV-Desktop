package thysttv

/** Values of the quality setting besides a quality's name. */
internal const val AUTO_QUALITY = ""
internal const val BEST_QUALITY = "best"

/**
 * Picks the best quality the connection can keep up with. Starts with the best one, goes down when playback keeps
 * stopping to load, and tries a better one again after it has run well for a while. Kept across streams.
 */
internal class AutoQuality(private val clock: () -> Long = { System.nanoTime() / 1_000_000L }) {
    /** Bits per second that worked, or null as long as nothing had to give. */
    private var cap: Long? = null
    private var patience = PATIENCE
    private var openedAt = clock()
    private var steadySince = clock()
    private var raisedAt: Long? = null
    private var last = clock()
    /** Time and length of each moment spent loading. */
    private val stalls = ArrayDeque<Pair<Long, Long>>()
    /** Time and end of what is loaded, in milliseconds of the video. */
    private val loaded = ArrayDeque<Pair<Long, Long>>()
    /** What was loaded when playback stopped the last time, or null while it runs. */
    private var stoppedAt: Long? = null
    /** When playback stopped the last few times. */
    private val stops = ArrayDeque<Long>()

    fun pick(qualities: List<TwitchQuality>): TwitchQuality? {
        val video = qualities.filterNot { it.audioOnly }
        val most = cap ?: return video.firstOrNull() ?: qualities.firstOrNull()
        // By bitrate: a small source can need less than a larger picture that Twitch made from it.
        val known = video.filter { it.bitrate != null }.sortedByDescending { it.bitrate }
        return known.firstOrNull { it.bitrate!! <= most } ?: known.lastOrNull() ?: video.lastOrNull() ?: qualities.firstOrNull()
    }

    /** Something was opened, or the viewer went elsewhere in it. Loading is normal then. */
    fun opened() {
        val now = clock()
        openedAt = now
        steadySince = now
        last = now
        forget()
    }

    private fun forget() {
        stalls.clear()
        loaded.clear()
        stops.clear()
        stoppedAt = null
    }

    /**
     * To be called about twice a second while something should be playing. [loading] is whether the player stands still
     * to load, and [end] up to where the video is loaded, in milliseconds. True when [pick] now gives another quality.
     *
     * The speed that mpv reports doesn't help: of a live stream it is only how fast the broadcast is made, and it keeps
     * its last value while nothing arrives. How much video arrives in how much time does tell what the connection can do.
     */
    fun watch(playing: TwitchQuality, qualities: List<TwitchQuality>, loading: Boolean, end: Long): Boolean {
        val now = clock()
        val passed = now - last
        last = now
        // The player was paused or the computer slept. That time says nothing about the connection.
        if (passed > 2_000) {
            steadySince += passed
            raisedAt = raisedAt?.plus(passed)
            forget()
            return false
        }
        if (now - openedAt < SETTLE) return false
        loaded.addLast(now to end)
        while (now - loaded.first().first > 12_000) loaded.removeFirst()
        if (loading) {
            stalls.addLast(now to passed)
            steadySince = now
            if (stoppedAt == null) { stoppedAt = end; stops.addLast(now) }
        } else stoppedAt = null
        while (stalls.isNotEmpty() && now - stalls.first().first > 30_000) stalls.removeFirst()
        while (stops.isNotEmpty() && now - stops.first() > 30_000) stops.removeFirst()
        val bitrate = playing.bitrate ?: return false
        val video = qualities.filter { !it.audioOnly && it.bitrate != null }.sortedByDescending { it.bitrate }

        // Once can be a hiccup of the network or the broadcaster. It is too slow when it stops although video arrives.
        val arrives = loading && (stops.size > 1 || end > (stoppedAt ?: end))
        if (arrives && stalls.sumOf { it.second } >= 3_000) {
            val time = now - loaded.first().first
            val share = if (time < 3_000) 0.0 else (end - loaded.first().second).coerceAtLeast(0).toDouble() / time
            // Next to nothing: the connection or the stream is gone, which another quality doesn't help.
            if (share < .1) return false
            val lower = video.filter { it.bitrate!! < bitrate }
            val next = lower.firstOrNull { it.bitrate!! <= bitrate * share * .9 } ?: lower.lastOrNull() ?: return false
            // The better one was tried too early, so wait longer the next time.
            if (raisedAt?.let { now - it < 120_000 } == true) patience = (patience * 2).coerceAtMost(LONGEST)
            raisedAt = null
            cap = next.bitrate
            return true
        }
        if (raisedAt?.let { now - it >= 120_000 } == true) { raisedAt = null; patience = PATIENCE }
        if (cap == null || now - steadySince < patience) return false
        if (playing == qualities.firstOrNull { !it.audioOnly }) { cap = null; return false }
        val higher = video.lastOrNull { it.bitrate!! > bitrate }
        cap = if (higher == null || higher == video.first()) null else higher.bitrate
        if (higher == null) return false
        raisedAt = now
        return true
    }

    private companion object {
        const val SETTLE = 5_000L
        const val PATIENCE = 60_000L
        const val LONGEST = 16 * 60_000L
    }
}
