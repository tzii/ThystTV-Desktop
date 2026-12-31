package thysttv

import com.sun.jna.Function
import com.sun.jna.Platform
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RewindDiskTest {
    private val rate = 1_000L // bytes a millisecond
    private val gib = 1024L * 1024 * 1024

    @Test fun anUnknownEndStillChecksSpaceAndNeverJumpsToLive() {
        var space = 5 * gib
        var checks = 0
        val disk = RewindDisk(RewindKeep.Hour.millis, freeSpace = { checks++; space }) { it() }
        val media = TwitchMedia(TwitchPlay(HelixItem(HelixKind.STREAM, "1", "Sample", live = true)))
        media.disk = disk
        disk.follow(0, 0, LiveWindow(0, 80_000, 20_000))
        space = gib / 2
        val missing = LiveWindow(20_000, 20_000, 20_000, valid = false)
        repeat(19) { disk.follow((it + 1) * 500L, (it + 1) * 500L * rate, missing) }
        assertEquals(1, checks)
        media.window = disk.follow(10_000, 10_000 * rate, missing)
        assertEquals(2, checks)
        assertEquals(TwitchMedia.DiskFallback.WaitForRestart, media.diskFallback(playingVideo = true))
        assertEquals(RewindKeep.Memory, media.rewindKeep(RewindKeep.Hour))
        assertNull(media.disk)
        assertNull(media.diskFallback(playingVideo = true))
        assertTrue(media.waitingForRestart)
        media.opened(0)
        assertFalse(media.waitingForRestart)
        assertEquals(RewindKeep.Memory, media.rewindKeep(RewindKeep.Hour))
    }

    @Test fun diskPressureOnlyRestartsAnAlreadyPlayingLiveStream() {
        val live = LiveWindow(0, 80_000, 76_000)
        fun fallback(window: LiveWindow, playing: Boolean): TwitchMedia.DiskFallback? {
            val media = TwitchMedia(TwitchPlay(HelixItem(HelixKind.STREAM, "1", "Sample", live = true)))
            assertEquals(RewindKeep.Hour, media.rewindKeep(RewindKeep.Hour))
            val disk = RewindDisk(RewindKeep.Hour.millis, freeSpace = { gib / 2 }) { it() }
            media.disk = disk
            media.window = disk.follow(0, 0, window)
            return media.diskFallback(playing)
        }
        assertEquals(TwitchMedia.DiskFallback.ReloadLive, fallback(live, true))
        assertEquals(TwitchMedia.DiskFallback.WaitForRestart, fallback(live, false))
        assertEquals(TwitchMedia.DiskFallback.WaitForRestart, fallback(live.copy(positionMillis = 10_000), true))
        assertEquals(TwitchMedia.DiskFallback.WaitForRestart, fallback(live.copy(seekPending = true), true))
    }

    @Test fun fallingSpaceCannotTrimThroughASeekWhileMpvStillReportsLive() {
        var space = 5 * gib
        var checks = 0
        var now = 0L
        val timeline = LiveTimeline { now }
        // Observe the actual trim boundary without writing a gigabyte to disk.
        val disk = RewindDisk(RewindKeep.Hour.millis, step = Long.MAX_VALUE, freeSpace = { checks++; space }) { it() }
        fun follow(position: Long, seeking: Boolean? = null): LiveWindow {
            val seconds = now / 1_000
            val state = """{"cache-end":$seconds,"seekable-ranges":[{"start":0,"end":$seconds}]}"""
            val window = disk.follow(now, now * rate, timeline.update(state, position, seeking))
            now += 1_000
            return window
        }
        repeat(1_200) { follow((now - 4_000).coerceAtLeast(0)) }
        val target = 600_000L
        timeline.seeking(target)
        val before = checks
        space = gib + gib / 2
        repeat(12) {
            val stale = follow(now - 4_000, seeking = if (it == 0) false else true)
            assertTrue(stale.valid && stale.seekPending)
            assertFalse(stale.atLive)
            assertEquals(0L, stale.startMillis)
        }
        assertEquals(before + 2, checks, "Space checks continue even beyond the usual seek grace period")
        val landed = follow(target)
        assertFalse(landed.seekPending)
        assertTrue(landed.startMillis in 1 until target, "Trimming resumes behind the viewer")
        timeline.seeking(landed.target(0))
        assertTrue(follow(target + 1_000).startMillis < target)
        val live = follow(now - 4_000)
        assertTrue(live.atLive)
        assertTrue(live.startMillis > target, "Five minutes suffice once the player is back at live")
        timeline.seeking(live.startMillis)
        assertTrue(follow(now - 4_000, seeking = false).seekPending)
        val declined = follow(now - 4_000, seeking = false)
        assertFalse(declined.seekPending)
        repeat(30) { follow(now - 4_000) }
        assertTrue(follow(now - 4_000).startMillis > live.startMillis, "A declined seek must not hold trimming forever")
    }

    @Test fun aFailedSparseWriteCannotDisableSpaceChecks() {
        val folder = Files.createTempDirectory("thysttv-rewind")
        try {
            // The folder has no mpv file, so releasing space must fail without requiring Win32.
            var space = 4 * gib
            val disk = RewindDisk(60_000, folder, step = 65_536, freeSpace = { space }) { it() }
            repeat(80) {
                val now = it * 1_000L
                disk.follow(now, (now + 1_000) * rate, LiveWindow(0, now, now))
            }
            assertFalse(disk.needsMemory)
            space = gib + gib / 2
            disk.follow(80_000, 81_000 * rate, LiveWindow(0, 80_000, 80_000))
            assertTrue(disk.needsMemory)
        } finally { Files.deleteIfExists(folder) }
    }

    @Test fun onlyWhatIsOlderThanTheSettingGoes() {
        val trim = RewindTrim(30 * 60_000L)
        var now = 0L
        fun run(minutes: Int, behind: Long = 0) = repeat(minutes * 120) { now += 500; trim.update(now, now * rate, behind) }
        run(29)
        assertEquals(0, trim.cut)
        run(31)
        assertEquals(30.0, (now - trim.cut / rate) / 60_000.0, .3)
        val left = trim.left(LiveWindow(0, now, now))
        assertTrue(left.startMillis * rate >= trim.cut, "Nothing that is gone can be chosen")
        assertTrue(left.availableMillis > 29 * 60_000L)
    }

    /** Twitch sends about two seconds of video at once, so the file doesn't grow at most looks at it. */
    @Test fun videoThatArrivesInPartsAgesAsFastAsItPlays() {
        val trim = RewindTrim(30 * 60_000L)
        var now = 0L
        repeat(60 * 120) { now += 500; trim.update(now, now / 2_000 * 2_000 * rate, 0) }
        assertEquals(30.0, (now - trim.cut / rate) / 60_000.0, .3)
        assertTrue(trim.left(LiveWindow(0, now, now)).startMillis * rate >= trim.cut, "Nothing that is gone can be chosen")
    }

    @Test fun whatIsBeingWatchedStays() {
        val trim = RewindTrim(30 * 60_000L)
        var now = 0L
        repeat(40 * 120) { now += 500; trim.update(now, now * rate, 0) }
        val paused = now - 25 * 60_000L
        repeat(60 * 120) { now += 500; trim.update(now, now * rate, now - paused) }
        assertTrue(trim.cut / rate < paused)
        assertTrue(trim.left(LiveWindow(0, now, paused)).startMillis <= paused)
    }

    /** Around ads the player can't always tell how far it has loaded. Nobody seems to be behind then. */
    @Test fun whatIsBeingWatchedStaysWhileThePlayerDoesNotKnowTheEnd() {
        val disk = RewindDisk(30 * 60_000L, Files.createTempDirectory("thysttv-rewind").also { it.toFile().deleteOnExit() }) {}
        var now = 0L
        fun follow(position: Long?, valid: Boolean = true): LiveWindow {
            now += 500
            val at = position ?: now
            return disk.follow(now, now * rate, LiveWindow(0, if (valid) now else at, at, valid = valid))
        }
        repeat(20 * 120) { follow(null) }
        val paused = now
        repeat(45 * 120) { follow(paused) }
        repeat(10 * 120) { follow(paused, valid = false) }
        assertTrue(follow(paused).startMillis < paused - 30_000)
        // Back at the newest part, the old one goes again.
        repeat(120) { follow(null) }
        assertEquals(30.0, follow(null).availableMillis / 60_000.0, .5)
    }

    @Test fun aStalledStreamDoesNotAge() {
        val trim = RewindTrim(30 * 60_000L)
        var now = 0L
        repeat(20 * 120) { now += 500; trim.update(now, now * rate, 0) }
        val size = now * rate
        repeat(60 * 120) { now += 500; trim.update(now, size, 0) }
        assertEquals(0, trim.cut)
        // The hour without video still doesn't count once it goes on: this is 29 minutes of video.
        repeat(9 * 120) { now += 500; trim.update(now, size + (it + 1) * 500 * rate, 0) }
        assertEquals(0, trim.cut)
    }

    @Test fun theSizeIsReadFromThePlayersState() {
        assertEquals(123_456L, RewindDisk.written("""{"cache-end":12.5,"file-cache-bytes":123456,"fw-bytes":9}"""))
        assertEquals(0L, RewindDisk.written("""{"cache-end":12.5}"""))
        assertEquals(0L, RewindDisk.written(null))
    }

    @Test fun littleSpaceKeepsLess() {
        val trim = RewindTrim(240 * 60_000L)
        var now = 0L
        repeat(20 * 120) { now += 500; trim.update(now, now * rate, 0, room = false) }
        assertEquals(5.0, (now - trim.cut / rate) / 60_000.0, .3)
    }

    @Test fun theSpaceIsGivenBackWhileTheFileIsWritten() {
        if (!Platform.isWindows()) return
        val folder = Files.createTempDirectory("thysttv-rewind")
        val file = folder.resolve("mpv-cache-abcdef.dat")
        val disk = RewindDisk(60_000L, folder, freeSpace = { 4 * gib }) { it() }
        try {
            Files.newOutputStream(file).use { out ->
                val block = ByteArray(1024 * 1024) { 7 }
                var now = 0L
                repeat(120) { out.write(block); now += 1_000; disk.follow(now, (it + 1L) * block.size, LiveWindow(0, now, now)) }
            }
            assertEquals(120L * 1024 * 1024, Files.size(file))
            val used = spaceTaken(file)
            assertTrue(used < 100L * 1024 * 1024, "$used")
            Files.newByteChannel(file).use { channel ->
                val end = java.nio.ByteBuffer.allocate(16)
                channel.position(119L * 1024 * 1024).read(end)
                assertTrue(end.array().all { it == 7.toByte() })
            }
            assertNull(RewindDisk.prepare(RewindKeep.Memory, folder))
            assertTrue(Files.notExists(file), "What a crash left behind goes")
        } finally { folder.toFile().deleteRecursively() }
    }
}

/** How much of the disk a file takes, without the holes in it. */
internal fun spaceTaken(file: java.nio.file.Path): Long {
    val high = IntByReference()
    val low = Function.getFunction("kernel32", "GetCompressedFileSizeW").invokeInt(arrayOf(WString(file.toString()), high))
    return (high.value.toLong() shl 32) or (low.toLong() and 0xFFFFFFFFL)
}
