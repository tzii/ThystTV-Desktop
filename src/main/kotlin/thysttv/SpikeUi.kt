package thysttv

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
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
private enum class ChatStyle(private val text: String) { Docked(word("Docked")), Shade(word("Shade")), Clear(word("Clear|see-through")), Solid(word("Solid")), Off(word("Off"));

    val label get() = tr(text)
    val floats get() = this != Docked && this != Off
}

/**
 * Positions are fractions of *remaining* video space, not screen coordinates. [wide] and [tall] stretch the usual size,
 * after [scale] made it smaller or larger as a whole.
 */
data class DesktopChatLayout(val x: Float = 1f, val y: Float = .5f, val scale: Float = 1f, val wide: Float = 1f, val tall: Float = 1f) {
    internal fun bounded() = DesktopChatLayout(
        if (x.isFinite()) x.coerceIn(0f, 1f) else 1f,
        if (y.isFinite()) y.coerceIn(0f, 1f) else .5f,
        if (scale.isFinite()) scale.coerceIn(.70f, 1.35f) else 1f,
        if (wide.isFinite()) wide.coerceIn(.3f, 6f) else 1f,
        if (tall.isFinite()) tall.coerceIn(.2f, 6f) else 1f,
    )

    internal fun moved(delta: Offset, roomX: Float, roomY: Float) = copy(
        x = if (roomX > 0f) x + delta.x / roomX else x,
        y = if (roomY > 0f) y + delta.y / roomY else y,
    ).bounded()
}

/** Where the floating chat is inside [room], in pixels. */
internal data class ChatFrame(val left: Float, val top: Float, val width: Float, val height: Float) {
    /** After dragging a lower corner by [delta]. The opposite side stays where it is. */
    fun resized(delta: Offset, fromLeft: Boolean, room: Size, least: Size): ChatFrame {
        val roomForWidth = if (fromLeft) left + width else room.width - left
        val w = (width + if (fromLeft) -delta.x else delta.x).coerceIn(minOf(least.width, roomForWidth), roomForWidth)
        val h = (height + delta.y).coerceIn(minOf(least.height, room.height - top), room.height - top)
        return ChatFrame(if (fromLeft) left + width - w else left, top, w, h)
    }

    /** [usual] is the size without any stretching. */
    fun layout(before: DesktopChatLayout, usual: Size, room: Size) = before.copy(
        x = if (room.width - width > 1f) left / (room.width - width) else before.x,
        y = if (room.height - height > 1f) top / (room.height - height) else before.y,
        wide = width / (usual.width * before.scale), tall = height / (usual.height * before.scale),
    ).bounded()
}

private val playbackChoices = listOf(word("Video"), word("Audio only"), word("Chat only"))
private val stampFormat = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault())

@Composable
internal fun SpikeUi(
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
    alwaysOnTop: Boolean = false,
    onAlwaysOnTop: (() -> Unit)? = null,
    /** Shows the chat under the picture of the mini player. */
    miniChat: Boolean = false,
    onMiniChat: (() -> Unit)? = null,
    /** Changes whenever Tab is pressed, which shows hidden controls like moving the mouse does. */
    tabs: Int = 0,
    /** Changes whenever the key for the chat is pressed. */
    chatKeys: Int = 0,
    defaultDocked: Boolean = false,
    /** Structured header metadata for cohesive channel identity in live & VOD playback. */
    channelName: String? = null,
    mediaTitle: String? = null,
    mediaMeta: String? = null,
    /** For the channel's picture. */
    channelLogin: String = "",
    /** Shows the channel's description and what is on. */
    onInfo: (() -> Unit)? = null,
    /** Its colours fill the space around the picture. */
    backdrop: ImageBitmap? = null,
    isLive: Boolean = false,
    /** Primary channel actions (Follow, Record/Download, Overflow) placed neatly in the player header. */
    headerActions: (@Composable RowScope.() -> Unit)? = null,
    /** Playback settings menu items (Quality, Even sound, Captions, Chapters) consolidated under the gear button. */
    settingsMenu: (@Composable ColumnScope.(dismiss: () -> Unit) -> Unit)? = null,
    /** What the button on the floating chat's bar opens: how the chat looks and what it shows. */
    chatAppearance: (@Composable ColumnScope.(background: String, onBackground: (String) -> Unit) -> Unit)? = null,
    /** Another background was chosen for the floating chat, in the chat's own panel or in the player's menu. */
    onChatBackground: (String) -> Unit = {},
    /** Optional footer caption for docked chat replay (e.g., "Synced to 47:25"). */
    chatFooterText: String? = null,
    /** VOD chapters (title to start position in millis) shown as seek-bar markers and a chapter selector. */
    chapters: List<Pair<String, Long>> = emptyList(),
    onChapter: ((Long) -> Unit)? = null,
    /** Pictures of a recording, shown where the pointer is on the seek bar. */
    seekPreviews: SeekPreviews? = null,
    /** Where the chat of a recording was busiest, on the seek bar and as a list. */
    highlights: ChatHighlights? = null,
    fit: PictureFit = PictureFit.Fit,
    onFit: ((PictureFit) -> Unit)? = null,
    zoom: PictureZoom = PictureZoom(),
    onZoom: ((PictureZoom) -> Unit)? = null,
    /** How dark the shade behind a floating chat is, from 0 to 1. */
    chatShade: Float = .72f,
    /** Let the messages of a floating chat go after a while. */
    chatFades: Boolean = false,
    video: @Composable (Modifier) -> Unit,
) {
    val savedStyle = ChatStyle.entries.firstOrNull { it.name.equals(initialChatMode, true) } ?: ChatStyle.Shade
    /** The background of the floating chat, also while the chat is docked or hidden. */
    var background by remember(chatLayoutKey, savedStyle) { mutableStateOf(if (savedStyle.floats) savedStyle else ChatStyle.Shade) }
    var place by remember(chatLayoutKey, savedStyle == ChatStyle.Off, defaultDocked) {
        mutableStateOf(if (savedStyle == ChatStyle.Off) ChatStyle.Off else if (defaultDocked) ChatStyle.Docked else null)
    }
    val mode = place ?: background
    fun ground(style: ChatStyle) { if (style != background) { background = style; onChatBackground(style.name) } }
    fun show(style: ChatStyle) { if (style.floats) { ground(style); place = null } else place = style }
    val appearance: (@Composable ColumnScope.() -> Unit)? = chatAppearance?.let { panel -> { panel(background.name) { ground(ChatStyle.valueOf(it)) } } }
    /** Where the chat was when it was hidden. */
    var before by remember(chatLayoutKey) { mutableStateOf<ChatStyle?>(null) }
    var seenKeys by remember { mutableIntStateOf(chatKeys) }
    LaunchedEffect(chatKeys) {
        if (chatKeys == seenKeys) return@LaunchedEffect
        seenKeys = chatKeys
        when {
            mini -> onMiniChat?.invoke()
            mode != ChatStyle.Off -> { before = mode; show(ChatStyle.Off) }
            else -> show(before ?: if (defaultDocked) ChatStyle.Docked else background)
        }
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

    MaterialTheme(colorScheme = look.scheme, typography = ThystType.material, shapes = ThystShapes) {
        var moves by remember { mutableIntStateOf(0) }
        BoxWithConstraints((if (floating) Modifier.fillMaxSize().background(Ink) else Modifier.fillMaxSize().background(look.sidebar)).pointerInput(floating) {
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
            val stageHeight = maxHeight
            val tall = stageHeight >= 560.dp
            // Picture and chat lie on the frame like the pages do. A small window needs its space for the picture.
            val gap = if (floating) 0.dp else if (wide && tall) 8.dp else 4.dp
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
                        previews = seekPreviews,
                        highlights = highlights,
                        chapterAt = { at -> chapters.lastOrNull { it.second <= at }?.first },
                    )
                }
                Row(
                    Modifier.fillMaxWidth().height(44.dp).padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    // What is on the right gets its space first, so that no button is pushed out of the window.
                    BoxWithConstraints(Modifier.weight(1f)) {
                        val room = maxWidth
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (fullscreen && onBack != null) {
                                TIconButton(TIcon.Back, tr("Back to library"), size = 32.dp, iconSize = 17.dp, strokeWidth = 2.0f, onClick = onBack)
                            }
                            if (!chatOnly) {
                                // Sole filled amethyst primary control in the player
                                TIconButton(
                                    icon = if (playing) TIcon.Pause else TIcon.Play,
                                    contentDescription = if (playing) tr("Pause") else tr("Play"),
                                    highlight = true,
                                    size = 34.dp,
                                    iconSize = 16.dp,
                                    shape = CircleShape,
                                    onClick = onPlayPause,
                                )
                                TIconButton(TIcon.Replay, tr("Restart playback"), size = 32.dp, iconSize = 17.dp, strokeWidth = 2.0f, onClick = onRestart)
                                TIconButton(
                                    icon = when {
                                        quiet -> TIcon.VolumeMute
                                        level < 50 -> TIcon.VolumeLow
                                        else -> TIcon.VolumeHigh
                                    },
                                    contentDescription = if (quiet) tr("Unmute stream") else tr("Mute stream"),
                                    size = 32.dp,
                                    iconSize = 17.dp,
                                    strokeWidth = 2.0f,
                                    onClick = onMute,
                                )
                                if (onVolume != null && room >= 250.dp) {
                                    InlineVolumeControl(level, onVolume, compact = !wide)
                                }
                                // The gear menu has the chapters too.
                                if (wide && room >= 350.dp && currentChapter != null && onChapter != null && chapters.isNotEmpty()) {
                                    ChapterPickerButton(currentChapter, chapters, onChapter, Modifier.weight(1f, fill = false))
                                }
                                if (wide && room >= 290.dp && !spoilerShield && highlights != null && onSeek != null && durationMillis > 0) HighlightsButton(highlights, onSeek)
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
                            }
                        }
                    }

                    // Restrained, visually grouped secondary controls: Preferences | Window
                    if (onSpeed != null && !chatOnly) {
                        SpeedMenuButton(speed, onSpeed)
                    }
                    if (onToggleSpoilers != null && !chatOnly) {
                        TIconButton(
                            icon = if (spoilerShield) TIcon.Shield else TIcon.ShieldOff,
                            contentDescription = if (spoilerShield) tr("Spoiler Shield on (click to disable)") else tr("Spoiler Shield off (click to enable)"),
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
                            qualityLabel = sourceLabel.takeIf { wide && (!dockedChatOpen || stageWidth >= 1000.dp) && it.isNotBlank() && !it.contains("HLS") },
                            playbackMode = playbackMode,
                            hasChat = hasChat,
                            onPlaybackMode = onPlaybackMode,
                            settingsMenu = settingsMenu,
                            fit = fit,
                            onFit = onFit,
                        )
                    }
                    if (fullscreen && onInfo != null) {
                        TIconButton(TIcon.Info, tr("About this channel"), size = 32.dp, iconSize = 17.dp, strokeWidth = 2.0f, onClick = onInfo)
                    }
                    if (onEnableLiveChat != null && liveChat == null && localFile) {
                        TButton(tr("Show {0}", liveChatTitle ?: tr("live chat")), ButtonVariant.Subtle, icon = TIcon.Chat, compact = true) {
                            if (mode == ChatStyle.Off) show(if (canDockChat) ChatStyle.Docked else background)
                            onEnableLiveChat()
                        }
                    }
                    if (hasChat && !chatOnly) {
                        ChatModeMenuButton(
                            mode = if (!canDockChat && mode == ChatStyle.Docked) background else mode,
                            canDock = canDockChat,
                            onChange = ::show,
                        )
                    }
                    if (showDemo) {
                        TButton("Burst", ButtonVariant.Subtle, active = burst && (chatOnly || mode != ChatStyle.Off), compact = true) {
                            if (!chatOnly && mode == ChatStyle.Off) {
                                show(background)
                                burst = true
                            } else burst = !burst
                        }
                    }
                    if (onImportChat != null || onRemoveImportedChat != null || onDvrRewind != null || onDvrLive != null) {
                        PlayerExtrasOverflowMenu(
                            onImportChat = onImportChat?.let { fn -> { if (mode == ChatStyle.Off) show(background); fn() } },
                            hasImportedChat = onRemoveImportedChat != null,
                            onRemoveImportedChat = onRemoveImportedChat,
                            onDvrRewind = onDvrRewind,
                            onDvrLive = onDvrLive,
                        )
                    }
                    if (!fullscreen && (stageWidth >= 640.dp || alwaysOnTop)) onAlwaysOnTop?.let {
                        val tip = if (alwaysOnTop) tr("Don’t keep on top") else tr("Keep on top")
                        THint(tip) { TIconButton(TIcon.Pin, tip, active = alwaysOnTop, size = 32.dp, iconSize = 16.dp, strokeWidth = 1.9f, onClick = it) }
                    }
                    onMini?.let { TIconButton(TIcon.MiniPlayer, tr("Mini player"), size = 32.dp, iconSize = 17.dp, strokeWidth = 2.0f, onClick = it) }
                    TIconButton(
                        icon = if (fullscreen) TIcon.FullscreenExit else TIcon.Fullscreen,
                        contentDescription = if (fullscreen) tr("Exit fullscreen") else tr("Fullscreen"),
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
                        login = channelLogin,
                        onInfo = onInfo,
                        headerActions = headerActions,
                    )
                }

                // Theater body: Left column (Centered Video + Docked Transport Bar) | Right column (Full-height Docked Chat)
                Row(Modifier.fillMaxWidth().weight(1f).padding(horizontal = gap), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        // Video Stage — perfectly centered vertically in windowed mode; full viewport in fullscreen/mini
                        val pictured = !chatOnly && !audioOnly
                        var turned by remember { mutableIntStateOf(0) }
                        var showLevel by remember { mutableStateOf(false) }
                        LaunchedEffect(turned) { if (turned > 0) { showLevel = true; delay(1_200); showLevel = false } }
                        // Behind the chat and the controls, which scroll by themselves.
                        val wheel = if (onVolume == null || chatOnly) Modifier else Modifier.wheel { steps -> turned++; onVolume((level + steps * 5).coerceIn(0, 100)) }
                        val chatBelow = mini && miniChat && hasChat && !chatOnly
                        // Then the picture takes only the height it needs, and the chat the rest.
                        val stage = if (chatBelow) Modifier.height(minOf(stageWidth / ratio, (stageHeight - 140.dp).coerceAtLeast(60.dp))) else Modifier.weight(1f)
                        Box(
                            Modifier.fillMaxWidth().then(stage).then(if (floating) Modifier else Modifier.sheet()).background(Color.Black)
                                .then(if (onZoom != null && pictured) Modifier.zooming(fit, ratio, zoom, onZoom) else Modifier),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (backdrop != null && !floating && !chatOnly) Ambient(backdrop, .38f, Modifier.matchParentSize())
                            // The bars beside the picture.
                            Spacer(Modifier.matchParentSize().then(wheel))
                            Box((if (chatOnly) Modifier.fillMaxSize().background(Panel)
                                // Otherwise the picture can go beyond the bars, so it gets the whole stage.
                                else if (fit != PictureFit.Fit || zoom.on) Modifier.fillMaxSize() else Modifier.aspectRatio(ratio)).clipToBounds()) {
                                video(Modifier.fillMaxSize().then(wheel).pointerInput(Unit) {
                                    detectTapGestures(onDoubleTap = { toggleFull() })
                                })
                                if (chatOnly) Spacer(Modifier.matchParentSize().background(Panel))
                                if (audioOnly) {
                                    Column(
                                        Modifier.fillMaxSize().background(Panel).padding(start = 32.dp),
                                        verticalArrangement = Arrangement.Center,
                                        horizontalAlignment = Alignment.Start,
                                    ) {
                                        Text(tr("Audio only"), color = Paper, style = ThystType.display)
                                        Text(if (playing) tr("Playing") else tr("Paused"), color = Accent, style = ThystType.body)
                                    }
                                }
                            }

                            // Over the whole stage instead of only the picture, so that it can also use the black bars.
                            if (floatingChatOpen) {
                                var overChat by remember { mutableStateOf(false) }
                                ChatOverlay(
                                    mode = background,
                                    burst = burst,
                                    placement = placement,
                                    fontScale = fontScale,
                                    timestamps = chatTimestamps,
                                    onChatLayout = onChatLayout,
                                    liveChatTitle = liveChatTitle,
                                    liveChat = if (liveChat != null) movableLiveChat else null,
                                    // The controls lie over the chat until the pointer is on it; then all of it can be used.
                                    modifier = Modifier.zIndex(if (overChat) 1f else 0f),
                                    wholePane = chatOnly,
                                    edge = if (fullscreen) 0.dp else 8.dp,
                                    pointerRests = fullscreen && !controlsShown,
                                    shade = chatShade,
                                    fades = chatFades,
                                    revealed = fullscreen && controlsShown,
                                    onPointer = { overChat = it },
                                    canDock = canDockChat,
                                    onDock = { show(ChatStyle.Docked) },
                                    close = { show(ChatStyle.Off) },
                                    appearance = appearance,
                                )
                            }

                            if (zoom.on && onZoom != null && pictured && (!floating || controlsShown)) TButton(
                                "${(zoom.scale * 100).roundToInt()}%", ButtonVariant.Secondary, Modifier.align(Alignment.TopStart).padding(10.dp),
                                trailingIcon = TIcon.Close, compact = true, description = tr("Stop zooming"),
                            ) { onZoom(PictureZoom()) }

                            if (showLevel) Row(
                                Modifier.align(Alignment.TopCenter).padding(top = 14.dp).clip(ThystShape.sm).background(Color(0xDE0E0D10)).padding(horizontal = 12.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                TIconGlyph(if (quiet) TIcon.VolumeMute else TIcon.VolumeHigh, Paper, size = 16.dp)
                                Text("$level%", color = Paper, style = ThystType.tabular)
                            }

                            // Auto-hiding translucent gradient overlay HUD in fullscreen & mini player
                            if (floating && controlsShown) {
                                if (!mini) {
                                    Column(
                                        Modifier
                                            .align(Alignment.BottomCenter)
                                            .fillMaxWidth()
                                            .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xCC0E0D10), Color(0xEB0E0D10))))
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
                                            .background(Color(0xDE0E0D10))
                                            .padding(horizontal = 6.dp, vertical = 4.dp)
                                            .onPreviewKeyEvent { moves++; false },
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        TIconButton(if (playing) TIcon.Pause else TIcon.Play, if (playing) tr("Pause") else tr("Play"), highlight = true, size = 30.dp, iconSize = 14.dp, shape = CircleShape, onClick = onPlayPause)
                                        TIconButton(if (quiet) TIcon.VolumeMute else TIcon.VolumeHigh, if (quiet) tr("Unmute stream") else tr("Mute stream"), size = 28.dp, iconSize = 14.dp, onClick = onMute)
                                        Text(status, Modifier.weight(1f).padding(horizontal = 6.dp), color = Muted, style = ThystType.caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        if (hasChat && !chatOnly) onMiniChat?.let {
                                            TIconButton(TIcon.Chat, if (miniChat) tr("Hide chat") else tr("Show chat"), active = miniChat, size = 28.dp, iconSize = 14.dp, onClick = it)
                                        }
                                        onAlwaysOnTop?.let {
                                            TIconButton(TIcon.Pin, if (alwaysOnTop) tr("Don’t keep on top") else tr("Keep on top"), active = alwaysOnTop, size = 28.dp, iconSize = 14.dp, onClick = it)
                                        }
                                        onMini?.let { TIconButton(TIcon.Fullscreen, tr("Leave mini player"), size = 28.dp, iconSize = 14.dp, onClick = it) }
                                    }
                                }
                            }
                        }

                        if (chatBelow) Box(Modifier.fillMaxWidth().weight(1f).background(look.page)) {
                            if (liveChat != null) movableLiveChat(Modifier.fillMaxSize().padding(horizontal = 6.dp)) else ChatFeed(burst, fontScale, chatTimestamps)
                        }

                        // Windowed mode: clean docked 2-row transport bar below the centered video (zero video obstruction, symmetric matte)
                        if (!floating) {
                            Column(
                                Modifier
                                    .fillMaxWidth()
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
                        DockedChatPane(
                            title = liveChatTitle ?: tr("Live chat"),
                            burst = burst,
                            fontScale = fontScale,
                            timestamps = chatTimestamps,
                            liveChat = if (liveChat != null) movableLiveChat else null,
                            footerText = chatFooterText,
                            onFloat = { show(background) },
                            onClose = { show(ChatStyle.Off) },
                            appearance = appearance,
                            modifier = Modifier.width(if (stageWidth >= 1320.dp) 316.dp else 276.dp).fillMaxHeight().padding(bottom = gap).sheet(),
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
    login: String,
    onInfo: (() -> Unit)?,
    headerActions: (@Composable RowScope.() -> Unit)?,
) {
    val look = LocalLook.current
    val hasStructured = !channelName.isNullOrBlank()
    Row(
        Modifier
            .fillMaxWidth()
            .height(if (hasStructured) 48.dp else 44.dp)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (onBack != null) {
            TIconButton(TIcon.Back, tr("Back to library"), size = 32.dp, iconSize = 17.dp, strokeWidth = 2.0f, onClick = onBack)
        }
        if (hasStructured) {
            val source = remember { MutableInteractionSource() }
            val hover by source.collectIsHoveredAsState()
            val headerRow: @Composable () -> Unit = {
                Row(
                    Modifier.then(
                        if (onInfo == null) Modifier else Modifier.clip(ThystShape.sm)
                            .background(if (hover) look.control.copy(alpha = .7f) else Color.Transparent)
                            .pointerHoverIcon(PointerIcon.Hand)
                            .clickable(source, null, role = Role.Button, onClickLabel = tr("About this channel"), onClick = onInfo),
                    ).padding(horizontal = 6.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    TChannelAvatar(channelName!!, size = 32.dp, login = login)
                    Column(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(channelName, color = Paper, style = ThystType.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            when {
                                isLive -> TLiveBadge()
                                !isVod && sourceName != null -> TMediaPill(sourceName)
                            }
                            if (wide && !mediaMeta.isNullOrBlank()) {
                                Text(mediaMeta.replace(" · ", "   "), color = Muted, style = ThystType.caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        if (!mediaTitle.isNullOrBlank()) {
                            Text(mediaTitle, color = Muted, style = ThystType.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (onInfo != null && wide) TIconGlyph(TIcon.Info, if (hover) look.text else look.quiet, size = 15.dp)
                }
            }
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (onInfo != null) THint(tr("About this channel"), below = true) { headerRow() }
                else headerRow()
            }
        } else {
            ThystLogo(size = 18.dp)
            if (wide && isLive) {
                TLiveBadge()
            } else if (wide && isVod) {
                TMediaPill("Video")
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
    appearance: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val look = LocalLook.current
    var adjusting by remember { mutableStateOf(false) }
    Column(modifier.background(look.page)) {
        Row(
            Modifier.fillMaxWidth().height(40.dp).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(title, Modifier.weight(1f), color = Paper, style = ThystType.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            LocalChatSearch.current?.let { TIconButton(TIcon.Search, tr("Find in this chat"), active = it.open, size = 28.dp, iconSize = 15.dp, tint = Muted, onClick = it.toggle) }
            if (appearance != null) AppearanceButton(adjusting, { adjusting = it }, 28.dp, Muted, appearance)
            TIconButton(TIcon.ChatFloat, tr("Float chat over video"), size = 28.dp, iconSize = 16.dp, strokeWidth = 2.0f, tint = Muted, onClick = onFloat)
            TIconButton(TIcon.Close, tr("Hide chat"), size = 28.dp, iconSize = 16.dp, strokeWidth = 2.0f, tint = Muted, onClick = onClose)
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (liveChat != null) liveChat(Modifier.fillMaxSize().padding(horizontal = 6.dp))
            else ChatFeed(burst, fontScale, timestamps)
            // Soft top gradient fade so scrolling messages never hard-clip mid-glyph
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(22.dp)
                    .align(Alignment.TopCenter)
                    .background(Brush.verticalGradient(listOf(look.page, look.page.copy(alpha = 0f)))),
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
            .semantics { contentDescription = tr("Stream volume, {0} percent", displayed) },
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
    previews: SeekPreviews? = null,
    chapterAt: (Long) -> String? = { null },
    highlights: ChatHighlights? = null,
) {
    val busy = highlights?.state?.collectAsState()?.value?.takeIf { !spoilerShield && onSeek != null && durationMillis > 0 && it.curve.size > 1 }
    // The curve needs room above the bar, and the times stay next to the bar.
    val extra = if (busy == null) 0.dp else 16.dp
    Row(
        Modifier.fillMaxWidth().height(32.dp + extra).padding(horizontal = 12.dp).padding(bottom = if (busy == null) 0.dp else 4.dp),
        verticalAlignment = if (busy == null) Alignment.CenterVertically else Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!spoilerShield && onSeek != null && durationMillis > 0) {
            var pending by remember { mutableStateOf<Float?>(null) }
            val current = (positionMillis.toDouble() / durationMillis).toFloat().coerceIn(0f, 1f)
            val displayedPosition = pending?.let { (it * durationMillis.toDouble()).roundToLong() }
                ?: positionMillis.coerceIn(0L, durationMillis)
            Text(timeLabel(displayedPosition), Modifier.height(24.dp).wrapContentHeight(), color = Paper, style = ThystType.tabular)
            var pointed by remember { mutableStateOf<Float?>(null) }
            Box(Modifier.weight(1f)) {
                TSlider(
                    value = pending ?: current,
                    onValueChange = { pending = it },
                    onValueChangeFinished = {
                        val target = pending
                        pending = null
                        if (target != null) onSeek((target * durationMillis.toDouble()).roundToLong())
                    },
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = tr("Video position") },
                    trackColor = Color.White.copy(alpha = 0.26f),
                    markers = chapterMarkers,
                    height = 24.dp + extra,
                    curve = busy?.curve.orEmpty(),
                    curveEnd = busy?.let { (it.lengthMillis.toDouble() / durationMillis).toFloat() } ?: 1f,
                    peaks = busy?.moments.orEmpty().map { (it.busiestMillis.toDouble() / durationMillis).toFloat() },
                    onHover = if (previews != null) ({ pointed = it }) else null,
                )
                if (previews != null) (pending ?: pointed)?.let { at ->
                    val millis = (at * durationMillis.toDouble()).roundToLong()
                    SeekPreview(previews, millis, at, chapterAt(millis))
                }
            }
            Text(timeLabel(durationMillis), Modifier.height(24.dp).wrapContentHeight(), color = Muted, style = ThystType.tabular)
        } else if (rewind != null) {
            rewind()
        } else {
            Spacer(Modifier.weight(1f))
        }
    }
}

@Composable
private fun ChapterPickerButton(currentChapter: String, chapters: List<Pair<String, Long>>, onChapter: (Long) -> Unit, modifier: Modifier = Modifier) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        TButton(
            label = currentChapter,
            variant = ButtonVariant.Ghost,
            trailingIcon = TIcon.ChevronDown,
            compact = true,
            description = tr("Chapter: {0}", currentChapter),
        ) { open = true }
        DropdownMenu(open, { open = false }) {
            Text(tr("Chapters"), Modifier.padding(horizontal = 12.dp, vertical = 6.dp), color = Muted, style = ThystType.caption)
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
        // Restrained ghost control so secondary transport actions don't form a pill wall
        TButton(
            label = speedLabel(speed),
            variant = ButtonVariant.Ghost,
            active = false,
            compact = true,
            description = tr("Playback speed, {0}", speedLabel(speed)),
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
    fit: PictureFit,
    onFit: ((PictureFit) -> Unit)?,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        if (qualityLabel != null || playbackMode != "Video") {
            TButton(
                label = if (playbackMode != "Video") tr(playbackMode) else qualityLabel!!,
                variant = ButtonVariant.Ghost,
                icon = TIcon.Settings,
                active = false,
                compact = true,
                description = tr("Playback settings"),
            ) { open = true }
        } else {
            TIconButton(TIcon.Settings, tr("Playback settings"), size = 30.dp, iconSize = 15.dp) { open = true }
        }
        DropdownMenu(open, { open = false }, Modifier.widthIn(min = 210.dp)) {
            if (onFit != null && playbackMode == "Video") {
                Text(tr("Picture"), Modifier.padding(horizontal = 12.dp, vertical = 6.dp), color = Muted, style = ThystType.caption)
                TSegmentedControl(PictureFit.entries, fit, { it.shown }, Modifier.padding(horizontal = 12.dp).fillMaxWidth(), compact = true, fillWidth = true, onSelect = onFit)
                Text(tr("Ctrl and the mouse wheel zoom in"), Modifier.padding(horizontal = 12.dp, vertical = 6.dp), color = Muted, style = ThystType.caption)
                HorizontalDivider()
            }
            settingsMenu?.invoke(this) { open = false }
            if (onPlaybackMode != null) {
                if (settingsMenu != null) HorizontalDivider()
                Text(tr("Playback mode"), Modifier.padding(horizontal = 12.dp, vertical = 6.dp), color = Muted, style = ThystType.caption)
                playbackChoices.forEach { option ->
                    if (!hasChat && option == "Chat only") return@forEach
                    DropdownMenuItem(
                        modifier = MenuRow,
                        text = { Text(tr(option), fontWeight = if (option == playbackMode) FontWeight.Bold else null) },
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
        // Restrained ghost control (never a competing filled/outlined box)
        TButton(
            label = if (active) mode.label else tr("Chat off"),
            variant = ButtonVariant.Ghost,
            icon = icon,
            active = false,
            compact = true,
            description = tr("Chat layout: {0}", mode.label),
        ) { open = true }
        DropdownMenu(open, { open = false }) {
            ChatStyle.entries.forEach { option ->
                if (option == ChatStyle.Docked && !canDock) return@forEach
                DropdownMenuItem(
                    text = {
                        val caption = when (option) {
                            ChatStyle.Docked -> tr("Docked sidebar")
                            ChatStyle.Shade -> tr("Floating · Shaded")
                            ChatStyle.Clear -> tr("Floating · Clear")
                            ChatStyle.Solid -> tr("Floating · Solid")
                            ChatStyle.Off -> tr("Hide chat")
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
        TIconButton(TIcon.More, tr("More playback options"), size = 30.dp, iconSize = 15.dp) { open = true }
        DropdownMenu(open, { open = false }) {
            onImportChat?.let { DropdownMenuItem({ Text(if (hasImportedChat) tr("Change chat replay…") else tr("Load chat replay…")) }, { open = false; it() }) }
            onRemoveImportedChat?.let { DropdownMenuItem({ Text(tr("Remove chat replay")) }, { open = false; it() }) }
            onDvrRewind?.let { DropdownMenuItem({ Text(tr("Rewind up to 30s")) }, { open = false; it() }) }
            onDvrLive?.let { DropdownMenuItem({ Text(tr("Go live")) }, { open = false; it() }) }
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
                variant = ButtonVariant.Ghost,
                icon = TIcon.Moon,
                active = false,
                compact = true,
                description = tr("Sleep timer: {0}", label),
            ) { choosing = true }
        } else {
            TIconButton(TIcon.Moon, tr("Sleep timer: off"), size = 32.dp, iconSize = 17.dp, strokeWidth = 2.0f) { choosing = true }
        }
        DropdownMenu(choosing, { choosing = false }) {
            if (label != null) DropdownMenuItem({ Text(tr("Turn off sleep timer")) }, { choosing = false; set(0) })
            for (minutes in SleepMinutes) DropdownMenuItem({ Text(tr("Pause in {0}", minutesLabel(minutes))) }, { choosing = false; set(minutes) })
            DropdownMenuItem({ Text(tr("Custom time…")) }, { choosing = false; typing = true })
        }
    }
    if (typing) {
        var text by remember { mutableStateOf("") }
        val minutes = text.toIntOrNull()?.takeIf { it in 1..LONGEST_SLEEP }
        fun done() { if (minutes != null) { typing = false; set(minutes) } }
        AlertDialog(
            { typing = false },
            confirmButton = { TextButton({ done() }, enabled = minutes != null) { Text(tr("Start")) } },
            dismissButton = { TextButton({ typing = false }) { Text(tr("Cancel")) } },
            title = { Text(tr("Sleep timer")) },
            text = {
                val focus = remember { FocusRequester() }
                LaunchedEffect(Unit) { focus.requestFocus() }
                OutlinedTextField(
                    text, { text = it.filter(Char::isDigit).take(4) },
                    Modifier.fillMaxWidth().focusRequester(focus).keepTyping()
                        .onPreviewKeyEvent { if (it.type == KeyEventType.KeyDown && (it.key == Key.Enter || it.key == Key.NumPadEnter)) { done(); true } else false },
                    label = { Text(tr("Minutes until it pauses")) }, singleLine = true, isError = text.isNotEmpty() && minutes == null,
                    supportingText = { Text(tr("Up to a day, {0} minutes", LONGEST_SLEEP)) },
                )
            },
        )
    }
}

private fun minutesLabel(minutes: Int) = when {
    minutes < 60 -> tr("{0} minutes", minutes)
    minutes % 60 == 0 -> if (minutes == 60) tr("1 hour") else tr("{0} hours", minutes / 60)
    else -> tr("{0} h {1} min", minutes / 60, minutes % 60)
}

internal fun timeLabel(millis: Long): String {
    val seconds = millis / 1_000L
    val remainder = (seconds % 60L).toString().padStart(2, '0')
    return if (seconds < 3_600L) "${seconds / 60L}:$remainder"
    else "${seconds / 3_600L}:${((seconds / 60L) % 60L).toString().padStart(2, '0')}:$remainder"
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
    modifier: Modifier = Modifier,
    wholePane: Boolean = false,
    /** Space kept free around the stage. */
    edge: Dp = 8.dp,
    /** The pointer hasn't moved for a while, so nothing but the messages should be seen. */
    pointerRests: Boolean = false,
    shade: Float = .72f,
    fades: Boolean = false,
    /** Faded messages come back, as the viewer is doing something. */
    revealed: Boolean = false,
    onPointer: (Boolean) -> Unit = {},
    canDock: Boolean = false,
    onDock: () -> Unit = {},
    close: () -> Unit,
    appearance: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val latestSave by rememberUpdatedState(onChatLayout)
    fun change(next: DesktopChatLayout) {
        if (placement.value != next) {
            placement.value = next
            latestSave?.invoke(next)
        }
    }
    fun resize(amount: Float) = change(placement.value.let { it.copy(scale = it.scale + amount).bounded() })

    BoxWithConstraints(modifier.fillMaxSize().padding(if (wholePane) 0.dp else edge)) {
        val density = LocalDensity.current
        val room = with(density) { Size(maxWidth.toPx(), maxHeight.toPx()) }
        val usual = with(density) { Size((maxWidth * .32f).coerceIn(242.dp, 354.dp).toPx(), (maxHeight * .74f).coerceIn(180.dp, 460.dp).toPx()) }
        val least = with(density) { Size(200.dp.toPx(), 120.dp.toPx()) }
        val now = placement.value
        val width = if (wholePane) room.width else (usual.width * now.scale * now.wide).coerceAtLeast(least.width).coerceAtMost(room.width)
        val height = if (wholePane) room.height else (usual.height * now.scale * now.tall).coerceAtLeast(least.height).coerceAtMost(room.height)
        val freeX = (room.width - width).coerceAtLeast(0f)
        val freeY = (room.height - height).coerceAtLeast(0f)
        val frame by rememberUpdatedState(ChatFrame(freeX * now.x, freeY * now.y, width, height))
        val free by rememberUpdatedState(Offset(freeX, freeY))
        val sizes by rememberUpdatedState(Triple(usual, room, least))

        var over by remember { mutableStateOf(false) }
        var dragging by remember { mutableStateOf(false) }
        var tabbedTo by remember { mutableStateOf(false) }
        var adjusting by remember { mutableStateOf(false) }
        // The pointer is on the panel instead of the chat while something is changed there.
        val barShown = !wholePane && (dragging || adjusting || tabbedTo || over && !pointerRests)
        val bar by animateFloatAsState(if (barShown) 1f else 0f, tween(140))
        val latestPointer by rememberUpdatedState(onPointer)
        LaunchedEffect(over, dragging, adjusting) { latestPointer(over || dragging || adjusting) }

        val fade = remember(fades, wholePane) { if (fades && !wholePane) ChatFade() else null }
        val surface by animateFloatAsState(if (fade?.empty == true && !barShown && !revealed) 0f else 1f, tween(500))
        val background = if (wholePane) Panel else when (mode) {
            ChatStyle.Clear, ChatStyle.Off -> Color.Transparent
            ChatStyle.Shade -> Ink.copy(alpha = shade.coerceIn(0f, 1f) * surface)
            ChatStyle.Solid, ChatStyle.Docked -> Ink.copy(alpha = surface)
        }
        val shape = if (wholePane) RectangleShape else ThystShape.lg
        Box(
            Modifier.offset {
                IntOffset(frame.left.roundToInt(), frame.top.roundToInt())
            }.size(with(density) { width.toDp() }, with(density) { height.toDp() })
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) when (awaitPointerEvent(PointerEventPass.Initial).type) {
                            PointerEventType.Exit -> over = false
                            else -> over = true
                        }
                    }
                }
                // Anywhere on the chat. Links, names and the message box still take their own clicks.
                .then(if (wholePane) Modifier else Modifier.pointerInput(placement) {
                    var before = placement.value
                    var way = Offset.Zero
                    try { detectDragGestures(
                        onDragStart = { before = placement.value; way = Offset.Zero; dragging = true },
                        onDragCancel = { placement.value = before; dragging = false },
                        onDragEnd = { dragging = false; if (before != placement.value) latestSave?.invoke(placement.value) },
                    ) { change, delta ->
                        change.consume()
                        // Measured from where the drag began, so that the chat stays under the pointer after reaching an edge.
                        way += delta
                        placement.value = before.moved(way, free.x, free.y)
                    } } finally { dragging = false }
                })
                .clip(shape).background(background)
                .then(if (!wholePane && bar > 0f) Modifier.border(1.dp, Color.White.copy(alpha = .24f * bar), shape) else Modifier),
        ) {
            // Votes at the top make room for the bar. The messages stay where they are, as they are laid out from the bottom.
            Column(Modifier.fillMaxSize().padding(top = if (wholePane) 0.dp else ChatBarHeight * bar)) {
                if (wholePane) Text(
                    liveChatTitle ?: "Test chat",
                    Modifier.padding(12.dp),
                    color = Accent,
                    style = ThystType.title,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    val ground = when {
                        wholePane || mode == ChatStyle.Solid || mode == ChatStyle.Docked -> ChatGround.Surface
                        mode == ChatStyle.Shade -> ChatGround.Shade
                        else -> ChatGround.Picture
                    }
                    if (liveChat != null) CompositionLocalProvider(LocalChatPlace provides ChatPlace(ground, wholePane || barShown, floats = !wholePane, fade = fade, revealed = revealed)) {
                        liveChat(Modifier.fillMaxSize().padding(horizontal = 6.dp))
                    } else ChatFeed(burst, fontScale, timestamps)
                }
            }
            if (!wholePane) {
                ChatBar(
                    title = liveChatTitle ?: "Test chat",
                    rate = if (liveChat == null && width >= with(density) { 270.dp.toPx() }) (if (burst) "50/s" else "2/s") else null,
                    canDock = canDock, onDock = onDock, onSmaller = { resize(-.1f) }, onLarger = { resize(.1f) }, close = close,
                    appearance = appearance, adjusting = adjusting, onAdjust = { adjusting = it },
                    // Slides in from outside, because what is only invisible would still take clicks.
                    modifier = Modifier.align(Alignment.TopCenter).offset { IntOffset(0, (-ChatBarHeight.toPx() * (1f - bar)).roundToInt()) }
                        .onFocusChanged { tabbedTo = it.hasFocus && !over },
                )
                // On the side towards the middle of the stage, where there is room to grow.
                var fromLeft by remember { mutableStateOf(true) }
                if (!dragging) fromLeft = now.x >= .5f
                ResizeGrip(fromLeft, Modifier.align(if (fromLeft) Alignment.BottomStart else Alignment.BottomEnd)
                    .offset { IntOffset(0, (16.dp.toPx() * (1f - bar)).roundToInt()) }.pointerInput(placement) {
                    var before = placement.value
                    var start = frame
                    var way = Offset.Zero
                    try { detectDragGestures(
                        onDragStart = { before = placement.value; start = frame; way = Offset.Zero; dragging = true },
                        onDragCancel = { placement.value = before; dragging = false },
                        onDragEnd = { dragging = false; if (before != placement.value) latestSave?.invoke(placement.value) },
                    ) { change, delta ->
                        change.consume()
                        way += delta
                        val (base, stage, smallest) = sizes
                        placement.value = start.resized(way, fromLeft, stage, smallest).layout(before, base, stage)
                    } } finally { dragging = false }
                })
            }
        }
    }
}

private val ChatBarHeight = 34.dp

/** Opens what can be changed about the chat while watching. */
@Composable
private fun AppearanceButton(open: Boolean, onOpen: (Boolean) -> Unit, size: Dp, tint: Color?, content: @Composable ColumnScope.() -> Unit) = Box {
    TIconButton(TIcon.TextSize, tr("Chat appearance"), active = open, size = size, iconSize = 15.dp, tint = tint) { onOpen(true) }
    DropdownMenu(open, { onOpen(false) }) {
        Column(Modifier.width(280.dp).padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}

/** What can be done with the floating chat. Only shows while the pointer is on the chat. */
@Composable
private fun ChatBar(
    title: String, rate: String?, canDock: Boolean, onDock: () -> Unit, onSmaller: () -> Unit, onLarger: () -> Unit, close: () -> Unit, modifier: Modifier,
    appearance: (@Composable ColumnScope.() -> Unit)?, adjusting: Boolean, onAdjust: (Boolean) -> Unit,
) {
    Row(
        modifier.fillMaxWidth().height(ChatBarHeight)
            .background(LocalLook.current.raised.copy(alpha = .94f))
            .semantics { contentDescription = tr("Drag to move chat") }
            .padding(start = 10.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, Modifier.weight(1f), color = Paper, style = ThystType.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        rate?.let { Text(it, Modifier.padding(end = 8.dp), color = Muted, style = ThystType.caption) }
        LocalChatSearch.current?.let { TIconButton(TIcon.Search, tr("Find in this chat"), active = it.open, size = 26.dp, iconSize = 13.dp, onClick = it.toggle) }
        if (appearance != null) AppearanceButton(adjusting, onAdjust, 26.dp, null, appearance)
        if (canDock) TIconButton(TIcon.ChatDock, tr("Dock chat beside video"), size = 26.dp, iconSize = 13.dp, onClick = onDock)
        TIconButton(TIcon.Minus, tr("Make chat smaller"), size = 26.dp, iconSize = 13.dp, onClick = onSmaller)
        TIconButton(TIcon.Plus, tr("Make chat larger"), size = 26.dp, iconSize = 13.dp, onClick = onLarger)
        TIconButton(TIcon.Close, tr("Hide chat"), size = 26.dp, iconSize = 13.dp, onClick = close)
    }
}

@Composable
private fun ResizeGrip(left: Boolean, modifier: Modifier) {
    val color = Muted.copy(alpha = 0.72f)
    Canvas(
        modifier.size(16.dp)
            .pointerHoverIcon(PointerIcon(java.awt.Cursor(if (left) java.awt.Cursor.SW_RESIZE_CURSOR else java.awt.Cursor.SE_RESIZE_CURSOR)))
            .semantics { contentDescription = tr("Drag to resize chat") },
    ) {
        for (step in 1..2) {
            val reach = step * 5.dp.toPx() + 1.dp.toPx()
            val inset = 3.dp.toPx()
            val x = if (left) inset else size.width - inset
            val along = if (left) reach else -reach
            drawLine(color, Offset(x, size.height - inset - reach), Offset(x + along, size.height - inset), 1.6.dp.toPx(), StrokeCap.Round)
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
                label = tr("Jump to latest"),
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
