package thysttv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlin.math.roundToInt

enum class ChatMode { Clear, Shade, Solid, Off }
enum class ChatFontSize(val spSize: Int) { Compact(12), Normal(14), Large(17) }

data class DesktopSettings(
    val volume: Int = 100,
    val lastNonZeroVolume: Int = 100,
    val chatMode: ChatMode = ChatMode.Shade,
    val chatFontSize: ChatFontSize = ChatFontSize.Normal,
    val timestamps: Boolean = false,
    val spoilerShield: Boolean = false,
    /** Preferred Twitch quality, such as "720p60". Blank means the best available. */
    val quality: String = "",
    val animatedEmotes: Boolean = true,
    val emoteServices: Set<EmoteService> = EmoteService.entries.toSet(),
    /** Show what 7TV users wear: name colors, a badge and their own emotes. Asks 7TV about the people in chat. */
    val sevenTvStyles: Boolean = true,
    val recentMessages: Boolean = true,
    /** Keep what moderators take away, crossed out, and say who was timed out or banned. */
    val removedMessages: Boolean = false,
    /** Make quiet sounds louder and loud ones quieter. */
    val evenSound: Boolean = false,
    /** Show captions when a stream or video has any. */
    val captions: Boolean = false,
    val voteCards: Boolean = true,
    /** Move to the raided channel together with the other viewers. */
    val followRaids: Boolean = true,
    /** Notify when a followed channel goes live, while the app is open. */
    val liveNotices: Boolean = false,
    val theme: ThemeChoice = ThemeChoice.Dark,
    /** Ask GitHub once a week whether there is a new version. */
    val updateCheck: Boolean = false,
    /** Where videos are saved. Blank means the ThystTV folder next to the user's other videos. */
    val downloadFolder: String = "",
) {
    val muted: Boolean get() = volume <= 0

    fun normalized(): DesktopSettings {
        val level = volume.coerceIn(0, 100)
        return copy(
            volume = level,
            lastNonZeroVolume = if (level > 0) level else lastNonZeroVolume.coerceIn(1, 100),
            downloadFolder = downloadFolder.takeIf { it.length <= 400 && it.none(Char::isISOControl) }.orEmpty(),
            quality = quality.takeIf { it.matches(Regex("[0-9]{3,4}p[0-9]{0,3}")) }.orEmpty(),
        )
    }

    /** Keep integer percentages throughout; in particular 29% must survive a mute cycle. */
    fun withVolume(value: Int): DesktopSettings {
        val level = value.coerceIn(0, 100)
        val restore = if (level > 0) level else normalized().lastNonZeroVolume
        return copy(volume = level, lastNonZeroVolume = restore)
    }

    fun toggleMute(): DesktopSettings = withVolume(if (muted) normalized().lastNonZeroVolume else 0)
}

/** A small, separate file. Only known scalar preferences ever get written. */
class DesktopSettingsStore(private val path: Path = defaultPath()) {
    fun load(): DesktopSettings {
        val defaults = DesktopSettings()
        return try {
            if (!Files.isRegularFile(path)) return defaults
            val bytes = Files.newInputStream(path).use { it.readNBytes(MAX_BYTES + 1) }
            if (bytes.size > MAX_BYTES) return defaults
            val lines = bytes.toString(Charsets.UTF_8).lines()
            if (lines.firstOrNull() != HEADER) return defaults
            val fields = lines.drop(1).filter { '=' in it }.associate {
                it.substringBefore('=') to it.substringAfter('=')
            }
            DesktopSettings(
                volume = fields["volume"]?.toIntOrNull() ?: defaults.volume,
                lastNonZeroVolume = fields["lastNonZeroVolume"]?.toIntOrNull() ?: defaults.lastNonZeroVolume,
                theme = ThemeChoice.entries.find { it.name == fields["theme"] } ?: defaults.theme,
                chatMode = ChatMode.entries.find { it.name == fields["chatMode"] } ?: defaults.chatMode,
                chatFontSize = ChatFontSize.entries.find { it.name == fields["chatFontSize"] } ?: defaults.chatFontSize,
                timestamps = fields["timestamps"]?.toBooleanStrictOrNull() ?: defaults.timestamps,
                spoilerShield = fields["spoilerShield"]?.toBooleanStrictOrNull() ?: defaults.spoilerShield,
                quality = fields["quality"] ?: defaults.quality,
                animatedEmotes = fields["animatedEmotes"]?.toBooleanStrictOrNull() ?: defaults.animatedEmotes,
                emoteServices = fields["emoteServices"]?.split(',')?.let { names -> EmoteService.entries.filter { it.name in names }.toSet() }
                    // Earlier versions had one switch for all of them.
                    ?: if (fields["thirdPartyEmotes"] == "false") emptySet() else defaults.emoteServices,
                sevenTvStyles = fields["sevenTvStyles"]?.toBooleanStrictOrNull() ?: defaults.sevenTvStyles,
                recentMessages = fields["recentMessages"]?.toBooleanStrictOrNull() ?: defaults.recentMessages,
                removedMessages = fields["removedMessages"]?.toBooleanStrictOrNull() ?: defaults.removedMessages,
                evenSound = fields["evenSound"]?.toBooleanStrictOrNull() ?: defaults.evenSound,
                captions = fields["captions"]?.toBooleanStrictOrNull() ?: defaults.captions,
                voteCards = fields["voteCards"]?.toBooleanStrictOrNull() ?: defaults.voteCards,
                followRaids = fields["followRaids"]?.toBooleanStrictOrNull() ?: defaults.followRaids,
                liveNotices = fields["liveNotices"]?.toBooleanStrictOrNull() ?: defaults.liveNotices,
                updateCheck = fields["updateCheck"]?.toBooleanStrictOrNull() ?: defaults.updateCheck,
                downloadFolder = fields["downloadFolder"] ?: defaults.downloadFolder,
            ).normalized()
        } catch (_: IOException) {
            defaults
        } catch (_: SecurityException) {
            defaults
        }
    }

    @Synchronized
    fun save(settings: DesktopSettings): Boolean {
        val prefs = settings.normalized()
        val snapshot = listOf(
            HEADER,
            "volume=" + prefs.volume,
            "lastNonZeroVolume=" + prefs.lastNonZeroVolume,
            "theme=" + prefs.theme.name,
            "chatMode=" + prefs.chatMode.name,
            "chatFontSize=" + prefs.chatFontSize.name,
            "timestamps=" + prefs.timestamps,
            "spoilerShield=" + prefs.spoilerShield,
            "quality=" + prefs.quality,
            "animatedEmotes=" + prefs.animatedEmotes,
            "emoteServices=" + prefs.emoteServices.joinToString(",") { it.name },
            "sevenTvStyles=" + prefs.sevenTvStyles,
            "recentMessages=" + prefs.recentMessages,
            "removedMessages=" + prefs.removedMessages,
            "evenSound=" + prefs.evenSound,
            "captions=" + prefs.captions,
            "voteCards=" + prefs.voteCards,
            "followRaids=" + prefs.followRaids,
            "liveNotices=" + prefs.liveNotices,
            "updateCheck=" + prefs.updateCheck,
            "downloadFolder=" + prefs.downloadFolder,
        ).joinToString("\n")
        return try {
            val parent = path.toAbsolutePath().parent ?: return false
            Files.createDirectories(parent)
            val temp = Files.createTempFile(parent, ".settings-", ".tmp")
            try {
                Files.writeString(temp, snapshot)
                try {
                    Files.move(temp, path, ATOMIC_MOVE, REPLACE_EXISTING)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(temp, path, REPLACE_EXISTING)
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
        const val HEADER = "thysttv-desktop-settings/1"
        const val MAX_BYTES = 4096

        fun defaultPath(): Path {
            val local = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }
            val dir = if (local != null) Path.of(local, "ThystTV-Preview")
                else Path.of(System.getProperty("user.home"), ".thysttv-preview")
            return dir.resolve("settings-v1.txt")
        }
    }
}

@Composable
fun DesktopSettingsDialog(
    settings: DesktopSettings,
    onChange: (DesktopSettings) -> Unit,
    onDismiss: () -> Unit,
    /** The parts that act right away instead of on Save. */
    more: @Composable ColumnScope.() -> Unit = {},
) {
    var draft by remember(settings) { mutableStateOf(settings.normalized()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = "Settings") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(text = "Stream volume  " + draft.volume + "%", modifier = Modifier.weight(1f))
                    TextButton(onClick = { draft = draft.toggleMute() }) {
                        Text(text = if (draft.muted) "Restore " + draft.lastNonZeroVolume + "%" else "Mute")
                    }
                }
                Slider(
                    value = draft.volume.toFloat(),
                    onValueChange = { draft = draft.withVolume(it.roundToInt()) },
                    valueRange = 0f..100f,
                    steps = 99,
                    modifier = Modifier.semantics {
                        contentDescription = "Stream volume"
                        stateDescription = if (draft.muted) "Muted" else draft.volume.toString() + "%"
                    },
                )
                SettingSwitch("Even sound: quiet parts louder, loud parts quieter", draft.evenSound) { draft = draft.copy(evenSound = it) }
                SettingSwitch("Captions, when a stream or video has them", draft.captions) { draft = draft.copy(captions = it) }
                Text(text = "Theme")
                SettingChoices(ThemeChoice.entries, draft.theme) { draft = draft.copy(theme = it) }
                SettingSwitch("Notify when followed channels go live", draft.liveNotices) { draft = draft.copy(liveNotices = it) }
                Text(text = "Floating chat")
                SettingChoices(ChatMode.entries, draft.chatMode) { draft = draft.copy(chatMode = it) }
                Text(text = "Chat text size", fontSize = draft.chatFontSize.spSize.sp)
                SettingChoices(ChatFontSize.entries, draft.chatFontSize) { draft = draft.copy(chatFontSize = it) }
                SettingSwitch("Chat timestamps", draft.timestamps) { draft = draft.copy(timestamps = it) }
                SettingSwitch("Animated emotes", draft.animatedEmotes) { draft = draft.copy(animatedEmotes = it) }
                for (service in EmoteService.entries) SettingSwitch("${service.label} emotes", service in draft.emoteServices) { on ->
                    draft = draft.copy(emoteServices = if (on) draft.emoteServices + service else draft.emoteServices - service)
                }
                SettingSwitch("7TV name colors, badges and personal emotes", draft.sevenTvStyles) { draft = draft.copy(sevenTvStyles = it) }
                SettingSwitch("Show messages from before you joined", draft.recentMessages) { draft = draft.copy(recentMessages = it) }
                SettingSwitch("Show what moderators remove, crossed out", draft.removedMessages) { draft = draft.copy(removedMessages = it) }
                SettingSwitch("Show polls and predictions", draft.voteCards) { draft = draft.copy(voteCards = it) }
                SettingSwitch("Follow raids to the next channel", draft.followRaids) { draft = draft.copy(followRaids = it) }
                SettingSwitch("Hide spoilers everywhere", draft.spoilerShield) { draft = draft.copy(spoilerShield = it) }
                SettingSwitch("Look for a new version every week", draft.updateCheck) { draft = draft.copy(updateCheck = it) }
                more()
            }
        },
        confirmButton = {
            Button(onClick = { onChange(draft.normalized()); onDismiss() }) { Text(text = "Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(text = "Cancel") } },
    )
}

@Composable
private fun <T : Enum<T>> SettingChoices(values: List<T>, selected: T, pick: (T) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(modifier = Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        values.forEach { value ->
            val active = selected == value
            Box(
                modifier = Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                    .background(if (active) colors.primary else colors.surfaceVariant)
                    .selectable(selected = active, role = Role.RadioButton, onClick = { pick(value) })
                    .heightIn(min = 40.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(text = value.name, fontSize = 13.sp, color = if (active) colors.onPrimary else colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun SettingSwitch(label: String, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().toggleable(value = enabled, role = Role.Switch, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = label, modifier = Modifier.weight(1f))
        Switch(checked = enabled, onCheckedChange = null)
    }
}
