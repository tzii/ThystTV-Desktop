package thysttv

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import java.net.URI
import kotlin.random.Random

/** A message that is safe to show. Playlist URLs carry a playback token, so they are never included. */
internal open class PlaybackUnavailable(message: String) : Exception(message)
internal class ChannelOffline : PlaybackUnavailable(tr("This channel is offline."))

internal data class TwitchQuality(
    val name: String, val url: String, val height: Int? = null, val fps: Int? = null,
    val audioOnly: Boolean = false, val source: Boolean = false, val bitrate: Long? = null,
) {
    override fun toString() = "TwitchQuality($name)"
}

internal const val AUDIO_QUALITY = "Audio only"
private val PROXY_FAILED get() = tr("Couldn’t reach Twitch through your HTTP proxy. Check Advanced under Ad blocking in Settings.")

internal fun qualityLabel(height: Int?, fps: Int?): String? =
    height?.let { if (fps != null && fps > 30) "${it}p$fps" else "${it}p" }

private val attribute = Regex("([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)")

/** Read a multivariant playlist. Unknown tags are ignored; only HTTPS variants are kept. [from] completes short addresses in it. */
internal fun parseQualities(playlist: String, from: URI? = null): List<TwitchQuality> {
    if (!playlist.trimStart('\uFEFF', ' ', '\n', '\r').startsWith("#EXTM3U")) return emptyList()
    val found = mutableListOf<TwitchQuality>()
    var pending: Map<String, String>? = null
    for (raw in playlist.lineSequence()) {
        val line = raw.trim().let { if (from == null || it.isEmpty() || it.startsWith("#")) it else runCatching { from.resolve(it).toString() }.getOrDefault("") }
        if (line.startsWith("#EXT-X-STREAM-INF:")) {
            pending = attribute.findAll(line.substringAfter(':')).associate { it.groupValues[1] to it.groupValues[2].trim('"') }
        } else if (line.isNotEmpty() && !line.startsWith("#")) {
            val tags = pending ?: continue
            pending = null
            if (!isSecureUrl(line)) continue
            val height = tags["RESOLUTION"]?.substringAfter('x', "")?.toIntOrNull()
            val id = tags["STABLE-VARIANT-ID"] ?: tags["VIDEO"].orEmpty()
            val audio = height == null && (id.startsWith("audio", true) || tags["CODECS"]?.startsWith("mp4a") == true)
            // Old recordings omit the frame rate; their variant name still has it.
            val fps = tags["FRAME-RATE"]?.toDoubleOrNull()?.let { Math.round(it).toInt() }
                ?: id.substringAfter('p', "").toIntOrNull()
            val name = if (audio) AUDIO_QUALITY else qualityLabel(height, fps) ?: tags["IVS-NAME"]?.take(24) ?: continue
            found += TwitchQuality(name, line, height, fps, audio,
                source = tags["IVS-VARIANT-SOURCE"] == "source" || id == "chunked",
                bitrate = tags["BANDWIDTH"]?.toLongOrNull()?.takeIf { it in 1..200_000_000 })
        }
    }
    val sorted = found.distinctBy { it.name }.sortedWith(compareBy<TwitchQuality> { it.audioOnly }
        .thenByDescending { it.height ?: 0 }.thenByDescending { it.fps ?: 0 })
    // Some channels upload every quality themselves. The label only helps when it tells one apart.
    return if (sorted.count { it.source } <= 1) sorted else sorted.map { it.copy(source = false) }
}

/** An exact earlier choice wins; otherwise the best quality no taller than it, then the smallest available. */
internal fun pickQuality(qualities: List<TwitchQuality>, preferred: String?): TwitchQuality? {
    if (preferred == null) return qualities.firstOrNull()
    qualities.firstOrNull { it.name == preferred }?.let { return it }
    val wanted = preferred.substringBefore('p').toIntOrNull() ?: return qualities.firstOrNull()
    val video = qualities.filterNot { it.audioOnly }
    return video.firstOrNull { (it.height ?: Int.MAX_VALUE) <= wanted } ?: video.lastOrNull() ?: qualities.firstOrNull()
}

/** Resolves Twitch media to playlists for the native player, as the Android app does. Signed out. */
internal class TwitchStreams(
    private val gql: TwitchGql = TwitchGql(),
    private val proxy: suspend () -> PlaylistProxy = { PlaylistProxies.current() },
    private val proxiedGql: (ProxyRoute) -> TwitchGql = ::gqlThrough,
    private val proxiedGet: suspend (URI, ProxyRoute) -> HelixReply = { uri, route -> webRequest(uri, through = route) },
    private val get: suspend (URI) -> HelixReply = { webRequest(it) },
) {
    suspend fun live(login: String, onProxyFailed: () -> Unit = {}): List<TwitchQuality> = liveSource(login, onProxyFailed = onProxyFailed).qualities

    /**
     * [onProxyFailed] is told when the viewer's own address or the ad blocking servers gave no playlist and Twitch was
     * asked instead. Servers in [avoid] already played an ad in this stream.
     */
    suspend fun liveSource(login: String, avoid: Set<String> = emptySet(), onProxyFailed: () -> Unit = {}): LiveSource {
        val settings = proxy()
        if (settings.useAddress) {
            val address = settings.addressFor(login.lowercase())
            val found = try {
                address?.let { uri -> get(uri).takeIf { it.status == 200 }?.let { parseQualities(it.body, uri) } }
            } catch (_: java.io.IOException) { null } catch (_: HelixException) { null }
            if (!found.isNullOrEmpty()) return LiveSource(found)
            onProxyFailed()
        } else if (settings.blockAds) {
            val servers = AdServer.all.filter { (settings.server.isBlank() || it.id == settings.server) && it.id !in avoid }.sortedByDescending { it.id == lastGood }
            firstAnswer(servers) { server -> askAdServer(server, login, get)?.let { LiveSource(it, server) } }?.let { lastGood = it.server?.id; return it }
            onProxyFailed()
        }
        val route = settings.route
        val token = if (settings.proxyToken && route != null) {
            // With a status, the proxy worked and Twitch itself refused.
            try { proxiedGql(route).liveToken(login) } catch (e: HelixException) { throw if (e.status == null) PlaybackUnavailable(PROXY_FAILED) else e }
        } else gql.liveToken(login)
        return LiveSource(playlist("api/v2/channel/hls/${login.lowercase()}", token, "fast_bread=true", live = true, route.takeIf { settings.proxyPlaylist }).qualities)
    }

    /** Whether an ad is in what [quality] plays right now. */
    suspend fun adIn(quality: TwitchQuality): Boolean =
        try { get(URI(quality.url)).let { it.status == 200 && hasAd(it.body) } } catch (_: java.io.IOException) { false } catch (_: HelixException) { false }

    suspend fun video(videoId: String): List<TwitchQuality> {
        suspend fun master(android: Boolean) =
            playlist("vod/v2/$videoId", gql.vodToken(videoId, android), "include_unavailable=true", live = false)

        // Some progressive VoD masters expose only the first 30 seconds to an HLS player.
        // As on Android, try the other rendition once, signed out and only after a playable
        // answer. A refusal on the first request must reach the viewer unchanged.
        val first = master(android = false)
        if (!first.weaver) return first.qualities
        val alternative = withTimeoutOrNull(3_500) {
            try {
                master(android = true)
            } catch (_: PlaybackUnavailable) {
                null
            } catch (_: HelixException) {
                null
            }
        }
        return alternative?.takeUnless { it.weaver || it.qualities.all { quality -> quality.audioOnly } }
            ?.qualities ?: first.qualities
    }

    suspend fun clip(slug: String): List<TwitchQuality> = gql.clipQualities(slug)

    private class Master(val qualities: List<TwitchQuality>, val weaver: Boolean)

    private suspend fun playlist(path: String, token: PlaybackToken, extra: String, live: Boolean, through: ProxyRoute? = null): Master {
        val reply = try {
            val uri = URI("https://usher.ttvnw.net/$path.m3u8?allow_source=true&allow_audio_only=true&$extra" +
                "&p=${Random.nextInt(9_999_999)}&supported_codecs=h264&sig=${encode(token.signature)}&token=${encode(token.value)}")
            if (through == null) get(uri) else proxiedGet(uri, through)
        } catch (e: java.io.IOException) {
            throw PlaybackUnavailable(if (through == null) tr("Couldn’t reach Twitch. Check your connection and retry.") else PROXY_FAILED)
        }
        if (reply.status != 200) throw refusal(reply, live)
        val qualities = parseQualities(reply.body).ifEmpty { throw PlaybackUnavailable(tr("Twitch returned no playable quality.")) }
        val weaver = !live && (reply.body.contains("weaver_cluster", ignoreCase = true) ||
            reply.body.contains("elastic-weaver", ignoreCase = true))
        return Master(qualities, weaver)
    }

    private fun refusal(reply: HelixReply, live: Boolean): PlaybackUnavailable {
        val row = try {
            (Json.parseToJsonElement(reply.body) as? JsonArray)?.firstOrNull() as? JsonObject
        } catch (_: IllegalArgumentException) { null }
        val code = (row?.get("error_code") as? JsonPrimitive)?.contentOrNull.orEmpty()
        return if (live && reply.status == 404 && "geoblock" !in code) ChannelOffline() else PlaybackUnavailable(when {
            "geoblock" in code -> tr("Twitch doesn’t offer this in your region.")
            reply.status == 403 -> if (live) tr("Twitch limits this stream to certain viewers. Try Twitch’s own player.")
                else tr("This video is for subscribers. Try Twitch’s own player.")
            reply.status == 404 -> tr("This video isn’t available anymore.")
            else -> tr("Twitch couldn’t start playback. Try again.")
        })
    }

    private companion object {
        /** Asked first the next time, so that a dead server costs its waiting time only once. */
        @Volatile var lastGood: String? = null
    }
}
