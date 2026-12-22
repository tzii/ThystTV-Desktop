package thysttv

import com.sun.jna.Platform
import kotlinx.serialization.json.*

/** Keeps one sign-in between launches, encrypted for this Windows account. */
internal class TwitchSessionStore(private val file: SealedFile) {
    fun exists(): Boolean = file.exists()
    fun load(): TwitchSession? = file.load(MAX_BYTES, ::read)
    /** After [load]: it is there, but couldn't be read this time. */
    val held get() = file.held
    fun save(session: TwitchSession): Boolean = file.save { write(session) }
    fun clear(): Boolean = file.clear()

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
            return TwitchSessionStore(SealedFile(LocalData.path("twitch-session-v1.bin")))
        }
    }
}
