package thysttv

import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TwitchVodCheckpointWriterTest {
    private val point = TwitchResumePoint(41_000L, 120_000L)

    @Test fun failedSharedWriteRetriesAtSameCheckpointWithoutRepeatingLocalWrite() = runBlocking {
        var local = 0
        var shared = 0
        var now = 0L
        val writes = TwitchVodCheckpointWriter(
            now = { now },
            saveLocal = { local++; true },
            sharePosition = { ++shared > 1 },
            clearLocal = { error("not completed") },
            shareCompletion = { error("not completed") },
        )
        writes.record(point, ended = false, force = true) // pause while sync folder unavailable
        now += 1_000_000_000L
        writes.record(point, ended = false, force = false)
        assertEquals(1, local)
        assertEquals(1, shared)
        writes.record(point, ended = false, force = true) // close, no intervening player tick
        writes.record(point, ended = false, force = true)
        assertEquals(1, local)
        assertEquals(2, shared)
    }

    @Test fun localClearCannotSuppressDelayedSharedCompletionAndReplayStartsFresh() = runBlocking {
        var clears = 0
        var sharedEnds = 0
        var writes = 0
        val recorder = TwitchVodCheckpointWriter(
            saveLocal = { writes++; true },
            sharePosition = { true },
            clearLocal = { clears++; true },
            shareCompletion = { ++sharedEnds > 1 },
        )
        recorder.record(point, ended = false, force = true)
        recorder.record(null, ended = true, force = true)
        recorder.record(null, ended = true, force = true)
        recorder.record(null, ended = true, force = true)
        recorder.record(point, ended = false, force = true)
        assertEquals(1, clears)
        assertEquals(2, sharedEnds)
        assertEquals(1, writes)
        recorder.playing()
        recorder.record(point, ended = false, force = true)
        assertEquals(2, writes)
    }

    @Test fun offeredPositionIsStillFifteenSecondsAheadAndFitsConfirmedNewDuration() {
        val offer = TwitchSharedVodOffer(Path.of("shared-test"), 45_000L)
        assertTrue(offer.usable(30_000L, 120_000L))
        assertFalse(offer.usable(30_001L, 120_000L))
        assertFalse(offer.usable(0L, null))
        assertFalse(offer.usable(0L, 46_000L), "now in the tail of a shortened VoD")
        assertFalse(offer.usable(-1L, 120_000L))
    }

    @Test fun corruptedLocalConsentUriIsTreatedAsOffAndCanBeReplaced() {
        val dir = Files.createTempDirectory("thyst-resume-consent-")
        try {
            val file = dir.resolve("consent")
            val account = "1234"
            Files.writeString(file, "${TwitchResumeFolderJournal.newDeviceId()}\n${TwitchResumeFolderJournal.ownerKey(account)}\nfile:///bad%not-escaped")
            val settings = WindowsResumeFolderSettings(file)
            assertNull(settings.selected(account))
            assertNull(settings.useFor(account))
            assertTrue(settings.select(account, dir))
            assertEquals(dir.toAbsolutePath(), settings.selected(account))
        } finally { dir.toFile().deleteRecursively() }
    }
}
