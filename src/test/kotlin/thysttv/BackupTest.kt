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

    @Test fun aNewChoiceSupersedesAnInterruptedRestoreExactlyOnceAndKeepsItsRollbackCopy() {
        val settings = DesktopSettingsStore(data.resolve("settings-v1.txt"))
        for (corrupt in listOf(false, true)) {
            fill(90)
            assertTrue(backup.save(backup.previous))
            val rollback = backup.previous.readText()
            val interrupted = data.resolve("restoring-v1.json")
            fill(25)
            assertTrue(backup.save(interrupted))
            if (corrupt) interrupted.writeText("damaged")
            fill(40)
            assertTrue(backup.save(file))
            fill(55)
            assertTrue(backup.restoreLater(file))
            assertEquals(2, data.listDirectoryEntries("restor*").size)
            assertEquals(true, Backup(data).finishRestore())
            assertEquals(40, settings.load().volume)
            assertEquals(rollback, backup.previous.readText())
            fill(70)
            assertNull(Backup(data).finishRestore())
            assertEquals(70, settings.load().volume)
            assertTrue(data.listDirectoryEntries("restor*").isEmpty())
        }
    }

    @Test fun retryNoticeExplainsHowToKeepEditsSinceAnInterruptedRestore() {
        fill(40)
        assertTrue(backup.save(file))
        fill(90)
        assertTrue(backup.save(backup.previous))
        val first = restoreNotice(backup.interrupted)
        assertTrue("current data" in first)
        data.resolve("restoring-v1.json").writeText("damaged")
        assertEquals(false, backup.finishRestore())
        fill(55)
        val retry = restoreNotice(backup.interrupted)
        assertTrue("before-restore.json unchanged" in retry && "save a separate backup" in retry)
        val separate = file.resolveSibling("recent.json")
        assertTrue(backup.save(separate))
        assertTrue(backup.restoreLater(file))
        assertEquals(true, Backup(data).finishRestore())
        assertTrue("volume=55" in separate.readText())
        assertTrue("volume=90" in backup.previous.readText())
        assertEquals(first, restoreNotice(backup.interrupted))
    }

    @Test fun aReplacementThatAlsoFailsResumesOnlyTheNewBackup() {
        fill(90)
        assertTrue(backup.save(backup.previous))
        val rollback = backup.previous.readText()
        val interrupted = data.resolve("restoring-v1.json")
        interrupted.writeText("damaged")
        fill(40)
        assertTrue(backup.save(file))
        fill(55)
        assertTrue(backup.restoreLater(file))
        val blocked = data.resolve("watch-stats-v1.txt").createDirectories()
        blocked.resolve("child").writeText("blocks deletion")
        assertEquals(false, Backup(data).finishRestore())
        assertEquals(file.readText(), interrupted.readText())
        assertFalse(data.resolve("restore-v1.json").exists())
        blocked.resolve("child").deleteIfExists()
        assertEquals(true, Backup(data).finishRestore())
        assertEquals(40, DesktopSettingsStore(data.resolve("settings-v1.txt")).load().volume)
        assertEquals(rollback, backup.previous.readText())
        assertNull(Backup(data).finishRestore())
    }

    @Test fun anUnreadableFileAbortsBothExportAndRestoreBeforeReplacingAnything() {
        fill(40)
        assertTrue(backup.save(file))
        val original = file.readText()
        assertTrue(backup.restoreLater(file))
        fill(90)
        backup.previous.writeText("previous copy")
        val shelf = data.resolve("twitch-shelf-v1.json")
        // A non-regular file exercises an unreadable entry even on hosts that can bypass permission checks.
        shelf.createDirectories()
        assertFalse(backup.save(file))
        assertEquals(original, file.readText())
        assertEquals(false, backup.finishRestore())
        assertEquals("previous copy", backup.previous.readText())
        assertEquals(90, DesktopSettingsStore(data.resolve("settings-v1.txt")).load().volume)
        shelf.deleteIfExists()
        Files.write(shelf, byteArrayOf(0xc3.toByte(), 0x28))
        assertEquals(false, backup.finishRestore(), "Invalid UTF-8 would not survive a restore")
        shelf.writeText("readable again")
        assertEquals(true, backup.finishRestore())
        assertTrue("readable again" in backup.previous.readText())
        assertFalse(shelf.exists())
    }

    @Test fun emptyProfilesCanImportButCannotExportAnUnusableBackup() {
        assertFalse(backup.save(file))
        assertFalse(file.exists())
        file.writeText("""{"format":"thysttv-desktop-backup/1","files":{"library-v1.txt":"a","settings-v1.txt":false}}""")
        assertFalse(backup.restoreLater(file))
        file.writeText("""{"format":"thysttv-desktop-backup/1","files":{"library-v1.txt":"a"}}""")
        assertTrue(backup.restoreLater(file))
        assertEquals(true, backup.finishRestore())
        assertEquals("a", data.resolve("library-v1.txt").readText())
        assertFalse(backup.previous.exists(), "A fresh profile has nothing to roll back")
    }

    @Test fun refusesOtherFilesAndNeverWritesOutsideItsFolder() {
        for (other in listOf("", "[]", "{}", "{\"format\":\"thysttv-desktop-backup/1\"}", "{\"format\":\"thysttv-desktop-backup/1\",\"files\":{\"other.txt\":\"x\"}}", "not json")) {
            file.writeText(other)
            assertFalse(backup.restoreLater(file), other)
        }
        // A nonempty profile must still get a usable rollback file, even when the import
        // includes forbidden names. The empty-profile case is covered separately.
        data.resolve("settings-v1.txt").writeText("volume=73")
        data.resolve("chat-layouts").createDirectories()
        file.writeText("{\"format\":\"thysttv-desktop-backup/1\",\"files\":{\"library-v1.txt\":\"a\",\"../evil.txt\":\"b\"," +
            "\"chat-layouts/channel-../../evil.txt\":\"c\",\"twitch-session-v1.bin\":\"d\"}}")
        assertTrue(backup.restoreLater(file))
        assertEquals(true, backup.finishRestore())
        assertEquals(setOf("library-v1.txt", "chat-layouts", "before-restore.json"), data.listDirectoryEntries().map { it.name }.toSet())
        assertTrue("volume=73" in backup.previous.readText())
        assertTrue(data.resolve("chat-layouts").listDirectoryEntries().isEmpty())
        assertFalse(data.resolveSibling("evil.txt").exists())
    }
}
