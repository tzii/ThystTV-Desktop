package thysttv

import com.sun.jna.Platform
import com.sun.jna.platform.win32.Crypt32Util
import com.sun.jna.platform.win32.WinCrypt
import kotlinx.serialization.json.*
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Keeps one sign-in between launches. Windows encrypts it for the current Windows account (DPAPI), so a copy of the
 * file is useless on another computer or to another user. Without that protection nothing is ever written.
 */
internal class TwitchSessionStore(
    private val file: Path,
    private val protect: (ByteArray) -> ByteArray = { Crypt32Util.cryptProtectData(it, WinCrypt.CRYPTPROTECT_UI_FORBIDDEN) },
    private val unprotect: (ByteArray) -> ByteArray = { Crypt32Util.cryptUnprotectData(it, WinCrypt.CRYPTPROTECT_UI_FORBIDDEN) },
) {
    fun exists(): Boolean = Files.isRegularFile(file)

    @Synchronized
    fun load(): TwitchSession? = try {
        LocalData.read(file, MAX_BYTES)?.let { read(unprotect(it).toString(Charsets.UTF_8)) }
    } catch (_: RuntimeException) { null } catch (_: LinkageError) { null }

    @Synchronized
    fun save(session: TwitchSession): Boolean = try {
        LocalData.write(file, protect(write(session).toByteArray()))
    } catch (_: RuntimeException) { false } catch (_: LinkageError) { false }

    @Synchronized
    fun clear(): Boolean = try { Files.deleteIfExists(file); true } catch (_: IOException) { false } catch (_: SecurityException) { false }

    private fun write(session: TwitchSession) = buildJsonObject {
        put("format", FORMAT)
        put("client", session.clientId)
        put("access", session.accessToken)
        session.refreshToken?.let { put("refresh", it) }
        put("user", session.userId)
        put("login", session.login)
        putJsonArray("scopes") { session.scopes.forEach { add(it) } }
        put("expires", session.expiresAtMillis)
    }.toString()

    private fun read(text: String): TwitchSession? {
        val root = Json.parseToJsonElement(text) as? JsonObject ?: return null
        fun field(key: String, pattern: Regex) = (root[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(pattern::matches)
        if (field("format", printable) != FORMAT) return null
        val scopes = (root["scopes"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(printable::matches) } ?: return null
        return TwitchSession(field("client", Regex("[A-Za-z0-9]{1,128}")) ?: return null, field("access", printable) ?: return null,
            field("user", Regex("[0-9]{1,32}")) ?: return null, field("login", Regex("[A-Za-z0-9_]{1,25}")) ?: return null,
            scopes.toSet(), (root["expires"] as? JsonPrimitive)?.longOrNull ?: return null, field("refresh", printable))
    }

    companion object {
        private const val FORMAT = "thysttv-twitch-session/1"
        private const val MAX_BYTES = 64 * 1024
        private val printable = Regex("[!-~]{1,8192}")

        /** Null where the sign-in can't be encrypted, so it stays in memory there. */
        fun forThisComputer(): TwitchSessionStore? {
            if (!Platform.isWindows()) return null
            return TwitchSessionStore(LocalData.path("twitch-session-v1.bin"))
        }
    }
}
