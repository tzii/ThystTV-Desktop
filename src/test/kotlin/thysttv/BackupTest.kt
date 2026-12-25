package thysttv

import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BackupTest {
    private val data = Files.createTempDirectory("thysttv-backup")
    private val file = Files.createTempDirectory("thysttv-elsewhere").resolve("backup.json")
    private val backup = Backup(data)

    private fun fill(volume: Int) {
        DesktopSettingsStore(data.resolve("settings-v1.txt")).save(DesktopSettings(volume = volume, theme = ThemeChoice.Light))
        data.resolve("twitch-session-v1.bin").writeText("secret sign-in")
        data.resolve("twitch-downloads-v1.json").writeText("downloads on this PC")
    }

    @Test fun savesEverythingButTheSignInAndWhatBelongsToThisPc() {
        fill(40)
        ChatLayoutStore(data.resolve("chat-layouts")).save("sample", DesktopChatLayout(.2f, .3f, 1f))
        MultiGroupStore(data.resolve(MultiGroupStore.FILE_NAME)).save(
            MultiGroups().create("Squad", listOf(MultiGroupMember("1", "alice", "Alice")), id = "squad"),
        )
        assertTrue(backup.save(file))
        val text = file.readText()
        assertFalse("secret" in text || "downloads on this PC" in text)
        assertTrue("volume=40" in text && "chat-layouts/channel-" in text && MultiGroupStore.FILE_NAME in text)
    }

    @Test fun theNextStartReplacesWhatIsThere() {
        fill(40)
        val layouts = ChatLayoutStore(data.resolve("chat-layouts"))
        layouts.save("sample", DesktopChatLayout(.2f, .3f, 1f))
        val groups = MultiGroupStore(data.resolve(MultiGroupStore.FILE_NAME))
        val savedGroups = MultiGroups().create("Squad", listOf(MultiGroupMember("1", "alice", "Alice")), id = "squad")
        groups.save(savedGroups)
        backup.save(file)
        fill(90)
        layouts.save("other", DesktopChatLayout(.5f, .5f, 1f))
        groups.save(MultiGroups())
        data.resolve("watch-stats-v1.txt").writeText("newer than the backup")
        assertTrue(backup.restoreLater(file))
        val settings = DesktopSettingsStore(data.resolve("settings-v1.txt"))
        assertEquals(90, settings.load().volume, "Nothing changes while the app still runs")

        assertEquals(true, Backup(data).finishRestore())
        assertEquals(40, settings.load().volume)
        assertEquals(ThemeChoice.Light, settings.load().theme)
        assertEquals(.3f, layouts.load("sample")?.y)
        assertEquals(null, layouts.load("other"))
        assertEquals(savedGroups, groups.load())
        assertFalse(data.resolve("watch-stats-v1.txt").exists())
        assertEquals("secret sign-in", data.resolve("twitch-session-v1.bin").readText())
        assertTrue("volume=90" in backup.previous.readText())
        assertNull(Backup(data).finishRestore(), "Only once")
        assertTrue(data.listDirectoryEntries("restor*").isEmpty())
    }

    @Test fun aRestoreThatStoppedHalfwayIsFinishedAndKeepsTheOldCopy() {
        fill(40)
        backup.save(file)
        fill(90)
        backup.restoreLater(file)
        Backup(data).finishRestore()
        // The same again, as if the app had stopped after the first file.
        Files.copy(file, data.resolve("restoring-v1.json"))
        data.resolve("settings-v1.txt").deleteIfExists()
        assertEquals(true, Backup(data).finishRestore())
        assertEquals(40, DesktopSettingsStore(data.resolve("settings-v1.txt")).load().volume)
        assertTrue("volume=90" in backup.previous.readText())
    }

    @Test fun refusesOtherFilesAndNeverWritesOutsideItsFolder() {
        for (other in listOf("", "[]", "{}", "{\"format\":\"thysttv-desktop-backup/1\"}", "{\"format\":\"thysttv-desktop-backup/1\",\"files\":{\"other.txt\":\"x\"}}", "not json")) {
            file.writeText(other)
            assertFalse(backup.restoreLater(file), other)
        }
        data.resolve("chat-layouts").createDirectories()
        file.writeText("{\"format\":\"thysttv-desktop-backup/1\",\"files\":{\"library-v1.txt\":\"a\",\"../evil.txt\":\"b\"," +
            "\"chat-layouts/channel-../../evil.txt\":\"c\",\"twitch-session-v1.bin\":\"d\"}}")
        assertTrue(backup.restoreLater(file))
        assertEquals(true, backup.finishRestore())
        assertEquals(setOf("library-v1.txt", "chat-layouts", "before-restore.json"), data.listDirectoryEntries().map { it.name }.toSet())
        assertFalse(data.resolveSibling("evil.txt").exists())
    }
}
