package thysttv

import java.nio.file.Path

/** One instance belongs to one player launch. Local success never clears a pending shared write. */
internal class TwitchVodCheckpointWriter(
    private val now: () -> Long = System::nanoTime,
    private val saveLocal: suspend (TwitchResumePoint) -> Boolean,
    private val sharePosition: suspend (TwitchResumePoint) -> Boolean,
    private val clearLocal: suspend () -> Boolean,
    private val shareCompletion: suspend () -> Boolean,
) {
    private var local: TwitchResumePoint? = null
    private var shared: TwitchResumePoint? = null
    private var localComplete = false
    private var sharedComplete = false
    private var ending = false
    private var lastAttempt = now()

    fun playing() {
        if (!ending) return
        ending = false
        local = null
        shared = null
        localComplete = false
        sharedComplete = false
    }

    suspend fun record(point: TwitchResumePoint?, ended: Boolean, force: Boolean) {
        if (!force && now() - lastAttempt < 10_000_000_000L) return
        if (ended) {
            ending = true
            if (localComplete && sharedComplete) return
            lastAttempt = now()
            if (!localComplete) localComplete = clearLocal()
            if (!sharedComplete) sharedComplete = shareCompletion()
        } else if (point != null && !ending) {
            if (point == local && point == shared) return
            lastAttempt = now()
            if (point != local && saveLocal(point)) local = point
            if (point != shared && sharePosition(point)) shared = point
        }
    }
}

internal data class TwitchSharedVodOffer(val root: Path, val position: Long) {
    /** Use the current playhead, not the one observed while the folder was scanned. */
    fun usable(current: Long, duration: Long?): Boolean =
        duration != null && current >= 0 &&
            TwitchResumeFolderJournal.isResumable(position, duration) && position - current >= 15_000L
}
