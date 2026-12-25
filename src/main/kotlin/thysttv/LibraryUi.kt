package thysttv

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.sin

private val Night @Composable get() = LocalLook.current.page
private val Surface @Composable get() = LocalLook.current.card
private val Lilac @Composable get() = LocalLook.current.accent
private val White @Composable get() = LocalLook.current.text
private val Fog @Composable get() = LocalLook.current.quiet
private enum class LibraryFilter(val text: String) { All("All"), Live("Live"), Vod("Videos") }

/** Top-level non-browse pages rendered directly inside the Amethyst Stage shell. */
internal enum class ShellView { Browse, Downloads, Stats, Settings }

@Composable
internal fun LibraryUi(
    items: List<DemoItem>,
    bookmarks: Set<String>,
    resumePositions: Map<String, Long>,
    onOpen: (DemoItem, Boolean) -> Unit,
    onBookmark: (DemoItem) -> Unit,
    spoilerShield: Boolean = false,
    onSettings: (() -> Unit)? = null,
    onStats: (() -> Unit)? = null,
    onTwitch: (() -> Unit)? = null,
    twitchAccount: TwitchAccountState? = null,
    settings: DesktopSettings = DesktopSettings(spoilerShield = spoilerShield),
    onOpenFile: (() -> Unit)? = null,
    onOpenFeed: (() -> Unit)? = null,
    onChangeSettings: ((DesktopSettings) -> Unit)? = null,
    activeShellView: ShellView = ShellView.Browse,
    onSelectShellView: ((ShellView) -> Unit)? = null,
    shellViewContent: (@Composable (ShellView) -> Unit)? = null,
    alwaysOnTop: Boolean = false,
    onAlwaysOnTop: (() -> Unit)? = null,
) {
    var savedOnly by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(LibraryFilter.All) }
    val search = remember { FocusRequester() }
    val scroll = rememberScrollState()
    fun changePage(saved: Boolean) {
        savedOnly = saved
        filter = LibraryFilter.All
        query = ""
    }
    if (twitchAccount?.showingTwitch == true) {
        TwitchAccountUi(
            account = twitchAccount,
            settings = settings,
            links = onTwitch,
            preferences = onSettings,
            stats = onStats,
            openFile = onOpenFile,
            onSettings = onChangeSettings,
            activeShellView = activeShellView,
            onSelectShellView = onSelectShellView,
            shellViewContent = shellViewContent,
            alwaysOnTop = alwaysOnTop,
            onAlwaysOnTop = onAlwaysOnTop,
        )
        return
    }
    LaunchedEffect(query, savedOnly, filter) { scroll.scrollTo(0) }
    val visible = items.filter { item ->
        (!savedOnly || item.id in bookmarks) &&
            (filter == LibraryFilter.All || item.isVod == (filter == LibraryFilter.Vod)) &&
            listOf(item.title, item.channel, item.description).any { it.contains(query.trim(), ignoreCase = true) }
    }
    fun resumeAt(item: DemoItem): Long = resumePositions[item.id]?.takeIf {
        item.isVod && it > 0 && it < item.durationMillis
    } ?: 0L
    BoxWithConstraints(Modifier.fillMaxSize().background(Night).onPreviewKeyEvent {
        when {
            it.type != KeyEventType.KeyDown -> false
            it.isCtrlPressed && it.key == Key.F -> { search.requestFocus(); true }
            it.key == Key.Escape && query.isNotEmpty() -> { query = ""; true }
            else -> false
        }
    }) {
        val compact = maxWidth < 740.dp
        val gutter = if (compact) 16.dp else 32.dp
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().height(52.dp).padding(horizontal = gutter),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ThystLogo(size = 22.dp)
                Text("ThystTV", color = White, style = ThystType.heading)
                Spacer(Modifier.width(if (compact) 4.dp else 14.dp))
                TSegmentedControl(
                    options = listOf(false, true),
                    selected = savedOnly,
                    label = { if (it) "Saved" else "Previews" },
                    compact = true,
                    onSelect = { changePage(it) },
                )
                Spacer(Modifier.weight(1f))
                if (!compact) LibrarySearch(query, search) { query = it }
                if (alwaysOnTop && onAlwaysOnTop != null) {
                    THint(tr("Don’t keep on top"), below = true) {
                        TIconButton(TIcon.Pin, tr("Don’t keep on top"), active = true, size = 32.dp, iconSize = 16.dp, onClick = onAlwaysOnTop)
                    }
                }
                Row(
                    Modifier.padding(start = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(7.dp).background(LocalLook.current.good, CircleShape))
                    Text("Offline preview", color = Fog, style = ThystType.caption, maxLines = 1)
                }
            }
            if (compact) Box(Modifier.fillMaxWidth().padding(start = gutter, end = gutter, bottom = 8.dp)) {
                LibrarySearch(query, search) { query = it }
            }
            if (onSettings != null || onStats != null || onTwitch != null || twitchAccount != null || onOpenFile != null || onOpenFeed != null) {
                Row(
                    Modifier.fillMaxWidth().padding(start = gutter, end = gutter, bottom = 10.dp).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    twitchAccount?.let { account ->
                        TButton("Back to Twitch", ButtonVariant.Primary, icon = TIcon.Back, compact = true) { account.showingTwitch = true }
                    }
                    onOpenFile?.let { TButton("Open file", ButtonVariant.Subtle, icon = TIcon.Folder, compact = true, onClick = it) }
                    onOpenFeed?.let { TButton("Open live HLS", ButtonVariant.Subtle, icon = TIcon.Video, compact = true, onClick = it) }
                    onTwitch?.let { TButton("Saved links", ButtonVariant.Subtle, compact = true, onClick = it) }
                    onStats?.let { TButton("Stats", ButtonVariant.Subtle, icon = TIcon.Stats, compact = true, onClick = it) }
                    onSettings?.let { TButton("Settings", ButtonVariant.Subtle, icon = TIcon.Settings, compact = true, onClick = it) }
                    if (spoilerShield) Text("Spoiler Shield on", color = Lilac, style = ThystType.caption, modifier = Modifier.padding(start = 6.dp))
                }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(LocalLook.current.line))
            Column(
                Modifier.fillMaxSize().verticalScroll(scroll).padding(horizontal = gutter, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                if (!savedOnly && query.isBlank() && filter != LibraryFilter.Live) {
                    items.filter { resumeAt(it) > 0 }.forEach { item ->
                        val position = resumeAt(item)
                        Row(
                            Modifier.fillMaxWidth().clip(ThystShape.lg)
                                .background(LocalLook.current.card)
                                .padding(16.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Text("Continue watching", color = Lilac, style = ThystType.overline)
                                Text(item.title, color = White, style = ThystType.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (!spoilerShield) LibraryProgress(position, item.durationMillis)
                            }
                            TButton(if (spoilerShield) "Resume" else "Resume  ${clock(position)}", ButtonVariant.Primary, icon = TIcon.Play) {
                                onOpen(item, true)
                            }
                        }
                    }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        when {
                            query.isNotBlank() -> "Results"
                            savedOnly -> "Saved"
                            else -> "Offline previews"
                        },
                        Modifier.weight(1f),
                        color = White,
                        style = if (compact) ThystType.heading else ThystType.display,
                        maxLines = 1,
                    )
                    TSegmentedControl(
                        options = LibraryFilter.entries,
                        selected = filter,
                        label = { it.text },
                        compact = true,
                        onSelect = { filter = it },
                    )
                }
                if (visible.isEmpty()) {
                    val noBookmarks = savedOnly && items.none { it.id in bookmarks }
                    Column(
                        Modifier.fillMaxWidth().clip(ThystShape.lg).background(Surface).padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(if (noBookmarks) "No saved videos yet" else "Nothing matches these filters", color = White, style = ThystType.heading)
                        Text(
                            if (noBookmarks) "Use Save on any preview to find it here." else "Try a different title, channel or category.",
                            color = Fog, style = ThystType.body,
                        )
                        TButton(if (noBookmarks) "Explore previews" else "Clear filters", ButtonVariant.Primary) {
                            changePage(savedOnly && !noBookmarks)
                        }
                    }
                }
                val columns = if (compact) 1 else 2
                visible.chunked(columns).forEach { group ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                        group.forEach { item ->
                            Box(Modifier.weight(1f)) {
                                LibraryCard(
                                    item, item.id in bookmarks, resumeAt(item), spoilerShield,
                                    open = { resume -> onOpen(item, resume) },
                                    bookmark = { onBookmark(item) },
                                )
                            }
                        }
                        if (group.size < columns) Spacer(Modifier.weight(1f))
                    }
                }
                Text("Bundled videos and simulated chat. No Twitch account or network required.", color = Fog, style = ThystType.caption)
            }
        }
    }
}

/**
 * Text fields react to typed characters and leave the key press itself unused. Stop it here, so writing a
 * message cannot mute, pause or resize the player through the window's one-letter shortcuts.
 */
internal fun Modifier.keepTyping() = onKeyEvent {
    !it.isCtrlPressed && !it.isAltPressed && !it.isMetaPressed && it.key != Key.Escape && it.key != Key.F11 && it.key != Key.Tab
}

@Composable
private fun LibrarySearch(query: String, search: FocusRequester, change: (String) -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val look = LocalLook.current
    BasicTextField(
        value = query,
        onValueChange = { change(it.take(128)) },
        singleLine = true,
        textStyle = ThystType.body.copy(color = White),
        cursorBrush = SolidColor(Lilac),
        modifier = Modifier.widthIn(max = 270.dp).fillMaxWidth().height(34.dp).keepTyping()
            .focusRequester(search).onFocusChanged { focused = it.isFocused }
            .semantics { contentDescription = "Search title or channel" }
            .clip(ThystShape.sm).background(Surface)
            .border(1.dp, if (focused) Lilac else look.line, ThystShape.sm),
        decorationBox = { input ->
            Row(
                Modifier.fillMaxSize().padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TIconGlyph(TIcon.Search, Fog, size = 14.dp)
                Box(Modifier.weight(1f)) {
                    if (query.isEmpty()) Text("Search previews", color = Fog, style = ThystType.bodySmall)
                    input()
                }
                if (query.isNotEmpty()) {
                    TIconButton(TIcon.Close, "Clear", size = 22.dp, iconSize = 12.dp) { change("") }
                } else if (!focused) {
                    Text("Ctrl F", color = Fog, style = ThystType.caption)
                }
            }
        },
    )
}

/** Compatibility wrapper delegating to [TButton] with restrained hierarchy. */
@Composable
internal fun LibraryAction(label: String, active: Boolean, click: () -> Unit) {
    TButton(
        label = label,
        variant = if (active) ButtonVariant.Primary else ButtonVariant.Secondary,
        active = active,
        compact = true,
        onClick = click,
    )
}

private fun clock(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
}

@Composable
private fun LibraryProgress(position: Long, length: Long) {
    Box(Modifier.fillMaxWidth().height(3.dp).clip(ThystShape.pill).background(LocalLook.current.controlHover)) {
        Box(
            Modifier.fillMaxWidth((position.toFloat() / length.coerceAtLeast(1)).coerceIn(0f, 1f))
                .fillMaxHeight().background(Lilac),
        )
    }
}

@Composable
private fun LibraryCard(item: DemoItem, saved: Boolean, position: Long, spoilerShield: Boolean, open: (Boolean) -> Unit, bookmark: () -> Unit) {
    val look = LocalLook.current
    val interaction = remember { MutableInteractionSource() }
    val focus by interaction.collectIsFocusedAsState()
    val hover by interaction.collectIsHoveredAsState()
    Column(
        Modifier.fillMaxWidth().clip(ThystShape.md).background(if (hover) look.cardHover else Surface)
            .border(1.dp, when { focus -> White; hover -> Lilac.copy(alpha = 0.6f); else -> look.line }, ThystShape.md),
    ) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(16f / 9f)
                .pointerHoverIcon(PointerIcon.Hand)
                .clickable(
                    interactionSource = interaction, indication = null, role = Role.Button,
                    onClickLabel = if (position > 0) "Resume ${item.title}" else "Play ${item.title}",
                ) { open(position > 0) },
        ) {
            Poster(item.isVod)
            if (item.isVod) {
                TMediaPill(
                    if (spoilerShield) "VOD" else "VOD  ·  ${clock(item.durationMillis)}",
                    Modifier.align(Alignment.TopStart).padding(10.dp),
                )
            } else {
                TMediaPill("Live demo", live = true, modifier = Modifier.align(Alignment.TopStart).padding(10.dp))
            }
            val (disc, arrow) = (if (hover || focus) Lilac else look.scrim) to (if (hover || focus) look.onAccent else Color.White)
            Box(
                Modifier.align(Alignment.Center).size(if (focus || hover) 52.dp else 46.dp).clip(CircleShape).background(disc),
                contentAlignment = Alignment.Center,
            ) {
                TIconGlyph(TIcon.Play, arrow, size = 20.dp)
            }
            if (position > 0 && !spoilerShield) Box(Modifier.align(Alignment.BottomCenter)) {
                LibraryProgress(position, item.durationMillis)
            }
        }
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(item.channel, color = Lilac, style = ThystType.caption.copy(fontWeight = FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(item.title, color = White, style = ThystType.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(item.description, color = Fog, style = ThystType.bodySmall, maxLines = 2, minLines = 2, overflow = TextOverflow.Ellipsis)
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TButton(if (position > 0) "Resume" else "Play", ButtonVariant.Primary, icon = TIcon.Play, compact = true) { open(position > 0) }
                if (position > 0) TButton("Start over", ButtonVariant.Subtle, compact = true) { open(false) }
                TButton(if (saved) "Saved" else "Save", ButtonVariant.Subtle, icon = TIcon.Saved, active = saved, compact = true, onClick = bookmark)
            }
        }
    }
}

// These are original posters, not captured Twitch thumbnails.
@Composable
private fun Poster(vod: Boolean) {
    Canvas(Modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        if (vod) {
            drawRect(Brush.verticalGradient(listOf(Color(0xFF392773), Color(0xFFBA60AB), Color(0xFFF4A89A))))
            drawCircle(Color(0xFFFFD3AC), .28f * h, Offset(.72f * w, .49f * h))
            for (i in 0..15) {
                val y = h * (.51f + i * .019f)
                drawLine(Color(0x99BC60AB), Offset(.56f * w, y), Offset(.88f * w, y), h * (.004f + i * .00065f))
            }
            for (layer in 0..3) {
                val line = Path().apply {
                    moveTo(0f, h)
                    for (n in 0..80) {
                        val t = n / 80f
                        val y = (.53f + .115f * layer + .085f * sin(12f * t + layer) + .049f * sin(23f * t + layer * 7f))
                        lineTo(t * w, h * y)
                    }
                    lineTo(w, h); close()
                }
                drawPath(line, listOf(Color(0xFF8F4F99), Color(0xFF653D8A), Color(0xFF422F6C), Color(0xFF252349))[layer])
            }
        } else {
            drawRect(Brush.linearGradient(listOf(Color(0xFF143D59), Color(0xFF102C40), Color(0xFF24224C))))
            val colors = listOf(Color(0xFF73F9CE), Color(0xFF36CAB8), Color(0xFF429EC4), Color(0xFF7463D6))
            for (i in 0..108) {
                val t = i / 108f
                val wave = .1f + .64f * (.5f + .5f * sin(13f * t + .5f)) * (.56f + .44f * sin(68f * t))
                val x = w * t
                drawRoundRect(
                    colors[(t * 3.99f).toInt()],
                    Offset(x, (.5f - wave / 2f) * h),
                    Size(.0048f * w, wave * h),
                    androidx.compose.ui.geometry.CornerRadius(.004f * w),
                )
            }
        }
    }
}
