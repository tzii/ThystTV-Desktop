package thysttv

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.*
import java.io.IOException
import java.net.URI
import java.nio.ByteBuffer
import javax.net.ssl.HttpsURLConnection
import kotlin.math.abs

/**
 * Where a Twitch recording is, on Twitch's timeline. When a streamer's connection drops, the recording leaves that
 * time out, but the video's own clock runs on. From there the player is seconds or minutes ahead of the playlist, which
 * is what the length, chat, chapters and other devices count in, and what the player itself looks a target up in.
 *
 * So when the player arrives later than it was sent, or its clock jumps, that isn't progress. It goes into [ahead].
 * That is only exact to a segment. With [RecordingGaps], it is known beforehand.
 */
internal class RecordingClock(private val now: () -> Long = { System.nanoTime() / 1_000_000L }) {
    /** How far the player's clock is ahead of the recording at this point. */
    var ahead = 0L
        private set
    /** Where the player is known to be [ahead] from. It never gets less far ahead along a recording. */
    private var since = 0L
    private var position = 0L
    private var at = 0L
    private var goal = 0L
    private var asked = 0L
    private var sentAt = 0L
    private var arriving = false
    private var known = false

    /** How far ahead the player's clock is at [target], as far as that shows from what has been played. */
    fun aheadAt(target: Long): Long? = ahead.takeIf { it == 0L || target >= since }

    /** The player was sent to [target], which is [clock] for the player. [ahead] is null when it will show on arrival. */
    fun sent(target: Long, ahead: Long? = null, clock: Long = target) {
        if (ahead == null || ahead != this.ahead) since = target
        this.ahead = ahead ?: 0
        known = ahead != null
        position = target
        goal = target
        asked = clock
        sentAt = now()
        arriving = true
    }

    /** The player's clock says [player], and is known to be [ahead] there. */
    fun correct(player: Long, ahead: Long): Long {
        this.ahead = ahead
        position = player - ahead
        since = position
        at = now()
        return position
    }

    /** The player's clock says [player]. Returns the position in the recording. */
    fun update(player: Long): Long {
        val time = now()
        val here = player - ahead
        if (arriving) {
            val past = here - goal
            when {
                // While loading, the player already says that it is where it was sent.
                abs(player - asked) < MOVED -> Unit
                // Just after a jump this can still be where the player came from.
                past !in -STEP..STEP && time - sentAt < SETTLE -> return position
                known -> { position = here; arriving = false }
                past > STEP -> { ahead += past; arriving = false }
                // On the way to the target from a little before.
                else -> { position = here; if (past >= MOVED) arriving = false }
            }
        } else {
            val moved = here - position
            val passed = (time - at).coerceAtLeast(0)
            if (moved in -STEP..STEP + passed.coerceAtMost(10_000) * FASTEST) position = here
            else {
                // The player went on for a moment before or after the gap, unless it was waiting for data.
                val played = passed.coerceAtMost(SETTLE)
                ahead += moved - played
                position += played
                since = position
            }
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

/**
 * How far the player's clock is ahead in each part of a recording. Twitch's playlist marks where a part starts whose time
 * doesn't follow from the one before, so one time stamp for each part is enough, and none without such marks.
 */
internal class RecordingGaps private constructor(playlist: MediaPlaylist, private val read: suspend (String, Int) -> ByteArray) {
    private class Part(val start: Long, val segment: MediaSegment) { var time: Long? = null }

    private val parts = ArrayList<Part>()
    private val length = playlist.millis
    private val ended = playlist.ended

    init {
        var at = 0L
        for (segment in playlist.segments) {
            if (segment.breaks || parts.isEmpty()) parts += Part(at, segment)
            at += segment.millis
        }
    }

    /** False for what a running broadcast has added since. */
    fun covers(position: Long) = ended || position < length

    /** Null when the part's time stamp can't be read, or when the video's clock started over, as it does after 26½ hours. */
    suspend fun ahead(position: Long): Long? {
        if (parts.size < 2) return 0
        return ahead(parts.last { it.start <= position.coerceAtLeast(0) })
    }

    /** The same for where the player is, when its clock says [player] and it has played on from [position]. */
    suspend fun aheadAfter(position: Long, player: Long): Long? {
        if (parts.size < 2) return 0
        for (index in parts.indexOfLast { it.start <= position }.coerceAtLeast(0)..parts.lastIndex) {
            val ahead = ahead(parts[index]) ?: return null
            if (index == parts.lastIndex || player - ahead < parts[index + 1].start) return ahead
        }
        return null
    }

    private suspend fun ahead(part: Part): Long? =
        (time(part) ?: return null).minus(time(parts.first()) ?: return null).minus(part.start).takeIf { it > -TOLERANCE }

    private suspend fun time(part: Part): Long? = part.time ?: try {
        val segment = read(part.segment.url, SEGMENT_START)
        part.segment.init?.let { fragmentTime(read(it, SEGMENT_START), segment) } ?: pictureTime(segment)
    } catch (_: IOException) { null }?.also { part.time = it }

    companion object {
        private const val TOLERANCE = 5_000L
        private const val SEGMENT_START = 8 * 1024
        private const val PLAYLIST_LIMIT = 4 * 1024 * 1024

        suspend fun of(url: String, read: suspend (String, Int) -> ByteArray = ::webStart): RecordingGaps? = try {
            val text = read(url, PLAYLIST_LIMIT)
            if (text.size == PLAYLIST_LIMIT) null else RecordingGaps(parseMediaPlaylist(text.toString(Charsets.UTF_8), url), read)
        } catch (_: IOException) { null } catch (_: PlaybackUnavailable) { null }
    }
}

/** When the first picture in an MPEG-TS segment is shown, in milliseconds on the video's clock. */
internal fun pictureTime(segment: ByteArray): Long? {
    fun byte(at: Int) = segment[at].toLong() and 255
    for (start in 0..segment.size - 188 step 188) {
        if (byte(start) != 0x47L) return null
        if (byte(start + 1) and 0x40 == 0L) continue
        val body = start + 4 + if (byte(start + 3) and 0x20 != 0L) 1 + byte(start + 4).toInt() else 0
        if (body + 14 > start + 188 || byte(body) != 0L || byte(body + 1) != 0L || byte(body + 2) != 1L) continue
        if (byte(body + 3) !in 0xE0L..0xEFL || byte(body + 7) and 0x80 == 0L) continue
        val time = (byte(body + 9) shr 1 and 7 shl 30) or (byte(body + 10) shl 22) or (byte(body + 11) shr 1 shl 15) or
            (byte(body + 12) shl 7) or (byte(body + 13) shr 1)
        return time / 90
    }
    return null
}

/** When an MP4 segment starts, in milliseconds on the video's clock. [init] says in what its time is counted. */
internal fun fragmentTime(init: ByteArray, segment: ByteArray): Long? {
    /** The number at [skip] bytes into a box, or [late] when its times take eight bytes instead of four. */
    fun ByteArray.number(box: String, skip: Int, late: Int, wide: Boolean): Long? {
        val at = String(this, Charsets.ISO_8859_1).indexOf(box).takeIf { it >= 0 } ?: return null
        if (at + 4 + late + 8 > size) return null
        val long = this[at + 4].toInt() == 1
        val bytes = ByteBuffer.wrap(this, at + 4 + if (long) late else skip, 8)
        return if (long && wide) bytes.long else bytes.int.toLong() and 0xFFFFFFFFL
    }
    val scale = init.number("mdhd", 12, 20, wide = false)?.takeIf { it > 0 } ?: return null
    return segment.number("tfdt", 4, 4, wide = true)?.let { (it * 1000.0 / scale).toLong() }
}

/** The first [size] bytes of a file, or all of it when it is shorter. */
private suspend fun webStart(url: String, size: Int): ByteArray = runInterruptible(Dispatchers.IO) {
    if (!isSecureUrl(url)) throw IOException("Not a secure address")
    val connection = URI(url).toURL().openConnection() as HttpsURLConnection
    try {
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = 8_000
        connection.readTimeout = 12_000
        connection.setRequestProperty("Range", "bytes=0-${size - 1}")
        if (connection.responseCode !in setOf(200, 206)) throw IOException("HTTP ${connection.responseCode}")
        connection.inputStream.use { it.readNBytes(size) }
    } finally {
        connection.disconnect()
    }
}
