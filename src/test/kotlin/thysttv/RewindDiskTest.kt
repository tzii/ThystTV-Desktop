package thysttv

import com.sun.jna.Function
import com.sun.jna.Platform
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RewindDiskTest {
    private val rate = 1_000L // bytes a millisecond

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
        val disk = RewindDisk(60_000L, folder) { it() }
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
