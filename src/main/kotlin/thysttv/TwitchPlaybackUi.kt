package thysttv

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.awt.SwingPanel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Canvas
import java.awt.Desktop
import java.net.URI

// Only live channels and videos may be given to the playback host. The canonical
// target comes from a separately validated identifier, never from a returned URL.
internal data class TwitchWatchTarget private constructor(
    val kind: Kind,
    val value: String,
    val url: TwitchLink,
) {
    enum class Kind { Live, Video }

    companion object {
        private val videoId = Regex("[0-9]{1,20}")
        private val login = Regex("[a-zA-Z0-9_]{1,25}")

        fun from(item: HelixItem): TwitchWatchTarget? {
            return when {
                item.kind == HelixKind.VIDEO && videoId.matches(item.id) ->
                    TwitchLink.parse("https://www.twitch.tv/videos/${item.id}")?.let {
                        TwitchWatchTarget(Kind.Video, item.id, it)
                    }
                (item.kind == HelixKind.STREAM || item.kind == HelixKind.CHANNEL) && item.live &&
                    login.matches(item.login) -> TwitchLink.parse(item.login)?.let {
                    TwitchWatchTarget(Kind.Live, item.login.lowercase(), it)
                }
                else -> null
            }
        }
    }
}

internal data class TwitchWatchSelection(
    val item: HelixItem,
    val target: TwitchWatchTarget,
    val explicitStartMs: Long? = null,
    val returnLive: HelixItem? = null,
    val shareProgress: Boolean = explicitStartMs == null,
    val suppressResume: Boolean = false,
) {
    // An imported timestamp opts out for this viewing. Switching players keeps sharing progress.
    val allowsFolder get() = target.kind == TwitchWatchTarget.Kind.Video && returnLive == null &&
        !suppressResume && shareProgress

    inline fun startPosition(pending: Long?, observed: Long?, page: Boolean, saved: () -> Long): Long? = when {
        suppressResume || target.kind == TwitchWatchTarget.Kind.Live -> null
        returnLive != null -> observed ?: explicitStartMs
        page -> pickTwitchVodPageStart(pending, observed, saved)
        else -> pending ?: saved()
    }
}

/** Keep the last known positive clock on failure. Zero is also valid once the player is ready. */
internal fun recordingReloadStart(requestStart: Long, loaded: Boolean, ready: Boolean, position: Long?) =
    position?.takeIf { loaded && (it > 0 || (it == 0L && ready)) } ?: requestStart

/** A reload has its own start, even while the player still reports the previous request's clock. */
internal fun recordingHandoffClock(requestStart: Long, loaded: Boolean, ready: Boolean, position: Long?) =
    position?.takeIf { loaded && ready } ?: requestStart

/** Snapshot the recording clock before the native player is torn down. It can differ from mpv's
 * clock where the playlist has gaps. A live buffer has no portable video timestamp. */
internal fun TwitchPlay.handoffPosition(recordingMs: Long?, hidden: Boolean): Long? {
    if (!recording || hidden) return null
    return (recordingMs ?: startMillis)?.takeIf { it in 0..TWITCH_MAX_RESUME_MS }
}

internal fun TwitchPlay.watchSelection(recordingMs: Long?, hidden: Boolean): TwitchWatchSelection? {
    val target = TwitchWatchTarget.from(item) ?: return null
    return TwitchWatchSelection(item, target, handoffPosition(recordingMs, hidden), returnLive,
        shareProgress = sharesPosition, suppressResume = hidden)
}

internal enum class TwitchPlayerPhase {
    Opening, PlayerReady, Playing, Paused, Ended, Blocked, Failed, Closed
}

internal data class TwitchPlayerPresentation(
    val phase: TwitchPlayerPhase,
    val detail: String? = null,
) {
    val canFocus: Boolean get() = phase in setOf(
        TwitchPlayerPhase.PlayerReady, TwitchPlayerPhase.Playing, TwitchPlayerPhase.Paused, TwitchPlayerPhase.Ended
    )
    val canRetry: Boolean get() = phase in setOf(
        TwitchPlayerPhase.Blocked, TwitchPlayerPhase.Failed, TwitchPlayerPhase.Closed
    )
    val summary: String get() = when (phase) {
        TwitchPlayerPhase.Opening -> tr("Opening the Twitch player…")
        TwitchPlayerPhase.PlayerReady -> tr("Player window ready")
        TwitchPlayerPhase.Playing -> tr("Playing")
        TwitchPlayerPhase.Paused -> tr("Paused")
        TwitchPlayerPhase.Ended -> tr("Playback ended")
        TwitchPlayerPhase.Blocked -> tr("Twitch couldn’t start playback")
        TwitchPlayerPhase.Failed -> tr("Couldn’t open the player")
        TwitchPlayerPhase.Closed -> tr("Player window closed")
    }
}

internal suspend fun browseTwitch(link: TwitchLink): Boolean = withContext(Dispatchers.IO) {
    try {
        val desktop = Desktop.getDesktop()
        if (!desktop.isSupported(Desktop.Action.BROWSE)) return@withContext false
        desktop.browse(URI.create(link.url))
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }
}

private val playbackInk @Composable get() = LocalLook.current.page
private val playbackCard @Composable get() = LocalLook.current.card
private val playbackText @Composable get() = LocalLook.current.text
private val playbackQuiet @Composable get() = LocalLook.current.quiet
private val playbackAccent @Composable get() = LocalLook.current.accent
private val playbackWarning @Composable get() = LocalLook.current.warning

@Composable
internal fun TwitchPlaybackContent(
    selection: TwitchWatchSelection,
    state: TwitchPlayerPresentation,
    settings: DesktopSettings,
    onOpenBrowser: () -> Unit,
    onRetry: () -> Unit,
    onBack: () -> Unit,
    chat: (@Composable (Modifier) -> Unit)? = null,
    onToggleChat: (() -> Unit)? = null,
    browserError: Boolean = false,
    inAppVideo: (@Composable (Modifier) -> Unit)? = null,
    onDetach: (() -> Unit)? = null,
    onStartOver: (() -> Unit)? = null,
    extraControls: (@Composable () -> Unit)? = null,
) {
    BoxWithConstraints(Modifier.fillMaxSize().background(playbackInk)) {
        // Keep chat beside the player controls even at the 560-dp window minimum.
        // On very narrow layouts switch to a stacked layout without covering the player.
        val wide = maxWidth >= 820.dp
        val inset = if (wide) 24.dp else 12.dp
        val liveBrowserLabel = tr("Twitch site for rewind ↗")
        val liveSelection = selection.target.kind == TwitchWatchTarget.Kind.Live
        val controls: @Composable (Modifier) -> Unit = { modifier ->
            Column(if (inAppVideo == null) modifier.verticalScroll(rememberScrollState()) else modifier,
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TButton(tr("Back"), ButtonVariant.Subtle, icon = TIcon.Back, compact = true, onClick = onBack)
                    Text(
                        when {
                            !settings.spoilerShield -> selection.item.title
                            selection.target.kind == TwitchWatchTarget.Kind.Live -> "@${selection.target.value}"
                            else -> tr("Video title hidden")
                        },
                        modifier = Modifier.weight(1f), color = playbackText,
                        style = if (wide) ThystType.display else ThystType.heading,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                extraControls?.invoke()
                if (inAppVideo == null) Column(Modifier.fillMaxWidth().clip(ThystShape.xl)
                    .background(LocalLook.current.card)
                    .padding(if (wide) 22.dp else 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(state.summary, color = if (state.canRetry) playbackWarning else playbackText,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        style = if (wide) ThystType.display else ThystType.heading)
                    if (state.phase == TwitchPlayerPhase.Opening)
                        LinearProgressIndicator(Modifier.fillMaxWidth(), color = playbackAccent)
                    Text(state.detail ?: if (selection.target.kind == TwitchWatchTarget.Kind.Live)
                        tr("Video opens in a separate ThystTV window. The chat stays here.")
                    else tr("Video opens in a separate ThystTV window. Twitch video chat replay isn’t available here."),
                        color = playbackQuiet, style = ThystType.body)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (state.canRetry) TButton(tr("Try the player again"), ButtonVariant.Primary, compact = true, onClick = onRetry)
                        onStartOver?.let { TButton(tr("Start from beginning"), ButtonVariant.Secondary, compact = true, onClick = it) }
                        TButton(if (liveSelection) liveBrowserLabel else tr("Open in browser ↗"), ButtonVariant.Secondary, compact = true, onClick = onOpenBrowser)
                    }
                    if (liveSelection) Text(tr("Rewind on twitch.tv depends on the channel and your subscription."),
                        color = playbackQuiet, style = ThystType.caption)
                    if (browserError) Text(tr("Couldn’t open your default browser."), color = playbackWarning,
                        style = ThystType.bodySmall)
                }
                if (inAppVideo != null) {
                    // This heavyweight native surface is always a sibling of the controls/chat.
                    // Never layer Compose UI over the official Twitch player.
                    inAppVideo(Modifier.weight(1f).fillMaxWidth())
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        Text(state.summary, color = if (state.canRetry) playbackWarning else playbackQuiet,
                            modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                            style = ThystType.caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (state.canRetry) TButton(tr("Retry"), ButtonVariant.Primary, compact = true, onClick = onRetry)
                        onDetach?.let { TButton(tr("Separate window"), ButtonVariant.Subtle, compact = true, onClick = it) }
                        onStartOver?.let { TButton(tr("Start over"), ButtonVariant.Subtle, compact = true, onClick = it) }
                        TButton(if (liveSelection) liveBrowserLabel else tr("Browser ↗"), ButtonVariant.Subtle, compact = true, onClick = onOpenBrowser)
                        onToggleChat?.let {
                            TButton(if (chat == null) tr("Show chat") else tr("Hide chat"), ButtonVariant.Subtle, compact = true, onClick = it)
                        }
                    }
                    val notice = if (browserError) tr("Couldn’t open your default browser.") else state.detail
                    notice?.let { Text(it, color = playbackWarning, style = ThystType.caption, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                } else if (onToggleChat != null)
                    TButton(if (chat == null) tr("Show live chat") else tr("Hide live chat"), ButtonVariant.Subtle, compact = true, onClick = onToggleChat)
            }
        }
        if (wide) {
            // Toggling chat only relayouts the existing heavyweight video surface.
            Row(Modifier.fillMaxSize().padding(inset), horizontalArrangement = Arrangement.spacedBy(inset)) {
                controls(Modifier.weight(1f).fillMaxHeight())
                chat?.invoke(Modifier.width(330.dp).fillMaxHeight())
            }
        } else if (chat != null) {
            // Reserve enough height for chat while keeping Back and recovery controls scrollable.
            Column(Modifier.fillMaxSize().padding(inset), verticalArrangement = Arrangement.spacedBy(inset)) {
                controls(Modifier.weight(1f).fillMaxWidth())
                chat(Modifier.weight(1f).fillMaxWidth())
            }
        } else {
            controls(Modifier.fillMaxSize().padding(inset))
        }
    }
}

/** Queue an explicit reset independently of route disposal. The gate keeps the
 * previous player’s final checkpoint from being written after the reset. */
internal class TwitchVodSessionProgress(
    private val scope: CoroutineScope,
    internal val store: TwitchVodProgressStore = TwitchVodProgressStore(),
    internal val folder: WindowsResumeFolderSettings = WindowsResumeFolderSettings(),
    private val activeUser: (() -> String?)? = null,
) {
    fun permitsFolder(session: TwitchSession): Boolean = activeUser == null || activeUser.invoke() == session.userId

    internal val gate = Mutex()

    fun startOver(session: TwitchSession, video: String): Deferred<Boolean> =
        scope.async(start = CoroutineStart.UNDISPATCHED) {
            gate.withLock { withContext(Dispatchers.IO) { store.clear(session, video) } }
        }
}

internal inline fun pickTwitchVodPageStart(explicit: Long?, observed: Long?, saved: () -> Long) =
    (explicit ?: observed ?: saved()).coerceIn(0L, TWITCH_MAX_RESUME_MS)

internal data class TwitchResumePoint(val position: Long, val duration: Long)

/** Ignore seek-to-resume echoes before playback starts and position events after completion. */
internal class TwitchResumeCheckpoint {
    var point: TwitchResumePoint? = null
        private set
    var completed = false
        private set
    private var hasPlayed = false
    private var length: Long? = null

    fun playing() {
        hasPlayed = true
        completed = false
    }

    fun ended() {
        if (hasPlayed) completed = true
        point = null
    }

    fun update(ms: Long, duration: Long?) {
        if (!hasPlayed || completed) return
        if (duration != null && duration in 1..TWITCH_MAX_RESUME_MS) length = duration
        val confirmed = length ?: return
        if (ms !in 3_000L..confirmed) return
        point = TwitchResumePoint(ms, confirmed)
    }
}

@Composable
internal fun TwitchPlaybackUi(
    selection: TwitchWatchSelection,
    user: TwitchSession,
    settings: DesktopSettings,
    host: TwitchEmbedHost,
    resumes: TwitchVodSessionProgress,
    onBack: () -> Unit,
    extraControls: (@Composable () -> Unit)? = null,
) {
    val destination = remember(selection.target) { TwitchEmbedTarget.from(selection.item) }
    val scope = rememberCoroutineScope()
    var restart by remember { mutableIntStateOf(0) }
    var reset by remember { mutableStateOf<Deferred<Boolean>?>(null) }
    var detach by remember { mutableStateOf(false) }
    var chatOpen by remember { mutableStateOf(false) }
    var browserError by remember { mutableStateOf(false) }
    var fullPage by remember { mutableStateOf(false) }
    val live = selection.target.kind == TwitchWatchTarget.Kind.Live
    val isCatchUp = selection.returnLive != null
    var pendingStart by remember(selection) { mutableStateOf(selection.explicitStartMs) }
    var latestPosition by remember(selection) { mutableStateOf<Long?>(null) }
    var folderOffer by remember(selection) { mutableStateOf<TwitchSharedVodOffer?>(null) }
    var folderBusy by remember(selection) { mutableStateOf(false) }
    var playerDuration by remember(selection) { mutableStateOf<Long?>(null) }
    var initialPosition by remember(selection) { mutableLongStateOf(0L) }
    var ignoreFolder by remember(selection) { mutableStateOf(!selection.allowsFolder) }
    var acceptedFolderOffer by remember(selection) { mutableStateOf(false) }
    val hasChat = live && "user:read:chat" in user.scopes && selection.item.broadcasterId.isNotBlank()

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val enoughRoom = maxWidth >= 820.dp && maxHeight >= 535.dp
        // Once detached, leave the helper in its own window until the next selection.
        // Expanding the main window should not discard an active player.
        LaunchedEffect(enoughRoom) { if (!enoughRoom) detach = true }
        val canEmbed = enoughRoom && !detach && !fullPage
        var state by remember(restart, canEmbed, fullPage) { mutableStateOf(TwitchPlayerPresentation(TwitchPlayerPhase.Opening)) }
        var canvas by remember(restart, canEmbed) { mutableStateOf<Canvas?>(null) }

        LaunchedEffect(restart, canEmbed, canvas, fullPage) {
            if (destination == null) {
                state = TwitchPlayerPresentation(TwitchPlayerPhase.Failed, tr("This Twitch item cannot play here."))
                return@LaunchedEffect
            }
            val surface = canvas
            if (canEmbed && surface == null) return@LaunchedEffect
            if (surface != null && withTimeoutOrNull(1_500L) {
                    while (!surface.isDisplayable || !surface.isShowing) delay(25)
                    true
                } == null) {
                state = TwitchPlayerPresentation(TwitchPlayerPhase.Failed, tr("The video surface isn’t available."))
                return@LaunchedEffect
            }

            val resetResult = reset?.await()
            resumes.gate.withLock {
                val vod = !live
                val video = selection.target.value
                val maySync = !fullPage && !ignoreFolder && !settings.spoilerShield
                val use = if (maySync && resumes.permitsFolder(user)) {
                    withContext(Dispatchers.IO) { resumes.folder.useFor(user.userId) }
                } else null
                val journal = use?.journal
                val from = if (resetResult != null) 0L else selection.startPosition(pendingStart, latestPosition, fullPage) {
                    withContext(Dispatchers.IO) { resumes.store.positionFor(user, video) }
                } ?: 0L
                playerDuration = null
                initialPosition = from
                folderOffer = null
                val probe = if (use != null && !acceptedFolderOffer && pendingStart == null && resetResult == null) {
                    scope.launch {
                        val remote = withContext(Dispatchers.IO) {
                            if (resumes.folder.selected(user.userId) != use.root) null
                            else use.journal.latest(user.userId, video)
                        }
                        val current = latestPosition ?: from
                        folderOffer = (remote as? ResumeFolderProgress.Position)?.positionMillis
                            ?.takeIf { it - current >= 15_000 && !ignoreFolder && !acceptedFolderOffer && resumes.permitsFolder(user) }
                            ?.let { TwitchSharedVodOffer(use.root, it) }
                    }
                } else null
                reset = null
                val checkpoint = TwitchResumeCheckpoint()
                var resumeRefused = false
                fun resumeNotice() = if (resumeRefused) tr("Twitch couldn’t confirm the requested timestamp. Try the player’s seek bar or open Twitch.") else null
                fun currentFolder() = use != null && !ignoreFolder && resumes.permitsFolder(user) &&
                    use.root == resumes.folder.selected(user.userId)
                val writes = TwitchVodCheckpointWriter(
                    saveLocal = { point -> withContext(Dispatchers.IO) {
                        resumes.store.save(user, video, point.position, point.duration)
                    } },
                    sharePosition = { point -> withContext(Dispatchers.IO) {
                        if (!currentFolder() || !TwitchResumeFolderJournal.isResumable(point.position, point.duration)) true
                        else journal!!.checkpoint(user.userId, video, point.position, point.duration)
                    } },
                    clearLocal = { withContext(Dispatchers.IO) { resumes.store.clear(user, video) } },
                    shareCompletion = { withContext(Dispatchers.IO) {
                        if (!currentFolder()) true else journal!!.complete(user.userId, video)
                    } },
                )
                suspend fun record(force: Boolean) {
                    if (vod && !isCatchUp && !resumeRefused) writes.record(checkpoint.point, checkpoint.completed, force)
                }
                try {
                    host.launch(destination, from, if (canEmbed) surface else null, fullVodPage = fullPage).collect { event ->
                        when (event) {
                            TwitchEmbedEvent.Ready, TwitchEmbedEvent.FrameLoaded -> {
                                state = TwitchPlayerPresentation(TwitchPlayerPhase.PlayerReady,
                                    if (fullPage) tr("Twitch’s VoD page opened. Replay availability depends on the video.") else null)
                            }
                            TwitchEmbedEvent.Playing -> {
                                writes.playing()
                                checkpoint.playing()
                                state = TwitchPlayerPresentation(TwitchPlayerPhase.Playing, resumeNotice())
                            }
                            TwitchEmbedEvent.Paused -> {
                                record(force = true)
                                state = TwitchPlayerPresentation(TwitchPlayerPhase.Paused, resumeNotice())
                            }
                            TwitchEmbedEvent.Ended -> {
                                checkpoint.ended()
                                if (checkpoint.completed && !resumeRefused) latestPosition = 0L
                                record(force = true)
                                state = TwitchPlayerPresentation(TwitchPlayerPhase.Ended, resumeNotice())
                            }
                            TwitchEmbedEvent.ResumeUnavailable -> {
                                resumeRefused = true
                                state = state.copy(detail = resumeNotice())
                            }
                            is TwitchEmbedEvent.Position -> {
                                // After a failed resume the player only reports again once the viewer has carried on.
                                if (resumeRefused) { resumeRefused = false; state = state.copy(detail = null) }
                                event.durationMs?.takeIf { it in 1..TWITCH_MAX_RESUME_MS }?.let { playerDuration = it }
                                checkpoint.update(event.positionMs, event.durationMs)
                                checkpoint.point?.let {
                                    latestPosition = it.position
                                    pendingStart = null
                                }
                                record(force = false)
                            }
                            is TwitchEmbedEvent.Failure -> state =
                                TwitchPlayerPresentation(TwitchPlayerPhase.Failed, event.message)
                            TwitchEmbedEvent.Closed -> if (state.phase != TwitchPlayerPhase.Failed) {
                                state = TwitchPlayerPresentation(TwitchPlayerPhase.Closed)
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    state = TwitchPlayerPresentation(TwitchPlayerPhase.Failed, tr("Twitch playback couldn’t start."))
                } finally {
                    probe?.cancel()
                    withContext(NonCancellable) { record(force = true) }
                }
            }
        }
        TwitchPlaybackContent(
            selection, state, settings,
            onOpenBrowser = {
                scope.launch {
                    browserError = !(destination?.let {
                        val start = selection.startPosition(if (reset != null) 0L else pendingStart, latestPosition, page = true) {
                            withContext(Dispatchers.IO) { resumes.store.positionFor(user, it.id) }
                        }
                        host.openBrowser(it, start)
                    } ?: browseTwitch(selection.target.url))
                    if (!browserError) onBack()
                }
            },
            onRetry = {
                restart++
            },
            onBack = onBack,
            chat = if (hasChat && chatOpen) { modifier ->
                TwitchChatPanel(user, selection.item.broadcasterId, selection.item.login,
                    { chatOpen = false }, modifier, settings)
            } else null,
            onToggleChat = if (hasChat) ({ chatOpen = !chatOpen }) else null,
            browserError = browserError,
            inAppVideo = if (canEmbed) { modifier ->
                key(restart) {
                    SwingPanel(
                        factory = {
                            Canvas().apply {
                                background = java.awt.Color.BLACK
                                accessibleContext?.accessibleName = tr("Twitch video")
                                canvas = this
                            }
                        },
                        modifier = modifier,
                        background = Color.Black,
                    )
                }
            } else null,
            onDetach = if (canEmbed) ({ detach = true }) else null,
            onStartOver = if (!live && !isCatchUp && !fullPage && state.canFocus) ({
                latestPosition = 0L
                pendingStart = null
                ignoreFolder = true
                folderOffer = null
                playerDuration = null
                reset = resumes.startOver(user, selection.target.value)
                restart++
            }) else null,
            extraControls = if (extraControls != null || (!live && !isCatchUp)) ({
                extraControls?.invoke()
                if (!live && !isCatchUp) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    TButton(if (fullPage) tr("Back to ThystTV player") else tr("Twitch page & chat replay"), ButtonVariant.Subtle, compact = true) {
                        fullPage = !fullPage
                    }
                    if (!fullPage) TwitchVodHandoffCopyAction(selection.target.value, latestPosition, user)
                    val offered = folderOffer
                    if (!fullPage && !settings.spoilerShield && !acceptedFolderOffer && offered != null &&
                        offered.usable(latestPosition ?: initialPosition, playerDuration) && resumes.permitsFolder(user)) {
                        TButton(if (folderBusy) tr("Checking shared position…") else tr("Resume from shared folder"), ButtonVariant.Subtle, compact = true) {
                            if (!folderBusy && offered.usable(latestPosition ?: initialPosition, playerDuration)) {
                                scope.launch {
                                    folderBusy = true
                                    try {
                                        val result = withContext(Dispatchers.IO) {
                                            val current = resumes.folder.useFor(user.userId)
                                            if (current?.root != offered.root) null
                                            else current.journal.latest(user.userId, selection.target.value)
                                        }
                                        if (folderOffer != offered || fullPage || ignoreFolder ||
                                            !resumes.permitsFolder(user)) return@launch
                                        val current = latestPosition ?: initialPosition
                                        val rechecked = (result as? ResumeFolderProgress.Position)?.let {
                                            TwitchSharedVodOffer(offered.root, it.positionMillis)
                                        }?.takeIf { it.usable(current, playerDuration) }
                                        if (rechecked != offered) {
                                            folderOffer = rechecked // A new remote position needs a fresh click.
                                            return@launch
                                        }
                                        acceptedFolderOffer = true
                                        folderOffer = null
                                        pendingStart = offered.position
                                        restart++
                                    } finally { folderBusy = false }
                                }
                            }
                        }
                    }
                }
            }) else null,
        )
    }
}
