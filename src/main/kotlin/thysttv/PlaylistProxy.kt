package thysttv

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import java.net.Authenticator
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.net.URI

/** How live streams are looked up, as in the Android app: from another address, or through an HTTP proxy. */
@Immutable
internal data class PlaylistProxy(
    val useAddress: Boolean = false,
    /** An address that answers with a playlist. [CHANNEL] in it becomes the channel's name. */
    val address: String = "",
    /** Which of the two requests before playback go through the HTTP proxy. The video itself never does. */
    val proxyToken: Boolean = false,
    val proxyPlaylist: Boolean = false,
    val host: String = "",
    val port: Int? = null,
    val user: String = "",
    val password: String = "",
    /** Open live streams through one of [AdServer.all]: the one with the id [server], or the first that works. */
    val blockAds: Boolean = false,
    val server: String = "",
) {
    val addressError: String? get() = when {
        !useAddress -> null
        CHANNEL !in address -> tr("Put {0} where the channel’s name belongs.", CHANNEL)
        addressFor("channel") == null -> tr("Use an address that starts with https://.")
        else -> null
    }
    val hostError: String? get() = when {
        !proxyToken && !proxyPlaylist -> null
        !hostName.matches(host) -> tr("Enter the proxy’s host without http://.")
        port == null || port !in 1..65535 -> tr("Enter a port from 1 to 65535.")
        else -> null
    }

    fun addressFor(login: String): URI? = address.replace(CHANNEL, encode(login)).takeIf(::isSecureUrl)?.let(::URI)

    /** Null when the proxy isn't filled in. */
    val route: ProxyRoute? get() = if (hostName.matches(host) && port != null && port in 1..65535) ProxyRoute(host, port, user, password) else null

    override fun toString() = "PlaylistProxy(redacted)"

    companion object {
        const val CHANNEL = "\$channel"
        private val hostName = Regex("[A-Za-z0-9._:\\[\\]-]{1,253}")
    }
}

internal class ProxyRoute(private val host: String, private val port: Int, user: String, password: String) {
    // Made for each connection, so the address is looked up again.
    val proxy get() = Proxy(Proxy.Type.HTTP, InetSocketAddress(host.removeSurrounding("[", "]"), port))
    val login: Authenticator? = if (user.isBlank()) null else object : Authenticator() {
        /** Only the proxy is told, never the site behind it. */
        override fun getPasswordAuthentication() =
            if (requestorType == RequestorType.PROXY) PasswordAuthentication(user, password.toCharArray()) else null
    }

    companion object {
        /** Java refuses to send a name and password to a proxy for HTTPS unless this is set before the first connection. */
        fun allowPasswords() { System.setProperty("jdk.http.auth.tunneling.disabledSchemes", "") }
    }
}

/** The proxy for this computer. It isn't part of a backup, because it can have a password. */
internal object PlaylistProxies {
    private const val FORMAT = "thysttv-playlist-proxy/1"
    private val file by lazy { SealedFile(LocalData.path("playlist-proxy-v1.bin")) }
    /** Nothing until [start], so tests never read the real one. */
    @Volatile private var loading: Deferred<PlaylistProxy> = CompletableDeferred(PlaylistProxy())

    private val shown = MutableStateFlow(PlaylistProxy())
    /** The same as [current], for the interface. */
    val now: StateFlow<PlaylistProxy> get() = shown

    fun start(scope: CoroutineScope) {
        loading = scope.async(Dispatchers.IO) { (if (file.exists()) file.load(64 * 1024, ::read) else null) ?: PlaylistProxy() }
        scope.launch { loading.await(); shown.value = current() }
    }

    suspend fun current(): PlaylistProxy = loading.await()

    fun save(next: PlaylistProxy): Boolean {
        val saved = if (next == PlaylistProxy()) file.clear() else file.save { write(next) }
        if (saved) { loading = CompletableDeferred(next); shown.value = next }
        return saved
    }

    internal fun write(proxy: PlaylistProxy) = buildJsonObject {
        put("format", FORMAT)
        put("useAddress", proxy.useAddress); put("address", proxy.address)
        put("proxyToken", proxy.proxyToken); put("proxyPlaylist", proxy.proxyPlaylist)
        put("host", proxy.host); proxy.port?.let { put("port", it) }
        put("user", proxy.user); put("password", proxy.password)
        put("blockAds", proxy.blockAds); put("server", proxy.server)
    }.toString()

    internal fun read(text: String): PlaylistProxy? {
        val root = Json.parseToJsonElement(text) as? JsonObject ?: return null
        fun text(key: String) = (root[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
        fun flag(key: String) = (root[key] as? JsonPrimitive)?.booleanOrNull == true
        if (text("format") != FORMAT) return null
        return PlaylistProxy(flag("useAddress"), text("address"), flag("proxyToken"), flag("proxyPlaylist"),
            text("host"), (root["port"] as? JsonPrimitive)?.intOrNull, text("user"), text("password"),
            flag("blockAds"), text("server").takeIf { id -> AdServer.all.any { it.id == id } }.orEmpty())
    }
}

@Composable
internal fun ProxyDialog(saved: PlaylistProxy, onSave: (PlaylistProxy) -> Boolean, onDismiss: () -> Unit) {
    var draft by remember(saved) { mutableStateOf(saved) }
    var port by remember(saved) { mutableStateOf(saved.port?.toString().orEmpty()) }
    var failed by remember { mutableStateOf(false) }
    @Composable
    fun Field(label: String, value: String, modifier: Modifier = Modifier.fillMaxWidth(), hidden: Boolean = false, wrong: Boolean = false, digits: Boolean = false, change: (String) -> Unit) = OutlinedTextField(
        value, { change(it.filterNot(Char::isISOControl).take(2_000)) }, modifier.keepTyping(), label = { Text(label) }, singleLine = true,
        isError = wrong,
        visualTransformation = if (hidden) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(keyboardType = if (hidden) KeyboardType.Password else if (digits) KeyboardType.Number else KeyboardType.Text),
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("Advanced proxy settings")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(tr("Only for live streams. Whoever runs the address or the proxy can see which channels you open."),
                    color = LocalLook.current.quiet, fontSize = 12.sp, lineHeight = 16.sp)
                SettingSwitch(tr("Load playlists from another address"), draft.useAddress) { draft = draft.copy(useAddress = it) }
                Field(tr("Address with {0}", PlaylistProxy.CHANNEL), draft.address, wrong = draft.address.isNotBlank() && draft.addressError != null) { draft = draft.copy(address = it.trim()) }
                Text(tr("HTTP proxy"))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Field("Host", draft.host, Modifier.weight(1f)) { draft = draft.copy(host = it.trim()) }
                    Field(tr("Port"), port, Modifier.width(110.dp), digits = true) { text -> port = text.filter { it in '0'..'9' }.take(5); draft = draft.copy(port = port.toIntOrNull()) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Field(tr("User name"), draft.user, Modifier.weight(1f)) { draft = draft.copy(user = it) }
                    Field(tr("Password"), draft.password, Modifier.weight(1f), hidden = true) { draft = draft.copy(password = it) }
                }
                SettingSwitch(tr("Use it to ask Twitch for access to a stream"), draft.proxyToken) { draft = draft.copy(proxyToken = it) }
                SettingSwitch(tr("Use it for the list of qualities"), draft.proxyPlaylist) { draft = draft.copy(proxyPlaylist = it) }
                val problem = draft.addressError ?: draft.hostError ?: if (failed) tr("Couldn’t save the proxy on this PC.") else null
                if (problem != null) Text(problem, color = LocalLook.current.warning, fontSize = 12.sp)
            }
        },
        confirmButton = {
            Button({ if (onSave(draft)) onDismiss() else failed = true }, enabled = draft.addressError == null && draft.hostError == null) { Text(tr("Save")) }
        },
        dismissButton = { TextButton(onDismiss) { Text(tr("Cancel")) } },
    )
}
