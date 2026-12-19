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
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.sin

private val Night @Composable get() = LocalLook.current.page
private val Surface @Composable get() = LocalLook.current.card
private val Lilac @Composable get() = LocalLook.current.accent
private val White @Composable get() = LocalLook.current.text
private val Fog @Composable get() = LocalLook.current.quiet
private enum class LibraryFilter(val text: String) { All("All"), Live("Live"), Vod("Videos") }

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
        TwitchAccountUi(twitchAccount, settings, onTwitch, onSettings, onStats, onOpenFile, onChangeSettings)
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
        val gutter = if (compact) 18.dp else 36.dp
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = gutter, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val (mark, dot) = Lilac to White
                Canvas(Modifier.size(24.dp)) {
                    val s = size.width
                    drawLine(mark, Offset(s*.12f, s*.23f), Offset(s*.90f, s*.23f), s*.2f)
                    drawLine(mark, Offset(s*.57f, s*.20f), Offset(s*.33f, s*.93f), s*.2f)
                    drawCircle(dot, s*.11f, Offset(s*.78f, s*.78f))
                }
                Text("ThystTV", color = White, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(if (compact) 2.dp else 22.dp))
                LibraryAction("Home", !savedOnly) { changePage(false) }
                LibraryAction("Saved", savedOnly) { changePage(true) }
                Spacer(Modifier.weight(1f))
                if (!compact) LibrarySearch(query, search) { query = it }
                Row(
                    Modifier.padding(start = 4.dp), horizontalArrangement = Arrangement.spacedBy(7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(7.dp).background(LocalLook.current.good, CircleShape))
                    Text("Offline preview", color = Fog, fontSize = 12.sp, maxLines = 1)
                }
            }
            if (compact) Box(Modifier.fillMaxWidth().padding(start = gutter, end = gutter, bottom = 10.dp)) {
                LibrarySearch(query, search) { query = it }
            }
            if (onSettings != null || onStats != null || onTwitch != null || twitchAccount != null || onOpenFile != null || onOpenFeed != null) {
                Row(Modifier.fillMaxWidth().padding(start = gutter, end = gutter, bottom = 10.dp).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    twitchAccount?.let { account ->
                        LibraryAction("Twitch", true) { account.showingTwitch = true }
                    }
                    onOpenFile?.let { LibraryAction("Open file", false, it) }
                    onOpenFeed?.let { LibraryAction("Open live HLS", false, it) }
                    onTwitch?.let { LibraryAction("Twitch links", false, it) }
                    onStats?.let { LibraryAction("Stats", false, it) }
                    onSettings?.let { LibraryAction("Settings", false, it) }
                    if (spoilerShield) Text("Spoiler Shield on", Modifier.align(Alignment.CenterVertically),
                        color = Lilac, fontSize = 12.sp)
                }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(LocalLook.current.line))
            Column(
                Modifier.fillMaxSize().verticalScroll(scroll).padding(horizontal = gutter, vertical = 22.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                if (!savedOnly && query.isBlank() && filter != LibraryFilter.Live) {
                    items.filter { resumeAt(it) > 0 }.forEach { item ->
                        val position = resumeAt(item)
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                                .background(LocalLook.current.highlight).padding(16.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Text("CONTINUE WATCHING", color = Lilac, fontSize = 10.sp, letterSpacing = 1.sp,
                                    fontWeight = FontWeight.Bold)
                                Text(item.title, color = White, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (!spoilerShield) LibraryProgress(position, item.durationMillis)
                            }
                            LibraryAction(if (spoilerShield) "Resume" else "Resume  ${clock(position)}", true) { onOpen(item, true) }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(when {
                        query.isNotBlank() -> "Results"
                        savedOnly -> "Saved"
                        else -> "Popular"
                    }, Modifier.weight(1f), color = White, fontWeight = FontWeight.Bold,
                        fontSize = if (compact) 23.sp else 28.sp, maxLines = 1)
                    LibraryFilter.entries.forEach { option ->
                        LibraryAction(option.text, filter == option) { filter = option }
                    }
                }
                if (visible.isEmpty()) {
                    val noBookmarks = savedOnly && items.none { it.id in bookmarks }
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Surface).padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(if (noBookmarks) "No saved videos yet" else "Nothing matches these filters",
                            color = White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                        Text(if (noBookmarks) "Use Save on any preview to find it here." else
                            "Try a different title, channel or category.", color = Fog, fontSize = 14.sp)
                        LibraryAction(if (noBookmarks) "Explore previews" else "Clear filters", true) {
                            changePage(savedOnly && !noBookmarks)
                        }
                    }
                }
                val columns = if (compact) 1 else 2
                visible.chunked(columns).forEach { group ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                        group.forEach { item ->
                            Box(Modifier.weight(1f)) {
                                LibraryCard(item, item.id in bookmarks, resumeAt(item), spoilerShield,
                                    open = { resume -> onOpen(item, resume) }, bookmark = { onBookmark(item) })
                            }
                        }
                        if (group.size < columns) Spacer(Modifier.weight(1f))
                    }
                }
                Text("Bundled videos and simulated chat. No Twitch account or network required.",
                    color = Fog, fontSize = 12.sp)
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
    val shape = RoundedCornerShape(10.dp)
    BasicTextField(
        value = query, onValueChange = { change(it.take(128)) }, singleLine = true,
        textStyle = TextStyle(color = White, fontSize = 14.sp), cursorBrush = SolidColor(Lilac),
        modifier = Modifier.widthIn(max = 280.dp).fillMaxWidth().height(38.dp).keepTyping()
            .focusRequester(search).onFocusChanged { focused = it.isFocused }
            .semantics { contentDescription = "Search title or channel" }
            .clip(shape).background(Surface)
            .border(1.dp, if (focused) Lilac else LocalLook.current.outline, shape),
        decorationBox = { input ->
            Row(Modifier.fillMaxSize().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                val glass = Fog
                Canvas(Modifier.size(15.dp)) {
                    val s = size.width
                    drawCircle(glass, .32f*s, Offset(.38f*s, .38f*s), style = androidx.compose.ui.graphics.drawscope.Stroke(.1f*s))
                    drawLine(glass, Offset(.62f*s, .62f*s), Offset(.94f*s, .94f*s), .1f*s, StrokeCap.Round)
                }
                Box(Modifier.weight(1f)) {
                    if (query.isEmpty()) Text("Search previews", color = Fog, fontSize = 14.sp)
                    input()
                }
                if (query.isNotEmpty()) {
                    Text("Clear", Modifier.clickable(role = Role.Button) { change("") }.padding(4.dp),
                        color = Lilac, fontSize = 12.sp)
                } else if (!focused) Text("Ctrl F", color = Fog, fontSize = 11.sp)
            }
        },
    )
}

@Composable
internal fun LibraryAction(label: String, active: Boolean, click: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val focus by source.collectIsFocusedAsState()
    val hover by source.collectIsHoveredAsState()
    val shape = RoundedCornerShape(9.dp)
    Box(
        Modifier.clip(shape)
            .background(if (active) Lilac else if (hover || focus) LocalLook.current.controlHover else LocalLook.current.control)
            .border(2.dp, if (focus) White else Color.Transparent, shape)
            .pointerHoverIcon(PointerIcon.Hand)
            .clickable(interactionSource = source, indication = null, role = Role.Button, onClick = click)
            .padding(horizontal = 13.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = if (active) LocalLook.current.onAccent else White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

private fun clock(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
}

@Composable
private fun LibraryProgress(position: Long, length: Long) {
    Box(Modifier.fillMaxWidth().height(3.dp).background(LocalLook.current.controlHover)) {
        Box(Modifier.fillMaxWidth((position.toFloat() / length.coerceAtLeast(1)).coerceIn(0f, 1f))
            .fillMaxHeight().background(Lilac))
    }
}

@Composable
private fun LibraryCard(item: DemoItem, saved: Boolean, position: Long, spoilerShield: Boolean, open: (Boolean) -> Unit, bookmark: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focus by interaction.collectIsFocusedAsState()
    val hover by interaction.collectIsHoveredAsState()
    val shape = RoundedCornerShape(16.dp)
    Column(Modifier.fillMaxWidth().clip(shape).background(Surface)
        .border(1.dp, when { focus -> White; hover -> Lilac; else -> LocalLook.current.line }, shape)) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f/8f).clip(RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp))
            .pointerHoverIcon(PointerIcon.Hand)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button,
                onClickLabel = if (position > 0) "Resume ${item.title}" else "Play ${item.title}") {
                open(position > 0)
            }) {
            Poster(item.isVod)
            Text(if (item.isVod) { if (spoilerShield) "VOD" else "VOD   ${clock(item.durationMillis)}" } else "LIVE DEMO",
                Modifier.padding(12.dp).clip(RoundedCornerShape(6.dp)).background(Night.copy(alpha = .85f))
                    .padding(horizontal = 9.dp, vertical = 5.dp),
                color = White, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = .5.sp)
            val (disc, arrow) = (if (hover || focus) Lilac else White) to Night
            Canvas(Modifier.align(Alignment.Center).size(if (focus || hover) 58.dp else 50.dp)) {
                val s = size.width
                drawCircle(disc)
                drawPath(Path().apply {
                    moveTo(.40f*s, .30f*s); lineTo(.71f*s, .50f*s); lineTo(.40f*s, .70f*s); close()
                }, arrow)
            }
            if (position > 0 && !spoilerShield) Box(Modifier.align(Alignment.BottomCenter)) {
                LibraryProgress(position, item.durationMillis)
            }
        }
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(item.channel, color = Lilac, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            Text(item.title, color = White, fontWeight = FontWeight.Bold, fontSize = 19.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(item.description, color = Fog, fontSize = 13.sp, lineHeight = 19.sp,
                maxLines = 2, minLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(3.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                LibraryAction(if (position > 0) "Resume" else "Play", true) { open(position > 0) }
                if (position > 0) LibraryAction("Start over", false) { open(false) }
                LibraryAction(if (saved) "Unsave" else "Save", false, bookmark)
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
            drawCircle(Color(0xFFFFD3AC), .28f*h, Offset(.72f*w, .49f*h))
            for (i in 0..15) {
                val y = h*(.51f + i*.019f)
                drawLine(Color(0x99BC60AB), Offset(.56f*w, y), Offset(.88f*w, y), h*(.004f+i*.00065f))
            }
            for (layer in 0..3) {
                val line = Path().apply {
                    moveTo(0f, h)
                    for (n in 0..80) {
                        val t = n/80f
                        val y = (.53f + .115f*layer + .085f*sin(12f*t+layer) + .049f*sin(23f*t+layer*7f))
                        lineTo(t*w, h*y)
                    }
                    lineTo(w, h); close()
                }
                drawPath(line, listOf(Color(0xFF8F4F99), Color(0xFF653D8A), Color(0xFF422F6C), Color(0xFF252349))[layer])
            }
        } else {
            drawRect(Brush.linearGradient(listOf(Color(0xFF143D59), Color(0xFF102C40), Color(0xFF24224C))))
            val colors = listOf(Color(0xFF73F9CE), Color(0xFF36CAB8), Color(0xFF429EC4), Color(0xFF7463D6))
            for (i in 0..108) {
                val t = i/108f
                val wave = .1f + .64f * (.5f + .5f*sin(13f*t + .5f)) * (.56f+.44f*sin(68f*t))
                val x = w*t
                drawRoundRect(colors[(t*3.99f).toInt()], Offset(x, (.5f-wave/2f)*h),
                    Size(.0048f*w, wave*h), androidx.compose.ui.geometry.CornerRadius(.004f*w))
            }
        }
    }
}
