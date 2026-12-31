package thysttv

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** Records every stream of the channels that the viewer chose, for as long as ThystTV runs. */
internal class AlwaysRecord(
    private val downloads: TwitchDownloads,
    private val live: suspend (List<String>) -> List<HelixItem> = { TwitchGql().live(it) },
    /** Throws while a stream can't be played, such as in the minutes that Twitch still lists one that has ended. */
    private val playable: suspend (String) -> Unit = { TwitchStreams(TwitchGql()).live(it) },
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val space: (Path) -> Long = ::freeSpace,
    private val historyLimit: Int = 500,
) {
    /** [ours] is false for one that the viewer started. */
    private class Recorded(var download: TwitchDownload, var ours: Boolean, var times: Int = 1, var endedAt: Long? = null)
    /** By the stream's own id, so that one the viewer stopped isn't started again but the next one is. */
    private val recorded = LinkedHashMap<String, Recorded>()

    /** Looks once. Returns what it started. */
    suspend fun look(
        channels: List<HelixItem>, quality: String, folder: Path, limits: Map<String, RecordingLimit> = emptyMap(),
        currentShelf: () -> TwitchShelf = { TwitchShelf(recorded = channels, recordingLimits = limits) },
    ): List<TwitchDownload> {
        val beforeLookup = downloads.all
        leaveSpace()
        if (channels.isEmpty()) return emptyList()
        val streams = try { live(channels.map { it.broadcasterId }) } catch (_: HelixException) { return emptyList() }
        return streams.mapNotNull { stream ->
            matchChannelStarts(stream, beforeLookup)
            if (completed(stream)) return@mapNotNull null
            val last = recorded[stream.id]
            val running = running(stream)
            if (running != null) {
                if (running.idle || (running.streamId != null && running.streamId != stream.id)) return@mapNotNull null
                if (running.streamId == null) running.streamId = stream.id
                if (last == null) remember(stream.id, Recorded(running, false)) else if (last.download !== running) { last.download = running; last.ours = false }
                return@mapNotNull null
            }
            if (last != null) {
                // Someone who takes it off the list doesn't want it either.
                if (last.download !in downloads.all || last.times >= TIMES) return@mapNotNull null
                val ended = last.endedAt ?: clock().also { last.endedAt = it }
                if (clock() - ended < AGAIN_MS) return@mapNotNull null
            }
            try {
                if (withContext(Dispatchers.IO) { space(folder) } < SPACE) return@mapNotNull null
                playable(stream.login)
            } catch (_: HelixException) { return@mapNotNull null }
            catch (_: PlaybackUnavailable) { return@mapNotNull null }
            finally { matchChannelStarts(stream, beforeLookup) }
            // A manual recording may have started and even stopped during the lookup.
            if (completed(stream) || running(stream) != null) return@mapNotNull null
            // The viewer may have changed the rule while Twitch or the disk was answering.
            val shelf = currentShelf()
            if (!shelf.records(stream.broadcasterId)) return@mapNotNull null
            val previous = last?.download ?: downloads.all.firstOrNull { it.streamId == stream.id && it.request.limit != null }
            val limit = previous?.request?.limit ?: shelf.recordingLimits[stream.broadcasterId]
            val alreadySaved = if (previous?.request?.limit != null) previous.request.previousMillis + previous.mark.savedMillis else 0
            val download = downloads.start(DownloadRequest(stream, quality, limit = limit, previousMillis = alreadySaved), folder)
            if (last == null) remember(stream.id, Recorded(download, true)) else { last.download = download; last.ours = true; last.times++; last.endedAt = null }
            download
        }
    }

    /** A direct channel-page recording may already have stopped without ever learning
     * the stream id. Only bind new starts, never a wait or a stop from a prior broadcast. */
    private fun matchChannelStarts(stream: HelixItem, before: List<TwitchDownload>) {
        if (downloads.all === before) return
        for (download in downloads.all) {
            if (download.streamId == null && download.item.kind == HelixKind.CHANNEL && !download.request.wait &&
                download.item.broadcasterId == stream.broadcasterId && download !in before) {
                download.streamId = stream.id
            }
        }
    }

    /** A cap or a manual stop can happen between polls. Keep the decision if the file leaves the list. */
    private fun completed(stream: HelixItem): Boolean {
        fun stopped(download: TwitchDownload) = download.stop.isCompleted || download.limitReached
        if (recorded[stream.id]?.download?.let(::stopped) == true) return true
        val finished = downloads.all.firstOrNull { it.streamId == stream.id && stopped(it) } ?: return false
        remember(stream.id, Recorded(finished, false))
        return true
    }

    private fun remember(id: String, entry: Recorded) {
        recorded[id] = entry
        // Never lose the disk guard for an ongoing automatic recording to make room for history.
        while (recorded.size > historyLimit) {
            val oldest = recorded.entries.firstOrNull { !it.value.ours || !it.value.download.active } ?: break
            recorded.remove(oldest.key)
        }
    }

    private fun running(stream: HelixItem) = downloads.all.firstOrNull { it.live && it.active && it.item.broadcasterId == stream.broadcasterId }

    /** Nobody may be there to notice that the disk fills up. */
    private suspend fun leaveSpace() {
        for (one in recorded.values.filter { it.ours && it.download.active && !it.download.stop.isCompleted }) {
            val folder = one.download.target.parent ?: continue
            if (withContext(Dispatchers.IO) { space(folder) } >= LEFT) continue
            // The final segment or a manual stop can win while the space query is in flight.
            val download = one.download
            if (!download.limitReached) download.stopRecording(tr("The disk is almost full, so the recording ended there."))
        }
    }

    companion object {
        const val EVERY_MS = 60_000L
        /** A stream that goes on after its recording ended by itself is recorded again after this, but not endlessly. */
        const val AGAIN_MS = 120_000L
        const val TIMES = 5
        /** A full disk would take more with it than the recording. */
        const val SPACE = 3_000_000_000L
        const val LEFT = 1_000_000_000L

        fun freeSpace(folder: Path): Long = try {
            generateSequence(folder.toAbsolutePath()) { it.parent }.firstOrNull { Files.isDirectory(it) }?.let { Files.getFileStore(it).usableSpace } ?: 0
        } catch (_: IOException) { 0 }
    }
}
