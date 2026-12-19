package thysttv

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

private val chatPaper = Color(0xFFF5F5FB)
private val chatLilac = Color(0xFFC1ADFF)
private val chatQuiet = Color(0xFFB4B5C5)
private val chatMint = Color(0xFF89DFC7)
private val chatClock = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault())

/** Composition owns the realtime chat subscription. Replacing a login, room or
 * retry attempt starts with a fresh message list and closes the old socket. */
@Composable
internal fun TwitchChatPanel(
    session: TwitchSession,
    broadcasterId: String,
    channelName: String,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    settings: DesktopSettings = DesktopSettings(),
    compact: Boolean = false,
) {
    // OAuth validates hourly, creating a new session value even when its
    // grant is unchanged. Keep a healthy socket and scrollback across that.
    key(session.grant, session.userId, broadcasterId) {
        var attempt by remember { mutableIntStateOf(0) }
        var state by remember { mutableStateOf(TwitchChatState()) }
        LaunchedEffect(attempt) { twitchChat(session, broadcasterId).collect { state = it } }
        val canWrite = !compact && CHAT_WRITE_SCOPE in session.scopes
        TwitchChatContent(state, channelName, onClose, {
            state = TwitchChatState()
            attempt++
        }, modifier, settings, compact,
            composer = if (canWrite) ({
                TwitchChatComposer(
                    login = session.login, connected = state.online,
                    post = { sendTwitchChatMessage(session, broadcasterId, it) },
                )
            }) else null)
    }
}

@Composable
internal fun TwitchChatContent(
    state: TwitchChatState,
    channelName: String,
    onClose: () -> Unit,
    retry: () -> Unit,
    modifier: Modifier = Modifier,
    settings: DesktopSettings = DesktopSettings(),
    compact: Boolean = false,
    composer: (@Composable () -> Unit)? = null,
    assets: ChatAssets = ChatAssets(),
) {
    val list = rememberLazyListState()
    val ticker = remember { ChatTicker() }
    // One clock drives every animated emote, and it only runs while one is on screen.
    LaunchedEffect(ticker.visible > 0) {
        while (ticker.visible > 0) {
            ticker.millis = System.nanoTime() / 1_000_000L
            delay(33)
        }
    }
    val scope = rememberCoroutineScope()
    // The list keeps its place by message, so without this a new message would leave it one line behind.
    var following by remember { mutableStateOf(true) }
    LaunchedEffect(list) {
        snapshotFlow { list.isScrollInProgress to list.canScrollBackward }.collect { (moving, away) -> if (moving) following = !away }
    }
    SideEffect { if (following && !list.isScrollInProgress) list.requestScrollToItem(0) }
    val shape = RoundedCornerShape(14.dp)
    val panelModifier = if (compact) modifier else modifier.clip(shape).background(Color(0xFF1B1D29))
    Column(panelModifier.fillMaxSize().padding(if (compact) 4.dp else 12.dp)) {
        if (!compact) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(if (composer == null) "LIVE CHAT  /  READ ONLY" else "LIVE CHAT", color = chatLilac, fontSize = 10.sp, letterSpacing = 1.sp,
                        fontWeight = FontWeight.Bold)
                    Text(channelName, color = chatPaper, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                ChatAction("Close", onClose)
            }
        }
        if (!compact || !state.online) {
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(6.dp).background(if (state.online) chatMint else chatLilac, CircleShape))
                Text(state.status, Modifier.weight(1f), color = if (state.online) chatMint else chatPaper,
                    fontSize = 12.sp, lineHeight = 16.sp)
                if (state.stopped) ChatAction("Retry", retry)
            }
        }
        if (!compact) Box(Modifier.height(1.dp).fillMaxWidth().background(Color(0xFF303244)))
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (state.lines.isEmpty() && state.online && !compact) {
                Text("Waiting for new messages…", Modifier.align(Alignment.Center), fontSize = 13.sp, color = chatQuiet)
            }
            // Index 0 is the newest line. The key preserves the reader's anchor
            // when older messages are in view, without per-message scroll jobs.
            LazyColumn(Modifier.fillMaxSize(), state = list, reverseLayout = true,
                verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.Bottom),
                contentPadding = PaddingValues(vertical = 8.dp)) {
                items(state.lines.asReversed(), key = { it.id }) { row ->
                    ChatLineText(row, settings, compact, assets, ticker)
                }
            }
            if (!following && state.lines.isNotEmpty()) {
                Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 5.dp)) {
                    ChatAction("Jump to latest") { following = true }
                }
            }
        }
        if (composer != null) composer()
    }
}

/** What the word being typed could become: ":name" finds emotes and "@name" finds people in the chat. */
internal fun chatCompletions(draft: String, emotes: Collection<String>, lines: List<TwitchChatLine>): List<String> {
    val word = draft.substringAfterLast(' ')
    val typed = word.drop(1)
    return when {
        word.startsWith(":") && typed.length >= 2 -> emotes.asSequence().filter { it.contains(typed, true) }
            .sortedWith(compareBy({ !it.startsWith(typed, true) }, { it.length }, { it })).take(8).toList()
        word.startsWith("@") && typed.isNotEmpty() -> lines.asReversed().asSequence().map { it.author }
            .filter { it.isNotEmpty() && it.startsWith(typed, true) && !it.equals(typed, true) }.distinct().take(8).map { "@$it" }.toList()
        else -> emptyList()
    }
}

@Composable
internal fun TwitchChatComposer(
    login: String,
    connected: Boolean,
    emotes: Collection<String> = emptyList(),
    lines: List<TwitchChatLine> = emptyList(),
    post: suspend (String) -> ChatSendResult,
) {
    var field by remember { mutableStateOf(TextFieldValue("")) }
    val draft = field.text
    var sending by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    var unconfirmed by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val message = draft.trim()
    val error = chatMessageError(message)
    val canSend = connected && !sending && error == null
    val completions = remember(field.selection, draft, emotes, lines) { if (field.selection.end == draft.length) chatCompletions(draft, emotes, lines) else emptyList() }
    fun complete(choice: String) {
        val text = draft.dropLast(draft.substringAfterLast(' ').length) + choice + " "
        if (text.length <= CHAT_DRAFT_LIMIT) field = TextFieldValue(text, TextRange(text.length))
    }
    fun submit() {
        // Guard here as well as in the button's enabled state: a queued second click can run before recomposition.
        val captured = field.text.trim()
        if (!connected || sending || chatMessageError(captured) != null) return
        sending = true
        unconfirmed = null
        result = "Sending…"
        scope.launch {
            try {
                when (val sent = post(captured)) {
                    ChatSendResult.Sent -> { field = TextFieldValue(""); result = "Sent." }
                    is ChatSendResult.Rejected -> result = sent.text
                    is ChatSendResult.AwaitingConfirmation -> { unconfirmed = captured; result = sent.text }
                }
            } finally {
                sending = false
            }
        }
    }
    Column(Modifier.fillMaxWidth().padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0xFF303244)))
        Text("Posting as @$login. Shared Chat can include other rooms.",
            color = chatQuiet, fontSize = 11.sp, lineHeight = 14.sp)
        if (completions.isNotEmpty()) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for (choice in completions) ChatAction(choice) { complete(choice) }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = field,
                onValueChange = { next ->
                    val value = next.text
                    // Keep the text a single line and reject oversize clipboard input
                    // without silently cutting it into a different outgoing message.
                    if (value.length <= CHAT_DRAFT_LIMIT && value.none { it.isISOControl() ||
                            it == '\u2028' || it == '\u2029' }) {
                        if (value != draft) result = null
                        field = next
                    } else {
                        result = if (value.length > CHAT_DRAFT_LIMIT) "Keep chat messages to 500 characters."
                            else "Chat messages must fit on one line."
                    }
                },
                modifier = Modifier.weight(1f).onPreviewKeyEvent { event ->
                    val pressed = event.type == KeyEventType.KeyDown
                    when (event.key) {
                        // Tab takes the first suggestion instead of leaving the field.
                        Key.Tab -> completions.isNotEmpty().also { if (it && pressed) complete(completions.first()) }
                        // Holding Enter must not send an unconfirmed message again; that takes the button.
                        Key.Enter, Key.NumPadEnter -> true.also { if (pressed && message != unconfirmed) submit() }
                        else -> false
                    }
                }.keepTyping(),
                singleLine = true,
                readOnly = sending,
                placeholder = { Text("Message", color = chatQuiet, fontSize = 13.sp) },
                textStyle = androidx.compose.ui.text.TextStyle(fontSize = 13.sp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = chatPaper, unfocusedTextColor = chatPaper,
                    cursorColor = chatLilac, focusedBorderColor = chatLilac,
                    unfocusedBorderColor = Color(0xFF53546D),
                ),
            )
            Button(
                enabled = canSend,
                colors = ButtonDefaults.buttonColors(containerColor = chatLilac, contentColor = Color(0xFF16121F)),
                onClick = ::submit,
            ) { Text(if (message.isNotEmpty() && message == unconfirmed) "Send again" else "Send") }
        }
        val notice = result ?: when {
            unconfirmed != null && message == unconfirmed -> "Check chat before resending this message."
            message.isNotEmpty() && error != null -> error
            else -> null
        }
        if (notice != null) Text(notice, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            color = chatQuiet, fontSize = 11.sp, lineHeight = 14.sp)
    }
}

@Composable
private fun ChatLineText(row: TwitchChatLine, settings: DesktopSettings, compact: Boolean, assets: ChatAssets, ticker: ChatTicker) {
    val size = settings.chatFontSize.spSize
    val accent = row.color?.let {
        val color = Color(it or 0xff000000.toInt())
        if (color.luminance() < 0.26f) lerp(color, Color.White, .58f) else color
    } ?: chatLilac
    val emotes = remember(row, assets.emotes) { withThirdPartyEmotes(row.text, row.emotes, assets.emotes) }
    val badges = remember(row, assets.badges) { row.badges.mapNotNull { key -> assets.badges[key]?.let { key to it } } }
    val inline = mutableMapOf<String, InlineTextContent>()
    for (url in (badges.map { it.second } + emotes.mapNotNull { emoteUrl(it, settings.animatedEmotes) }).distinct()) {
        key(url) {
            val loaded by produceState(ChatImages.cached(url), url) { value = ChatImages.load(url) }
            loaded?.let { image ->
                val badge = url.startsWith(BADGE_IMAGES)
                val height = if (badge) size + 3 else size + 9
                inline[url] = InlineTextContent(Placeholder((height * image.ratio.coerceIn(.25f, 6f)).sp, height.sp,
                    PlaceholderVerticalAlign.TextCenter)) { description -> ChatPicture(image, description, settings.animatedEmotes, ticker) }
            }
        }
    }
    val body = remember(row, settings.timestamps, settings.animatedEmotes, size, emotes, badges) {
        buildAnnotatedString {
            if (settings.timestamps) {
                val timestamp = row.timestamp?.let(chatClock::format) ?: row.replayPositionMs?.let { ms ->
                    val seconds = ms / 1_000L
                    val minutes = (seconds / 60L).toString().padStart(2, '0')
                    "$minutes:${(seconds % 60L).toString().padStart(2, '0')}"
                }
                if (timestamp != null) withStyle(SpanStyle(color = chatQuiet, fontSize = (size - 2).sp)) {
                    append(timestamp)
                    append(' ')
                }
            }
            for ((name, url) in badges) {
                appendInlineContent(url, name.substringBefore('/'))
                append(' ')
            }
            // Without badge images, the role is still shown as text.
            if (row.badge != null && badges.isEmpty()) {
                withStyle(SpanStyle(color = chatMint, fontWeight = FontWeight.Bold, fontSize = (size - 3).sp)) {
                    append(row.badge)
                    append(' ')
                }
            }
            if (row.author.isNotEmpty()) {
                withStyle(SpanStyle(color = accent, fontWeight = FontWeight.Bold)) { append(row.author) }
                append("  ")
            }
            var offset = 0
            for (emote in emotes) {
                append(row.text.substring(offset, emote.start))
                val name = row.text.substring(emote.start, emote.end)
                emoteUrl(emote, settings.animatedEmotes)?.let { appendInlineContent(it, name) } ?: append(name)
                offset = emote.end
            }
            append(row.text.substring(offset))
        }
    }
    Text(body, Modifier.fillMaxWidth(), inlineContent = inline, color = if (row.notice) chatMint else chatPaper, fontSize = size.sp, lineHeight = (size + 5).sp,
        style = androidx.compose.ui.text.TextStyle(shadow = if (compact) Shadow(Color.Black, blurRadius = 4f) else null))
}

@Composable
private fun ChatAction(label: String, onClick: () -> Unit) {
    Text(label, modifier = Modifier.clip(RoundedCornerShape(18.dp)).background(Color(0xFF393057))
        .pointerHoverIcon(PointerIcon.Hand).clickable(role = Role.Button, onClick = onClick)
        .padding(horizontal = 12.dp, vertical = 9.dp), color = chatPaper, fontSize = 12.sp,
        maxLines = 1, fontWeight = FontWeight.SemiBold)
}

private const val BADGE_IMAGES = "https://static-cdn.jtvnw.net/badges/"

private fun emoteUrl(emote: ChatEmoteSpan, animated: Boolean): String? =
    emote.url ?: chatEmoteUrl(emote.id)?.let { if (animated) it.replace("/static/", "/default/") else it }

@Stable
private class ChatTicker {
    var millis by mutableLongStateOf(0L)
    var visible by mutableIntStateOf(0)
}

@Composable
private fun ChatPicture(image: ChatImage, description: String, animate: Boolean, ticker: ChatTicker) {
    val moving = animate && image.animated
    if (moving) DisposableEffect(ticker) {
        ticker.visible++
        onDispose { ticker.visible-- }
    }
    // The clock is read while drawing, so a new frame repaints the emote without recomposing the line.
    Canvas(Modifier.fillMaxSize().semantics { contentDescription = description }) {
        drawImage(image.frameAt(if (moving) ticker.millis else 0L),
            dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()), filterQuality = FilterQuality.Medium)
    }
}
