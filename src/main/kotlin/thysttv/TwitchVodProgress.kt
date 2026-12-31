package thysttv

import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.HexFormat

/** Desktop-only resume. Disk contains opaque account/video keys and positions, not account names,
 * timestamps of viewing, URLs, credentials or other application state. */
internal class TwitchVodProgressStore(private val file: Path = defaultPath()) {
    /** Zero means there is no resumable position. An absent/zero duration means not loaded yet. */
    fun positionFor(session: TwitchSession, vodId: String, durationMillis: Long? = null): Long {
        val key = progressKey(session, vodId) ?: return 0
        return synchronized(ioLock) {
            val position = readSafely()?.get(key) ?: return@synchronized 0
            if (durationMillis != null && durationMillis > 0 && !resumable(position, durationMillis)) 0 else position
        }
    }

    /** One read for the whole History screen. The shelf is shared, but checkpoints belong to a viewer. */
    fun unfinished(session: TwitchSession, history: List<HelixItem>, now: Long = System.currentTimeMillis()): Map<String, Long> {
        val saved = synchronized(ioLock) { readSafely() } ?: return emptyMap()
        if (saved.isEmpty()) return emptyMap()
        return buildMap {
            for (item in history) {
                if (item.kind != HelixKind.VIDEO || item.live || (item.expiresAt ?: Long.MAX_VALUE) <= now) continue
                val key = progressKey(session, item.id) ?: continue
                val position = saved[key] ?: continue
                val duration = item.vodDurationMillis
                if (duration == null || duration == 0L || resumable(position, duration)) put(item.id, position)
            }
        }
    }

    /**
     * Record a position only after successful native player callbacks for this exact route.
     * Loading and the first few seconds don't overwrite an old checkpoint. Confirmed completion
     * via an ordinary position near the end forgets it. A definitely stale position beyond
     * the reported duration is rejected rather than being treated as an end event.
     */
    fun save(session: TwitchSession, vodId: String, positionMillis: Long, durationMillis: Long): Boolean {
        val key = progressKey(session, vodId) ?: return false
        if (durationMillis !in 1..MAX_POSITION || positionMillis !in 0..durationMillis) return false
        if (positionMillis < MIN_POSITION) return true
        return replace(key, if (resumable(positionMillis, durationMillis)) positionMillis else null)
    }

    /** Explicit Start over or a confirmed Ended event. Call only for the selected account/VoD. */
    fun clear(session: TwitchSession, vodId: String): Boolean {
        val key = progressKey(session, vodId) ?: return false
        return replace(key, null)
    }

    /** Forgets every video, for all accounts. A file that can't be read is replaced as well. */
    fun clearAll(): Boolean = synchronized(ioLock) { writeSafely(emptyMap()) }

    private fun replace(key: String, position: Long?): Boolean = synchronized(ioLock) {
        val before = readSafely() ?: return@synchronized false
        // A no-op doesn't touch disk or preferentially evict another recording.
        if (before[key] == position) return@synchronized true
        val after = linkedMapOf<String, Long>()
        if (position != null) after[key] = position
        for ((existing, value) in before) if (existing != key && after.size < MAX_ENTRIES) after[existing] = value
        writeSafely(after)
    }

    /** An unsafe or corrupt ledger is not silently discarded or rewritten on the next save. */
    private fun readSafely(): Map<String, Long>? = try {
        if (Files.notExists(file, NOFOLLOW_LINKS)) emptyMap()
        else if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) null
        else {
            val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(MAX_BYTES + 1) }
            if (bytes.size > MAX_BYTES) null else parse(bytes)
        }
    } catch (_: IOException) { null } catch (_: SecurityException) { null }

    private fun parse(bytes: ByteArray): Map<String, Long>? {
        val lines = bytes.toString(Charsets.UTF_8).split('\n')
        if (lines.firstOrNull() != HEADER || lines.size > MAX_ENTRIES + 1) return null
        val result = linkedMapOf<String, Long>()
        for (row in lines.drop(1)) {
            val key = row.substringBefore('=')
            val text = row.substringAfter('=', "")
            val position = text.toLongOrNull() ?: return null
            if (!keyPattern.matches(key) || position !in MIN_POSITION..MAX_POSITION ||
                position.toString() != text || result.put(key, position) != null) return null
        }
        return result
    }

    private fun writeSafely(entries: Map<String, Long>): Boolean = try {
        val parent = Files.createDirectories(file.toAbsolutePath().parent)
        val pending = Files.createTempFile(parent, ".twitch-resume-", ".tmp")
        try {
            Files.writeString(pending, buildString {
                append(HEADER)
                for ((key, position) in entries) append('\n').append(key).append('=').append(position)
            })
            try {
                Files.move(pending, file, ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(pending, file, REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(pending)
        }
        true
    } catch (_: IOException) { false } catch (_: SecurityException) { false }

    companion object {
        const val MAX_ENTRIES = 256
        private const val HEADER = "thysttv-twitch-vod-resume/1"
        private const val MAX_BYTES = 32_768
        private const val MIN_POSITION = 3_000L
        private const val MAX_POSITION = 365L * 24 * 60 * 60 * 1_000
        private val clientPattern = Regex("[A-Za-z0-9]{1,128}")
        private val userPattern = Regex("[1-9][0-9]{0,31}")
        private val vodPattern = Regex("[1-9][0-9]{0,19}")
        private val keyPattern = Regex("[0-9a-f]{64}")
        private val ioLock = Any()

        private fun defaultPath(): Path {
            val local = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }
            val dir = if (local != null) Path.of(local, "ThystTV-Preview")
                else Path.of(System.getProperty("user.home"), ".thysttv-preview")
            return dir.resolve("twitch-vod-resume-v1.txt")
        }

        private fun progressKey(session: TwitchSession, vodId: String): String? {
            // Twitch video and user IDs are canonical decimal values. Don't reuse URL parsing or
            // convert to a Java long; 20 decimal digits need not fit in a signed 64-bit number.
            if (!clientPattern.matches(session.clientId) || !userPattern.matches(session.userId) ||
                !vodPattern.matches(vodId)) return null
            val key = "$HEADER\u0000${session.clientId}\u0000${session.userId}\u0000$vodId"
            val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
            return HexFormat.of().formatHex(digest)
        }

        private fun resumable(position: Long, duration: Long): Boolean {
            if (position < MIN_POSITION || duration !in 1..MAX_POSITION) return false
            // Drop the last 2–10 seconds, proportional for recordings between 200 and 1000 seconds.
            return position < duration - (duration / 100).coerceIn(2_000, 10_000)
        }
    }
}
