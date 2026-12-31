package thysttv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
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
    known ?: Path.of(System.getProperty("user.home"), tr("Videos"))
}

internal fun downloadFolder(settings: DesktopSettings): Path =
    settings.downloadFolder.ifBlank { null }?.let { runCatching { Path.of(it) }.getOrNull() }?.takeIf { it.isAbsolute } ?: videosFolder.resolve("ThystTV")

internal suspend fun chooseDownloadFolder(current: Path): Path? =
    FileWindows.folder(tr("Choose where to save videos"), generateSequence(current) { it.parent }.firstOrNull { Files.isDirectory(it) })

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
    /** Whether every stream of the channel is recorded, and how to change it. */
    always: Boolean = false, initialLimit: RecordingLimit? = null,
    onAlways: (Boolean, RecordingLimit?) -> Unit = { _, _ -> },
) {
    val live = item.kind == HelixKind.STREAM || item.kind == HelixKind.CHANNEL
    val video = item.kind == HelixKind.VIDEO
    val folder = downloadFolder(settings)
    var qualities by remember { mutableStateOf<List<TwitchQuality>?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    var quality by remember { mutableStateOf<TwitchQuality?>(null) }
    var choosing by remember { mutableStateOf(false) }
    var chat by remember { mutableStateOf(true) }
    var limit by remember { mutableStateOf(initialLimit.takeIf { live }) }
    var choosingLimit by remember { mutableStateOf(false) }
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
            problem = (e as? PlaybackUnavailable)?.message ?: (e as? HelixException)?.message ?: tr("Couldn’t reach Twitch. Try again.")
        }
    }
    val start = if (video) parseClock(from) else 0L
    // Left at the full length, the end follows Twitch's exact one.
    val end = if (!video || to.isBlank() || to == length?.let(::clockText)) null else parseClock(to)
    val rangeProblem = when {
        !video -> null
        start == null || (end == null && to.isNotBlank() && to != length?.let(::clockText)) -> tr("Use hours:minutes:seconds, for example 1:30:00.")
        end != null && end <= start -> tr("The end has to come after the start.")
        length != null && start >= length -> tr("The video isn’t that long.")
        else -> null
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (live) tr("Record @{0}", item.login) else tr("Download")) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (offline) Text(tr("@{0} is offline. ThystTV can wait and start recording once the channel goes live. Keep ThystTV open and the PC on until then.", item.login), style = ThystType.bodySmall)
                else if (live) Text(
                    if (limit == null) tr("Records from now until the stream ends or you stop it. Ads aren’t saved. Keep ThystTV open while it records.")
                    else tr("Keep ThystTV open while it records. Ads aren’t saved."),
                    style = ThystType.bodySmall,
                )
                else Text(if (hideTitle) "@${item.login}" else item.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = ThystType.cardTitle)
                if (qualities == null && problem == null && !offline) { LinearProgressIndicator(Modifier.fillMaxWidth()); Text(tr("Loading qualities…"), style = ThystType.bodySmall) }
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = ThystType.bodySmall) }
                if (live) {
                    fun label(value: RecordingLimit?) = value?.let { tr("{0} min", it.minutes) } ?: tr("Unlimited")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(tr("Recording length"), Modifier.weight(1f), style = ThystType.body)
                        Box {
                            TButton(label(limit), ButtonVariant.Secondary, trailingIcon = TIcon.ChevronDown, compact = true) { choosingLimit = true }
                            DropdownMenu(choosingLimit, { choosingLimit = false }) {
                                for (option in listOf(null) + RecordingLimit.entries) DropdownMenuItem({ Text(label(option)) }, {
                                    limit = option
                                    if (always) onAlways(true, option)
                                    choosingLimit = false
                                })
                            }
                        }
                    }
                    if (limit != null) Text(tr("Only saved video counts. Recording stops at the end of the segment that reaches the limit."), style = ThystType.bodySmall)
                }
                if (offline) {
                    Text(tr("Quality: {0}", settings.quality.takeUnless { it == AUTO_QUALITY || it == BEST_QUALITY } ?: tr("the best available")), style = ThystType.bodySmall)
                    SettingSwitch(tr("Save the chat with it"), chat) { chat = it }
                }
                quality?.let { chosen ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(tr("Quality"), Modifier.weight(1f), style = ThystType.body)
                        Box {
                            TButton(chosen.name, ButtonVariant.Secondary, trailingIcon = TIcon.ChevronDown, compact = true, description = tr("Download quality")) { choosing = true }
                            DropdownMenu(choosing, { choosing = false }) {
                                for (option in qualities.orEmpty()) DropdownMenuItem({ Text(option.name) }, { quality = option; choosing = false })
                            }
                        }
                    }
                    if (video) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(from, { from = it.take(10) }, Modifier.weight(1f).keepTyping(), singleLine = true, label = { Text(tr("From")) }, isError = rangeProblem != null)
                        OutlinedTextField(to, { to = it.take(10) }, Modifier.weight(1f).keepTyping(), singleLine = true, label = { Text(tr("To")) }, isError = rangeProblem != null)
                    }
                    rangeProblem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = ThystType.bodySmall) }
                    if (item.kind != HelixKind.CLIP || item.sourceVodId.isNotEmpty()) SettingSwitch(tr("Save the chat with it"), chat) { chat = it }
                    val span = if (video && start != null) (end ?: length)?.minus(start)?.takeIf { it > 0 } else limit?.millis
                    val size = span?.let { time -> chosen.bitrate?.let { it / 8 * (time / 1000) } }
                    val sizeColor = if (size != null && free != null && size > free!!) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                    if (size != null || free != null) Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        size?.let { Text(if (live) tr("About {0}", sizeText(it)) else tr("Up to {0}", sizeText(it)), style = ThystType.bodySmall, color = sizeColor) }
                        free?.let { Text(tr("{0} free", sizeText(it)), style = ThystType.bodySmall, color = sizeColor) }
                    }
                }
                if (live && item.broadcasterId.isNotBlank())
                    SettingSwitch(tr("Record every stream of this channel"), always, tr("From now on, while ThystTV is open or next to the clock")) { onAlways(!always, limit) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(tr("Saved in {0}", folder), Modifier.weight(1f), style = ThystType.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    TextButton(onFolder) { Text(tr("Change")) }
                }
            }
        },
        confirmButton = {
            // Every stream is recorded, so there is nothing to wait for with this one.
            if (offline && always) Button(onDismiss) { Text(tr("Done")) } else Button({
                // It can have started by itself while this was open.
                if (!live || downloads.all.none { it.live && it.active && it.item.login == item.login }) downloads.start(DownloadRequest(item, if (offline) settings.quality else quality!!.name, start ?: 0, end,
                    chat && (item.kind != HelixKind.CLIP || item.sourceVodId.isNotEmpty()), wait = offline, limit = limit.takeIf { live }), folder, hideTitle)
                onStarted()
            }, enabled = offline || quality != null && rangeProblem == null) { Text(if (offline) tr("Wait and record") else if (live) tr("Start recording") else tr("Download")) }
        },
        dismissButton = { TextButton(onDismiss) { Text(tr("Cancel")) } },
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
    always: List<HelixItem> = emptyList(),
    onAlways: (HelixItem) -> Unit = {},
) {
    val look = LocalLook.current
    val scope = rememberCoroutineScope()
    val folder = downloadFolder(settings)
    BoxWithConstraints(Modifier.fillMaxSize().background(look.page)) {
        val gutter = if (maxWidth < 640.dp) 14.dp else 28.dp
        Column(Modifier.fillMaxSize()) {
            PageHeader(tr("Downloads"), gutter) {
                TButton(tr("Open folder"), ButtonVariant.Subtle, icon = TIcon.Folder, compact = true) {
                    scope.launch(Dispatchers.IO) { runCatching { Files.createDirectories(folder); java.awt.Desktop.getDesktop().open(folder.toFile()) } }
                }
                TButton(tr("Change folder"), ButtonVariant.Subtle, compact = true, onClick = onFolder)
                onClose?.let { TButton(tr("Done"), ButtonVariant.Secondary, compact = true, onClick = it) }
            }
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = gutter, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(tr("Saving to {0}", folder), color = look.quiet, style = ThystType.caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
                DownloadsContent(downloads, shield, settings, onPlay, always, onAlways)
            }
        }
    }
}

@Composable
internal fun DownloadsDialog(
    downloads: TwitchDownloads, shield: SpoilerShield, settings: DesktopSettings,
    onPlay: (TwitchDownload) -> Unit, onFolder: () -> Unit, onDismiss: () -> Unit,
    always: List<HelixItem> = emptyList(), onAlways: (HelixItem) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val folder = downloadFolder(settings)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("Downloads"), style = ThystType.heading) },
        confirmButton = { TextButton(onDismiss) { Text(tr("Done")) } },
        dismissButton = {
            Row {
                TextButton({ scope.launch(Dispatchers.IO) { runCatching { Files.createDirectories(folder); java.awt.Desktop.getDesktop().open(folder.toFile()) } } }) { Text(tr("Open folder")) }
                TextButton(onFolder) { Text(tr("Change folder")) }
            }
        },
        text = { DownloadsContent(downloads, shield, settings, onPlay, always, onAlways) },
    )
}

@Composable
internal fun DownloadsContent(
    downloads: TwitchDownloads, shield: SpoilerShield, settings: DesktopSettings, onPlay: (TwitchDownload) -> Unit,
    always: List<HelixItem> = emptyList(), onAlways: (HelixItem) -> Unit = {},
) {
    val look = LocalLook.current
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (always.isNotEmpty()) TSectionCard(title = tr("Every stream is recorded"), subtitle = tr("While ThystTV is open or next to the clock")) {
            for (channel in always) key(channel.id) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TChannelAvatar(channel.login, size = 24.dp)
                    Text(channel.title, Modifier.weight(1f), color = look.text, style = ThystType.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    TButton(tr("Don’t record"), ButtonVariant.Ghost, compact = true) { onAlways(channel) }
                }
            }
        }
        if (downloads.all.isEmpty()) {
            TSectionCard(
                title = tr("Nothing downloaded yet"),
                subtitle = tr("Open the ⋯ menu on a video, clip or live stream to save it here."),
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
                        DownloadStatus.Done -> TButton(tr("Play"), ButtonVariant.Primary, icon = TIcon.Play, compact = true) { onPlay(download) }
                        DownloadStatus.Waiting, DownloadStatus.Running -> TButton(
                            label = if (!download.live) tr("Pause") else if (download.idle) tr("Stop waiting") else tr("Stop"),
                            variant = ButtonVariant.Secondary,
                            compact = true,
                        ) { downloads.stop(download) }
                        else -> if (!download.live) TButton(tr("Resume"), ButtonVariant.Primary, compact = true) { downloads.resume(download) }
                    }
                    if (!(download.live && download.active)) {
                        TButton(if (download.status == DownloadStatus.Done) tr("Remove") else tr("Delete"), ButtonVariant.Ghost, compact = true) {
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
    val limit = download.request.limit?.let { tr("{0} min limit", it.minutes) }
    val size = download.bytes.takeIf { it > 0 }?.let(::sizeText)
    val percent = download.fraction?.let { "${(it * 100).toInt()}%" }
    return when (download.status) {
        DownloadStatus.Waiting -> listOf(if (download.idle) tr("Waiting for the channel to go live") else tr("Waiting"), limit)
        DownloadStatus.Running -> if (download.live) listOf(if (saved == null) tr("Waiting for the stream") else tr("Recording"), saved, size, limit) else listOf(tr("Downloading"), percent, size)
        DownloadStatus.Paused -> listOf(tr("Paused"), percent, size)
        DownloadStatus.Failed -> listOf(tr("Stopped"), percent)
        DownloadStatus.Done -> listOf(if (download.chatFile != null) tr("Saved with chat") else tr("Saved"), download.quality, saved, size, if (download.limitReached) tr("Limit reached") else null)
    }.filterNotNull().filter { it.isNotEmpty() }.joinToString(" · ")
}
