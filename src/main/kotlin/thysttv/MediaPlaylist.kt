package thysttv

import java.net.URI
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import kotlin.math.roundToLong

/**
 * [at] is when the broadcast reached this part, which stays the same when a playlist is requested again. [breaks] when the
 * video's clock may not continue from the part before.
 */
internal class MediaSegment(val url: String, val millis: Long, val title: String, val init: String?, val at: Long?, val breaks: Boolean = false) {
    override fun toString() = "MediaSegment($millis ms)"
}

internal class MediaPlaylist(val segments: List<MediaSegment>, val ended: Boolean) {
    val millis get() = segments.sumOf { it.millis }
}

/** The part of a recording that covers a time range. Whole segments only, so it can start a little early. */
internal class SegmentRange(val first: Int, val count: Int, val startMillis: Long, val millis: Long)

internal val UNSUPPORTED_MEDIA get() = tr("Twitch uses a format here that can’t be saved.")
private val uriAttribute = Regex("URI=\"([^\"]+)\"")

/** Reads one quality's segments. Encrypted or byte-range media is refused instead of being saved broken. */
internal fun parseMediaPlaylist(text: String, base: String): MediaPlaylist {
    if (!text.trimStart('\uFEFF', ' ', '\n', '\r').startsWith("#EXTM3U")) throw PlaybackUnavailable(UNSUPPORTED_MEDIA)
    val root = URI(base)
    fun resolve(value: String): String =
        runCatching { root.resolve(value).toString() }.getOrNull()?.takeIf(::isSecureUrl) ?: throw PlaybackUnavailable(UNSUPPORTED_MEDIA)
    val segments = ArrayList<MediaSegment>()
    var ended = false
    var init: String? = null
    var at: Long? = null
    var millis: Long? = null
    var title = ""
    var breaks = false
    for (raw in text.lineSequence()) {
        val line = raw.trim()
        when {
            line.isEmpty() -> Unit
            line.startsWith("#EXTINF:") -> {
                millis = line.substring(8).substringBefore(',').trim().toDoubleOrNull()?.takeIf { it in 0.0..3600.0 }?.let { (it * 1000).roundToLong() }
                title = line.substringAfter(',', "").trim()
            }
            line.startsWith("#EXT-X-MAP:") -> {
                if ("BYTERANGE=" in line) throw PlaybackUnavailable(UNSUPPORTED_MEDIA)
                init = resolve(uriAttribute.find(line)?.groupValues?.get(1) ?: throw PlaybackUnavailable(UNSUPPORTED_MEDIA))
            }
            line.startsWith("#EXT-X-KEY:") -> if ("METHOD=NONE" !in line) throw PlaybackUnavailable(UNSUPPORTED_MEDIA)
            line.startsWith("#EXT-X-BYTERANGE") -> throw PlaybackUnavailable(UNSUPPORTED_MEDIA)
            line.startsWith("#EXT-X-PROGRAM-DATE-TIME:") -> at =
                try { OffsetDateTime.parse(line.substringAfter(':')).toInstant().toEpochMilli() } catch (_: DateTimeParseException) { null }
            line.startsWith("#EXT-X-ENDLIST") -> ended = true
            line == "#EXT-X-DISCONTINUITY" -> breaks = true
            line.startsWith("#") -> Unit
            else -> {
                val length = millis ?: continue
                // Twitch refuses the original of a part it muted, but can still list it.
                segments += MediaSegment(resolve(line.replace("-unmuted", "-muted")), length, title, init, at, breaks)
                // The next part follows directly when it has no time of its own.
                at = at?.plus(length)
                millis = null
                title = ""
                breaks = false
            }
        }
    }
    return MediaPlaylist(segments, ended)
}

internal fun selectSegments(segments: List<MediaSegment>, from: Long, to: Long): SegmentRange? {
    var start = 0L
    var first = -1
    var count = 0
    var firstStart = 0L
    var total = 0L
    segments.forEachIndexed { index, segment ->
        val end = start + segment.millis
        if (end > from && start < to) {
            if (first < 0) { first = index; firstStart = start }
            count++
            total += segment.millis
        }
        start = end
    }
    return if (first < 0) null else SegmentRange(first, count, firstStart, total)
}
