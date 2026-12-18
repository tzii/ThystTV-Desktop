package thysttv

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlin.test.*

/** Offline acceptance fixture: two separate real folder mirrors with manual delivery of snapshots. */
class TwitchResumeFolderDeviceQaTest {
    private val user = "101"
    private val otherUser = "102"
    private val vod = "1234567"
    private val duration = 180_000L

    private fun files(folder: Path) = Files.walk(folder).use { paths ->
        paths.filter { TwitchResumeFolderJournal.isRecordName(it.fileName.toString()) }
            .map { folder.relativize(it) }.toList()
    }

    private fun transfer(from: Path, to: Path, path: Path) {
        Files.createDirectories(to.resolve(path).parent)
        Files.copy(from.resolve(path), to.resolve(path), REPLACE_EXISTING)
    }

    @Test fun twoMirrorsExchangeNewerPointsAfterOfflineWritesAndOppositeDeliveryOrder() {
        val temp = Files.createTempDirectory("thyst-shared-vod-pair-")
        try {
            val first = Files.createDirectory(temp.resolve("windows-mirror"))
            val second = Files.createDirectory(temp.resolve("android-mirror-emulated"))
            val a = TwitchResumeFolderJournal(WindowsResumeFolderStorage(first), "1".repeat(32))
            val b = TwitchResumeFolderJournal(WindowsResumeFolderStorage(second), "2".repeat(32))
            assertTrue(a.checkpoint(user, vod, 37_000L, duration))
            val initial = files(first).single()
            assertEquals(ResumeFolderProgress.Empty, b.latest(user, vod))
            transfer(first, second, initial)
            assertEquals(ResumeFolderProgress.Position(37_000L), b.latest(user, vod))
            assertEquals(ResumeFolderProgress.Empty, b.latest(otherUser, vod))
            assertEquals(ResumeFolderProgress.Empty, b.latest(user, "1234568"))

            // Both devices watch independently while their file synchronizer is offline.
            assertTrue(b.checkpoint(user, vod, 71_000L, duration))
            assertTrue(a.checkpoint(user, vod, 49_000L, duration))
            val fromB = files(second).single { it.fileName.toString().startsWith("2") }
            val fromA = files(first).single { it != initial }

            // Write a torn incoming slot, recover, then deliver device A's lower checkpoint last.
            Files.createDirectories(first.resolve(fromB).parent)
            Files.writeString(first.resolve(fromB), "thysttv-resume-folder/1\ntruncated")
            assertEquals(ResumeFolderProgress.Position(49_000L), a.latest(user, vod))
            transfer(second, first, fromB)
            transfer(first, second, fromA)
            assertEquals(ResumeFolderProgress.Position(71_000L), a.latest(user, vod))
            assertEquals(ResumeFolderProgress.Position(71_000L), b.latest(user, vod))

            assertTrue(b.complete(user, vod))
            val ended = files(second).single { it != initial && it != fromA && it != fromB }
            transfer(second, first, ended)
            transfer(second, first, fromB) // delayed old resend after completion
            assertEquals(ResumeFolderProgress.Complete, a.latest(user, vod))
            assertEquals(ResumeFolderProgress.Complete, b.latest(user, vod))
        } finally { temp.toFile().deleteRecursively() }
    }
}
