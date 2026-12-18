package thysttv

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** Small files in the app's own data folder. A damaged or oversized one counts as missing. */
internal object LocalData {
    fun path(name: String): Path {
        val local = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }
        val dir = if (local != null) Path.of(local, "ThystTV-Preview") else Path.of(System.getProperty("user.home"), ".thysttv-preview")
        return dir.resolve(name)
    }

    fun read(file: Path, limit: Int): ByteArray? = try {
        if (!Files.isRegularFile(file)) null
        else Files.newInputStream(file).use { it.readNBytes(limit + 1) }.takeIf { it.size <= limit }
    } catch (_: IOException) { null } catch (_: SecurityException) { null }

    fun json(file: Path, limit: Int, format: String): JsonObject? = try {
        read(file, limit)?.let { Json.parseToJsonElement(it.toString(Charsets.UTF_8)) as? JsonObject }
            ?.takeIf { it["format"].toString() == "\"$format\"" }
    } catch (_: IllegalArgumentException) { null }

    /** Replaces the file in one step, so a crash leaves the old or the new version, never half of one. */
    fun write(file: Path, bytes: ByteArray): Boolean = try {
        val parent = Files.createDirectories(file.toAbsolutePath().parent)
        val temp = Files.createTempFile(parent, ".${file.fileName}-", ".tmp")
        try {
            Files.write(temp, bytes)
            try { Files.move(temp, file, ATOMIC_MOVE, REPLACE_EXISTING) }
            catch (_: AtomicMoveNotSupportedException) { Files.move(temp, file, REPLACE_EXISTING) }
        } finally { Files.deleteIfExists(temp) }
        true
    } catch (_: IOException) { false } catch (_: SecurityException) { false }
}
