package thysttv

import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.Collections

data class DemoItem(
    val id: String,
    val title: String,
    val channel: String,
    val description: String,
    val isVod: Boolean,
    val durationMillis: Long,
    val playlistName: String,
)

/** Only packaged media. Neither the catalogue nor the user's history is fetched from Twitch. */
object DemoLibrary {
    val live = DemoItem(
        "live-demo", "Signal check", "ThystTV Studio",
        "A live-style loop for testing playback and chat at 60 fps.",
        false, 18_000L, "demo.m3u8",
    )
    val vod = DemoItem(
        "vod-demo", "Replay lab", "ThystTV Studio",
        "Seek, change speed or pick up where you left off in this local replay.",
        true, 30_000L, "vod.m3u8",
    )
    val items: List<DemoItem> = Collections.unmodifiableList(listOf(live, vod))
    internal val ids = items.map { it.id }.toSet()
}

/** One checkpoint because the preview includes exactly one seekable video. */
class DemoLibraryState(bookmarks: Set<String> = emptySet(), resumeMillis: Long = 0L) {
    val bookmarks: Set<String> = Collections.unmodifiableSet(bookmarks.intersect(DemoLibrary.ids))
    val resumeMillis: Long = resumeMillis.takeIf {
        it >= 1_000L && it < DemoLibrary.vod.durationMillis - 2_000L
    } ?: 0L

    fun isBookmarked(item: DemoItem): Boolean = item.id in bookmarks

    fun toggleBookmark(item: DemoItem): DemoLibraryState {
        if (item.id !in DemoLibrary.ids) return this
        val updated = if (isBookmarked(item)) bookmarks - item.id else bookmarks + item.id
        return DemoLibraryState(updated, resumeMillis)
    }

    fun resumeFor(item: DemoItem): Long = if (item.id == DemoLibrary.vod.id) resumeMillis else 0L

    fun withProgress(item: DemoItem, positionMillis: Long): DemoLibraryState {
        // Negative positions may be reported while a player is opening or being torn down.
        if (item.id != DemoLibrary.vod.id || positionMillis < 0L) return this
        return DemoLibraryState(bookmarks, positionMillis)
    }

    override fun equals(other: Any?): Boolean =
        other is DemoLibraryState && other.bookmarks == bookmarks && other.resumeMillis == resumeMillis

    override fun hashCode(): Int = 31 * bookmarks.hashCode() + resumeMillis.hashCode()
}

/** Preview-only local storage; no credentials, media URLs or real account data. */
class DemoLibraryStore(private val file: Path = defaultPath()) {
    fun load(): DemoLibraryState {
        val empty = DemoLibraryState()
        return try {
            if (!Files.isRegularFile(file)) return empty
            val bytes = Files.newInputStream(file).use { it.readNBytes(4097) }
            if (bytes.size > 4096) return empty
            val lines = bytes.toString(Charsets.UTF_8).lines()
            if (lines.size != 3 || lines[0] != HEADER) return empty
            val resume = lines[1].toLongOrNull() ?: return empty
            val bookmarks = lines[2].split(',').toSet()
            DemoLibraryState(bookmarks, resume)
        } catch (_: IOException) {
            empty
        } catch (_: SecurityException) {
            empty
        }
    }

    // Only the latest snapshot should be passed by the UI. Do not write on every frame.
    @Synchronized
    fun save(state: DemoLibraryState): Boolean {
        return try {
            val parent = file.toAbsolutePath().parent ?: return false
            Files.createDirectories(parent)
            val temp = Files.createTempFile(parent, ".library-", ".tmp")
            try {
                Files.writeString(temp, "$HEADER\n${state.resumeMillis}\n${state.bookmarks.sorted().joinToString(",")}")
                try {
                    Files.move(temp, file, ATOMIC_MOVE, REPLACE_EXISTING)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(temp, file, REPLACE_EXISTING)
                }
                true
            } finally {
                Files.deleteIfExists(temp)
            }
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private companion object {
        const val HEADER = "thysttv-desktop-preview/1"

        fun defaultPath(): Path {
            val local = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }
            val dir = if (local != null) Path.of(local, "ThystTV-Preview")
                else Path.of(System.getProperty("user.home"), ".thysttv-preview")
            return dir.resolve("library-v1.txt")
        }
    }
}
