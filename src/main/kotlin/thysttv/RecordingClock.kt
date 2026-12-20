package thysttv

import kotlinx.serialization.json.*

/**
 * Where a Twitch recording is, on Twitch's timeline. When a streamer's connection drops, the recording leaves that
 * time out, but the video's own clock runs on. From there the player is seconds or minutes ahead of the playlist, which
 * is what the length, chat, chapters and other devices count in, and what the player itself looks a target up in.
 *
 * So when the player arrives later than it was sent, or its clock jumps, that isn't progress. It goes into [ahead].
 */
internal class RecordingClock(private val now: () -> Long = { System.nanoTime() / 1_000_000L }) {
    /** How far the player's clock is ahead of the recording at this point. */
    var ahead = 0L
        private set
    private var position = 0L
    private var at = 0L
    private var goal = 0L
    private var sentAt = 0L
    private var arriving = false

    /** The player was sent to [target]. [known] when its clock is sure to be [ahead] there as well. */
    fun sent(target: Long, known: Boolean = false) {
        if (!known) ahead = 0
        position = target
        goal = target
        sentAt = now()
        arriving = true
    }

    /** The player's clock says [player]. Returns the position in the recording. */
    fun update(player: Long): Long {
        val time = now()
        val here = player - ahead
        if (arriving) {
            val past = here - goal
            when {
                // Just after a jump this can still be where the player came from.
                past !in -STEP..STEP && time - sentAt < SETTLE -> return position
                past > STEP -> { ahead += past; arriving = false }
                // Waiting at the target while loading, or on the way to it from a little before.
                else -> { position = here; if (past >= MOVED) arriving = false }
            }
        } else {
            val moved = here - position
            if (moved in -STEP..STEP + (time - at).coerceAtMost(10_000) * FASTEST) position = here else ahead += moved
        }
        at = time
        return position
    }

    private companion object {
        const val STEP = 1_500L
        const val SETTLE = 500L
        const val MOVED = 20L
        const val FASTEST = 3
    }
}

/** Whether the player has [position] on its own clock in memory. [state] is mpv's `demuxer-cache-state`. */
internal fun inMemory(state: String?, position: Long): Boolean {
    val root = try { state?.let(Json::parseToJsonElement) as? JsonObject } catch (_: IllegalArgumentException) { null } ?: return false
    fun JsonObject.millis(key: String) = (get(key) as? JsonPrimitive)?.doubleOrNull?.let { (it * 1000).toLong() }
    return (root["seekable-ranges"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        .any { position in (it.millis("start") ?: Long.MAX_VALUE)..(it.millis("end") ?: Long.MIN_VALUE) }
}
