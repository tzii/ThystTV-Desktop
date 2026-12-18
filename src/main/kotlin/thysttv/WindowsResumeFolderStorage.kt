package thysttv

import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** The folder must already exist and be explicitly selected; never set up a sync service. */
internal class WindowsResumeFolderStorage(private val root: Path) : ResumeFolderStorage {
    private data class Directory(val exists: Boolean, val path: Path)

    private fun target(parts: List<String>, create: Boolean): Directory? {
        if (!TwitchResumeFolderJournal.isScopePath(parts)) return null
        var here = root
        if (!Files.isDirectory(here, NOFOLLOW_LINKS)) return null
        for (part in parts) {
            here = here.resolve(part)
            if (Files.notExists(here, NOFOLLOW_LINKS)) {
                if (!create) return Directory(false, here)
                try { Files.createDirectory(here) } catch (_: java.nio.file.FileAlreadyExistsException) { }
            }
            // Never descend into a special entry or an indirection outside the selected folder.
            if (!Files.isDirectory(here, NOFOLLOW_LINKS)) return null
        }
        return Directory(true, here)
    }

    override fun read(path: List<String>): List<ResumeFolderStorage.Blob>? {
        return try {
            val found = target(path, create = false) ?: return null
            if (!found.exists) return emptyList()
            val out = mutableListOf<ResumeFolderStorage.Blob>()
            Files.newDirectoryStream(found.path).use { entries ->
                var inspected = 0
                for (file in entries) {
                    if (++inspected > TwitchResumeFolderJournal.MAX_CONTAINER_CHILDREN) return null
                    val name = file.fileName.toString()
                    if (!TwitchResumeFolderJournal.isRecordName(name)) continue
                    if (out.size >= TwitchResumeFolderJournal.MAX_RECORDS) return null
                    val text = if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) ""
                    else {
                        // A read error isn't a torn record: a temporarily unreadable slot may
                        // be the high-water mark, so do not treat it as available to overwrite.
                        val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use {
                            it.readNBytes(TwitchResumeFolderJournal.MAX_RECORD_BYTES + 1)
                        }
                        if (bytes.size <= TwitchResumeFolderJournal.MAX_RECORD_BYTES) bytes.toString(Charsets.UTF_8) else ""
                    }
                    out += ResumeFolderStorage.Blob(name, text)
                }
            }
            out
        } catch (_: IOException) { null } catch (_: SecurityException) { null }
    }

    override fun write(path: List<String>, blob: ResumeFolderStorage.Blob): Boolean {
        if (!TwitchResumeFolderJournal.isRecordName(blob.name) ||
            blob.text.toByteArray(Charsets.UTF_8).size > TwitchResumeFolderJournal.MAX_RECORD_BYTES) return false
        return try {
            val directory = target(path, create = true)?.path ?: return false
            val file = directory.resolve(blob.name)
            if (Files.exists(file, NOFOLLOW_LINKS) && !Files.isRegularFile(file, NOFOLLOW_LINKS)) return false
            val temp = Files.createTempFile(directory, ".resume-slot-", ".tmp")
            try {
                Files.writeString(temp, blob.text)
                try { Files.move(temp, file, ATOMIC_MOVE, REPLACE_EXISTING) }
                catch (_: AtomicMoveNotSupportedException) { Files.move(temp, file, REPLACE_EXISTING) }
                true
            } finally { Files.deleteIfExists(temp) }
        } catch (_: IOException) { false } catch (_: SecurityException) { false }
    }
}
