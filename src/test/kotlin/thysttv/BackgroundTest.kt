package thysttv

import com.sun.jna.Platform
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.*

class OtherCopyTest {
    @Test fun aSecondStartCallsTheFirst() {
        assumeTrue(Platform.isWindows())
        val data = Files.createTempDirectory("copy").resolve("app.lock")
        val first = OtherCopy(data)
        val second = OtherCopy(data)
        val calls = LinkedBlockingQueue<Unit>()
        assertFalse(second.call())
        first.listen { calls.add(Unit) }
        try {
            repeat(2) {
                assertTrue(second.call())
                assertNotNull(calls.poll(5, TimeUnit.SECONDS))
            }
            assertFalse(OtherCopy(data.resolveSibling("another.lock")).call())
        } finally { first.close() }
        // It is gone as soon as its thread has seen that, and isn't called any more.
        val until = System.nanoTime() + 5_000_000_000
        while (second.call() && System.nanoTime() < until) Thread.sleep(20)
        assertFalse(second.call())
        assertTrue(calls.isEmpty())
    }
}

/** Uses a key of its own in the registry, never the list that Windows starts programs from. */
class WindowsStartTest {
    @Test fun startingWithWindowsUsesTheOptionsOfTheLauncher() {
        val launcher = java.io.File("packaging/Start-ThystTV.cmd").readLines().first { it.startsWith("set \"JAVA_OPTS=") }
        val options = launcher.substringAfter("JAVA_OPTS=").removeSuffix("\"").split(' ')
        assertTrue("-XX:G1PeriodicGCInterval=60000" in options, "$options")
        val used = WindowsStart.javaOptions(java.nio.file.Path.of("ThystTV")).lines()
        for (option in options) assertTrue(option in used, option)
    }

    private val root = "Software\\ThystTV-Test-${UUID.randomUUID()}"
    private val folder = Files.createTempDirectory("windows start")
    private val options = folder.resolve("data/start.txt")
    private val start = WindowsStart(folder, options, root)
    private fun run() = Advapi32Util.registryGetStringValue(HKEY_CURRENT_USER, "$root\\Run", "ThystTV")

    @AfterTest fun clean() {
        if (!Platform.isWindows()) return
        fun remove(key: String) {
            if (!Advapi32Util.registryKeyExists(HKEY_CURRENT_USER, key)) return
            Advapi32Util.registryGetKeys(HKEY_CURRENT_USER, key).forEach { remove("$key\\$it") }
            Advapi32Util.registryDeleteKey(HKEY_CURRENT_USER, key)
        }
        remove(root)
    }

    @Test fun switchesOnAndOff() {
        assumeTrue(Platform.isWindows())
        assertFalse(start.on)
        assertTrue(start.set(true))
        assertTrue(start.on)
        assertEquals("\"$folder\\runtime\\bin\\javaw.exe\" \"@$options\"", run())
        assertTrue(start.set(false))
        assertFalse(start.on)
        assertFalse(Files.exists(options))
        assertTrue(start.set(false))
        assertFalse(WindowsStart(null, options, root).set(true))
    }

    @Test fun turnedOffInWindowsCountsAsOff() {
        assumeTrue(Platform.isWindows())
        start.set(true)
        val approved = "$root\\Explorer\\StartupApproved\\Run"
        Advapi32Util.registryCreateKey(HKEY_CURRENT_USER, approved)
        Advapi32Util.registrySetBinaryValue(HKEY_CURRENT_USER, approved, "ThystTV", byteArrayOf(3, 0, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8))
        assertFalse(start.on)
        start.set(true)
        assertTrue(start.on)
    }

    @Test fun followsAFolderThatWasMoved() {
        assumeTrue(Platform.isWindows())
        start.refresh()
        assertFalse(start.on)
        start.set(true)
        val before = run()
        val moved = Files.createTempDirectory("moved")
        Files.createDirectories(folder.resolve("runtime/bin"))
        Files.createFile(folder.resolve("runtime/bin/javaw.exe"))
        // Another copy that is still there keeps its place.
        WindowsStart(moved, options, root).refresh()
        assertEquals(before, run())
        Files.delete(folder.resolve("runtime/bin/javaw.exe"))
        WindowsStart(moved, options, root).refresh()
        assertTrue(run().startsWith("\"$moved"))
        assertTrue(moved.toString().replace("\\", "\\\\") in Files.readString(options))
    }
}

class AlwaysRecordTest {
    private val alpha = HelixItem(HelixKind.CHANNEL, "7", "Alpha", broadcasterId = "7", login = "alpha")
    private var live = emptyList<HelixItem>()
    private var offline = false
    private var now = 0L
    private var space = Long.MAX_VALUE
    private val folder = Files.createTempDirectory("always")
    /** Nothing runs in it, so that the test says how each recording goes. */
    private val downloads = TwitchDownloads(CoroutineScope(Job().apply { cancel() }))
    private val always = AlwaysRecord(downloads, { ids -> live.filter { it.broadcasterId in ids } }, { if (offline) throw ChannelOffline() }, { now }, { space })
    private fun stream(id: String) = HelixItem(HelixKind.STREAM, id, "Alpha", broadcasterId = "7", login = "alpha", live = true)
    private fun look() = runBlocking { always.look(listOf(alpha), "best", folder).size }

    @Test fun everyStreamIsRecordedOnce() {
        assertEquals(0, look())
        live = listOf(stream("1"), stream("9").copy(broadcasterId = "8", login = "beta"))
        assertEquals(1, look())
        assertEquals("alpha", downloads.all.single().item.login)
        assertEquals(0, look())
        // Stopped by the viewer, so not again until the next stream.
        downloads.all[0].run { stop.complete(Unit); status = DownloadStatus.Done }
        now += AlwaysRecord.AGAIN_MS * 9
        assertEquals(0, look())
        live = listOf(stream("2"))
        assertEquals(1, look())
    }

    @Test fun aPendingPlaylistCheckUsesTheLatestRecordingRule() = runBlocking {
        var shelf = TwitchShelf().withRecording(alpha, true, null)
        var enabled = false
        val guard = AlwaysRecord(downloads, { listOf(stream("1")) }, {
            shelf = shelf.withRecording(alpha, enabled, RecordingLimit.HalfHour)
        }, space = { Long.MAX_VALUE })
        val channels = shelf.recorded
        assertTrue(guard.look(channels, "best", folder) { shelf }.isEmpty())
        assertTrue(downloads.all.isEmpty())

        enabled = true
        shelf = shelf.withRecording(alpha, true, null)
        val started = guard.look(channels, "best", folder) { shelf }.single()
        assertEquals(RecordingLimit.HalfHour, started.request.limit)
    }

    @Test fun oneThatEndedByItselfGoesOnLater() {
        live = listOf(stream("1"))
        repeat(AlwaysRecord.TIMES) {
            assertEquals(1, look(), "time $it")
            downloads.all[0].status = DownloadStatus.Failed
            assertEquals(0, look())
            now += AlwaysRecord.AGAIN_MS
        }
        assertEquals(0, look())
    }

    @Test fun aManualStopDuringPlaylistLookupPreventsRestartingOnlyThatBroadcast() = runBlocking {
        var current = stream("1")
        var byHand: TwitchDownload? = null
        val guard = AlwaysRecord(downloads, { listOf(current) }, {
            if (byHand == null) {
                val manual = downloads.start(DownloadRequest(current), folder)
                downloads.stop(manual)
                manual.status = DownloadStatus.Done
                byHand = manual
            }
        }, space = { Long.MAX_VALUE })
        assertTrue(guard.look(listOf(alpha), "best", folder).isEmpty())
        assertSame(byHand, downloads.all.single())
        downloads.remove(assertNotNull(byHand))
        assertTrue(guard.look(listOf(alpha), "best", folder).isEmpty())
        current = stream("2")
        assertEquals("2", guard.look(listOf(alpha), "best", folder).single().streamId)
    }

    @Test fun aChannelPageStopDuringLookupOnlyAppliesToTheCurrentBroadcast() = runBlocking {
        var current = stream("1")
        var started = false
        val guard = AlwaysRecord(downloads, { listOf(current) }, {
            if (!started) {
                started = true
                val manual = downloads.start(DownloadRequest(alpha), folder)
                assertNull(manual.streamId)
                downloads.stop(manual)
                manual.status = DownloadStatus.Done
            }
        }, space = { Long.MAX_VALUE })
        assertTrue(guard.look(listOf(alpha), "best", folder).isEmpty())
        assertEquals("1", downloads.all.single().streamId)
        assertTrue(guard.look(listOf(alpha), "best", folder).isEmpty())
        current = stream("2")
        assertEquals("2", guard.look(listOf(alpha), "best", folder).single().streamId)
    }

    @Test fun oneTakenOffTheListDoesNotComeBack() {
        live = listOf(stream("1"))
        assertEquals(1, look())
        downloads.all[0].status = DownloadStatus.Failed
        downloads.remove(downloads.all[0])
        now += AlwaysRecord.AGAIN_MS * 9
        assertEquals(0, look())
        now += AlwaysRecord.AGAIN_MS * 9
        assertEquals(0, look())
    }

    @Test fun cappedHistoryCannotEvictTheDiskGuardForAnOngoingRecording() = runBlocking<Unit> {
        val guard = AlwaysRecord(downloads, { live }, {}, space = { space }, historyLimit = 2)
        live = listOf(stream("1"))
        val own = guard.look(listOf(alpha), "best", folder).single()
        val beta = alpha.copy(id = "8", broadcasterId = "8", login = "beta")
        for (id in listOf("2", "3")) {
            live = listOf(stream(id).copy(broadcasterId = "8", login = "beta"))
            val capped = downloads.start(DownloadRequest(live.single(), limit = RecordingLimit.HalfHour), folder)
            capped.mark = DownloadMark(savedMillis = RecordingLimit.HalfHour.millis)
            capped.status = DownloadStatus.Done
            assertTrue(guard.look(listOf(alpha, beta), "best", folder).isEmpty())
        }
        space = AlwaysRecord.LEFT - 1
        guard.look(emptyList(), "best", folder)
        assertTrue(own.stop.isCompleted)
        assertNotNull(own.message)
    }

    @Test fun anAlmostFullDiskEndsItsOwnRecordings() {
        live = listOf(stream("1"), stream("9").copy(broadcasterId = "8", login = "beta"))
        val byHand = downloads.start(DownloadRequest(live[1]), folder)
        val both = listOf(alpha, alpha.copy(id = "8", broadcasterId = "8", login = "beta"))
        assertEquals("alpha", runBlocking { always.look(both, "best", folder) }.single().item.login)
        val own = downloads.all.first { it !== byHand }
        space = AlwaysRecord.LEFT
        look()
        assertFalse(own.stop.isCompleted)
        space--
        look()
        assertTrue(own.stop.isCompleted && own.message != null)
        assertFalse(byHand.stop.isCompleted)
    }

    @Test fun theDiskGuardCanStopACappedRecordingBeforeItsLimit() {
        live = listOf(stream("1"))
        val download = runBlocking {
            always.look(listOf(alpha), "best", folder, mapOf("7" to RecordingLimit.HalfHour)).single()
        }
        space = AlwaysRecord.LEFT - 1
        assertEquals(0, look())
        assertTrue(download.stop.isCompleted)
        assertFalse(download.limitReached)
        assertNotNull(download.message)
        download.status = DownloadStatus.Done
        space = Long.MAX_VALUE
        now += 10 * AlwaysRecord.AGAIN_MS
        assertEquals(0, look())
    }

    @Test fun aNaturalEndRejectsLateStopsBeforeTheFileMoveButAllowsRetry() {
        live = listOf(stream("1"))
        assertEquals(1, look())
        val recording = downloads.all.single()
        recording.endRecording()
        space = 0L
        look()
        assertFalse(recording.stop.isCompleted)
        assertNull(recording.message)
        recording.status = DownloadStatus.Done
        space = Long.MAX_VALUE
        assertEquals(0, look())
        now += AlwaysRecord.AGAIN_MS
        assertEquals(1, look())
    }

    @Test fun aManualStopBeforeTheFileMoveStillPreventsRetry() {
        live = listOf(stream("1"))
        assertEquals(1, look())
        val recording = downloads.all.single()
        recording.status = DownloadStatus.Running
        recording.endRecording()
        downloads.stop(recording)
        assertTrue(recording.stop.isCompleted)
        assertNull(recording.message)
        recording.status = DownloadStatus.Done
        assertEquals(0, look())
        now += AlwaysRecord.AGAIN_MS
        assertEquals(0, look())
    }

    @Test fun aSlowDiskCheckCannotRelabelARecordingThatAlreadyReachedItsCap() = runBlocking {
        val broadcast = stream("1")
        var finish: (() -> Unit)? = null
        val guard = AlwaysRecord(downloads, { listOf(broadcast) }, {}, space = {
            finish?.invoke()
            if (finish == null) Long.MAX_VALUE else 0L
        })
        val cap = RecordingLimit.HalfHour
        val recording = guard.look(listOf(alpha), "best", folder, mapOf("7" to cap)).single()
        finish = {
            recording.mark = DownloadMark(savedMillis = cap.millis)
            downloads.stop(recording)
            recording.status = DownloadStatus.Done
        }
        assertTrue(guard.look(listOf(alpha), "best", folder).isEmpty())
        assertTrue(recording.limitReached)
        assertTrue(recording.stop.isCompleted)
        assertNull(recording.message)
    }

    @Test fun startsOnlyWhatCanBeSaved() {
        live = listOf(stream("1"))
        offline = true
        assertEquals(0, look())
        offline = false
        space = AlwaysRecord.SPACE - 1
        assertEquals(0, look())
        space = AlwaysRecord.SPACE
        // Recorded by hand and stopped: that stream is left alone too.
        downloads.start(DownloadRequest(stream("1")), folder)
        assertEquals(0, look())
        downloads.all[0].run { stop.complete(Unit); status = DownloadStatus.Done }
        now += AlwaysRecord.AGAIN_MS * 9
        assertEquals(0, look())
    }

    @Test fun recordingLimitsAreSavedPerChannelAndRemovedWithTheRule() {
        val store = TwitchShelfStore(folder.resolve("shelf.json"))
        val beta = alpha.copy(id = "8", broadcasterId = "8", login = "beta")
        val shelf = TwitchShelf().withRecording(stream("1"), true, RecordingLimit.Hour).toggleRecorded(beta)
        assertTrue(store.save(shelf))
        val restored = store.load()
        assertEquals(shelf, restored)
        assertEquals(mapOf("7" to RecordingLimit.Hour), restored.recordingLimits)
        assertEquals(listOf("7", "8"), restored.withRecording(alpha, true, null).recorded.map { it.id })
        assertTrue(restored.withRecording(alpha, true, null).recordingLimits.isEmpty())
        assertTrue(restored.toggleRecorded(alpha).recordingLimits.isEmpty())
        assertNull(RecordingLimit.of(45))
        assertNull(RecordingLimit.of(null))
    }

    @Test fun theChannelsAreKept() {
        val file = Files.createTempDirectory("shelf").resolve("shelf.json")
        val shelf = TwitchShelf().toggleRecorded(stream("1"))
        assertTrue(shelf.records("7"))
        TwitchShelfStore(file).save(shelf)
        assertEquals(shelf, TwitchShelfStore(file).load())
        assertFalse(shelf.toggleRecorded(alpha).records("7"))
    }
}
