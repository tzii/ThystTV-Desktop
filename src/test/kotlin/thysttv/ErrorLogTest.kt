package thysttv

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.window.application
import java.nio.file.Files
import kotlin.test.*

class ErrorLogTest {
    @Test fun savesWhatHappenedWithoutAddressesAndEachErrorOnce() {
        val folder = Files.createTempDirectory("thysttv-errors")
        try {
            val file = folder.resolve("data/errors.txt")
            val log = ErrorLog(file)
            val error = IllegalStateException("No answer from https://example.ttvnw.net/v1/playlist/secret.m3u8?token=1", RuntimeException("inner"))
            assertEquals(file, log.save(error))
            log.save(error)
            log.save(IllegalArgumentException("another"))
            log.save(java.io.IOException("socks5://me:hidden@proxy.example failed for ${System.getProperty("user.home")}${java.io.File.separator}Videos"))
            val text = Files.readString(file)
            assertEquals(1, Regex("IllegalStateException").findAll(text).count())
            assertTrue("ErrorLogTest" in text && "inner" in text && "another" in text)
            assertFalse("secret" in text || "ttvnw" in text || "hidden" in text || "proxy.example" in text)
            assertFalse(System.getProperty("user.home") in text, "The folder has the user's name in it")
        } finally { folder.toFile().deleteRecursively() }
    }

    /** Main() depends on this to notice an error that would otherwise end the app without a word. */
    @Test fun anErrorInATaskOfTheAppReachesWhoeverStartedIt() {
        val error = assertFails { application(exitProcessOnExit = false) { LaunchedEffect(Unit) { error("task") } } }
        assertEquals("task", error.message)
    }
}
