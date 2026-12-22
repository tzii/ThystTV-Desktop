package thysttv

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.window.DefaultWindowExceptionHandlerFactory
import androidx.compose.ui.window.WindowExceptionHandler
import androidx.compose.ui.window.WindowExceptionHandlerFactory
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
import java.time.LocalDateTime

/**
 * Errors nothing in the app expected, kept in a file on this PC. The app runs without a console, so without this it
 * would close and leave nothing that tells why.
 */
internal class ErrorLog(private val file: Path = LocalData.path("errors.txt")) {
    private var last: Throwable? = null

    /** The file, or null if it couldn't be written. The same error can arrive in several ways and is saved once. */
    @Synchronized
    fun save(error: Throwable, at: LocalDateTime = LocalDateTime.now()): Path? {
        if (error === last) return file
        last = error
        return try {
            Files.createDirectories(file.toAbsolutePath().parent)
            if (Files.exists(file) && Files.size(file) > LIMIT) Files.delete(file)
            // Playlist addresses contain the viewer's IP address and access to the stream.
            val text = error.stackTraceToString().replace(address, "[address]").replace(home, "~", ignoreCase = true).take(LIMIT)
            Files.writeString(file, "$at  ThystTV ${AppVersion.current}\n$text\n", CREATE, APPEND)
            file
        } catch (_: IOException) { null } catch (_: SecurityException) { null }
    }

    /** For threads whose errors nobody handles. The app itself keeps running after most of them. */
    fun watchThreads() = Thread.setDefaultUncaughtExceptionHandler { thread, error ->
        System.err.println("[thysttv] Unexpected error in ${thread.name}: ${error.javaClass.name}")
        save(error)
    }

    /** For errors while a window is drawn or used. Compose then shows its message and closes the window. */
    @OptIn(ExperimentalComposeUiApi::class)
    val windows = WindowExceptionHandlerFactory { window ->
        val usual = DefaultWindowExceptionHandlerFactory.exceptionHandler(window)
        WindowExceptionHandler { save(it); usual.onException(it) }
    }

    private companion object {
        const val LIMIT = 256 * 1024
        val address = Regex("""(?i)\b[a-z][a-z0-9+.-]*://\S+""")
        /** Carries the name of the Windows account. */
        val home: String = System.getProperty("user.home")
    }
}
