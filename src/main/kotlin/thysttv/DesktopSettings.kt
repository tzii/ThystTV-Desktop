package thysttv

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.nio.file.Path
import kotlin.math.roundToInt

enum class ChatMode { Clear, Shade, Solid, Off;

    val shown get() = when (this) { Clear -> tr("Clear|see-through"); Shade -> tr("Shade"); Solid -> tr("Solid"); Off -> tr("Off") }
}
enum class ChatFontSize(val spSize: Int) { Compact(12), Normal(14), Large(17);

    val shown get() = when (this) { Compact -> tr("Compact"); Normal -> tr("Normal"); Large -> tr("Large") }
}
enum class EmoteSize(val scale: Float) { Small(.8f), Normal(1f), Large(1.45f);

    val shown get() = when (this) { Small -> tr("Small"); Normal -> tr("Normal"); Large -> tr("Large") }
}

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
    /** Say in the chat who subscribed, gave a sub or came with a raid. */
    val subNotices: Boolean = true,
    /** The field to write in, under the chat of a signed-in viewer. */
    val chatInput: Boolean = true,
    /** Move to the raided channel together with the other viewers. */
    val followRaids: Boolean = true,
    /** Notify when a followed channel goes live, while the app is open. */
    val liveNotices: Boolean = false,
    /** Of those, only the favorites. */
    val favoriteNotices: Boolean = false,
    /** Closing the window leaves the app next to the clock. */
    val keepRunning: Boolean = false,
    val theme: ThemeChoice = ThemeChoice.Dark,
    val language: AppLanguage = AppLanguage.System,
    /** Ask GitHub once a week whether there is a new version. */
    val updateCheck: Boolean = false,
    /** Where videos are saved. Blank means the ThystTV folder next to the user's other videos. */
    val downloadFolder: String = "",
    val pictureFit: PictureFit = PictureFit.Fit,
    /** How dark the shade behind a chat over the video is, in percent. */
    val chatShade: Int = 72,
    val chatBold: Boolean = false,
    /** Shade every other message of a chat that isn't over the video. */
    val chatRows: Boolean = false,
    /** Messages over the video go after ten seconds. */
    val chatFades: Boolean = false,
    /** How many seconds a live chat is held back. */
    val chatDelay: Int = 0,
    val emoteSize: EmoteSize = EmoteSize.Normal,
    /** How much of a live stream is kept for rewinding. More than a few minutes goes to the disk. */
    val rewindKeep: RewindKeep = RewindKeep.Memory,
    /** Whether the mini player has the chat under its picture. It is switched there. */
    val miniChat: Boolean = false,
    /** Whether the mini player stays above other windows. It is switched there. */
    val miniOnTop: Boolean = true,
    /** How several streams share the window, and how many lines each of them may have at most (0 for as many as it needs). */
    val multiLook: MultiLook = MultiLook.Grid,
    val multiMost: Int = 0,
    val keys: ShortcutKeys = ShortcutKeys(),
) {
    val muted: Boolean get() = volume <= 0

    fun normalized(): DesktopSettings {
        val level = volume.coerceIn(0, 100)
        return copy(
            volume = level,
            lastNonZeroVolume = if (level > 0) level else lastNonZeroVolume.coerceIn(1, 100),
            chatShade = chatShade.coerceIn(10, 95),
            chatDelay = chatDelay.coerceIn(0, MAX_CHAT_DELAY),
            multiMost = multiMost.takeIf { it in MultiLimits } ?: 0,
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

internal const val MAX_CHAT_DELAY = 30

/** A small, separate file. Only known scalar preferences ever get written. */
class DesktopSettingsStore(private val path: Path = defaultPath()) {
    fun load(): DesktopSettings {
        val defaults = DesktopSettings()
        val bytes = LocalData.read(path, MAX_BYTES) ?: return defaults
        val lines = bytes.toString(Charsets.UTF_8).lines()
        if (lines.firstOrNull() != HEADER) return defaults
        val fields = lines.drop(1).filter { '=' in it }.associate {
            it.substringBefore('=') to it.substringAfter('=')
        }
        return DesktopSettings(
            volume = fields["volume"]?.toIntOrNull() ?: defaults.volume,
            lastNonZeroVolume = fields["lastNonZeroVolume"]?.toIntOrNull() ?: defaults.lastNonZeroVolume,
            theme = ThemeChoice.entries.find { it.name == fields["theme"] } ?: defaults.theme,
            language = AppLanguage.entries.find { it.name == fields["language"] } ?: defaults.language,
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
            subNotices = fields["subNotices"]?.toBooleanStrictOrNull() ?: defaults.subNotices,
            chatInput = fields["chatInput"]?.toBooleanStrictOrNull() ?: defaults.chatInput,
            followRaids = fields["followRaids"]?.toBooleanStrictOrNull() ?: defaults.followRaids,
            liveNotices = fields["liveNotices"]?.toBooleanStrictOrNull() ?: defaults.liveNotices,
            favoriteNotices = fields["favoriteNotices"]?.toBooleanStrictOrNull() ?: defaults.favoriteNotices,
            keepRunning = fields["keepRunning"]?.toBooleanStrictOrNull() ?: defaults.keepRunning,
            updateCheck = fields["updateCheck"]?.toBooleanStrictOrNull() ?: defaults.updateCheck,
            downloadFolder = fields["downloadFolder"] ?: defaults.downloadFolder,
            pictureFit = PictureFit.entries.find { it.name == fields["pictureFit"] } ?: defaults.pictureFit,
            chatShade = fields["chatShade"]?.toIntOrNull() ?: defaults.chatShade,
            chatBold = fields["chatBold"]?.toBooleanStrictOrNull() ?: defaults.chatBold,
            chatRows = fields["chatRows"]?.toBooleanStrictOrNull() ?: defaults.chatRows,
            chatFades = fields["chatFades"]?.toBooleanStrictOrNull() ?: defaults.chatFades,
            chatDelay = fields["chatDelay"]?.toIntOrNull() ?: defaults.chatDelay,
            emoteSize = EmoteSize.entries.find { it.name == fields["emoteSize"] } ?: defaults.emoteSize,
            rewindKeep = RewindKeep.entries.find { it.name == fields["rewindKeep"] } ?: defaults.rewindKeep,
            miniChat = fields["miniChat"]?.toBooleanStrictOrNull() ?: defaults.miniChat,
            miniOnTop = fields["miniOnTop"]?.toBooleanStrictOrNull() ?: defaults.miniOnTop,
            multiLook = MultiLook.entries.find { it.name == fields["multiLook"] } ?: defaults.multiLook,
            multiMost = fields["multiMost"]?.toIntOrNull() ?: defaults.multiMost,
            keys = ShortcutKeys.read(fields["keys"]),
        ).normalized()
    }

    @Synchronized
    fun save(settings: DesktopSettings): Boolean {
        val prefs = settings.normalized()
        val snapshot = listOf(
            HEADER,
            "volume=" + prefs.volume,
            "lastNonZeroVolume=" + prefs.lastNonZeroVolume,
            "theme=" + prefs.theme.name,
            "language=" + prefs.language.name,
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
            "subNotices=" + prefs.subNotices,
            "chatInput=" + prefs.chatInput,
            "followRaids=" + prefs.followRaids,
            "liveNotices=" + prefs.liveNotices,
            "favoriteNotices=" + prefs.favoriteNotices,
            "keepRunning=" + prefs.keepRunning,
            "updateCheck=" + prefs.updateCheck,
            "downloadFolder=" + prefs.downloadFolder,
            "pictureFit=" + prefs.pictureFit.name,
            "chatShade=" + prefs.chatShade,
            "chatBold=" + prefs.chatBold,
            "chatRows=" + prefs.chatRows,
            "chatFades=" + prefs.chatFades,
            "chatDelay=" + prefs.chatDelay,
            "emoteSize=" + prefs.emoteSize.name,
            "rewindKeep=" + prefs.rewindKeep.name,
            "miniChat=" + prefs.miniChat,
            "miniOnTop=" + prefs.miniOnTop,
            "multiLook=" + prefs.multiLook.name,
            "multiMost=" + prefs.multiMost,
            "keys=" + prefs.keys.text(),
        ).joinToString("\n")
        return LocalData.write(path, snapshot.toByteArray())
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

/** The groups in Settings, in the order they are shown. */
internal enum class SettingsGroup(private val text: String) {
    General(word("General")), Playback(word("Playback")), Keys(word("Keys")), Ads(word("Ad blocking")), Chat(word("Chat")), Emotes(word("Emotes")), Data(word("Updates and backup"));

    val label get() = tr(text)
}

/** Settings as a page. Everything acts at once, so there is nothing to save. */
@Composable
internal fun DesktopSettingsView(
    settings: DesktopSettings,
    onChange: (DesktopSettings) -> Unit,
    first: SettingsGroup = SettingsGroup.General,
    ads: (@Composable ColumnScope.() -> Unit)? = null,
    more: @Composable ColumnScope.() -> Unit = {},
) {
    val look = LocalLook.current
    val groups = SettingsGroup.entries.filter { it != SettingsGroup.Ads || ads != null }
    var chosen by rememberSaveable { mutableStateOf(first) }
    var query by remember { mutableStateOf("") }
    val search = remember(query.trim()) { if (query.isBlank()) null else SettingSearch(query) }

    BoxWithConstraints(Modifier.fillMaxSize().background(look.page)) {
        val wide = maxWidth >= 700.dp
        val gutter = if (maxWidth < 640.dp) 14.dp else 24.dp
        Column(Modifier.fillMaxSize()) {
            PageHeader(tr("Settings"), gutter) { TwitchInput(query, tr("Find a setting"), Modifier.width(if (wide) 260.dp else 180.dp).height(32.dp), { query = it.take(60) }) {} }
            if (search != null) CompositionLocalProvider(LocalSettingSearch provides search) {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = if (wide) gutter + 222.dp else gutter, end = gutter, top = 8.dp, bottom = 32.dp)) {
                    Column(Modifier.widthIn(max = 620.dp).fillMaxWidth()) {
                        for (group in groups) CompositionLocalProvider(LocalSettingGroup provides group.label) { SettingsRows(group, settings, onChange, ads, more) }
                        if (search.shown == 0) Text(tr("No setting is called that."), color = look.quiet, style = ThystType.body)
                    }
                }
            } else if (wide) Row(Modifier.fillMaxSize()) {
                Column(
                    Modifier.width(196.dp).fillMaxHeight().verticalScroll(rememberScrollState()).padding(start = gutter - 10.dp, top = 8.dp, bottom = 16.dp).selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) { groups.forEach { group -> GroupTab(group.label, group == chosen) { chosen = group } } }
                key(chosen) {
                    Column(
                        Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(start = 36.dp, end = 32.dp, top = 8.dp, bottom = 32.dp),
                    ) {
                        Column(Modifier.widthIn(max = 620.dp).fillMaxWidth()) {
                            Text(chosen.label, Modifier.padding(top = 4.dp, bottom = 10.dp).semantics { heading() }, color = look.text, style = ThystType.display)
                            SettingsRows(chosen, settings, onChange, ads, more)
                        }
                    }
                }
            } else Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = gutter).padding(bottom = 24.dp),
            ) { AllSettings(groups, settings, onChange, ads, more) }
        }
    }
}

/** One group after the other, where there is no room to choose between them. */
@Composable
private fun ColumnScope.AllSettings(
    groups: List<SettingsGroup>, settings: DesktopSettings, onChange: (DesktopSettings) -> Unit,
    ads: (@Composable ColumnScope.() -> Unit)?, more: @Composable ColumnScope.() -> Unit,
) = groups.forEachIndexed { index, group ->
    Text(
        group.label, Modifier.padding(top = if (index == 0) 4.dp else 28.dp, bottom = 4.dp).semantics { heading() },
        color = LocalLook.current.text, style = ThystType.heading,
    )
    SettingsRows(group, settings, onChange, ads, more)
}

@Composable
private fun GroupTab(label: String, selected: Boolean, onClick: () -> Unit) {
    val look = LocalLook.current
    val source = remember { MutableInteractionSource() }
    val hover by source.collectIsHoveredAsState()
    val focus by source.collectIsFocusedAsState()
    Box(
        Modifier.fillMaxWidth().height(34.dp).clip(ThystShape.sm)
            .background(if (selected) look.control else if (hover) look.control.copy(alpha = .5f) else Color.Transparent)
            .then(if (focus) Modifier.border(1.5.dp, look.accent, ThystShape.sm) else Modifier)
            .pointerHoverIcon(PointerIcon.Hand)
            .selectable(selected, source, null, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(label, color = if (selected || hover) look.text else look.quiet, style = ThystType.body.copy(fontWeight = FontWeight.Medium), maxLines = 1)
    }
}

@Composable
private fun WindowsStartSetting() {
    val start = remember { WindowsStart() }
    if (!start.possible) return
    var on by remember { mutableStateOf(start.on) }
    SettingSwitch(tr("Start with Windows"), on, tr("Next to the clock, without a window")) { start.set(it); on = start.on }
}

/** Every quality Twitch commonly offers. A stream without the chosen one plays the next lower. */
private val QualityChoices = listOf(AUTO_QUALITY to word("Auto"), BEST_QUALITY to word("Best available"), "1080p60" to "1080p60", "720p60" to "720p60",
    "480p" to "480p", "360p" to "360p", "160p" to "160p")

@Composable
private fun ColumnScope.SettingsRows(
    group: SettingsGroup, settings: DesktopSettings, change: (DesktopSettings) -> Unit,
    ads: (@Composable ColumnScope.() -> Unit)?, more: @Composable ColumnScope.() -> Unit,
) {
    when (group) {
        SettingsGroup.General -> {
            FoundSetting(tr("Theme"), tr("light dark black system colors")) {
                Text(tr("Theme"), Modifier.padding(top = 10.dp, bottom = 10.dp), color = LocalLook.current.text, style = ThystType.body)
                ThemePicker(settings.theme) { change(settings.copy(theme = it)) }
                Spacer(Modifier.height(14.dp))
            }
            LanguageSetting(settings.language) { change(settings.copy(language = it)) }
            SettingLine()
            SettingSwitch(tr("Hide spoilers"), settings.spoilerShield, tr("Covers titles, previews and lengths everywhere"), inlineDetail = false) { change(settings.copy(spoilerShield = it)) }
            SettingSwitch(tr("Tell me when a channel goes live"), settings.liveNotices, tr("A Windows notification for channels you follow, while ThystTV is open. Single channels can be left out in their menu")) { change(settings.copy(liveNotices = it)) }
            if (settings.liveNotices) {
                SettingSwitch(tr("Only for favorites"), settings.favoriteNotices, tr("The star on a channel makes it a favorite. Without any, you aren’t told about anyone")) { change(settings.copy(favoriteNotices = it)) }
            }
            if (java.awt.SystemTray.isSupported()) {
                SettingLine()
                SettingSwitch(tr("Keep running when I close the window"), settings.keepRunning, tr("ThystTV stays next to the clock, so notices and recordings go on")) { change(settings.copy(keepRunning = it)) }
                WindowsStartSetting()
            }
        }
        SettingsGroup.Playback -> {
            VolumeSetting(settings, change)
            QualitySetting(settings.quality) { change(settings.copy(quality = it)) }
            SettingRow(tr("Picture"), tr("Fill cuts off the edges, and Stretch changes the shape"), inlineDetail = false) {
                TSegmentedControl(PictureFit.entries, settings.pictureFit, { it.shown }, compact = true) { change(settings.copy(pictureFit = it)) }
            }
            RewindSetting(settings.rewindKeep) { change(settings.copy(rewindKeep = it)) }
            SettingLine()
            SettingSwitch(tr("Even sound"), settings.evenSound, tr("Quiet voices get louder and sudden noise quieter"), inlineDetail = false) { change(settings.copy(evenSound = it)) }
            SettingSwitch(tr("Captions"), settings.captions, tr("When a stream or video has them"), inlineDetail = false) { change(settings.copy(captions = it)) }
            SettingSwitch(tr("Follow raids"), settings.followRaids, tr("Moves on with everyone when a stream ends in a raid"), inlineDetail = false) { change(settings.copy(followRaids = it)) }
        }
        SettingsGroup.Keys -> ShortcutSettings(settings.keys) { change(settings.copy(keys = it)) }
        SettingsGroup.Ads -> ads?.invoke(this)
        SettingsGroup.Chat -> {
            SettingRow(tr("Chat over the video"), tr("How much of the picture shows behind it"), inlineDetail = false) {
                TSegmentedControl(ChatMode.entries, settings.chatMode, { it.shown }, compact = true) { change(settings.copy(chatMode = it)) }
            }
            if (settings.chatMode == ChatMode.Shade) {
                SettingRow(tr("Shade behind the chat")) { ShadeSlider(settings, 170.dp, change) }
            }
            SettingSwitch(tr("Fade messages"), settings.chatFades, tr("Over the video, they go after 10 seconds and come back with the controls"), inlineDetail = false) { change(settings.copy(chatFades = it)) }
            SettingRow(tr("Live chat delay"), tr("Holds messages back, yours too, for a stream that is behind")) { DelaySlider(settings, 170.dp, change) }
            SettingLine()
            SettingRow(tr("Text size")) {
                TSegmentedControl(ChatFontSize.entries, settings.chatFontSize, { it.shown }, compact = true) { change(settings.copy(chatFontSize = it)) }
            }
            SettingSwitch(tr("Bold text"), settings.chatBold) { change(settings.copy(chatBold = it)) }
            SettingSwitch(tr("Shade every other message"), settings.chatRows, tr("Beside the video, not over it"), inlineDetail = false) { change(settings.copy(chatRows = it)) }
            SettingSwitch(tr("Message box"), settings.chatInput, tr("Where you write once you’re signed in. When it’s off, Reply and Mention still open it")) { change(settings.copy(chatInput = it)) }
            SettingSwitch(tr("Timestamps"), settings.timestamps) { change(settings.copy(timestamps = it)) }
            SettingLine()
            SettingSwitch(tr("Earlier messages"), settings.recentMessages, tr("Fills the chat with what was written just before you joined"), inlineDetail = false) { change(settings.copy(recentMessages = it)) }
            SettingSwitch(tr("Removed messages"), settings.removedMessages, tr("Keeps what moderators take away, crossed out"), inlineDetail = false) { change(settings.copy(removedMessages = it)) }
            SettingSwitch(tr("Subs and raids"), settings.subNotices, tr("Says who subscribed, gave a sub or came with a raid"), inlineDetail = false) { change(settings.copy(subNotices = it)) }
            SettingSwitch(tr("Polls and predictions"), settings.voteCards) { change(settings.copy(voteCards = it)) }
            SettingLine()
            ChatRulesSetting()
        }
        SettingsGroup.Emotes -> {
            SettingRow(tr("Emote size")) {
                TSegmentedControl(EmoteSize.entries, settings.emoteSize, { it.shown }, compact = true) { change(settings.copy(emoteSize = it)) }
            }
            SettingSwitch(tr("Animated emotes"), settings.animatedEmotes) { change(settings.copy(animatedEmotes = it)) }
            SettingLine()
            for (service in EmoteService.entries) {
                SettingSwitch(tr("{0} emotes", service.label), service in settings.emoteServices) { on ->
                    change(settings.copy(emoteServices = if (on) settings.emoteServices + service else settings.emoteServices - service))
                }
            }
            SettingSwitch(tr("7TV name colors and badges"), settings.sevenTvStyles, tr("Also the emotes people brought along themselves"), inlineDetail = false) { change(settings.copy(sevenTvStyles = it)) }
        }
        SettingsGroup.Data -> {
            SettingSwitch(tr("Look for updates every week"), settings.updateCheck, tr("Asks GitHub whether there is a new version"), inlineDetail = false) { change(settings.copy(updateCheck = it)) }
            more()
        }
    }
}

@Composable
private fun VolumeSetting(settings: DesktopSettings, change: (DesktopSettings) -> Unit) {
    val look = LocalLook.current
    // Saved once the slider is let go, not at every step on the way.
    var pending by remember { mutableStateOf<Int?>(null) }
    val level = pending ?: settings.volume
    val said = if (level <= 0) tr("Muted") else "$level%"
    SettingRow(tr("Volume")) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(said, color = look.quiet, style = ThystType.tabular)
            TSlider(
                value = level.toFloat(),
                valueRange = 0f..100f,
                onValueChange = { pending = it.roundToInt() },
                onValueChangeFinished = { pending?.let { change(settings.withVolume(it)) }; pending = null },
                modifier = Modifier.width(170.dp).semantics {
                    contentDescription = tr("Volume")
                    stateDescription = said
                },
            )
            TIconButton(if (settings.muted) TIcon.VolumeMute else TIcon.VolumeHigh, if (settings.muted) tr("Unmute") else tr("Mute"), size = 30.dp, iconSize = 16.dp) { change(settings.toggleMute()) }
        }
    }
}

/** Shows its effect while it is moved. */
@Composable
private fun ShadeSlider(settings: DesktopSettings, width: androidx.compose.ui.unit.Dp?, change: (DesktopSettings) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val said = "${settings.chatShade}%"
        TSlider(
            settings.chatShade.toFloat(), { change(settings.copy(chatShade = it.roundToInt())) }, (width?.let { Modifier.width(it) } ?: Modifier.weight(1f)).semantics {
                contentDescription = tr("Shade behind the chat")
                stateDescription = said
            }, valueRange = 10f..95f,
        )
        Text(said, color = LocalLook.current.quiet, style = ThystType.tabular)
    }
}

@Composable
private fun DelaySlider(settings: DesktopSettings, width: androidx.compose.ui.unit.Dp?, change: (DesktopSettings) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val said = if (settings.chatDelay == 0) tr("Off") else tr("{0} s", settings.chatDelay)
        TSlider(
            settings.chatDelay.toFloat(), { change(settings.copy(chatDelay = it.roundToInt())) }, (width?.let { Modifier.width(it) } ?: Modifier.weight(1f)).semantics {
                contentDescription = tr("Live chat delay")
                stateDescription = said
            }, valueRange = 0f..MAX_CHAT_DELAY.toFloat(),
        )
        Text(said, color = LocalLook.current.quiet, style = ThystType.tabular)
    }
}

@Composable
private fun QualitySetting(quality: String, change: (String) -> Unit) {
    var choosing by remember { mutableStateOf(false) }
    SettingRow(tr("Video quality"), if (quality == AUTO_QUALITY) tr("As good as your connection can keep up with") else tr("The same for every stream and video"), inlineDetail = false) {
        Box {
            val label = tr(QualityChoices.firstOrNull { it.first == quality }?.second ?: quality)
            TButton(label, ButtonVariant.Secondary, trailingIcon = TIcon.ChevronDown, compact = true, description = tr("Video quality, {0}", label)) { choosing = true }
            DropdownMenu(choosing, { choosing = false }) {
                for ((value, name) in QualityChoices) DropdownMenuItem({ Text(tr(name)) }, { choosing = false; change(value) })
            }
        }
    }
}

/** Each language under its own name, so that everyone finds theirs. The English word is there for the search. */
@Composable
private fun LanguageSetting(language: AppLanguage, change: (AppLanguage) -> Unit) {
    var choosing by remember { mutableStateOf(false) }
    val same = tr("Same as Windows")
    FoundSetting(tr("Language"), "language") {
        SettingRow(tr("Language")) {
            Box {
                val label = language.label.ifEmpty { same }
                TButton(label, ButtonVariant.Secondary, trailingIcon = TIcon.ChevronDown, compact = true, description = tr("Language") + ", " + label) { choosing = true }
                DropdownMenu(choosing, { choosing = false }) {
                    for (option in AppLanguage.entries) DropdownMenuItem({ Text(option.label.ifEmpty { same }) }, { choosing = false; change(option) })
                }
            }
        }
    }
}

@Composable
private fun RewindSetting(keep: RewindKeep, change: (RewindKeep) -> Unit) {
    var choosing by remember { mutableStateOf(false) }
    SettingRow(tr("Rewind live streams"), tr("Up to 3 GB an hour on the disk while you watch, from the next stream on. A few minutes fit in memory")) {
        Box {
            TButton(keep.label, ButtonVariant.Secondary, trailingIcon = TIcon.ChevronDown, compact = true, description = tr("Rewind live streams, {0}", keep.label)) { choosing = true }
            DropdownMenu(choosing, { choosing = false }) {
                for (option in RewindKeep.entries) DropdownMenuItem({ Text(option.label) }, { choosing = false; change(option) })
            }
        }
    }
}

/** The themes as small windows in their own colors. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ThemePicker(chosen: ThemeChoice, choose: (ThemeChoice) -> Unit) {
    val look = LocalLook.current
    FlowRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        for (theme in listOf(ThemeChoice.System, ThemeChoice.Light, ThemeChoice.Dark, ThemeChoice.Black)) {
            val selected = theme == chosen
            val source = remember { MutableInteractionSource() }
            val hover by source.collectIsHoveredAsState()
            val focus by source.collectIsFocusedAsState()
            Column(
                Modifier.clip(ThystShape.lg).pointerHoverIcon(PointerIcon.Hand).selectable(selected, source, null, role = Role.RadioButton) { choose(theme) },
                verticalArrangement = Arrangement.spacedBy(6.dp), horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    Modifier.size(112.dp, 72.dp).clip(ThystShape.lg)
                        .then(when {
                            selected || focus -> Modifier.border(2.dp, look.accent, ThystShape.lg)
                            hover -> Modifier.border(1.dp, look.outline, ThystShape.lg)
                            else -> Modifier
                        }),
                ) {
                    if (theme == ThemeChoice.System) Row { ThemeSketch(Look.Light, Modifier.weight(1f)); ThemeSketch(Look.Dark, Modifier.weight(1f)) }
                    else ThemeSketch(Look.of(theme, false), Modifier.fillMaxWidth())
                }
                Text(theme.shown, color = if (selected) look.text else look.quiet, style = ThystType.caption)
            }
        }
    }
}

@Composable
private fun ThemeSketch(colors: Look, modifier: Modifier) = Row(
    modifier.fillMaxHeight().background(colors.sidebar).padding(start = 5.dp, top = 6.dp, end = 4.dp, bottom = 4.dp), Arrangement.spacedBy(5.dp),
) {
    Column(Modifier.width(12.dp).padding(top = 3.dp), Arrangement.spacedBy(4.dp)) {
        Box(Modifier.fillMaxWidth().height(3.dp).background(colors.accent, ThystShape.pill))
        repeat(3) { Box(Modifier.fillMaxWidth().height(3.dp).background(colors.outline.copy(alpha = .6f), ThystShape.pill)) }
    }
    Column(Modifier.weight(1f).fillMaxHeight().background(colors.page, ThystShape.xs).padding(5.dp), Arrangement.spacedBy(4.dp)) {
        Box(Modifier.fillMaxWidth().weight(1f).background(colors.control, RoundedCornerShape(3.dp)))
        Box(Modifier.fillMaxWidth(.7f).height(3.dp).background(colors.text.copy(alpha = .75f), ThystShape.pill))
    }
}

/** The chat settings that are worth changing while watching. They act at once. */
@Composable
internal fun ChatAppearance(
    settings: DesktopSettings, canWrite: Boolean,
    /** The one that shows now. It differs from the saved one where the chat starts hidden. */
    background: ChatMode, onBackground: (ChatMode) -> Unit, change: (DesktopSettings) -> Unit,
) {
    val look = LocalLook.current
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(tr("Background over the video"), color = look.quiet, style = ThystType.caption)
        TSegmentedControl(ChatMode.entries - ChatMode.Off, background, { it.shown }, compact = true, fillWidth = true, onSelect = onBackground)
        if (background == ChatMode.Shade) ShadeSlider(settings, null, change)
    }
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(tr("Live chat delay"), color = look.quiet, style = ThystType.caption)
        DelaySlider(settings, null, change)
    }
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(tr("Text size"), color = look.quiet, style = ThystType.caption)
        TSegmentedControl(ChatFontSize.entries, settings.chatFontSize, { it.shown }, compact = true, fillWidth = true) { change(settings.copy(chatFontSize = it)) }
    }
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(tr("Emote size"), color = look.quiet, style = ThystType.caption)
        TSegmentedControl(EmoteSize.entries, settings.emoteSize, { it.shown }, compact = true, fillWidth = true) { change(settings.copy(emoteSize = it)) }
    }
    HorizontalDivider(color = look.line)
    Column {
        if (canWrite) SettingSwitch(tr("Message box"), settings.chatInput, null, dense = true) { change(settings.copy(chatInput = it)) }
        SettingSwitch(tr("Bold text"), settings.chatBold, null, dense = true) { change(settings.copy(chatBold = it)) }
        SettingSwitch(tr("Fade messages over the video"), settings.chatFades, null, dense = true) { change(settings.copy(chatFades = it)) }
        SettingSwitch(tr("Shade every other message"), settings.chatRows, null, dense = true) { change(settings.copy(chatRows = it)) }
        SettingSwitch(tr("Timestamps"), settings.timestamps, null, dense = true) { change(settings.copy(timestamps = it)) }
        SettingSwitch(tr("Animated emotes"), settings.animatedEmotes, null, dense = true) { change(settings.copy(animatedEmotes = it)) }
        SettingSwitch(tr("Removed messages"), settings.removedMessages, null, dense = true) { change(settings.copy(removedMessages = it)) }
        SettingSwitch(tr("Subs and raids"), settings.subNotices, null, dense = true) { change(settings.copy(subNotices = it)) }
        SettingSwitch(tr("Polls and predictions"), settings.voteCards, null, dense = true) { change(settings.copy(voteCards = it)) }
    }
}

/** The same settings over the player. */
@Composable
internal fun DesktopSettingsDialog(
    settings: DesktopSettings,
    onChange: (DesktopSettings) -> Unit,
    onDismiss: () -> Unit,
    ads: (@Composable ColumnScope.() -> Unit)? = null,
    more: @Composable ColumnScope.() -> Unit = {},
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = tr("Settings"), style = ThystType.heading) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                AllSettings(SettingsGroup.entries.filter { it != SettingsGroup.Ads || ads != null }, settings, onChange, ads, more)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(text = tr("Done")) } },
    )
}

/** What is looked for in the settings, and how many of them it found. */
@Stable
internal class SettingSearch(query: String) {
    private val words = query.trim().split(Regex("\\s+"))
    var shown by mutableIntStateOf(0)
    fun finds(vararg texts: String?) = words.all { word -> texts.any { it != null && it.contains(word, true) } }
}

internal val LocalSettingSearch = compositionLocalOf<SettingSearch?> { null }
private val LocalSettingGroup = compositionLocalOf { "" }

/** Shows a setting unless something else is looked for. One that was found also says which group it is in. */
@Composable
internal fun FoundSetting(label: String, detail: String? = null, content: @Composable () -> Unit) {
    val search = LocalSettingSearch.current ?: return content()
    val group = LocalSettingGroup.current
    if (!search.finds(label, detail, group)) return
    DisposableEffect(search) { search.shown++; onDispose { search.shown-- } }
    Column(Modifier.padding(bottom = 10.dp)) {
        Text(group, color = LocalLook.current.accent, style = ThystType.caption)
        content()
    }
}

/** Between two settings groups. */
@Composable
internal fun SettingLine() { if (LocalSettingSearch.current == null) HorizontalDivider(Modifier.padding(vertical = 8.dp), color = LocalLook.current.line) }

/** What a setting is called, and at the right what it can be. */
@Composable
internal fun SettingRow(
    label: String,
    detail: String? = null,
    modifier: Modifier = Modifier,
    dense: Boolean = false,
    inlineDetail: Boolean = true,
    control: @Composable () -> Unit,
) = FoundSetting(label, detail) {
    val look = LocalLook.current
    val showInline = inlineDetail || LocalSettingSearch.current != null
    val row: @Composable () -> Unit = {
        Row(
            modifier.fillMaxWidth().heightIn(min = if (dense) 34.dp else 44.dp).padding(vertical = if (dense) 2.dp else 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(text = label, color = look.text, style = ThystType.body)
                if (showInline) detail?.let { Text(text = it, color = look.quiet, style = ThystType.bodySmall) }
            }
            control()
        }
    }
    if (!showInline && !detail.isNullOrBlank()) THint(detail) { row() } else row()
}

@Composable
internal fun SettingSwitch(label: String, enabled: Boolean, change: (Boolean) -> Unit) =
    SettingSwitch(label, enabled, detail = null, change = change)

@Composable
internal fun SettingSwitch(label: String, enabled: Boolean, detail: String?, dense: Boolean = false, inlineDetail: Boolean = true, change: (Boolean) -> Unit) {
    val look = LocalLook.current
    val source = remember { MutableInteractionSource() }
    val focus by source.collectIsFocusedAsState()
    SettingRow(
        label, detail, dense = dense, inlineDetail = inlineDetail,
        modifier = Modifier.clip(ThystShape.sm).then(if (focus) Modifier.border(1.5.dp, look.accent, ThystShape.sm) else Modifier)
            .pointerHoverIcon(PointerIcon.Hand)
            .toggleable(value = enabled, interactionSource = source, indication = null, role = Role.Switch, onValueChange = change),
    ) { TSwitch(checked = enabled) }
}
