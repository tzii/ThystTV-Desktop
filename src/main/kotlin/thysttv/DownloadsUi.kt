package thysttv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sun.jna.platform.win32.KnownFolders
import com.sun.jna.platform.win32.Shell32Util
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

private val videosFolder: Path by lazy {
    val known = if (System.getProperty("os.name").startsWith("Windows"))
        runCatching { Path.of(Shell32Util.getKnownFolderPath(KnownFolders.FOLDERID_Videos)) }.getOrNull() else null
    known ?: Path.of(System.getProperty("user.home"), "Videos")
}

internal fun downloadFolder(settings: DesktopSettings): Path =
    settings.downloadFolder.ifBlank { null }?.let { runCatching { Path.of(it) }.getOrNull() }?.takeIf { it.isAbsolute } ?: videosFolder.resolve("ThystTV")

internal suspend fun chooseDownloadFolder(current: Path): Path? =
    FileWindows.folder("Choose where to save videos", generateSequence(current) { it.parent }.firstOrNull { Files.isDirectory(it) })

/** "1:02:03", "62:03" or plain seconds. */
internal fun parseClock(text: String): Long? {
    val parts = text.trim().split(':')
    if (parts.size !in 1..3 || parts.any { it.length !in 1..6 || !it.all(Char::isDigit) }) return null
    if (parts.drop(1).any { it.length > 2 || it.toInt() > 59 }) return null
    return parts.fold(0L) { total, part -> total * 60 + part.toLong() } * 1000
}

internal fun clockText(millis: Long): String {
    val seconds = millis / 1000
    return "%d:%02d:%02d".format(Locale.ROOT, seconds / 3600, seconds / 60 % 60, seconds % 60)
}

internal fun sizeText(bytes: Long): String = when {
    bytes >= 1_000_000_000 -> "%.1f GB".format(Locale.ROOT, bytes / 1e9)
    bytes >= 1_000_000 -> "${bytes / 1_000_000} MB"
    else -> "${bytes / 1_000} KB"
}

/** Choose a quality and range before a video, clip or recording starts. */
@Composable
internal fun DownloadDialog(
    item: HelixItem, downloads: TwitchDownloads, settings: DesktopSettings, hideTitle: Boolean,
    onFolder: () -> Unit, onStarted: () -> Unit, onDismiss: () -> Unit,
) {
    val live = item.kind == HelixKind.STREAM || item.kind == HelixKind.CHANNEL
    val video = item.kind == HelixKind.VIDEO
    val folder = downloadFolder(settings)
    var qualities by remember { mutableStateOf<List<TwitchQuality>?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    var quality by remember { mutableStateOf<TwitchQuality?>(null) }
    var choosing by remember { mutableStateOf(false) }
    var chat by remember { mutableStateOf(true) }
    var offline by remember { mutableStateOf(false) }
    val length = item.vodDurationMillis
    var from by remember { mutableStateOf(clockText(0)) }
    var to by remember { mutableStateOf(length?.let(::clockText).orEmpty()) }
    val free by produceState<Long?>(null, folder) {
        value = withContext(Dispatchers.IO) {
            try { generateSequence(folder) { it.parent }.firstOrNull { Files.isDirectory(it) }?.let { Files.getFileStore(it).usableSpace } } catch (_: IOException) { null }
        }
    }
    LaunchedEffect(Unit) {
        try {
            qualities = downloads.qualities(item).also { quality = pickQuality(it, settings.quality.ifBlank { null }) }
        } catch (e: CancellationException) { throw e } catch (_: ChannelOffline) { offline = true } catch (e: Exception) {
            problem = (e as? PlaybackUnavailable)?.message ?: (e as? HelixException)?.message ?: "Couldn’t reach Twitch. Try again."
        }
    }
    val start = if (video) parseClock(from) else 0L
    // Left at the full length, the end follows Twitch's exact one.
    val end = if (!video || to.isBlank() || to == length?.let(::clockText)) null else parseClock(to)
    val rangeProblem = when {
        !video -> null
        start == null || (end == null && to.isNotBlank() && to != length?.let(::clockText)) -> "Use hours:minutes:seconds, for example 1:30:00."
        end != null && end <= start -> "The end has to come after the start."
        length != null && start >= length -> "The video isn’t that long."
        else -> null
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (live) "Record @${item.login}" else "Download") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (offline) Text("@${item.login} is offline. ThystTV can wait and start recording once the channel goes live. Keep ThystTV open and the PC on until then.", fontSize = 13.sp)
                else if (live) Text("Records from now until the stream ends or you stop it. Ads aren’t saved. Keep ThystTV open while it records.", fontSize = 13.sp)
                else Text(if (hideTitle) "@${item.login}" else item.title, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                if (qualities == null && problem == null && !offline) { LinearProgressIndicator(Modifier.fillMaxWidth()); Text("Loading qualities…", fontSize = 13.sp) }
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (offline) {
                    Text("Quality: ${settings.quality.ifBlank { "the best available" }}", fontSize = 13.sp)
                    SettingSwitch("Save the chat with it", chat) { chat = it }
                }
                quality?.let { chosen ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Quality", Modifier.weight(1f))
                        Box {
                            OutlinedButton({ choosing = true }, Modifier.semantics { contentDescription = "Download quality" }) { Text(chosen.name) }
                            DropdownMenu(choosing, { choosing = false }) {
                                for (option in qualities.orEmpty()) DropdownMenuItem({ Text(option.name) }, { quality = option; choosing = false })
                            }
                        }
                    }
                    if (video) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(from, { from = it.take(10) }, Modifier.weight(1f).keepTyping(), singleLine = true, label = { Text("From") }, isError = rangeProblem != null)
                        OutlinedTextField(to, { to = it.take(10) }, Modifier.weight(1f).keepTyping(), singleLine = true, label = { Text("To") }, isError = rangeProblem != null)
                    }
                    rangeProblem?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp) }
                    if (item.kind != HelixKind.CLIP || item.sourceVodId.isNotEmpty()) SettingSwitch("Save the chat with it", chat) { chat = it }
                    val span = if (video && start != null) (end ?: length)?.minus(start)?.takeIf { it > 0 } else null
                    val size = span?.let { time -> chosen.bitrate?.let { it / 8 * (time / 1000) } }
                    Text(listOfNotNull(size?.let { "Up to ${sizeText(it)}" }, free?.let { "${sizeText(it)} free" }).joinToString(" · "), fontSize = 13.sp,
                        color = if (size != null && free != null && size > free!!) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Saved in $folder", Modifier.weight(1f), fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    TextButton(onFolder) { Text("Change") }
                }
            }
        },
        confirmButton = {
            Button({
                downloads.start(DownloadRequest(item, if (offline) settings.quality else quality!!.name, start ?: 0, end,
                    chat && (item.kind != HelixKind.CLIP || item.sourceVodId.isNotEmpty()), wait = offline), folder, hideTitle)
                onStarted()
            }, enabled = offline || quality != null && rangeProblem == null) { Text(if (offline) "Wait and record" else if (live) "Start recording" else "Download") }
        },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } },
    )
}

/** Full-page Downloads & Recordings queue rendered inside the Amethyst Stage shell. */
@Composable
internal fun DownloadsView(
    downloads: TwitchDownloads,
    shield: SpoilerShield,
    settings: DesktopSettings,
    onPlay: (TwitchDownload) -> Unit,
    onFolder: () -> Unit,
    onClose: (() -> Unit)? = null,
) {
    val look = LocalLook.current
    val scope = rememberCoroutineScope()
    val folder = downloadFolder(settings)
    BoxWithConstraints(Modifier.fillMaxSize().background(look.page)) {
        val gutter = if (maxWidth < 640.dp) 14.dp else 28.dp
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().height(48.dp).padding(horizontal = gutter),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Downloads", color = look.text, style = ThystType.heading)
                }
                TButton("Open folder", ButtonVariant.Subtle, icon = TIcon.Folder, compact = true) {
                    scope.launch(Dispatchers.IO) { runCatching { Files.createDirectories(folder); java.awt.Desktop.getDesktop().open(folder.toFile()) } }
                }
                TButton("Change folder", ButtonVariant.Subtle, compact = true, onClick = onFolder)
                onClose?.let { TButton("Done", ButtonVariant.Secondary, compact = true, onClick = it) }
            }
            HorizontalDivider(color = look.line)
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = gutter, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Saving to $folder", color = look.quiet, style = ThystType.caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
                DownloadsContent(downloads, shield, settings, onPlay)
            }
        }
    }
}

@Composable
internal fun DownloadsDialog(
    downloads: TwitchDownloads, shield: SpoilerShield, settings: DesktopSettings,
    onPlay: (TwitchDownload) -> Unit, onFolder: () -> Unit, onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val folder = downloadFolder(settings)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Downloads", style = ThystType.heading) },
        confirmButton = { TextButton(onDismiss) { Text("Done") } },
        dismissButton = {
            Row {
                TextButton({ scope.launch(Dispatchers.IO) { runCatching { Files.createDirectories(folder); java.awt.Desktop.getDesktop().open(folder.toFile()) } } }) { Text("Open folder") }
                TextButton(onFolder) { Text("Change folder") }
            }
        },
        text = { DownloadsContent(downloads, shield, settings, onPlay) },
    )
}

@Composable
internal fun DownloadsContent(downloads: TwitchDownloads, shield: SpoilerShield, settings: DesktopSettings, onPlay: (TwitchDownload) -> Unit) {
    val look = LocalLook.current
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (downloads.all.isEmpty()) {
            TSectionCard(
                title = "No downloads or recordings yet",
                subtitle = "Use the overflow menu (⋯) on any video, clip, or live stream to download or record it locally.",
            ) {}
        }
        for (download in downloads.all) key(download.id) {
            val item = download.item
            val hidden = shield.view(item, settings.spoilerShield).title
            TSectionCard {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TChannelAvatar(item.login.ifBlank { item.title }, size = 32.dp, live = download.live && download.active)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(if (hidden || download.live) "@${item.login}" else item.title, color = look.text, style = ThystType.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(downloadState(download), color = look.quiet, style = ThystType.caption)
                    }
                    when (download.status) {
                        DownloadStatus.Done -> TButton("Play", ButtonVariant.Primary, icon = TIcon.Play, compact = true) { onPlay(download) }
                        DownloadStatus.Waiting, DownloadStatus.Running -> TButton(
                            label = if (!download.live) "Pause" else if (download.idle) "Stop waiting" else "Stop",
                            variant = ButtonVariant.Danger,
                            compact = true,
                        ) { downloads.stop(download) }
                        else -> if (!download.live) TButton("Resume", ButtonVariant.Primary, compact = true) { downloads.resume(download) }
                    }
                    if (!(download.live && download.active)) {
                        TButton(if (download.status == DownloadStatus.Done) "Remove" else "Delete", ButtonVariant.Ghost, compact = true) {
                            downloads.remove(download)
                        }
                    }
                }
                download.message?.let {
                    Text(it, style = ThystType.caption, color = if (download.status == DownloadStatus.Failed) look.warning else look.quiet)
                }
                if (download.active) {
                    download.fraction?.let { LinearProgressIndicator({ it }, Modifier.fillMaxWidth(), color = look.accent) }
                        ?: LinearProgressIndicator(Modifier.fillMaxWidth(), color = look.accent)
                }
            }
        }
    }
}

internal fun downloadState(download: TwitchDownload): String {
    val saved = download.savedMillis.takeIf { it > 0 }?.let(::clockText)
    val size = download.bytes.takeIf { it > 0 }?.let(::sizeText)
    val percent = download.fraction?.let { "${(it * 100).toInt()}%" }
    return when (download.status) {
        DownloadStatus.Waiting -> listOf(if (download.idle) "Waiting for the channel to go live" else "Waiting")
        DownloadStatus.Running -> if (download.live) listOf(if (saved == null) "Waiting for the stream" else "Recording", saved, size) else listOf("Downloading", percent, size)
        DownloadStatus.Paused -> listOf("Paused", percent, size)
        DownloadStatus.Failed -> listOf("Stopped", percent)
        DownloadStatus.Done -> listOf(if (download.chatFile != null) "Saved with chat" else "Saved", download.quality, saved, size)
    }.filterNotNull().filter { it.isNotEmpty() }.joinToString(" · ")
}
