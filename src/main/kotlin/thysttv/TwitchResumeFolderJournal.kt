package thysttv

import java.security.MessageDigest
import java.util.UUID

/** An explicitly selected, already synchronized user folder. No service is contacted by this protocol. */
internal interface ResumeFolderStorage {
    data class Blob(val name: String, val text: String)

    /** Null denotes missing permissions/unavailable storage, not an empty accessible journal. */
    fun read(path: List<String>): List<Blob>?
    fun write(path: List<String>, blob: Blob): Boolean
}

internal sealed interface ResumeFolderProgress {
    data object Empty : ResumeFolderProgress
    data object Unavailable : ResumeFolderProgress
    data object Complete : ResumeFolderProgress
    data class Position(val positionMillis: Long) : ResumeFolderProgress
}

/**
 * Same protocol on Android/desktop: an opaque account+VoD partition, two alternating slots per
 * device. Only the device that owns a slot writes to it. No clock, tokens, URL, raw IDs or names.
 *
 * Highest valid progress wins; completion dominates old progress. Delayed writes from an offline
 * device cannot make playback go backwards. Start Over is a local override, not a global rewind.
 */
internal class TwitchResumeFolderJournal(private val storage: ResumeFolderStorage, private val device: String) {
    private data class Point(val position: Long, val duration: Long, val complete: Boolean = false) {
        val rank get() = if (complete) Long.MAX_VALUE else position
    }

    private data class Slot(val name: String, val point: Point)

    init { require(deviceFormat.matches(device)) }

    fun latest(userId: String, vodId: String, durationMillis: Long? = null): ResumeFolderProgress =
        synchronized(journalLock) {
            val path = scopePath(userId, vodId) ?: return@synchronized ResumeFolderProgress.Empty
            val slots = read(path) ?: return@synchronized ResumeFolderProgress.Unavailable
            if (slots.any { it.point.complete }) return@synchronized ResumeFolderProgress.Complete
            val current = durationMillis?.takeIf { it > 0 }
            slots.asSequence().map { it.point.position }
                .filter { current == null || canResume(it, current) }.maxOrNull()
                ?.let(ResumeFolderProgress::Position) ?: ResumeFolderProgress.Empty
        }

    fun checkpoint(userId: String, vodId: String, positionMillis: Long, durationMillis: Long): Boolean {
        if (!canResume(positionMillis, durationMillis)) return false
        return publish(userId, vodId, Point(positionMillis, durationMillis))
    }

    /** Call only on a definite ended event for the chosen video. Never use for an explicit restart. */
    fun complete(userId: String, vodId: String): Boolean = publish(userId, vodId, Point(0, 0, true))

    private fun publish(userId: String, vodId: String, candidate: Point) = synchronized(journalLock) {
        val path = scopePath(userId, vodId) ?: return@synchronized false
        val slots = read(path) ?: return@synchronized false
        val highest = slots.asSequence().map { it.point }.filter {
            // An out-of-range older position on a changed/truncated video can't block a
            // newly valid slot. The completed marker still always wins.
            it.complete || candidate.complete || canResume(it.position, candidate.duration)
        }.maxOfOrNull { it.rank }
        if (highest != null && candidate.rank <= highest) return@synchronized true
        // Keep the other slot intact while writing. SAF providers do not promise atomic replacement.
        val first = "$device-0.tvp"
        val second = "$device-1.tvp"
        val byName = slots.associateBy { it.name }
        val name = if ((byName[first]?.point?.rank ?: -1) <= (byName[second]?.point?.rank ?: -1)) first else second
        val scope = path.last()
        val state = if (candidate.complete) "complete" else "position"
        val payload = "$HEADER\n$scope\n$name\n$state\n${candidate.position}\n${candidate.duration}"
        storage.write(path, ResumeFolderStorage.Blob(name, "$payload\n${digest(payload)}"))
    }

    private fun read(path: List<String>): List<Slot>? {
        val blobs = storage.read(path) ?: return null
        if (blobs.size > MAX_RECORDS) return null
        val seen = mutableSetOf<String>()
        val invalid = mutableSetOf<String>()
        val scope = path.last()
        val valid = mutableListOf<Slot>()
        for ((name, value) in blobs) {
            if (!recordName.matches(name)) continue
            if (!seen.add(name)) {
                invalid += name
                continue
            }
            if (value.length > MAX_RECORD_BYTES) continue
            val lines = value.split('\n')
            if (lines.size != 7 || lines[0] != HEADER || lines[1] != scope || lines[2] != name ||
                !same(lines[6], digest(lines.take(6).joinToString("\n")))) continue
            val position = lines[4].toLongOrNull() ?: continue
            val duration = lines[5].toLongOrNull() ?: continue
            if (lines[4] != position.toString() || lines[5] != duration.toString()) continue
            val point = when (lines[3]) {
                "complete" -> if (position == 0L && duration == 0L) Point(0, 0, true) else continue
                "position" -> if (canResume(position, duration)) Point(position, duration) else continue
                else -> continue
            }
            valid += Slot(name, point)
        }
        // Ambiguous provider duplicates are never consumed, even if one of them is well formed.
        return valid.filter { it.name !in invalid }
    }

    companion object {
        const val DIRECTORY = "ThystTV-Resume-v1"
        const val MAX_RECORDS = 64
        const val MAX_RECORD_BYTES = 512
        const val MAX_CONTAINER_CHILDREN = 512
        private const val HEADER = "thysttv-resume-folder/1"
        private const val MAX_MS = 604_800_000L
        private val journalLock = Any()
        private val userIdPattern = Regex("[1-9][0-9]{0,31}")
        private val vodIdPattern = Regex("[1-9][0-9]{0,19}")
        private val deviceFormat = Regex("[0-9a-f]{32}")
        private val recordName = Regex("[0-9a-f]{32}-[01]\\.tvp")
        private val shard = Regex("[0-9a-f]{2}")
        private val key = Regex("[0-9a-f]{64}")
        private const val HEX = "0123456789abcdef"

        fun isDeviceId(value: String) = deviceFormat.matches(value)
        fun isOwnerKey(value: String) = key.matches(value)
        fun ownerKey(userId: String): String? =
            userId.takeIf(userIdPattern::matches)?.let { digest("$HEADER/owner\u0000$it") }
        fun newDeviceId(): String = UUID.randomUUID().toString().replace("-", "")
        fun isRecordName(value: String) = recordName.matches(value)
        fun isScopePath(path: List<String>): Boolean = path.size == 3 && path[0] == DIRECTORY &&
            shard.matches(path[1]) && key.matches(path[2]) && path[2].startsWith(path[1])

        private fun scopePath(userId: String, vodId: String): List<String>? {
            if (!userIdPattern.matches(userId) || !vodIdPattern.matches(vodId)) return null
            val key = digest("$HEADER\u0000$userId\u0000$vodId")
            return listOf(DIRECTORY, key.take(2), key)
        }

        private fun canResume(position: Long, duration: Long): Boolean =
            duration in 1..MAX_MS && position in 3_000 until (duration - (duration / 100).coerceIn(2_000, 10_000))

        fun isResumable(position: Long, duration: Long): Boolean = canResume(position, duration)

        private fun same(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
        private fun digest(input: String) = buildString(64) {
            for (byte in MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))) {
                val n = byte.toInt() and 0xff
                append(HEX[n shr 4]).append(HEX[n and 0xf])
            }
        }
    }
}
