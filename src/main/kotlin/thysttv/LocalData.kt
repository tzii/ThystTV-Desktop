package thysttv

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import javax.swing.JOptionPane
import javax.swing.UIManager
import kotlin.system.exitProcess

/**
 * Two copies of the app would overwrite each other's saved files, so only one can use the data folder at a time.
 * Returns null while another copy does. Windows releases the lock when a copy ends, however it ends.
 */
internal fun claimDataFolder(file: Path = LocalData.path("app.lock"), waitMillis: Long = 3_000): AutoCloseable? {
    val channel = try {
        Files.createDirectories(file.toAbsolutePath().parent)
        FileChannel.open(file, CREATE, WRITE)
    } catch (_: IOException) { return AutoCloseable {} } // Nothing can be saved there anyway.
    val until = System.nanoTime() + waitMillis * 1_000_000
    while (true) {
        val lock = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null } catch (_: IOException) { return channel }
        if (lock != null) return channel
        // A copy that was just closed may still be saving.
        if (System.nanoTime() >= until) { channel.close(); return null }
        Thread.sleep(100)
    }
}

internal fun sayAlreadyOpen() {
    say(tr("ThystTV is already open."))
    exitProcess(0)
}

/** For when ThystTV's own window isn't there. */
internal fun say(text: String) {
    runCatching { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()) }
    val message = JOptionPane(text, JOptionPane.INFORMATION_MESSAGE).createDialog("ThystTV Desktop")
    // It has no taskbar button, so it must not open behind another window.
    message.isAlwaysOnTop = true
    message.isVisible = true
}

/** Small files in the app's own data folder. A damaged or oversized one counts as missing. */
internal object LocalData {
    fun path(name: String): Path {
        val local = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }
        val dir = if (local != null) Path.of(local, "ThystTV-Preview") else Path.of(System.getProperty("user.home"), ".thysttv-preview")
        return dir.resolve(name)
    }

    fun read(file: Path, limit: Int): ByteArray? = try { readOrFail(file, limit) } catch (_: IOException) { null } catch (_: SecurityException) { null }

    /** Null when it is missing or too large. Fails when it is there but can't be read now, which doesn't mean that it is damaged. */
    fun readOrFail(file: Path, limit: Int): ByteArray? =
        if (!Files.isRegularFile(file)) null
        else patiently { Files.newInputStream(file).use { it.readNBytes(limit + 1) } }.takeIf { it.size <= limit }

    /** Virus scanners and the search index of Windows hold a file for a moment, often one that was just written. */
    private fun <T> patiently(work: () -> T): T {
        repeat(10) {
            try { return work() } catch (e: AtomicMoveNotSupportedException) { throw e } catch (e: NoSuchFileException) { throw e } catch (_: IOException) { Thread.sleep(50) }
        }
        return work()
    }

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
            try { patiently { Files.move(temp, file, ATOMIC_MOVE, REPLACE_EXISTING) } }
            catch (_: AtomicMoveNotSupportedException) { patiently { Files.move(temp, file, REPLACE_EXISTING) } }
        } finally { Files.deleteIfExists(temp) }
        true
    } catch (_: IOException) { false } catch (_: SecurityException) { false }
}
