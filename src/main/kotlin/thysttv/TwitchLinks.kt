package thysttv

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Desktop
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** Never send the original input to the OS, even when it came from our own shelf. */
internal class TwitchLink private constructor(val label: String, val url: String) {
    companion object {
        private val login = Regex("[A-Za-z0-9_]{1,25}")
        private val video = Regex("/videos/([0-9]{1,20})/?")
        private val clip = Regex("/([A-Za-z0-9_-]{1,160})/?")
        private val channelClip = Regex("/[A-Za-z0-9_]{1,25}/clip/([A-Za-z0-9_-]{1,160})/?")
        private val reserved = setOf("activate", "auth", "browse", "clip", "clips", "create", "dashboard",
            "directory", "downloads", "drops", "embed", "following", "friends", "inventory", "jobs", "login",
            "logout", "messages", "oauth", "oauth2", "p", "payments", "popout", "prime", "redirect", "search",
            "settings", "signup", "store", "subscriptions", "team", "turbo", "user", "videos", "wallet")

        private fun channel(value: String): TwitchLink? {
            if (!login.matches(value)) return null
            val name = value.lowercase()
            if (name in reserved) return null
            return TwitchLink("@$name", "https://www.twitch.tv/$name")
        }

        private val bareHost = Regex("(?:www\\.|m\\.|clips\\.)?twitch\\.tv/.*", RegexOption.IGNORE_CASE)

        /** Addresses are often typed or copied without "https://". */
        fun withScheme(input: String): String = input.trim().let { if (bareHost.matches(it)) "https://$it" else it }

        fun parse(input: String): TwitchLink? {
            if (input.length > 4096) return null
            val value = withScheme(input)
            if (!value.contains('/')) return channel(value.removePrefix("@"))
            val uri = try { URI(value) } catch (_: URISyntaxException) { return null }
            val host = uri.host?.lowercase() ?: return null
            // Equality with the entire authority also rejects empty ports and empty userinfo.
            if (!uri.scheme.equals("https", ignoreCase = true) ||
                !uri.rawAuthority.equals(host, ignoreCase = true)) return null
            val path = uri.rawPath ?: return null // deliberately do not URL-decode or normalize
            val matchedClip = when (host) {
                "clips.twitch.tv" -> clip.matchEntire(path)
                "twitch.tv", "www.twitch.tv", "m.twitch.tv" -> {
                    video.matchEntire(path)?.let {
                        val id = it.groupValues[1]
                        return TwitchLink(tr("VoD · {0}", id), "https://www.twitch.tv/videos/$id")
                    }
                    channelClip.matchEntire(path) ?: return channel(path.removePrefix("/").removeSuffix("/"))
                }
                else -> return null
            }
            val slug = matchedClip?.groupValues?.get(1) ?: return null
            if (slug.lowercase() in reserved) return null
            return TwitchLink(tr("Clip · {0}", slug), "https://clips.twitch.tv/$slug")
        }
    }
}

internal class TwitchLinkShelf(private val file: Path = defaultPath()) {
    companion object {
        const val LIMIT = 50
        private const val MAX_BYTES = 16_384

        private fun defaultPath(): Path {
            val local = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }
            val dir = if (local != null) Path.of(local, "ThystTV-Preview")
                else Path.of(System.getProperty("user.home"), ".thysttv-preview")
            return dir.resolve("twitch-links-v1.txt")
        }
    }

    /** Null means unreadable, not empty. A broken or oversized shelf must not silently get replaced. */
    fun load(): List<TwitchLink>? {
        return try {
            if (Files.notExists(file, NOFOLLOW_LINKS)) return emptyList()
            if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return null
            val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(MAX_BYTES + 1) }
            if (bytes.size > MAX_BYTES) return null
            val links = mutableListOf<TwitchLink>()
            for (row in bytes.toString(Charsets.UTF_8).lineSequence()) {
                if (row.isBlank()) continue
                val canonical = TwitchLink.parse(row) ?: return null
                if (canonical.url != row || links.size >= LIMIT) return null
                links.add(canonical)
            }
            links.distinctBy { it.url }
        } catch (_: IOException) { null } catch (_: SecurityException) { null }
    }

    fun save(items: List<TwitchLink>): Boolean {
        val links = items.distinctBy { it.url }
        if (links.size > LIMIT || load() == null) return false
        return try {
            val parent = file.toAbsolutePath().parent ?: return false
            Files.createDirectories(parent)
            if (Files.isSymbolicLink(file)) return false
            val temp = Files.createTempFile(parent, ".links-", ".tmp")
            try {
                Files.writeString(temp, links.joinToString("\n") { it.url })
                try {
                    Files.move(temp, file, ATOMIC_MOVE, REPLACE_EXISTING)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(temp, file, REPLACE_EXISTING)
                }
                true
            } finally {
                Files.deleteIfExists(temp)
            }
        } catch (_: IOException) { false } catch (_: SecurityException) { false }
    }
}

@Composable
internal fun TwitchLinksDialog(onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val shelf = remember { TwitchLinkShelf() }
    var saved by remember { mutableStateOf<List<TwitchLink>?>(null) }
    var input by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(true) }
    var feedback by remember { mutableStateOf<String?>(null) }
    val link = remember(input) { TwitchLink.parse(input) }
    val stored = saved.orEmpty()
    val duplicate = stored.any { it.url == link?.url }

    LaunchedEffect(shelf) {
        saved = withContext(Dispatchers.IO) { shelf.load() }
        busy = false
    }

    fun update(items: List<TwitchLink>, clearInput: Boolean) {
        if (busy || saved == null) return
        busy = true
        scope.launch {
            if (withContext(Dispatchers.IO) { shelf.save(items) }) {
                saved = items
                if (clearInput) input = ""
                feedback = null
            } else feedback = tr("Couldn’t save changes. Check the preview folder’s write permissions.")
            busy = false
        }
    }

    fun open(target: TwitchLink) {
        scope.launch {
            val opened = withContext(Dispatchers.IO) {
                try {
                    val desktop = Desktop.getDesktop()
                    if (!desktop.isSupported(Desktop.Action.BROWSE)) false
                    else { desktop.browse(URI.create(target.url)); true }
                } catch (_: Exception) { false }
            }
            feedback = if (opened) null else tr("Couldn’t open your default browser. Check your browser settings.")
        }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(text = tr("Twitch links")) },
        text = {
            Column(modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(text = tr("Save channels, VoDs and clips on this device. Links open in your browser, not the preview player. No account needed here."))
                OutlinedTextField(
                    value = input,
                    onValueChange = { value ->
                        input = value.substringBefore('?').substringBefore('#')
                        feedback = null
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(text = tr("Channel name or https:// Twitch link")) },
                    singleLine = true,
                    enabled = !busy,
                    isError = input.isNotBlank() && link == null
                )
                Text(
                    text = when {
                        input.isBlank() -> tr("Parameters and timestamps are removed.")
                        link == null -> tr("Use a Twitch channel, video or clip URL.")
                        else -> link.url
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (input.isNotBlank() && link == null) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.primary
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = { link?.let { open(it) } }, enabled = link != null) {
                        Text(text = tr("Open on Twitch"))
                    }
                    TextButton(
                        onClick = { link?.let { update(listOf(it) + stored, true) } },
                        enabled = !busy && saved != null && link != null && !duplicate && stored.size < TwitchLinkShelf.LIMIT
                    ) { Text(text = if (duplicate) tr("Saved") else tr("Save")) }
                }
                feedback?.let { Text(text = it, color = MaterialTheme.colorScheme.error) }
                HorizontalDivider()
                Text(text = tr("Saved on this device"), style = MaterialTheme.typography.titleSmall)
                when {
                    busy -> Text(text = tr("Updating…"))
                    saved == null -> Text(text = tr("Saved links couldn’t be read. You can still open a link."))
                    stored.isEmpty() -> Text(text = tr("No saved links yet."))
                    stored.size >= TwitchLinkShelf.LIMIT -> Text(text = tr("Shelf full. Remove a link to save another."))
                }
                stored.forEach { item ->
                    key(item.url) {
                        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(text = item.label, modifier = Modifier.weight(1f), maxLines = 2,
                                overflow = TextOverflow.Ellipsis)
                            TextButton(onClick = { open(item) }) { Text(text = tr("Open")) }
                            TextButton(onClick = { update(stored - item, false) }, enabled = !busy) {
                                Text(text = tr("Remove"))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text(text = tr("Close")) } }
    )
}

/** The address of [item] on Twitch, and of [positionMillis] in it if it is a recording. */
internal fun linkTo(item: HelixItem, positionMillis: Long? = null): String? = when (item.kind) {
    HelixKind.GAME -> null
    HelixKind.VIDEO -> item.id.ifBlank { null }?.let { id -> "https://www.twitch.tv/videos/$id" + (positionMillis?.takeIf { it >= 1_000 }?.let { "?t=${it / 1_000}s" } ?: "") }
    HelixKind.CLIP -> item.id.ifBlank { null }?.let { "https://clips.twitch.tv/$it" }
    HelixKind.STREAM, HelixKind.CHANNEL -> item.login.ifBlank { null }?.let { "https://www.twitch.tv/$it" }
}
