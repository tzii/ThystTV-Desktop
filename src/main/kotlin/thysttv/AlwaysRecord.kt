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
    private class Recorded(var download: TwitchDownload, var times: Int = 1, var endedAt: Long? = null)
    /** By the stream's own id, so that one the viewer stopped isn't started again but the next one is. */
    private val recorded = LinkedHashMap<String, Recorded>()

    /** Looks once. Returns what it started. */
    suspend fun look(channels: List<HelixItem>, quality: String, folder: Path): List<TwitchDownload> {
        if (channels.isEmpty()) return emptyList()
        val streams = try { live(channels.map { it.broadcasterId }) } catch (_: HelixException) { return emptyList() }
        return streams.mapNotNull { stream ->
            val last = recorded[stream.id]
            val running = downloads.all.firstOrNull { it.live && it.active && it.item.broadcasterId == stream.broadcasterId }
            if (running != null) {
                if (last == null) recorded[stream.id] = Recorded(running) else last.download = running
                return@mapNotNull null
            }
            if (last != null) {
                if (last.download.stop.isCompleted || last.times >= TIMES) return@mapNotNull null
                val ended = last.endedAt ?: clock().also { last.endedAt = it }
                if (clock() - ended < AGAIN_MS) return@mapNotNull null
            }
            if (withContext(Dispatchers.IO) { space(folder) } < SPACE) return@mapNotNull null
            try { playable(stream.login) } catch (_: HelixException) { return@mapNotNull null } catch (_: PlaybackUnavailable) { return@mapNotNull null }
            val download = downloads.start(DownloadRequest(stream, quality), folder)
            if (last == null) recorded[stream.id] = Recorded(download) else { last.download = download; last.times++; last.endedAt = null }
            while (recorded.size > KEPT) recorded.remove(recorded.keys.first())
            download
        }
    }

    companion object {
        const val EVERY_MS = 60_000L
        /** A stream that goes on after its recording ended by itself is recorded again after this, but not endlessly. */
        const val AGAIN_MS = 120_000L
        const val TIMES = 5
        /** A full disk would take more with it than the recording. */
        const val SPACE = 3_000_000_000L
        private const val KEPT = 500

        fun freeSpace(folder: Path): Long = try {
            generateSequence(folder.toAbsolutePath()) { it.parent }.firstOrNull { Files.isDirectory(it) }?.let { Files.getFileStore(it).usableSpace } ?: 0
        } catch (_: IOException) { 0 }
    }
}
