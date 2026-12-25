package thysttv

import com.sun.jna.Function
import com.sun.jna.Platform
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinBase
import com.sun.jna.platform.win32.WinNT.HANDLE
import com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER
import java.io.IOException
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/** The first argument of a ThystTV that starts next to the clock, without a window. */
internal const val IN_BACKGROUND = "background"

/** Lets a ThystTV that is opened a second time bring up the one that is already running, which may have no window. */
internal class OtherCopy(data: Path = LocalData.path("app.lock")) {
    private val name = "Local\\ThystTV-" + MessageDigest.getInstance("SHA-256")
        .digest(data.toAbsolutePath().normalize().toString().lowercase().toByteArray()).take(16).joinToString("") { "%02x".format(it) }
    @Volatile private var event: HANDLE? = null

    /** Whether there was one to call. */
    fun call(): Boolean = Platform.isWindows() && runCatching {
        val found = Kernel32.INSTANCE.OpenEvent(EVENT_MODIFY_STATE, false, name) ?: return false
        try {
            // Windows only lets the program that the user just started bring a window to the front, and that is this one.
            Function.getFunction("user32", "AllowSetForegroundWindow").invokeInt(arrayOf(-1))
            Kernel32.INSTANCE.SetEvent(found)
        } finally { Kernel32.INSTANCE.CloseHandle(found) }
    }.getOrDefault(false)

    /** [called] runs on a thread of its own, which costs nothing while it waits. */
    fun listen(called: () -> Unit) {
        if (!Platform.isWindows() || event != null) return
        val made = Kernel32.INSTANCE.CreateEvent(null, false, false, name) ?: return
        event = made
        Thread({
            while (Kernel32.INSTANCE.WaitForSingleObject(made, WinBase.INFINITE) == WinBase.WAIT_OBJECT_0 && event != null) called()
            Kernel32.INSTANCE.CloseHandle(made)
        }, "other-copy").apply { isDaemon = true }.start()
    }

    /** From here on this one is closing, so another has to start by itself. */
    fun close() {
        val made = event ?: return
        event = null
        Kernel32.INSTANCE.SetEvent(made)
    }

    private companion object { const val EVENT_MODIFY_STATE = 2 }
}

/**
 * Starts ThystTV with Windows, next to the clock. Windows cuts its list of such programs at 260 letters each, so the
 * options for Java are in a file next to the settings. They are the same as in Start-ThystTV.cmd, which would open a console.
 */
internal class WindowsStart(
    private val folder: Path? = portableFolder(),
    private val options: Path = LocalData.path("start-with-windows.txt"),
    private val root: String = "Software\\Microsoft\\Windows\\CurrentVersion",
) {
    private val list = "$root\\Run"
    /** Where Windows notes what was turned off in its own settings or in the Task Manager. */
    private val approved = "$root\\Explorer\\StartupApproved\\Run"

    /** Only the package has a place to start from. */
    val possible get() = folder != null && Platform.isWindows()

    val on: Boolean get() = possible && runCatching {
        Advapi32Util.registryValueExists(HKEY_CURRENT_USER, list, NAME) && !turnedOff()
    }.getOrDefault(false)

    private fun turnedOff() = Advapi32Util.registryValueExists(HKEY_CURRENT_USER, approved, NAME) &&
        (Advapi32Util.registryGetBinaryValue(HKEY_CURRENT_USER, approved, NAME).firstOrNull() ?: 0).toInt() and 1 == 1

    fun set(on: Boolean): Boolean = possible && try {
        if (on) {
            write(folder!!)
            if (Advapi32Util.registryValueExists(HKEY_CURRENT_USER, approved, NAME)) Advapi32Util.registryDeleteValue(HKEY_CURRENT_USER, approved, NAME)
        } else {
            if (Advapi32Util.registryValueExists(HKEY_CURRENT_USER, list, NAME)) Advapi32Util.registryDeleteValue(HKEY_CURRENT_USER, list, NAME)
            Files.deleteIfExists(options)
        }
        true
    } catch (_: IOException) { false } catch (_: RuntimeException) { false }

    /** The folder of ThystTV can have been moved since. */
    fun refresh() {
        if (!possible) return
        try {
            if (!Advapi32Util.registryValueExists(HKEY_CURRENT_USER, list, NAME)) return
            val java = Advapi32Util.registryGetStringValue(HKEY_CURRENT_USER, list, NAME).removePrefix("\"").substringBefore('"')
            if (!Files.exists(Path.of(java)) || !Files.exists(options)) write(folder!!)
        } catch (_: IOException) {} catch (_: RuntimeException) {}
    }

    private fun write(folder: Path) {
        Files.createDirectories(options.toAbsolutePath().parent)
        // Java reads this file in the letters of this Windows language, and like Start-ThystTV.cmd it can't start from a folder with others.
        Files.write(options, javaOptions(folder).toByteArray(Charset.forName(System.getProperty("sun.jnu.encoding"))))
        Advapi32Util.registryCreateKey(HKEY_CURRENT_USER, list)
        Advapi32Util.registrySetStringValue(HKEY_CURRENT_USER, list, NAME, "\"${folder.resolve("runtime\\bin\\javaw.exe")}\" \"@${options.toAbsolutePath()}\"")
    }

    companion object {
        private const val NAME = "ThystTV"

        fun javaOptions(folder: Path): String {
            fun quoted(text: String) = "\"" + text.replace("\\", "\\\\") + "\""
            return listOf("-Dskiko.rendering.windows.direct3DSynchronousLiveResize=true", "-XX:G1PeriodicGCInterval=60000",
                quoted("-XX:SharedArchiveFile=" + folder.resolve("runtime\\startup.jsa")),
                "-cp", quoted("$folder\\app\\*"), "thysttv.MainKt", IN_BACKGROUND).joinToString("\r\n", postfix = "\r\n")
        }
    }
}
