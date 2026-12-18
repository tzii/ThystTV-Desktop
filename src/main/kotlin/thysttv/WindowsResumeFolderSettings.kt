package thysttv

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import javax.swing.JFileChooser

internal class WindowsResumeFolderSettings(private val file: Path = defaultPath()) {
    private data class Fields(val device: String, val owner: String, val root: Path?)
    internal data class Use(val root: Path, val journal: TwitchResumeFolderJournal)

    @Synchronized fun selected(userId: String): Path? =
        read()?.takeIf { it.owner == TwitchResumeFolderJournal.ownerKey(userId) }?.root

    /** This checks the selected local directory, but never provisions, enumerates or signs in to a sync service. */
    @Synchronized fun select(userId: String, root: Path?): Boolean {
        val owner = TwitchResumeFolderJournal.ownerKey(userId) ?: return false
        return try {
            val current = read()
            if (root == null && current?.owner != owner) return true
            val path = root?.toAbsolutePath()?.normalize()
            if (path != null && (path.toUri().rawAuthority != null || !Files.isDirectory(path, NOFOLLOW_LINKS) ||
                    !Files.isReadable(path) || !Files.isWritable(path))) return false
            val device = current?.device ?: TwitchResumeFolderJournal.newDeviceId()
            val parent = Files.createDirectories(file.toAbsolutePath().parent)
            val temp = Files.createTempFile(parent, ".resume-folder-", ".tmp")
            try {
                Files.writeString(temp, "$device\n$owner\n" + path?.toUri()?.toASCIIString().orEmpty())
                try { Files.move(temp, file, ATOMIC_MOVE, REPLACE_EXISTING) }
                catch (_: AtomicMoveNotSupportedException) { Files.move(temp, file, REPLACE_EXISTING) }
                true
            } finally { Files.deleteIfExists(temp) }
        } catch (_: IOException) { false } catch (_: SecurityException) { false }
    }

    @Synchronized fun useFor(userId: String): Use? =
        read()?.takeIf { it.owner == TwitchResumeFolderJournal.ownerKey(userId) }?.let { fields ->
            fields.root?.let { Use(it, TwitchResumeFolderJournal(WindowsResumeFolderStorage(it), fields.device)) }
        }

    private fun read(): Fields? = try {
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) null else {
            val text = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(8193) }
            val lines = text.toString(Charsets.UTF_8).split('\n')
            if (text.size > 8192 || lines.size != 3 || !TwitchResumeFolderJournal.isDeviceId(lines[0]) ||
                !TwitchResumeFolderJournal.isOwnerKey(lines[1])) null
            else if (lines[2].isBlank()) Fields(lines[0], lines[1], null)
            else URI.create(lines[2]).takeIf { it.scheme == "file" && it.rawAuthority == null }
                ?.let { Fields(lines[0], lines[1], Path.of(it)) }
        }
    } catch (_: IOException) { null } catch (_: IllegalArgumentException) { null } catch (_: SecurityException) { null }

    private companion object {
        private fun defaultPath(): Path {
            val local = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }
            val dir = if (local != null) Path.of(local, "ThystTV-Preview")
                else Path.of(System.getProperty("user.home"), ".thysttv-preview")
            return dir.resolve("resume-folder-v1.txt")
        }
    }
}

@Composable
internal fun WindowsResumeFolderDialog(settings: WindowsResumeFolderSettings, userId: String, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var selected by remember { mutableStateOf<Path?>(null) }
    var busy by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf(false) }
    LaunchedEffect(settings, userId) {
        selected = withContext(Dispatchers.IO) { settings.selected(userId) }
        busy = false
    }
    fun setFolder(pick: Boolean) {
        if (busy) return
        scope.launch {
            busy = true
            error = false
            try {
                val path = if (pick) {
                    val chooser = JFileChooser(selected?.toFile() ?: java.io.File(System.getProperty("user.home"))).apply {
                        fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
                        isMultiSelectionEnabled = false
                        dialogTitle = "Choose a locally synced resume folder"
                    }
                    if (chooser.showOpenDialog(null) != JFileChooser.APPROVE_OPTION) return@launch
                    chooser.selectedFile?.toPath() ?: return@launch
                } else null
                val saved = withContext(Dispatchers.IO) { settings.select(userId, path) }
                if (saved) selected = path else error = true
            } catch (_: java.awt.HeadlessException) { error = true }
            finally { busy = false }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Shared VoD progress") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Choose a locally mirrored folder for this Twitch account. ThystTV checks it when you open a VoD and saves progress as you watch. No credentials or raw account IDs are copied.")
                Text(if (selected == null) "Off" else "Folder: ${selected?.fileName ?: "selected folder"}")
                if (error) Text("Couldn’t open this folder. Choose a readable, writable local folder.")
                if (selected != null) TextButton(onClick = { setFolder(false) }, enabled = !busy) { Text("Turn off on this device") }
            }
        },
        confirmButton = { Button(onClick = { setFolder(true) }, enabled = !busy) { Text("Choose folder") } },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("Close") } },
    )
}
