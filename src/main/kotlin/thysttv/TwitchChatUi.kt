package thysttv

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.ZoneId
import java.time.format.DateTimeFormatter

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
) {
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val awayFromBottom by remember { derivedStateOf { list.canScrollBackward } }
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
                    ChatLineText(row, settings, compact)
                }
            }
            if (awayFromBottom && state.lines.isNotEmpty()) {
                Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 5.dp)) {
                    ChatAction("Jump to latest") { scope.launch { list.scrollToItem(0) } }
                }
            }
        }
        if (composer != null) composer()
    }
}

@Composable
internal fun TwitchChatComposer(
    login: String,
    connected: Boolean,
    post: suspend (String) -> ChatSendResult,
) {
    var draft by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    var unconfirmed by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val message = draft.trim()
    val error = chatMessageError(message)
    val canSend = connected && !sending && error == null && message != unconfirmed
    Column(Modifier.fillMaxWidth().padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0xFF303244)))
        Text("Posting as @$login. Shared Chat can include other rooms.",
            color = chatQuiet, fontSize = 11.sp, lineHeight = 14.sp)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = draft,
                onValueChange = { value ->
                    // Keep the text a single line and reject oversize clipboard input
                    // without silently cutting it into a different outgoing message.
                    if (value.length <= CHAT_DRAFT_LIMIT && value.none { it.isISOControl() ||
                            it == '\u2028' || it == '\u2029' }) {
                        draft = value
                        result = null
                    } else {
                        result = if (value.length > CHAT_DRAFT_LIMIT) "Keep chat messages to 500 characters."
                            else "Chat messages must fit on one line."
                    }
                },
                modifier = Modifier.weight(1f),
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
                onClick = {
                    // Guard the click path as well as Compose's enabled state:
                    // a queued second click can run before recomposition.
                    val captured = draft.trim()
                    if (!connected || sending || chatMessageError(captured) != null || captured == unconfirmed) return@Button
                    sending = true
                    result = "Sending…"
                    scope.launch {
                        try {
                            when (val sent = post(captured)) {
                                ChatSendResult.Sent -> { draft = ""; result = "Sent." }
                                is ChatSendResult.Rejected -> result = sent.text
                                is ChatSendResult.AwaitingConfirmation -> { unconfirmed = captured; result = sent.text }
                            }
                        } finally {
                            sending = false
                        }
                    }
                },
            ) { Text("Send") }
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
private fun ChatLineText(row: TwitchChatLine, settings: DesktopSettings, compact: Boolean) {
    val size = settings.chatFontSize.spSize
    val accent = row.color?.let {
        val color = Color(it or 0xff000000.toInt())
        if (color.luminance() < 0.26f) lerp(color, Color.White, .58f) else color
    } ?: chatLilac
    val inline = mutableMapOf<String, InlineTextContent>()
    for (id in row.emotes.map { it.id }.distinct()) {
        key(id) {
            val bitmap by produceState<ImageBitmap?>(null, id) { value = ChatEmoteImages.load(id) }
            bitmap?.let { image ->
                val height = (size + 5).sp
                inline[id] = InlineTextContent(Placeholder(height, height, PlaceholderVerticalAlign.TextCenter)) {
                    description -> Image(image, description, Modifier.fillMaxSize())
                }
            }
        }
    }
    val body = remember(row, settings.timestamps, size) {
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
            if (row.badge != null) {
                withStyle(SpanStyle(color = chatMint, fontWeight = FontWeight.Bold, fontSize = (size - 3).sp)) {
                    append(row.badge)
                    append(' ')
                }
            }
            withStyle(SpanStyle(color = accent, fontWeight = FontWeight.Bold)) { append(row.author) }
            append("  ")
            var offset = 0
            for (emote in row.emotes) {
                append(row.text.substring(offset, emote.start))
                appendInlineContent(emote.id, row.text.substring(emote.start, emote.end))
                offset = emote.end
            }
            append(row.text.substring(offset))
        }
    }
    Text(body, Modifier.fillMaxWidth(), inlineContent = inline, color = chatPaper, fontSize = size.sp, lineHeight = (size + 5).sp,
        style = androidx.compose.ui.text.TextStyle(shadow = if (compact) Shadow(Color.Black, blurRadius = 4f) else null))
}

@Composable
private fun ChatAction(label: String, onClick: () -> Unit) {
    Text(label, modifier = Modifier.clip(RoundedCornerShape(18.dp)).background(Color(0xFF393057))
        .pointerHoverIcon(PointerIcon.Hand).clickable(role = Role.Button, onClick = onClick)
        .padding(horizontal = 12.dp, vertical = 9.dp), color = chatPaper, fontSize = 12.sp,
        maxLines = 1, fontWeight = FontWeight.SemiBold)
}

// The general thumbnail transport bounds bytes, dimensions and concurrency and
// sends no credentials. Keep a much smaller pixel cap and a room-agnostic LRU
// of public emote art only. No chat messages or user IDs are cached here.
private object ChatEmoteImages {
    private val slots = Array(4) { Mutex() }
    private val images = LinkedHashMap<String, ImageBitmap?>(128, .75f, true)
    suspend fun load(id: String): ImageBitmap? {
        val url = chatEmoteUrl(id) ?: return null
        return slots[id.hashCode() and 3].withLock {
            synchronized(images) { if (images.containsKey(id)) return images[id] }
            val image = fetchThumbnail(url)?.takeIf { it.width <= 128 && it.height <= 128 }
            synchronized(images) {
                images[id] = image
                if (images.size > 128) images.remove(images.keys.first())
            }
            image
        }
    }
}
