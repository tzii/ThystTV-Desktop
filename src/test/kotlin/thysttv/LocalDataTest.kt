package thysttv

import java.io.FileInputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.WRITE
import kotlin.test.*

class LocalDataTest {
    @Test fun onlyOneCopyUsesTheDataFolder() {
        val dir = Files.createTempDirectory("thysttv-data")
        try {
            val file = dir.resolve("new").resolve("app.lock")
            val first = assertNotNull(claimDataFolder(file, 0))
            assertNull(claimDataFolder(file, 0))
            // Closing the first copy lets a waiting one in.
            Thread { Thread.sleep(200); first.close() }.start()
            assertNotNull(claimDataFolder(file, 10_000)).close()
        } finally { dir.toFile().deleteRecursively() }
    }

    /** Runs [work] while something else holds the file for a moment, as virus scanners do on Windows. */
    private fun <T> held(file: Path, whole: Boolean, work: () -> T): T {
        val holder: AutoCloseable = if (whole) FileChannel.open(file, WRITE).also { it.lock() } else FileInputStream(file.toFile())
        val release = Thread { Thread.sleep(150); holder.close() }.apply { start() }
        return try { work() } finally { release.join() }
    }

    @Test fun aFileThatIsHeldForAMomentIsWaitedFor() {
        org.junit.Assume.assumeTrue(com.sun.jna.Platform.isWindows())
        val file = Files.createTempDirectory("thysttv-held").resolve("a.json")
        assertTrue(LocalData.write(file, "one".toByteArray()))
        assertEquals("one", held(file, whole = true) { LocalData.read(file, 100) }?.decodeToString())
        assertTrue(held(file, whole = false) { LocalData.write(file, "two".toByteArray()) })
        assertEquals("two", LocalData.read(file, 100)?.decodeToString())
        assertNull(LocalData.read(file.resolveSibling("none.json"), 100))
        assertEquals(1, Files.list(file.parent).use { it.count() }, "Nothing is left behind")
    }
}
