package thysttv

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopSettingsTest {
    private fun withStore(test: (DesktopSettingsStore, Path) -> Unit) {
        val dir = Files.createTempDirectory("thysttv-prefs-test-")
        try {
            val file = dir.resolve("settings-v1.txt")
            test(DesktopSettingsStore(file), file)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun missingSettingsUseDefaultsWithoutWriting() = withStore { store, file ->
        val prefs = store.load()
        assertEquals(DesktopSettings(100, 100, ChatMode.Shade, ChatFontSize.Normal, false, false), prefs)
        assertFalse(prefs.muted)
        assertFalse(Files.exists(file))
    }

    @Test
    fun muteAndRepeatedZeroPreserveExactVolumeAcrossRestart() = withStore { store, file ->
        val prefs = DesktopSettings(volume = 29)
        val muted = prefs.toggleMute().withVolume(0)
        assertTrue(muted.muted)
        assertEquals(0, muted.volume)
        assertEquals(29, muted.lastNonZeroVolume)
        assertTrue(store.save(muted))
        val restored = DesktopSettingsStore(file).load().toggleMute()
        assertEquals(29, restored.volume)
        assertEquals(29, restored.lastNonZeroVolume)
        assertEquals(27, restored.withVolume(27).toggleMute().toggleMute().volume)
    }

    @Test
    fun outOfRangeAndInconsistentLevelsAreNormalized() {
        assertEquals(100, DesktopSettings().withVolume(Int.MAX_VALUE).volume)
        assertEquals(0, DesktopSettings().withVolume(Int.MIN_VALUE).volume)
        assertEquals(1, DesktopSettings(volume = 0, lastNonZeroVolume = -1).toggleMute().volume)
        assertEquals(100, DesktopSettings(volume = 0, lastNonZeroVolume = 101).toggleMute().volume)
        assertEquals(49, DesktopSettings(volume = 49, lastNonZeroVolume = 2).normalized().lastNonZeroVolume)
        for (volume in 1..100) {
            val current = DesktopSettings().withVolume(volume)
            assertEquals(current, current.toggleMute().toggleMute())
        }
    }

    @Test
    fun allModesAndSizesRoundTripWithReplacementAndNoLeftoverFiles() = withStore { store, file ->
        for (mode in ChatMode.entries) for (size in ChatFontSize.entries) {
            val custom = DesktopSettings(47, 47, mode, size, timestamps = true, spoilerShield = true, evenSound = true, captions = true, chatInput = false,
                pictureFit = PictureFit.Stretch, chatShade = 40, chatBold = true, chatRows = true, chatFades = true, emoteSize = EmoteSize.Large, rewindKeep = RewindKeep.TwoHours, language = AppLanguage.TraditionalChinese, subNotices = false, miniChat = true,
                favoriteNotices = true, chatDelay = 12)
            assertTrue(store.save(custom))
            assertEquals(custom, DesktopSettingsStore(file).load())
        }
        assertTrue(store.save(DesktopSettings()))
        assertEquals(DesktopSettings(), store.load())
        assertEquals(listOf(file), Files.list(file.parent).use { it.toList() })
    }

    @Test
    fun malformedFieldsDoNotDiscardIndependentPreferences() = withStore { store, file ->
        Files.writeString(file, """
            thysttv-desktop-settings/1
            volume=-42
            lastNonZeroVolume=500
            chatMode=Ghost
            chatFontSize=ExtraLoud
            timestamps=yes
            spoilerShield=true
            unknown=ignored
        """.trimIndent())
        val prefs = store.load()
        assertEquals(DesktopSettings(volume = 0, lastNonZeroVolume = 100, spoilerShield = true), prefs)
        assertTrue(store.save(prefs))
        assertFalse("unknown" in Files.readString(file))

        Files.writeString(file, "thysttv-desktop-settings/1\r\nvolume=not-a-number\r\ntimestamps=true")
        assertEquals(DesktopSettings(timestamps = true), store.load())
    }

    @Test
    fun unknownHeaderAndOversizedInputReturnDefaults() = withStore { store, file ->
        Files.writeString(file, "unrelated/2\nvolume=5")
        assertEquals(DesktopSettings(), store.load())
        Files.writeString(file, "thysttv-desktop-settings/1\nvolume=5\n" + "x".repeat(4096))
        assertEquals(DesktopSettings(), store.load())
    }

    @Test
    fun writeFailureDoesNotDestroyExistingFile() = withStore { _, file ->
        Files.writeString(file, "keep")
        val invalid = DesktopSettingsStore(file.resolve("settings.txt"))
        assertFalse(invalid.save(DesktopSettings()))
        assertEquals("keep", Files.readString(file))
    }

    @Test
    fun theChatDelayStaysWithinItsRange() {
        assertEquals(30, DesktopSettings(chatDelay = 900).normalized().chatDelay)
        assertEquals(0, DesktopSettings(chatDelay = -5).normalized().chatDelay)
    }
}
