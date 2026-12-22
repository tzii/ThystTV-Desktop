package thysttv

import org.openani.mediamp.mpv.MPVHandle
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.HexFormat

private val supportedVideo = arrayOf("mp4", "m4v", "mov", "mkv", "webm", "avi", "ts")

internal suspend fun chooseLocalVideo(): Path? = FileWindows.open(tr("Open a local video"), tr("Videos"), *supportedVideo)

/** No path, filename or shell input is sent to Twitch, saved in the history or printed by toString. */
internal class LocalVideo private constructor(val uri: String, val title: String, val resumeKey: String) {
    override fun toString(): String = "LocalVideo"
    fun asItem() = DemoItem("local-file", title, tr("Local video"), "", true, 0L, "")

    companion object {
        private const val TS_PACKET = 188

        /** Accept regular media files only, not URL shortcuts or playlists renamed as videos. */
        fun open(path: Path): LocalVideo {
            val file = path.toAbsolutePath().normalize()
            require(file.toUri().rawAuthority == null)
            val actual = file.toRealPath()
            require(actual.toUri().rawAuthority == null)
            val attributes = Files.readAttributes(actual, BasicFileAttributes::class.java)
            require(attributes.isRegularFile && Files.isReadable(actual) && attributes.size() >= 12)
            val name = actual.fileName.toString()
            val extension = name.substringAfterLast('.', "").lowercase()
            require(extension in supportedVideo)
            val header = Files.newInputStream(actual).use { it.readNBytes(TS_PACKET + 1) }
            require(header.size >= 12)
            val signature = header.toString(Charsets.ISO_8859_1)
            require(when (extension) {
                "mov", "mp4", "m4v" -> signature.substring(4, 8) in setOf("ftyp", "moov", "wide", "free", "mdat")
                "mkv", "webm" -> signature.startsWith("\u001a\u0045\u00df\u00a3")
                "avi" -> signature.startsWith("RIFF") && signature.startsWith("AVI ", 8)
                // Every packet of a transport stream starts with the same byte.
                "ts" -> header.size > TS_PACKET && signature[0] == 'G' && signature[TS_PACKET] == 'G'
                else -> false
            })
            // Replacement at the same path should not inherit the previous recording's position.
            val uri = actual.toUri().toASCIIString()
            val identity = "$uri\u0000${attributes.size()}\u0000${attributes.lastModifiedTime()}"
            val digest = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
            return LocalVideo(uri, name.filterNot { it.isISOControl() }, HexFormat.of().formatHex(digest))
        }
    }
}

/** At most 64 opaque recording identifiers and their positions. Never persist URLs or file paths. */
internal class LocalResumeStore(
    private val file: Path = Path.of(
        System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() } ?: System.getProperty("user.home"),
        if (System.getenv("LOCALAPPDATA").isNullOrBlank()) ".thysttv-preview" else "ThystTV-Preview",
        "local-resume-v1.txt",
    )
) {
    private val keyPattern = Regex("[0-9a-f]{64}")
    private val maxMillis = 365L * 24 * 60 * 60 * 1000

    @Synchronized
    fun positionFor(video: LocalVideo): Long = try {
        load()[video.resumeKey] ?: 0L
    } catch (_: IOException) { 0L } catch (_: SecurityException) { 0L }

    private fun load(): Map<String, Long> {
        if (!Files.isRegularFile(file)) return emptyMap()
        val snapshot = Files.newInputStream(file).use { it.readNBytes(8193) }
        if (snapshot.size > 8192) return emptyMap()
        val result = linkedMapOf<String, Long>()
        for (row in snapshot.toString(Charsets.UTF_8).lineSequence()) {
            if (result.size >= 64) break
            val key = row.substringBefore('=')
            val position = row.substringAfter('=', "").toLongOrNull() ?: continue
            if (keyPattern.matches(key) && position in 1000L..maxMillis) result.putIfAbsent(key, position)
        }
        return result
    }

    /** Explicit EOF or a position within the final two seconds clears the checkpoint. */
    @Synchronized
    fun save(video: LocalVideo, millis: Long, duration: Long, ended: Boolean = false): Boolean {
        if (!ended && (millis !in 1000L..maxMillis || duration <= 0)) return false
        return try {
            val previous = load()
            val key = video.resumeKey
            val next = linkedMapOf<String, Long>()
            if (!ended && millis < duration - 2000L) next[key] = millis
            for ((other, value) in previous) if (other != key && next.size < 64) next[other] = value
            if (next == previous) return true
            val parent = Files.createDirectories(file.toAbsolutePath().parent)
            val temp = Files.createTempFile(parent, ".local-resume-", ".tmp")
            try {
                Files.writeString(temp, next.entries.joinToString("\n") { "${it.key}=${it.value}" })
                try { Files.move(temp, file, ATOMIC_MOVE, REPLACE_EXISTING) }
                catch (_: AtomicMoveNotSupportedException) { Files.move(temp, file, REPLACE_EXISTING) }
            } finally { Files.deleteIfExists(temp) }
            true
        } catch (_: IOException) { false } catch (_: SecurityException) { false }
    }
}

/** Don't seek outside the clip, or let a stale/invalid playhead wrap around to the start. */
internal fun skipTarget(position: Long, duration: Long, forward: Boolean): Long? {
    if (duration <= 0 || position < 0L) return null
    val current = position.coerceAtMost(duration)
    return if (forward) current + (duration - current).coerceAtMost(10_000L)
    else (current - 10_000L).coerceAtLeast(0L)
}


/**
 * Do not follow external references in user files or scan neighboring subtitles/audio.
 * Enable references only for the two packaged HLS manifests with known segment names.
 */
internal fun configureMediaSource(handle: MPVHandle, bundled: Boolean) {
    if (!handle.setPropertyString("autoload-files", "no") ||
        !handle.setPropertyString("access-references", if (bundled) "yes" else "no") ||
        handle.getPropertyString("autoload-files") != "no" ||
        handle.getPropertyString("access-references") != (if (bundled) "yes" else "no")) {
        check(bundled) { "Unable to isolate the selected local video." }
    }
    // Frames that can't be decoded in a row before the player gives up the graphics card for good. A stream often goes on in
    // the middle of a group of pictures, such as after "Audio only", and only its next full picture, seconds later, can be shown.
    handle.setPropertyString("vd-lavc-software-fallback", if (bundled) "300" else "3")
}

/** Whether the graphics card decodes the picture, or null while that isn't known. */
internal fun onGraphicsCard(decoder: String?): Boolean? = decoder?.ifEmpty { null }?.let { it != "no" && !it.endsWith("-copy") }

/** Starts only the decoder again. The picture stands still until the next full one, and nothing is loaded again. */
internal fun restartDecoder(handle: MPVHandle) {
    val wanted = handle.getPropertyString("hwdec") ?: return
    handle.setPropertyString("hwdec", "no")
    handle.setPropertyString("hwdec", wanted)
}

/**
 * Notices when a picture that the graphics card decoded is left to the processor, which costs many times the power.
 * Asked about once a second.
 */
internal class DecoderWatch(private val clock: () -> Long = { System.nanoTime() / 1_000_000L }) {
    private var hard = false
    private var soft = 0
    private var at: Long? = null

    /** Something else plays now. */
    fun opened() { hard = false; soft = 0 }

    /** True when it should start again. One that is lost again at once is left as it is for a while. */
    fun lost(hardware: Boolean?): Boolean {
        when (hardware) {
            true -> { hard = true; soft = 0 }
            false -> if (hard && ++soft >= 2 && at?.let { clock() - it < AGAIN } != true) { at = clock(); soft = 0; return true }
            null -> {}
        }
        return false
    }

    private companion object { const val AGAIN = 60_000L }
}


/** Consume a requested reset once, and only on a matching successful playback. */
internal class RestartCheckpoint {
    private var pending: Long? = null
    fun request(id: Long) { pending = id }
    fun consume(id: Long, ready: Boolean): Boolean {
        if (!ready || id != pending) return false
        pending = null
        return true
    }
}
