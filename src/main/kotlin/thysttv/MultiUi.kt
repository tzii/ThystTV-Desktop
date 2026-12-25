package thysttv

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.openani.mediamp.mpv.compose.MpvMediampPlayerSurface
import kotlin.math.roundToInt

/** Lines that a tile may have at most; 0 follows the size alone. */
internal val MultiLimits = listOf(0, 1080, 720, 480, 360)

/**
 * The pictures of all streams. A tile keeps its player when it goes elsewhere, and nothing here is composed again for
 * a new frame, so the cost of a tile is that of its picture.
 */
@Composable
internal fun MultiStage(
    multi: MultiStream,
    look: MultiLook,
    onOnly: (StreamTile) -> Unit,
    onFullscreen: () -> Unit,
    onAdd: () -> Unit,
    modifier: Modifier = Modifier,
    masterMuted: Boolean = false,
    onUnmuteMaster: () -> Unit = {},
    picture: @Composable (StreamDeck, Modifier) -> Unit = { deck, place -> if (deck is MpvDeck) MpvMediampPlayerSurface(deck.player, place) },
) {
    var moves by remember { mutableIntStateOf(0) }
    var draggingTile by remember { mutableStateOf<StreamTile?>(null) }
    var awake by remember { mutableStateOf(true) }
    LaunchedEffect(moves, draggingTile) {
        awake = true
        if (draggingTile == null) {
            delay(3_000)
            awake = false
        }
    }
    BoxWithConstraints(modifier.fillMaxSize().background(Color.Black).pointerInput(Unit) {
        awaitPointerEventScope {
            var last = androidx.compose.ui.geometry.Offset.Unspecified
            while (true) {
                val at = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull()?.position ?: continue
                if (at != last) { last = at; moves++ }
            }
        }
    }) {
        val tiles = multi.tiles
        val stage = IntSize(constraints.maxWidth, constraints.maxHeight)
        val density = LocalDensity.current
        val gap = with(density) { 4.dp.roundToPx() }
        val large = tiles.indexOf(multi.active).coerceAtLeast(0)
        val places = remember(tiles.size, look, large, stage, gap) { multiPlaces(tiles.size, look, large, stage, gap) }
        Layout({
            for ((index, tile) in tiles.withIndex()) key(tile) {
                val place = places.getOrNull(index)
                val tileWidthDp = with(density) { (place?.width ?: 0).toDp() }
                SideEffect { tile.pixels = place?.let { fitted(it.width, it.height).height } ?: 0 }
                MultiTile(
                    tile = tile,
                    active = multi.active === tile,
                    several = tiles.size > 1,
                    awake = awake,
                    tileWidth = tileWidthDp,
                    masterMuted = masterMuted,
                    onActivate = { multi.activate(tile) },
                    onToggleMute = {
                        val willUnmute = !tile.tileAudible || masterMuted
                        if (masterMuted && tile.tileAudible) onUnmuteMaster()
                        else {
                            multi.toggleTileMute(tile)
                            if (willUnmute && tile.tileAudible && masterMuted) onUnmuteMaster()
                        }
                    },
                    onVolume = { level ->
                        if (level > 0 && masterMuted) onUnmuteMaster()
                        multi.setTileVolume(tile, level)
                    },
                    onDragging = { isDragging ->
                        if (isDragging) draggingTile = tile else if (draggingTile === tile) draggingTile = null
                    },
                    onOnly = { onOnly(tile) },
                    onClose = { multi.remove(tile) },
                    onFullscreen = onFullscreen,
                    picture = picture,
                )
            }
        }) { measurables, _ ->
            val placed = measurables.mapIndexed { index, tile -> (places.getOrNull(index) ?: IntRect.Zero).let { tile.measure(Constraints.fixed(it.width, it.height)) to it } }
            layout(stage.width, stage.height) { placed.forEach { (tile, at) -> tile.place(at.left, at.top) } }
        }
        if (tiles.size == 1 && awake) TButton(tr("Add a stream"), ButtonVariant.Secondary, Modifier.align(Alignment.TopEnd).padding(10.dp), icon = TIcon.Plus, compact = true, onClick = onAdd)
    }
}

@Composable
private fun MultiTile(
    tile: StreamTile,
    active: Boolean,
    several: Boolean,
    awake: Boolean,
    tileWidth: androidx.compose.ui.unit.Dp,
    masterMuted: Boolean,
    onActivate: () -> Unit,
    onToggleMute: () -> Unit,
    onVolume: (Int) -> Unit,
    onDragging: (Boolean) -> Unit,
    onOnly: () -> Unit,
    onClose: () -> Unit,
    onFullscreen: () -> Unit,
    picture: @Composable (StreamDeck, Modifier) -> Unit,
) {
    val look = LocalLook.current
    val item = tile.now.current(tile.item)
    val activate by rememberUpdatedState(onActivate)
    val full by rememberUpdatedState(onFullscreen)
    val latestOnDragging by rememberUpdatedState(onDragging)
    val audible = tile.tileAudible && !masterMuted
    val tileDescription = when {
        active && audible -> tr("{0}, with sound and chat", item.title)
        active -> tr("{0}, chat", item.title)
        audible -> tr("{0}, with sound", item.title)
        else -> item.title
    }
    Box(
        Modifier.background(look.page)
            .semantics { contentDescription = tileDescription; selected = active },
        contentAlignment = Alignment.Center,
    ) {
        // Video surface and tap/double-tap gestures stay behind the top control strip so volume/mute interactions never steal focus.
        Box(
            Modifier.matchParentSize()
                // At once and not only after a possible second click.
                .pointerInput(Unit) { detectTapGestures(onPress = { activate() }, onDoubleTap = { full() }) }
                .then(if (several && !active) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            // The next player is behind the one that still shows its picture.
            for (deck in listOfNotNull(tile.coming, tile.shown)) key(deck) { picture(deck, Modifier.fillMaxSize()) }
            if (tile.shown == null) Column(
                Modifier.fillMaxSize().background(look.page).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically), horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(item.title, color = Color.White, style = ThystType.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val problem = tile.problem
                if (problem == null) CircularProgressIndicator(Modifier.size(22.dp), color = Color.White.copy(alpha = .7f), strokeWidth = 2.dp)
                else {
                    Text(problem, color = Color.White.copy(alpha = .75f), style = ThystType.caption, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    TButton(tr("Retry"), compact = true) { tile.reload() }
                }
            }
        }
        if (several && (awake || tile.shown == null)) {
            if (active) Box(Modifier.matchParentSize().border(2.dp, look.accent))
            val level = if (audible) tile.mixVolume else 0
            val volIcon = when {
                !audible -> TIcon.VolumeMute
                level < 50 -> TIcon.VolumeLow
                else -> TIcon.VolumeHigh
            }
            Row(
                Modifier.align(Alignment.TopStart).fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(look.scrim, Color.Transparent)))
                    .padding(start = 6.dp, end = 6.dp, top = 5.dp, bottom = 14.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                // Only isolate audio controls; the title strip stays clickable to focus or double-click fullscreen.
                Row(
                    Modifier.pointerInput(Unit) { detectTapGestures {} },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    TIconButton(
                        icon = volIcon,
                        contentDescription = if (audible) tr("Mute {0}", item.title) else tr("Unmute {0}", item.title),
                        tint = if (audible) Color.White else Color.White.copy(alpha = .55f),
                        size = 26.dp,
                        iconSize = 14.dp,
                        onClick = onToggleMute,
                    )
                    if (tileWidth >= 260.dp) {
                        DisposableEffect(tile) { onDispose { latestOnDragging(false) } }
                        TSlider(
                            value = level.toFloat(),
                            valueRange = 0f..100f,
                            onValueChange = {
                                onDragging(true)
                                onVolume(it.roundToInt().coerceIn(0, 100))
                            },
                            onValueChangeFinished = { onDragging(false) },
                            activeColor = if (audible) look.accent else Color.White.copy(alpha = .4f),
                            trackColor = Color.White.copy(alpha = .28f),
                            height = 22.dp,
                            modifier = Modifier.width(64.dp).semantics {
                                contentDescription = tr("Volume of {0}, {1} percent", item.title, level)
                            },
                        )
                    }
                }
                Text(item.title, Modifier.weight(1f).padding(start = 2.dp), color = Color.White, style = ThystType.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                TIconButton(TIcon.Fullscreen, tr("Watch only {0}", item.title), tint = Color.White, size = 26.dp, iconSize = 13.dp, onClick = onOnly)
                TIconButton(TIcon.Close, tr("Close {0}", item.title), tint = Color.White, size = 26.dp, iconSize = 13.dp, onClick = onClose)
            }
        }
    }
}

/** The player page while several streams play. Chat and header actions belong to the focused tile. */
@Composable
internal fun MultiPage(
    multi: MultiStream,
    account: TwitchAccountState,
    settings: DesktopSettings,
    change: (DesktopSettings) -> Unit,
    picking: Boolean,
    onPicking: (Boolean) -> Unit,
    onOnly: (StreamTile) -> Unit,
    onPage: (HelixItem) -> Unit,
    onTwitchChat: (HelixItem) -> Unit,
    onPicture: () -> Unit,
    openTeam: (String, String) -> Unit,
    onBack: () -> Unit,
    onFullscreen: () -> Unit,
    onMute: () -> Unit,
    onUnmute: () -> Unit = onMute,
    onMini: () -> Unit,
    onMiniChat: () -> Unit,
    alwaysOnTop: Boolean = false,
    onAlwaysOnTop: (() -> Unit)? = null,
    onSleepTimer: (Int) -> Unit,
    sleepLabel: String?,
    fullscreen: Boolean, mini: Boolean, tabs: Int, chatKeys: Int,
    layouts: ChatLayoutStore,
    onSaveGroup: (() -> Unit)? = null,
) {
    val tile = multi.active ?: return
    val item = tile.now.current(tile.item)
    val covered = account.shield.view(item, settings.spoilerShield).title
    LaunchedEffect(tile) {
        account.watched(tile.item)
        channelEvents(tile.item.broadcasterId).collect(tile.now::apply)
    }
    LaunchedEffect(tile.now.leaving) {
        val raid = tile.now.leaving ?: return@LaunchedEffect
        tile.now.leaving = null
        if (settings.followRaids && !multi.paused) multi.replace(tile, raid.target())
    }
    // Twitch announces a stream a little before its video can be played.
    LaunchedEffect(tile, tile.now.returns) { if (tile.now.returns > 0) { delay(10_000); if (tile.shown == null) tile.reload() } }
    var showInfo by remember(tile) { mutableStateOf(false) }
    val meta = if (covered) null else listOfNotNull(item.viewers?.let { tr("{0} viewers", counted(it)) }, uptime(item.startedAt)?.let { tr("live for {0}", it) }).joinToString(" · ").ifBlank { null }
    val title = if (covered) tr("Title hidden") else item.subtitle.ifBlank { null }
    // Dialogs over the player are as dark as it is.
    MaterialTheme(LocalLook.current.scheme, typography = ThystType.material, shapes = ThystShapes) {
        if (showInfo) ChannelInfoDialog(item, item.title, title, meta, account::channelInfo, openTeam = { name, label -> showInfo = false; openTeam(name, label) },
            onPage = { showInfo = false; onPage(item) }) { showInfo = false }
        if (picking) MultiPicker(account, multi, settings) { onPicking(false) }
    }
    var layout by remember { mutableStateOf(layouts.load(MULTI_CHAT)) }
    val focus = settings.multiLook == MultiLook.Focus
    SpikeUi(
        status = listOfNotNull(item.title, title, meta).joinToString(" · "), playing = !multi.paused, muted = settings.muted, fullscreen = fullscreen,
        onPlayPause = { multi.pause(!multi.paused) }, onMute = onMute, onFullscreen = onFullscreen, onRestart = { tile.reload() }, onBack = onBack,
        localFile = true, isLive = true, sourceName = "LIVE", channelName = item.title, mediaTitle = title, mediaMeta = meta, channelLogin = item.login,
        onInfo = if (item.broadcasterId.isBlank()) null else ({ showInfo = true }),
        headerActions = {
            if (!multi.full) TButton(tr("Add a stream"), ButtonVariant.Subtle, icon = TIcon.Plus, compact = true) { onPicking(true) }
            if (multi.tiles.isNotEmpty() && onSaveGroup != null) {
                THint(tr("Save as group…"), below = true) {
                    TIconButton(TIcon.Saved, tr("Save as group…"), size = 32.dp, iconSize = 16.dp, onClick = onSaveGroup)
                }
            }
            if (multi.tiles.size > 1) TIconButton(if (focus) TIcon.Tiles else TIcon.TilesFocus, if (focus) tr("Show all in the same size") else tr("Show one large"), size = 32.dp, iconSize = 16.dp) {
                change(settings.copy(multiLook = if (focus) MultiLook.Grid else MultiLook.Focus))
            }
            key(tile) { PlayerHeaderActions(account, tile.play, settings, onPage = { onPage(tile.item) }, onTwitchChat = { onTwitchChat(tile.item) }, onPicture = onPicture) }
        },
        settingsMenu = { dismiss -> MultiSettingsItems(multi, settings, change, dismiss) },
        sourceLabel = tile.quality?.name ?: "Twitch",
        volume = settings.volume, onVolume = { change(settings.withVolume(it)) },
        // The stage divides all of its space itself.
        fit = PictureFit.Stretch,
        initialChatMode = settings.chatMode.name, onChatBackground = { if (settings.chatMode != ChatMode.Off) change(settings.copy(chatMode = ChatMode.valueOf(it))) },
        chatAppearance = { background, onBackground ->
            ChatAppearance(settings, account.session?.scopes?.contains(CHAT_WRITE_SCOPE) == true, ChatMode.valueOf(background), { onBackground(it.name) }, change)
        },
        chatShade = settings.chatShade / 100f, chatFades = settings.chatFades, chatFontScale = settings.chatFontSize.spSize / 13f, chatTimestamps = settings.timestamps,
        chatLayoutKey = MULTI_CHAT, chatLayout = layout,
        onChatLayout = { layout = it; if (!layouts.save(MULTI_CHAT, it)) System.err.println("[thysttv] Could not save chat layout") },
        liveChatTitle = tr("Chat of {0}", item.title),
        liveChat = { modifier ->
            NativeTwitchChat(tile.play, account.session, null, settings.copy(spoilerShield = covered), modifier, tile.now, onTwitchChat = { onTwitchChat(tile.item) }) { multi.replace(tile, it.target()) }
        },
        mini = mini, onMini = onMini, alwaysOnTop = alwaysOnTop, onAlwaysOnTop = onAlwaysOnTop, miniChat = settings.miniChat, onMiniChat = onMiniChat, tabs = tabs, chatKeys = chatKeys,
        showSleepTimer = true, onSleepTimer = onSleepTimer, sleepLabel = sleepLabel, defaultDocked = true,
        video = { modifier ->
            MultiStage(
                multi = multi,
                look = settings.multiLook,
                onOnly = onOnly,
                onFullscreen = onFullscreen,
                onAdd = { onPicking(true) },
                modifier = modifier,
                masterMuted = settings.muted,
                onUnmuteMaster = onUnmute,
            )
        },
    )
}

/** The chat has one place for all channels here, so that it stays where it is from one to the next. */
private const val MULTI_CHAT = "several streams"

/** What can be put beside the streams that are already there. It stays open, because often more than one is added. */
@Composable
internal fun MultiPicker(
    account: TwitchAccountState,
    multi: MultiStream,
    settings: DesktopSettings,
    search: suspend (String) -> List<HelixItem> = { TwitchGql().searchStreams(it).items },
    popular: suspend () -> List<HelixItem> = { TwitchGql().streams().items },
    onClose: () -> Unit,
) {
    val look = LocalLook.current
    var query by remember { mutableStateOf("") }
    var found by remember { mutableStateOf<List<HelixItem>?>(null) }
    var others by remember { mutableStateOf<List<HelixItem>>(emptyList()) }
    var problem by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        account.refreshLive()
        try { others = popular() } catch (e: HelixException) { problem = e.message }
    }
    LaunchedEffect(query.trim()) {
        found = null
        if (query.isBlank()) return@LaunchedEffect
        delay(300)
        problem = null
        found = try { search(query.trim()).filter { it.live } } catch (e: HelixException) { problem = e.message; emptyList() }
    }
    LaunchedEffect(multi.full) { if (multi.full) onClose() }
    val followed = if (account.livePopular) emptyList() else account.liveNow
    AlertDialog(onClose, title = { Text(tr("Add a stream")) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(tr("Up to {0} at once. Click a picture to hear it and see its chat.", MULTI_MOST), color = look.quiet, style = ThystType.bodySmall)
            TwitchInput(query, tr("Find a live channel"), Modifier.fillMaxWidth(), { query = it.take(60) }) {}
            LazyColumn(Modifier.fillMaxWidth().height(340.dp)) {
                val results = found
                val groups = if (query.isNotBlank()) listOf("" to results.orEmpty())
                    else listOf(tr("Live channels you follow") to followed, tr("Popular now") to others.filter { one -> followed.none { it.login == one.login } })
                for ((label, rows) in groups) {
                    if (rows.isEmpty()) continue
                    if (label.isNotEmpty()) item(label) { Text(label, Modifier.padding(top = 8.dp, bottom = 4.dp), color = look.quiet, style = ThystType.caption) }
                    items(rows.distinctBy { it.login }, key = { "$label/${it.login}" }) { MultiChoice(it, multi.has(it), account.shield.view(it, settings.spoilerShield).title) { multi.add(it) } }
                }
                if (groups.all { it.second.isEmpty() }) item("none") {
                    Text(problem ?: if (query.isNotBlank() && results != null) tr("No live channel is called that.") else tr("Loading live channels…"), Modifier.padding(vertical = 12.dp), color = look.quiet, style = ThystType.body)
                }
            }
        }
    }, confirmButton = { TextButton(onClose) { Text(tr("Done")) } })
}

@Composable
private fun MultiChoice(item: HelixItem, added: Boolean, covered: Boolean, add: () -> Unit) {
    val look = LocalLook.current
    val source = remember { MutableInteractionSource() }
    val hover by source.collectIsHoveredAsState()
    Row(
        Modifier.fillMaxWidth().clip(ThystShape.sm).background(if (hover && !added) look.text.copy(alpha = .07f) else Color.Transparent)
            .then(if (added) Modifier else Modifier.pointerHoverIcon(PointerIcon.Hand))
            .clickable(source, null, enabled = !added, role = Role.Button, onClickLabel = tr("Add {0}", item.title), onClick = add)
            .padding(horizontal = 6.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        TChannelAvatar(item.title, size = 30.dp, login = item.login)
        Column(Modifier.weight(1f)) {
            Text(item.title, color = look.text, style = ThystType.cardTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val viewers = item.viewers?.takeUnless { covered }?.let { tr("{0} viewers", compactCount(it)) }
            if (item.gameName.isNotBlank() || viewers != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (item.gameName.isNotBlank()) Text(item.gameName, Modifier.weight(1f, fill = false), color = look.quiet, style = ThystType.caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
                viewers?.let { Text(it, color = look.quiet, style = ThystType.caption, maxLines = 1) }
            }
        }
        TIconGlyph(if (added) TIcon.Check else TIcon.Plus, if (added) look.good else look.quiet, size = 15.dp)
    }
}

/** What the gear button offers while several streams play. */
@Composable
internal fun MultiSettingsItems(multi: MultiStream, settings: DesktopSettings, change: (DesktopSettings) -> Unit, dismiss: () -> Unit) {
    val look = LocalLook.current
    @Composable fun row(text: String, on: Boolean, act: () -> Unit) = DropdownMenuItem(
        { Text(if (on) "✓ $text" else text, fontWeight = if (on) FontWeight.SemiBold else null) }, { dismiss(); act() }, MenuRow)
    Text(tr("Layout"), Modifier.padding(horizontal = 12.dp, vertical = 6.dp), color = look.quiet, style = ThystType.caption)
    for (option in MultiLook.entries) row(option.shown, settings.multiLook == option) { change(settings.copy(multiLook = option)) }
    HorizontalDivider()
    Text(tr("Quality of each stream"), Modifier.padding(horizontal = 12.dp, vertical = 6.dp), color = look.quiet, style = ThystType.caption)
    for (most in MultiLimits) row(if (most == 0) tr("As its size needs") else tr("At most {0}", "${most}p"), settings.multiMost == most) { change(settings.copy(multiMost = most)) }
    HorizontalDivider()
    row(tr("Even sound"), settings.evenSound) { change(settings.copy(evenSound = !settings.evenSound)) }
    row(tr("Captions (CC)"), settings.captions) { change(settings.copy(captions = !settings.captions)) }
    if (multi.hasCustomMix) row(tr("Reset stream volumes"), false) { multi.resetMix() }
    row(tr("Load all again"), false) { multi.tiles.forEach { it.reload() } }
}
