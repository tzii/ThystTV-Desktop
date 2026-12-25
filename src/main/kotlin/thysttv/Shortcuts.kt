package thysttv

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.*
import androidx.compose.ui.unit.dp
import java.awt.event.KeyEvent as Keys

/** What a key does in the player (and for [Pin], in the main window too). [usual] is its key until the viewer chooses another one. */
enum class Shortcut(private val text: String, val usual: Int) {
    Play(word("Play or pause"), Keys.VK_K), Back(word("Skip back"), Keys.VK_J), Forward(word("Skip ahead"), Keys.VK_L), Mute(word("Sound on or off"), Keys.VK_M),
    Full(word("Fullscreen"), Keys.VK_F), Mini(word("Mini player"), Keys.VK_I), Pin(word("Always on top"), Keys.VK_T), Picture(word("Save a picture"), Keys.VK_S),
    Chat(word("Show or hide chat"), Keys.VK_C);

    val label get() = tr(text)
}

/** The keys that were changed. Zero stands for none. */
data class ShortcutKeys(val changed: Map<Shortcut, Int> = emptyMap()) {
    fun key(shortcut: Shortcut) = changed[shortcut] ?: shortcut.usual
    fun of(code: Int): Shortcut? = if (code == 0) null else Shortcut.entries.firstOrNull { key(it) == code }

    /** A key does one thing only, so the two change places when another one has it. */
    fun with(shortcut: Shortcut, code: Int): ShortcutKeys {
        val other = of(code)?.takeIf { it != shortcut }
        val next = changed + (shortcut to code) + (if (other == null) emptyMap() else mapOf(other to key(shortcut)))
        return ShortcutKeys(next.filter { (key, value) -> value != key.usual })
    }

    fun text() = changed.entries.sortedBy { it.key }.joinToString(",") { "${it.key.name}:${it.value}" }

    companion object {
        /** Keys that do something else, or that only change other keys, can't be chosen. */
        fun allowed(code: Int) = code in Keys.VK_A..Keys.VK_Z || code == Keys.VK_0 || code in Keys.VK_5..Keys.VK_9 || code in Keys.VK_NUMPAD0..Keys.VK_DIVIDE ||
            code in Keys.VK_F1..Keys.VK_F9 || code == Keys.VK_F12 || code in Keys.VK_PAGE_UP..Keys.VK_HOME || code == Keys.VK_INSERT ||
            code in listOf(Keys.VK_COMMA, Keys.VK_PERIOD, Keys.VK_SLASH, Keys.VK_MINUS, Keys.VK_EQUALS, Keys.VK_SEMICOLON, Keys.VK_OPEN_BRACKET, Keys.VK_CLOSE_BRACKET,
                Keys.VK_BACK_SLASH, Keys.VK_BACK_QUOTE, Keys.VK_QUOTE, Keys.VK_PLUS, Keys.VK_NUMBER_SIGN, Keys.VK_LESS)

        fun read(text: String?): ShortcutKeys {
            var keys = ShortcutKeys()
            for (part in text.orEmpty().split(',')) {
                val shortcut = Shortcut.entries.find { it.name == part.substringBefore(':') } ?: continue
                val code = part.substringAfter(':', "").toIntOrNull()?.takeIf { it == 0 || allowed(it) } ?: continue
                keys = ShortcutKeys(keys.changed + (shortcut to code))
            }
            // A key may have been chosen for something else before there were these two.
            for (new in listOf(Shortcut.Pin, Shortcut.Chat)) if (new !in keys.changed && new.usual in keys.changed.values) keys = ShortcutKeys(keys.changed + (new to 0))
            // Written by hand, two could have the same key.
            val used = HashSet<Int>()
            return if (Shortcut.entries.map(keys::key).filter { it != 0 }.all(used::add)) ShortcutKeys(keys.changed.filter { (key, value) -> value != key.usual }) else ShortcutKeys()
        }
    }
}

internal fun keyName(code: Int): String = if (code == 0) tr("None") else Keys.getKeyText(code)

@Composable
internal fun ColumnScope.ShortcutSettings(keys: ShortcutKeys, change: (ShortcutKeys) -> Unit) {
    var waiting by remember { mutableStateOf<Shortcut?>(null) }
    for (shortcut in Shortcut.entries) {
        val name = keyName(keys.key(shortcut))
        SettingRow(shortcut.label, dense = true) {
            TButton(if (waiting == shortcut) tr("Press a key…") else name, ButtonVariant.Secondary,
                Modifier.onFocusChanged { if (!it.isFocused && waiting == shortcut) waiting = null }.onPreviewKeyEvent { event ->
                    if (waiting != shortcut || event.key == Key.Tab) return@onPreviewKeyEvent false
                    if (event.type == KeyEventType.KeyDown) when {
                        event.key == Key.Escape -> waiting = null
                        event.key == Key.Backspace || event.key == Key.Delete -> { change(keys.with(shortcut, 0)); waiting = null }
                        ShortcutKeys.allowed(event.key.nativeKeyCode) -> { change(keys.with(shortcut, event.key.nativeKeyCode)); waiting = null }
                    }
                    true
                }, active = waiting == shortcut, compact = true, description = "${shortcut.label}, $name") { waiting = if (waiting == shortcut) null else shortcut }
        }
    }
    SettingLine()
    FoundSetting(tr("Keys")) {
        Text(tr("Press Delete for no key. The space bar, F11, the arrows, Esc and 1 to 4 for several streams always work."), Modifier.padding(top = 12.dp, bottom = 10.dp),
            color = LocalLook.current.quiet, style = ThystType.caption)
    }
    if (keys.changed.isNotEmpty()) TButton(tr("Use the usual keys"), ButtonVariant.Subtle, compact = true) { change(ShortcutKeys()) }
}
