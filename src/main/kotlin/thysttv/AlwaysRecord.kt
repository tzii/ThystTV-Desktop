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
) {
    /** [ours] is false for one that the viewer started. */
    private class Recorded(var download: TwitchDownload, var ours: Boolean, var times: Int = 1, var endedAt: Long? = null)
    /** By the stream's own id, so that one the viewer stopped isn't started again but the next one is. */
    private val recorded = LinkedHashMap<String, Recorded>()

    /** Looks once. Returns what it started. */
    suspend fun look(channels: List<HelixItem>, quality: String, folder: Path): List<TwitchDownload> {
        leaveSpace()
        if (channels.isEmpty()) return emptyList()
        val streams = try { live(channels.map { it.broadcasterId }) } catch (_: HelixException) { return emptyList() }
        return streams.mapNotNull { stream ->
            val last = recorded[stream.id]
            val running = running(stream)
            if (running != null) {
                if (last == null) recorded[stream.id] = Recorded(running, false) else if (last.download !== running) { last.download = running; last.ours = false }
                return@mapNotNull null
            }
            if (last != null) {
                // Someone who takes it off the list doesn't want it either.
                if (last.download.stop.isCompleted || last.download !in downloads.all || last.times >= TIMES) return@mapNotNull null
                val ended = last.endedAt ?: clock().also { last.endedAt = it }
                if (clock() - ended < AGAIN_MS) return@mapNotNull null
            }
            if (withContext(Dispatchers.IO) { space(folder) } < SPACE) return@mapNotNull null
            try { playable(stream.login) } catch (_: HelixException) { return@mapNotNull null } catch (_: PlaybackUnavailable) { return@mapNotNull null }
            // It can have been started by hand meanwhile. The next look sees that.
            if (running(stream) != null) return@mapNotNull null
            val download = downloads.start(DownloadRequest(stream, quality), folder)
            if (last == null) recorded[stream.id] = Recorded(download, true) else { last.download = download; last.ours = true; last.times++; last.endedAt = null }
            while (recorded.size > KEPT) recorded.remove(recorded.keys.first())
            download
        }
    }

    private fun running(stream: HelixItem) = downloads.all.firstOrNull { it.live && it.active && it.item.broadcasterId == stream.broadcasterId }

    /** Nobody may be there to notice that the disk fills up. */
    private suspend fun leaveSpace() {
        for (one in recorded.values.filter { it.ours && it.download.active && !it.download.stop.isCompleted }) {
            val folder = one.download.target.parent ?: continue
            if (withContext(Dispatchers.IO) { space(folder) } >= LEFT) continue
            one.download.message = tr("The disk is almost full, so the recording ended there.")
            downloads.stop(one.download)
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
        private const val KEPT = 500

        fun freeSpace(folder: Path): Long = try {
            generateSequence(folder.toAbsolutePath()) { it.parent }.firstOrNull { Files.isDirectory(it) }?.let { Files.getFileStore(it).usableSpace } ?: 0
        } catch (_: IOException) { 0 }
    }
}
