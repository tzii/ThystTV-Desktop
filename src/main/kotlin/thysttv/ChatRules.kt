package thysttv

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.*
import java.nio.file.Path

/** Whose messages and which words don't show in any chat, and which words stand out. Kept on this PC only. */
internal data class ChatRules(val people: List<String> = emptyList(), val words: List<String> = emptyList(), val marked: List<String> = emptyList()) {
    val empty get() = people.isEmpty() && words.isEmpty() && marked.isEmpty()

    fun hides(login: String) = login.isNotEmpty() && people.any { it.equals(login, true) }
    fun toggle(login: String) = if (hides(login)) copy(people = people.filterNot { it.equals(login, true) }) else copy(people = cleaned(people + login, person = true))

    companion object {
        const val MOST = 300

        /** What the viewer typed, without what can't match and without doubles. */
        fun cleaned(all: List<String>, person: Boolean): List<String> = all.asSequence()
            .map { it.filterNot(Char::isISOControl).trim().replace(Regex("\\s+"), " ").take(60).let { text -> if (person) text.removePrefix("@").lowercase() else text } }
            .filter { it.isNotEmpty() && it.any { char -> char != '*' } && (!person || login.matches(it)) }.distinctBy { it.lowercase() }.toList().takeLast(MOST)

        private val login = Regex("[a-z0-9_]{1,25}")
    }
}

/** Keeps the rules for the whole app. Every open chat follows them at once. */
internal class ChatRulesStore(private val file: Path = LocalData.path("chat-rules-v1.json")) {
    private var state by mutableStateOf(load())
    val rules: ChatRules get() = state

    fun change(next: ChatRules) {
        val clean = ChatRules(ChatRules.cleaned(next.people, true), ChatRules.cleaned(next.words, false), ChatRules.cleaned(next.marked, false))
        if (clean == state) return
        state = clean
        val text = buildJsonObject {
            put("format", FORMAT)
            put("people", JsonArray(clean.people.map(::JsonPrimitive)))
            put("words", JsonArray(clean.words.map(::JsonPrimitive)))
            put("marked", JsonArray(clean.marked.map(::JsonPrimitive)))
        }.toString()
        if (!LocalData.write(file, text.toByteArray())) System.err.println("[thysttv] Could not save the chat rules")
    }

    private fun load(): ChatRules {
        val root = LocalData.json(file, 256 * 1024, FORMAT) ?: return ChatRules()
        fun list(key: String) = (root[key] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content }
        return ChatRules(ChatRules.cleaned(list("people"), true), ChatRules.cleaned(list("words"), false), ChatRules.cleaned(list("marked"), false))
    }

    companion object {
        private const val FORMAT = "thysttv-chat-rules/1"
        val shared by lazy { ChatRulesStore() }
    }
}

/**
 * Finds any of [words] in a text, all of them in one pass. They count as whole words, with * for whatever follows or
 * comes before. Languages that write without spaces have no such borders, so there a word is found anywhere.
 */
internal class WordFinder(words: List<String>) {
    private val pattern = words.takeIf { it.isNotEmpty() }?.sortedByDescending { it.length }?.joinToString("|") { word ->
        // The first place where a piece fits is as good as any later one, so all but the last never look for another.
        // Otherwise a rule with several * could keep the window busy for minutes with one long message.
        val pieces = word.split('*').filter { it.isNotEmpty() }
        val core = pieces.withIndex().joinToString("") { (at, piece) -> when (at) {
            0 -> Regex.escape(piece)
            pieces.lastIndex -> "[\\p{L}\\p{N}_]*?" + Regex.escape(piece)
            else -> "(?>[\\p{L}\\p{N}_]*?" + Regex.escape(piece) + ")"
        } }
        val before = if (word.startsWith('*') || !bordered(word.trim('*').first())) "" else "(?<![\\p{L}\\p{N}_])"
        val after = if (word.endsWith('*') || !bordered(word.trim('*').last())) "" else "(?![\\p{L}\\p{N}_])"
        "$before$core$after"
    }?.toRegex(RegexOption.IGNORE_CASE)

    fun finds(text: String) = pattern != null && pattern.containsMatchIn(text)

    private fun bordered(char: Char) = Character.isLetterOrDigit(char) && when (Character.UnicodeScript.of(char.code)) {
        Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA, Character.UnicodeScript.THAI, Character.UnicodeScript.LAO,
        Character.UnicodeScript.KHMER, Character.UnicodeScript.MYANMAR -> false
        else -> true
    }
}

/** What [rules] mean for the messages of one chat. Each message is only looked at once, however often the list changes. */
internal class ChatSieve(private val rules: ChatRules) {
    /** [shown] is null for a message that is hidden. */
    private class Seen(val line: TwitchChatLine, val shown: TwitchChatLine?, val marked: Boolean)
    private val people = rules.people.toHashSet()
    private val hidden = WordFinder(rules.words)
    private val marked = WordFinder(rules.marked)
    private val seen = HashMap<String, Seen>()

    private fun hides(login: String, author: String, text: String) = login.ifEmpty { author }.lowercase() in people || hidden.finds(text)

    private fun look(line: TwitchChatLine): Seen = seen[line.id]?.takeIf { it.line === line || it.shown === line } ?: run {
        val shown = when {
            line.notice -> line
            hides(line.login, line.author, line.text) -> null
            // An answer to something hidden doesn't bring it back.
            line.reply != null && hides(line.reply.login, line.reply.author, line.reply.text) -> line.copy(reply = line.reply.copy(author = "", text = ""))
            else -> line
        }
        Seen(line, shown, shown != null && !line.notice && marked.finds(line.text)).also { seen[line.id] = it }
    }

    fun shown(lines: List<TwitchChatLine>): List<TwitchChatLine> {
        if (rules.empty) return lines
        if (seen.size > lines.size * 2 + 200) lines.mapTo(HashSet()) { it.id }.let { seen.keys.retainAll(it) }
        if (lines.all { look(it).shown === it }) return lines
        return lines.mapNotNull { look(it).shown }
    }

    fun marks(line: TwitchChatLine) = rules.marked.isNotEmpty() && look(line).marked
}

/** The three lists, in the settings. */
@Composable
internal fun ChatRulesSetting(store: ChatRulesStore = ChatRulesStore.shared) {
    val rules = store.rules
    WordList(tr("Words that stand out"), tr("Besides your own name. A * stands for any letters, as in win*"), tr("Add a word"), rules.marked) { store.change(rules.copy(marked = it)) }
    SettingLine()
    WordList(tr("Hidden words"), tr("Messages with them don’t show"), tr("Add a word"), rules.words) { store.change(rules.copy(words = it)) }
    SettingLine()
    WordList(tr("Hidden people"), tr("In every channel, and only for you. Clicking a name in the chat hides someone too"), tr("Add a name"), rules.people) { store.change(rules.copy(people = it)) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WordList(label: String, detail: String, hint: String, words: List<String>, change: (List<String>) -> Unit) = FoundSetting(label, detail) {
    val look = LocalLook.current
    var typed by remember { mutableStateOf("") }
    fun add() { if (typed.isNotBlank()) { change(words + typed.split(',')); typed = "" } }
    Column(Modifier.fillMaxWidth().padding(vertical = 11.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, color = look.text, style = ThystType.label)
        Text(detail, color = look.quiet, style = ThystType.caption)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            TwitchInput(typed, hint, Modifier.widthIn(max = 260.dp).weight(1f, fill = false).semantics { contentDescription = "$label, $hint" }, { typed = it.take(200) }, ::add)
            TButton(tr("Add"), enabled = typed.isNotBlank(), onClick = ::add)
        }
        if (words.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (word in words) Row(
                Modifier.clip(ThystShape.pill).background(look.control).pointerHoverIcon(PointerIcon.Hand)
                    .clickable(role = Role.Button, onClickLabel = tr("Remove {0}", word)) { change(words - word) }.padding(start = 11.dp, end = 8.dp, top = 5.dp, bottom = 5.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(word, color = look.text, style = ThystType.caption)
                TIconGlyph(TIcon.Close, look.quiet, size = 10.dp)
            }
        }
    }
}
