package thysttv

import java.nio.file.Path
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import org.openani.mediamp.MediaStatus
import org.openani.mediamp.errorOrNull
import org.openani.mediamp.features.PlaybackSpeed
import org.openani.mediamp.mpv.MPVHandle
import org.openani.mediamp.mpv.MpvMediampPlayer
import org.openani.mediamp.mpv.compose.MpvMediampPlayerSurface
import org.openani.mediamp.playUri
import org.openani.mediamp.togglePlayWhenReady

private data class OpenPlayback(
    val item: DemoItem,
    val startMillis: Long,
    val requestId: Long,
    val local: LocalVideo? = null,
    val dvr: AuthorizedHlsDvr? = null,
    val replay: DvrReplay? = null,
    val twitch: TwitchMedia? = null,
    /** Saved together with a downloaded video. */
    val chat: ImportedChatReplay? = null,
)

private suspend fun chooseLocalPlaylist(): Path? = FileWindows.open("Open a local live HLS feed", "HLS playlist", "m3u8")

private fun localFeedItem(replay: DvrReplay? = null) = DemoItem(
    if (replay == null) "local-hls-live" else "local-hls-replay",
    if (replay == null) "Local live feed" else "Local live replay",
    "Local HLS", "", replay != null, replay?.availableMillis ?: 0L, "",
)
private enum class LibraryDialog { Settings, Stats, Twitch }

/** Extract once on the playback effect's IO dispatcher, not at window startup.
 * Closing the app during the first extraction waits for ownership, so no temp folder leaks. */
private class SampleFixture : AutoCloseable {
    private var value: Fixture? = null
    private var closed = false

    @Synchronized
    fun uriFor(name: String): String {
        check(!closed) { "Sample playback was closed." }
        val fixture = value ?: Fixture.open().also { value = it }
        return fixture.uriFor(name)
    }

    @Synchronized
    override fun close() {
        closed = true
        val fixture = value
        value = null
        fixture?.close()
    }
}

/** How much taller the mini player is with the chat under it. */
private const val MINI_CHAT = 300

/** How many live channels the menu next to the clock lists. */
private const val TRAY_CHANNELS = 8

private val WindowPlace.position get() = if (x == null || y == null) WindowPosition.PlatformDefault else WindowPosition(x.dp, y.dp)

/** Null while Windows hasn't placed the window yet. */
private fun placeOf(size: DpSize, at: WindowPosition, maximized: Boolean): WindowPlace? =
    if (at !is WindowPosition.Absolute || !size.width.value.isFinite() || !size.height.value.isFinite()) null
    else WindowPlace(at.x.value.toInt(), at.y.value.toInt(), size.width.value.toInt(), size.height.value.toInt(), maximized)

/** Whether the window stays above others. Fullscreen never does, so Alt+Tab still works. */
internal fun windowAlwaysOnTop(mini: Boolean, fullscreen: Boolean, miniOnTop: Boolean, pinned: Boolean): Boolean =
    !fullscreen && if (mini) miniOnTop else pinned

/** The mini player's place: the lower right corner of the window's screen, clear of the taskbar. */
private fun miniBounds(window: java.awt.Window, video: Pair<Int, Int>?, chat: Boolean): java.awt.Rectangle {
    val config = window.graphicsConfiguration
    val edge = java.awt.Toolkit.getDefaultToolkit().getScreenInsets(config)
    val aspect = video?.takeIf { it.first > 0 && it.second > 0 }?.let { it.first.toDouble() / it.second }?.coerceIn(.5, 2.4) ?: (16.0 / 9)
    val width = if (aspect < 1) 260 else 460
    val frame = window.insets
    val size = java.awt.Dimension(width + frame.left + frame.right, (width / aspect).toInt() + (if (chat) MINI_CHAT else 0) + frame.top + frame.bottom)
    val screen = config.bounds
    return java.awt.Rectangle(screen.x + screen.width - edge.right - size.width - 16, screen.y + screen.height - edge.bottom - size.height - 16, size.width, size.height)
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
fun main(args: Array<String>) {
    DesktopPerformance.start()
    speak(DesktopSettingsStore().load().language)
    val otherCopy = OtherCopy()
    val background = args.firstOrNull() == IN_BACKGROUND
    val folder = claimDataFolder(waitMillis = 0) ?: run {
        if (background || otherCopy.call()) kotlin.system.exitProcess(0)
        claimDataFolder() ?: return sayAlreadyOpen()
    }
    // From the first moment, because at the start of Windows this takes a while and someone may not want to wait.
    val called = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    otherCopy.listen { called.trySend(Unit) }
    val errors = ErrorLog()
    errors.watchThreads()
    var failed = false
    var saved: java.nio.file.Path? = null
    val backup = Backup()
    if (backup.finishRestore() == false) say(tr("The backup couldn’t be put back completely. Restore it again in Settings."))
    val interruptedRestore = backup.interrupted
    // A restored backup can bring another language.
    speak(DesktopSettingsStore().load().language)
    StartupArchive.later()
    ProxyRoute.allowPasswords()
    var afterClose: () -> Unit = {}
    val fixture = SampleFixture()
    try {
        application(exitProcessOnExit = false) {
            val placeStore = remember { WindowPlaceStore() }
            val firstPlace = remember { (placeStore.load() ?: WindowPlace.usual).on(WindowPlace.screens()) }
            val windowState = rememberWindowState(if (firstPlace.maximized) WindowPlacement.Maximized else WindowPlacement.Floating,
                position = firstPlace.position, width = firstPlace.width.dp, height = firstPlace.height.dp)
            val twitchAccount = rememberTwitchAccount()
            val twitchWebsite = remember { TwitchEmbedHost() }
            val twitchChatScope = rememberCoroutineScope()
            val twitchChat = remember { TwitchChatPage(twitchChatScope, closeRecording = twitchAccount::stopWatching) }
            val playerScope = rememberCoroutineScope()
            remember { PlaylistProxies.start(playerScope) }
            val localResume = remember { LocalResumeStore() }
            var pickingFile by remember { mutableStateOf(false) }
            var pickingChat by remember { mutableStateOf(false) }
            var openingDownload by remember { mutableStateOf<TwitchDownload?>(null) }
            var pickingFolder by remember { mutableStateOf(false) }
            var confirmClose by remember { mutableStateOf(false) }
            var picture by remember { mutableStateOf<PictureResult?>(null) }
            val updates = remember { AppUpdates(playerScope) }
            var savingBackup by remember { mutableStateOf(false) }
            var pickingBackup by remember { mutableStateOf(false) }
            var restoring by remember { mutableStateOf<Path?>(null) }
            var backupResult by remember { mutableStateOf<String?>(null) }
            var pickingFeed by remember { mutableStateOf(false) }
            var feedError by remember { mutableStateOf(false) }
            var chatFileError by remember { mutableStateOf(false) }
            var fileError by remember { mutableStateOf(false) }
            var wantFull by remember { mutableStateOf(false) }
            val fullscreenWindow = remember { FullscreenWindow() }
            var frame by remember { mutableStateOf<java.awt.Window?>(null) }
            /** Next to the clock: there is no window, so nothing is drawn or played. */
            var hidden by remember { mutableStateOf(background && java.awt.SystemTray.isSupported()) }
            /** The next window comes in front of the others. */
            var raise by remember { mutableStateOf(false) }
            val decoderWatch = remember { DecoderWatch() }
            var mini by remember { mutableStateOf(false) }
            var pinned by remember { mutableStateOf(false) }
            var tabs by remember { mutableIntStateOf(0) }
            var chatKeys by remember { mutableIntStateOf(0) }
            /** Where the window was before the mini player, and whether it was maximized. */
            var beforeMini by remember { mutableStateOf<Pair<java.awt.Rectangle?, Boolean>?>(null) }
            /** The window's size and place when it is neither maximized, full screen nor the mini player. */
            var usual by remember { mutableStateOf<Pair<DpSize, WindowPosition>?>(if (firstPlace.x == null) null else DpSize(firstPlace.width.dp, firstPlace.height.dp) to firstPlace.position) }
            // Twitch browsing/video uses a separate backend. Instantiate just one native player
            // only after the user requests valid local/sample playback; retain it across visits.
            val playerSlot = remember { PlayerSlot<MpvMediampPlayer> { it.close() } }
            /** Several streams at once, which have their own players. */
            var multi by remember { mutableStateOf<MultiStream?>(null) }
            var addingStream by remember { mutableStateOf(false) }
            val multiGroups = remember { MultiGroupState(MultiGroupStore()) }
            var showingGroups by remember { mutableStateOf(false) }
            var savingGroupMembers by remember { mutableStateOf<List<MultiGroupMember>?>(null) }
            LaunchedEffect(playerSlot.active, playerSlot.generation) {
                if (!playerSlot.active) return@LaunchedEffect
                val generation = playerSlot.generation
                val prepared = runCatching {
                    playerReady
                    if (System.getProperty("thysttv.mpv.logs") == "true") {
                        MPVHandle.setLogHandler { m ->
                            if (m.level <= 40) println("[mpv/${m.prefix}] ${m.line.trim()}")
                        }
                    }
                    MpvMediampPlayer(Any(), playerScope.coroutineContext)
                }
                // The effect owns disposal even if its result never reaches a recomposition.
                try {
                    if (playerSlot.publish(generation, prepared)) awaitCancellation()
                } finally {
                    playerSlot.finish(generation, prepared)
                }
            }
            val player = playerSlot.current
            val playerState = player?.state?.collectAsState()?.value
            val store = remember { DemoLibraryStore() }
            val browseState = rememberSaveableStateHolder()
            var library by remember { mutableStateOf(store.load()) }
            var open by remember { mutableStateOf<OpenPlayback?>(null) }
            val current = open
            val activeDvr = current?.dvr
            val twitch = current?.twitch
            val twitchProgress = twitchAccount.positions
            val channelNow = remember(twitch) { ChannelNow() }
            var sharedOffer by remember(twitch) { mutableStateOf<TwitchSharedVodOffer?>(null) }
            var closing by remember { mutableStateOf(false) }
            var rewinding by remember(activeDvr) { mutableStateOf(false) }
            DisposableEffect(activeDvr) {
                onDispose { runCatching { activeDvr?.close() } }
            }
            DisposableEffect(twitch) {
                onDispose { twitch?.close() }
            }
            var importedChat by remember(current?.local?.resumeKey) { mutableStateOf(current?.chat) }
            var enableRoom by remember(current?.requestId, twitchAccount.epoch) { mutableStateOf(false) }
            val localSession = twitchAccount.session?.takeIf {
                (current?.local != null || (activeDvr != null && current?.replay == null)) && "user:read:chat" in it.scopes
            }
            val selectedRoom = twitchAccount.chatRoom?.takeIf { localSession != null && it.broadcasterId.isNotBlank() }
            val liveRoom = selectedRoom?.takeIf { enableRoom }
            var loadedRequestId by remember { mutableLongStateOf(-1L) }
            var nextRequestId by remember { mutableLongStateOf(1L) }
            val restartCheckpoint = remember { RestartCheckpoint() }
            val settingsStore = remember { DesktopSettingsStore() }
            val chatLayoutStore = remember { ChatLayoutStore() }
            val statsStore = remember { WatchStatsStore() }
            var settings by remember { mutableStateOf(settingsStore.load()) }
            var stats by remember { mutableStateOf(statsStore.load()) }
            val twitchLogStore = remember { TwitchWatchLogStore() }
            var twitchLog by remember { mutableStateOf(twitchLogStore.load()) }
            var activeDialog by remember { mutableStateOf<LibraryDialog?>(null) }
            var shellView by remember { mutableStateOf(ShellView.Browse) }
            val autoQuality = remember { AutoQuality() }
            val ads by PlaylistProxies.now.collectAsState()
            var settingProxy by remember { mutableStateOf(false) }
            var playbackMode by remember { mutableStateOf("Video") }
            var modeNotice by remember { mutableStateOf<String?>(null) }
            var resumeAfterChat by remember { mutableStateOf(false) }
            var sleepDeadline by remember { mutableLongStateOf(0L) }
            var sleepLabel by remember { mutableStateOf<String?>(null) }
            var watchingSince by remember { mutableLongStateOf(0L) }
            var watchingItem by remember { mutableStateOf<DemoItem?>(null) }
            var watchingTwitch by remember { mutableStateOf<HelixItem?>(null) }
            var speed by remember { mutableFloatStateOf(1f) }
            /** Stays while the same thing is loaded again, such as in another quality. */
            var zoom by remember(twitch ?: current?.local?.resumeKey ?: current?.item?.id) { mutableStateOf(PictureZoom()) }
            var fixtureError by remember { mutableStateOf<String?>(null) }
            var diagnostics by remember { mutableStateOf("") }
            val hardware = player?.impl as? MPVHandle
            val speedControl = player?.features?.get(PlaybackSpeed)
            val isFull = if (FullscreenWindow.supported) wantFull else windowState.placement == WindowPlacement.Fullscreen

            // Under the Spoiler Shield a position from another device would give away how far the video goes.
            val sharing = twitch != null && twitch.play.sharesPosition && !twitchAccount.shield.view(twitch.play.item, settings.spoilerShield).covered
            val sharedProgress = remember(twitch, twitchAccount.session?.userId, sharing) {
                twitchAccount.session?.takeIf { sharing }?.let { SharedVodProgress(playerScope, twitchAccount.watchProgress, it, twitch!!.play.item.id) }
            }

            fun saveState(state: DemoLibraryState) {
                if (state != library) {
                    library = state
                    if (!store.save(state)) System.err.println("[thysttv] Could not save local library")
                }
            }

            // In a recording with gaps the player's clock is ahead of the recording.
            val positions = if (twitch?.play?.recording == true) twitch.position else player?.currentPositionMillis
            LaunchedEffect(twitch, loadedRequestId, playerState?.mediaStatus == MediaStatus.Ready) {
                if (twitch?.play?.recording == true && player != null && loadedRequestId == current?.requestId &&
                    playerState?.mediaStatus == MediaStatus.Ready) player.currentPositionMillis.collect { twitch.reached(it) }
            }

            fun saveCheckpoint() {
                if (player == null || current == null || current.dvr != null || loadedRequestId != current.requestId) return
                val position = positions?.value ?: return
                val local = current.local
                if (twitch != null) {
                    if (!twitch.play.keepsPosition) return
                    val owner = twitchAccount.session ?: signedOutProgress
                    val duration = twitch.duration(player.mediaProperties.value?.durationMillis)
                    val saved = when (player.state.value.mediaStatus) {
                        MediaStatus.Ended -> { sharedProgress?.complete(); twitchProgress.clear(owner, twitch.play.item.id) }
                        MediaStatus.Ready -> if (duration <= 0) true else {
                            val reached = position.coerceAtMost(duration)
                            sharedProgress?.save(reached, duration)
                            twitchProgress.save(owner, twitch.play.item.id, reached, duration)
                        }
                        else -> true
                    }
                    if (!saved) System.err.println("[thysttv] Could not update the video’s resume point")
                    return
                }
                if (local != null) {
                    val ended = player.state.value.mediaStatus == MediaStatus.Ended
                    val duration = player.mediaProperties.value?.durationMillis ?: 0L
                    if (ended || (player.state.value.mediaStatus == MediaStatus.Ready && position >= 1_000 && duration > 0)) {
                        if (!localResume.save(local, position, duration, ended)) {
                            System.err.println("[thysttv] Could not update local resume point")
                        }
                    }
                    return
                }
                // A just-opened or failed playback must not erase a saved checkpoint.
                if (player.state.value.mediaStatus == MediaStatus.Ended) {
                    saveState(library.withProgress(current.item, current.item.durationMillis))
                } else if (position >= 1_000 && player.state.value.mediaStatus == MediaStatus.Ready) {
                    saveState(library.withProgress(current.item, position))
                }
            }

            fun toggleFullscreen() {
                if (mini) { mini = false; return }
                if (FullscreenWindow.supported) wantFull = !wantFull
                else windowState.placement = if (isFull) WindowPlacement.Floating else WindowPlacement.Fullscreen
            }

            fun saveSettings(next: DesktopSettings) {
                val normalized = next.normalized()
                if (normalized != settings) {
                    settings = normalized
                    speak(normalized.language)
                    if (!settingsStore.save(normalized)) System.err.println("[thysttv] Could not save local settings")
                }
            }

            fun flushWatchTime() {
                val start = watchingSince
                val item = watchingItem
                val channel = watchingTwitch
                watchingSince = 0
                watchingItem = null
                watchingTwitch = null
                if (item != null && start != 0L) {
                    val elapsed = (System.nanoTime() - start).coerceAtLeast(0L) / 1_000_000L
                    val logged = channel?.let { twitchLog.add(it, elapsed, java.time.LocalDateTime.now()) } ?: twitchLog
                    if (logged != twitchLog) {
                        twitchLog = logged
                        if (!twitchLogStore.save(logged)) System.err.println("[thysttv] Could not save Twitch watch time")
                    }
                    val updated = stats.add(item, elapsed)
                    if (updated != stats) {
                        stats = updated
                        if (!statsStore.save(updated)) System.err.println("[thysttv] Could not save local watch time")
                    }
                }
            }

            fun changeMode(target: String) {
                if (target !in listOf("Video", "Audio only", "Chat only") ||
                    player == null || hardware == null || current == null ||
                    loadedRequestId != current.requestId || playbackMode == target) return
                val previous = playbackMode
                if (!hardware.setPropertyString("vid", if (target == "Video") "auto" else "no")) {
                    modeNotice = tr("This playback mode is unavailable")
                    return
                }
                modeNotice = null
                if (target == "Chat only") {
                    saveCheckpoint()
                    resumeAfterChat = player.state.value.playWhenReady
                    player.pause()
                } else if (previous == "Chat only" && resumeAfterChat) {
                    player.play()
                    resumeAfterChat = false
                }
                playbackMode = target
            }

            fun toggleMute() = saveSettings(settings.toggleMute())
            fun unmute() { if (settings.muted) saveSettings(settings.toggleMute()) }

            fun togglePin() {
                if (mini) saveSettings(settings.copy(miniOnTop = !settings.miniOnTop))
                else if (!isFull) pinned = !pinned
            }

            fun leaveMulti() {
                multi?.close()
                multi = null
                addingStream = false
            }

            fun goBack() {
                saveCheckpoint()
                flushWatchTime()
                sleepDeadline = 0
                open = null
                leaveMulti()
                if (isFull || mini) toggleFullscreen()
            }

            fun showWindow() {
                // A monitor can have gone since the window was closed, or since Windows started.
                if (hidden) usual?.let { (size, at) ->
                    val place = placeOf(size, at, false)?.on(WindowPlace.screens()) ?: return@let
                    windowState.size = DpSize(place.width.dp, place.height.dp)
                    windowState.position = place.position
                }
                hidden = false
                windowState.isMinimized = false
                frame?.toFront() ?: run { raise = true }
            }

            fun restart() {
                if (player?.state?.value?.mediaStatus == MediaStatus.Ended) saveCheckpoint()
                current?.let {
                    val request = nextRequestId++
                    restartCheckpoint.request(request)
                    open = it.copy(startMillis = 0, requestId = request)
                }
            }

            /** Load the same item again, keeping a video's position. */
            fun reloadTwitch(fresh: Boolean) {
                val playing = open ?: return
                val media = playing.twitch ?: return
                val position = recordingReloadStart(
                    playing.startMillis, loadedRequestId == playing.requestId,
                    player?.state?.value?.mediaStatus == MediaStatus.Ready, positions?.value,
                )
                if (fresh) media.expire()
                open = playing.copy(startMillis = if (media.play.live) 0 else position, requestId = nextRequestId++)
            }

            fun saveAds(next: PlaylistProxy): Boolean {
                if (!PlaylistProxies.save(next)) { modeNotice = tr("Couldn’t save the ad blocking setting."); return false }
                val media = open?.twitch?.takeIf { it.play.live } ?: return true
                media.forgetAvoided()
                media.failures = 0
                reloadTwitch(fresh = true)
                return true
            }

            /** Goes on with [item] in one of several tiles, keeping the player when it needs no disk monitor. */
            fun openSeveral(item: HelixItem) {
                val playing = player?.takeIf {
                    twitch != null && twitch.play.live && twitch.play.item.login == item.login && twitch.window.atLive && loadedRequestId == current.requestId &&
                        open?.requestId == loadedRequestId && playbackMode == "Video" && it.state.value.mediaStatus == MediaStatus.Ready && it.state.value.playWhenReady
                }
                saveCheckpoint()
                flushWatchTime()
                twitchAccount.stopWatching()
                leaveMulti()
                val next = MultiStream(playerScope, StreamDecks { playerReady; MpvDeck(MpvMediampPlayer(Any(), playerScope.coroutineContext)) })
                next.set(settings.volume, settings.evenSound, settings.captions, settings.multiMost)
                if (playing != null && next.adopt(twitch!!, MpvDeck(playing))) {
                    speedControl?.set(1f)
                    (playing.impl as? MPVHandle)?.let { PicturePlace().send(it) }
                    playerSlot.release(lend = playing)
                } else {
                    playerSlot.release()
                    next.add(item)
                }
                open = null
                multi = next
                addingStream = true
            }

            fun openTwitch(play: TwitchPlay) {
                saveCheckpoint()
                flushWatchTime()
                twitchAccount.stopWatching()
                playerSlot.acquire()
                val resume = play.startMillis ?: if (!play.keepsPosition) 0L
                    else twitchProgress.positionFor(twitchAccount.session ?: signedOutProgress, play.item.id, play.item.vodDurationMillis)
                open = OpenPlayback(play.asItem(), resume, nextRequestId++, twitch = TwitchMedia(play))
                if (play.returnLive == null) twitchAccount.watched(play.item)
            }

            /** Opens 1..4 live streams from a saved group directly into the player or multi-stream stage. */
            fun openSeveralGroup(items: List<HelixItem>) {
                val streams = items.filter { it.live && it.login.isNotBlank() }.distinctBy { it.login.lowercase() }.take(MULTI_MOST)
                if (streams.isEmpty()) return
                if (streams.size == 1) { openTwitch(TwitchPlay(streams.single())); return }
                saveCheckpoint()
                flushWatchTime()
                twitchAccount.stopWatching()
                leaveMulti()
                val next = MultiStream(playerScope, StreamDecks { playerReady; MpvDeck(MpvMediampPlayer(Any(), playerScope.coroutineContext)) })
                next.set(settings.volume, settings.evenSound, settings.captions, settings.multiMost)
                streams.forEach(next::add)
                playerSlot.release()
                open = null
                multi = next
                addingStream = false
            }

            val launchSingle by rememberUpdatedState<(HelixItem) -> Unit> { stream -> openTwitch(TwitchPlay(stream)) }
            val launchMulti by rememberUpdatedState<(List<HelixItem>) -> Unit> { streams -> openSeveralGroup(streams) }
            val groupLauncher = remember(playerScope) {
                MultiGroupLauncher(
                    scope = playerScope,
                    resolve = { group ->
                        val gql = TwitchGql()
                        resolveLiveGroup(group, gql::live, gql::liveByLogins)
                    },
                    onOpenSingle = { launchSingle(it) },
                    onOpenMulti = { launchMulti(it) },
                    canOpen = { !hidden },
                )
            }

            /** All at once: a window that first left full screen would show up again for a moment, and a click in between would be lost. */
            fun hideWindow() {
                val maximized = if (mini) beforeMini?.second == true else windowState.placement == WindowPlacement.Maximized || isFull && fullscreenWindow.wasMaximized
                groupLauncher.cancel()
                goBack()
                twitchAccount.stopWatching()
                playerSlot.release()
                confirmClose = false
                showingGroups = false
                savingGroupMembers = null
                playerScope.launch { fullscreenWindow.forget() }
                beforeMini = null
                // The next window has the usual size and place again, also under a maximized one.
                windowState.placement = if (maximized) WindowPlacement.Maximized else WindowPlacement.Floating
                usual?.let { (size, at) ->
                    windowState.size = size
                    windowState.position = at
                }
                MediaControls.show(0, null) {}
                frame = null
                hidden = true
            }

            LaunchedEffect(current?.requestId, multi) {
                if (current != null || multi != null) {
                    groupLauncher.cancel()
                    showingGroups = false
                    savingGroupMembers = null
                }
            }

            fun seekTwitchLive(target: Long) {
                if (loadedRequestId != current?.requestId || playbackMode == "Chat only") return
                autoQuality.opened()
                hardware?.let { twitch?.seekLive(it, target) }
            }

            fun rewindLocalFeed() {
                val feed = activeDvr ?: return
                val request = current?.requestId ?: return
                if (rewinding) return
                rewinding = true
                playerScope.launch {
                    try {
                        val replay = withContext(Dispatchers.IO) {
                            val status = feed.status()
                            if (status.ready) feed.rewind(minOf(30_000L, status.availableMillis)) else null
                        }
                        if (open?.requestId != request) return@launch
                        if (replay == null) modeNotice = tr("There isn’t enough video in the live buffer yet.")
                        else {
                            flushWatchTime()
                            open = OpenPlayback(localFeedItem(replay), replay.startMillis, nextRequestId++, dvr = feed, replay = replay)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        if (open?.requestId == request) modeNotice = "Couldn’t open the local replay."
                    } finally {
                        rewinding = false
                    }
                }
            }

            fun returnToLocalLive() {
                val feed = activeDvr ?: return
                flushWatchTime()
                open = OpenPlayback(localFeedItem(), 0, nextRequestId++, dvr = feed)
            }

            fun togglePlayback() {
                multi?.let { it.pause(!it.paused); return }
                if (current == null || loadedRequestId != current.requestId || player == null || playbackMode == "Chat only") return
                if (player.state.value.mediaStatus == MediaStatus.Ended) {
                    restart()
                    return
                }
                if (player.state.value.playWhenReady) saveCheckpoint()
                player.togglePlayWhenReady()
            }

            fun seekVideo(target: Long) {
                autoQuality.opened()
                if (twitch != null && hardware != null) twitch.seek(playerScope, hardware, target) else player?.seekTo(target)
            }

            fun takePicture() {
                val tile = multi?.active
                val shows = if (multi != null) (tile?.shown as? MpvDeck)?.player else player
                if (shows == null || current != null && (loadedRequestId != current.requestId || playbackMode != "Video")) return
                val name = tile?.item?.login ?: twitch?.play?.item?.login ?: current?.item?.title.orEmpty()
                playerScope.launch { picture = PictureResult(savePicture(shows, name)) }
            }

            fun skip(forward: Boolean): Boolean {
                if (twitch?.play?.live == true) {
                    val window = twitch.window
                    if (window.availableMillis <= 0 || (forward && window.atLive)) return false
                    seekTwitchLive(window.target(window.behindMillis + if (forward) -10_000 else 10_000))
                    return true
                }
                if (current == null || !current.item.isVod || player == null || loadedRequestId != current.requestId ||
                    playbackMode == "Chat only" || player.state.value.mediaStatus != MediaStatus.Ready) return false
                val known = player.mediaProperties.value?.durationMillis
                val duration = twitch?.duration(known) ?: if (current.local != null) known ?: 0L else current.item.durationMillis
                seekVideo(skipTarget(positions?.value ?: 0, duration, forward) ?: return false)
                return true
            }

            // If sign-in expires in chat-only view, restore the local recording instead of
            // keeping an unreachable paused state or replacing real messages with samples.
            LaunchedEffect(liveRoom, importedChat, playbackMode, current?.requestId) {
                if (twitch == null && (current?.local != null || current?.dvr != null) && liveRoom == null && importedChat == null &&
                    playbackMode == "Chat only") changeMode("Video")
            }

            LaunchedEffect(current, loadedRequestId, playerState?.mediaStatus) {
                if (current?.item?.isVod != true || loadedRequestId != current.requestId) return@LaunchedEffect
                if (playerState?.mediaStatus == MediaStatus.Ended) {
                    saveCheckpoint()
                } else if (restartCheckpoint.consume(current.requestId, playerState?.mediaStatus == MediaStatus.Ready)) {
                    // A failed restart must leave the previous checkpoint intact. Once ready, even
                    // Back within the first second should reopen at the beginning, not stale progress.
                    if (twitch != null) {
                        if (twitch.play.keepsPosition) twitchProgress.clear(twitchAccount.session ?: signedOutProgress, twitch.play.item.id)
                    } else if (current.local != null) {
                        if (!localResume.save(current.local, 0, 0, ended = true)) {
                            System.err.println("[thysttv] Could not clear local resume point")
                        }
                    } else saveState(library.withProgress(current.item, 0))
                }
            }

            LaunchedEffect(twitch) {
                if (twitch?.play?.item?.kind != HelixKind.VIDEO) return@LaunchedEffect
                launch { try { twitch.previews = TwitchGql().storyboard(twitch.play.item.id)?.let { SeekPreviews(it) } } catch (e: CancellationException) { throw e } catch (_: Exception) {} }
                try { twitch.chapters = TwitchGql().chapters(twitch.play.item.id) } catch (_: HelixException) {}
            }

            val highlighted = remember { object : LinkedHashMap<String, ChatHighlights>(8, .75f, true) {
                override fun removeEldestEntry(eldest: Map.Entry<String, ChatHighlights>) = size > 8
            } }

            val tray = rememberTrayState()
            var noticed by remember { mutableStateOf<HelixItem?>(null) }
            LaunchedEffect(Unit) {
                launch(Dispatchers.IO) { WindowsStart().refresh() }
                for (call in called) showWindow()
            }
            LaunchedEffect(hidden) {
                if (!hidden) return@LaunchedEffect
                // Give the memory of the window and the players back to Windows.
                delay(5_000)
                System.gc()
            }
            val record by rememberUpdatedState(Triple(twitchAccount.shelf, settings.quality, downloadFolder(settings)))
            LaunchedEffect(Unit) {
                val always = AlwaysRecord(twitchAccount.downloads)
                while (true) {
                    val (shelf, quality, target) = record
                    try { always.look(shelf.recorded, quality, target) { twitchAccount.shelf } } catch (e: CancellationException) { throw e } catch (_: Exception) {}
                    delay(AlwaysRecord.EVERY_MS)
                }
            }
            if (settings.liveNotices && java.awt.SystemTray.isSupported()) {
                LaunchedEffect(Unit) {
                    val notices = LiveNotices()
                    while (true) {
                        val live = try { twitchAccount.followedLive() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                        val fresh = live?.let { notices.fresh(it, twitchAccount.shelf.follows.mapTo(HashSet()) { channel -> channel.id }) }.orEmpty()
                            .let { LiveNotices.wanted(it, twitchAccount.shelf, settings.favoriteNotices) }
                        if (fresh.isNotEmpty()) {
                            noticed = fresh.singleOrNull()
                            val (title, text) = LiveNotices.text(fresh) { twitchAccount.shield.view(it, settings.spoilerShield).title }
                            tray.sendNotification(Notification(title, text))
                        }
                        delay(LiveNotices.EVERY_MS)
                    }
                }
            }

            // Stays once there was one, or the notice would go away with the icon.
            var reminding by remember { mutableStateOf(false) }
            if (twitchAccount.shelf.reminders.isNotEmpty()) LaunchedEffect(Unit) { reminding = true }
            if (reminding && java.awt.SystemTray.isSupported()) LaunchedEffect(Unit) {
                while (true) {
                    val due = twitchAccount.dueReminders()
                    if (due.isNotEmpty()) {
                        noticed = null
                        val (title, text) = Reminders.text(due) { twitchAccount.shield.view(it, settings.spoilerShield).title }
                        tray.sendNotification(Notification(title, text))
                    }
                    delay(Reminders.EVERY_MS)
                }
            }

            LaunchedEffect(player, hardware, settings.volume) {
                if (hardware == null) return@LaunchedEffect
                hardware.setPropertyString("volume", settings.volume.toString())
                // All mute and volume are stream-only; never touch system volume.
                hardware.setPropertyBoolean("mute", settings.muted)
            }

            LaunchedEffect(hardware, settings.evenSound) {
                if (hardware?.setPropertyString("af", if (settings.evenSound) EVEN_SOUND else "") == false) System.err.println("[thysttv] Could not change the sound filter")
            }

            LaunchedEffect(twitchAccount.nativePlay) {
                val play = twitchAccount.nativePlay ?: return@LaunchedEffect
                twitchAccount.nativePlay = null
                if (hidden) return@LaunchedEffect
                val several = multi
                val tile = several?.active
                // Chosen from inside a tile, so it goes there.
                if (tile != null && play.live) several.replace(tile, play.item) else openTwitch(play)
            }
            LaunchedEffect(twitchAccount.several) {
                val item = twitchAccount.several ?: return@LaunchedEffect
                twitchAccount.several = null
                if (hidden) return@LaunchedEffect
                openSeveral(item)
            }
            LaunchedEffect(current?.requestId) { if (current != null) leaveMulti() }
            DisposableEffect(Unit) { onDispose { multi?.close() } }
            LaunchedEffect(multi, settings.volume, settings.evenSound, settings.captions, settings.multiMost) {
                multi?.set(settings.volume, settings.evenSound, settings.captions, settings.multiMost)
            }
            // The streams nobody sees or hears are only stopped after a while, so that looking elsewhere for a moment costs nothing.
            LaunchedEffect(multi, windowState.isMinimized) {
                if (windowState.isMinimized) delay(30_000)
                multi?.rest(windowState.isMinimized)
            }
            LaunchedEffect(multi?.tiles?.size) { if (multi?.tiles?.isEmpty() == true) goBack() }

            LaunchedEffect(channelNow) {
                if (twitch?.play?.live == true) channelEvents(twitch.play.item.broadcasterId).collect(channelNow::apply)
            }
            LaunchedEffect(channelNow, channelNow.returns) {
                val item = twitch?.play?.takeIf { it.live }?.item ?: return@LaunchedEffect
                if (channelNow.returns == 0 && item.startedAt != null) return@LaunchedEffect
                channelNow.startedAt = try { TwitchGql().channel(item.login)?.startedAt } catch (_: HelixException) { null }
            }
            LaunchedEffect(channelNow.leaving) {
                val raid = channelNow.leaving ?: return@LaunchedEffect
                channelNow.leaving = null
                // Only for someone watching live right now: nobody who paused or rewound wants to be moved.
                if (settings.followRaids && twitch?.window?.atLive == true && player?.state?.value?.playWhenReady == true && playbackMode != "Chat only")
                    twitchAccount.play(raid.target())
            }
            // Twitch announces a stream a little before its video can be played.
            LaunchedEffect(channelNow.returns) {
                if (channelNow.returns == 0 || twitch == null) return@LaunchedEffect
                delay(10_000)
                if (open?.twitch !== twitch || twitch.waitingForRestart) return@LaunchedEffect
                if (fixtureError != null || player?.state?.value?.isPlaying != true) { twitch.failures = 0; reloadTwitch(fresh = true) }
            }

            LaunchedEffect(sharedProgress, loadedRequestId, playerState?.mediaStatus) {
                sharedOffer = null
                if (sharedProgress == null || twitch == null || player == null || twitch.play.startMillis != null ||
                    loadedRequestId != current?.requestId || playerState?.mediaStatus != MediaStatus.Ready) return@LaunchedEffect
                val length = twitch.duration(player.mediaProperties.value?.durationMillis)
                sharedOffer = sharedProgress.offer(maxOf(positions?.value ?: 0, current.startMillis), length)
            }

            LaunchedEffect(hardware, twitch, loadedRequestId, settings.captions) {
                if (hardware == null || loadedRequestId != current?.requestId) return@LaunchedEffect
                while (true) {
                    val found = showCaptions(hardware, settings.captions)
                    twitch?.captioned = found
                    delay(500)
                }
            }
            // Follow the live position, and keep a video's resume point current in case the PC loses power.
            LaunchedEffect(twitch, loadedRequestId) {
                if (twitch == null || player == null || hardware == null || loadedRequestId != current?.requestId) return@LaunchedEffect
                var ticks = 0
                var healthy = 0
                while (true) {
                    val position = player.currentPositionMillis.value
                    if (twitch.play.live) {
                        if (open?.requestId != loadedRequestId) return@LaunchedEffect
                        twitch.follow(hardware, position)
                        when (twitch.diskFallback(player.state.value.playWhenReady && playbackMode == "Video")) {
                            TwitchMedia.DiskFallback.ReloadLive -> {
                                reloadTwitch(fresh = false)
                                return@LaunchedEffect
                            }
                            TwitchMedia.DiskFallback.WaitForRestart -> {
                                // Don't unpause or jump to live behind the viewer's back.
                                loadedRequestId = -1L
                                player.stopPlayback()
                                fixtureError = tr("Low disk space. Restart playback to return to live with rewind in memory.")
                                return@LaunchedEffect
                            }
                            null -> Unit
                        }
                        // Playing faster than real time can only catch up, never run ahead of live.
                        if (speed > 1f && twitch.window.behindMillis <= maxOf(8_000L, (speed * 4_000).toLong())) {
                            speed = 1f
                            speedControl?.set(1f)
                        }
                    } else if (++ticks % 30 == 0 && player.state.value.isPlaying) saveCheckpoint()
                    // Half a minute of real playback means the last reconnect worked.
                    if (twitch.failures > 0 && player.state.value.isPlaying && ++healthy >= 60) twitch.failures = 0
                    // Another quality starts a live stream at its newest part, so not for someone who went back in it.
                    val adapts = settings.quality == AUTO_QUALITY && !twitch.play.clip && playbackMode == "Video" &&
                        player.state.value.playWhenReady && player.state.value.mediaStatus == MediaStatus.Ready && (!twitch.play.live || twitch.window.atLive)
                    val playing = twitch.quality
                    if (adapts && playing != null && autoQuality.watch(playing, twitch.qualities,
                            loading = hardware.getPropertyString("paused-for-cache") == "yes",
                            end = ((hardware.getPropertyString("demuxer-cache-time")?.toDoubleOrNull() ?: 0.0) * 1_000).toLong())) {
                        println("[thysttv] Auto quality: ${playing.name} to ${autoQuality.pick(twitch.qualities)?.name}")
                        reloadTwitch(fresh = false)
                        return@LaunchedEffect
                    }
                    delay(500)
                }
            }

            // An ad that got through an ad blocking server is left by asking the next one.
            LaunchedEffect(twitch, loadedRequestId, ads) {
                if (twitch?.play?.live != true || twitch.server == null || ads.server.isNotBlank() || loadedRequestId != current?.requestId) return@LaunchedEffect
                while (true) {
                    delay(5_000)
                    if (twitch.window.atLive && player?.state?.value?.playWhenReady == true && twitch.adGotThrough()) {
                        twitch.avoidServer()
                        reloadTwitch(fresh = true)
                        return@LaunchedEffect
                    }
                }
            }

            // A dropped connection or an expired playlist is retried; an ended broadcast says so when reopened.
            val twitchFailed = twitch != null && loadedRequestId == current?.requestId &&
                (playerState?.errorOrNull != null || (twitch.play.live && playerState?.mediaStatus == MediaStatus.Ended))
            LaunchedEffect(twitchFailed, current?.requestId) {
                if (!twitchFailed || twitch == null || twitch.failures >= 5) return@LaunchedEffect
                modeNotice = tr("Reconnecting…")
                delay(1_000L shl twitch.failures)
                twitch.failures++
                if (twitch.failures > 1) twitch.avoidServer()
                reloadTwitch(fresh = true)
            }

            val playbackActive = current != null && loadedRequestId == current.requestId
            val countWatch = playbackActive && playbackMode != "Chat only" && playerState?.isPlaying == true
            /** The one of several streams that is heard, as long as it plays. */
            val heard = multi?.takeIf { !it.paused }?.active?.takeIf { it.shown != null }
            LaunchedEffect(current, countWatch, channelNow.details?.game, heard, heard?.now?.details?.game) {
                while (countWatch || heard != null) {
                    val start = System.nanoTime()
                    watchingItem = heard?.play?.asItem() ?: current?.item
                    watchingTwitch = heard?.let { it.now.current(it.item) } ?: twitch?.play?.let { channelNow.current(it.returnLive ?: it.item) }
                    watchingSince = start
                    // Saved every few minutes, so a crash or power cut loses little and time lands on the right day.
                    try { delay(5 * 60_000L) } finally {
                        if (watchingSince == start) flushWatchTime()
                    }
                }
            }

            val pressMedia by rememberUpdatedState<(MediaButton) -> Unit> { button ->
                when (button) {
                    MediaButton.Play -> if (multi?.paused == true || player?.state?.value?.playWhenReady == false || player?.state?.value?.mediaStatus == MediaStatus.Ended) togglePlayback()
                    MediaButton.Pause, MediaButton.Stop -> if (multi?.paused == false || player?.state?.value?.playWhenReady == true) togglePlayback()
                    MediaButton.Next -> skip(true)
                    MediaButton.Previous -> skip(false)
                }
            }
            val nowPlaying = multi?.active?.let { tile ->
                val item = tile.now.current(tile.item)
                val covered = twitchAccount.shield.view(item, settings.spoilerShield)
                val title = if (covered.title) "" else item.subtitle
                NowPlaying(title.ifBlank { item.title }, if (title.isBlank()) "" else item.title, multi?.paused == false, item.thumbnail.takeUnless { covered.thumbnail }.orEmpty(), false)
            } ?: if (!playbackActive || playbackMode == "Chat only") null else {
                val item = twitch?.play?.let { channelNow.current(it.returnLive ?: it.item) }
                val covered = item?.let { twitchAccount.shield.view(it, settings.spoilerShield) }
                val channel = item?.let { if (it.kind == HelixKind.STREAM || it.kind == HelixKind.CHANNEL) it.title else it.login }.orEmpty()
                val title = when {
                    item == null -> current.item.title
                    covered?.title == true -> ""
                    twitch.play.live || twitch.play.returnLive != null -> item.subtitle
                    else -> item.title
                }
                NowPlaying(title.ifBlank { channel }, if (title.isBlank()) "" else channel, playerState?.playWhenReady == true,
                    item?.thumbnail.takeUnless { covered?.thumbnail == true }.orEmpty(), current.item.isVod || twitch?.rewinds == true)
            }
            LaunchedEffect(nowPlaying, frame) {
                val window = frame as? androidx.compose.ui.awt.ComposeWindow ?: return@LaunchedEffect
                MediaControls.show(window.windowHandle, nowPlaying) { button -> playerScope.launch { pressMedia(button) } }
            }

            val showing = heard != null || current != null && (playbackMode == "Chat only" || playbackMode != "Audio only" && playerState?.playWhenReady == true)
            val working = twitchAccount.downloads.active > 0
            LaunchedEffect(showing, working) { StayAwake.request(screen = showing, computer = working) }

            LaunchedEffect(sleepDeadline, current?.requestId, multi) {
                if (sleepDeadline == 0L || current == null && multi == null) {
                    sleepLabel = null
                    return@LaunchedEffect
                }
                while (true) {
                    val left = (sleepDeadline - System.nanoTime()).coerceAtLeast(0L)
                    if (left == 0L) break
                    sleepLabel = timeLabel((left + 999_999_999L) / 1_000_000L)
                    delay(1_000)
                }
                resumeAfterChat = false
                player?.pause()
                multi?.pause(true)
                saveCheckpoint()
                sleepDeadline = 0
                sleepLabel = null
            }

            LaunchedEffect(player, current) {
                if (player == null) return@LaunchedEffect
                loadedRequestId = -1L
                fixtureError = null
                diagnostics = ""
                modeNotice = null
                playbackMode = "Video"
                resumeAfterChat = false
                try {
                    // Exactly one player; close the preceding playback session before loading.
                    twitch?.disk = null
                    if (player.state.value.mediaStatus != MediaStatus.Idle) player.stopPlayback()
                    if (current != null) {
                        if (current.local != null) checkNotNull(hardware) { "Local file isolation is unavailable." }
                        hardware?.let { configureMediaSource(it, bundled = current.local == null) }
                        hardware?.let { handle ->
                            val keep = twitch?.rewindKeep(settings.rewindKeep) ?: RewindKeep.Memory
                            configureNetworkPlayback(handle, twitch?.play, keep).let { twitch?.disk = it }
                        }
                        hardware?.setPropertyString("loop-file", if (current.item.isVod || current.dvr != null || twitch != null) "no" else "inf")
                        hardware?.setPropertyString("vid", "auto")
                        speedControl?.set(1f)
                        speed = 1f
                        if (current.dvr != null && current.replay == null && !current.dvr.status().ready) {
                            modeNotice = "Waiting for local live segments…"
                            val ready = withTimeoutOrNull(45_000L) {
                                while (!current.dvr.status().ready) delay(300)
                                true
                            } == true
                            if (!ready) {
                                fixtureError = "No playable live window was captured. Check the local playlist and its segments."
                                modeNotice = null
                                return@LaunchedEffect
                            }
                            modeNotice = null
                        }
                        val source = twitch?.source(settings.quality, autoQuality) ?: current.local?.uri ?: current.replay?.uri ?: current.dvr?.liveUri ?: withContext(Dispatchers.IO) {
                            fixture.uriFor(current.item.playlistName)
                        }
                        twitch?.opened(current.startMillis)
                        autoQuality.opened()
                        player.playUri(source, startPositionMillis = current.startMillis)
                        loadedRequestId = current.requestId
                        twitch?.notice?.let { modeNotice = it }
                        hardware?.let { twitch?.look(it, current.startMillis) }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    fixtureError = when {
                        e is PlaybackUnavailable || e is HelixException -> e.message
                        twitch != null -> tr("Twitch playback couldn’t start. Try again.")
                        current?.dvr != null -> "Couldn’t play the local HLS feed."
                        current?.local != null -> tr("Can't play this video. Check the file or try another format.")
                        else -> e.message ?: "Could not load local fixture"
                    }
                }
            }

            LaunchedEffect(current, player, loadedRequestId) {
                if (hardware == null || current == null || loadedRequestId != current.requestId) return@LaunchedEffect
                var observedAdvance = false
                decoderWatch.opened()
                while (true) {
                    val decoder = hardware.getPropertyString("hwdec-current")
                    if (decoderWatch.lost(onGraphicsCard(decoder))) {
                        println("[thysttv] The graphics card's decoder starts again")
                        restartDecoder(hardware)
                    }
                    val drops = hardware.getPropertyLongOrNull("frame-drop-count")
                    val position = player.currentPositionMillis.value
                    diagnostics = buildList {
                        if (!decoder.isNullOrBlank() && decoder != "no") add(decoder)
                        else if (decoder == "no") add(tr("software decode"))
                        else if (position > 0) add(tr("decode unknown"))
                        if (drops != null) add(tr("{0} dropped", drops))
                    }.joinToString(" · ")
                    if (!observedAdvance && position >= current.startMillis + 1_000) {
                        observedAdvance = true
                        println("[thysttv] ${current.item.id} advanced to ${position}ms; ${diagnostics.ifEmpty { "decode unknown" }}")
                    }
                    delay(1_000)
                }
            }

            // Window keeps the first handlers it is given, so reach the current ones through state. Otherwise
            // shortcuts and the close button would still see the app as it was before anything was opened.
            val closeApp by rememberUpdatedState {
                otherCopy.close()
                saveCheckpoint()
                flushWatchTime()
                runBlocking { withTimeoutOrNull(2_000) { sharedProgress?.settle() } }
                exitApplication()
            }
            val watching = current != null || multi != null
            val dialogOpen = activeDialog != null || shellView != ShellView.Browse && !watching || updates.showing || restoring != null || twitchAccount.downloading != null || twitchAccount.showDownloads || confirmClose || addingStream || showingGroups || savingGroupMembers != null || groupLauncher.pickingLive != null
            val handleKey by rememberUpdatedState<(KeyEvent) -> Boolean> { event ->
                if (event.type != KeyEventType.KeyDown || event.isAltPressed || event.isMetaPressed ||
                    event.isShiftPressed || dialogOpen || pickingFile || pickingChat || pickingFeed || pickingFolder || fileError || chatFileError || feedError) false
                else if (event.isCtrlPressed) {
                    if (event.key == Key.O) { pickingFile = true; true } else false
                } else {
                    val shortcut = when (event.key) {
                        Key.Spacebar -> Shortcut.Play
                        Key.F11 -> Shortcut.Full
                        else -> settings.keys.of(event.key.nativeKeyCode)
                    }
                    if (shortcut != null) when (shortcut) {
                        Shortcut.Mute -> if (watching) { toggleMute(); multi != null || player != null } else false
                        Shortcut.Mini -> if (watching) { mini = !mini; true } else false
                        Shortcut.Pin -> if (!isFull) { togglePin(); true } else false
                        Shortcut.Full -> if (watching) { toggleFullscreen(); true } else false
                        Shortcut.Play -> if (watching && playbackMode != "Chat only") { togglePlayback(); true } else false
                        Shortcut.Back -> skip(false)
                        Shortcut.Forward -> skip(true)
                        Shortcut.Chat -> if (watching && playbackMode != "Chat only") { chatKeys++; true } else false
                        Shortcut.Picture -> if (watching) { takePicture(); true } else false
                    } else when (event.key) {
                        Key.One, Key.Two, Key.Three, Key.Four -> multi?.let { several ->
                            several.tiles.getOrNull(listOf(Key.One, Key.Two, Key.Three, Key.Four).indexOf(event.key))?.let { several.solo(it); true }
                        } ?: false
                        Key.DirectionUp, Key.DirectionDown -> if (watching && playbackMode != "Chat only") {
                            val change = if (event.key == Key.DirectionUp) 5 else -5
                            saveSettings(settings.withVolume(settings.volume + change))
                            true
                        } else false
                        Key.Escape -> when {
                            isFull || mini -> { toggleFullscreen(); true }
                            watching -> { goBack(); true }
                            else -> false
                        }
                        else -> false
                    }
                }
            }

            if ((settings.liveNotices || settings.keepRunning || hidden || reminding) && java.awt.SystemTray.isSupported()) {
                Tray(AppIcon, tray, "ThystTV", onAction = {
                    showWindow()
                    noticed?.let { twitchAccount.play(it) }
                    noticed = null
                }) {
                    val live = twitchAccount.shelf.favoritesFirst(twitchAccount.followedNow).filter { TwitchPlay.from(it) != null }.take(TRAY_CHANNELS)
                    if (live.isNotEmpty()) {
                        Item(tr("Live now"), enabled = false) {}
                        for (channel in live) Item(listOf(channel.title, channel.gameName).filter { it.isNotBlank() }.joinToString(" · ").take(70)) {
                            showWindow()
                            noticed = null
                            twitchAccount.play(channel)
                        }
                        Separator()
                    }
                    Item(tr("Open ThystTV")) { showWindow() }
                    Item(tr("Close ThystTV")) {
                        // Only the window can ask.
                        if (twitchAccount.downloads.recording) { showWindow(); confirmClose = true } else closeApp()
                    }
                }
                // The browser and the notices look by themselves.
                if (!settings.liveNotices && (hidden || watching)) LaunchedEffect(Unit) { twitchAccount.keepFollowing {} }
                LaunchedEffect(Unit) {
                    // Compose only tells about a double click.
                    val opens = object : java.awt.event.MouseAdapter() {
                        override fun mouseClicked(e: java.awt.event.MouseEvent) { if (e.button == java.awt.event.MouseEvent.BUTTON1) showWindow() }
                    }
                    java.awt.SystemTray.getSystemTray().trayIcons.forEach { it.addMouseListener(opens) }
                }
            }
            val closeWindow by rememberUpdatedState {
                if (settings.keepRunning && java.awt.SystemTray.isSupported()) hideWindow()
                else if (twitchAccount.downloads.recording) confirmClose = true else closeApp()
            }
            val onTop = windowAlwaysOnTop(mini, isFull, settings.miniOnTop, pinned)
            if (!hidden) CompositionLocalProvider(LocalWindowExceptionHandlerFactory provides errors.windows) { Window(
                onCloseRequest = { closeWindow() }, state = windowState,
                title = "ThystTV Desktop • Windows preview", icon = AppIcon, alwaysOnTop = onTop,
                onPreviewKeyEvent = { if (it.key == Key.Tab && it.type == KeyEventType.KeyDown) tabs++; false },
                // Bubble shortcuts after buttons, sliders and text fields have handled the key.
                onKeyEvent = { handleKey(it) }
            ) {
                SideEffect {
                    window.minimumSize = if (mini) java.awt.Dimension(260, 180) else java.awt.Dimension(WindowPlace.MIN_WIDTH, WindowPlace.MIN_HEIGHT)
                    frame = window
                }
                DisposableEffect(window) { onDispose { if (frame === window) frame = null } }
                val inFront = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
                LaunchedEffect(inFront) { if (inFront) twitchAccount.returned() }
                // Windows changes size, place and kind one after the other, so only what stays for a moment counts.
                LaunchedEffect(window) {
                    snapshotFlow { Triple(windowState.size, windowState.position, windowState.placement == WindowPlacement.Floating && !windowState.isMinimized && !wantFull && !mini) }
                        .collectLatest { (size, at, normal) -> if (normal) { delay(400); usual = size to at } }
                }
                LaunchedEffect(window) {
                    snapshotFlow {
                        if (wantFull || mini || windowState.isMinimized) null
                        else usual?.let { (size, at) -> placeOf(size, at, windowState.placement == WindowPlacement.Maximized) }
                    }.collectLatest { place ->
                        if (place == null) return@collectLatest
                        delay(600)
                        withContext(Dispatchers.IO) { if (place != placeStore.load()) placeStore.save(place) }
                    }
                }
                LaunchedEffect(window) { if (raise) { raise = false; window.toFront() } }
                LaunchedEffect(wantFull) {
                    if (wantFull) fullscreenWindow.enter(window.windowHandle) else fullscreenWindow.leave(window.windowHandle)
                }
                LaunchedEffect(mini) {
                    if (mini) {
                        val maximized = windowState.placement == WindowPlacement.Maximized || (isFull && fullscreenWindow.wasMaximized)
                        // Known at once, because the mini player can be left again during the delays below.
                        beforeMini = null to maximized
                        if (isFull) {
                            wantFull = false
                            if (FullscreenWindow.supported) fullscreenWindow.leave(window.windowHandle, maximize = false)
                            else windowState.placement = WindowPlacement.Floating
                            delay(250)
                        }
                        if (windowState.placement == WindowPlacement.Maximized) { windowState.placement = WindowPlacement.Floating; delay(150) }
                        beforeMini = window.bounds to maximized
                        window.bounds = miniBounds(window, twitch?.let { player?.mediaProperties?.value }?.let { (it.videoWidth ?: 0) to (it.videoHeight ?: 0) },
                            chat = settings.miniChat && (multi != null || twitch != null || importedChat != null))
                    } else beforeMini?.let { (bounds, maximized) ->
                        beforeMini = null
                        bounds?.let { window.bounds = it }
                        if (maximized) { delay(60); windowState.placement = WindowPlacement.Maximized }
                    }
                }
                suspend fun openLocal(path: Path, savedChat: Path? = null) {
                    val before = open?.requestId
                    val file = withContext(Dispatchers.IO) { LocalVideo.open(path) }
                    // The video still plays when its chat file was moved or damaged.
                    val chat = savedChat?.let { runInterruptible(Dispatchers.IO) { runCatching { ImportedChatReplay.open(it, images = true) }.getOrNull() } }
                    if (open?.requestId != before) return
                    saveCheckpoint()
                    flushWatchTime()
                    val resume = localResume.positionFor(file)
                    sleepDeadline = 0
                    twitchAccount.stopWatching()
                    playerSlot.acquire()
                    open = OpenPlayback(file.asItem(), resume, nextRequestId++, file, chat = chat)
                }
                LaunchedEffect(openingDownload) {
                    val download = openingDownload ?: return@LaunchedEffect
                    try {
                        openLocal(download.file ?: return@LaunchedEffect, download.chatFile)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        fileError = true
                    } finally {
                        openingDownload = null
                    }
                }
                LaunchedEffect(pickingFolder) {
                    if (!pickingFolder) return@LaunchedEffect
                    try {
                        val folder = chooseDownloadFolder(downloadFolder(settings))
                        if (folder != null) saveSettings(settings.copy(downloadFolder = folder.toString()))
                    } finally {
                        pickingFolder = false
                    }
                }
                LaunchedEffect(Unit) { updates.afterStart() }
                LaunchedEffect(settings.updateCheck) {
                    if (!settings.updateCheck) return@LaunchedEffect
                    delay(5_000)
                    updates.checkWeekly()
                }
                LaunchedEffect(savingBackup) {
                    if (!savingBackup) return@LaunchedEffect
                    try {
                        saveCheckpoint()
                        flushWatchTime()
                        val target = chooseBackupTarget() ?: return@LaunchedEffect
                        backupResult = if (withContext(Dispatchers.IO) { Backup().save(target) }) tr("Saved {0}", target.fileName) else tr("Couldn’t save the backup there. Choose another folder.")
                    } finally {
                        savingBackup = false
                    }
                }
                LaunchedEffect(pickingBackup) {
                    if (!pickingBackup) return@LaunchedEffect
                    try {
                        restoring = chooseBackup()
                    } finally {
                        pickingBackup = false
                    }
                }
                LaunchedEffect(pickingFile) {
                    if (!pickingFile) return@LaunchedEffect
                    try {
                        openLocal(chooseLocalVideo() ?: return@LaunchedEffect)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        fileError = true
                    } finally {
                        pickingFile = false
                    }
                }
                LaunchedEffect(pickingFeed) {
                    if (!pickingFeed) return@LaunchedEffect
                    var prepared: AuthorizedHlsDvr? = null
                    try {
                        val request = open?.requestId
                        val path = chooseLocalPlaylist() ?: return@LaunchedEffect
                        withContext(Dispatchers.IO) { prepared = AuthorizedHlsDvr.open(path) }
                        val feed = prepared ?: return@LaunchedEffect
                        if (open?.requestId != request) return@LaunchedEffect
                        saveCheckpoint()
                        flushWatchTime()
                        sleepDeadline = 0
                        twitchAccount.stopWatching()
                        playerSlot.acquire()
                        open = OpenPlayback(localFeedItem(), 0, nextRequestId++, dvr = feed)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        feedError = true
                    } finally {
                        if (prepared != null && open?.dvr !== prepared) runCatching { prepared?.close() }
                        pickingFeed = false
                    }
                }
                LaunchedEffect(pickingChat) {
                    if (!pickingChat) return@LaunchedEffect
                    try {
                        val key = current?.local?.resumeKey ?: return@LaunchedEffect
                        val path = chooseLocalChat() ?: return@LaunchedEffect
                        val replay = runInterruptible(Dispatchers.IO) { ImportedChatReplay.open(path) }
                        if (open?.local?.resumeKey == key) {
                            enableRoom = false
                            importedChat = replay
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        chatFileError = true
                    } finally {
                        pickingChat = false
                    }
                }
                val avatars = remember { Avatars(playerScope) }
                ThystTheme(settings.theme) { CompositionLocalProvider(LocalAvatars provides avatars) {
                    TitleBar(window, if (!watching) LocalLook.current else LocalLook.current.forVideo)
                    Box(Modifier.fillMaxSize().measureFirstVisiblePaint(
                        isShowing = { window.isShowing },
                        onBenchmarkClose = { exitApplication() },
                    )) {
                        if (fileError) AlertDialog(
                            onDismissRequest = { fileError = false },
                            title = { Text(tr("Couldn’t open that file")) },
                            text = { Text(tr("Select a readable local MP4, M4V, MOV, MKV, WebM, AVI or TS video. Playlists and shortcuts aren’t supported.")) },
                            confirmButton = { TextButton({ fileError = false }) { Text("OK") } },
                        )
                        if (feedError) AlertDialog(
                            onDismissRequest = { feedError = false },
                            title = { Text("Couldn’t open local live feed") },
                            text = { Text("Choose a local unencrypted MPEG-TS media playlist, with its segments in the same folder.") },
                            confirmButton = { TextButton({ feedError = false }) { Text("OK") } },
                        )
                        if (chatFileError) AlertDialog(
                            onDismissRequest = { chatFileError = false },
                            title = { Text(tr("Couldn’t load chat replay")) },
                            text = { Text(tr("Select a readable Android ThystTV chat export or a supported local chat JSON file.")) },
                            confirmButton = { TextButton({ chatFileError = false }) { Text("OK") } },
                        )
                        val several = multi
                        fun switchMiniChat() {
                            val more = if (settings.miniChat) -MINI_CHAT else MINI_CHAT
                            val now = window.bounds
                            val top = window.graphicsConfiguration.bounds.y
                            saveSettings(settings.copy(miniChat = !settings.miniChat))
                            // The lower edge stays where it is, as long as the screen is high enough.
                            window.setBounds(now.x, maxOf(top, now.y - more), now.width, (now.height + more).coerceAtLeast(window.minimumSize.height))
                        }
                        if (current == null && several != null) CompositionLocalProvider(LocalLook provides LocalLook.current.forVideo) {
                            MultiPage(several, twitchAccount, settings, { saveSettings(it) }, addingStream, { addingStream = it },
                                onOnly = { openTwitch(it.play) },
                                onPage = { goBack(); twitchAccount.drill(TwitchSection.Videos, it) },
                                onTwitchChat = { twitchChat.show(it.login) }, onPicture = { takePicture() },
                                openTeam = { name, label -> goBack(); twitchAccount.openTeam(name, label) },
                                onBack = { goBack() }, onFullscreen = { toggleFullscreen() }, onMute = { toggleMute() }, onUnmute = { unmute() },
                                onMini = { mini = !mini }, onMiniChat = { switchMiniChat() },
                                alwaysOnTop = onTop, onAlwaysOnTop = { togglePin() },
                                onSleepTimer = { sleepDeadline = if (it == 0) 0 else System.nanoTime() + it * 60_000_000_000L }, sleepLabel = sleepLabel,
                                fullscreen = isFull, mini = mini, tabs = tabs, chatKeys = chatKeys, layouts = chatLayoutStore,
                                onSaveGroup = if (!multiGroups.full) ({
                                    savingGroupMembers = several.tiles.mapNotNull { MultiGroupMember.of(it.now.current(it.item)) }
                                }) else null)
                        } else if (current == null) {
                            browseState.SaveableStateProvider("library") {
                                LibraryUi(
                                    items = DemoLibrary.items,
                                    bookmarks = library.bookmarks,
                                    resumePositions = DemoLibrary.items.associate { it.id to library.resumeFor(it) },
                                    onOpen = { item, resume ->
                                        playerSlot.acquire()
                                        open = OpenPlayback(item, if (resume) library.resumeFor(item) else 0, nextRequestId++)
                                    },
                                    onBookmark = { saveState(library.toggleBookmark(it)) },
                                    spoilerShield = settings.spoilerShield,
                                    onSettings = { if (twitchAccount.showingTwitch) shellView = ShellView.Settings else activeDialog = LibraryDialog.Settings },
                                    onStats = { if (twitchAccount.showingTwitch) shellView = ShellView.Stats else activeDialog = LibraryDialog.Stats },
                                    onTwitch = { activeDialog = LibraryDialog.Twitch },
                                    twitchAccount = twitchAccount,
                                    settings = settings,
                                    onOpenFile = { pickingFile = true },
                                    onOpenFeed = { pickingFeed = true },
                                    onChangeSettings = { saveSettings(it) },
                                    activeShellView = shellView,
                                    onSelectShellView = {
                                        shellView = it
                                        if (it != ShellView.Settings) backupResult = null
                                    },
                                    alwaysOnTop = onTop,
                                    onAlwaysOnTop = { togglePin() },
                                    multiGroups = multiGroups,
                                    groupLauncher = groupLauncher,
                                    onOpenGroups = {
                                        groupLauncher.cancel()
                                        groupLauncher.clearNotice()
                                        showingGroups = true
                                    },
                                    shellViewContent = { destination ->
                                        when (destination) {
                                            ShellView.Settings -> DesktopSettingsView(settings, { saveSettings(it) }, ads = { AdBlockSection(ads, ::saveAds) { settingProxy = true } }) {
                                                BackupSection(backupResult, onSave = { savingBackup = true }, onRestore = { pickingBackup = true })
                                                TwitchChatSection(twitchChat)
                                                UpdateSection(updates)
                                            }
                                            ShellView.Stats -> WatchStatsView(stats, twitchLog, onClear = {
                                                flushWatchTime()
                                                stats = WatchStats()
                                                twitchLog = TwitchWatchLog()
                                                if (!statsStore.save(stats) || !twitchLogStore.save(twitchLog)) System.err.println("[thysttv] Could not clear watch time")
                                            })
                                            ShellView.Downloads -> DownloadsView(
                                                twitchAccount.downloads, twitchAccount.shield, settings,
                                                onPlay = { shellView = ShellView.Browse; openingDownload = it },
                                                onFolder = { pickingFolder = true },
                                                always = twitchAccount.shelf.recorded, onAlways = twitchAccount::toggleRecorded,
                                            )
                                            ShellView.Browse -> Unit
                                        }
                                    },
                                )
                            }
                        } else {
                            val error = playerSlot.result?.exceptionOrNull()?.let { tr("Player unavailable: {0}", it.message ?: it.javaClass.simpleName) }
                                ?: fixtureError ?: playerState?.errorOrNull?.let {
                                    if (twitch != null) (if (twitch.failures < 5) null else tr("Playback stopped. Use Restart to try again."))
                                    else if (current.local != null) tr("Can't play this video. Check the file or try another format.")
                                    else tr("Playback error: {0}", it.message)
                                }
                            val active = loadedRequestId == current.requestId
                            val vod = current.item.isVod
                            val local = current.local
                            val properties = if ((local != null || twitch != null) && active) player?.mediaProperties?.collectAsState()?.value else null
                            val duration = twitch?.duration(properties?.durationMillis)
                                ?: properties?.durationMillis?.takeIf { it > 0 } ?: current.item.durationMillis
                            val spoilers = twitch?.let { twitchAccount.shield.view(channelNow.current(it.play.item), settings.spoilerShield) }
                            val shielded = spoilers?.title ?: settings.spoilerShield
                            val shownTitle = if (twitch != null && shielded) "@${twitch.play.item.login}" else current.item.title
                            val width = properties?.videoWidth ?: 0
                            val height = properties?.videoHeight ?: 0
                            val aspect = if (width > 0 && height > 0) width.toFloat() / height else 16f / 9f
                            val status = error ?: modeNotice ?: if (!active) tr("Preparing {0}", shownTitle) else
                                (listOf(shownTitle) + (if (twitch?.play?.live == true && !shielded) channelNow.current(twitch.play.item).let {
                                    listOfNotNull(it.subtitle.ifBlank { null }, it.viewers?.let { n -> tr("{0} viewers", counted(n)) },
                                        uptime(it.startedAt)?.let { time -> tr("live for {0}", time) })
                                } else emptyList()) + listOfNotNull(diagnostics.ifEmpty { null })).joinToString(" · ")
                            // Read fast-moving progress in the player subtree, not while browsing.
                            val position = if (vod && !shielded && active && playbackMode != "Chat only") {
                                positions?.collectAsState()?.value ?: 0L
                            } else 0L
                            var savedChatLayout by remember(current.item.channel) {
                                mutableStateOf(chatLayoutStore.load(current.item.channel))
                            }
                            val replay = importedChat
                            // Only recorded chat can be looked through. What a clip shows is over before a search would be.
                            val search = when {
                                twitch != null -> if (twitch.play.live || twitch.play.clip) null else remember(twitch) {
                                    val gql = TwitchGql()
                                    ChatSearch { offset, cursor -> gql.comments(twitch.play.item.id, offset, cursor) }
                                }
                                else -> replay?.search
                            }
                            // Kept by video, because the player starts over for another quality.
                            val highlights = when {
                                twitch != null -> if (twitch.play.live || twitch.play.clip) null else twitch.play.item.id.let { id -> highlighted.getOrPut(id) {
                                    val gql = TwitchGql()
                                    // Only the id, or the closed player with all its pictures would be kept as well.
                                    ChatHighlights(pages = { offsets -> gql.commentPages(id, offsets) })
                                } }
                                else -> remember(replay) { replay?.highlights }
                            }
                            if (highlights != null && active && duration > 0 && !shielded) LaunchedEffect(highlights, highlights.asked, duration / 600_000) {
                                // The recording of a stream that goes on gets longer.
                                if (highlights.asked > 0) highlights.load(duration)
                            }
                            var searching by remember(search) { mutableStateOf(false) }
                            val playerChat: (@Composable (Modifier) -> Unit)? = when {
                                search != null && searching && active -> { modifier ->
                                    ChatSearchPanel(search, duration, positions, shielded, { seekVideo(it) }, modifier)
                                }
                                twitch != null -> { modifier ->
                                    NativeTwitchChat(twitch.play, twitchAccount.session,
                                        positions?.takeIf { active }, settings.copy(spoilerShield = shielded), modifier,
                                        channelNow, liveWindow = twitch.window.takeIf { twitch.play.live && active },
                                        onTwitchChat = { twitchChat.show(twitch.play.item.login) }) { twitchAccount.play(it.target()) }
                                }
                                replay != null -> { modifier ->
                                    ImportedChatReplayPanel(replay,
                                        player?.currentPositionMillis?.takeIf { active }, settings, modifier)
                                }
                                localSession != null && liveRoom != null -> { modifier ->
                                    TwitchChatPanel(localSession, liveRoom.broadcasterId, liveRoom.login,
                                        { twitchAccount.chatRoom = null }, modifier, settings, compact = true)
                                }
                                else -> null
                            }
                            val currentTwitchItem = twitch?.let { channelNow.current(it.play.returnLive ?: it.play.item) }
                            val playerChannelName = currentTwitchItem?.let {
                                if (it.kind == HelixKind.STREAM || it.kind == HelixKind.CHANNEL) it.title else it.login
                            }?.takeIf { it.isNotBlank() }
                            val playerMediaTitle = when {
                                twitch == null -> null
                                shielded -> tr("Title hidden")
                                twitch.play.live -> currentTwitchItem?.subtitle?.ifBlank { null }
                                else -> current.item.title
                            }
                            val playerMediaMeta = when {
                                twitch == null || shielded -> null
                                twitch.play.live -> currentTwitchItem?.let {
                                    listOfNotNull(
                                        it.viewers?.let { n -> tr("{0} viewers", counted(n)) },
                                        uptime(it.startedAt)?.let { time -> tr("live for {0}", time) },
                                    ).joinToString(" · ")
                                }?.ifBlank { null }
                                else -> listOfNotNull(
                                    currentTwitchItem?.gameName?.ifBlank { null },
                                    duration.takeIf { it > 0 }?.let(::timeLabel),
                                ).joinToString(" · ").ifBlank { null }
                            }
                            var liveRewound by remember(twitch) { mutableStateOf(false) }
                            var lastRewindBehind by remember(twitch) { mutableLongStateOf(0L) }
                            if (twitch?.play?.live == true && active) {
                                LaunchedEffect(twitch.window) {
                                    val w = twitch.window
                                    if (w.valid) {
                                        liveRewound = w.rewound(liveRewound)
                                        if (liveRewound) lastRewindBehind = w.behindMillis
                                    }
                                }
                            } else {
                                liveRewound = false
                            }
                            var showInfo by remember(twitch) { mutableStateOf(false) }
                            if (showInfo && currentTwitchItem != null) ChannelInfoDialog(
                                currentTwitchItem, playerChannelName ?: currentTwitchItem.login, playerMediaTitle, playerMediaMeta, twitchAccount::channelInfo,
                                openTeam = { name, label -> showInfo = false; goBack(); twitchAccount.openTeam(name, label) },
                                onPage = { showInfo = false; goBack(); twitchAccount.drill(TwitchSection.Videos, currentTwitchItem) },
                            ) { showInfo = false }
                            CompositionLocalProvider(LocalLook provides LocalLook.current.forVideo,
                                LocalChatSearch provides search?.let { ChatSearchSwitch(searching) { searching = !searching } }) { SpikeUi(
                                status = status, playing = active && playerState?.playWhenReady == true,
                                muted = settings.muted, fullscreen = isFull,
                                onPlayPause = { togglePlayback() },
                                onMute = { toggleMute() }, onFullscreen = { toggleFullscreen() }, onRestart = { restart() },
                                onBack = { goBack() },
                                positionMillis = position, durationMillis = duration,
                                onSeek = if (vod && active && playbackMode != "Chat only") ({ seekVideo(it) }) else null,
                                spoilerShield = shielded,
                                onToggleSpoilers = if (vod) ({
                                    if (twitch != null && spoilers?.covered == true) twitchAccount.shield.toggleReveal(twitch.play.item)
                                    else saveSettings(settings.copy(spoilerShield = !settings.spoilerShield))
                                }) else null,
                                speed = speed,
                                onSpeed = if ((vod || twitch?.window?.atLive == false) && active && speedControl != null) ({
                                    speed = it
                                    speedControl.set(it)
                                }) else null,
                                rewind = twitch?.takeIf { it.rewinds }?.let { media -> { LiveRewind(media) { seekTwitchLive(it) } } },
                                localFile = local != null || activeDvr != null || twitch != null, videoAspect = aspect,
                                sourceName = if (twitch != null) (if (twitch.play.live) "LIVE" else "VOD") else null,
                                channelName = playerChannelName,
                                mediaTitle = playerMediaTitle,
                                mediaMeta = playerMediaMeta,
                                channelLogin = currentTwitchItem?.login.orEmpty(),
                                onInfo = if (currentTwitchItem?.broadcasterId.isNullOrBlank()) null else ({ showInfo = true }),
                                backdrop = twitch?.takeUnless { spoilers?.thumbnail == true }?.let { rememberPicture(it.play.item.thumbnail) },
                                isLive = twitch?.play?.live == true,
                                headerActions = twitch?.let { media -> {
                                    val hideMoment = spoilers?.hidden ?: settings.spoilerShield
                                    fun handoffClock() = recordingHandoffClock(
                                        current.startMillis, loadedRequestId == current.requestId,
                                        player?.state?.value?.mediaStatus == MediaStatus.Ready, positions?.value,
                                    )
                                    PlayerHeaderActions(
                                        account = twitchAccount,
                                        play = media.play,
                                        settings = settings,
                                        onPage = {
                                            goBack()
                                            twitchAccount.drill(TwitchSection.Videos, media.play.returnLive ?: media.play.item)
                                        },
                                        onTwitchChat = { twitchChat.show(media.play.item.login) },
                                        onWatchBack = if (media.play.live) (watch@{ back ->
                                            // What the player still has needs no recording, and is there at once.
                                            if (back != null && media.window.availableMillis >= back) {
                                                seekTwitchLive(media.window.target(back))
                                                return@watch
                                            }
                                            playerScope.launch {
                                                val found = try {
                                                    twitchAccount.playRecording(media.play.item, back) { open?.twitch === media }
                                                } catch (e: CancellationException) {
                                                    throw e
                                                } catch (e: Exception) {
                                                    if (open?.twitch === media) modeNotice =
                                                        if (e is HelixException || e is PlaybackUnavailable) e.message else tr("Couldn’t open the recording.")
                                                    return@launch
                                                }
                                                if (!found && open?.twitch === media) modeNotice =
                                                    if (back == null) tr("This broadcast isn’t being recorded.") else tr("That much hasn’t been loaded yet, and this broadcast isn’t being recorded.")
                                            }
                                        }) else null,
                                        onGoLive = media.play.returnLive?.let { live -> { twitchAccount.play(live) } },
                                        onPicture = { takePicture() },
                                        // Under the Spoiler Shield it would give away how far the video goes.
                                        position = { positions?.value?.takeIf { active && !hideMoment } },
                                        onSeveral = if (media.play.live) ({ openSeveral(channelNow.current(media.play.item)) }) else null,
                                        onTwitchPlayer = if (twitchAccount.session != null && TwitchWatchTarget.from(media.play.item) != null) ({
                                            media.play.watchSelection(handoffClock(), hideMoment)?.let { selection ->
                                                goBack()
                                                twitchAccount.watch(selection)
                                            }
                                        }) else null,
                                        onTwitchWebsite = TwitchEmbedTarget.from(media.play.item)?.let { target -> {
                                            val start = media.play.handoffPosition(handoffClock(), hideMoment)
                                            playerScope.launch {
                                                val opened = twitchWebsite.openBrowser(target, start)
                                                if (open?.requestId == current.requestId) {
                                                    if (opened) goBack() else modeNotice = tr("Couldn’t open Twitch in the browser.")
                                                }
                                            }
                                        } },
                                        sharedMillis = sharedOffer?.position,
                                        onShared = {
                                            val offer = sharedOffer
                                            sharedOffer = null
                                            if (offer?.usable(positions?.value ?: 0, duration) == true) seekVideo(offer.position)
                                        },
                                    )
                                } },
                                settingsMenu = twitch?.let { media -> { dismiss ->
                                    TwitchSettingsMenuItems(
                                        media = media,
                                        onQuality = { saveSettings(settings.copy(quality = it)); reloadTwitch(fresh = false) },
                                        chapters = if (shielded) emptyList() else media.chapters,
                                        onChapter = { seekVideo(it) },
                                        evenSound = settings.evenSound,
                                        onEvenSound = { saveSettings(settings.copy(evenSound = !settings.evenSound)) },
                                        captions = settings.captions,
                                        onCaptions = { saveSettings(settings.copy(captions = !settings.captions)) },
                                        chosen = settings.quality,
                                        ads = ads,
                                        onBlockAds = { saveAds(ads.withBlocking(it)) },
                                        dismiss = dismiss,
                                    )
                                } },
                                chatFooterText = when {
                                    twitch != null && !twitch.play.live && !shielded && duration > 0 -> tr("Synced to {0}", timeLabel(position))
                                    liveRewound -> {
                                        val seconds = lastRewindBehind / 1000
                                        tr("Synced to {0}", "−${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}")
                                    }
                                    else -> null
                                },
                                chapters = if (twitch != null && !shielded) twitch.chapters.map { it.title to it.positionMillis } else emptyList(),
                                onChapter = if (twitch != null) ({ seekVideo(it) }) else null,
                                seekPreviews = twitch?.seekPreviews(spoilers),
                                highlights = highlights,
                                fit = settings.pictureFit, onFit = { saveSettings(settings.copy(pictureFit = it)) },
                                zoom = zoom, onZoom = { zoom = it },
                                chatShade = settings.chatShade / 100f, chatFades = settings.chatFades,
                                onDvrRewind = if (activeDvr != null && current.replay == null && !rewinding && active)
                                    ({ rewindLocalFeed() }) else null,
                                onDvrLive = if (activeDvr != null && current.replay != null)
                                    ({ returnToLocalLive() }) else null,
                                liveChatTitle = if (twitch != null) (if (twitch.play.live && !liveRewound) tr("Live chat") else tr("Chat replay"))
                                    else if (importedChat != null) tr("Chat replay")
                                    else selectedRoom?.let { "Live · ${it.login}" },
                                onEnableLiveChat = if (selectedRoom != null && !enableRoom && importedChat == null)
                                    ({ enableRoom = true }) else null,
                                onImportChat = if (local != null) ({ pickingChat = true }) else null,
                                onRemoveImportedChat = if (importedChat != null) ({ importedChat = null }) else null,
                                liveChat = playerChat,
                                sourceLabel = when {
                                    playbackMode != "Video" -> tr(playbackMode)
                                    twitch != null -> twitch.quality?.name?.let { tr(it).let { name -> if (settings.quality == AUTO_QUALITY && !twitch.play.clip) tr("Auto · {0}", name) else name } } ?: "Twitch"
                                    activeDvr != null -> if (current.replay == null) "Live buffer" else "Buffered replay"
                                    local != null -> if (width > 0 && height > 0) "${width}×$height" else "Local video"
                                    vod -> "1080p30   HLS"
                                    else -> "1080p60   HLS"
                                },
                                volume = settings.volume, onVolume = { saveSettings(settings.withVolume(it)) },
                                initialChatMode = settings.chatMode.name,
                                // Off says that chat starts hidden, which stays so when it is shown once.
                                onChatBackground = { if (settings.chatMode != ChatMode.Off) saveSettings(settings.copy(chatMode = ChatMode.valueOf(it))) },
                                chatAppearance = { background, onBackground ->
                                    val writes = twitchAccount.session?.scopes?.contains(CHAT_WRITE_SCOPE) == true && twitch?.play?.live == true
                                    ChatAppearance(settings, writes, ChatMode.valueOf(background), { onBackground(it.name) }, ::saveSettings)
                                },
                                chatFontScale = settings.chatFontSize.spSize / 13f, chatTimestamps = settings.timestamps,
                                mini = mini, onMini = { mini = !mini }, alwaysOnTop = onTop, onAlwaysOnTop = { togglePin() }, tabs = tabs, chatKeys = chatKeys,
                                miniChat = settings.miniChat,
                                onMiniChat = { switchMiniChat() },
                                playbackMode = playbackMode, onPlaybackMode = if (active) ({ changeMode(it) }) else null,
                                chatLayoutKey = current.item.channel,
                                chatLayout = savedChatLayout,
                                onChatLayout = {
                                    savedChatLayout = it
                                    if (!chatLayoutStore.save(current.item.channel, it)) System.err.println("[thysttv] Could not save chat layout")
                                },
                                showSleepTimer = active, onSleepTimer = { sleepDeadline = if (it == 0) 0 else System.nanoTime() + it * 60_000_000_000L }, sleepLabel = sleepLabel,
                                defaultDocked = twitch != null,
                                video = { modifier ->
                                    // Keep the same native surface attached when changing tracks.
                                    BoxWithConstraints(modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
                                        val picture = PicturePlace.of(settings.pictureFit, zoom, aspect, Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat()))
                                        LaunchedEffect(hardware, picture) { hardware?.let(picture::send) }
                                        if (player != null) MpvMediampPlayerSurface(player, Modifier.fillMaxSize())
                                        if (player == null || playbackMode != "Video") {
                                            Box(Modifier.fillMaxSize().background(Color(0xFF13151F)), contentAlignment = Alignment.Center) {
                                                Text(when {
                                                    playerSlot.result == null -> tr("Starting player…")
                                                    player == null -> tr("Player unavailable")
                                                    else -> playbackMode
                                                })
                                            }
                                        }
                                    }
                                },
                            ) }
                        }
                        if (showingGroups || savingGroupMembers != null || groupLauncher.pickingLive != null) {
                            val groupLook = if (watching) LocalLook.current.forVideo else LocalLook.current
                            CompositionLocalProvider(LocalLook provides groupLook) {
                                androidx.compose.material3.MaterialTheme(groupLook.scheme, typography = ThystType.material, shapes = ThystShapes) {
                                    MultiGroupsDialog(
                                        groupsState = multiGroups,
                                        launcher = groupLauncher,
                                        account = twitchAccount,
                                        settings = settings,
                                        initialEditor = savingGroupMembers?.let { members ->
                                            val suggested = members.take(3).joinToString(" & ") { it.label }.take(MultiGroups.MAX_NAME)
                                            suggested to members
                                        },
                                        onOpened = {
                                            showingGroups = false
                                            savingGroupMembers = null
                                        },
                                        onDismiss = {
                                            groupLauncher.cancel()
                                            showingGroups = false
                                            savingGroupMembers = null
                                        },
                                    )
                                }
                            }
                        }
                        picture?.let { CompositionLocalProvider(LocalLook provides LocalLook.current.forVideo) { PictureNotice(it) { picture = null } } }
                        twitchAccount.downloading?.let { item ->
                            key(item.kind, item.id) {
                                DownloadDialog(item, twitchAccount.downloads, settings, twitchAccount.shield.view(item, settings.spoilerShield).title,
                                    onFolder = { pickingFolder = true },
                                    onStarted = {
                                        twitchAccount.downloading = null
                                        if (current == null) {
                                            if (twitchAccount.showingTwitch) shellView = ShellView.Downloads
                                            else twitchAccount.showDownloads = true
                                        }
                                    },
                                    onDismiss = { twitchAccount.downloading = null },
                                    always = twitchAccount.shelf.records(item.broadcasterId),
                                    initialLimit = twitchAccount.shelf.recordingLimits[item.broadcasterId],
                                    onAlways = { enabled, limit -> twitchAccount.setRecording(item, enabled, limit) })
                            }
                        }
                        if (twitchAccount.showDownloads) DownloadsDialog(twitchAccount.downloads, twitchAccount.shield, settings,
                            onPlay = { twitchAccount.showDownloads = false; openingDownload = it },
                            onFolder = { pickingFolder = true }, onDismiss = { twitchAccount.showDownloads = false },
                            always = twitchAccount.shelf.recorded, onAlways = twitchAccount::toggleRecorded)
                        val waitingOnly = twitchAccount.downloads.all.none { it.live && it.status == DownloadStatus.Running }
                        if (confirmClose) AlertDialog(
                            onDismissRequest = { if (!closing) confirmClose = false },
                            title = { Text(if (closing) tr("Finishing the recording…") else if (waitingOnly) tr("A recording is waiting to start") else tr("A recording is still running")) },
                            text = { Text(if (waitingOnly) tr("Closing ThystTV cancels it.") else tr("Closing ThystTV stops it. What has been recorded so far is kept.")) },
                            confirmButton = { TextButton({
                                closing = true
                                playerScope.launch { withTimeoutOrNull(10_000) { twitchAccount.downloads.finishRecordings() }; closeApp() }
                            }, enabled = !closing) { Text(tr("Stop and close")) } },
                            dismissButton = { androidx.compose.foundation.layout.Row {
                                if (java.awt.SystemTray.isSupported()) TextButton({ hideWindow() }, enabled = !closing) { Text(tr("Go on next to the clock")) }
                                TextButton({ confirmClose = false }, enabled = !closing) { Text(if (waitingOnly) tr("Keep waiting") else tr("Keep recording")) }
                            } },
                        )
                        restoring?.let { file ->
                            RestoreDialog(canRestart = portableFolder() != null, interrupted = interruptedRestore, onRestart = {
                                restoring = null
                                when {
                                    twitchAccount.downloads.recording -> backupResult = tr("Finish your recording first, then restore the backup.")
                                    !Backup().restoreLater(file) -> backupResult = tr("{0} isn’t a ThystTV backup.", file.fileName)
                                    else -> {
                                        afterClose = { portableFolder()?.let { runScript(it, "Start-ThystTV.cmd") } }
                                        closeApp()
                                    }
                                }
                            }) { restoring = null }
                        }
                        if (updates.showing) UpdateDialog(updates, twitchAccount.downloads.recording) { afterClose = updates::install; closeApp() }
                        when (activeDialog) {
                            LibraryDialog.Settings -> DesktopSettingsDialog(settings, { saveSettings(it) }, { activeDialog = null; backupResult = null }, ads = { AdBlockSection(ads, ::saveAds) { settingProxy = true } }) {
                                BackupSection(backupResult, onSave = { savingBackup = true }, onRestore = { pickingBackup = true })
                                TwitchChatSection(twitchChat)
                                UpdateSection(updates)
                            }
                            LibraryDialog.Stats -> WatchStatsDialog(stats, twitchLog, onClear = {
                                flushWatchTime()
                                stats = WatchStats()
                                twitchLog = TwitchWatchLog()
                                if (!statsStore.save(stats) || !twitchLogStore.save(twitchLog)) System.err.println("[thysttv] Could not clear watch time")
                            }) { activeDialog = null }
                            LibraryDialog.Twitch -> TwitchLinksDialog { activeDialog = null }
                            null -> Unit
                        }
                        // On top of the settings, so what was changed there isn’t lost.
                        if (settingProxy) {
                            val saved by produceState<PlaylistProxy?>(null) { value = PlaylistProxies.current() }
                            saved?.let { ProxyDialog(it, PlaylistProxies::save) { settingProxy = false } }
                        }
                    }
                } }
            } }
        }
    } catch (e: Throwable) {
        // An error in one of the app's own tasks ends all of it.
        e.printStackTrace()
        failed = true
        saved = errors.save(e)
    } finally {
        otherCopy.close()
        try {
            fixture.close()
        } catch (e: java.io.IOException) {
            System.err.println("[thysttv] Fixture cleanup incomplete: ${e.message}")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            System.err.println("[thysttv] Fixture cleanup interrupted")
        } finally {
            folder.close()
        }
    }
    if (failed) say(tr("ThystTV closed because of an error.") + saved?.let { " " + tr("What happened is saved on this PC in {0}", it) }.orEmpty())
    try { afterClose() } catch (_: java.io.IOException) { say(tr("ThystTV couldn’t start again. Open it yourself.")) }
}
