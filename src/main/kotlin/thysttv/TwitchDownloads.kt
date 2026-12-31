package thysttv

import androidx.compose.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

internal enum class DownloadStatus { Waiting, Running, Paused, Done, Failed }

internal enum class RecordingLimit(val minutes: Int) {
    HalfHour(30), Hour(60), TwoHours(120);

    val millis get() = minutes * 60_000L

    companion object {
        fun of(minutes: Long?) = entries.find { it.minutes.toLong() == minutes }
    }
}

/** What the viewer asked for. A null [to] means up to the end. */
internal data class DownloadRequest(
    val item: HelixItem, val quality: String = "", val from: Long = 0, val to: Long? = null, val chat: Boolean = true,
    /** Start once the channel goes live. */
    val wait: Boolean = false,
    val limit: RecordingLimit? = null,
    /** A retry of the same broadcast may already have saved part of its budget in a separate file. */
    val previousMillis: Long = 0,
) {
    val live get() = item.kind == HelixKind.STREAM || item.kind == HelixKind.CHANNEL
}

/** Everything needed to continue a file after [parts] parts; [shift] and [next] belong to [MediaTimeline]. */
internal data class DownloadMark(val parts: Int = 0, val bytes: Long = 0, val savedMillis: Long = 0, val shift: Long? = null, val next: Long? = null)

/** One saved video, clip or recording, and how far it has come. */
@Stable
internal class TwitchDownload(val id: String, val request: DownloadRequest, target: Path) {
    /** Where it is saved, without the ending. A recording that waited is named after the time it starts. */
    @Volatile var target = target
        internal set
    var status by mutableStateOf(DownloadStatus.Waiting)
    var message by mutableStateOf<String?>(null)
    /** Bytes written to disk; also where a resumed download continues. */
    var bytes by mutableLongStateOf(0L)
    /** Playing time saved so far, and in total when that is known. */
    var savedMillis by mutableLongStateOf(0L)
    var totalMillis by mutableLongStateOf(0L)
    var file by mutableStateOf<Path?>(null)
    var chatFile by mutableStateOf<Path?>(null)
    internal var quality = request.quality
    /** Whole segments can start before From or end before or after To. Keep their original bounds. */
    @Volatile internal var selectedRange: LongRange? = null
    internal val to get() = selectedRange?.last ?: request.to
    /** Replaced as a whole after every part, so the saved list never mixes two moments. */
    @Volatile internal var mark = DownloadMark()
    internal var extension = "ts"
    internal var job: Job? = null
    internal val stop = CompletableDeferred<Unit>()
    private var recordingEnded = false
    private var stopReason: String? = null

    /** A channel id does not identify a broadcast. Resolve it when the channel goes live. */
    @Volatile var streamId: String? = request.item.id.takeIf { request.item.kind == HelixKind.STREAM }
        internal set
    val limitReached get() = live && request.limit?.let { mark.savedMillis >= it.millis - request.previousMillis } == true

    val item get() = request.item
    val live get() = request.live
    val active get() = status == DownloadStatus.Waiting || status == DownloadStatus.Running
    /** Nothing happens until the channel goes live. */
    val idle get() = request.wait && status == DownloadStatus.Waiting

    @Synchronized
    internal fun stopRecording(reason: String? = null) {
        if (!live || !active || stop.isCompleted) return
        // A late disk probe cannot explain a natural end. Stop is still offered until
        // the file move finishes, and the viewer can still veto an automatic retry.
        if (reason != null && (recordingEnded || limitReached)) return
        // Completing the signal can immediately wake the worker that saves the queue.
        stopReason = reason
        if (reason != null) message = reason
        stop.complete(Unit)
    }

    @Synchronized
    internal fun endRecording() {
        // Called again after chat cleanup in case it replaced the winning disk warning.
        recordingEnded = true
        stopReason?.let { message = it }
    }

    val fraction get() = if (live || totalMillis <= 0) null else (savedMillis.toFloat() / totalMillis).coerceIn(0f, 1f)
    val part: Path get() = target.resolveSibling("${target.fileName}.part")
    val chatPart: Path get() = target.resolveSibling("${target.fileName}.chat.part")
}

/** The disk, not the network. Retrying the request wouldn't help. */
private class StorageProblem(cause: IOException) : RuntimeException(cause)

/** Downloads a bounded response. Redirects are refused, as everywhere else in the app. */
internal suspend fun webDownload(url: String, limit: Long, write: (ByteArray, Int) -> Unit): Unit = runInterruptible(Dispatchers.IO) {
    val uri = URI(url)
    require(uri.scheme == "https")
    val connection = uri.toURL().openConnection() as HttpsURLConnection
    connection.instanceFollowRedirects = false
    connection.useCaches = false
    connection.connectTimeout = 8_000
    connection.readTimeout = 15_000
    try {
        val status = connection.responseCode
        if (status != 200) throw IOException("HTTP $status")
        val expected = connection.contentLengthLong
        if (expected > limit) throw IOException("Response too large")
        var total = 0L
        connection.inputStream.use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                if (Thread.interrupted()) throw InterruptedException()
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > limit) throw IOException("Response too large")
                write(buffer, count)
            }
        }
        // A dropped connection can look like the end of the file.
        if (expected >= 0 && total != expected) throw IOException("Response incomplete")
    } catch (e: Throwable) {
        connection.disconnect()
        throw e
    }
}

/**
 * Saves videos, clips and live streams to ordinary files. Everything here works signed out, like playback. Parts are
 * written in order to one ".part" file, so a paused, failed or interrupted download continues where it stopped.
 */
@Stable
internal class TwitchDownloads(
    private val scope: CoroutineScope,
    private val store: TwitchDownloadStore? = null,
    private val gql: TwitchGql = TwitchGql(),
    private val streams: TwitchStreams = TwitchStreams(gql),
    private val fetch: suspend (String, Long, (ByteArray, Int) -> Unit) -> Unit = ::webDownload,
    private val liveChat: (String) -> Flow<TwitchChatState> = { anonymousChat(it) },
    private val retryMillis: Long = 1_000,
    private val pollMillis: Long = 2_000,
    private val waitMillis: Long = 30_000,
) {
    var all by mutableStateOf<List<TwitchDownload>>(emptyList())
        private set
    val active get() = all.count { it.active }
    val recording get() = all.any { it.live && it.active }
    private val slots = Semaphore(2)
    private var savedAt = 0L

    init {
        val saved = store?.load().orEmpty()
        val cutOff = saved.filter { it.active }
        cutOff.forEach(::recover)
        all = saved
        // At once: a finished recording has moved, so another start couldn't tell what happened to it.
        if (cutOff.isNotEmpty()) persist()
    }

    /** The app closed while this was running. */
    private fun recover(download: TwitchDownload) {
        if (!download.live) download.status = DownloadStatus.Paused
        else if (download.bytes > 0 && (finish(download) || finished(download))) { endChat(download); download.message = tr("The recording stopped when the app closed.") }
        else {
            download.status = DownloadStatus.Failed
            download.message = if (download.request.wait) tr("The app closed before the channel went live.") else tr("The app closed before anything was recorded.")
        }
    }

    /** Closes the chat file of a recording that was cut off. Its last message may be incomplete, so that one is dropped. */
    private fun endChat(download: TwitchDownload) {
        if (!Files.exists(download.chatPart)) return
        try {
            val kept = FileChannel.open(download.chatPart, READ, WRITE).use { file ->
                val from = (file.size() - CHAT_TAIL).coerceAtLeast(0)
                val tail = ByteBuffer.allocate((file.size() - from).toInt())
                while (tail.hasRemaining() && file.read(tail, from + tail.position()) >= 0) Unit
                // Quotes inside a message are escaped, so this only matches between two messages.
                val cut = String(tail.array(), Charsets.ISO_8859_1).lastIndexOf(",{\"id\":\"")
                if (cut >= 0) {
                    file.truncate(from + cut)
                    file.write(ByteBuffer.wrap(CHAT_END.toByteArray()), from + cut)
                }
                cut >= 0
            }
            keepChat(download, if (kept) 1 else 0)
        } catch (_: IOException) {}
    }

    suspend fun qualities(item: HelixItem): List<TwitchQuality> = when (item.kind) {
        HelixKind.CLIP -> streams.clip(item.id)
        HelixKind.VIDEO -> streams.video(item.id)
        else -> streams.live(item.login)
    }

    fun start(request: DownloadRequest, folder: Path, hideTitle: Boolean = false): TwitchDownload {
        val download = TwitchDownload(UUID.randomUUID().toString(), request, freeName(folder, downloadName(request, hideTitle)))
        all = listOf(download) + all
        launch(download)
        return download
    }

    fun resume(download: TwitchDownload) {
        if (!download.active && download.status != DownloadStatus.Done && !download.live) launch(download)
    }

    /** Pauses a download. A recording can't continue later, so it ends and keeps what it has. */
    fun stop(download: TwitchDownload) {
        if (!download.active) return
        if (download.live) { download.stopRecording(); return }
        download.job?.cancel()
        download.status = DownloadStatus.Paused
        persist()
    }

    /** Ends running recordings and waits until their files are complete. */
    suspend fun finishRecordings() {
        val running = all.filter { it.live && it.active }
        running.forEach(::stop)
        running.forEach { it.job?.join() }
    }

    /** Takes it off the list. A finished video stays on disk; unfinished parts are deleted. */
    fun remove(download: TwitchDownload) {
        all = all - download
        persist()
        val job = download.job
        scope.launch(Dispatchers.IO) {
            job?.cancelAndJoin()
            if (download.status != DownloadStatus.Done) for (file in listOfNotNull(download.part, download.chatPart, download.chatFile))
                try { Files.deleteIfExists(file) } catch (_: IOException) {}
        }
    }

    private fun freeName(folder: Path, name: String, own: TwitchDownload? = null): Path {
        val used = all.filter { it !== own }.map { it.target }.toSet()
        fun taken(path: Path) = path in used || listOf("ts", "mp4", "part", "chat.json").any { Files.exists(path.resolveSibling("${path.fileName}.$it")) }
        val first = folder.resolve(name)
        return if (!taken(first)) first else generateSequence(2) { it + 1 }.map { folder.resolve("$name ($it)") }.first { !taken(it) }
    }

    private fun launch(download: TwitchDownload) {
        val previous = download.job
        download.status = DownloadStatus.Waiting
        download.message = null
        persist()
        download.job = scope.launch(Dispatchers.IO) {
            val own = coroutineContext[Job]
            try {
                previous?.cancelAndJoin()
                Files.createDirectories(download.target.toAbsolutePath().parent)
                if (download.live) {
                    try { record(download) } finally { download.endRecording() }
                } else slots.withPermit {
                    download.status = DownloadStatus.Running
                    coroutineScope {
                        // Chat only needs the range once the video's parts are known.
                        val range = CompletableDeferred<LongRange>()
                        if (download.request.chat && download.chatFile == null) launch { saveChat(download, range.await()) }
                        if (download.item.kind == HelixKind.CLIP) saveClip(download, range) else saveVideo(download, range)
                    }
                }
                ensureActive()
                if (!finish(download)) throw IOException(tr("Could not finish the file"))
            } catch (e: CancellationException) {
                // Stopping may have crossed paths with this starting to run.
                if (download.active && !download.live && download.job === own) download.status = DownloadStatus.Paused
                throw e
            } catch (e: Exception) {
                // Interrupting a read or write also surfaces as an I/O error.
                ensureActive()
                download.message = (e as? PlaybackUnavailable)?.message ?: (e as? HelixException)?.message
                    ?: tr("Couldn’t write to the download folder. Check that it exists and has free space.")
                // A recording can't continue later, so what it has is finished instead.
                if (!(download.live && download.savedMillis > 0 && finish(download))) download.status = DownloadStatus.Failed
            } finally {
                persist()
            }
        }
    }

    private fun finish(download: TwitchDownload): Boolean = try {
        val file = download.target.resolveSibling("${download.target.fileName}.${download.extension}")
        Files.move(download.part, file)
        download.file = file
        download.status = DownloadStatus.Done
        true
    } catch (_: IOException) { false }

    /** Whether an earlier start already gave the file its name, but could not write that down. */
    private fun finished(download: TwitchDownload): Boolean {
        val file = download.target.resolveSibling("${download.target.fileName}.${download.extension}")
        if (Files.exists(download.part) || sizeOf(file) < download.bytes) return false
        download.file = file
        download.chatFile = download.target.resolveSibling("${download.target.fileName}.chat.json").takeIf { Files.exists(it) }
        download.status = DownloadStatus.Done
        return true
    }

    /** After a power cut the file can be shorter than the list says, or gone. */
    private fun sizeOf(file: Path): Long = try { Files.size(file) } catch (_: IOException) { -1 }

    private suspend fun saveVideo(download: TwitchDownload, range: CompletableDeferred<LongRange>) {
        val options = streams.video(download.item.id)
        val chosen = pickQuality(options, download.quality.ifBlank { null }) ?: throw PlaybackUnavailable(tr("Twitch returned no playable quality."))
        val playlist = parseMediaPlaylist(text(chosen.url), chosen.url)
        val original = download.selectedRange
        val end = download.to ?: playlist.millis
        val selected = selectSegments(playlist.segments, download.request.from, end) ?: throw PlaybackUnavailable(tr("That part of the video isn’t available."))
        val segments = playlist.segments.subList(selected.first, selected.first + selected.count)
        val init = segments.first().init
        if (segments.any { it.init != init }) throw PlaybackUnavailable(UNSUPPORTED_MEDIA)
        val extension = if (init != null) "mp4" else "ts"
        // A fallback master may expose only the beginning of the recording. Keep the saved
        // prefix intact until the same rendition covers both the checkpoint and the fixed end.
        val saved = download.mark
        val actual = selected.startMillis..selected.startMillis + selected.millis
        val shorter = original != null && actual.last < original.last
        val incompatible = saved.parts > 0 && (original?.first != actual.first ||
            chosen.name != download.quality || extension != download.extension ||
            saved.parts > segments.size || segments.subList(0, saved.parts).sumOf { it.millis } != saved.savedMillis)
        if (shorter || incompatible) {
            throw PlaybackUnavailable(tr("That part of the video isn’t available."))
        }
        // A locally truncated part still needs a fresh start with a complete playlist.
        if (sizeOf(download.part) < saved.bytes) download.mark = DownloadMark()
        if (download.mark.parts == 0) download.selectedRange = actual.first..(original?.last ?: actual.last)
        download.quality = chosen.name
        download.totalMillis = selected.millis
        download.extension = extension
        range.complete(actual)
        val header = init?.let { bytes(it) }
        val mark = download.mark
        download.bytes = if (mark.parts == 0) 0 else mark.bytes
        download.savedMillis = if (mark.parts == 0) 0 else mark.savedMillis
        open(download).use { out ->
            if (mark.parts == 0 && header != null) write(out, download, header)
            val timeline = MediaTimeline(header, mark.shift, mark.next)
            coroutineScope {
                // Parts arrive in parallel but are written in order; the channel bounds how many wait in memory.
                val window = Channel<Pair<MediaSegment, Deferred<ByteArray>>>(PARALLEL - 2)
                launch {
                    for (segment in segments.drop(mark.parts)) window.send(segment to async { bytes(segment.url) })
                    window.close()
                }
                for ((segment, data) in window) {
                    write(out, download, timeline.align(data.await(), download.savedMillis, segment.millis))
                    download.savedMillis += segment.millis
                    download.mark = DownloadMark(download.mark.parts + 1, download.bytes, download.savedMillis, timeline.shift, timeline.next)
                    persistSoon()
                }
            }
        }
    }

    private suspend fun saveClip(download: TwitchDownload, range: CompletableDeferred<LongRange>) {
        val chosen = pickQuality(streams.clip(download.item.id), download.quality.ifBlank { null }) ?: throw PlaybackUnavailable(tr("This clip isn’t available."))
        download.quality = chosen.name
        download.extension = "mp4"
        val start = download.item.sourceOffsetMillis
        range.complete(start..start + (download.item.vodDurationMillis ?: 60_000))
        // A clip is one small file, so it starts over instead of continuing.
        retry {
            download.bytes = 0
            open(download).use { out -> fetch(chosen.url, CLIP_LIMIT) { data, count -> write(out, download, data, count) } }
        }
        download.savedMillis = download.item.vodDurationMillis ?: 0
        if (download.bytes == 0L) throw PlaybackUnavailable(tr("This clip isn’t available."))
    }

    /** Saves the stream itself and skips the ads Twitch inserts, which belong to a different video. */
    private suspend fun record(download: TwitchDownload): Unit = coroutineScope {
        val login = download.item.login
        if (download.request.wait) {
            if (!goesLive(download)) throw PlaybackUnavailable(tr("Stopped before the channel went live."))
            download.target = freeName(download.target.parent, downloadName(download.request, false), download)
            persist()
        }
        if (download.streamId == null) {
            // A channel-page recording can start and stop entirely between automatic polls.
            // Look up its broadcast alongside capture. Only a cap needs the id before the first save.
            val lookup = launch {
                try {
                    gql.live(listOf(download.item.broadcasterId)).firstOrNull()?.let { download.streamId = it.id }
                } catch (_: HelixException) {
                    // A failed listing must not prevent capture. AlwaysRecord can also supply the id.
                }
            }
            if (download.request.limit != null) lookup.join()
        }
        val chat = if (!download.request.chat) null else launch {
            try { recordChat(download, login) } catch (_: IOException) { download.message = tr("The chat couldn’t be saved.") }
        }
        var url: String? = null
        var last = Long.MIN_VALUE
        var init: String? = null
        var initBytes: ByteArray? = null
        var timeline = MediaTimeline(null)
        var failures = 0
        open(download).use { out ->
            recording@ while (!download.stop.isCompleted) {
                try {
                    val source = url ?: run {
                        val chosen = pickQuality(streams.live(login), download.quality.ifBlank { null })
                            ?: throw PlaybackUnavailable(tr("Twitch returned no playable quality."))
                        download.quality = chosen.name
                        chosen.url.also { url = it }
                    }
                    val playlist = parseMediaPlaylist(text(source), source)
                    download.status = DownloadStatus.Running
                    for (segment in playlist.segments) {
                        val at = segment.at ?: continue
                        if (at <= last || download.stop.isCompleted) continue
                        last = at
                        if (!segment.title.startsWith("live")) continue
                        if (segment.init != init) {
                            val header = segment.init?.let { bytes(it) }
                            if (download.bytes == 0L) {
                                download.extension = if (header != null) "mp4" else "ts"
                                if (header != null) write(out, download, header)
                                timeline = MediaTimeline(header)
                            } else if (!header.contentEquals(initBytes)) {
                                download.message = tr("The stream changed its format, so the recording ended there.")
                                break@recording
                            }
                            init = segment.init
                            initBytes = header
                        }
                        // A part that can't be had leaves a short gap; waiting longer would lose the ones after it.
                        val data = try { bytes(segment.url, tries = 2) } catch (_: PlaybackUnavailable) { continue }
                        write(out, download, timeline.align(data, download.savedMillis, segment.millis))
                        download.savedMillis += segment.millis
                        download.mark = DownloadMark(0, download.bytes, download.savedMillis)
                        // Only committed media counts. Finish the crossing segment and close chat like a manual stop.
                        if (download.limitReached) {
                            stop(download)
                            persist()
                            break@recording
                        }
                        persistSoon()
                    }
                    failures = 0
                    if (playlist.ended) break
                } catch (e: Exception) {
                    // Without a network, asking Twitch for the stream again fails too.
                    if (e !is PlaybackUnavailable && e !is HelixException) throw e
                    url = null
                    failures++
                    // Twitch also reports a stream as offline for a moment while the broadcaster reconnects.
                    // Nobody may be there to try again when the channel was waited for.
                    if (failures >= (if (download.savedMillis == 0L && !download.request.wait) 2 else if (e is ChannelOffline) 4 else 20)) {
                        if (download.savedMillis == 0L) throw e
                        break
                    }
                    withTimeoutOrNull(retryMillis shl failures.coerceAtMost(5)) { download.stop.await() }
                }
                withTimeoutOrNull(pollMillis) { download.stop.await() }
            }
            // No more media will be written, even if closing chat takes a while.
            download.endRecording()
        }
        chat?.cancelAndJoin()
        if (download.savedMillis == 0L) throw PlaybackUnavailable(tr("The recording stopped before anything was saved."))
    }

    /** Waits until the stream can be played, or returns false when the viewer stops waiting. */
    private suspend fun goesLive(download: TwitchDownload): Boolean {
        while (!download.stop.isCompleted) {
            try {
                val stream = gql.live(listOf(download.item.broadcasterId)).firstOrNull()
                if (stream != null) {
                    download.streamId = stream.id
                    streams.live(download.item.login)
                    return true
                }
            } catch (_: ChannelOffline) {
                // Twitch lists a stream a little before it can be played.
            } catch (_: HelixException) {
                // Without a network, keep waiting for it too.
            } catch (_: PlaybackUnavailable) {
                // Recording it will say what is wrong.
                return true
            }
            withTimeoutOrNull(waitMillis) { download.stop.await() }
        }
        return false
    }

    private fun open(download: TwitchDownload): FileChannel = try {
        FileChannel.open(download.part, CREATE, WRITE).also {
            try { it.truncate(download.bytes); it.position(download.bytes) } catch (e: IOException) { it.close(); throw e }
        }
    } catch (e: IOException) { throw StorageProblem(e) }

    private fun write(out: FileChannel, download: TwitchDownload, data: ByteArray, count: Int = data.size) {
        try {
            val buffer = ByteBuffer.wrap(data, 0, count)
            while (buffer.hasRemaining()) out.write(buffer)
        } catch (e: IOException) { throw StorageProblem(e) }
        download.bytes += count
    }

    private suspend fun text(url: String): String = bytes(url, PLAYLIST_LIMIT, 3).toString(Charsets.UTF_8)

    private suspend fun bytes(url: String, limit: Long = SEGMENT_LIMIT, tries: Int = 5): ByteArray = retry(tries) {
        ByteArrayOutputStream(1 shl 20).also { out -> fetch(url, limit) { data, count -> out.write(data, 0, count) } }.toByteArray()
    }

    private suspend fun <T> retry(tries: Int = 5, block: suspend () -> T): T {
        repeat(tries) { attempt ->
            try { return block() } catch (_: IOException) { currentCoroutineContext().ensureActive() }
            if (attempt < tries - 1) delay(retryMillis shl attempt)
        }
        throw PlaybackUnavailable(tr("The connection to Twitch was lost. Resume to continue."))
    }

    private suspend fun saveChat(download: TwitchDownload, range: LongRange) {
        val item = download.item
        val video = if (item.kind == HelixKind.CLIP) item.sourceVodId else item.id
        if (video.isBlank()) return
        val start = range.first / 1000
        try {
            var messages = 0
            ChatExport(download.chatPart, item, video, start).use { out ->
                var cursor: String? = null
                do {
                    val page = retryChat { gql.comments(video, if (cursor == null) start else null, cursor) }
                    for (line in page.lines) {
                        val at = line.replayPositionMs ?: continue
                        if (at in start * 1000..range.last) { out.add(line, at / 1000); messages++ }
                    }
                    cursor = page.next
                } while (cursor != null && (page.lines.lastOrNull()?.replayPositionMs ?: 0) <= range.last && messages < CHAT_LIMIT)
            }
            keepChat(download, messages)
        } catch (e: HelixException) {
            // The video matters more: it is still saved when its chat can't be.
            download.message = tr("Saved without chat. {0}", e.message)
        }
    }

    private suspend fun <T> retryChat(block: suspend () -> T): T {
        repeat(4) { attempt ->
            try { return block() } catch (_: HelixException) { delay(retryMillis shl attempt) }
        }
        return block()
    }

    private suspend fun recordChat(download: TwitchDownload, login: String) {
        var messages = 0
        ChatExport(download.chatPart, download.item, "", 0).use { out ->
            val seen = LinkedHashSet<String>()
            try {
                liveChat(login).collect { state ->
                    for (line in state.lines) {
                        if (!seen.add(line.id)) continue
                        if (seen.size > 2_000) seen.remove(seen.first())
                        // While an ad runs before the first saved part there is nothing to show it next to.
                        val saved = download.mark.savedMillis
                        if (line.notice || saved == 0L || messages >= CHAT_LIMIT || download.stop.isCompleted || download.limitReached) continue
                        out.add(line, saved / 1000)
                        messages++
                    }
                }
            } catch (_: CancellationException) {
                // The recording ended. What was said until now is still kept.
            }
        }
        keepChat(download, messages)
    }

    private fun keepChat(download: TwitchDownload, messages: Int) {
        if (messages == 0) { Files.deleteIfExists(download.chatPart); return }
        val file = download.target.resolveSibling("${download.target.fileName}.chat.json")
        Files.move(download.chatPart, file, REPLACE_EXISTING)
        download.chatFile = file
    }

    private fun persistSoon() { if (System.nanoTime() - savedAt > 5_000_000_000L) persist() }

    @Synchronized
    private fun persist() {
        savedAt = System.nanoTime()
        if (store?.save(all) == false) System.err.println("[thysttv] Could not save the download list")
    }

    private companion object {
        const val PARALLEL = 6
        const val SEGMENT_LIMIT = 64L * 1024 * 1024
        const val PLAYLIST_LIMIT = 16L * 1024 * 1024
        const val CLIP_LIMIT = 1024L * 1024 * 1024
        /** As many as a chat replay accepts. */
        const val CHAT_LIMIT = 500_000
        /** Longer than any single message in a chat file. */
        const val CHAT_TAIL = 64L * 1024
    }
}

private val reservedInNames = Regex("[<>:\"/\\\\|?*\\p{Cc}]")
private val recordedAt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH.mm")

/** A file name Windows accepts. The extension is added once Twitch's format is known. */
internal fun downloadName(request: DownloadRequest, hideTitle: Boolean, now: LocalDateTime = LocalDateTime.now()): String {
    val item = request.item
    if (request.live) return "${item.login} - ${now.format(recordedAt)}"
    fun stamp(millis: Long) = "%dh%02dm%02ds".format(millis / 3_600_000, millis / 60_000 % 60, millis / 1000 % 60)
    val range = if (request.from > 0 || request.to != null) " ${stamp(request.from)}-${request.to?.let(::stamp) ?: "end"}" else ""
    val title = if (hideTitle) "" else item.title.replace(reservedInNames, " ").replace(Regex("\\s+"), " ").trim().take(90).trim()
    val id = if (item.kind == HelixKind.VIDEO) "[v${item.id}$range]" else "[${item.id.take(40)}]"
    return listOf(item.login, "-", title, id).filter { it.isNotEmpty() }.joinToString(" ")
}

private const val CHAT_END = "]}"

/** The chat format the Android app exports and both apps can replay. */
internal class ChatExport(file: Path, item: HelixItem, video: String, startSeconds: Long) : AutoCloseable {
    private val out = Files.newBufferedWriter(file)
    private var first = true

    init {
        val about = buildJsonObject {
            if (video.isNotEmpty()) put("id", video)
            put("title", item.title)
            put("channelId", item.broadcasterId)
            put("channelLogin", item.login)
            if (item.gameId.isNotEmpty()) put("gameId", item.gameId)
            if (item.gameName.isNotEmpty()) put("gameName", item.gameName)
        }
        out.write("{\"video\":$about,\"startTime\":$startSeconds,\"comments\":[")
    }

    fun add(line: TwitchChatLine, seconds: Long) {
        if (!first) out.write(",")
        first = false
        out.write(buildJsonObject {
            put("id", line.id)
            put("contentOffsetSeconds", seconds)
            putJsonObject("commenter") {
                put("id", line.userId)
                put("displayName", line.author)
            }
            putJsonObject("message") {
                putJsonArray("fragments") {
                    var at = 0
                    for (emote in line.emotes.filter { it.url == null }.sortedBy { it.start }) {
                        if (emote.start < at || emote.end > line.text.length) continue
                        if (emote.start > at) addJsonObject { put("text", line.text.substring(at, emote.start)) }
                        addJsonObject {
                            putJsonObject("emote") { put("emoteID", emote.id) }
                            put("text", line.text.substring(emote.start, emote.end))
                        }
                        at = emote.end
                    }
                    if (at < line.text.length) addJsonObject { put("text", line.text.substring(at)) }
                }
                putJsonArray("userBadges") {
                    for (badge in line.badges) addJsonObject { put("setID", badge.substringBefore('/')); put("version", badge.substringAfter('/')) }
                }
                line.color?.let { put("userColor", "#%06X".format(it and 0xFFFFFF)) }
            }
        }.toString())
    }

    override fun close() { out.use { it.write(CHAT_END) } }
}

internal class TwitchDownloadStore(private val file: Path = LocalData.path("twitch-downloads-v1.json")) {
    fun load(): List<TwitchDownload> =
        (LocalData.json(file, MAX_BYTES, FORMAT)?.get("items") as? JsonArray).orEmpty().mapNotNull(::read).take(MAX_ITEMS)

    /** A recording cannot be resumed. Reserve those slots first, then other work in
     * progress, and use only the remaining places for history. Preserve queue order. */
    private fun forRecovery(all: List<TwitchDownload>): List<TwitchDownload> {
        if (all.size <= MAX_ITEMS) return all
        val keep = all.asSequence().filter { it.live && it.active }.take(MAX_ITEMS).toHashSet()
        for (download in all) {
            if (keep.size == MAX_ITEMS) break
            if (download.active) keep.add(download)
        }
        for (download in all) {
            if (keep.size == MAX_ITEMS) break
            keep.add(download)
        }
        return all.filter { it in keep }
    }

    @Synchronized
    fun save(all: List<TwitchDownload>): Boolean = LocalData.write(file, buildJsonObject {
        put("format", FORMAT)
        putJsonArray("items") {
            for (download in forRecovery(all)) addJsonObject {
                put("id", download.id)
                put("item", helixItemJson(download.item))
                put("quality", download.quality)
                put("from", download.request.from)
                val selected = download.selectedRange
                (selected?.last ?: download.request.to)?.let { put("to", it) }
                selected?.let { put("selectedStart", it.first) }
                put("chat", download.request.chat)
                if (download.request.wait) put("wait", true)
                download.request.limit?.let { limit ->
                    put("limitMinutes", limit.minutes)
                    if (download.request.previousMillis > 0) put("previousMillis", download.request.previousMillis)
                    download.streamId?.let { put("streamId", it) }
                }
                put("status", download.status.name)
                download.message?.let { put("message", it) }
                put("target", download.target.toString())
                put("extension", download.extension)
                val mark = if (download.status == DownloadStatus.Done) DownloadMark(0, download.bytes, download.savedMillis) else download.mark
                put("bytes", mark.bytes)
                put("parts", mark.parts)
                mark.shift?.let { put("shift", it) }
                mark.next?.let { put("next", it) }
                put("saved", mark.savedMillis)
                put("total", download.totalMillis)
                download.file?.let { put("file", it.toString()) }
                download.chatFile?.let { put("chatFile", it.toString()) }
            }
        }
    }.toString().toByteArray())

    private fun read(element: JsonElement): TwitchDownload? = try {
        val row = element as JsonObject
        fun text(key: String) = (row[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.take(1000)
        fun number(key: String) = (row[key] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0 }
        fun path(key: String) = text(key)?.let { Path.of(it) }?.takeIf { it.isAbsolute }
        val item = checkNotNull(helixItem(row.getValue("item")))
        val limit = RecordingLimit.of(number("limitMinutes")).takeIf { item.kind == HelixKind.STREAM || item.kind == HelixKind.CHANNEL }
        val request = DownloadRequest(item, text("quality").orEmpty(), number("from") ?: 0, number("to"), (row["chat"] as? JsonPrimitive)?.booleanOrNull == true,
            (row["wait"] as? JsonPrimitive)?.booleanOrNull == true, limit,
            number("previousMillis")?.takeIf { limit != null && it < limit.millis } ?: 0)
        TwitchDownload(checkNotNull(text("id")), request, checkNotNull(path("target"))).apply {
            // Waiting can start from an offline stream card. Its id predates the captured broadcast.
            if (limit != null && (item.kind == HelixKind.CHANNEL || request.wait)) {
                streamId = text("streamId")?.takeIf { it.isNotBlank() } ?: streamId
            }
            status = DownloadStatus.valueOf(checkNotNull(text("status")))
            message = text("message")
            extension = text("extension")?.takeIf { it == "ts" || it == "mp4" } ?: "ts"
            mark = DownloadMark((number("parts") ?: 0).toInt(), number("bytes") ?: 0, number("saved") ?: 0,
                (row["shift"] as? JsonPrimitive)?.longOrNull, (row["next"] as? JsonPrimitive)?.longOrNull)
            bytes = mark.bytes
            savedMillis = mark.savedMillis
            totalMillis = number("total") ?: 0
            if (item.kind == HelixKind.VIDEO) {
                val start = number("selectedStart")
                val end = request.to
                // Older queues stored the requested end and the actual duration. Only a
                // request from zero has a known segment origin without selectedStart.
                selectedRange = when {
                    start != null && end != null && start <= request.from && request.from < end -> start..end
                    start == null && request.from == 0L && totalMillis > 0 -> 0L..totalMillis
                    else -> null
                }
            }
            file = path("file")
            chatFile = path("chatFile")
        }
    } catch (_: RuntimeException) { null }

    private companion object {
        const val FORMAT = "thysttv-twitch-downloads/1"
        const val MAX_BYTES = 2 * 1024 * 1024
        const val MAX_ITEMS = 300
    }
}
