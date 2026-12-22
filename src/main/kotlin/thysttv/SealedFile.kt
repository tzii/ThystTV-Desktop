package thysttv

import com.sun.jna.platform.win32.Crypt32Util
import com.sun.jna.platform.win32.WinCrypt
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Windows encrypts the file for the current Windows account (DPAPI), so a copy is useless on another computer or to
 * another user. Without that protection nothing is ever written.
 */
internal class SealedFile(
    private val file: Path,
    private val protect: (ByteArray) -> ByteArray = { Crypt32Util.cryptProtectData(it, WinCrypt.CRYPTPROTECT_UI_FORBIDDEN) },
    private val unprotect: (ByteArray) -> ByteArray = { Crypt32Util.cryptUnprotectData(it, WinCrypt.CRYPTPROTECT_UI_FORBIDDEN) },
) {
    fun exists(): Boolean = Files.isRegularFile(file)

    /** After [load]: the file is there, but something kept it from being read. It can be fine the next time. */
    @Volatile var held = false
        private set

    /** Null when the file is missing, damaged or [parse] can't use it. */
    @Synchronized
    fun <T> load(limit: Int, parse: (String) -> T?): T? = try {
        held = false
        LocalData.readOrFail(file, limit)?.let { parse(unprotect(it).toString(Charsets.UTF_8)) }
    } catch (_: IOException) { held = true; null } catch (_: SecurityException) { held = true; null } catch (_: RuntimeException) { null } catch (_: LinkageError) { null }

    @Synchronized
    fun save(text: () -> String): Boolean = try {
        LocalData.write(file, protect(text().toByteArray()))
    } catch (_: RuntimeException) { false } catch (_: LinkageError) { false }

    @Synchronized
    fun clear(): Boolean = try { Files.deleteIfExists(file); true } catch (_: IOException) { false } catch (_: SecurityException) { false }
}
