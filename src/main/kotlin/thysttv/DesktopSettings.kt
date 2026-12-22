package thysttv

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
    /** Preferred Twitch quality, such as "720p60". Blank adapts to the connection, and "best" is always the best one. */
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
            quality = quality.takeIf { it == BEST_QUALITY || it.matches(Regex("[0-9]{3,4}p[0-9]{0,3}")) }.orEmpty(),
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

/** Full-page categorized desktop Settings screen rendered directly inside the Amethyst Stage shell. */
@Composable
internal fun DesktopSettingsView(
    settings: DesktopSettings,
    onChange: (DesktopSettings) -> Unit,
    onClose: (() -> Unit)? = null,
    ads: (@Composable ColumnScope.() -> Unit)? = null,
    more: @Composable ColumnScope.() -> Unit = {},
) {
    val look = LocalLook.current
    var draft by remember(settings) { mutableStateOf(settings.normalized()) }
    val dirty = draft != settings.normalized()

    BoxWithConstraints(Modifier.fillMaxSize().pageGlow()) {
        val wide = maxWidth >= 820.dp
        val gutter = if (maxWidth < 640.dp) 14.dp else 28.dp
        Column(Modifier.fillMaxSize()) {
            // Crisp 48dp top header bar aligned pixel-for-pixel with the sidebar and browse header
            Row(
                Modifier.fillMaxWidth().height(48.dp).padding(horizontal = gutter),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("Settings", Modifier.weight(1f), color = look.text, style = ThystType.heading)
                if (dirty) {
                    TButton("Discard", ButtonVariant.Ghost, compact = true) { draft = settings.normalized() }
                    TButton(
                        label = "Save changes",
                        variant = ButtonVariant.Primary,
                        icon = TIcon.Check,
                        compact = true,
                    ) { onChange(draft.normalized()) }
                } else {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(horizontal = 6.dp),
                    ) {
                        TIconGlyph(TIcon.Check, look.good, size = 14.dp)
                        Text("All changes saved", color = look.quiet, style = ThystType.caption)
                    }
                }
                onClose?.let {
                    TButton("Done", ButtonVariant.Secondary, compact = true, onClick = {
                        if (dirty) onChange(draft.normalized())
                        it()
                    })
                }
            }

            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = gutter, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                if (wide) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            PlaybackSettingsCard(draft) { draft = it }
                            AdsCard(ads)
                            SpoilerShieldSettingsCard(draft) { draft = it }
                            AppearanceSettingsCard(draft) { draft = it }
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            ChatSettingsCard(draft) { draft = it }
                            EmotesSettingsCard(draft) { draft = it }
                            SystemSettingsCard(draft, more) { draft = it }
                        }
                    }
                } else {
                    PlaybackSettingsCard(draft) { draft = it }
                    AdsCard(ads)
                    SpoilerShieldSettingsCard(draft) { draft = it }
                    AppearanceSettingsCard(draft) { draft = it }
                    ChatSettingsCard(draft) { draft = it }
                    EmotesSettingsCard(draft) { draft = it }
                    SystemSettingsCard(draft, more) { draft = it }
                }
            }
        }
    }
}

@Composable
private fun AdsCard(content: (@Composable ColumnScope.() -> Unit)?) {
    if (content != null) TSectionCard(title = "Ad blocking", subtitle = "Applies at once", content = content)
}

/** Every quality Twitch commonly offers. A stream without the chosen one plays the next lower. */
private val QualityChoices = listOf(AUTO_QUALITY to "Auto", BEST_QUALITY to "Best available", "1080p60" to "1080p60", "720p60" to "720p60",
    "480p" to "480p", "360p" to "360p", "160p" to "160p")

@Composable
private fun QualitySetting(quality: String, change: (String) -> Unit) {
    val look = LocalLook.current
    var choosing by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("Video quality", color = look.text, style = ThystType.body)
            Text(if (quality == AUTO_QUALITY) "As good as your connection can keep up with" else "The same for every stream and video", color = look.quiet, style = ThystType.caption)
        }
        Box {
            val label = QualityChoices.firstOrNull { it.first == quality }?.second ?: quality
            TButton(label, ButtonVariant.Secondary, trailingIcon = TIcon.ChevronDown, compact = true, description = "Video quality, $label") { choosing = true }
            DropdownMenu(choosing, { choosing = false }) {
                for ((value, name) in QualityChoices) DropdownMenuItem({ Text(name) }, { choosing = false; change(value) })
            }
        }
    }
}

@Composable
private fun PlaybackSettingsCard(draft: DesktopSettings, update: (DesktopSettings) -> Unit) {
    val look = LocalLook.current
    TSectionCard(title = "Playback & Audio", subtitle = "Stream volume, sound leveling, and captions") {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Stream volume", color = look.text, style = ThystType.label, modifier = Modifier.weight(1f))
            Text(if (draft.muted) "Muted" else "${draft.volume}%", color = look.accent, style = ThystType.tabular)
            TButton(
                label = if (draft.muted) "Restore ${draft.lastNonZeroVolume}%" else "Mute",
                variant = ButtonVariant.Subtle,
                icon = if (draft.muted) TIcon.VolumeMute else TIcon.VolumeHigh,
                compact = true,
            ) { update(draft.toggleMute()) }
        }
        TSlider(
            value = draft.volume.toFloat(),
            valueRange = 0f..100f,
            onValueChange = { update(draft.withVolume(it.roundToInt())) },
            modifier = Modifier.fillMaxWidth().semantics {
                contentDescription = "Stream volume"
                stateDescription = if (draft.muted) "Muted" else "${draft.volume}%"
            },
        )
        HorizontalDivider(color = look.line)
        QualitySetting(draft.quality) { update(draft.copy(quality = it)) }
        SettingSwitch("Even sound", draft.evenSound, "Make quiet dialogue louder and sudden peaks quieter") {
            update(draft.copy(evenSound = it))
        }
        SettingSwitch("Captions", draft.captions, "Show closed captions automatically when available") {
            update(draft.copy(captions = it))
        }
        SettingSwitch("Follow raids automatically", draft.followRaids, "Move to the raided channel when watching live") {
            update(draft.copy(followRaids = it))
        }
    }
}

@Composable
private fun AppearanceSettingsCard(draft: DesktopSettings, update: (DesktopSettings) -> Unit) {
    val look = LocalLook.current
    TSectionCard(title = "Appearance & Alerts", subtitle = "Theme palette and desktop notifications") {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Theme", color = look.text, style = ThystType.label)
            TSegmentedControl(
                options = ThemeChoice.entries,
                selected = draft.theme,
                label = { it.name },
                fillWidth = true,
                onSelect = { update(draft.copy(theme = it)) },
            )
        }
        HorizontalDivider(color = look.line)
        SettingSwitch("Live channel notifications", draft.liveNotices, "Send a Windows notification when a followed channel goes live") {
            update(draft.copy(liveNotices = it))
        }
    }
}

@Composable
private fun ChatSettingsCard(draft: DesktopSettings, update: (DesktopSettings) -> Unit) {
    val look = LocalLook.current
    TSectionCard(title = "Chat Experience", subtitle = "Overlay style, readability, and moderation display") {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Floating chat backdrop", color = look.text, style = ThystType.label)
            TSegmentedControl(
                options = ChatMode.entries,
                selected = draft.chatMode,
                label = { it.name },
                fillWidth = true,
                onSelect = { update(draft.copy(chatMode = it)) },
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Chat text size", color = look.text, style = ThystType.label, modifier = Modifier.weight(1f))
                Text("${draft.chatFontSize.spSize} pt", color = look.quiet, style = ThystType.tabular)
            }
            TSegmentedControl(
                options = ChatFontSize.entries,
                selected = draft.chatFontSize,
                label = { it.name },
                fillWidth = true,
                onSelect = { update(draft.copy(chatFontSize = it)) },
            )
        }
        HorizontalDivider(color = look.line)
        SettingSwitch("Chat timestamps", draft.timestamps, "Show message times next to usernames") {
            update(draft.copy(timestamps = it))
        }
        SettingSwitch("Load recent messages", draft.recentMessages, "Show messages sent just before you joined") {
            update(draft.copy(recentMessages = it))
        }
        SettingSwitch("Show removed messages", draft.removedMessages, "Keep moderator-deleted lines visible with strikethrough") {
            update(draft.copy(removedMessages = it))
        }
        SettingSwitch("Show polls and predictions", draft.voteCards, "Display active channel vote cards above chat") {
            update(draft.copy(voteCards = it))
        }
    }
}

/** The chat settings that are worth changing while watching. They act at once. */
@Composable
internal fun ChatAppearance(settings: DesktopSettings, change: (DesktopSettings) -> Unit) {
    val look = LocalLook.current
    Text("Background", color = look.quiet, style = ThystType.label)
    TSegmentedControl(ChatMode.entries - ChatMode.Off, settings.chatMode, { it.name }, compact = true, fillWidth = true) { change(settings.copy(chatMode = it)) }
    Text("Text size", color = look.quiet, style = ThystType.label)
    TSegmentedControl(ChatFontSize.entries, settings.chatFontSize, { it.name }, compact = true, fillWidth = true) { change(settings.copy(chatFontSize = it)) }
    SettingSwitch("Timestamps", settings.timestamps) { change(settings.copy(timestamps = it)) }
    SettingSwitch("Animated emotes", settings.animatedEmotes) { change(settings.copy(animatedEmotes = it)) }
    SettingSwitch("Removed messages", settings.removedMessages) { change(settings.copy(removedMessages = it)) }
    SettingSwitch("Polls and predictions", settings.voteCards) { change(settings.copy(voteCards = it)) }
}

@Composable
private fun EmotesSettingsCard(draft: DesktopSettings, update: (DesktopSettings) -> Unit) {
    val look = LocalLook.current
    TSectionCard(title = "Emotes & Cosmetics", subtitle = "Third-party emote providers and 7TV name styles") {
        SettingSwitch("Animated emotes", draft.animatedEmotes, "Play animated GIF and WebP emotes in chat") {
            update(draft.copy(animatedEmotes = it))
        }
        HorizontalDivider(color = look.line)
        for (service in EmoteService.entries) {
            SettingSwitch("${service.label} emotes", service in draft.emoteServices) { on ->
                update(draft.copy(emoteServices = if (on) draft.emoteServices + service else draft.emoteServices - service))
            }
        }
        SettingSwitch("7TV paints, badges & personal emotes", draft.sevenTvStyles, "Displays custom 7TV user cosmetics") {
            update(draft.copy(sevenTvStyles = it))
        }
    }
}

@Composable
private fun SpoilerShieldSettingsCard(draft: DesktopSettings, update: (DesktopSettings) -> Unit) {
    TSectionCard(title = "Spoiler Shield", subtitle = "Hide match results and broadcast details across the app") {
        SettingSwitch("Hide spoilers everywhere", draft.spoilerShield, "Masks stream titles, thumbnails, and durations") {
            update(draft.copy(spoilerShield = it))
        }
    }
}

@Composable
private fun SystemSettingsCard(
    draft: DesktopSettings,
    more: @Composable ColumnScope.() -> Unit,
    update: (DesktopSettings) -> Unit,
) {
    TSectionCard(title = "Updates & Data", subtitle = "Version checks, backups, and connection settings") {
        SettingSwitch("Weekly update checks", draft.updateCheck, "Check GitHub releases once a week for new versions") {
            update(draft.copy(updateCheck = it))
        }
        more()
    }
}

@Composable
fun DesktopSettingsDialog(
    settings: DesktopSettings,
    onChange: (DesktopSettings) -> Unit,
    onDismiss: () -> Unit,
    ads: (@Composable ColumnScope.() -> Unit)? = null,
    /** The parts that act right away instead of on Save. */
    more: @Composable ColumnScope.() -> Unit = {},
) {
    var draft by remember(settings) { mutableStateOf(settings.normalized()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = "Settings", style = ThystType.heading) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                PlaybackSettingsCard(draft) { draft = it }
                AdsCard(ads)
                SpoilerShieldSettingsCard(draft) { draft = it }
                AppearanceSettingsCard(draft) { draft = it }
                ChatSettingsCard(draft) { draft = it }
                EmotesSettingsCard(draft) { draft = it }
                SystemSettingsCard(draft, more) { draft = it }
            }
        },
        confirmButton = {
            Button(onClick = { onChange(draft.normalized()); onDismiss() }) { Text(text = "Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(text = "Cancel") } },
    )
}

@Composable
internal fun SettingSwitch(label: String, enabled: Boolean, change: (Boolean) -> Unit) =
    SettingSwitch(label, enabled, detail = null, change = change)

@Composable
internal fun SettingSwitch(label: String, enabled: Boolean, detail: String?, change: (Boolean) -> Unit) {
    val look = LocalLook.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(ThystShape.sm)
            .toggleable(value = enabled, role = Role.Switch, onValueChange = change)
            .padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text = label, color = look.text, style = ThystType.body)
            detail?.let { Text(text = it, color = look.quiet, style = ThystType.caption) }
        }
        TSwitch(checked = enabled)
    }
}
