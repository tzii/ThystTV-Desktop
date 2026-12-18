package thysttv

import kotlinx.coroutines.*

/**
 * One video's progress in the folder a signed-in viewer shares between devices. That folder can be slow or missing, so
 * it is never touched on the UI thread and never holds up playback. Positions only move forward there, as on Android.
 */
internal class SharedVodProgress(
    private val scope: CoroutineScope,
    private val progress: TwitchVodSessionProgress,
    private val session: TwitchSession,
    private val video: String,
) {
    private var written: TwitchResumePoint? = null
    private var ended = false
    private var job: Job? = null

    /** Null without a chosen folder, and as soon as the viewer signs out. */
    private fun folder() = if (progress.permitsFolder(session)) progress.folder.useFor(session.userId) else null

    /** Where another device got to, when that is far enough ahead to be worth asking about. */
    suspend fun offer(currentMillis: Long, durationMillis: Long): TwitchSharedVodOffer? = withContext(Dispatchers.IO) {
        val use = folder() ?: return@withContext null
        (use.journal.latest(session.userId, video, durationMillis) as? ResumeFolderProgress.Position)
            ?.let { TwitchSharedVodOffer(use.root, it.positionMillis) }?.takeIf { it.usable(currentMillis, durationMillis) }
    }

    fun save(positionMillis: Long, durationMillis: Long) {
        ended = false
        val point = TwitchResumePoint(positionMillis, durationMillis)
        if (!TwitchResumeFolderJournal.isResumable(positionMillis, durationMillis)) return
        queue { if (point != written && it.journal.checkpoint(session.userId, video, positionMillis, durationMillis)) written = point }
    }

    fun complete() {
        if (ended) return
        ended = true
        queue { if (!it.journal.complete(session.userId, video)) ended = false }
    }

    /** Writes happen one at a time and in order. */
    private fun queue(write: (WindowsResumeFolderSettings.Use) -> Unit) {
        val previous = job
        job = scope.launch(Dispatchers.IO) {
            previous?.join()
            folder()?.let(write)
        }
    }

    suspend fun settle() { job?.join() }
}
