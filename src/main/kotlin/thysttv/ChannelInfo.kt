package thysttv

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Profile pictures by login. Names asked for at about the same time are looked up together, so that a page of cards
 * costs one request. Used from the interface's thread only.
 */
internal class Avatars(
    private val scope: CoroutineScope,
    private val lookUp: suspend (List<String>) -> Map<String, String> = { TwitchGql().avatars(it) },
    private val fetch: suspend (String) -> ImageBitmap? = ::fetchThumbnail,
) {
    private val pictures = object : LinkedHashMap<String, ImageBitmap>(64, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>?) = size > 400
    }
    /** Being looked up, or null for good. */
    private val addresses = HashMap<String, CompletableDeferred<String?>>()
    /** Being fetched, so that a list of one channel's videos fetches its picture once. */
    private val fetching = HashMap<String, Deferred<ImageBitmap?>>()
    private val waiting = LinkedHashSet<String>()

    fun peek(login: String): ImageBitmap? = pictures[login]

    suspend fun load(login: String): ImageBitmap? {
        pictures[login]?.let { return it }
        val address = addresses.getOrPut(login) {
            if (waiting.isEmpty()) scope.launch { delay(60); ask() }
            waiting += login
            CompletableDeferred()
        }.await() ?: return null
        pictures[login]?.let { return it }
        // Not started before it is in the map, which it leaves at its end.
        return fetching.getOrPut(login) {
            scope.async(start = CoroutineStart.LAZY) {
                try { fetch(address)?.also { pictures[login] = it } } finally { fetching.remove(login); addresses.remove(login) }
            }
        }.await()
    }

    private suspend fun ask() {
        val logins = waiting.toList()
        waiting.clear()
        for (some in logins.chunked(100)) {
            val found = try { lookUp(some) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            for (login in some) {
                // After a failure the next one to show this channel asks again.
                val answer = if (found == null) addresses.remove(login) else addresses[login]
                answer?.complete(found?.get(login))
            }
        }
    }
}

/** None by default, so that nothing goes online unless the app is really running. */
internal val LocalAvatars = staticCompositionLocalOf<Avatars?> { null }

/** The picture in so few pixels that it is only soft colours when shown large. */
internal fun ImageBitmap.ambient(): ImageBitmap {
    val small = ImageBitmap(24, 14)
    Canvas(small).drawImageRect(this, dstSize = IntSize(24, 14), paint = Paint().apply { filterQuality = FilterQuality.Medium })
    return small
}

@Composable
internal fun rememberPicture(url: String): ImageBitmap? {
    val loader = LocalThumbnailLoader.current
    val picture by produceState(loader.peek(url), url, loader) {
        value = loader.peek(url) ?: if (url.isNotEmpty()) loader.load(url) else null
    }
    return picture
}

/** The colours of a picture as a soft backdrop. */
@Composable
internal fun Ambient(picture: ImageBitmap, strength: Float, modifier: Modifier) {
    val small = remember(picture) { picture.ambient() }
    Image(small, null, modifier, contentScale = ContentScale.Crop, alpha = strength, filterQuality = FilterQuality.High)
}

/** What is on now and what the channel tells about itself, without leaving the player. */
@Composable
internal fun ChannelInfoDialog(
    item: HelixItem,
    name: String,
    title: String?,
    meta: String?,
    load: suspend (String) -> ChannelAbout?,
    openTeam: (String, String) -> Unit,
    onPage: () -> Unit,
    onDismiss: () -> Unit,
) {
    val look = LocalLook.current
    var attempt by remember { mutableIntStateOf(0) }
    var about by remember { mutableStateOf<ChannelAbout?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(item.broadcasterId, attempt) {
        problem = null
        about = try { load(item.broadcasterId) } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
        if (about == null) problem = tr("Couldn’t load this channel’s description.")
    }
    Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier.padding(20.dp).widthIn(max = 780.dp).fillMaxWidth().heightIn(max = 680.dp)
                .clip(ThystShape.xl).background(look.raised),
        ) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TChannelAvatar(name, size = 40.dp, login = item.login)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(name, color = look.text, style = ThystType.heading, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (!meta.isNullOrBlank()) {
                        Text(meta.replace(" · ", "   "), color = look.quiet, style = ThystType.caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                TButton(tr("Channel page"), ButtonVariant.Secondary, compact = true, onClick = onPage)
                TIconButton(TIcon.Close, tr("Close"), size = 32.dp, iconSize = 16.dp, onClick = onDismiss)
            }
            HorizontalDivider(color = look.line)
            Column(Modifier.weight(1f, fill = false).padding(horizontal = 18.dp).padding(top = 14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                if (!title.isNullOrBlank()) SelectionContainer { Text(title, color = look.text, style = ThystType.title) }
                val found = about
                if (found != null) AboutPage(found, openTeam, Modifier.weight(1f, fill = false), embedded = true)
                else if (problem == null) LinearProgressIndicator(Modifier.fillMaxWidth().padding(bottom = 22.dp), color = look.accent)
                else Row(Modifier.padding(bottom = 18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(problem.orEmpty(), color = look.warning, style = ThystType.bodySmall)
                    TButton(tr("Retry"), ButtonVariant.Primary, compact = true) { attempt++ }
                }
            }
        }
    }
}
