package thysttv

import java.net.URI
import java.security.MessageDigest

/** Portable, explicitly shared playback only. Nothing here signs in, writes history or fetches URLs. */
internal class TwitchVodHandoff private constructor(val vodId: String, val positionMillis: Long) {
    val url: String get() = "https://www.twitch.tv/videos/$vodId?t=${positionMillis / 1_000}s"

    /** The account marker prevents accidentally applying a code under a different signed-in user.
     * This is not a credential, authorization mechanism or encrypted watch history. */
    fun accountCode(userId: String): String? {
        val account = accountMarker(userId) ?: return null
        val body = "$PREFIX:$account:$vodId:${positionMillis / 1_000}"
        return "$body:${sha256(body).take(16)}"
    }

    companion object {
        const val MAX_MS = 604_800_000L
        private const val PREFIX = "thystvod1"
        private val hosts = setOf("www.twitch.tv", "m.twitch.tv", "twitch.tv")
        private val videoId = Regex("[1-9][0-9]{0,19}")
        private val userIdPattern = Regex("[1-9][0-9]{0,31}")
        private val path = Regex("/videos/([1-9][0-9]{0,19})/?")
        private val queryName = Regex("[A-Za-z0-9_]{1,64}")
        private val compactTimestamp = Regex("(?:(\\d{1,6})h)?(?:(\\d{1,8})m)?(?:(\\d{1,10})s)?")
        private val code = Regex("$PREFIX:([0-9a-f]{64}):([1-9][0-9]{0,19}):(0|[1-9][0-9]{0,5}):([0-9a-f]{16})")
        private const val HEX = "0123456789abcdef"

        fun fromPosition(vodId: String, positionMillis: Long): TwitchVodHandoff? =
            // Android's local player additionally parses a positive signed Long from the ID.
            if (videoId.matches(vodId) && vodId.toLongOrNull() != null && positionMillis in 0..MAX_MS)
                TwitchVodHandoff(vodId, positionMillis / 1_000 * 1_000) else null

        /** Only the canonical Twitch video families with a single, explicit bounded timestamp.
         * Tracking fields are ignored and never displayed, saved, fetched or returned. */
        fun parseLink(input: String): TwitchVodHandoff? {
            if (input.length !in 1..2048 || input.any { it.isISOControl() }) return null
            val uri = runCatching { URI(input.trim()) }.getOrNull() ?: return null
            val host = uri.host?.lowercase() ?: return null
            if (!uri.scheme.equals("https", true) || host !in hosts ||
                !uri.rawAuthority.equals(host, true)) return null
            val id = path.matchEntire(uri.rawPath ?: return null)?.groupValues?.get(1) ?: return null
            val fields = uri.rawQuery?.split('&') ?: return null
            // Refuse noncanonical parameter names, including an encoded second "t".
            if (fields.any { !queryName.matches(it.substringBefore('=')) }) return null
            val timestamp = fields.filter { it.substringBefore('=') == "t" }
                .singleOrNull()?.substringAfter('=', "") ?: return null
            val seconds = if (timestamp.isNotEmpty() && timestamp.all { it in '0'..'9' }) timestamp.toLongOrNull()
            else {
                if (timestamp.isEmpty()) return null
                val parts = compactTimestamp.matchEntire(timestamp)?.groupValues ?: return null
                (parts[1].toLongOrNull() ?: 0) * 3_600 + (parts[2].toLongOrNull() ?: 0) * 60 +
                    (parts[3].toLongOrNull() ?: 0)
            } ?: return null
            if (seconds !in 0..MAX_MS / 1_000) return null
            return fromPosition(id, seconds * 1_000)
        }

        fun parseForAccount(userId: String, input: String): TwitchVodHandoff? {
            if (input.length > 200 || input.any { it.isISOControl() }) return null
            val clean = input.trim()
            val (_, account, id, timestamp, checksum) = code.matchEntire(clean)?.groupValues ?: return null
            val expected = accountMarker(userId) ?: return null
            if (!same(account, expected) || !same(checksum, sha256(clean.substringBeforeLast(':')).take(16))) return null
            return fromPosition(id, timestamp.toLong() * 1_000)
        }

        fun resemblesAccountCode(input: String): Boolean = input.trimStart().startsWith("$PREFIX:")

        private fun accountMarker(userId: String): String? =
            userId.takeIf(userIdPattern::matches)?.let { sha256("thyst-vod-handoff/account/1\u0000$it") }

        private fun same(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
        private fun sha256(input: String): String = buildString(64) {
            for (byte in MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))) {
                val n = byte.toInt() and 0xff
                append(HEX[n shr 4]).append(HEX[n and 0xf])
            }
        }
    }
}
