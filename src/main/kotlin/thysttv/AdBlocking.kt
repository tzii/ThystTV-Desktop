package thysttv

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI

/**
 * A public server that asks Twitch for a stream from a country where Twitch shows no ads, and passes the playlist on.
 * The video still comes from Twitch. The same servers as in XtraPlus and the TTV LOL PRO browser extension.
 */
@Immutable
internal data class AdServer(val id: String, val name: String, val host: String) {
    fun addressFor(login: String) =
        URI("https://$host/live/${encode(login.lowercase())}?allow_source=true&allow_audio_only=true&fast_bread=true&supported_codecs=h264")

    companion object {
        val all = listOf(
            AdServer("luminous-eu", "Luminous · Europe", "eu.luminous.dev"),
            AdServer("luminous-eu2", "Luminous · Europe 2", "eu2.luminous.dev"),
            AdServer("nadeko", "Nadeko · Europe", "twitch-al.nadeko.net"),
            AdServer("perfprod-as", "PerfProd · Asia", "lb-as.cdn-perfprod.com"),
            AdServer("luminous-as", "Luminous · Asia", "as.luminous.dev"),
        )
    }
}

/** Where a live stream's playlists came from. No [server] means Twitch or the viewer's own address. */
internal class LiveSource(val qualities: List<TwitchQuality>, val server: AdServer? = null)

/** Whether Twitch put an ad into this playlist of one quality. */
internal fun hasAd(playlist: String): Boolean = playlist.lineSequence().any { it.startsWith("#EXT-X-DATERANGE") && "twitch-stitched-ad" in it }

/** Only Twitch's own video addresses are taken from a public server, so that it can't send the player anywhere else. */
private fun fromTwitch(quality: TwitchQuality) = runCatching { URI(quality.url).host }.getOrNull()?.endsWith(".ttvnw.net") == true

/** The channel's qualities from [server], or null when it doesn't answer, gives nothing useful or plays an ad itself. */
internal suspend fun askAdServer(server: AdServer, login: String, get: suspend (URI) -> HelixReply): List<TwitchQuality>? = try {
    get(server.addressFor(login)).takeIf { it.status == 200 }?.let { parseQualities(it.body) }?.filter(::fromTwitch)?.takeIf { it.isNotEmpty() }
        ?.takeIf { found -> get(URI(found.first().url)).let { it.status == 200 && !hasAd(it.body) } }
} catch (_: java.io.IOException) { null } catch (_: HelixException) { null } catch (_: IllegalArgumentException) { null }

/**
 * The first useful answer. The next server is asked as soon as one fails, or after [HEAD_START] without an answer.
 * The requests don't belong to the caller, because one to a dead server can't be interrupted while it connects.
 */
internal suspend fun <T : Any, S> firstAnswer(servers: List<S>, headStart: Long = HEAD_START, limit: Long = AT_MOST, ask: suspend (S) -> T?): T? {
    val asking = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    try {
        return withTimeoutOrNull(limit) {
            val answers = Channel<List<T>>(Channel.UNLIMITED)
            var asked = 0
            var open = 0
            while (true) {
                if (asked < servers.size) {
                    val server = servers[asked++]
                    open++
                    asking.launch { answers.send(listOfNotNull(try { ask(server) } catch (_: Exception) { null })) }
                } else if (open == 0) return@withTimeoutOrNull null
                val answer = if (asked < servers.size) withTimeoutOrNull(headStart) { answers.receive() } else answers.receive()
                if (answer != null) { open--; answer.firstOrNull()?.let { return@withTimeoutOrNull it } }
            }
            @Suppress("UNREACHABLE_CODE") null
        }
    } finally { asking.cancel() }
}

private const val HEAD_START = 1_500L
private const val AT_MOST = 8_000L

/** Shown in the menu and in Settings, for example "Luminous · Europe". */
internal fun PlaylistProxy.serverLabel(): String = when {
    useAddress -> "Your own address"
    else -> AdServer.all.firstOrNull { it.id == server }?.name ?: "Automatic"
}

internal val PlaylistProxy.blocking: Boolean get() = useAddress || blockAds

/** Off also stops using the viewer's own address, which is kept for the next time. */
internal fun PlaylistProxy.withBlocking(on: Boolean) = if (on) copy(blockAds = true) else copy(blockAds = false, useAddress = false)

/** Ad blocking in Settings. Acts right away. */
@Composable
internal fun AdBlockSection(proxy: PlaylistProxy, save: (PlaylistProxy) -> Boolean, onAdvanced: () -> Unit) {
    val look = LocalLook.current
    val scope = rememberCoroutineScope()
    var choosing by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<Map<String, Long?>?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    fun onChange(next: PlaylistProxy) { problem = if (save(next)) null else "Couldn’t save this on your PC." }

    SettingSwitch("Block ads on live streams", proxy.blocking, "Opens streams through a server in a country where Twitch shows no ads") { onChange(proxy.withBlocking(it)) }
    if (proxy.blocking) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("Server", color = look.text, style = ThystType.body)
            Text(if (proxy.useAddress) "Set under Advanced" else if (proxy.server.isBlank()) "The first one that works, and another when an ad gets through" else "Only this one; without it, Twitch’s own stream plays",
                color = look.quiet, style = ThystType.caption)
        }
        Box {
            TButton(proxy.serverLabel(), ButtonVariant.Secondary, trailingIcon = TIcon.ChevronDown, compact = true, description = "Ad blocking server, ${proxy.serverLabel()}") { choosing = true }
            DropdownMenu(choosing, { choosing = false }) {
                val chosen = proxy.server.takeUnless { proxy.useAddress }
                for ((id, name) in listOf("" to "Automatic") + AdServer.all.map { it.id to it.name }) DropdownMenuItem(
                    { Text(name, fontWeight = if (id == chosen) FontWeight.Bold else null) },
                    { choosing = false; onChange(proxy.copy(blockAds = true, useAddress = false, server = id)) },
                )
                HorizontalDivider()
                DropdownMenuItem({ Text("Your own address…") }, { choosing = false; onAdvanced() })
            }
        }
    }
    results?.let { found ->
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for (server in AdServer.all) Row(Modifier.fillMaxWidth()) {
                val took = found[server.id]
                Text(server.name, Modifier.weight(1f), color = look.quiet, style = ThystType.caption)
                Text(if (took == null) "No answer" else "Works · $took ms", color = if (took == null) look.warning else look.good, style = ThystType.caption)
            }
        }
    }
    problem?.let { Text(it, color = look.warning, style = ThystType.caption) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TButton(if (testing) "Testing…" else "Test the servers", ButtonVariant.Secondary, compact = true, enabled = !testing) {
            testing = true
            problem = null
            scope.launch {
                try {
                    val login = try { TwitchGql().streams().items.firstOrNull()?.login } catch (_: HelixException) { null } catch (_: java.io.IOException) { null }
                    if (login == null) { results = null; problem = "Couldn’t reach Twitch to test with a live stream." }
                    else results = coroutineScope {
                        AdServer.all.map { server -> async {
                            val start = System.nanoTime()
                            server.id to firstAnswer(listOf(server)) { askAdServer(it, login) { uri -> webRequest(uri) } }?.let { (System.nanoTime() - start) / 1_000_000 }
                        } }.awaitAll().toMap()
                    }
                } finally { testing = false }
            }
        }
        TButton("Advanced…", ButtonVariant.Secondary, compact = true, onClick = onAdvanced)
    }
    Text("The server sees your IP address and which channels you open, but not your account. The video itself still comes from Twitch. Twitch doesn’t want its ads blocked.",
        color = look.quiet, style = ThystType.caption)
}
