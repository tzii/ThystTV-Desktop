package thysttv

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin

private val Ink @Composable get() = LocalLook.current.page
private val Panel @Composable get() = LocalLook.current.card
private val Accent @Composable get() = LocalLook.current.accent
private val Muted @Composable get() = LocalLook.current.quiet
private val Paper @Composable get() = LocalLook.current.text
private enum class ChatStyle(val label: String) { Docked("Docked"), Shade("Shade"), Clear("Clear"), Solid("Solid"), Off("Off") }

/** Positions are fractions of *remaining* video space, not screen coordinates. */
data class DesktopChatLayout(val x: Float = 1f, val y: Float = .5f, val scale: Float = 1f) {
    internal fun bounded() = DesktopChatLayout(
        if (x.isFinite()) x.coerceIn(0f, 1f) else 1f,
        if (y.isFinite()) y.coerceIn(0f, 1f) else .5f,
        if (scale.isFinite()) scale.coerceIn(.70f, 1.35f) else 1f,
    )

    internal fun moved(delta: Offset, roomX: Float, roomY: Float) = copy(
        x = if (roomX > 0f) x + delta.x / roomX else x,
        y = if (roomY > 0f) y + delta.y / roomY else y,
    ).bounded()
}

private val playbackChoices = listOf("Video", "Audio only", "Chat only")
private val stampFormat = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault())

@Composable
fun SpikeUi(
    status: String,
    playing: Boolean,
    muted: Boolean,
    fullscreen: Boolean,
    onPlayPause: () -> Unit,
    onMute: () -> Unit,
    onFullscreen: () -> Unit,
    onRestart: () -> Unit,
    onBack: (() -> Unit)? = null,
    positionMillis: Long = 0,
    durationMillis: Long = 0,
    onSeek: ((Long) -> Unit)? = null,
    spoilerShield: Boolean = false,
    onToggleSpoilers: (() -> Unit)? = null,
    speed: Float = 1f,
    onSpeed: ((Float) -> Unit)? = null,
    /** What a live stream has in place of the seek bar. */
    rewind: (@Composable RowScope.() -> Unit)? = null,
    sourceLabel: String = "1080p60   HLS",
    volume: Int = 100,
    onVolume: ((Int) -> Unit)? = null,
    initialChatMode: String = "Shade",
    chatFontScale: Float = 1f,
    chatTimestamps: Boolean = false,
    playbackMode: String = "Video",
    onPlaybackMode: ((String) -> Unit)? = null,
    chatLayoutKey: String = "default",
    showSleepTimer: Boolean = false,
    sleepLabel: String? = null,
    /** In minutes; 0 turns it off. */
    onSleepTimer: ((Int) -> Unit)? = null,
    chatLayout: DesktopChatLayout? = null,
    onChatLayout: ((DesktopChatLayout) -> Unit)? = null,
    localFile: Boolean = false,
    videoAspect: Float = 16f / 9f,
    liveChatTitle: String? = null,
    onEnableLiveChat: (() -> Unit)? = null,
    onImportChat: (() -> Unit)? = null,
    onDvrRewind: (() -> Unit)? = null,
    onDvrLive: (() -> Unit)? = null,
    onRemoveImportedChat: (() -> Unit)? = null,
    liveChat: (@Composable (Modifier) -> Unit)? = null,
    sourceName: String? = null,
    extraControls: (@Composable RowScope.() -> Unit)? = null,
    mini: Boolean = false,
    onMini: (() -> Unit)? = null,
    /** Changes whenever Tab is pressed, which shows hidden controls like moving the mouse does. */
    tabs: Int = 0,
    defaultDocked: Boolean = false,
    /** Structured header metadata for cohesive channel identity in live & VOD playback. */
    channelName: String? = null,
    mediaTitle: String? = null,
    mediaMeta: String? = null,
    isLive: Boolean = false,
    /** Primary channel actions (Follow, Record/Download, Overflow) placed neatly in the player header. */
    headerActions: (@Composable RowScope.() -> Unit)? = null,
    /** Playback settings menu items (Quality, Even sound, Captions, Chapters) consolidated under the gear button. */
    settingsMenu: (@Composable ColumnScope.(dismiss: () -> Unit) -> Unit)? = null,
    /** Optional footer caption for docked chat replay (e.g., "Synced to 47:25"). */
    chatFooterText: String? = null,
    /** VOD chapters (title to start position in millis) shown as seek-bar markers and a chapter selector. */
    chapters: List<Pair<String, Long>> = emptyList(),
    onChapter: ((Long) -> Unit)? = null,
    video: @Composable (Modifier) -> Unit,
) {
    var mode by remember(chatLayoutKey, initialChatMode, defaultDocked) {
        val parsed = ChatStyle.entries.firstOrNull { it.name.equals(initialChatMode, true) }
        mutableStateOf(
            when {
                parsed == ChatStyle.Off -> ChatStyle.Off
                defaultDocked -> ChatStyle.Docked
                else -> parsed ?: ChatStyle.Shade
            },
        )
    }
    var burst by remember(chatLayoutKey) { mutableStateOf(false) }
    val placement = remember(chatLayoutKey, chatLayout) { mutableStateOf((chatLayout ?: DesktopChatLayout()).bounded()) }
    val showDemo = !localFile
    val hasChat = showDemo || liveChat != null
    val chatOnly = playbackMode == "Chat only" && hasChat
    val toggleFull by rememberUpdatedState(if (mini && onMini != null) onMini else onFullscreen)
    // Both views give the whole window to the video.
    val floating = fullscreen || mini
    val ratio = if (videoAspect.isFinite() && videoAspect in 0.1f..10f) videoAspect else 16f / 9f
    val audioOnly = playbackMode == "Audio only"
    val fontScale = if (chatFontScale.isFinite()) chatFontScale.coerceIn(.70f, 2f) else 1f
    val level = if (muted) 0 else volume.coerceIn(0, 100)
    val quiet = level == 0
    val look = LocalLook.current

    // Keep one mounted liveChat instance when moving between Docked, Floating, Video, Audio only, and Chat only.
    val latestLiveChat by rememberUpdatedState(liveChat)
    val movableLiveChat = remember {
        movableContentOf<Modifier> { mod -> latestLiveChat?.invoke(mod) }
    }

    MaterialTheme(colorScheme = look.scheme, typography = ThystType.material) {
        var moves by remember { mutableIntStateOf(0) }
        BoxWithConstraints(Modifier.fillMaxSize().background(Ink).pointerInput(floating) {
            var last = Offset.Unspecified
            if (floating) awaitPointerEventScope {
                while (true) {
                    val position = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull()?.position ?: continue
                    if (position != last) { last = position; moves++ }
                }
            }
        }) {
            val stageWidth = maxWidth
            val wide = stageWidth >= 720.dp
            val tall = maxHeight >= 560.dp
            val canDockChat = !floating && !chatOnly && hasChat && stageWidth >= 860.dp
            val dockedChatOpen = canDockChat && mode == ChatStyle.Docked
            val floatingChatOpen = hasChat && (chatOnly || (!mini && mode != ChatStyle.Off && !dockedChatOpen))

            var controlsShown by remember { mutableStateOf(true) }
            LaunchedEffect(moves, tabs, floating, playing) {
                controlsShown = true
                if (floating && playing) {
                    delay(3_000)
                    controlsShown = false
                }
            }
            val hideCursor = fullscreen && !controlsShown
            val liveStream = isLive || rewind != null

            // Clean 2-row transport bar (timeline + single transport strip — zero 3rd button wall)
            val chapterMarkers = remember(chapters, durationMillis, spoilerShield) {
                if (spoilerShield || durationMillis <= 0L) emptyList()
                else chapters.mapNotNull { (_, pos) ->
                    if (pos <= 0L || pos >= durationMillis) null
                    else (pos.toDouble() / durationMillis).toFloat().coerceIn(0f, 1f)
                }
            }
            val currentChapter = remember(chapters, positionMillis, spoilerShield) {
                if (spoilerShield || chapters.isEmpty()) null
                else chapters.lastOrNull { it.second <= positionMillis }?.first ?: chapters.first().first
            }
            val transportControls: @Composable ColumnScope.() -> Unit = {
                if (!chatOnly && (onSeek != null || rewind != null)) {
                    SeekOrRewindRow(
                        positionMillis = positionMillis,
                        durationMillis = durationMillis,
                        onSeek = onSeek,
                        spoilerShield = spoilerShield,
                        rewind = rewind,
                        chapterMarkers = chapterMarkers,
                    )
                }
                Row(
                    Modifier.fillMaxWidth().height(44.dp).padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (fullscreen && onBack != null) {
                        TIconButton(TIcon.Back, "Back to library", size = 32.dp, iconSize = 17.dp, strokeWidth = 2.0f, onClick = onBack)
                    }
                    if (!chatOnly) {
                        // Sole filled amethyst primary control in the player
                        TIconButton(
                            icon = if (playing) TIcon.Pause else TIcon.Play,
                            contentDescription = if (playing) "Pause" else "Play",
                            highlight = true,
                            size = 34.dp,
                            iconSize = 16.dp,
                            shape = CircleShape,
                            onClick = onPlayPause,
                        )
                        TIconButton(TIcon.Replay, "Restart playback", size = 32.dp, iconSize = 17.dp, strokeWidth = 2.0f, onClick = onRestart)
                        TIconButton(
                            icon = when {
                                quiet -> TIcon.VolumeMute
                                level < 50 -> TIcon.VolumeLow
                                else -> TIcon.VolumeHigh
                            },
                            contentDescription = if (quiet) "Unmute stream" else "Mute stream",
                            size = 32.dp,
                            iconSize = 17.dp,
                            strokeWidth = 2.0f,
                            onClick = onMute,
                        )
                        if (onVolume != null && stageWidth >= 520.dp) {
                            InlineVolumeControl(level, onVolume, compact = !wide)
                        }
                        if (wide && currentChapter != null && onChapter != null && chapters.isNotEmpty()) {
                            ChapterPickerButton(currentChapter, chapters, onChapter)
                        }
                    }

                    if (fullscreen && wide) {
                        Text(
                            status,
                            Modifier.weight(1f).padding(horizontal = 8.dp),
                            color = Muted,
                            style = ThystType.caption,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    } else {
                        Spacer(Modifier.weight(1f))
                    }

                    // Restrained, visually grouped secondary controls: Preferences | Window
                    if (onSpeed != null && !chatOnly) {
                        SpeedMenuButton(speed, onSpeed)
                    }
                    if (onToggleSpoilers != null && !chatOnly) {
                        TIconButton(
                            icon = if (spoilerShield) TIcon.Shield else TIcon.ShieldOff,
                            contentDescription = if (spoilerShield) "Spoiler Shield on (click to disable)" else "Spoiler Shield off (click to enable)",
                            tint = if (spoilerShield) Accent else Muted,
                            size = 32.dp,
                            iconSize = 17.dp,
                            strokeWidth = 2.0f,
                            onClick = onToggleSpoilers,
                        )
                    }
                    if (showSleepTimer && onSleepTimer != null) {
                        SleepTimer(sleepLabel, onSleepTimer)
                    }
                    if (settingsMenu != null || onPlaybackMode != null) {
                        PlayerSettingsGearMenu(
                            qualityLabel = sourceLabel.takeIf { wide && it.isNotBlank() && !it.contains("HLS") },
                            playbackMode = playbackMode,
                            hasChat = hasChat,
                            onPlaybackMode = onPlaybackMode,
                            settingsMenu = settingsMenu,
                        )
                    }
                    if (wide) {
                        Box(Modifier.padding(horizontal = 2.dp).width(1.dp).height(18.dp).background(look.line))
                    }
                    if (onEnableLiveChat != null && liveChat == null && localFile) {
                        TButton("Show ${liveChatTitle ?: "live chat"}", ButtonVariant.Subtle, icon = TIcon.Chat, compact = true) {
                            if (mode == ChatStyle.Off) mode = if (canDockChat) ChatStyle.Docked else ChatStyle.Shade
                            onEnableLiveChat()
                        }
                    }
                    if (hasChat && !chatOnly) {
                        ChatModeMenuButton(
                            mode = if (!canDockChat && mode == ChatStyle.Docked) ChatStyle.Shade else mode,
                            canDock = canDockChat,
                            onChange = { mode = it },
                        )
                    }
                    if (showDemo) {
                        TButton("Burst", ButtonVariant.Subtle, active = burst && (chatOnly || mode != ChatStyle.Off), compact = true) {
                            if (!chatOnly && mode == ChatStyle.Off) {
                                mode = ChatStyle.Shade
                                burst = true
                            } else burst = !burst
                        }
                    }
                    if (onImportChat != null || onRemoveImportedChat != null || onDvrRewind != null || onDvrLive != null) {
                        PlayerExtrasOverflowMenu(
                            onImportChat = onImportChat?.let { fn -> { if (mode == ChatStyle.Off) mode = ChatStyle.Shade; fn() } },
                            hasImportedChat = onRemoveImportedChat != null,
                            onRemoveImportedChat = onRemoveImportedChat,
                            onDvrRewind = onDvrRewind,
                            onDvrLive = onDvrLive,
                        )
                    }
                    onMini?.let { TIconButton(TIcon.MiniPlayer, "Mini player", size = 32.dp, iconSize = 17.dp, strokeWidth = 2.0f, onClick = it) }
                    TIconButton(
                        icon = if (fullscreen) TIcon.FullscreenExit else TIcon.Fullscreen,
                        contentDescription = if (fullscreen) "Exit fullscreen" else "Fullscreen",
                        size = 32.dp,
                        iconSize = 17.dp,
                        strokeWidth = 2.0f,
                        onClick = onFullscreen,
                    )
                }
            }

            Column(Modifier.fillMaxSize().then(if (hideCursor) Modifier.pointerHoverIcon(BlankCursor) else Modifier)) {
                // Cohesive Player Top Header (structured channel identity + primary Follow/Record/Overflow)
                if (!floating) {
                    PlayerHeaderBar(
                        onBack = onBack,
                        channelName = channelName,
                        mediaTitle = mediaTitle,
                        mediaMeta = mediaMeta,
                        status = status,
                        sourceName = sourceName,
                        sourceLabel = sourceLabel,
                        isLive = liveStream,
                        isVod = !liveStream && durationMillis > 0,
                        wide = wide,
                        headerActions = headerActions,
                    )
                    HorizontalDivider(color = look.line)
                }

                // Theater body: Left column (Centered Video + Docked Transport Bar) | Right column (Full-height Docked Chat)
                Row(Modifier.fillMaxWidth().weight(1f)) {
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        // Video Stage — perfectly centered vertically in windowed mode; full viewport in fullscreen/mini
                        Box(
                            Modifier.fillMaxWidth().weight(1f).background(Color.Black),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box((if (chatOnly) Modifier.fillMaxSize().background(Panel) else Modifier.aspectRatio(ratio)).clipToBounds()) {
                                video(Modifier.fillMaxSize().pointerInput(Unit) {
                                    detectTapGestures(onDoubleTap = { toggleFull() })
                                })
                                if (chatOnly) Spacer(Modifier.matchParentSize().background(Panel))
                                if (audioOnly) {
                                    Column(
                                        Modifier.fillMaxSize().background(Panel).padding(start = 32.dp),
                                        verticalArrangement = Arrangement.Center,
                                        horizontalAlignment = Alignment.Start,
                                    ) {
                                        Text("Audio only", color = Paper, style = ThystType.display)
                                        Text(if (playing) "Playing" else "Paused", color = Accent, style = ThystType.body)
                                    }
                                }
                                if (floatingChatOpen) {
                                    ChatOverlay(
                                        mode = if (mode == ChatStyle.Docked) ChatStyle.Shade else mode,
                                        burst = burst,
                                        placement = placement,
                                        fontScale = fontScale,
                                        timestamps = chatTimestamps,
                                        onChatLayout = onChatLayout,
                                        liveChatTitle = liveChatTitle,
                                        liveChat = if (liveChat != null) movableLiveChat else null,
                                        wholePane = chatOnly,
                                        canDock = canDockChat,
                                        onDock = { mode = ChatStyle.Docked },
                                        close = { mode = ChatStyle.Off },
                                    )
                                }
                            }

                            // Auto-hiding translucent gradient overlay HUD in fullscreen & mini player
                            if (floating && controlsShown) {
                                if (!mini) {
                                    Column(
                                        Modifier
                                            .align(Alignment.BottomCenter)
                                            .fillMaxWidth()
                                            .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xCC090A10), Color(0xEB090A10))))
                                            .padding(top = 14.dp, bottom = 4.dp)
                                            .onPreviewKeyEvent { moves++; false },
                                    ) {
                                        transportControls()
                                    }
                                } else {
                                    Row(
                                        Modifier
                                            .align(Alignment.BottomCenter)
                                            .fillMaxWidth()
                                            .background(Color(0xDE090A10))
                                            .padding(horizontal = 6.dp, vertical = 4.dp)
                                            .onPreviewKeyEvent { moves++; false },
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        TIconButton(if (playing) TIcon.Pause else TIcon.Play, if (playing) "Pause" else "Play", highlight = true, size = 30.dp, iconSize = 14.dp, shape = CircleShape, onClick = onPlayPause)
                                        TIconButton(if (quiet) TIcon.VolumeMute else TIcon.VolumeHigh, if (quiet) "Unmute stream" else "Mute stream", size = 28.dp, iconSize = 14.dp, onClick = onMute)
                                        Text(status, Modifier.weight(1f).padding(horizontal = 6.dp), color = Muted, style = ThystType.caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        onMini?.let { TIconButton(TIcon.Fullscreen, "Leave mini player", size = 28.dp, iconSize = 14.dp, onClick = it) }
                                    }
                                }
                            }
                        }

                        // Windowed mode: clean docked 2-row transport bar below the centered video (zero video obstruction, symmetric matte)
                        if (!floating) {
                            HorizontalDivider(color = look.line)
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .background(look.sidebar)
                                    .padding(top = 4.dp, bottom = 4.dp),
                            ) {
                                transportControls()
                            }
                        }

                        // Optional legacy extraControls slot (kept for external callers/tests; null during standard Twitch playback)
                        if (!floating && extraControls != null) {
                            HorizontalDivider(color = look.line)
                            val place = Modifier
                                .fillMaxWidth()
                                .background(look.sidebar)
                                .padding(horizontal = 12.dp, vertical = 7.dp)
                            if (tall) {
                                FlowRow(
                                    place,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                    itemVerticalAlignment = Alignment.CenterVertically,
                                ) { extraControls() }
                            } else {
                                Row(
                                    place.horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    content = extraControls,
                                )
                            }
                        }
                    }

                    // Full-height Docked Right Chat Sidebar
                    if (dockedChatOpen) {
                        Box(Modifier.width(1.dp).fillMaxHeight().background(look.line))
                        DockedChatPane(
                            title = liveChatTitle ?: "Live chat",
                            burst = burst,
                            fontScale = fontScale,
                            timestamps = chatTimestamps,
                            liveChat = if (liveChat != null) movableLiveChat else null,
                            footerText = chatFooterText,
                            onFloat = { mode = ChatStyle.Shade },
                            onClose = { mode = ChatStyle.Off },
                            modifier = Modifier.width(if (stageWidth >= 1320.dp) 316.dp else 276.dp).fillMaxHeight(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PlayerHeaderBar(
    onBack: (() -> Unit)?,
    channelName: String?,
    mediaTitle: String?,
    mediaMeta: String?,
    status: String,
    sourceName: String?,
    sourceLabel: String,
    isLive: Boolean,
    isVod: Boolean,
    wide: Boolean,
    headerActions: (@Composable RowScope.() -> Unit)?,
) {
    val look = LocalLook.current
    val hasStructured = !channelName.isNullOrBlank()
    Row(
        Modifier
            .fillMaxWidth()
            .height(if (hasStructured) 48.dp else 44.dp)
            .background(look.sidebar)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (onBack != null) {
            TIconButton(TIcon.Back, "Back to library", size = 32.dp, iconSize = 17.dp, strokeWidth = 2.0f, onClick = onBack)
        }
        if (hasStructured) {
            TChannelAvatar(channelName!!, size = 30.dp, live = isLive)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(channelName, color = Paper, style = ThystType.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    when {
                        isLive -> TLiveBadge("LIVE")
                        isVod -> Box(
                            Modifier
                                .clip(ThystShape.xs)
                                .background(look.control)
                                .border(1.dp, look.outline.copy(alpha = 0.55f), ThystShape.xs)
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        ) {
                            Text("VOD", color = Paper, style = ThystType.badge)
                        }
                        sourceName != null -> TMediaPill(sourceName)
                    }
                    if (wide && !mediaMeta.isNullOrBlank()) {
                        Text(mediaMeta, color = Muted, style = ThystType.caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (!mediaTitle.isNullOrBlank()) {
                    Text(mediaTitle, color = Muted, style = ThystType.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        } else {
            ThystLogo(size = 18.dp)
            if (wide && isLive) {
                TLiveBadge("LIVE")
            } else if (wide && isVod) {
                TMediaPill("VOD")
            } else if (wide && sourceName != null) {
                TMediaPill(sourceName)
            }
            Text(status, Modifier.weight(1f), color = Paper, style = ThystType.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }

        if (headerActions != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                headerActions()
            }
        } else if (wide && sourceLabel.isNotBlank()) {
            TMediaPill(sourceLabel)
        }
    }
}

@Composable
private fun DockedChatPane(
    title: String,
    burst: Boolean,
    fontScale: Float,
    timestamps: Boolean,
    liveChat: (@Composable (Modifier) -> Unit)?,
    footerText: String?,
    onFloat: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val look = LocalLook.current
    Column(modifier.background(look.sidebar)) {
        Row(
            Modifier.fillMaxWidth().height(40.dp).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            TIconGlyph(TIcon.Chat, look.accent, size = 15.dp)
            Text(title, Modifier.weight(1f), color = Paper, style = ThystType.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            TIconButton(TIcon.ChatFloat, "Float chat over video", size = 28.dp, iconSize = 16.dp, strokeWidth = 2.0f, tint = Muted, onClick = onFloat)
            TIconButton(TIcon.Close, "Hide chat", size = 28.dp, iconSize = 16.dp, strokeWidth = 2.0f, tint = Muted, onClick = onClose)
        }
        HorizontalDivider(color = look.line)
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (liveChat != null) liveChat(Modifier.fillMaxSize().padding(horizontal = 6.dp))
            else ChatFeed(burst, fontScale, timestamps)
            // Soft top gradient fade so scrolling messages never hard-clip mid-glyph
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(22.dp)
                    .align(Alignment.TopCenter)
                    .background(Brush.verticalGradient(listOf(look.sidebar, Color.Transparent))),
            )
        }
        if (!footerText.isNullOrBlank()) {
            HorizontalDivider(color = look.line)
            Row(
                Modifier.fillMaxWidth().height(40.dp).padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                TIconGlyph(TIcon.Clock, Muted, size = 13.dp)
                Text(footerText, color = Muted, style = ThystType.caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

private val BlankCursor = PointerIcon(java.awt.Toolkit.getDefaultToolkit().let { kit ->
    if (java.awt.GraphicsEnvironment.isHeadless()) java.awt.Cursor(java.awt.Cursor.DEFAULT_CURSOR)
    else kit.createCustomCursor(java.awt.image.BufferedImage(16, 16, java.awt.image.BufferedImage.TYPE_INT_ARGB), java.awt.Point(), "hidden")
})

@Composable
private fun InlineVolumeControl(level: Int, onVolume: (Int) -> Unit, compact: Boolean) {
    var pending by remember { mutableStateOf<Int?>(null) }
    val displayed = pending ?: level
    TSlider(
        value = displayed.toFloat(),
        valueRange = 0f..100f,
        onValueChange = { pending = it.roundToInt().coerceIn(0, 100) },
        onValueChangeFinished = {
            val target = pending
            pending = null
            if (target != null && target != level) onVolume(target)
        },
        modifier = Modifier
            .width(if (compact) 72.dp else 94.dp)
            .semantics { contentDescription = "Stream volume, $displayed percent" },
        trackColor = Color.White.copy(alpha = 0.25f),
    )
    Text("$displayed%", Modifier.widthIn(min = 32.dp), color = Paper, style = ThystType.tabular, maxLines = 1)
}

@Composable
private fun SeekOrRewindRow(
    positionMillis: Long,
    durationMillis: Long,
    onSeek: ((Long) -> Unit)?,
    spoilerShield: Boolean,
    rewind: (@Composable RowScope.() -> Unit)?,
    chapterMarkers: List<Float> = emptyList(),
) {
    Row(
        Modifier.fillMaxWidth().height(32.dp).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!spoilerShield && onSeek != null && durationMillis > 0) {
            var pending by remember { mutableStateOf<Float?>(null) }
            val current = (positionMillis.toDouble() / durationMillis).toFloat().coerceIn(0f, 1f)
            val displayedPosition = pending?.let { (it * durationMillis.toDouble()).roundToLong() }
                ?: positionMillis.coerceIn(0L, durationMillis)
            Text(timeLabel(displayedPosition), color = Paper, style = ThystType.tabular)
            TSlider(
                value = pending ?: current,
                onValueChange = { pending = it },
                onValueChangeFinished = {
                    val target = pending
                    pending = null
                    if (target != null) onSeek((target * durationMillis.toDouble()).roundToLong())
                },
                modifier = Modifier.weight(1f).semantics { contentDescription = "Video position" },
                trackColor = Color.White.copy(alpha = 0.26f),
                markers = chapterMarkers,
            )
            Text(timeLabel(durationMillis), color = Muted, style = ThystType.tabular)
        } else if (rewind != null) {
            rewind()
        } else {
            Spacer(Modifier.weight(1f))
        }
    }
}

@Composable
private fun ChapterPickerButton(currentChapter: String, chapters: List<Pair<String, Long>>, onChapter: (Long) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        TButton(
            label = currentChapter,
            variant = ButtonVariant.Ghost,
            trailingIcon = TIcon.ChevronDown,
            compact = true,
            description = "Chapter: $currentChapter",
        ) { open = true }
        DropdownMenu(open, { open = false }) {
            Text("Chapters", Modifier.padding(horizontal = 12.dp, vertical = 6.dp), color = Muted, style = ThystType.caption)
            for ((title, positionMs) in chapters) {
                DropdownMenuItem(
                    text = { Text("${timeLabel(positionMs)}  $title", fontWeight = if (title == currentChapter) FontWeight.SemiBold else null) },
                    onClick = { open = false; onChapter(positionMs) },
                )
            }
        }
    }
}

@Composable
private fun SpeedMenuButton(speed: Float, onSpeed: (Float) -> Unit) {
    var choosing by remember { mutableStateOf(false) }
    Box {
        // Neutral subtle styling so configuration pills don't compete with the primary Play/Pause button
        TButton(
            label = speedLabel(speed),
            variant = ButtonVariant.Subtle,
            active = false,
            compact = true,
            description = "Playback speed, ${speedLabel(speed)}",
        ) { choosing = true }
        DropdownMenu(choosing, { choosing = false }) {
            for (option in PlaybackSpeeds) {
                DropdownMenuItem(
                    text = { Text(speedLabel(option), fontWeight = if (option == speed) FontWeight.Bold else null) },
                    onClick = { choosing = false; onSpeed(option) },
                )
            }
        }
    }
}

@Composable
private fun PlayerSettingsGearMenu(
    qualityLabel: String?,
    playbackMode: String,
    hasChat: Boolean,
    onPlaybackMode: ((String) -> Unit)?,
    settingsMenu: (@Composable ColumnScope.(dismiss: () -> Unit) -> Unit)?,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        if (qualityLabel != null || playbackMode != "Video") {
            TButton(
                label = if (playbackMode != "Video") playbackMode else qualityLabel!!,
                variant = ButtonVariant.Subtle,
                icon = TIcon.Settings,
                active = false,
                compact = true,
                description = "Playback settings",
            ) { open = true }
        } else {
            TIconButton(TIcon.Settings, "Playback settings", size = 30.dp, iconSize = 15.dp) { open = true }
        }
        DropdownMenu(open, { open = false }, Modifier.widthIn(min = 210.dp)) {
            settingsMenu?.invoke(this) { open = false }
            if (onPlaybackMode != null) {
                if (settingsMenu != null) HorizontalDivider()
                Text("Playback mode", Modifier.padding(horizontal = 12.dp, vertical = 6.dp), color = Muted, style = ThystType.caption)
                playbackChoices.forEach { option ->
                    if (!hasChat && option == "Chat only") return@forEach
                    DropdownMenuItem(
                        text = { Text(option, fontWeight = if (option == playbackMode) FontWeight.Bold else null) },
                        onClick = { open = false; onPlaybackMode(option) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatModeMenuButton(mode: ChatStyle, canDock: Boolean, onChange: (ChatStyle) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val active = mode != ChatStyle.Off
    val icon = when (mode) {
        ChatStyle.Docked -> TIcon.ChatDock
        ChatStyle.Off -> TIcon.Chat
        else -> TIcon.ChatFloat
    }
    Box {
        // Restrained neutral pill (never a competing filled/outlined lilac accent box)
        TButton(
            label = if (active) mode.label else "Chat off",
            variant = ButtonVariant.Subtle,
            icon = icon,
            active = false,
            compact = true,
            description = "Chat layout: ${mode.label}",
        ) { open = true }
        DropdownMenu(open, { open = false }) {
            ChatStyle.entries.forEach { option ->
                if (option == ChatStyle.Docked && !canDock) return@forEach
                DropdownMenuItem(
                    text = {
                        val caption = when (option) {
                            ChatStyle.Docked -> "Docked sidebar"
                            ChatStyle.Shade -> "Floating · Shaded"
                            ChatStyle.Clear -> "Floating · Clear"
                            ChatStyle.Solid -> "Floating · Solid"
                            ChatStyle.Off -> "Hide chat"
                        }
                        Text(caption, fontWeight = if (option == mode) FontWeight.Bold else null)
                    },
                    onClick = { open = false; onChange(option) },
                )
            }
        }
    }
}

@Composable
private fun PlayerExtrasOverflowMenu(
    onImportChat: (() -> Unit)?,
    hasImportedChat: Boolean,
    onRemoveImportedChat: (() -> Unit)?,
    onDvrRewind: (() -> Unit)?,
    onDvrLive: (() -> Unit)?,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        TIconButton(TIcon.More, "More playback options", size = 30.dp, iconSize = 15.dp) { open = true }
        DropdownMenu(open, { open = false }) {
            onImportChat?.let { DropdownMenuItem({ Text(if (hasImportedChat) "Change chat replay…" else "Load chat replay…") }, { open = false; it() }) }
            onRemoveImportedChat?.let { DropdownMenuItem({ Text("Remove chat replay") }, { open = false; it() }) }
            onDvrRewind?.let { DropdownMenuItem({ Text("Rewind up to 30s") }, { open = false; it() }) }
            onDvrLive?.let { DropdownMenuItem({ Text("Go live") }, { open = false; it() }) }
        }
    }
}

private val PlaybackSpeeds = floatArrayOf(.25f, .5f, .75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f, 4f)
private fun speedLabel(speed: Float) = "${speed.toString().removeSuffix(".0")}×"

private val SleepMinutes = intArrayOf(15, 30, 45, 60, 90, 120, 180)
private const val LONGEST_SLEEP = 24 * 60

@Composable
private fun SleepTimer(label: String?, set: (Int) -> Unit) {
    var choosing by remember { mutableStateOf(false) }
    var typing by remember { mutableStateOf(false) }
    val active = !label.isNullOrBlank()
    Box {
        if (active) {
            TButton(
                label = label!!,
                variant = ButtonVariant.Subtle,
                icon = TIcon.Moon,
                active = false,
                compact = true,
                description = "Sleep timer: $label",
            ) { choosing = true }
        } else {
            TIconButton(TIcon.Moon, "Sleep timer: off", size = 32.dp, iconSize = 17.dp, strokeWidth = 2.0f) { choosing = true }
        }
        DropdownMenu(choosing, { choosing = false }) {
            if (label != null) DropdownMenuItem({ Text("Turn off sleep timer") }, { choosing = false; set(0) })
            for (minutes in SleepMinutes) DropdownMenuItem({ Text("Pause in ${minutesLabel(minutes)}") }, { choosing = false; set(minutes) })
            DropdownMenuItem({ Text("Custom time…") }, { choosing = false; typing = true })
        }
    }
    if (typing) {
        var text by remember { mutableStateOf("") }
        val minutes = text.toIntOrNull()?.takeIf { it in 1..LONGEST_SLEEP }
        fun done() { if (minutes != null) { typing = false; set(minutes) } }
        AlertDialog(
            { typing = false },
            confirmButton = { TextButton({ done() }, enabled = minutes != null) { Text("Start") } },
            dismissButton = { TextButton({ typing = false }) { Text("Cancel") } },
            title = { Text("Sleep timer") },
            text = {
                val focus = remember { FocusRequester() }
                LaunchedEffect(Unit) { focus.requestFocus() }
                OutlinedTextField(
                    text, { text = it.filter(Char::isDigit).take(4) },
                    Modifier.fillMaxWidth().focusRequester(focus).keepTyping()
                        .onPreviewKeyEvent { if (it.type == KeyEventType.KeyDown && (it.key == Key.Enter || it.key == Key.NumPadEnter)) { done(); true } else false },
                    label = { Text("Minutes until it pauses") }, singleLine = true, isError = text.isNotEmpty() && minutes == null,
                    supportingText = { Text("Up to a day, $LONGEST_SLEEP minutes") },
                )
            },
        )
    }
}

private fun minutesLabel(minutes: Int) = when {
    minutes < 60 -> "$minutes minutes"
    minutes % 60 == 0 -> if (minutes == 60) "1 hour" else "${minutes / 60} hours"
    else -> "${minutes / 60} h ${minutes % 60} min"
}

internal fun timeLabel(millis: Long): String {
    val seconds = millis / 1_000L
    val remainder = (seconds % 60L).toString().padStart(2, '0')
    return if (seconds < 3_600L) "${seconds / 60L}:$remainder"
    else "${seconds / 3_600L}:${((seconds / 60L) % 60L).toString().padStart(2, '0')}:$remainder"
}

/** Compatibility wrapper delegating to [TButton] so remaining callers inherit the unified design system. */
@Composable
internal fun Choice(label: String, active: Boolean, description: String? = null, click: () -> Unit) {
    TButton(
        label = label,
        variant = if (active) ButtonVariant.Primary else ButtonVariant.Subtle,
        active = active,
        compact = true,
        description = description,
        onClick = click,
    )
}

@Composable
private fun ChatOverlay(
    mode: ChatStyle,
    burst: Boolean,
    placement: MutableState<DesktopChatLayout>,
    fontScale: Float,
    timestamps: Boolean,
    onChatLayout: ((DesktopChatLayout) -> Unit)?,
    liveChatTitle: String?,
    liveChat: (@Composable (Modifier) -> Unit)?,
    wholePane: Boolean = false,
    canDock: Boolean = false,
    onDock: () -> Unit = {},
    close: () -> Unit,
) {
    val latestSave by rememberUpdatedState(onChatLayout)
    fun resize(amount: Float) {
        val current = placement.value
        val next = current.copy(scale = current.scale + amount).bounded()
        if (current != next) {
            placement.value = next
            latestSave?.invoke(next)
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize().padding(12.dp)) {
        val scale = placement.value.scale
        val w = if (wholePane) maxWidth else ((maxWidth * .32f).coerceIn(242.dp, 354.dp) * scale).coerceAtLeast(222.dp).coerceAtMost(maxWidth)
        val h = if (wholePane) maxHeight else ((maxHeight * .74f).coerceIn(180.dp, 460.dp) * scale).coerceAtLeast(134.dp).coerceAtMost(maxHeight)
        val density = LocalDensity.current
        val dx = with(density) { (maxWidth - w).toPx().coerceAtLeast(0f) }
        val dy = with(density) { (maxHeight - h).toPx().coerceAtLeast(0f) }
        val background = if (wholePane) Panel else when (mode) {
            ChatStyle.Clear, ChatStyle.Off -> Color.Transparent
            ChatStyle.Shade -> Ink.copy(alpha = .78f)
            ChatStyle.Solid, ChatStyle.Docked -> Ink
        }
        Column(
            Modifier.offset {
                val p = placement.value
                IntOffset((dx * p.x).roundToInt(), (dy * p.y).roundToInt())
            }.size(w, h).clip(ThystShape.lg).background(background)
                .border(1.dp, Color.White.copy(alpha = if (mode == ChatStyle.Clear) 0f else .14f), ThystShape.lg),
        ) {
            if (wholePane) {
                Text(
                    liveChatTitle ?: "Test chat",
                    Modifier.padding(12.dp),
                    color = Accent,
                    style = ThystType.title,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            } else Row(
                Modifier.fillMaxWidth().height(36.dp).background(Color.Black.copy(alpha = .50f)).padding(end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    Modifier.weight(1f).fillMaxHeight().semantics { contentDescription = "Drag to move chat" }
                        .pointerInput(dx, dy, placement) {
                            var before = placement.value
                            detectDragGestures(
                                onDragStart = { before = placement.value },
                                onDragCancel = { placement.value = before },
                                onDragEnd = { if (before != placement.value) latestSave?.invoke(placement.value) },
                            ) { change, delta ->
                                change.consume()
                                placement.value = placement.value.moved(delta, dx, dy)
                            }
                        }.padding(start = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val grip = Muted
                    Canvas(Modifier.size(10.dp, 14.dp)) {
                        for (x in 0..1) for (y in 0..2) drawCircle(
                            grip, 1.1.dp.toPx(), Offset(size.width * (.22f + x * .46f), size.height * (.20f + y * .30f)),
                        )
                    }
                    Text(
                        liveChatTitle ?: "Test chat",
                        Modifier.padding(start = 7.dp),
                        color = Paper,
                        style = ThystType.label,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (liveChat == null && w >= 270.dp) {
                        Text(if (burst) "50/s" else "2/s", Modifier.padding(start = 8.dp), color = Accent, style = ThystType.caption)
                    }
                }
                if (canDock) TIconButton(TIcon.ChatDock, "Dock chat beside video", size = 26.dp, iconSize = 13.dp, onClick = onDock)
                TIconButton(TIcon.Minus, "Make chat smaller", size = 26.dp, iconSize = 13.dp) { resize(-.1f) }
                TIconButton(TIcon.Plus, "Make chat larger", size = 26.dp, iconSize = 13.dp) { resize(.1f) }
                TIconButton(TIcon.Close, "Hide chat", size = 26.dp, iconSize = 13.dp, onClick = close)
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (liveChat != null) liveChat(Modifier.fillMaxSize())
                else ChatFeed(burst, fontScale, timestamps)
            }
        }
    }
}

private val Names = listOf("pixelmoth", "nico", "Luna", "Nami", "Mint", "borealis", "Lio", "Wisp")
private val Colors = listOf(Color(0xFFB7A1FF), Color(0xFFFFB8CC), Color(0xFF60F5D0), Color(0xFFFFD086))
private val Messages = listOf(
    "That timing!", "One more run?", "The colors look great", "That was close",
    "gg", "Buonasera chat!", "Watching from Padova", "How did that work?",
    "Wait for it…", "Perfect loop", "Clean!",
)

/** Two bounded buffers: arrivals continue at the live edge while visible rows are frozen. */
internal class SyntheticChatTimeline(initialEpochMillis: Long) {
    companion object {
        const val Capacity = 120
        private const val InitialCount = 12L
    }

    private val pending = LongArray(Capacity) { initialEpochMillis - (InitialCount - it) * 500L }
    private val visible = pending.copyOf()
    var latestId = InitialCount
        private set
    var visibleId = InitialCount
        private set

    fun recordThrough(id: Long, latestEpochMillis: Long, periodMillis: Long) {
        if (id <= latestId) return
        var next = maxOf(latestId + 1, id - Capacity + 1)
        while (next <= id) {
            pending[(next % Capacity).toInt()] = latestEpochMillis - (id - next) * periodMillis
            next++
        }
        latestId = id
    }

    fun publish(): Long {
        var next = maxOf(visibleId + 1, latestId - Capacity + 1)
        while (next <= latestId) {
            val slot = (next % Capacity).toInt()
            visible[slot] = pending[slot]
            next++
        }
        visibleId = latestId
        return visibleId
    }

    fun visibleTimeMillis(id: Long): Long = visible[(id % Capacity).toInt()]
}

@Composable
private fun ChatFeed(burst: Boolean, fontScale: Float, timestamps: Boolean) {
    val list = rememberLazyListState()
    val away by remember { derivedStateOf { list.firstVisibleItemIndex > 0 || list.firstVisibleItemScrollOffset > 0 } }
    val epoch = remember { System.currentTimeMillis() }
    val startTime = remember { System.nanoTime() }
    val timeline = remember { SyntheticChatTimeline(epoch) }
    var newest by remember { mutableLongStateOf(timeline.visibleId) }
    LaunchedEffect(burst) {
        val start = System.nanoTime()
        val previous = timeline.latestId
        val epochAtStart = epoch + (start - startTime) / 1_000_000L
        val period = if (burst) 20L else 500L
        while (isActive) {
            val elapsed = (System.nanoTime() - start) / 1_000_000L
            val completed = elapsed / period
            timeline.recordThrough(previous + completed, epochAtStart + completed * period, period)
            if (!away) newest = timeline.publish()
            delay(period - elapsed % period)
        }
    }
    val (quiet, face) = Muted to Ink
    val phase = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        while (isActive) {
            withFrameNanos { time ->
                phase.floatValue = sin((time % 900_000_000L).toDouble() / 900_000_000.0 * 2 * Math.PI).toFloat()
            }
        }
    }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize().clipToBounds(),
            state = list,
            reverseLayout = true,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.Bottom),
        ) {
            items(minOf(newest, SyntheticChatTimeline.Capacity.toLong()).toInt()) { index ->
                val id = newest - index
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = remember(id, timestamps, fontScale) {
                            buildAnnotatedString {
                                if (timestamps) {
                                    withStyle(SpanStyle(color = quiet, fontSize = (11f * fontScale).sp)) {
                                        append(stampFormat.format(Instant.ofEpochMilli(timeline.visibleTimeMillis(id))))
                                        append("  ")
                                    }
                                }
                                withStyle(SpanStyle(Colors[(id % Colors.size).toInt()], fontWeight = FontWeight.Bold)) {
                                    append(Names[(id % Names.size).toInt()])
                                }
                                append("  ")
                                append(Messages[((id * 7) % Messages.size).toInt()])
                            }
                        },
                        modifier = Modifier.weight(1f, fill = false),
                        color = Color.White,
                        fontSize = (13f * fontScale).sp,
                        lineHeight = (19f * fontScale).sp,
                        style = MaterialTheme.typography.bodyMedium.copy(shadow = Shadow(Color.Black, Offset(1f, 1f), 3f)),
                    )
                    if (id % 3L == 0L) {
                        val color = Colors[(id % Colors.size).toInt()]
                        Canvas(Modifier.padding(start = 6.dp).size((18f * fontScale).dp)) {
                            val r = size.minDimension * .42f
                            val cx = size.width / 2f
                            val cy = size.height / 2f + phase.floatValue * size.height * .08f
                            drawCircle(color, r, Offset(cx, cy))
                            drawCircle(face, r * .14f, Offset(cx - r * .3f, cy - r * .18f))
                            drawCircle(face, r * .14f, Offset(cx + r * .3f, cy - r * .18f))
                        }
                    }
                }
            }
        }
        if (away) {
            TButton(
                label = "Jump to latest",
                variant = ButtonVariant.Primary,
                compact = true,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp),
            ) {
                newest = timeline.publish()
                list.requestScrollToItem(0)
            }
        }
    }
}
