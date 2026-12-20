package thysttv

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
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
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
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
import androidx.compose.ui.semantics.selected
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
private val Capsule = RoundedCornerShape(50)
private enum class ChatStyle { Clear, Shade, Solid, Off }
private enum class Glyph { Back, Play, Pause, Replay, Sound, Quiet, Muted, Expand, Shrink, Close, Minus, Plus, Mini }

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
    video: @Composable (Modifier) -> Unit,
) {
    var mode by remember(chatLayoutKey, initialChatMode) {
        mutableStateOf(ChatStyle.entries.firstOrNull { it.name.equals(initialChatMode, true) } ?: ChatStyle.Shade)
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
    MaterialTheme(colorScheme = LocalLook.current.scheme) {
        // In fullscreen and the mini player the controls float over the video and hide once the mouse rests.
        var moves by remember { mutableIntStateOf(0) }
        BoxWithConstraints(Modifier.fillMaxSize().background(Ink).pointerInput(floating) {
            // A layout change can resend the pointer's position; only a real movement counts.
            var last = Offset.Unspecified
            if (floating) awaitPointerEventScope {
                while (true) {
                    val position = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull()?.position ?: continue
                    if (position != last) { last = position; moves++ }
                }
            }
        }) {
            val wide = maxWidth >= 720.dp
            val tall = maxHeight >= 560.dp
            var controlsShown by remember { mutableStateOf(true) }
            LaunchedEffect(moves, tabs, floating, playing) {
                controlsShown = true
                if (floating && playing) {
                    delay(3_000)
                    controlsShown = false
                }
            }
            val hideCursor = fullscreen && !controlsShown
            val controls: @Composable ColumnScope.() -> Unit = {
                if (!chatOnly && (onSeek != null || onToggleSpoilers != null || onSpeed != null || rewind != null)) {
                    VodActions(
                        positionMillis = positionMillis,
                        durationMillis = durationMillis,
                        onSeek = onSeek,
                        spoilerShield = spoilerShield,
                        onToggleSpoilers = onToggleSpoilers,
                        speed = speed,
                        onSpeed = onSpeed,
                        rewind = rewind,
                    )
                }
                if (onVolume != null || onPlaybackMode != null || (showSleepTimer && onSleepTimer != null)) {
                    key(chatLayoutKey) {
                        PlaybackTools(level, if (chatOnly) null else onVolume, playbackMode, onPlaybackMode,
                            sleepLabel, if (showSleepTimer) onSleepTimer else null, hasChat)
                    }
                }
                Row(
                    Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (fullscreen && onBack != null) {
                        IconAction(Glyph.Back, "Back to library", onClick = onBack)
                    }
                    if (!chatOnly) {
                        IconAction(if (playing) Glyph.Pause else Glyph.Play, if (playing) "Pause" else "Play",
                            highlight = true, onClick = onPlayPause)
                        IconAction(Glyph.Replay, "Restart playback", onClick = onRestart)
                        IconAction(when {
                            quiet -> Glyph.Muted
                            level < 50 -> Glyph.Quiet
                            else -> Glyph.Sound
                        }, if (quiet) "Unmute stream" else "Mute stream", onClick = onMute)
                    }
                    if (fullscreen && wide) {
                        Text(status, Modifier.weight(1f).padding(horizontal = 10.dp), color = Muted, fontSize = 12.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    } else Spacer(Modifier.weight(1f))
                    if (onEnableLiveChat != null && liveChat == null && localFile) {
                        Choice("Show ${liveChatTitle ?: "live chat"}", false) {
                            if (mode == ChatStyle.Off) mode = ChatStyle.Shade
                            onEnableLiveChat()
                        }
                    } else if (!hasChat && wide && !fullscreen) {
                        Text("Space  Play / pause     J / L  Skip 10s     F  Fullscreen     I  Mini player", color = Muted, fontSize = 12.sp)
                    }
                    if (wide && !chatOnly && hasChat) {
                        Text("Chat", Modifier.padding(end = 6.dp), color = Muted, fontSize = 13.sp)
                        ModePicker(mode) { mode = it }
                        Spacer(Modifier.width(6.dp))
                    }
                    if (showDemo) Choice("Burst 50/s", burst && (chatOnly || mode != ChatStyle.Off)) {
                        if (!chatOnly && mode == ChatStyle.Off) {
                            mode = ChatStyle.Shade
                            burst = true
                        } else burst = !burst
                    }
                    onMini?.let { IconAction(Glyph.Mini, "Mini player", onClick = it) }
                    IconAction(if (fullscreen) Glyph.Shrink else Glyph.Expand,
                        if (fullscreen) "Exit fullscreen" else "Fullscreen", onClick = onFullscreen)
                }
                if (extraControls != null) {
                    // With a mouse, buttons outside the window are hard to find. Only a low window scrolls, to leave room for the video.
                    val place = Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, bottom = 8.dp)
                    if (tall) FlowRow(place, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { extraControls() }
                    else Row(place.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
                        content = extraControls)
                }
                if (onImportChat != null || onRemoveImportedChat != null || onDvrRewind != null || onDvrLive != null) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp).horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        onImportChat?.let { importChat ->
                            Choice(if (onRemoveImportedChat != null) "Change replay" else "Load chat replay", false) {
                                if (mode == ChatStyle.Off) mode = ChatStyle.Shade
                                importChat()
                            }
                        }
                        onRemoveImportedChat?.let { Choice("Remove replay", false, click = it) }
                        onDvrRewind?.let { Choice("Rewind up to 30s", false, click = it) }
                        onDvrLive?.let { Choice("Go live", false, click = it) }
                    }
                }
                if (!wide && !chatOnly && hasChat) {
                    Box(Modifier.fillMaxWidth().padding(bottom = 8.dp), contentAlignment = Alignment.Center) {
                        ModePicker(mode) { mode = it }
                    }
                }
            }
            Column(Modifier.fillMaxSize().then(if (hideCursor) Modifier.pointerHoverIcon(BlankCursor) else Modifier)) {
                if (!floating) {
                    Row(
                        Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (onBack != null) {
                            IconAction(Glyph.Back, "Back to library", onClick = onBack)
                            Spacer(Modifier.width(6.dp))
                        }
                        val (mark, dot) = Accent to Paper
                        Canvas(Modifier.size(20.dp)) {
                            val s = size.width
                            drawLine(mark, Offset(s * .12f, s * .23f), Offset(s * .90f, s * .23f), s * .2f)
                            drawLine(mark, Offset(s * .57f, s * .20f), Offset(s * .33f, s * .93f), s * .2f)
                            drawCircle(dot, s * .11f, Offset(s * .78f, s * .78f))
                        }
                        Text("ThystTV", Modifier.padding(start = 7.dp), color = Paper, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        if (wide) {
                            Text(sourceName ?: if (localFile) "LOCAL FILE" else "LOCAL PREVIEW", Modifier.padding(start = 18.dp), color = Accent, fontSize = 10.sp,
                                fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                        }
                        Text(status, Modifier.weight(1f).padding(start = 18.dp), color = Muted, fontSize = 12.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (wide) Text(sourceLabel, color = Paper, fontSize = 12.sp)
                    }
                }
                Box(
                    Modifier.fillMaxWidth().weight(1f).background(Color.Black),
                    contentAlignment = Alignment.Center,
                ) {
                    // Keep the native rendering surface mounted through track switches. Main
                    // disables decoding for non-video modes; these opaque panels hide stale frames.
                    Box((if (chatOnly) Modifier.fillMaxSize().background(Panel) else Modifier.aspectRatio(ratio)).clipToBounds()) {
                        video(Modifier.fillMaxSize().pointerInput(Unit) {
                            detectTapGestures(onDoubleTap = { toggleFull() })
                        })
                        if (chatOnly) Spacer(Modifier.matchParentSize().background(Panel))
                        if (audioOnly) {
                            Column(Modifier.fillMaxSize().background(Panel).padding(start = 32.dp),
                                verticalArrangement = Arrangement.Center) {
                                Text("Audio only", color = Paper, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                                Text(if (playing) "Playing" else "Paused", color = Accent, fontSize = 14.sp)
                            }
                        }
                        // Single chat composition across Video, Audio only, and Chat only.
                        if (hasChat && (chatOnly || !mini && mode != ChatStyle.Off)) {
                            ChatOverlay(mode, burst, placement, fontScale, chatTimestamps, onChatLayout,
                                liveChatTitle, liveChat, wholePane = chatOnly) {
                                mode = ChatStyle.Off
                            }
                        }
                    }
                }
                if (!floating) controls()
            }
            if (floating && controlsShown) {
                // They also stay while they are used from the keyboard.
                Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Ink.copy(alpha = .88f)).onPreviewKeyEvent { moves++; false }) {
                    if (!mini) controls()
                    else Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        IconAction(if (playing) Glyph.Pause else Glyph.Play, if (playing) "Pause" else "Play", highlight = true, onClick = onPlayPause)
                        IconAction(if (quiet) Glyph.Muted else Glyph.Sound, if (quiet) "Unmute stream" else "Mute stream", onClick = onMute)
                        Text(status, Modifier.weight(1f).padding(horizontal = 6.dp), color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        onMini?.let { IconAction(Glyph.Expand, "Leave mini player", onClick = it) }
                    }
                }
            }
        }
    }
}

private val BlankCursor = PointerIcon(java.awt.Toolkit.getDefaultToolkit().let { kit ->
    if (java.awt.GraphicsEnvironment.isHeadless()) java.awt.Cursor(java.awt.Cursor.DEFAULT_CURSOR)
    else kit.createCustomCursor(java.awt.image.BufferedImage(16, 16, java.awt.image.BufferedImage.TYPE_INT_ARGB), java.awt.Point(), "hidden")
})

@Composable
private fun PlaybackTools(
    level: Int,
    onVolume: ((Int) -> Unit)?,
    playbackMode: String,
    onPlaybackMode: ((String) -> Unit)?,
    sleepLabel: String?,
    onSleepTimer: ((Int) -> Unit)?,
    hasChat: Boolean,
) {
    BoxWithConstraints(Modifier.fillMaxWidth().background(Ink)) {
        // On narrow layouts put the choices first so the way out of Chat only stays visible.
        val compact = maxWidth < 680.dp
        Row(
            Modifier.fillMaxWidth().height(48.dp)
                .then(if (compact) Modifier.horizontalScroll(rememberScrollState()) else Modifier)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (onPlaybackMode != null) {
                Row(Modifier.clip(Capsule).background(Panel).padding(3.dp)) {
                    playbackChoices.forEach { option ->
                        if (!hasChat && option == "Chat only") return@forEach
                        Choice(option, playbackMode == option, "Playback: $option") { onPlaybackMode(option) }
                    }
                }
            }
            if (!compact) Spacer(Modifier.weight(1f))
            if (onVolume != null) {
                // Hold the preview separately. Do not send 100 backend commands per drag.
                var pending by remember { mutableStateOf<Int?>(null) }
                val displayed = pending ?: level
                Slider(
                    value = displayed.toFloat(),
                    valueRange = 0f..100f,
                    steps = 99,
                    colors = SliderDefaults.colors(activeTickColor = Color.Transparent, inactiveTickColor = Color.Transparent),
                    onValueChange = { pending = it.roundToInt().coerceIn(0, 100) },
                    onValueChangeFinished = {
                        val target = pending
                        pending = null
                        if (target != null && target != level) onVolume(target)
                    },
                    modifier = Modifier.width(if (compact) 112.dp else 148.dp)
                        .semantics { contentDescription = "Stream volume, $displayed percent" },
                )
                Text("$displayed%", Modifier.width(42.dp), color = Paper, fontSize = 13.sp, maxLines = 1)
            }
            if (onSleepTimer != null) SleepTimer(sleepLabel, onSleepTimer)
        }
    }
}

@Composable
private fun VodActions(
    positionMillis: Long,
    durationMillis: Long,
    onSeek: ((Long) -> Unit)?,
    spoilerShield: Boolean,
    onToggleSpoilers: (() -> Unit)?,
    speed: Float,
    onSpeed: ((Float) -> Unit)?,
    rewind: (@Composable RowScope.() -> Unit)?,
) {
    Row(
        Modifier.fillMaxWidth().height(40.dp).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!spoilerShield && onSeek != null && durationMillis > 0) {
            // While dragging, draw the proposed value without flooding the player with seeks.
            var pending by remember { mutableStateOf<Float?>(null) }
            val current = (positionMillis.toDouble() / durationMillis).toFloat().coerceIn(0f, 1f)
            val displayedPosition = pending?.let { (it * durationMillis.toDouble()).roundToLong() }
                ?: positionMillis.coerceIn(0L, durationMillis)
            Text(timeLabel(displayedPosition), color = Paper, fontSize = 12.sp)
            Slider(
                value = pending ?: current,
                onValueChange = { pending = it },
                onValueChangeFinished = {
                    val target = pending
                    pending = null
                    if (target != null) onSeek((target * durationMillis.toDouble()).roundToLong())
                },
                modifier = Modifier.weight(1f).semantics { contentDescription = "Video position" },
            )
            Text(timeLabel(durationMillis), color = Muted, fontSize = 12.sp)
        } else if (rewind != null) rewind()
        else Spacer(Modifier.weight(1f))
        if (onSpeed != null) {
            var choosing by remember { mutableStateOf(false) }
            Box {
                Choice(speedLabel(speed), speed != 1f, "Playback speed, ${speedLabel(speed)}") { choosing = true }
                DropdownMenu(choosing, { choosing = false }) {
                    for (option in PlaybackSpeeds) DropdownMenuItem({ Text(speedLabel(option), fontWeight = if (option == speed) FontWeight.Bold else null) },
                        { choosing = false; onSpeed(option) })
                }
            }
        }
        if (onToggleSpoilers != null) {
            Choice("Shield", spoilerShield, "Spoiler Shield", click = onToggleSpoilers)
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
    Box {
        Choice(label ?: "Sleep", !label.isNullOrBlank(), "Sleep timer: ${label ?: "off"}") { choosing = true }
        DropdownMenu(choosing, { choosing = false }) {
            if (label != null) DropdownMenuItem({ Text("Turn off") }, { choosing = false; set(0) })
            for (minutes in SleepMinutes) DropdownMenuItem({ Text("Pause in ${minutesLabel(minutes)}") }, { choosing = false; set(minutes) })
            DropdownMenuItem({ Text("Another time…") }, { choosing = false; typing = true })
        }
    }
    if (typing) {
        var text by remember { mutableStateOf("") }
        val minutes = text.toIntOrNull()?.takeIf { it in 1..LONGEST_SLEEP }
        fun done() { if (minutes != null) { typing = false; set(minutes) } }
        AlertDialog({ typing = false }, confirmButton = { TextButton({ done() }, enabled = minutes != null) { Text("Start") } },
            dismissButton = { TextButton({ typing = false }) { Text("Cancel") } },
            title = { Text("Sleep timer") },
            text = {
                val focus = remember { FocusRequester() }
                LaunchedEffect(Unit) { focus.requestFocus() }
                OutlinedTextField(text, { text = it.filter(Char::isDigit).take(4) }, Modifier.fillMaxWidth().focusRequester(focus).keepTyping()
                    .onPreviewKeyEvent { if (it.type == KeyEventType.KeyDown && (it.key == Key.Enter || it.key == Key.NumPadEnter)) { done(); true } else false },
                    label = { Text("Minutes until it pauses") }, singleLine = true, isError = text.isNotEmpty() && minutes == null,
                    supportingText = { Text("Up to a day, $LONGEST_SLEEP minutes") })
            })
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

@Composable
private fun ModePicker(mode: ChatStyle, change: (ChatStyle) -> Unit) {
    Row(Modifier.clip(Capsule).background(Panel).padding(3.dp)) {
        ChatStyle.entries.forEach { option ->
            Choice(option.name, mode == option) { change(option) }
        }
    }
}

@Composable
internal fun Choice(label: String, active: Boolean, description: String? = null, click: () -> Unit) {
    Box(
        Modifier.clip(Capsule).background(if (active) Accent else Panel)
            .semantics {
                selected = active
                if (description != null) contentDescription = description
            }
            .pointerHoverIcon(PointerIcon.Hand)
            .clickable(role = Role.Button, onClick = click)
            .padding(horizontal = 11.dp, vertical = 7.dp),
    ) {
        Text(label, color = if (active) Ink else Paper, fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
private fun IconAction(glyph: Glyph, label: String, highlight: Boolean = false, onClick: () -> Unit) {
    val tint = if (highlight) Ink else Paper
    Box(
        Modifier.size(38.dp).clip(CircleShape).background(if (highlight) Accent else Color.Transparent)
            .semantics { contentDescription = label }.pointerHoverIcon(PointerIcon.Hand)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(19.dp)) {
            val s = size.width / 20f
            fun line(x: Float, y: Float, x2: Float, y2: Float, width: Float = 1.8f) {
                drawLine(tint, Offset(x*s, y*s), Offset(x2*s, y2*s), width*s, StrokeCap.Round)
            }
            when (glyph) {
                Glyph.Back -> {
                    line(4f, 10f, 16f, 10f)
                    line(4f, 10f, 10f, 4f)
                    line(4f, 10f, 10f, 16f)
                }
                Glyph.Play -> drawPath(Path().apply {
                    moveTo(5*s, 2*s); lineTo(18*s, 10*s); lineTo(5*s, 18*s); close()
                }, tint)
                Glyph.Pause -> { line(7f, 4f, 7f, 16f, 3f); line(13f, 4f, 13f, 16f, 3f) }
                Glyph.Replay -> {
                    drawArc(tint, -130f, 310f, false, Offset(3*s, 3*s), Size(14*s, 14*s),
                        style = Stroke(1.8f*s, cap = StrokeCap.Round))
                    line(5.5f, 0.9f, 5.5f, 5.5f); line(5.5f, 5.5f, 10f, 5.5f)
                }
                Glyph.Sound, Glyph.Quiet, Glyph.Muted -> {
                    drawPath(Path().apply {
                        moveTo(s, 7*s); lineTo(5*s, 7*s); lineTo(10*s, 3*s)
                        lineTo(10*s, 17*s); lineTo(5*s, 13*s); lineTo(s, 13*s); close()
                    }, tint)
                    if (glyph == Glyph.Muted) {
                        line(14f, 8f, 18f, 12f); line(14f, 12f, 18f, 8f)
                    } else for (r in (if (glyph == Glyph.Quiet) listOf(5f) else listOf(5f, 8f))) {
                        drawArc(tint, -42f, 84f, false, Offset((10-r)*s, (10-r)*s),
                            Size(2*r*s, 2*r*s), style = Stroke(1.7f*s, cap = StrokeCap.Round))
                    }
                }
                Glyph.Expand, Glyph.Shrink -> {
                    val a = if (glyph == Glyph.Expand) 2f else 7f
                    val b = 9f - a
                    for (x in listOf(a, 20f-a)) for (y in listOf(a, 20f-a)) {
                        line(x, y, if (x == a) b else 20f-b, y)
                        line(x, y, x, if (y == a) b else 20f-b)
                    }
                }
                Glyph.Minus, Glyph.Plus -> {
                    line(4f, 10f, 16f, 10f)
                    if (glyph == Glyph.Plus) line(10f, 4f, 10f, 16f)
                }
                Glyph.Mini -> {
                    line(2f, 4f, 18f, 4f); line(2f, 4f, 2f, 16f); line(2f, 16f, 8f, 16f); line(18f, 4f, 18f, 8f)
                    drawRect(tint, Offset(10.5f*s, 10.5f*s), Size(8.5f*s, 6.5f*s))
                }
                Glyph.Close -> { line(5f, 5f, 15f, 15f); line(5f, 15f, 15f, 5f) }
            }
        }
    }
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
        val shape = RoundedCornerShape(14.dp)
        val background = if (wholePane) Panel else when (mode) {
            ChatStyle.Clear, ChatStyle.Off -> Color.Transparent
            ChatStyle.Shade -> Ink.copy(alpha = .77f)
            ChatStyle.Solid -> Ink
        }
        Column(
            Modifier.offset {
                val p = placement.value
                IntOffset((dx*p.x).roundToInt(), (dy*p.y).roundToInt())
            }.size(w, h).clip(shape).background(background)
                .border(1.dp, Color.White.copy(alpha = if (mode == ChatStyle.Clear) 0f else .14f), shape),
        ) {
            if (wholePane) {
                Text(liveChatTitle ?: "Test chat", Modifier.padding(12.dp), color = Accent,
                    fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            } else Row(
                Modifier.fillMaxWidth().height(41.dp).background(Color.Black.copy(alpha = .48f)),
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
                    Canvas(Modifier.size(12.dp, 16.dp)) {
                        for (x in 0..1) for (y in 0..2) drawCircle(
                            grip, 1.2.dp.toPx(), Offset(size.width*(.20f+x*.44f), size.height*(.2f+y*.30f))
                        )
                    }
                    Text(liveChatTitle ?: "Test chat", Modifier.padding(start = 7.dp), color = Paper, fontSize = 13.sp,
                        fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (liveChat == null && w >= 270.dp) Text(if (burst) "50/s" else "2/s", Modifier.padding(start = 8.dp), color = Accent, fontSize = 12.sp)
                }
                IconAction(Glyph.Minus, "Make chat smaller") { resize(-.1f) }
                IconAction(Glyph.Plus, "Make chat larger") { resize(.1f) }
                IconAction(Glyph.Close, "Hide chat", onClick = close)
            }
            if (liveChat != null) liveChat(Modifier.fillMaxSize())
            else ChatFeed(burst, fontScale, timestamps)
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
        // Catch up after a slow frame without computing arrivals we can no longer display.
        var next = maxOf(latestId + 1, id - Capacity + 1)
        while (next <= id) {
            pending[(next % Capacity).toInt()] = latestEpochMillis - (id - next) * periodMillis
            next++
        }
        latestId = id
    }

    fun publish(): Long {
        // Copy only new entries. Normally this loop touches one slot, not the whole feed.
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
    // Monotonic elapsed time keeps arrivals in order even if the system wall clock adjusts.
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
    // A single draw-only clock drives all visible vector emotes, not a decoder per row.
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
            contentPadding = PaddingValues(horizontal = 13.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.Bottom),
        ) {
            // Index keys are deliberate: at the live edge we want the first visible slot to
            // show the newest message, not to preserve the previous message's scroll anchor.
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
                        Canvas(Modifier.padding(start = 6.dp).size(18.dp * fontScale)) {
                            val r = size.width * .42f
                            val c = Offset(center.x, center.y + phase.floatValue * r * .16f)
                            drawCircle(Color(0xFFFFDA74), r, c)
                            for (d in listOf(-1f, 1f)) {
                                drawCircle(face, r * .115f, Offset(c.x + d * r * .34f, c.y - r * .20f))
                            }
                            drawArc(face, 0f, 180f, false, Offset(c.x - r * .42f, c.y - r * .13f),
                                Size(r * .84f, r * .74f), style = Stroke(r * .14f))
                        }
                    }
                }
            }
        }
        if (away) {
            Box(Modifier.align(Alignment.BottomCenter).padding(8.dp)) {
                Choice("Jump to latest", true) {
                    newest = timeline.publish()
                    list.requestScrollToItem(0)
                }
            }
        }
    }
}
