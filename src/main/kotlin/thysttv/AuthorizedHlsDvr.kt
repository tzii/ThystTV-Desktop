package thysttv

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.security.SecureRandom
import java.util.HexFormat
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal data class DvrStatus(val availableMillis: Long, val ready: Boolean, val ended: Boolean, val problem: String?)
internal data class DvrReplay(val uri: String, val startMillis: Long, val availableMillis: Long)
private data class DvrSourceSegment(val sequence: Long, val name: String, val duration: Long, val discontinuity: Boolean)
private data class DvrSource(val targetSeconds: Int, val ended: Boolean, val segments: List<DvrSourceSegment>)

private const val DVR_MAX_PLAYLIST = 256 * 1024
private const val DVR_MAX_SEGMENT = 8 * 1024 * 1024
private const val DVR_MAX_SEGMENTS = 240
private val DVR_TS_NAME = Regex("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,135}\\.ts", RegexOption.IGNORE_CASE)
private val DVR_DURATION = Regex("[0-9]{1,3}(?:\\.[0-9]{1,9})?")

/**
 * Opt-in playback of a local encoder's own unencrypted MPEG-TS media playlist, and bounded replay of
 * the downloaded segments. It never accepts a remote source, contacts Twitch, copies credentials or
 * requests encryption keys. Rewind snapshots are immutable and can outlive ring eviction.
 */
internal class AuthorizedHlsDvr private constructor(
    private val source: Path,
    private val retentionMillis: Long,
    private val maxBytes: Int,
) : AutoCloseable {
    private data class Segment(
        val ordinal: Long,
        val source: DvrSourceSegment,
        val bytes: ByteArray,
        val discontinuity: Boolean,
        val discontinuitySequence: Long,
    )
    private data class Window(val segments: List<Segment>, val targetSeconds: Int, val ended: Boolean, val snapshot: Boolean = false) {
        val millis = segments.sumOf { it.source.duration }
        val ready get() = millis >= 3_000L * targetSeconds || ended && segments.isNotEmpty()

        fun liveTail(): Window {
            var tail = 0L
            val count = segments.asReversed().takeWhile { segment ->
                if (tail >= 3_000L * targetSeconds) false else { tail += segment.source.duration; true }
            }.size
            return copy(segments = segments.takeLast(count))
        }
    }

    private val lock = Any()
    private val refreshLock = Any()
    private val random = SecureRandom()
    private fun token() = HexFormat.of().formatHex(ByteArray(24).also(random::nextBytes))
    private val access = "/${token()}/"
    private var ordinal = 0L
    private var disjointNext = false
    private var discontinuitySequence = 0L
    private val ring = ArrayDeque<Segment>()
    private var bytesRetained = 0L
    private var millisRetained = 0L
    private var live = Window(emptyList(), 1, false)
    private var snapshot: Pair<String, Window>? = null
    private var closed = false
    private var failure: String? = null
    private val schedule = Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "ThystTV local DVR capture").apply { isDaemon = true } }
    private val httpWorkers = ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(8)) { task ->
        Thread(task, "ThystTV local DVR playback").apply { isDaemon = true }
    }
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0), 8)
    private val authority = "127.0.0.1:${server.address.port}"
    private val address = "http://$authority$access"
    val liveUri: String = "${address}live/index.m3u8"

    init {
        server.executor = httpWorkers
        server.createContext(access, ::serve)
        server.start()
    }

    fun status(): DvrStatus = synchronized(lock) { DvrStatus(live.millis, live.ready, live.ended, failure) }

    fun rewind(backMillis: Long): DvrReplay? = synchronized(lock) {
        if (closed || backMillis <= 0 || !live.ready || live.millis < backMillis) return@synchronized null
        val key = token()
        val current = live.copy(ended = true, snapshot = true)
        snapshot = key to current // At most one pinned replay plus one rolling window.
        DvrReplay("${address}$key/index.m3u8", current.millis - backMillis, current.millis)
    }

    /** The scheduler calls this during the selected session; tests can drive fresh encoder writes explicitly. */
    internal fun refresh() = synchronized(refreshLock) {
        if (synchronized(lock) { closed || live.ended }) return@synchronized
        val playlistBytes = readRegular(source, DVR_MAX_PLAYLIST)
        if (playlistBytes == null) {
            synchronized(lock) { if (!closed) failure = "Waiting for the local live playlist." }
            return@synchronized
        }
        val parsed = parseSource(playlistBytes.decodeToString())
        if (parsed == null) {
            synchronized(lock) { if (!closed) failure = "Select a local, unencrypted MPEG-TS media playlist." }
            return@synchronized
        }
        val previous = ring.lastOrNull()?.source
        val incoming = parsed.segments.lastOrNull()?.sequence
        // A replaced encoder or a missed window must not bridge unrelated media streams. Keep monotonic
        // published sequence numbers so a running player never mistakes new bytes for a cached segment.
        if (previous != null && incoming != null && (
                incoming < previous.sequence || parsed.segments.first().sequence > previous.sequence + 1 ||
                    parsed.segments.any { it.sequence == previous.sequence && it != previous })) {
            disjointNext = true
            ring.clear()
            bytesRetained = 0
            millisRetained = 0
        }
        var last = ring.lastOrNull()?.source?.sequence
        // On first attach, start near the encoder's latest segment; do not read a long obsolete history.
        var initialMillis = 0L
        var initialBytes = 0L
        val candidates = if (last == null) parsed.segments.asReversed().takeWhile { segment ->
            if (initialMillis + segment.duration > retentionMillis || initialBytes >= maxBytes) false
            else {
                initialMillis += segment.duration
                initialBytes += regularSize(source.parent.resolve(segment.name), minOf(maxBytes, DVR_MAX_SEGMENT)) ?: 0L
                true
            }
        }.asReversed() else parsed.segments
        for (next in candidates) {
            if (last != null && next.sequence <= last) continue
            val data = readRegular(source.parent.resolve(next.name), minOf(maxBytes, DVR_MAX_SEGMENT))
            // Old encoder segments may already be gone when we join. Once collection starts, keep a
            // contiguous published window; never bridge over a missing piece before it rolls out.
            if (data == null || !looksLikeTs(data)) {
                if (last == null) continue else break
            }
            val marker = next.discontinuity || disjointNext
            if (marker) discontinuitySequence++
            disjointNext = false
            val segment = Segment(ordinal++, next, data, marker, discontinuitySequence)
            ring.addLast(segment)
            bytesRetained += data.size
            millisRetained += next.duration
            last = next.sequence
            while (ring.isNotEmpty() && (bytesRetained > maxBytes || millisRetained > retentionMillis || ring.size > DVR_MAX_SEGMENTS)) {
                val old = ring.removeFirst()
                bytesRetained -= old.bytes.size
                millisRetained -= old.source.duration
            }
        }
        synchronized(lock) {
            if (!closed) {
                // `targetduration` cannot shrink on a live endpoint; older accepted segments still belong to it.
                live = Window(ring.toList(), maxOf(live.targetSeconds, parsed.targetSeconds), parsed.ended && last == incoming)
                failure = if (live.ready) null else "Waiting for complete local media segments."
            }
        }
    }

    private fun serve(exchange: HttpExchange) = exchange.use { request ->
        val target = request.requestURI.rawPath?.takeIf { it.startsWith(access) && request.requestURI.rawQuery == null }
            ?.removePrefix(access)?.split('/')
        if (request.requestMethod != "GET" || request.requestHeaders["Host"] != listOf(authority) || target?.size != 2) {
            request.sendResponseHeaders(404, -1)
            return@use
        }
        val window = synchronized(lock) {
            if (closed) null else if (target[0] == "live") live else snapshot?.takeIf { it.first == target[0] }?.second
        }
        if (window == null || !window.ready) {
            request.sendResponseHeaders(404, -1)
            return@use
        }
        val name = target[1]
        if (name == "index.m3u8") {
            val body = manifest(if (window.snapshot || window.ended) window else window.liveTail()).encodeToByteArray()
            request.respond("application/vnd.apple.mpegurl", body)
        } else {
            val id = name.takeIf { it.endsWith(".ts") }?.dropLast(3)?.toLongOrNull()
            val segment = window.segments.firstOrNull { it.ordinal == id }
            if (segment == null) request.sendResponseHeaders(404, -1)
            else request.respond("video/mp2t", segment.bytes)
        }
    }

    private fun manifest(window: Window) = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-VERSION:3")
        appendLine("#EXT-X-TARGETDURATION:${window.targetSeconds}")
        appendLine("#EXT-X-MEDIA-SEQUENCE:${window.segments.first().ordinal}")
        appendLine("#EXT-X-DISCONTINUITY-SEQUENCE:${window.segments.first().discontinuitySequence}")
        if (window.snapshot) appendLine("#EXT-X-PLAYLIST-TYPE:VOD")
        window.segments.forEachIndexed { index, segment ->
            if (index > 0 && segment.discontinuity) appendLine("#EXT-X-DISCONTINUITY")
            appendLine("#EXTINF:${String.format(Locale.ROOT, "%.3f", segment.source.duration / 1000.0)},")
            appendLine("${segment.ordinal}.ts")
        }
        if (window.ended) appendLine("#EXT-X-ENDLIST")
    }

    private fun HttpExchange.respond(type: String, bytes: ByteArray) {
        responseHeaders.set("Content-Type", type)
        responseHeaders.set("Cache-Control", "no-store")
        responseHeaders.set("X-Content-Type-Options", "nosniff")
        sendResponseHeaders(200, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            live = Window(emptyList(), 1, false)
            snapshot = null
        }
        schedule.shutdownNow()
        server.stop(0)
        httpWorkers.shutdownNow()
        synchronized(refreshLock) {
            ring.clear()
            bytesRetained = 0
            millisRetained = 0
        }
    }

    companion object {
        /** Call from an I/O context; the initial parse can read batches of local segments. */
        fun open(
            playlist: Path,
            retentionMillis: Long = 180_000L,
            maxBytes: Int = 32 * 1024 * 1024,
            pollMillis: Long? = 1_000L,
        ): AuthorizedHlsDvr {
            require(retentionMillis in 1_000L..600_000L && maxBytes in 188 * 3..64 * 1024 * 1024)
            require(pollMillis == null || pollMillis in 250L..5_000L)
            val full = playlist.toAbsolutePath().normalize()
            require(full.fileName?.toString()?.endsWith(".m3u8", ignoreCase = true) == true &&
                full.root?.toString()?.startsWith("\\\\") != true && Files.isRegularFile(full, NOFOLLOW_LINKS)) {
                "Select a regular local .m3u8 playlist."
            }
            val parent = full.parent.toRealPath()
            require(parent.root?.toString()?.startsWith("\\\\") != true) { "Select a local file, not a network share." }
            val dvr = AuthorizedHlsDvr(parent.resolve(full.fileName), retentionMillis, maxBytes)
            try {
                dvr.refresh()
                if (pollMillis != null) dvr.schedule.scheduleWithFixedDelay(dvr::refresh, pollMillis, pollMillis, TimeUnit.MILLISECONDS)
                return dvr
            } catch (e: Exception) {
                dvr.close()
                throw e
            }
        }
    }
}

private fun regularSize(file: Path, limit: Int): Long? = try {
    if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) null else Files.size(file).takeIf { it in 1..limit.toLong() }
} catch (_: IOException) { null } catch (_: SecurityException) { null }

private fun readRegular(file: Path, limit: Int): ByteArray? = try {
    if (regularSize(file, limit) == null) null
    else Files.newInputStream(file, READ, NOFOLLOW_LINKS).use { it.readNBytes(limit + 1).takeIf { data -> data.size in 1..limit } }
} catch (_: IOException) { null } catch (_: SecurityException) { null }

private fun looksLikeTs(data: ByteArray): Boolean = data.size >= 188 * 3 && data.size % 188 == 0 &&
    (0 until minOf(8, data.size / 188)).all { data[it * 188] == 0x47.toByte() }

private fun parseSource(text: String): DvrSource? {
    val lines = text.lineSequence().map(String::trim).filter(String::isNotEmpty).iterator()
    if (!lines.hasNext() || lines.next() != "#EXTM3U") return null
    var mediaSequence: Long? = null
    var target: Int? = null
    var duration: Long? = null
    var discontinuity = false
    var ended = false
    val segments = ArrayList<DvrSourceSegment>()
    while (lines.hasNext()) {
        val line = lines.next()
        when {
            line == "#EXT-X-ENDLIST" -> {
                if (duration != null || lines.hasNext()) return null
                ended = true
            }
            line.startsWith("#EXT-X-TARGETDURATION:") -> {
                if (target != null) return null
                target = line.substringAfter(':').toIntOrNull()?.takeIf { it in 1..60 } ?: return null
            }
            line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                if (mediaSequence != null || segments.isNotEmpty()) return null
                mediaSequence = line.substringAfter(':').toLongOrNull()?.takeIf { it in 0..Long.MAX_VALUE - DVR_MAX_SEGMENTS } ?: return null
            }
            line.startsWith("#EXTINF:") -> {
                if (duration != null) return null
                val raw = line.substringAfter(':').substringBefore(',')
                if (!DVR_DURATION.matches(raw)) return null
                duration = (raw.toDouble() * 1000).toLong().takeIf { it in 1..60_000L } ?: return null
            }
            line == "#EXT-X-DISCONTINUITY" -> discontinuity = true
            line == "#EXT-X-INDEPENDENT-SEGMENTS" || line.startsWith("#EXT-X-VERSION:") ||
                line.startsWith("#EXT-X-PLAYLIST-TYPE:") || line.startsWith("#EXT-X-PROGRAM-DATE-TIME:") ||
                line.startsWith("#EXT-X-ALLOW-CACHE:") || line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE:") -> Unit
            // Refuse everything else: keys, fMP4 init segments, alternate/master streams, byteranges, URLs, etc.
            line.startsWith("#EXT") -> return null
            line.startsWith('#') -> Unit
            else -> {
                val length = duration ?: return null
                if (!DVR_TS_NAME.matches(line) || segments.size >= DVR_MAX_SEGMENTS) return null
                segments += DvrSourceSegment((mediaSequence ?: 0L) + segments.size, line, length, discontinuity)
                duration = null
                discontinuity = false
            }
        }
    }
    val declared = target ?: return null
    if (duration != null || segments.isEmpty() || segments.any { (it.duration + 500) / 1000 > declared }) return null
    return DvrSource(declared, ended, segments)
}
