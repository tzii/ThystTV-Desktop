package thysttv

import java.awt.event.KeyEvent.*
import java.nio.file.Files
import kotlin.test.*

class ShortcutsTest {
    @Test fun usualKeysAreAllDifferentAndAllowed() {
        assertEquals(Shortcut.entries.size, Shortcut.entries.map { it.usual }.toSet().size)
        assertTrue(Shortcut.entries.all { ShortcutKeys.allowed(it.usual) })
        for (fixed in listOf(VK_SPACE, VK_F11, VK_LEFT, VK_RIGHT, VK_UP, VK_DOWN, VK_ESCAPE, VK_1, VK_4, VK_TAB, VK_ENTER, VK_SHIFT, VK_CONTROL)) assertFalse(ShortcutKeys.allowed(fixed), getKeyText(fixed))
    }

    @Test fun aKeyDoesOneThing() {
        val swapped = ShortcutKeys().with(Shortcut.Mute, VK_F)
        assertEquals(Shortcut.Mute, swapped.of(VK_F))
        assertEquals(Shortcut.Full, swapped.of(VK_M))
        assertEquals(ShortcutKeys(), swapped.with(Shortcut.Mute, VK_M))
        val none = ShortcutKeys().with(Shortcut.Mute, 0)
        assertNull(none.of(VK_M))
        assertNull(none.of(0))
        // Two without a key are fine, and a free key can be taken.
        assertEquals(Shortcut.Full, none.with(Shortcut.Full, 0).with(Shortcut.Full, VK_M).of(VK_M))
    }

    @Test fun theyAreKept() {
        val keys = ShortcutKeys().with(Shortcut.Play, VK_P).with(Shortcut.Mini, 0)
        val file = Files.createTempDirectory("keys").resolve("settings.txt")
        assertTrue(DesktopSettingsStore(file).save(DesktopSettings(keys = keys)))
        assertEquals(keys, DesktopSettingsStore(file).load().keys)
        for (bad in listOf(null, "", "Play", "Play:x", "Play:32", "Nothing:80", "Play:70", "Play:80,Mute:80")) assertEquals(ShortcutKeys(), ShortcutKeys.read(bad), bad)
    }

    @Test fun aKeyChosenBeforeThereWasOneForTheChatIsKept() {
        assertEquals(VK_C, Shortcut.Chat.usual)
        val keys = ShortcutKeys.read("Mute:$VK_C,Play:$VK_P")
        assertEquals(Shortcut.Mute, keys.of(VK_C))
        assertEquals(Shortcut.Play, keys.of(VK_P))
        assertEquals(Shortcut.Chat, keys.with(Shortcut.Chat, VK_H).of(VK_H))
    }
}
