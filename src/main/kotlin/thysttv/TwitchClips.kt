package thysttv

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import java.net.URI
import kotlin.math.roundToInt

internal sealed interface ClipResult {
    /** [confirmed] is false when Twitch accepted the clip but has not finished it yet. */
    data class Created(val id: String, val confirmed: Boolean) : ClipResult {
        val link get() = "https://clips.twitch.tv/$id"
        val editLink get() = "$link/edit"
    }
    data class Refused(val message: String) : ClipResult
}

/**
 * Twitch clips the live broadcast around the moment of the request, whatever the viewer is watching, and finishes
 * the clip in the background. See https://dev.twitch.tv/docs/api/reference/#create-clip
 */
internal class TwitchClips(
    private val send: suspend (URI, TwitchSession, post: Boolean) -> HelixReply = { uri, session, post ->
        webRequest(uri, mapOf("Client-Id" to session.clientId, "Authorization" to "Bearer ${session.accessToken}"), if (post) "" else null, 256 * 1024)
    },
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    suspend fun create(session: TwitchSession, channelId: String, title: String, seconds: Int): ClipResult {
        require(Regex("[0-9]{1,20}").matches(channelId))
        val name = title.filterNot(Char::isISOControl).trim().take(MAX_TITLE)
        val query = "broadcaster_id=$channelId&duration=${seconds.coerceIn(MIN_SECONDS, MAX_SECONDS)}" +
            if (name.isEmpty()) "" else "&title=" + encode(name)
        val reply = try { send(URI("$ENDPOINT?$query"), session, true) }
            catch (e: CancellationException) { throw e }
            // The request may have reached Twitch, so don't invite a second clip.
            catch (_: Exception) { return ClipResult.Refused(tr("Couldn’t confirm the clip. Check your clips on Twitch before trying again.")) }
        if (reply.status != 202) return ClipResult.Refused(when (reply.status) {
            // Only the message tells a refused title from a channel that can't be clipped.
            400 -> if (reply.body.contains("automod", true) || reply.body.contains("title", true)) tr("The channel doesn’t allow that title. Change it and try again.")
                else tr("This stream can’t be clipped right now.")
            401 -> tr("Sign in again to create clips.")
            403 -> tr("This channel doesn’t let your account create clips.")
            404 -> tr("The channel is no longer live.")
            429 -> tr("Too many clips in a short time. Wait a minute and try again.")
            else -> tr("Twitch couldn’t create the clip. Try again later.")
        })
        val id = clipId(reply.body) ?: return ClipResult.Refused(tr("Twitch returned an unreadable response. Check your clips on Twitch."))
        repeat(CHECKS) {
            pause(CHECK_EVERY)
            val ready = try { send(URI("$ENDPOINT?id=$id"), session, false).let { it.status == 200 && clipId(it.body) == id } }
                catch (e: CancellationException) { throw e } catch (_: Exception) { false }
            if (ready) return ClipResult.Created(id, true)
        }
        return ClipResult.Created(id, false)
    }

    private fun clipId(body: String): String? = try {
        (((Json.parseToJsonElement(body) as? JsonObject)?.get("data") as? JsonArray)?.firstOrNull() as? JsonObject)
            ?.get("id")?.let { (it as? JsonPrimitive)?.takeIf { text -> text.isString }?.content }?.takeIf(Regex("[A-Za-z0-9_-]{1,160}")::matches)
    } catch (_: IllegalArgumentException) { null }

    companion object {
        private const val ENDPOINT = "https://api.twitch.tv/helix/clips"
        const val MAX_TITLE = 100
        const val MIN_SECONDS = 5
        const val MAX_SECONDS = 60
        private const val CHECKS = 20
        private const val CHECK_EVERY = 3_000L
    }
}

@Composable
internal fun ClipDialog(session: TwitchSession, item: HelixItem, clips: TwitchClips = remember { TwitchClips() }, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    var title by remember { mutableStateOf("") }
    var seconds by remember { mutableIntStateOf(30) }
    var working by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<ClipResult?>(null) }
    val created = result as? ClipResult.Created
    fun open(url: String) { runCatching { java.awt.Desktop.getDesktop().browse(URI(url)) } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (created != null) tr("Clip created") else tr("Clip @{0}", item.login)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (created != null) {
                    Text(created.link, style = ThystType.bodySmall)
                    if (!created.confirmed) Text(tr("Twitch is still processing it. The link works once it’s done."), style = ThystType.bodySmall)
                } else {
                    Text(tr("Twitch clips the live broadcast as it is now, even if you have rewound."), style = ThystType.bodySmall)
                    OutlinedTextField(title, { title = it.take(TwitchClips.MAX_TITLE) }, Modifier.fillMaxWidth().keepTyping(), enabled = !working,
                        singleLine = true, label = { Text(tr("Title (optional)")) })
                    Text(tr("Length  {0} seconds", seconds), style = ThystType.body)
                    Slider(seconds.toFloat(), { seconds = it.roundToInt() }, enabled = !working,
                        valueRange = TwitchClips.MIN_SECONDS.toFloat()..TwitchClips.MAX_SECONDS.toFloat(),
                        modifier = Modifier.semantics { contentDescription = tr("Clip length") })
                    if (working) { LinearProgressIndicator(Modifier.fillMaxWidth()); Text(tr("Creating the clip…"), style = ThystType.bodySmall) }
                    (result as? ClipResult.Refused)?.let { Text(it.message, color = MaterialTheme.colorScheme.error, style = ThystType.bodySmall) }
                }
            }
        },
        confirmButton = {
            if (created != null) Button({ clipboard.setText(AnnotatedString(created.link)) }) { Text(tr("Copy link")) }
            else Button({
                if (working) return@Button
                working = true
                result = null
                scope.launch { try { result = clips.create(session, item.broadcasterId, title, seconds) } finally { working = false } }
            }, enabled = !working) { Text(tr("Create clip")) }
        },
        dismissButton = {
            Row {
                if (created != null) { TextButton({ open(created.link) }) { Text(tr("Watch")) }; TextButton({ open(created.editLink) }) { Text(tr("Edit")) } }
                TextButton(onDismiss) { Text(if (created != null) tr("Done") else tr("Cancel")) }
            }
        },
    )
}
