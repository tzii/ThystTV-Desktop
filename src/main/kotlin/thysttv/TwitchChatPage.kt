package thysttv

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.*

/**
 * Twitch's own chat in a window next to the app. Voting, predictions and Channel Points only work on Twitch's own
 * pages, so the viewer signs in to Twitch there. That sign-in stays in a browser profile of its own ([profile]),
 * which the app never reads and only deletes when asked.
 */
internal class TwitchChatPage(
    private val scope: CoroutineScope,
    private val host: TwitchEmbedHost = TwitchEmbedHost(),
    private val profile: Path = LocalData.path("twitch-browser"),
    private val browser: (URI) -> Unit = { java.awt.Desktop.getDesktop().browse(it) },
) {
    private var job: Job? = null

    /** Without the helper, or without the WebView2 it needs, the page opens in the browser. */
    fun show(login: String) {
        val target = TwitchEmbedTarget.from(HelixItem(HelixKind.CHANNEL, "", login, login = login)) ?: return
        val previous = job
        job = scope.launch {
            previous?.cancelAndJoin()
            var opened = false
            host.launch(target, chat = true).collect { event ->
                if (event == TwitchEmbedEvent.Ready) opened = true
                else if (event is TwitchEmbedEvent.Failure && !opened) withContext(Dispatchers.IO) {
                    runCatching { browser(URI("https://www.twitch.tv/popout/${target.id}/chat")) }
                }
            }
        }
    }

    fun kept(): Boolean = Files.isDirectory(profile)

    /** Closes the window and deletes its sign-in. Returns false when something of it is still there. */
    suspend fun forget(): Boolean {
        job?.cancelAndJoin()
        return withContext(Dispatchers.IO) {
            // The browser can hold its files for a moment after the window has closed.
            repeat(20) {
                try {
                    if (kept()) Files.walk(profile).use { all -> all.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
                    return@withContext true
                } catch (_: IOException) { delay(150) } catch (_: java.io.UncheckedIOException) { delay(150) }
            }
            !kept()
        }
    }
}

/** For the settings. Nothing is shown until Twitch's chat was opened once. */
@Composable
internal fun TwitchChatSection(page: TwitchChatPage) {
    var kept by remember { mutableStateOf(page.kept()) }
    var result by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    if (!kept && result == null) return
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(result ?: "The window with Twitch’s own chat remembers its sign-in on this PC.", Modifier.weight(1f), fontSize = 13.sp)
        if (kept) TextButton({
            scope.launch {
                kept = !page.forget()
                result = if (kept) "Part of it couldn’t be deleted. Close Twitch’s chat and try again." else "Deleted. Twitch’s chat asks you to sign in next time."
            }
        }) { Text("Forget it") }
    }
}
