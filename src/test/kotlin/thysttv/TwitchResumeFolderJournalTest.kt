package thysttv

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class TwitchResumeFolderJournalTest {
    private val firstDevice = "1".repeat(32)
    private val secondDevice = "2".repeat(32)
    private val user = "668963420"
    private val video = "1388404990"
    private val duration = 90_000L

    private class TestStorage : ResumeFolderStorage {
        val records = mutableMapOf<List<String>, MutableList<ResumeFolderStorage.Blob>>()
        var unavailable = false
        var sawWrite = 0
        override fun read(path: List<String>) = if (unavailable) null else records[path].orEmpty().toList()
        override fun write(path: List<String>, blob: ResumeFolderStorage.Blob): Boolean {
            if (unavailable) return false
            sawWrite++
            val slot = records.getOrPut(path) { mutableListOf() }
            slot.removeAll { it.name == blob.name }
            slot += blob
            return true
        }
    }

    @Test fun twoDevicesAdvanceOnlyForwardWithoutClock() {
        val storage = TestStorage()
        val a = TwitchResumeFolderJournal(storage, firstDevice)
        val b = TwitchResumeFolderJournal(storage, secondDevice)
        assertEquals(ResumeFolderProgress.Empty, a.latest(user, video))
        assertTrue(a.checkpoint(user, video, 15_000, duration))
        assertEquals(ResumeFolderProgress.Position(15_000), b.latest(user, video))
        assertTrue(b.checkpoint(user, video, 67_000, duration))
        assertTrue(a.checkpoint(user, video, 18_000, duration)) // stale/no-op
        assertEquals(2, storage.sawWrite)
        assertEquals(ResumeFolderProgress.Position(67_000), a.latest(user, video))
        assertEquals(ResumeFolderProgress.Position(15_000), a.latest(user, video, 30_000))
    }

    @Test fun sameAccountIsRequiredAndNoRawIdsAreStored() {
        val storage = TestStorage()
        val a = TwitchResumeFolderJournal(storage, firstDevice)
        val b = TwitchResumeFolderJournal(storage, secondDevice)
        assertTrue(a.checkpoint(user, video, 30_000, duration))
        assertEquals(ResumeFolderProgress.Empty, b.latest("668963421", video))
        assertEquals(ResumeFolderProgress.Empty, b.latest(user, "1388404991"))
        assertFalse(a.checkpoint("anonymous", video, 40_000, duration))
        assertFalse(a.checkpoint(user, "../video", 40_000, duration))
        val wire = storage.records.toString()
        assertFalse(wire.contains(user) || wire.contains(video) || wire.contains("twitch.tv"))
        val source = storage.records.values.single().single()
        assertTrue(b.checkpoint("668963421", video, 32_000, duration))
        val secondScope = storage.records.entries.last()
        secondScope.value.clear()
        secondScope.value += source  // exact old blob misplaced into a different account folder
        assertEquals(ResumeFolderProgress.Empty, b.latest("668963421", video))
    }

    @Test fun corruptLatestSlotKeepsPreviousAndOldDeviceCannotResurrectCompletion() {
        val storage = TestStorage()
        val a = TwitchResumeFolderJournal(storage, firstDevice)
        val b = TwitchResumeFolderJournal(storage, secondDevice)
        assertTrue(a.checkpoint(user, video, 10_000, duration))
        assertTrue(a.checkpoint(user, video, 50_000, duration))
        val rows = storage.records.values.single()
        assertEquals(2, rows.size)
        val last = rows.last()
        rows[rows.lastIndex] = last.copy(text = last.text.dropLast(9))
        assertEquals(ResumeFolderProgress.Position(10_000), b.latest(user, video))
        assertTrue(b.complete(user, video))
        assertTrue(a.checkpoint(user, video, 70_000, duration))
        assertEquals(ResumeFolderProgress.Complete, a.latest(user, video))
    }

    @Test fun duplicateNamesAndUnavailableFolderCannotBeMistakenForValidProgress() {
        val storage = TestStorage()
        val a = TwitchResumeFolderJournal(storage, firstDevice)
        assertTrue(a.checkpoint(user, video, 45_000, duration))
        val rows = storage.records.values.single()
        val duplicate = rows.single()
        rows += duplicate.copy(text = "broken")
        assertEquals(ResumeFolderProgress.Empty, a.latest(user, video))
        storage.unavailable = true
        assertEquals(ResumeFolderProgress.Unavailable, a.latest(user, video))
        assertFalse(a.checkpoint(user, video, 55_000, duration))
    }

    @Test fun folderPermissionForOneAccountDoesNotActivateAnotherOnSameInstallation() {
        val dir = Files.createTempDirectory("resume-folder-consent")
        try {
            val shared = Files.createDirectory(dir.resolve("shared"))
            val config = dir.resolve("private-setting.txt")
            val settings = WindowsResumeFolderSettings(config)
            val another = "892205822"
            assertTrue(settings.select(user, shared))
            assertEquals(shared, settings.selected(user))
            assertNotNull(settings.useFor(user))
            assertNull(settings.selected(another))
            assertNull(settings.useFor(another))
            assertTrue(settings.select(another, null))
            assertEquals(shared, settings.selected(user))
            assertFalse(Files.readString(config).contains(user))
            assertTrue(settings.select(another, shared))
            assertNull(settings.selected(user))
            assertEquals(shared, settings.selected(another))
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun realSelectedDirectoryRoundTripsAndPreservesPreviousSlot() {
        val dir = Files.createTempDirectory("resume-folder-test")
        try {
            val a = TwitchResumeFolderJournal(WindowsResumeFolderStorage(dir), firstDevice)
            val b = TwitchResumeFolderJournal(WindowsResumeFolderStorage(dir), secondDevice)
            assertFalse(a.checkpoint(user, video, 0, duration))
            assertTrue(a.checkpoint(user, video, 20_000, duration))
            assertTrue(a.checkpoint(user, video, 34_000, duration))
            assertTrue(a.checkpoint(user, video, 33_995, duration))
            assertEquals(ResumeFolderProgress.Position(34_000), b.latest(user, video))
            val records = Files.walk(dir).use { files ->
                files.filter { TwitchResumeFolderJournal.isRecordName(it.fileName.toString()) }.toList()
            }
            assertEquals(2, records.size)
            val keeper = records.find { Files.readString(it).contains("\n34000\n") }
            Files.writeString(assertNotNull(keeper), "torn")
            assertEquals(ResumeFolderProgress.Position(20_000), b.latest(user, video))
            assertTrue(b.complete(user, video))
            Files.walk(dir).use { files -> assertTrue(files.filter(Files::isRegularFile).count() <= 3) }
            val missing = TwitchResumeFolderJournal(WindowsResumeFolderStorage(Path.of(dir.toString(), "missing")), secondDevice)
            assertEquals(ResumeFolderProgress.Unavailable, missing.latest(user, video))
        } finally { dir.toFile().deleteRecursively() }
    }
}
