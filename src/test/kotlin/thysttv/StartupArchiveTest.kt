package thysttv

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.setLastModifiedTime
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StartupArchiveTest {
    private val runtime = Files.createTempDirectory("thysttv-runtime")
    private val commands = mutableListOf<List<String>>()
    private var succeeds = true
    private val startup = StartupArchive(runtime, "app\\a.jar;app\\b.jar") { command ->
        commands += command
        val made = Path.of(command.first { it.startsWith("-XX:SharedArchiveFile=") }.substringAfter('='))
        made.writeText("archive ${commands.size}")
        made.toFile().setReadOnly()
        succeeds
    }
    private val archive = runtime.resolve("startup.jsa")

    @Test fun oneArchivePerVersion() {
        assertFalse(startup.make(), "Started from source, without a class list")
        val classes = runtime.resolve("startup.lst")
        classes.writeText("java/lang/Object")
        assertTrue(startup.make())
        assertEquals("archive 1", archive.readText())
        assertTrue("app\\a.jar;app\\b.jar" in commands.single())
        assertFalse(startup.make(), "Already there")

        // A newer version was extracted over this one.
        classes.setLastModifiedTime(FileTime.fromMillis(1_700_000_000_000))
        assertTrue(startup.make())
        assertEquals("archive 2", archive.readText())
    }

    @Test fun aFailedAttemptLeavesNothingBehind() {
        runtime.resolve("startup.lst").writeText("java/lang/Object")
        succeeds = false
        assertFalse(startup.make())
        assertFalse(archive.exists() || runtime.resolve("startup.tmp").exists())
        succeeds = true
        assertTrue(startup.make(), "Tried again at the next start")
    }
}
