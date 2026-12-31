package thysttv

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.time.Instant
import java.time.LocalDate
import kotlin.io.path.deleteIfExists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/**
 * Settings, follows, saved items, history, resume points and stats in one file. The Twitch sign-in is never part of it,
 * and neither are the downloads and the shared folder, because those belong to this PC.
 *
 * The app keeps all of this in memory while it runs, so a backup is only put back during the next start.
 */
internal class Backup(private val folder: Path = LocalData.path("settings-v1.txt").parent) {
    private val waiting = folder.resolve("restore-v1.json")
    private val restoring = folder.resolve("restoring-v1.json")
    private val layouts = folder.resolve("chat-layouts")

    /** What was there before the last restore. */
    val previous: Path = folder.resolve("before-restore.json")
    /** A retry preserves the rollback copy from the original attempt. */
    val interrupted: Boolean get() = !Files.notExists(restoring, NOFOLLOW_LINKS)

    fun save(target: Path): Boolean = try {
        collect()?.let { LocalData.write(target, it) } ?: false
    } catch (_: IOException) { false } catch (_: SecurityException) { false }

    /** Returns false if the file isn't a ThystTV backup. Otherwise the next start restores it. */
    fun restoreLater(source: Path): Boolean {
        val bytes = LocalData.read(source, MAX_BYTES) ?: return false
        return parse(bytes) != null && LocalData.write(waiting, bytes)
    }

    /** Puts a waiting backup back. Call this before anything is loaded. Null when there was none, false when it didn’t work. */
    fun finishRestore(): Boolean? {
        try {
            // A new choice supersedes an interrupted restore, even if its marker is unreadable.
            // Keep the original rollback copy instead of backing up the half-restored profile.
            val queued = !Files.notExists(waiting, NOFOLLOW_LINKS)
            val first = !interrupted
            if (first && !queued) return null
            val files = LocalData.read(if (queued) waiting else restoring, MAX_BYTES)?.let(::parse) ?: return false
            if (first) {
                // A fresh install has nothing to roll back. Otherwise verify the copy before replacing anything.
                collect()?.let { snapshot ->
                    if (!LocalData.write(previous, snapshot) || !snapshot.contentEquals(LocalData.read(previous, MAX_BYTES))) return false
                }
            }
            // After this one step, a crash can only resume the selected backup.
            if (queued) Files.move(waiting, restoring, ATOMIC_MOVE, REPLACE_EXISTING)
            for (name in NAMES) if (name !in files) folder.resolve(name).deleteIfExists()
            for (file in savedLayouts()) if ("$LAYOUTS${file.name}" !in files) file.deleteIfExists()
            for ((name, text) in files) if (!LocalData.write(folder.resolve(name), text.toByteArray())) return false
            restoring.deleteIfExists()
            return true
        } catch (_: IOException) {
            return false
        } catch (_: SecurityException) {
            return false
        }
    }

    private fun savedLayouts(): List<Path> =
        if (Files.notExists(layouts, NOFOLLOW_LINKS)) emptyList()
        else layouts.listDirectoryEntries("channel-*.txt").filter { LAYOUT.matches("$LAYOUTS${it.name}") }.sorted()

    /** Null only for an empty profile. A file we can't read must never look like one that can be deleted. */
    private fun collect(): ByteArray? {
        val saved = savedLayouts()
        if (saved.size > MAX_LAYOUTS) throw IOException("Too many chat layouts")
        val files = NAMES.map { it to folder.resolve(it) }.filterNot { Files.notExists(it.second, NOFOLLOW_LINKS) } +
            saved.map { "$LAYOUTS${it.name}" to it }
        if (files.isEmpty()) return null
        val snapshot = buildJsonObject {
            put("format", FORMAT)
            put("version", AppVersion.current)
            put("created", Instant.now().toString())
            put("files", buildJsonObject {
                for ((name, file) in files) {
                    val bytes = LocalData.readOrFail(file, MAX_FILE) ?: throw IOException("Cannot back up $name")
                    put(name, bytes.decodeToString(throwOnInvalidSequence = true))
                }
            })
        }.toString().toByteArray()
        if (snapshot.size > MAX_BYTES || parse(snapshot)?.size != files.size) throw IOException("Incomplete backup")
        return snapshot
    }

    private fun parse(bytes: ByteArray): Map<String, String>? {
        val root = try { Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)) as? JsonObject }
            catch (_: IllegalArgumentException) { null } catch (_: IOException) { null }
        if ((root?.get("format") as? JsonPrimitive)?.contentOrNull != FORMAT) return null
        val files = root["files"] as? JsonObject ?: return null
        // Anything else in there is ignored, so a file can never be written outside the data folder.
        val known = files.filterKeys { it in NAMES || LAYOUT.matches(it) }
        if (known.isEmpty() || known.keys.count { it.startsWith(LAYOUTS) } > MAX_LAYOUTS) return null
        return known.mapValues { (_, value) ->
            if (value !is JsonPrimitive || !value.isString || value.content.toByteArray().size > MAX_FILE) return null
            value.content
        }
    }

    companion object {
        private const val FORMAT = "thysttv-desktop-backup/1"
        private const val LAYOUTS = "chat-layouts/"
        private const val MAX_FILE = 16 shl 20
        private const val MAX_BYTES = 64 shl 20
        private const val MAX_LAYOUTS = 5_000
        private val LAYOUT = Regex("chat-layouts/channel-[A-Za-z0-9_-]{1,160}\\.txt")
        val NAMES = listOf("settings-v1.txt", "library-v1.txt", "spoiler-rules-v1.json", "twitch-shelf-v1.json", "twitch-links-v1.txt",
            "twitch-vod-resume-v1.txt", "local-resume-v1.txt", "twitch-watch-v1.json", "watch-stats-v1.txt",
            "recent-emotes-v1.json", "chat-rules-v1.json", MultiGroupStore.FILE_NAME)
    }
}

internal suspend fun chooseBackupTarget(): Path? =
    FileWindows.save(tr("Save a backup"), "ThystTV backup ${LocalDate.now()}.json", "ThystTV backup", "json")

internal suspend fun chooseBackup(): Path? = FileWindows.open(tr("Restore a backup"), "ThystTV backup", "json")

@Composable
internal fun BackupSection(result: String?, onSave: () -> Unit, onRestore: () -> Unit) {
    SettingLine()
    SettingRow(tr("Backup"), tr("Settings, follows on this device, saved items, history, rules and stats. Not your Twitch sign-in or downloads.")) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TButton(tr("Save…"), compact = true, description = tr("Save a backup"), onClick = onSave)
            TButton(tr("Restore…"), compact = true, description = tr("Restore a backup"), onClick = onRestore)
        }
    }
    result?.let { Text(it, Modifier.padding(bottom = 12.dp), color = LocalLook.current.good, style = ThystType.bodySmall) }
}

internal fun restoreNotice(interrupted: Boolean) = if (interrupted)
    tr("Your Twitch sign-in and downloads stay as they are. Retrying leaves before-restore.json unchanged. To keep recent changes, cancel and save a separate backup first.")
else
    tr("Your Twitch sign-in and downloads stay as they are. A copy of the current data is kept as before-restore.json in the app’s data folder.")

@Composable
internal fun RestoreDialog(canRestart: Boolean, interrupted: Boolean, onRestart: () -> Unit, onDismiss: () -> Unit) = AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(tr("Replace what’s saved on this PC?")) },
    text = {
        Text((if (canRestart) tr("ThystTV restarts and takes over the settings, follows, saved items, history and stats from the backup.")
            else tr("ThystTV closes and takes over the settings, follows, saved items, history and stats from the backup.")) + " " +
            restoreNotice(interrupted))
    },
    confirmButton = { Button(onRestart) { Text(if (canRestart) tr("Restore and restart") else tr("Restore and close")) } },
    dismissButton = { TextButton(onDismiss) { Text(tr("Cancel")) } },
)
