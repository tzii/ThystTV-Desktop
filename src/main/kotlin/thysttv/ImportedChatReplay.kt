package thysttv

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.*
import java.awt.Component
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.Reader
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JFileChooser
import javax.swing.filechooser.FileNameExtensionFilter

private const val REPLAY_LIMIT = 256L * 1024 * 1024
private const val MAX_POSTS = 500_000
private const val MAX_TIME = 604_800_000L // seven days
private const val MAX_JSON_VALUE = 32_768
private const val CONTEXT = 20_000L
private const val MAX_VISIBLE = 300
private val replayControls = Regex("[\\p{Cc}\\u202A-\\u202E\\u2066-\\u2069]")
private val replayColor = Regex("#[a-fA-F0-9]{6}")

internal fun chooseLocalChat(owner: Component): Path? {
    val picker = JFileChooser().apply {
        dialogTitle = "Attach chat replay to this video"
        isMultiSelectionEnabled = false
        fileSelectionMode = JFileChooser.FILES_ONLY
        isAcceptAllFileFilterUsed = false
        fileFilter = FileNameExtensionFilter("ThystTV chat export (.json)", "json")
    }
    return if (picker.showOpenDialog(owner) == JFileChooser.APPROVE_OPTION) picker.selectedFile?.toPath() else null
}

/** Positions are relative to the selected recording. No replay data is uploaded or persisted. */
internal class ImportedChatReplay private constructor(private val messages: List<Entry>, /** Set only when images may be loaded. */ val channelId: String) {
    private data class Entry(val at: Long, val line: TwitchChatLine)
    internal data class Window(val start: Int, val end: Int)

    val messageCount get() = messages.size

    fun window(atMillis: Long): Window {
        if (atMillis !in 0L..MAX_TIME) return Window(0, 0)
        val end = firstAtOrAfter(atMillis + 1)
        return Window(maxOf(0, end - MAX_VISIBLE, firstAtOrAfter((atMillis - CONTEXT).coerceAtLeast(0))), end)
    }

    private fun firstAtOrAfter(millis: Long): Int {
        var low = 0
        var high = messages.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (messages[mid].at < millis) low = mid + 1 else high = mid
        }
        return low
    }

    fun visible(window: Window): List<TwitchChatLine> =
        messages.subList(window.start, window.end).map { it.line.copy(replayPositionMs = it.at) }

    companion object {
        /** With [images], Twitch's own emotes and badges are shown. An imported file never causes a request by itself. */
        internal fun open(path: Path, images: Boolean = false): ImportedChatReplay {
            require(path.fileName?.toString()?.endsWith(".json", ignoreCase = true) == true)
            val requested = path.toAbsolutePath().normalize()
            require(requested.toUri().rawAuthority == null)
            val file = requested.toRealPath()
            require(file.toUri().rawAuthority == null && Files.isRegularFile(file) && Files.size(file) in 1..REPLAY_LIMIT)
            val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            return Files.newInputStream(file).use { stream ->
                InputStreamReader(LimitedReplayInput(stream), decoder).buffered().use { read(it, images) }
            }
        }

        /** Android's exporter writes one root "comments" property per page. A normal
         * JsonObject would silently keep only the final page. Read the root as a stream. */
        internal fun read(reader: Reader, images: Boolean = false): ImportedChatReplay {
            val input = ReplayJson(reader)
            val android = ArrayList<Entry>()
            val local = ArrayList<Entry>()
            var androidSeen = false
            var start: Long? = null
            var format: String? = null
            var localSeen = false
            var count = 0
            var channel = ""
            input.objectEntries { name ->
                when (name) {
                    "startTime" -> {
                        require(start == null)
                        start = input.value()?.seconds()
                            ?.takeIf { it in 0..MAX_TIME } ?: throw IOException("Invalid chat start time")
                    }
                    "video" -> if (!images) input.skip() else channel = (input.value() as? JsonObject)?.str("channelId")?.takeIf { it.length in 1..20 && it.all(Char::isDigit) }.orEmpty()
                    "comments" -> {
                        androidSeen = true
                        input.arrayEntries {
                            if (++count > MAX_POSTS) throw IOException("Too many chat messages")
                            androidEntry(input.value() as? JsonObject, images)?.let(android::add)
                        }
                    }
                    "format" -> {
                        require(format == null)
                        format = (input.value() as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
                            ?: throw IOException("Invalid chat format")
                    }
                    "messages" -> {
                        require(!localSeen)
                        localSeen = true
                        input.arrayEntries {
                            if (++count > MAX_POSTS) throw IOException("Too many chat messages")
                            localEntry(input.value() as? JsonObject, count)?.let(local::add)
                        }
                    }
                    else -> input.skip() // Embedded emote files and arbitrary URLs are never loaded.
                }
            }
            input.done()
            val adjusted = when {
                format == null && androidSeen && !localSeen -> android.mapNotNull { item ->
                    val relative = item.at - (start ?: 0L)
                    item.takeIf { relative >= 0L }?.copy(at = relative)
                }
                format == "thysttv-local-chat/1" && localSeen && !androidSeen && start == null -> local
                else -> throw IOException("Unsupported chat format")
            }
            if (adjusted.isEmpty()) throw IOException("No playable messages")
            return ImportedChatReplay(adjusted.distinctBy { it.line.id }.sortedBy(Entry::at), channel)
        }

        private fun androidEntry(comment: JsonObject?, images: Boolean): Entry? {
            comment ?: return null
            val offset = comment["contentOffsetSeconds"]?.seconds()?.takeIf { it in 0..MAX_TIME } ?: return null
            val id = comment.str("id")?.takeIf { it.length in 1..160 } ?: return null
            val commenter = comment["commenter"] as? JsonObject ?: return null
            val message = comment["message"] as? JsonObject ?: return null
            val parts = message["fragments"] as? JsonArray
            val emotes = ArrayList<ChatEmoteSpan>()
            val text = if (!parts.isNullOrEmpty()) buildString {
                for (part in parts) {
                    val fragment = part as? JsonObject ?: continue
                    // Cleaned here rather than as a whole, so the emote positions stay right.
                    val words = fragment.str("text").orEmpty().replace(replayControls, " ")
                    if (length + words.length > 2000) break
                    val emote = (fragment["emote"] as? JsonObject)?.str("emoteID")
                    if (emote != null && words.isNotBlank() && emotes.size < MAX_LINE_EMOTES && chatEmoteUrl(emote) != null)
                        emotes += ChatEmoteSpan(length, length + words.length, emote)
                    append(words)
                }
            } else message.str("text") ?: return null
            val author = commenter.str("displayName")?.clean(64) ?: commenter.str("login")?.clean(64) ?: return null
            val badges = (message["userBadges"] as? JsonArray).orEmpty().take(12).mapNotNull { row ->
                (row as? JsonObject)?.let { "${it.str("setID") ?: return@mapNotNull null}/${it.str("version").orEmpty()}" }?.takeIf { it.length <= 120 }
            }
            return entry(offset, id, author, text, message.str("userColor"), chatRole(badges.map { it.substringBefore('/') }))
                ?.let { if (!images) it else it.copy(line = it.line.copy(emotes = if (text.startsWith(" ")) emptyList() else emotes.filter { span -> span.end <= it.line.text.length }, badges = badges)) }
        }

        private fun localEntry(message: JsonObject?, index: Int): Entry? {
            message ?: return null
            val offset = (message["atMs"] as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)
                ?.longOrNull?.takeIf { it in 0..MAX_TIME } ?: return null
            val author = message.str("author") ?: return null
            val text = message.str("text") ?: return null
            return entry(offset, "local:$index", author, text, message.str("color"), null)
        }

        private fun entry(at: Long, id: String, author: String, text: String, color: String?, badge: String?): Entry? {
            return Entry(at, TwitchChatLine(id, "", author.clean(64) ?: return null,
                text.clean(2000) ?: return null, null, color?.takeIf(replayColor::matches)?.drop(1)?.toIntOrNull(16), badge))
        }

        private fun String.clean(limit: Int): String? =
            take(limit).replace(replayControls, " ").trim().takeIf(String::isNotEmpty)

        private fun JsonObject.str(name: String): String? =
            (get(name) as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content

        private fun JsonElement.seconds(): Long? =
            (this as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.longOrNull
                ?.takeIf { it in 0..(MAX_TIME / 1000L) }?.times(1000L)
    }
}

@Composable
internal fun ImportedChatReplayPanel(
    replay: ImportedChatReplay,
    position: StateFlow<Long>?,
    settings: DesktopSettings,
    modifier: Modifier = Modifier,
) {
    var assets by remember(replay.channelId) { mutableStateOf(ChatAssets()) }
    LaunchedEffect(replay.channelId, settings.thirdPartyEmotes) {
        if (replay.channelId.isNotEmpty()) assets = loadChatAssets(replay.channelId, settings.thirdPartyEmotes)
    }
    val windows = remember(replay, position) { position?.map(replay::window)?.distinctUntilChanged() }
    // Observe the actual media clock, not wall time. Pause, buffering, speed, and
    // either seek direction need no timers or catch-up work. A seek never leaks future rows.
    val visible = if (windows != null) {
        val window by windows.collectAsState(replay.window(position?.value ?: -1L))
        remember(replay, window) { replay.visible(window) }
    } else emptyList()
    TwitchChatContent(
        state = TwitchChatState(if (position == null) "Waiting for video…" else "Replay ready", visible, online = position != null),
        channelName = "Imported chat replay", onClose = {}, retry = {}, modifier = modifier,
        settings = settings.copy(timestamps = settings.timestamps && !settings.spoilerShield), compact = true, assets = assets,
    )
}

private class LimitedReplayInput(stream: InputStream) : FilterInputStream(stream) {
    private var read = 0L
    override fun read(): Int {
        val byte = super.read()
        if (byte >= 0 && ++read > REPLAY_LIMIT) throw IOException("Chat replay too large")
        return byte
    }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = super.read(b, off, minOf(len.toLong(), REPLAY_LIMIT - read + 1).toInt())
        if (n > 0) read += n
        if (read > REPLAY_LIMIT) throw IOException("Chat replay too large")
        return n
    }
}

/** Strict, bounded scanner for the Android format's duplicate root keys. Parse
 * one small comment at a time; large unknown assets are skipped without copying. */
private class ReplayJson(private val input: Reader) {
    private var peek = input.read().let { if (it == 0xFEFF) input.read() else it }
    private var chars = 0
    private fun char(out: StringBuilder? = null): Char {
        if (peek < 0) invalid()
        if (++chars and 4095 == 0 && Thread.currentThread().isInterrupted) throw InterruptedException()
        val taken = peek.toChar()
        if (out != null) {
            if (out.length >= MAX_JSON_VALUE) throw IOException("Chat entry too large")
            out.append(taken)
        }
        peek = input.read()
        return taken
    }

    private fun ws(out: StringBuilder? = null) {
        while (peek == 32 || peek == 9 || peek == 13 || peek == 10) char(out)
    }

    private fun take(token: Char, out: StringBuilder? = null) {
        if (peek != token.code) invalid()
        char(out)
    }

    private fun invalid(): Nothing = throw IOException("Invalid chat JSON")

    fun objectEntries(next: (String) -> Unit) {
        ws()
        take('{')
        ws()
        if (peek != '}'.code) {
            while (true) {
                val key = StringBuilder()
                string(key)
                val decoded = Json.parseToJsonElement(key.toString()).jsonPrimitive.content
                ws()
                take(':')
                ws()
                next(decoded)
                ws()
                if (peek != ','.code) break
                char()
                ws()
            }
        }
        take('}')
    }

    fun arrayEntries(next: () -> Unit) {
        ws()
        take('[')
        ws()
        if (peek != ']'.code) {
            while (true) {
                next()
                ws()
                if (peek != ','.code) break
                char()
                ws()
            }
        }
        take(']')
    }

    fun done() {
        ws()
        if (peek >= 0) invalid()
    }

    fun value(): JsonElement? {
        val value = StringBuilder()
        literal(0, value)
        return Json.parseToJsonElement(value.toString())
    }

    fun skip() = literal(0, null)

    private fun string(out: StringBuilder?) {
        take('"', out)
        while (peek != '"'.code) {
            if (peek < 32) invalid()
            if (char(out) == '\\') {
                when (char(out)) {
                    '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> Unit
                    'u' -> repeat(4) {
                        if (char(out) !in "0123456789abcdefABCDEF") invalid()
                    }
                    else -> invalid()
                }
            }
        }
        char(out)
    }

    private fun literal(depth: Int, out: StringBuilder?) {
        if (depth > 24) invalid()
        ws(out)
        when (peek) {
            '"'.code -> string(out)
            '{'.code, '['.code -> {
                val objectValue = char(out) == '{'
                val end = if (objectValue) '}' else ']'
                ws(out)
                if (peek != end.code) {
                    while (true) {
                        if (objectValue) {
                            string(out)
                            ws(out)
                            take(':', out)
                        }
                        literal(depth + 1, out)
                        ws(out)
                        if (peek != ','.code) break
                        char(out)
                        ws(out)
                    }
                }
                take(end, out)
            }
            't'.code -> "true".forEach { take(it, out) }
            'f'.code -> "false".forEach { take(it, out) }
            'n'.code -> "null".forEach { take(it, out) }
            else -> {
                fun digits() {
                    if (peek !in 48..57) invalid()
                    while (peek in 48..57) char(out)
                }
                if (peek == '-'.code) char(out)
                if (peek == '0'.code) char(out) else digits()
                if (peek == '.'.code) { char(out); digits() }
                if (peek == 'e'.code || peek == 'E'.code) {
                    char(out)
                    if (peek == '+'.code || peek == '-'.code) char(out)
                    digits()
                }
            }
        }
    }
}
