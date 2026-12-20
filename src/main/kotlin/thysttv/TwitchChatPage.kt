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
    /** Closes a recording's page on Twitch, because it uses the same sign-in. */
    private val closeRecording: () -> Unit = {},
    private val browser: (URI) -> Unit = { java.awt.Desktop.getDesktop().browse(it) },
) {
    /** The last thing asked for. The next one closes it first, and its browser with it. */
    private var job: Job? = null

    /** Without the helper, or without the WebView2 it needs, the page opens in the browser. */
    fun show(login: String) {
        val target = TwitchEmbedTarget.from(HelixItem(HelixKind.CHANNEL, "", login, login = login)) ?: return
        val previous = job
        job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) { previous?.cancelAndJoin() }
            ensureActive()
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

    /** Closes the window and deletes its sign-in, also when nobody waits for it. False if something of it is still there. */
    fun forget(): Deferred<Boolean> {
        val previous = job
        closeRecording()
        return scope.async(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) {
                previous?.cancelAndJoin()
                withContext(Dispatchers.IO) { delete() }
            }
        }.also { job = it }
    }

    private suspend fun delete(): Boolean {
        // Closing a recording's page can take as long as its helper may (HOST_CLOSE_MS), and its browser a moment more.
        repeat(40) {
            try {
                if (kept()) Files.walk(profile).use { all -> all.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
                return true
            } catch (_: IOException) { delay(150) } catch (_: java.io.UncheckedIOException) { delay(150) }
        }
        return !kept()
    }
}

/** For the settings. Nothing is shown until Twitch's chat was opened once. */
@Composable
internal fun TwitchChatSection(page: TwitchChatPage) {
    var kept by remember { mutableStateOf(page.kept()) }
    var result by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    if (!kept && result == null) return
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(result ?: "The window with Twitch’s own chat remembers its sign-in on this PC.", Modifier.weight(1f), fontSize = 13.sp)
        if (kept) TextButton({
            busy = true
            scope.launch {
                try {
                    kept = !page.forget().await()
                    result = if (kept) "Part of it couldn’t be deleted. Try again in a moment." else "Deleted. Twitch’s chat asks you to sign in next time."
                } finally { busy = false } // Also when the chat was opened meanwhile.
            }
        }, enabled = !busy) { Text("Forget it") }
    }
}
