package thysttv

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.launch
import java.awt.Desktop
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.net.URI
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** What the message being written answers or names. The message field and the card about a person share it. */
@Stable
internal class ChatComposing {
    /** Something is being written or answered. */
    val busy get() = draft.text.isNotEmpty() || reply != null

    var reply by mutableStateOf<TwitchChatLine?>(null)
    /** A name to put into the message. */
    var mention by mutableStateOf<String?>(null)
    /** An emote to put into the message. */
    var emote by mutableStateOf<String?>(null)
    /** Set when the message field should get the keyboard. */
    var asked = false
    /** Shows the message field for one message where it is switched off. */
    var open by mutableStateOf(false)
    /** Kept here, so that it is still there after the field was hidden. */
    var draft by mutableStateOf(TextFieldValue(""))

    fun answer(line: TwitchChatLine) { asked = true; open = true; reply = line }
    fun name(person: String) { asked = true; open = true; mention = person }
    fun use(name: String) { asked = true; open = true; emote = name }

    /** Nothing is being written any more. */
    fun rest() { if (draft.text.isBlank() && reply == null) open = false }
}

/** The colors Twitch gives people who haven't picked one. The same name always gets the same color. */
private val nameColors = intArrayOf(0xFF0000, 0x0000FF, 0x008000, 0xB22222, 0xFF7F50, 0x9ACD32, 0xFF4500, 0x2E8B57, 0xDAA520, 0xD2691E, 0x5F9EA0, 0x1E90FF, 0xFF69B4, 0x8A2BE2, 0x00FF7F)
internal fun defaultNameColor(name: String): Int = nameColors[Math.floorMod(name.lowercase().hashCode(), nameColors.size)]

/** Whether a message speaks to [login], with or without an @. */
internal fun chatNames(text: String, login: String): Boolean {
    var at = text.indexOf(login, ignoreCase = true)
    while (at >= 0 && login.isNotEmpty()) {
        val end = at + login.length
        if ((at == 0 || !text[at - 1].isNamePart()) && (end == text.length || !text[end].isNamePart())) return true
        at = text.indexOf(login, at + 1, ignoreCase = true)
    }
    return false
}

private fun Char.isNamePart() = isLetterOrDigit() || this == '_'

/** Addresses with https:// or www, and bare ones on the domains people post most. */
private val link = Regex("""(?i)(?<![\w@./:-])(?:https?://[^\s<>"]+|(?:[a-z0-9-]{1,63}\.){1,4}(?:com|tv|net|org|gg|be|io|me|co|app|live|de|fr|es|it|uk)(?:/[^\s<>"]*)?(?![\w.-]))""")

internal fun chatLinks(text: String): List<Pair<IntRange, String>> = link.findAll(text).mapNotNull { found ->
    val shown = found.value.trimEnd('.', ',', '!', '?', ';', ':', '\'', ')', ']')
    val url = if (shown.startsWith("http", true) && "://" in shown) shown else "https://$shown"
    if (isWebUrl(url)) found.range.first until found.range.first + shown.length to url else null
}.toList()

internal fun openInBrowser(url: String) { runCatching { Desktop.getDesktop().browse(URI(url)) } }

/** In the middle of the chat, but never outside the window. */
private object OverChat : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize) = IntOffset(
        (anchorBounds.center.x - popupContentSize.width / 2).coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0)),
        (anchorBounds.center.y - popupContentSize.height / 2).coerceIn(0, (windowSize.height - popupContentSize.height).coerceAtLeast(0)),
    )
}

private val day = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
internal fun shownDay(at: Instant): String = day.withLocale(textLocale).format(at.atZone(ZoneId.systemDefault()))

/** Something about the chat, on top of it. */
@Composable
private fun ChatCard(onClose: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val look = LocalLook.current
    Popup(OverChat, onClose, PopupProperties(focusable = true), onPreviewKeyEvent = { (it.key == Key.Escape).also { escape -> if (escape && it.type == KeyEventType.KeyDown) onClose() } }) {
        Column(Modifier.widthIn(max = 340.dp).heightIn(max = 380.dp).clip(RoundedCornerShape(12.dp)).background(look.raised).border(1.dp, look.line, RoundedCornerShape(12.dp)).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}

private fun copy(text: String) { runCatching { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null) } }

/** A message, what it answers and what others answered. Older ones may be gone from the chat already. */
@Composable
internal fun ChatThreadCard(line: TwitchChatLine, lines: List<TwitchChatLine>, composing: ChatComposing?, onClose: () -> Unit, message: @Composable (TwitchChatLine) -> Unit) {
    val look = LocalLook.current
    val thread = remember(line, lines) { chatThread(line, lines) }
    ChatCard(onClose) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("Conversation"), Modifier.weight(1f), color = look.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            ChatAction("✕", onClick = onClose)
        }
        LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth(), reverseLayout = true, verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.Bottom)) {
            items(thread.asReversed(), key = { it.id }) { message(it) }
            thread.first().reply?.takeIf { it.author.isNotEmpty() }?.let { earlier -> item("earlier") { Text("${earlier.author}  ${earlier.text}", color = look.quiet, fontSize = 13.sp, lineHeight = 18.sp) } }
        }
        val last = thread.lastOrNull { !it.removed }
        if (composing != null && last != null) ChatAction(tr("Reply to {0}", last.author)) { composing.answer(last); onClose() }
    }
}

/** An emote that was clicked. [scope] tells who can use one that isn't Twitch's. */
internal class ChatEmotePick(val name: String, val emote: ChatEmoteSpan, val scope: String)

/** The page of a 7TV, BTTV or FFZ emote and what the service is called, from the address of its picture. */
internal fun emotePage(url: String): Pair<EmoteService, String>? {
    val id = url.substringAfter("/emote/", "").substringBefore('/').takeIf { it.isNotEmpty() && it.all(Char::isLetterOrDigit) } ?: return null
    return when (url.removePrefix("https://").substringBefore('/')) {
        "cdn.7tv.app" -> EmoteService.SevenTv to "https://7tv.app/emotes/$id"
        "cdn.betterttv.net" -> EmoteService.BetterTtv to "https://betterttv.com/emotes/$id"
        "cdn.frankerfacez.com" -> EmoteService.FrankerFaceZ to "https://www.frankerfacez.com/emoticon/$id"
        else -> null
    }
}

internal fun emoteOriginText(origin: EmoteOrigin?): String = when {
    origin == null -> tr("Twitch emote")
    origin.type == "GLOBALS" || origin.type == "SMILIES" -> tr("Twitch emote for everyone")
    origin.owner.isEmpty() -> tr("Twitch emote")
    origin.type == "SUBSCRIPTIONS" -> if (origin.tier.isEmpty() || origin.tier == "1") tr("For subscribers of {0}", origin.owner) else tr("For subscribers of {0}, tier {1}", origin.owner, origin.tier)
    origin.type == "FOLLOWER" -> tr("For followers of {0}", origin.owner)
    origin.type == "BITS_BADGE_TIERS" -> tr("For Bits given to {0}", origin.owner)
    else -> tr("Twitch emote of {0}", origin.owner)
}

@Composable
internal fun ChatEmoteCard(
    picks: List<ChatEmotePick>, animate: Boolean, ticker: ChatTicker, composing: ChatComposing?, onClose: () -> Unit,
    load: suspend (String) -> EmoteOrigin? = { TwitchGql().emoteOrigin(it) },
) {
    val look = LocalLook.current
    ChatCard(onClose) {
        for (pick in picks) key(pick.name) {
            val page = pick.emote.url?.let(::emotePage)
            val origin by produceState<EmoteOrigin?>(null, pick.emote.id) { if (pick.emote.url == null) value = try { load(pick.emote.id) } catch (_: HelixException) { null } }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(56.dp)) { EmotePicture(ChatEmote(pick.emote.url ?: chatEmoteUrl(pick.emote.id).orEmpty()), animate, ticker, Modifier.fillMaxSize()) }
                Column(Modifier.widthIn(max = 200.dp)) {
                    Text(pick.name, color = look.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(if (page != null) tr(pick.scope, page.first.label) else emoteOriginText(origin), color = look.quiet, fontSize = 12.sp, lineHeight = 16.sp)
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (composing != null) ChatAction(tr("Use")) { composing.use(pick.name); onClose() }
                ChatAction(tr("Copy name")) { copy(pick.name); onClose() }
                if (page != null) ChatAction(tr("Open on {0}", page.first.label)) { openInBrowser(page.second); onClose() }
                else origin?.login?.ifEmpty { null }?.let { login -> ChatAction(tr("Open {0} on Twitch", origin?.owner)) { openInBrowser("https://www.twitch.tv/${encode(login)}"); onClose() } }
            }
        }
    }
}

/** What a moderator can do about a message and who wrote it. */
@Composable
private fun ModeratorActions(line: TwitchChatLine, login: String, moderator: ChatModerator) {
    val scope = rememberCoroutineScope()
    var working by remember { mutableStateOf(false) }
    var said by remember { mutableStateOf<String?>(null) }
    var sure by remember { mutableStateOf(false) }
    var away by remember { mutableStateOf(false) }
    fun run(act: ModeratorAct, takesAway: Boolean? = null) {
        if (working) return
        working = true
        sure = false
        scope.launch {
            try {
                val text = moderator.act(act)
                said = text
                if (takesAway != null && text == act.done) away = takesAway
            } finally { working = false }
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (away) ChatAction(tr("Undo")) { run(ModeratorAct.unban(login, line.userId), false) }
        else {
            if (!line.removed) ChatAction(tr("Delete message")) { run(ModeratorAct.delete(line.id)) }
            ChatAction(tr("Time out 10 min")) { run(ModeratorAct.ban(login, 600, userId = line.userId), true) }
            ChatAction(if (sure) tr("Really ban?") else tr("Ban")) { if (sure) run(ModeratorAct.ban(login, null, userId = line.userId), true) else sure = true }
        }
    }
    said?.let { Text(it, color = LocalLook.current.quiet, fontSize = 12.sp) }
}

/** Who wrote a message, what else they said here, and what can be done with it. */
@Composable
internal fun ChatPersonCard(
    line: TwitchChatLine, lines: List<TwitchChatLine>, composing: ChatComposing?, onClose: () -> Unit,
    moderator: ChatModerator? = null, onThread: (() -> Unit)? = null, rules: ChatRulesStore = ChatRulesStore.shared,
    load: suspend () -> TwitchPerson? = { TwitchGql().person(line.userId, line.login) },
    message: @Composable (TwitchChatLine) -> Unit,
) {
    val look = LocalLook.current
    val person by produceState<TwitchPerson?>(null, line.userId, line.login) { value = try { load() } catch (_: HelixException) { null } }
    val login = line.login.ifBlank { person?.login.orEmpty() }
    val said = remember(lines, line) {
        lines.filter { !it.notice && (if (line.userId.isNotEmpty()) it.userId == line.userId else it.login == line.login) || login.isNotEmpty() && it.reply?.login.equals(login, true) }
            .ifEmpty { listOf(line) }.takeLast(100)
    }
    ChatCard(onClose) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                val picture by produceState<ImageBitmap?>(null, person?.picture) { value = person?.picture?.ifEmpty { null }?.let { fetchThumbnail(it) } }
                Box(Modifier.size(42.dp).clip(CircleShape).background(look.control)) { picture?.let { Image(it, null, Modifier.fillMaxSize()) } }
                Column(Modifier.weight(1f)) {
                    Text(if (login.isEmpty() || login.equals(line.author, true)) line.author else "${line.author} ($login)", color = look.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(person?.created?.let { tr("On Twitch since {0}", shownDay(it)) } ?: " ", color = look.quiet, fontSize = 12.sp, maxLines = 1)
                }
                ChatAction("✕", onClick = onClose)
            }
            LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth(), reverseLayout = true, verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.Bottom)) {
                items(said.asReversed(), key = { it.id }) { message(it) }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (composing != null && !line.removed) ChatAction(tr("Reply")) { composing.answer(line); onClose() }
                if (composing != null) ChatAction(tr("Mention")) { composing.name(login.ifEmpty { line.author }); onClose() }
                if (onThread != null) ChatAction(tr("Conversation"), onClick = onThread)
                if (login.isNotEmpty()) ChatAction(tr("Hide this person")) { rules.change(rules.rules.toggle(login)); onClose() }
                ChatAction(tr("Copy message")) { copy(line.text); onClose() }
                if (login.isNotEmpty()) ChatAction(tr("Open on Twitch")) { openInBrowser("https://www.twitch.tv/${encode(login)}"); onClose() }
            }
            if (moderator != null && moderator.over(line)) ModeratorActions(line, login.ifEmpty { line.author }, moderator)
    }
}

/** Who is in the chat. Twitch lists everyone with a role, but only some of the other viewers. */
@Composable
internal fun ViewerListDialog(login: String, load: suspend () -> ChannelViewers? = { TwitchGql().viewers(login) }, onClose: () -> Unit) {
    var attempt by remember { mutableIntStateOf(0) }
    var found by remember { mutableStateOf<ChannelViewers?>(null) }
    var status by remember { mutableStateOf(tr("Loading…")) }
    var query by remember { mutableStateOf("") }
    LaunchedEffect(attempt) {
        status = tr("Loading…")
        status = try {
            found = load()
            found?.let { tr("{0} in chat", NumberFormat.getIntegerInstance().format(it.count)) } ?: tr("Twitch has no list for this channel.")
        } catch (e: HelixException) {
            e.message.orEmpty()
        }
    }
    AlertDialog(onClose, title = { Text(tr("People in @{0}’s chat", login)) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(status, color = LocalLook.current.quiet, fontSize = 13.sp)
            OutlinedTextField(query, { query = it.take(60) }, Modifier.fillMaxWidth().keepTyping(), singleLine = true, placeholder = { Text(tr("Find a name")) })
            LazyColumn(Modifier.fillMaxWidth().height(320.dp)) {
                for ((label, names) in found?.groups.orEmpty()) {
                    val shown = names.filter { it.contains(query.trim(), true) }
                    if (shown.isEmpty()) continue
                    item(label) { Text("${tr(label)}  ${shown.size}", Modifier.padding(top = 8.dp, bottom = 4.dp), color = LocalLook.current.accent, fontSize = 13.sp, fontWeight = FontWeight.Bold) }
                    items(shown, key = { "$label/$it" }) { Text(it, Modifier.padding(vertical = 3.dp), fontSize = 14.sp) }
                }
            }
        }
    }, confirmButton = { TextButton(onClose) { Text(tr("Close")) } }, dismissButton = { TextButton({ attempt++ }) { Text(tr("Refresh")) } })
}
