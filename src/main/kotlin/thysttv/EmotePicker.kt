package thysttv

import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.nio.file.Path

/** Emotes the viewer can send, under the heading the picker shows them in. */
@Immutable
internal data class EmoteGroup(val name: String, val emotes: Map<String, ChatEmote>)

/** Twitch's emotes come first, so one of them wins over another service's emote with the same name. */
internal fun emoteGroups(twitch: List<TwitchEmote>, channelId: String, assets: ChatAssets, personal: Map<String, ChatEmote>): List<EmoteGroup> {
    val (own, rest) = twitch.partition { it.ownerId == channelId }
    fun List<TwitchEmote>.shown() = associate { it.name to it.emote }
    val channel = own.shown() + assets.channelEmotes
    return listOf(EmoteGroup(tr("Channel"), channel), EmoteGroup("Twitch", rest.shown()), EmoteGroup(tr("Others"), personal + assets.emotes.filterKeys { it !in channel }))
        .filter { it.emotes.isNotEmpty() }
}

@Composable
internal fun rememberEmoteGroups(session: TwitchSession, channelId: String, assets: ChatAssets, personal: Map<String, ChatEmote>): List<EmoteGroup> {
    val twitch by produceState(emptyList<TwitchEmote>(), session.grant, channelId) {
        value = try {
            val current = session.grant.latest ?: session
            TwitchHelix(current.clientId, current.accessToken, current.userId).emotes(channelId, own = EMOTES_SCOPE in current.scopes)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList() // Chat works without them.
        }
    }
    return remember(twitch, channelId, assets, personal) { emoteGroups(twitch, channelId, assets, personal) }
}

/** The emotes sent last, newest first. */
internal class RecentEmotes(private val file: Path) {
    private var loaded = false
    var names by mutableStateOf(emptyList<String>())
        private set

    suspend fun load() {
        if (loaded) return
        val saved = withContext(Dispatchers.IO) { LocalData.json(file, 64 * 1024, FORMAT) }
        if (loaded) return
        loaded = true
        names = ((saved?.get("names") as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { name -> name.length in 1..100 } }).distinct().take(LIMIT)
    }

    suspend fun sent(message: String, known: (String) -> Boolean) {
        load()
        val used = message.split(' ').filter { it.isNotEmpty() && known(it) }.distinct()
        if (used.isEmpty()) return
        val next = (used + names).distinct().take(LIMIT)
        if (next == names) return
        names = next
        withContext(Dispatchers.IO) {
            LocalData.write(file, buildJsonObject { put("format", FORMAT); putJsonArray("names") { next.forEach { add(it) } } }.toString().toByteArray())
        }
    }

    companion object {
        private const val FORMAT = "thysttv-recent-emotes/1"
        private const val LIMIT = 40
        val shared by lazy { RecentEmotes(LocalData.path("recent-emotes-v1.json")) }
    }
}

/** Above the button that opened it, and inside the window. */
private class AboveAnchor(private val gap: Int) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize) = IntOffset(
        (anchorBounds.right - popupContentSize.width).coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0)),
        (anchorBounds.top - popupContentSize.height - gap).coerceAtLeast(0),
    )
}

@Composable
internal fun EmotePicker(groups: List<EmoteGroup>, recent: List<String>, animate: Boolean, onPick: (String) -> Unit, onClose: () -> Unit) {
    val look = LocalLook.current
    val all = remember(groups) { buildMap { for (group in groups.asReversed()) putAll(group.emotes) } }
    // Picking an emote must not move the others around while the picker is open.
    val last = remember { recent }
    val tabs = remember(groups) { listOf(EmoteGroup(tr("Recent"), last.mapNotNull { name -> all[name]?.let { name to it } }.toMap())).filter { it.emotes.isNotEmpty() } + groups }
    var chosen by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var hovered by remember { mutableStateOf<String?>(null) }
    val tab = tabs.firstOrNull { it.name == chosen } ?: tabs.firstOrNull()
    val shown = remember(tab, all, query) {
        if (query.isBlank()) tab?.emotes.orEmpty().entries.map { it.key to it.value }
        else all.entries.filter { it.key.contains(query.trim(), true) }.sortedWith(compareBy({ !it.key.startsWith(query.trim(), true) }, { it.key.length }, { it.key })).map { it.key to it.value }
    }
    val grid = rememberLazyGridState()
    LaunchedEffect(tab?.name, query) { grid.scrollToItem(0) }
    val ticker = rememberChatTicker()
    val search = remember { FocusRequester() }
    Popup(remember { AboveAnchor(8) }, onClose, PopupProperties(focusable = true)) {
        LaunchedEffect(Unit) { search.requestFocus() }
        Column(
            Modifier.width(332.dp).height(312.dp).clip(RoundedCornerShape(12.dp)).background(look.raised).border(1.dp, look.line, RoundedCornerShape(12.dp))
                .onPreviewKeyEvent { event ->
                    val pressed = event.type == KeyEventType.KeyDown
                    when (event.key) {
                        Key.Escape -> true.also { if (pressed) onClose() }
                        Key.Enter, Key.NumPadEnter -> query.isNotBlank().also { if (it && pressed) shown.firstOrNull()?.let { (name) -> onPick(name) } }
                        else -> false
                    }
                }.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BasicTextField(query, { query = it.take(60) }, singleLine = true, textStyle = TextStyle(color = look.text, fontSize = 13.sp), cursorBrush = SolidColor(look.accent),
                modifier = Modifier.fillMaxWidth().height(34.dp).keepTyping().focusRequester(search).semantics { contentDescription = tr("Find an emote") }) { field ->
                Box(Modifier.fillMaxSize().clip(RoundedCornerShape(9.dp)).background(look.control).padding(horizontal = 11.dp), contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) Text(tr("Find an emote"), color = look.quiet, fontSize = 13.sp)
                    field()
                }
            }
            if (query.isBlank()) Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                for (group in tabs) {
                    val active = group === tab
                    Text(group.name, Modifier.clip(RoundedCornerShape(9.dp)).background(if (active) look.accent else look.control).pointerHoverIcon(PointerIcon.Hand)
                        .clickable(role = Role.Tab) { chosen = group.name }.semantics { selected = active }.padding(horizontal = 10.dp, vertical = 6.dp),
                        color = if (active) look.onAccent else look.text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            LazyVerticalGrid(GridCells.Adaptive(44.dp), Modifier.weight(1f).fillMaxWidth(), grid) {
                items(shown, key = { it.first }) { (name, emote) ->
                    val touched = remember { MutableInteractionSource() }
                    val over by touched.collectIsHoveredAsState()
                    DisposableEffect(over) {
                        if (over) hovered = name
                        onDispose { if (hovered == name) hovered = null }
                    }
                    Box(Modifier.size(44.dp).clip(RoundedCornerShape(8.dp)).background(if (over) look.controlHover else Color.Transparent).hoverable(touched)
                        .pointerHoverIcon(PointerIcon.Hand).clickable(role = Role.Button) { onPick(name) }.semantics { contentDescription = name }.padding(6.dp), contentAlignment = Alignment.Center) {
                        EmotePicture(emote, animate, ticker)
                    }
                }
            }
            Text(hovered ?: if (shown.isEmpty()) tr("No emote with that name.") else tr("Pick one to add it to your message."),
                color = look.quiet, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun EmotePicture(emote: ChatEmote, animate: Boolean, ticker: ChatTicker, modifier: Modifier = Modifier.fillMaxSize()) {
    val url = emote.shownUrl(animate)
    val image by produceState(ChatImages.cached(url), url) { value = ChatImages.load(url) }
    image?.let { Box(modifier) { ChatPicture(listOf(it), null, animate, ticker) } }
}

@Composable
internal fun EmoteButton(color: Color, onClick: () -> Unit) {
    Canvas(Modifier.size(34.dp).clip(RoundedCornerShape(10.dp)).pointerHoverIcon(PointerIcon.Hand).clickable(role = Role.Button, onClick = onClick)
        .semantics { contentDescription = tr("Emotes") }.padding(8.dp)) {
        val line = 1.5.dp.toPx()
        drawCircle(color, size.minDimension / 2 - line / 2, style = Stroke(line))
        for (x in listOf(.35f, .65f)) drawCircle(color, line * .75f, Offset(size.width * x, size.height * .4f))
        drawArc(color, 25f, 130f, false, Offset(size.width * .27f, size.height * .3f), Size(size.width * .46f, size.height * .46f), style = Stroke(line))
    }
}
