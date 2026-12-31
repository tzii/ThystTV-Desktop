package thysttv

import com.sun.jna.Memory
import com.sun.jna.Platform
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinBase
import com.sun.jna.platform.win32.WinNT
import com.sun.jna.ptr.IntByReference
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** How far back a live stream can be rewound. [Memory] keeps what fits there, usually some minutes. */
enum class RewindKeep(private val text: String, val millis: Long) {
    Memory(word("A few minutes"), 0), HalfHour(word("30 minutes"), 30 * 60_000L), Hour(word("1 hour"), 60 * 60_000L),
    TwoHours(word("2 hours"), 120 * 60_000L), FourHours(word("4 hours"), 240 * 60_000L);

    val label get() = tr(text)
}

/**
 * The player writes a live stream into one file and never takes anything out of it. This tells which part at its start
 * is older than [keepMillis], so that its space can be given back.
 *
 * It counts the time during which the file grew. Twitch sends a stream no slower than it happens, so what is some
 * minutes behind the newest part was written at most that long ago, whatever the stream's own clock says after an ad.
 */
internal class RewindTrim(private val keepMillis: Long) {
    private class Mark(val at: Long, val size: Long)

    private val marks = ArrayDeque<Mark>()
    private var active = 0L
    private var lastSize = 0L
    private var grewAt = -1L
    private var cutAt = -1L
    /** Everything in the file before this isn't needed any more. */
    var cut = 0L
        private set

    fun update(now: Long, size: Long, behindMillis: Long, room: Boolean = true, hold: Boolean = false) {
        // Video arrives in parts of some seconds, so the time since the last part counts, and not only since the last look.
        if (grewAt < 0) grewAt = now
        if (size > lastSize) {
            active += (now - grewAt).coerceIn(0, 5_000)
            grewAt = now
        }
        lastSize = size
        if (active - (marks.lastOrNull()?.at ?: -EVERY) >= EVERY) marks += Mark(active, size)
        if (hold) return
        val keep = maxOf(if (room) keepMillis else minOf(keepMillis, SHORT), behindMillis + SPARE)
        while (marks.isNotEmpty() && marks.first().at < active - keep) marks.removeFirst().let { cut = it.size; cutAt = it.at }
    }

    /** What is still there of [window]. */
    fun left(window: LiveWindow): LiveWindow = if (cutAt < 0) window else
        window.copy(startMillis = maxOf(window.startMillis, window.endMillis - (active - cutAt) + EDGE).coerceAtMost(maxOf(window.startMillis, window.positionMillis)))

    companion object {
        const val EVERY = 10_000L
        /** Kept behind what is being watched, whatever the setting says. */
        const val SPARE = 60_000L
        /** The player reads a little before the point it goes to. */
        const val EDGE = 15_000L
        const val SHORT = 5 * 60_000L
    }
}

/** The file that a live stream is kept in while it plays. The player deletes it when the stream is closed. */
internal class RewindDisk(
    keepMillis: Long, private val folder: Path = folder(), private val step: Long = STEP,
    private val freeSpace: (Path) -> Long = ::room,
    private val background: (() -> Unit) -> Unit = { Thread.startVirtualThread(it) },
) {
    private val trim = RewindTrim(keepMillis)
    private var asked = 0L
    private var checkedAt: Long? = null
    @Volatile private var checking = false
    @Volatile private var available = Long.MAX_VALUE
    @Volatile private var trimming = false
    @Volatile private var refused = false
    @Volatile private var closed = false

    /** A short rewind window can't help if the player needs all of it or Windows refuses to release space. */
    val needsMemory: Boolean get() = available < GIB || (refused && available < 2 * GIB)

    fun close() { closed = true }

    /** [size] is how much the player wrote so far. */
    fun follow(now: Long, size: Long, window: LiveWindow): LiveWindow {
        if (closed) return window
        // Check before the first trim, while holding the current position and even after a failed trim.
        val lastCheck = checkedAt
        if (!checking && (lastCheck == null || now - lastCheck >= CHECK_EVERY)) {
            checkedAt = now
            checking = true
            background {
                try { available = freeSpace(folder) } finally { checking = false }
            }
        }
        // Keep checking space, but never trim from an unknown position or the old position during a seek.
        val hold = !window.valid || window.seekPending
        trim.update(now, size, window.behindMillis, room = available >= 2 * GIB, hold = hold)
        val until = trim.cut / BLOCK * BLOCK
        // Not for every few seconds of video.
        if (!hold && !needsMemory && !trimming && !refused && until - asked >= step) {
            asked = until
            trimming = true
            background {
                try {
                    if (!closed && !giveBack(until)) refused = true
                } catch (_: IOException) {
                    refused = true
                } finally {
                    if (refused) System.err.println("[thysttv] Could not shorten the rewind file")
                    trimming = false
                }
            }
        }
        return trim.left(window)
    }

    /** Makes a hole at the start of the file, which takes no space. Everything after it stays where it is. */
    private fun giveBack(until: Long): Boolean {
        val path = files(folder).maxByOrNull { Files.getLastModifiedTime(it) } ?: return false
        val kernel = Kernel32.INSTANCE
        val handle = kernel.CreateFile(path.toString(), WinNT.GENERIC_READ or WinNT.GENERIC_WRITE,
            WinNT.FILE_SHARE_READ or WinNT.FILE_SHARE_WRITE or WinNT.FILE_SHARE_DELETE, null, WinNT.OPEN_EXISTING, WinNT.FILE_ATTRIBUTE_NORMAL, null)
        if (handle == null || handle == WinBase.INVALID_HANDLE_VALUE) return false
        try {
            // A delayed worker must never shorten the next stream's file.
            if (closed) return true
            if (!kernel.DeviceIoControl(handle, FSCTL_SET_SPARSE, null, 0, null, 0, IntByReference(), null)) return false
            return Memory(16).use { range ->
                range.setLong(0, 0)
                range.setLong(8, until)
                kernel.DeviceIoControl(handle, FSCTL_SET_ZERO_DATA, range, 16, null, 0, IntByReference(), null)
            }
        } finally { kernel.CloseHandle(handle) }
    }

    companion object {
        private const val FSCTL_SET_SPARSE = 0x900C4
        private const val FSCTL_SET_ZERO_DATA = 0x980C8
        private const val BLOCK = 65_536L
        private const val STEP = 32L * 1024 * 1024
        private const val GIB = 1024L * 1024 * 1024
        private const val CHECK_EVERY = 10_000L

        fun folder(): Path = LocalData.path("rewind")
        private fun files(folder: Path): List<Path> = try { Files.newDirectoryStream(folder, "mpv-cache-*.dat").use { it.toList() } } catch (_: IOException) { emptyList() }
        private fun room(folder: Path): Long = try { Files.getFileStore(folder).usableSpace }
            catch (_: IOException) { 0 } catch (_: SecurityException) { 0 }

        /**
         * Where the player should keep the stream, or null if there isn't enough space for it. A file left over from a
         * crash is deleted: only one ThystTV uses the folder at a time, and it plays one thing at a time.
         */
        fun prepare(keep: RewindKeep, folder: Path = folder()): Path? {
            if (!Platform.isWindows()) return null
            for (old in files(folder)) try { Files.delete(old) } catch (_: IOException) {}
            if (keep == RewindKeep.Memory) return null
            return try {
                Files.createDirectories(folder)
                // About 3 GB an hour in the best quality.
                folder.takeIf { room(it) > (3 * keep.millis / 3_600_000.0 + 3) * GIB }
            } catch (_: IOException) { null }
        }

        /** How much is in the player's file, from its `demuxer-cache-state`. */
        fun written(state: String?): Long = state?.let { size.find(it)?.groupValues?.get(1)?.toLongOrNull() } ?: 0
        private val size = Regex("\"file-cache-bytes\":(\\d+)")
    }
}
