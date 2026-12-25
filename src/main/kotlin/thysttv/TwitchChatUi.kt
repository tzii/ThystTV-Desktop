package thysttv

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

private val chatPaper @Composable get() = LocalLook.current.text
private val chatLilac @Composable get() = LocalLook.current.accent
private val chatQuiet @Composable get() = LocalLook.current.quiet
private val chatMint @Composable get() = LocalLook.current.good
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
        val composing = remember { ChatComposing() }
        LaunchedEffect(attempt, settings.removedMessages) {
            twitchChat(session, broadcasterId, keepRemoved = settings.removedMessages, history = {
                if (settings.recentMessages) chatLines(channelName, recentMessages(channelName.lowercase())) else emptyList()
            }).collect { state = it }
        }
        val canWrite = !compact && CHAT_WRITE_SCOPE in session.scopes
        val assets = rememberChatAssets(broadcasterId, settings, live = true)
        val people = chatPeople(settings)
        TwitchChatContent(state, channelName, onClose, {
            state = TwitchChatState()
            attempt++
        }, modifier, settings, compact,
            composer = if (canWrite) ({
                OwnChatComposer(session, broadcasterId, state, assets, people, settings, composing)
            }) else null, assets = assets, people = people, me = session.login, composing = composing.takeIf { canWrite },
            moderator = rememberModerator(session, broadcasterId))
    }
}

/** The channel's emotes and badges. While it is live, changes to its 7TV emotes show up right away. */
@Composable
internal fun rememberChatAssets(channelId: String, settings: DesktopSettings, live: Boolean): ChatAssets {
    var assets by remember(channelId) { mutableStateOf(ChatAssets()) }
    LaunchedEffect(channelId, settings.emoteServices) { assets = loadChatAssets(channelId, settings.emoteServices) }
    if (live) LaunchedEffect(channelId, assets.sevenTv != null) {
        assets.sevenTv?.let { set -> sevenTvUpdates(channelId, set).collect { assets = assets.with(it) } }
    }
    return assets
}

internal fun chatPeople(settings: DesktopSettings): SevenTvPeople? =
    if (EmoteService.SevenTv in settings.emoteServices && settings.sevenTvStyles) SevenTvPeople.shared else null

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
    people: SevenTvPeople? = null,
    /** The signed-in login. Messages that name it stand out. */
    me: String? = null,
    composing: ChatComposing? = null,
    moderator: ChatModerator? = null,
    rules: ChatRulesStore = ChatRulesStore.shared,
    replay: Boolean = false,
) {
    val sieve = remember(rules.rules) { ChatSieve(rules.rules) }
    @Suppress("NAME_SHADOWING")
    val state = remember(state, settings.subNotices, sieve) {
        val lines = sieve.shown(if (settings.subNotices) state.lines else state.lines.filterNot { it.passing })
        if (lines === state.lines) state else state.copy(lines = lines)
    }
    var picked by remember { mutableStateOf<TwitchChatLine?>(null) }
    var thread by remember { mutableStateOf<TwitchChatLine?>(null) }
    var emote by remember { mutableStateOf<List<ChatEmotePick>?>(null) }
    if (people != null) LaunchedEffect(people, state.lines) { people.seen(state.lines.mapTo(LinkedHashSet()) { it.userId }) }
    val list = rememberLazyListState()
    val ticker = rememberChatTicker()
    val place = LocalChatPlace.current
    val arrivals = remember(replay) { ChatArrivals() }
    remember(state.lines, arrivals) { arrivals.see(state.lines, resetOnRewind = replay) }
    // The list keeps its place by message, so without this a new message would leave it one line behind.
    var following by remember { mutableStateOf(true) }
    LaunchedEffect(replay) { following = true }
    LaunchedEffect(list) {
        snapshotFlow { list.isScrollInProgress to list.canScrollBackward }.collect { (moving, away) -> if (moving) following = !away }
    }
    SideEffect { if (following && !list.isScrollInProgress) list.requestScrollToItem(0) }
    val fades = place.fade != null && !place.inUse && !place.revealed && following && composing?.busy != true
    var gone by remember { mutableStateOf(emptySet<String>()) }
    LaunchedEffect(fades, state.lines) {
        while (fades) {
            gone = state.lines.mapNotNullTo(HashSet()) { line -> line.id.takeIf(arrivals::gone) }
            delay(arrivals.next(state.lines) ?: break)
        }
        if (!fades) gone = emptySet()
    }
    SideEffect { place.fade?.empty = fades && state.online && state.lines.all { it.id in gone } }
    val striped = settings.chatRows && !place.floats
    val shape = RoundedCornerShape(14.dp)
    val panelModifier = if (compact) modifier else modifier.clip(shape).background(LocalLook.current.card)
    Column(panelModifier.fillMaxSize().padding(if (compact) 4.dp else 12.dp)) {
        if (!compact) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(if (composer == null) tr("Live chat, read only") else tr("Live chat"), color = chatQuiet, style = ThystType.overline)
                    Text(channelName, color = chatPaper, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                ChatAction(tr("Close"), onClick = onClose)
            }
        }
        if (!compact || !state.online) {
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(6.dp).background(if (state.online) chatMint else chatLilac, CircleShape))
                Text(state.status, Modifier.weight(1f), color = if (state.online) chatMint else chatPaper,
                    fontSize = 12.sp, lineHeight = 16.sp)
                if (state.stopped) ChatAction(tr("Retry"), onClick = retry)
            }
        }
        if (!compact) Box(Modifier.height(1.dp).fillMaxWidth().background(LocalLook.current.line))
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (state.lines.isEmpty() && state.online && !compact) {
                Text(tr("Waiting for new messages…"), Modifier.align(Alignment.Center), fontSize = 13.sp, color = chatQuiet)
            }
            // Index 0 is the newest line. The key preserves the reader's anchor
            // when older messages are in view, without per-message scroll jobs.
            LazyColumn(Modifier.fillMaxSize().then(if (compact) Modifier.fadingTop() else Modifier), state = list, reverseLayout = true,
                verticalArrangement = Arrangement.spacedBy(if (striped) 0.dp else 6.dp, Alignment.Bottom),
                contentPadding = PaddingValues(vertical = 8.dp)) {
                items(state.lines.asReversed(), key = { it.id }) { row ->
                    val away = row.id in gone
                    val seen by animateFloatAsState(if (away) 0f else 1f, tween(if (away) 900 else 200))
                    Box(Modifier.graphicsLayer { alpha = seen }.then(if (!striped) Modifier else Modifier.clip(ThystShape.xs)
                        .background(if (arrivals.odd(row.id)) LocalLook.current.text.copy(alpha = .05f) else Color.Transparent).padding(horizontal = 5.dp, vertical = 3.dp))) {
                        ChatLineText(row, settings, compact, assets, people?.get(row.userId), ticker, me, onThread = { thread = row }, onEmote = { emote = it }, stands = sieve.marks(row)) { picked = row }
                    }
                }
            }
            picked?.let { row ->
                val talk = remember(row, state.lines) { row.reply != null || chatThread(row, state.lines).size > 1 }
                ChatPersonCard(row, state.lines, composing, { picked = null }, moderator, if (talk) ({ picked = null; thread = row }) else null, rules) { line ->
                    ChatLineText(line, settings, false, assets, people?.get(line.userId), ticker, me)
                }
            }
            thread?.let { row ->
                ChatThreadCard(row, state.lines, composing, { thread = null }) { line -> ChatLineText(line, settings, false, assets, people?.get(line.userId), ticker, me, quote = false) }
            }
            emote?.let { ChatEmoteCard(it, settings.animatedEmotes, ticker, composing, { emote = null }) }
            if (!following && state.lines.isNotEmpty()) {
                Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 5.dp)) {
                    ChatAction(tr("Jump to latest")) { following = true }
                }
            }
        }
        // An answer opens the field also where it is switched off, until the message is sent or given up.
        if (composer != null && (settings.chatInput || composing?.open == true)) composer()
    }
}

/** Old messages fade out at the top instead of being cut through. */
private fun Modifier.fadingTop() = graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
    drawContent()
    val end = 28.dp.toPx()
    drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black), endY = end), size = Size(size.width, end), blendMode = BlendMode.DstIn)
}

/** What a chat lies on: a surface of its own, a shaded picture or the bare picture. */
internal enum class ChatGround { Surface, Shade, Picture }

/** [inUse] while the pointer is on the chat; until then only the messages should catch the eye. */
internal data class ChatPlace(
    val ground: ChatGround = ChatGround.Surface, val inUse: Boolean = true, val floats: Boolean = false,
    /** Set where old messages go away. They are back while the chat is [inUse] or [revealed]. */
    val fade: ChatFade? = null, val revealed: Boolean = false,
)

/** Tells what is around the messages that all of them have gone. */
@Stable
internal class ChatFade { var empty by mutableStateOf(false) }

/** When each message came and which one it was, for fading and for the shading of every other row. */
internal class ChatArrivals(private val clock: () -> Long = { System.nanoTime() / 1_000_000L }) {
    private class Arrival(val at: Long, val odd: Boolean)
    private val known = HashMap<String, Arrival>()
    private var count = 0L

    fun see(lines: List<TwitchChatLine>, resetOnRewind: Boolean = false) {
        val at = clock()
        if (resetOnRewind) {
            val shown = lines.mapTo(HashSet(lines.size * 2)) { it.id }
            known.keys.retainAll(shown)
        }
        for (line in lines) if (line.id !in known) known[line.id] = Arrival(at, count++ % 2 == 1L)
        if (!resetOnRewind && known.size > lines.size * 2 + 200) lines.mapTo(HashSet()) { it.id }.let { shown -> known.keys.retainAll(shown) }
    }

    fun odd(id: String) = known[id]?.odd == true
    fun gone(id: String) = known[id]?.let { clock() - it.at >= FADE_AFTER_MS } == true

    /** How long until the next message goes, or null when none is left that could. */
    fun next(lines: List<TwitchChatLine>): Long? {
        val now = clock()
        return lines.mapNotNull { known[it.id]?.let { seen -> seen.at + FADE_AFTER_MS - now } }.filter { it > 0 }.minOrNull()
    }

    companion object { const val FADE_AFTER_MS = 10_000L }
}

internal val LocalChatPlace = compositionLocalOf { ChatPlace() }

/** What the word being typed could become: ":name" finds emotes and "@name" finds people in the chat. */
internal fun chatCompletions(draft: String, emotes: Collection<String>, lines: List<TwitchChatLine>, commands: Boolean = false): List<String> {
    val word = draft.substringAfterLast(' ')
    val typed = word.drop(1)
    return when {
        commands && draft.startsWith("/") && ' ' !in draft -> ChatCommand.names.filter { it.startsWith(draft, true) && !it.equals(draft, true) }.take(8)
        word.startsWith(":") && typed.length >= 2 -> emotes.asSequence().filter { it.contains(typed, true) }
            .sortedWith(compareBy({ !it.startsWith(typed, true) }, { it.length }, { it })).take(8).toList()
        word.startsWith("@") && typed.isNotEmpty() -> lines.asReversed().asSequence().map { it.author }
            .filter { it.isNotEmpty() && it.startsWith(typed, true) && !it.equals(typed, true) }.distinct().take(8).map { "@$it" }.toList()
        else -> emptyList()
    }
}

/** The message field with everything this account can send in the channel. */
@Composable
internal fun OwnChatComposer(
    session: TwitchSession, broadcasterId: String, state: TwitchChatState, assets: ChatAssets, people: SevenTvPeople?, settings: DesktopSettings, composing: ChatComposing,
) {
    LaunchedEffect(people, session.userId) { people?.seen(listOf(session.userId)) }
    LaunchedEffect(Unit) { RecentEmotes.shared.load() }
    TwitchChatComposer(
        session.login, state.online, rememberEmoteGroups(session, broadcasterId, assets, people?.get(session.userId)?.emotes.orEmpty()), state.lines,
        RecentEmotes.shared, settings.animatedEmotes, composing, state.rules, commands = BAN_SCOPE in session.scopes,
    ) { draft ->
        ChatCommand.read(draft).act?.takeIf { draft.startsWith('/') }?.let { moderateChat(session, broadcasterId, it) }
            ?: sendTwitchChatMessage(session, broadcasterId, draft, replyTo = composing.reply?.id)
    }
}

@Composable
internal fun TwitchChatComposer(
    login: String,
    connected: Boolean,
    emotes: List<EmoteGroup> = emptyList(),
    lines: List<TwitchChatLine> = emptyList(),
    recent: RecentEmotes? = null,
    animate: Boolean = true,
    composing: ChatComposing = remember { ChatComposing() },
    rules: List<String> = emptyList(),
    /** Whether this account was signed in for moderator commands. */
    commands: Boolean = false,
    post: suspend (String) -> ChatSendResult,
) {
    val known = remember(emotes) { buildMap { for (group in emotes.asReversed()) putAll(group.emotes) } }
    var picking by remember { mutableStateOf(false) }
    val typing = remember { FocusRequester() }
    val field = composing.draft
    val draft = field.text
    var sending by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    var unconfirmed by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val message = draft.trim()
    fun problem(text: String) = if (commands && text.startsWith('/')) ChatCommand.read(text).problem else chatMessageError(text)
    val error = problem(message)
    val canSend = connected && !sending && error == null
    val completions = remember(field.selection, draft, known, lines) { if (field.selection.end == draft.length) chatCompletions(draft, known.keys, lines, commands) else emptyList() }
    fun complete(choice: String) {
        val text = draft.dropLast(draft.substringAfterLast(' ').length) + choice + " "
        if (text.length <= CHAT_DRAFT_LIMIT) composing.draft = TextFieldValue(text, TextRange(text.length))
    }
    fun add(emote: String) {
        val start = field.selection.min
        val before = draft.take(start).let { if (it.isEmpty() || it.endsWith(' ')) it else "$it " } + emote + " "
        val text = before + draft.drop(field.selection.max).trimStart()
        if (text.length <= CHAT_DRAFT_LIMIT) composing.draft = TextFieldValue(text, TextRange(before.length))
    }
    // The message shows up in the chat, so this doesn't have to stay.
    LaunchedEffect(result) { if (result == tr("Sent.")) { delay(2_500); result = null } }
    LaunchedEffect(composing.reply, composing.mention, composing.emote, sending) {
        if (sending) return@LaunchedEffect
        composing.mention?.let { add("@$it"); composing.mention = null }
        composing.emote?.let { add(it); composing.emote = null }
        if (composing.asked) { composing.asked = false; typing.requestFocus() }
    }
    fun submit() {
        // Guard here as well as in the button's enabled state: a queued second click can run before recomposition.
        val captured = composing.draft.text.trim()
        if (!connected || sending || problem(captured) != null) return
        sending = true
        unconfirmed = null
        result = tr("Sending…")
        scope.launch {
            try {
                when (val sent = post(captured)) {
                    ChatSendResult.Sent -> { composing.draft = TextFieldValue(""); composing.reply = null; result = tr("Sent."); recent?.sent(captured) { it in known }; composing.rest() }
                    is ChatSendResult.Done -> { composing.draft = TextFieldValue(""); result = sent.text; composing.rest() }
                    is ChatSendResult.Rejected -> result = sent.text
                    is ChatSendResult.AwaitingConfirmation -> { unconfirmed = captured; result = sent.text }
                }
            } finally {
                sending = false
            }
        }
    }
    val look = LocalLook.current
    val place = LocalChatPlace.current
    var focused by remember { mutableStateOf(false) }
    val awake = place.inUse || focused || picking || draft.isNotEmpty() || composing.reply != null
    val alive by animateFloatAsState(if (awake) 1f else 0f, tween(180))
    // On a picture everything needs a ground or a shadow of its own.
    val back = when (place.ground) {
        ChatGround.Surface -> look.control
        ChatGround.Shade -> Color.White.copy(alpha = .07f + .06f * alive)
        ChatGround.Picture -> Color(0xFF121114).copy(alpha = .30f + .36f * alive)
    }
    val lit = if (place.ground == ChatGround.Surface) null else Shadow(Color.Black, blurRadius = 4f)
    val hint = if (place.ground == ChatGround.Picture) look.text.copy(alpha = .82f) else look.quiet
    val small = ThystType.caption.copy(shadow = lit)
    Column(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        // Over the picture they are in the empty field instead, to take no room away from the messages.
        if (rules.isNotEmpty() && place.ground == ChatGround.Surface) {
            Text(rules.joinToString("  ·  "), Modifier.padding(horizontal = 4.dp), color = look.quiet, style = small, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        composing.reply?.let { answered ->
            Row(Modifier.fillMaxWidth().clip(ThystShape.sm).background(back).padding(start = 10.dp, end = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(tr("Replying to {0}: {1}", answered.author, answered.text), Modifier.weight(1f), color = look.text, style = small, maxLines = 1, overflow = TextOverflow.Ellipsis)
                TIconButton(TIcon.Close, tr("Cancel"), size = 28.dp, iconSize = 12.dp, tint = hint) { if (!sending) { composing.reply = null; composing.rest() } }
            }
        }
        if (completions.isNotEmpty()) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            val ticker = rememberChatTicker()
            for (choice in completions) ChatAction(choice, known[choice]?.let { emote -> { EmotePicture(emote, animate, ticker, Modifier.height(18.dp).width(22.dp)) } }) { complete(choice) }
        }
        BasicTextField(
            value = field,
            onValueChange = { next ->
                val value = next.text
                if (value.length <= CHAT_DRAFT_LIMIT && value.none { it.isISOControl() ||
                        it == '\u2028' || it == '\u2029' }) {
                    if (value != draft) result = null
                    composing.draft = next
                } else {
                    result = if (value.length > CHAT_DRAFT_LIMIT) tr("Keep chat messages to 500 characters.")
                        else tr("Chat messages must fit on one line.")
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(36.dp)
                .focusRequester(typing)
                .onFocusChanged {
                    if (focused && !it.isFocused && !picking && !sending) composing.rest()
                    focused = it.isFocused
                }
                .clip(ThystShape.sm)
                .background(back)
                .then(if (focused) Modifier.border(1.dp, look.accent.copy(alpha = .7f), ThystShape.sm) else Modifier)
                .semantics { contentDescription = tr("Send a chat message as @{0}", login) }
                .onPreviewKeyEvent { event ->
                    val pressed = event.type == KeyEventType.KeyDown
                    when (event.key) {
                        Key.Tab -> completions.isNotEmpty().also { if (it && pressed) complete(completions.first()) }
                        Key.Enter, Key.NumPadEnter -> true.also { if (pressed && message != unconfirmed) submit() }
                        Key.Escape -> (composing.reply != null && !sending).also { if (it && pressed) { composing.reply = null; composing.rest() } }
                        else -> false
                    }
                }.keepTyping(),
            singleLine = true,
            readOnly = sending,
            cursorBrush = androidx.compose.ui.graphics.SolidColor(look.accent),
            textStyle = ThystType.bodySmall.copy(color = look.text, shadow = lit),
            decorationBox = { input ->
                Row(
                    Modifier.fillMaxSize().padding(start = 11.dp, end = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (draft.isEmpty()) Text(
                            if (place.ground == ChatGround.Surface || rules.isEmpty()) tr("Send a message") else rules.joinToString(" · "),
                            color = hint, style = ThystType.bodySmall.copy(shadow = lit), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        input()
                    }
                    // At rest the text in the empty field gets its room.
                    if (emotes.isNotEmpty() && !sending && (place.ground == ChatGround.Surface || alive > 0f)) {
                        Box(Modifier.alpha(if (place.ground == ChatGround.Surface) 1f else alive)) {
                            EmoteButton(hint) { picking = true }
                            if (picking) EmotePicker(emotes, recent?.names.orEmpty(), animate, { add(it) }) { picking = false; typing.requestFocus() }
                        }
                    }
                    if (draft.isNotEmpty()) TIconButton(
                        icon = TIcon.Send,
                        contentDescription = if (message.isNotEmpty() && message == unconfirmed) tr("Send message again") else tr("Send message"),
                        highlight = canSend,
                        tint = if (canSend) null else hint.copy(alpha = 0.7f),
                        size = 30.dp,
                        iconSize = 15.dp,
                        strokeWidth = 2.0f,
                        shape = RoundedCornerShape(6.dp),
                        onClick = { if (canSend) submit() },
                    )
                }
            },
        )
        val notice = result ?: when {
            unconfirmed != null && message == unconfirmed -> tr("Check chat before resending this message.")
            message.isNotEmpty() && error != null -> error
            else -> null
        }
        if (notice != null) Text(notice, Modifier.padding(horizontal = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
            color = hint, style = small)
    }
}

@Composable
private fun ChatLineText(
    row: TwitchChatLine, settings: DesktopSettings, compact: Boolean, assets: ChatAssets, style: SevenTvStyle?, ticker: ChatTicker,
    me: String? = null, onThread: (() -> Unit)? = null, onEmote: ((List<ChatEmotePick>) -> Unit)? = null, quote: Boolean = true,
    /** It has a word that the viewer looks out for. */
    stands: Boolean = false, onPick: (() -> Unit)? = null,
) {
    val size = settings.chatFontSize.spSize
    val look = LocalLook.current
    val accent = look.readable(Color((row.color ?: defaultNameColor(row.author)) or 0xff000000.toInt()))
    val emotes = remember(row, assets.emotes, style) {
        val personal = style?.emotes.orEmpty()
        chatPictures(row.text, withThirdPartyEmotes(row.text, row.emotes, if (personal.isEmpty()) assets.emotes else assets.emotes + personal))
    }
    val badges = remember(row, assets.badges, style) {
        row.badges.mapNotNull { key -> assets.badges[key]?.let { key to it } } + listOfNotNull(style?.badge?.let { tr("7TV badge") to it })
    }
    val inline = mutableMapOf<String, InlineTextContent>()
    for (stack in (badges.map { listOf(it.second) } + emotes.map { it.urls(settings.animatedEmotes) }).distinct()) {
        val id = stack.joinToString(" ")
        key(id) {
            val images = stack.map { url -> key(url) { produceState(ChatImages.cached(url), url) { value = ChatImages.load(url) }.value } }
            if (images.firstOrNull() != null) {
                val height = if (badges.any { it.second == id }) size + 3 else ((size + 9) * settings.emoteSize.scale).roundToInt()
                val shown = images.filterNotNull()
                inline[id] = InlineTextContent(Placeholder((height * shown.maxOf { it.ratio.coerceIn(.25f, 6f) }).sp, height.sp,
                    PlaceholderVerticalAlign.TextCenter)) { description ->
                    val pressed = if (onEmote == null) null else emotes.firstOrNull { it.urls(settings.animatedEmotes) == stack }
                    Box(if (pressed == null) Modifier else Modifier.pointerHoverIcon(PointerIcon.Hand).pointerInput(row, assets, style) {
                        detectTapGestures { onEmote?.invoke(pressed.picks(row.text, assets, style)) }
                    }) { ChatPicture(shown, description, settings.animatedEmotes, ticker) }
                }
            }
        }
    }
    val paint = style?.paint?.takeIf { row.author.isNotEmpty() && !row.notice }
    if (paint != null) {
        val font = LocalTextStyle.current.merge(fontSize = size.sp, lineHeight = (size + 5).sp, fontWeight = FontWeight.Bold)
        val measurer = rememberTextMeasurer(0)
        val name = remember(row.author, font, measurer) { measurer.measure(row.author, font, maxLines = 1) }
        val width = with(LocalDensity.current) { (name.size.width + 2 * PAINT_MARGIN.dp.toPx()).toSp() }
        inline[NAME] = InlineTextContent(Placeholder(width, (size + 5).sp, PlaceholderVerticalAlign.TextCenter)) {
            PaintedName(name, accent, paint, compact, settings.animatedEmotes, ticker)
        }
    }
    val body = remember(row, settings.timestamps, settings.animatedEmotes, size, emotes, badges, look, paint) {
        buildAnnotatedString {
            if (settings.timestamps) {
                val timestamp = row.timestamp?.let(chatClock::format) ?: row.replayPositionMs?.let { ms ->
                    val seconds = ms / 1_000L
                    val minutes = (seconds / 60L).toString().padStart(2, '0')
                    "$minutes:${(seconds % 60L).toString().padStart(2, '0')}"
                }
                if (timestamp != null) withStyle(SpanStyle(color = look.quiet, fontSize = (size - 2).sp)) {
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
                withStyle(SpanStyle(color = look.good, fontWeight = FontWeight.Bold, fontSize = (size - 3).sp)) {
                    append(row.badge)
                    append(' ')
                }
            }
            if (row.author.isNotEmpty()) {
                if (paint != null) appendInlineContent(NAME, row.author)
                else withStyle(SpanStyle(color = accent, fontWeight = FontWeight.Bold)) { append(row.author) }
                append("  ")
            }
            var offset = 0
            for (emote in emotes) {
                appendWithLinks(row.text.substring(offset, emote.start), look.accent)
                val name = row.text.substring(emote.start, emote.end)
                val urls = emote.urls(settings.animatedEmotes)
                if (urls.isEmpty()) append(name) else appendInlineContent(urls.joinToString(" "), name)
                offset = emote.end
            }
            appendWithLinks(row.text.substring(offset), look.accent)
        }
    }
    val shadow = androidx.compose.ui.text.TextStyle(shadow = if (compact) Shadow(Color.Black, blurRadius = 4f) else null,
        textDecoration = if (row.removed) TextDecoration.LineThrough else null)
    val named = remember(row, me) { me != null && !row.notice && (row.reply?.login.equals(me, true) || chatNames(row.text, me)) }
    val marked = named || stands || row.label != null
    val click = if (onPick == null || row.notice || row.author.isEmpty() || row.userId.isEmpty() && row.login.isEmpty()) Modifier
        // Not clickable(), which would put every message between the buttons when moving with the Tab key.
        else Modifier.pointerHoverIcon(PointerIcon.Hand).pointerInput(row) { detectTapGestures { onPick() } }.semantics { onClick(tr("Show {0}", row.author)) { onPick(); true } }
    Column(
        (if (marked) Modifier.clip(RoundedCornerShape(6.dp)).background(look.accent.copy(alpha = if (named || stands) .3f else .14f)).padding(horizontal = 6.dp, vertical = 3.dp) else Modifier)
            .fillMaxWidth().then(click).alpha(if (row.removed) .6f else 1f),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        (if (row.removed) tr("Removed by a moderator") else row.label)?.let {
            Text(it, color = look.accent, fontSize = (size - 3).sp, lineHeight = size.sp, fontWeight = FontWeight.SemiBold, style = shadow.copy(textDecoration = null))
        }
        // Without a name it is an answer to something hidden.
        if (quote) row.reply?.takeIf { it.author.isNotEmpty() }?.let { reply ->
            val parentColor = look.readable(Color(defaultNameColor(reply.author) or 0xff000000.toInt()))
            Row(
                Modifier.fillMaxWidth().height(IntrinsicSize.Min).then(if (onThread == null) Modifier else Modifier.pointerHoverIcon(PointerIcon.Hand)
                    .pointerInput(row) { detectTapGestures { onThread() } }.semantics { onClick(tr("Show the conversation")) { onThread(); true } }).padding(bottom = 1.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.width(2.dp).fillMaxHeight().clip(ThystShape.pill).background(parentColor.copy(alpha = 0.65f)))
                Text(
                    buildAnnotatedString {
                        withStyle(SpanStyle(color = parentColor, fontWeight = FontWeight.SemiBold)) { append("↩ @${reply.author} ") }
                        withStyle(SpanStyle(color = look.quiet)) { append(reply.text) }
                    },
                    fontSize = (size - 1).sp,
                    lineHeight = (size + 2).sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = shadow.copy(textDecoration = null),
                )
            }
        }
        Text(body, Modifier.fillMaxWidth(), inlineContent = inline, color = if (row.notice) chatMint else chatPaper, fontSize = size.sp, lineHeight = (size + 5).sp,
            fontWeight = if (settings.chatBold) FontWeight.SemiBold else null, style = shadow)
    }
}

private fun AnnotatedString.Builder.appendWithLinks(text: String, color: Color) {
    var end = 0
    for ((range, url) in chatLinks(text)) {
        append(text.substring(end, range.first))
        withLink(LinkAnnotation.Url(url, TextLinkStyles(SpanStyle(color = color, textDecoration = TextDecoration.Underline))) { openInBrowser(url) }) { append(text.substring(range)) }
        end = range.last + 1
    }
    append(text.substring(end))
}

@Composable
internal fun ChatAction(label: String, picture: (@Composable () -> Unit)? = null, onClick: () -> Unit) {
    Row(Modifier.clip(RoundedCornerShape(18.dp)).background(LocalLook.current.let { if (it.light) it.control else it.controlHover })
        .pointerHoverIcon(PointerIcon.Hand).clickable(role = Role.Button, onClick = onClick)
        .padding(horizontal = 12.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        picture?.invoke()
        Text(label, color = chatPaper, fontSize = 12.sp, maxLines = 1, fontWeight = FontWeight.SemiBold)
    }
}

private const val NAME = "name"

/** One picture in a message: an emote and the overlay emotes on top of it. */
internal data class ChatPictureSpan(val start: Int, val end: Int, val emotes: List<ChatEmoteSpan>) {
    fun urls(animated: Boolean): List<String> = emotes.mapNotNull { emote ->
        emote.url ?: chatEmoteUrl(emote.id)?.let { if (animated) it.replace("/static/", "/default/") else it }
    }

    /** What to show about it when it is clicked, the emotes on top of it included. */
    fun picks(text: String, assets: ChatAssets, style: SevenTvStyle?): List<ChatEmotePick> = emotes.map { emote ->
        val name = text.substring(emote.start, emote.end)
        ChatEmotePick(name, emote, when {
            style?.emotes?.get(name)?.url == emote.url && emote.url != null -> word("{0} emote this person brought along")
            assets.channelEmotes[name]?.url == emote.url && emote.url != null -> word("{0} emote of this channel")
            else -> word("{0} emote for everyone")
        })
    }.distinctBy { it.name }
}

internal fun chatPictures(text: String, emotes: List<ChatEmoteSpan>): List<ChatPictureSpan> = buildList {
    for (emote in emotes) {
        val under = lastOrNull()?.takeIf { emote.overlay && text.substring(it.end, emote.start).isBlank() }
        if (under == null) add(ChatPictureSpan(emote.start, emote.end, listOf(emote)))
        else set(lastIndex, ChatPictureSpan(under.start, emote.end, under.emotes + emote))
    }
}

@Stable
internal class ChatTicker {
    var millis by mutableLongStateOf(0L)
    var visible by mutableIntStateOf(0)
}

/** One clock drives every animated emote, and it only runs while one is on screen. */
@Composable
internal fun rememberChatTicker(): ChatTicker {
    val ticker = remember { ChatTicker() }
    LaunchedEffect(ticker.visible > 0) {
        while (ticker.visible > 0) {
            ticker.millis = System.nanoTime() / 1_000_000L
            delay(33)
        }
    }
    return ticker
}

@Composable
internal fun KeepTicking(ticker: ChatTicker) = DisposableEffect(ticker) {
    ticker.visible++
    onDispose { ticker.visible-- }
}

@Composable
internal fun ChatPicture(images: List<ChatImage>, description: String?, animate: Boolean, ticker: ChatTicker) {
    if (animate && images.any { it.animated }) KeepTicking(ticker)
    // The clock is read while drawing, so a new frame repaints the emote without recomposing the line.
    Canvas(Modifier.fillMaxSize().semantics { if (description != null) contentDescription = description }) {
        for (image in images) {
            val width = (size.height * image.ratio.coerceIn(.25f, 6f)).coerceAtMost(size.width)
            drawImage(image.frameAt(if (animate && image.animated) ticker.millis else 0L), dstOffset = IntOffset(((size.width - width) / 2).roundToInt(), 0),
                dstSize = IntSize(width.roundToInt(), size.height.roundToInt()), filterQuality = FilterQuality.Medium)
        }
    }
}
