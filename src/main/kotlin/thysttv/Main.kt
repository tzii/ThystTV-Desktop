package thysttv

import java.awt.Component
import java.nio.file.Path
import javax.swing.JFileChooser
import javax.swing.filechooser.FileNameExtensionFilter
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
)

private fun chooseLocalPlaylist(window: Component): Path? {
    val picker = JFileChooser().apply {
        dialogTitle = "Open a local live HLS feed"
        isMultiSelectionEnabled = false
        fileSelectionMode = JFileChooser.FILES_ONLY
        isAcceptAllFileFilterUsed = false
        fileFilter = FileNameExtensionFilter("Local HLS playlist (.m3u8)", "m3u8")
    }
    return if (picker.showOpenDialog(window) == JFileChooser.APPROVE_OPTION) picker.selectedFile?.toPath() else null
}

private fun localFeedItem(replay: DvrReplay? = null) = DemoItem(
    if (replay == null) "local-hls-live" else "local-hls-replay",
    if (replay == null) "Local live feed" else "Local live replay",
    "Local HLS", "", replay != null, replay?.availableMillis ?: 0L, "",
)
private val Speeds = floatArrayOf(1f, 1.25f, 1.5f, 2f, .75f)
private val SleepMinutes = intArrayOf(0, 15, 30, 60)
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

fun main() {
    DesktopPerformance.start()
    val fixture = SampleFixture()
    try {
        application(exitProcessOnExit = false) {
            val windowState = rememberWindowState(width = 1160.dp, height = 750.dp)
            val twitchAccount = rememberTwitchAccount()
            val playerScope = rememberCoroutineScope()
            val localResume = remember { LocalResumeStore() }
            var pickingFile by remember { mutableStateOf(false) }
            var pickingChat by remember { mutableStateOf(false) }
            var pickingFeed by remember { mutableStateOf(false) }
            var feedError by remember { mutableStateOf(false) }
            var chatFileError by remember { mutableStateOf(false) }
            var fileError by remember { mutableStateOf(false) }
            var beforeFullscreen by remember { mutableStateOf(WindowPlacement.Floating) }
            // Twitch browsing/video uses a separate backend. Instantiate just one native player
            // only after the user requests valid local/sample playback; retain it across visits.
            var wantLocalPlayer by remember { mutableStateOf(false) }
            var playerResult by remember { mutableStateOf<Result<MpvMediampPlayer>?>(null) }
            LaunchedEffect(wantLocalPlayer) {
                if (!wantLocalPlayer) return@LaunchedEffect
                val prepared = runCatching {
                    MpvMediampPlayer.prepareLibraries()
                    if (System.getProperty("thysttv.mpv.logs") == "true") {
                        MPVHandle.setLogHandler { m ->
                            if (m.level <= 40) println("[mpv/${m.prefix}] ${m.line.trim()}")
                        }
                    }
                    MpvMediampPlayer(Any(), playerScope.coroutineContext)
                }
                // The effect owns disposal even if its result never reaches a recomposition.
                try {
                    playerResult = prepared
                    awaitCancellation()
                } finally {
                    prepared.getOrNull()?.close()
                }
            }
            val player = playerResult?.getOrNull()
            val playerState = player?.state?.collectAsState()?.value
            val store = remember { DemoLibraryStore() }
            val browseState = rememberSaveableStateHolder()
            var library by remember { mutableStateOf(store.load()) }
            var open by remember { mutableStateOf<OpenPlayback?>(null) }
            val current = open
            val activeDvr = current?.dvr
            var rewinding by remember(activeDvr) { mutableStateOf(false) }
            DisposableEffect(activeDvr) {
                onDispose { runCatching { activeDvr?.close() } }
            }
            var importedChat by remember(current?.local?.resumeKey) { mutableStateOf<ImportedChatReplay?>(null) }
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
            var activeDialog by remember { mutableStateOf<LibraryDialog?>(null) }
            var playbackMode by remember { mutableStateOf("Video") }
            var modeNotice by remember { mutableStateOf<String?>(null) }
            var resumeAfterChat by remember { mutableStateOf(false) }
            var sleepStep by remember { mutableIntStateOf(0) }
            var sleepDeadline by remember { mutableLongStateOf(0L) }
            var sleepLabel by remember { mutableStateOf<String?>(null) }
            var watchingSince by remember { mutableLongStateOf(0L) }
            var watchingItem by remember { mutableStateOf<DemoItem?>(null) }
            var speedIndex by remember { mutableIntStateOf(0) }
            var fixtureError by remember { mutableStateOf<String?>(null) }
            var diagnostics by remember { mutableStateOf("") }
            val hardware = player?.impl as? MPVHandle
            val speedControl = player?.features?.get(PlaybackSpeed)
            val isFull = windowState.placement == WindowPlacement.Fullscreen

            fun saveState(state: DemoLibraryState) {
                if (state != library) {
                    library = state
                    if (!store.save(state)) System.err.println("[thysttv] Could not save local library")
                }
            }

            fun saveCheckpoint() {
                if (player == null || current == null || current.dvr != null || loadedRequestId != current.requestId) return
                val position = player.currentPositionMillis.value
                val local = current.local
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
                if (!isFull) beforeFullscreen = windowState.placement
                windowState.placement = if (isFull) beforeFullscreen else WindowPlacement.Fullscreen
            }

            fun saveSettings(next: DesktopSettings) {
                val normalized = next.normalized()
                if (normalized != settings) {
                    settings = normalized
                    if (!settingsStore.save(normalized)) System.err.println("[thysttv] Could not save local settings")
                }
            }

            fun flushWatchTime() {
                val start = watchingSince
                val item = watchingItem
                watchingSince = 0
                watchingItem = null
                if (item != null && start != 0L) {
                    val updated = stats.add(item, (System.nanoTime() - start).coerceAtLeast(0L) / 1_000_000L)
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
                    modeNotice = "This playback mode is unavailable"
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

            fun toggleSleepTimer() {
                sleepStep = (sleepStep + 1) % SleepMinutes.size
                sleepDeadline = if (SleepMinutes[sleepStep] == 0) 0L
                    else System.nanoTime() + SleepMinutes[sleepStep] * 60_000_000_000L
            }

            fun goBack() {
                saveCheckpoint()
                flushWatchTime()
                sleepStep = 0
                sleepDeadline = 0
                open = null
                if (isFull) windowState.placement = beforeFullscreen
            }

            fun restart() {
                if (player?.state?.value?.mediaStatus == MediaStatus.Ended) saveCheckpoint()
                current?.let {
                    val request = nextRequestId++
                    restartCheckpoint.request(request)
                    open = it.copy(startMillis = 0, requestId = request)
                }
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
                        if (replay == null) modeNotice = "There isn’t enough video in the live buffer yet."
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
                if (current == null || loadedRequestId != current.requestId || player == null || playbackMode == "Chat only") return
                if (player.state.value.mediaStatus == MediaStatus.Ended) {
                    restart()
                    return
                }
                if (player.state.value.playWhenReady) saveCheckpoint()
                player.togglePlayWhenReady()
            }

            fun skip(forward: Boolean): Boolean {
                if (current == null || !current.item.isVod || player == null || loadedRequestId != current.requestId ||
                    playbackMode == "Chat only" || player.state.value.mediaStatus != MediaStatus.Ready) return false
                val duration = if (current.local != null) player.mediaProperties.value?.durationMillis ?: 0L else current.item.durationMillis
                val target = skipTarget(player.currentPositionMillis.value, duration, forward) ?: return false
                player.seekTo(target)
                return true
            }

            // If sign-in expires in chat-only view, restore the local recording instead of
            // keeping an unreachable paused state or replacing real messages with samples.
            LaunchedEffect(liveRoom, importedChat, playbackMode, current?.requestId) {
                if ((current?.local != null || current?.dvr != null) && liveRoom == null && importedChat == null &&
                    playbackMode == "Chat only") changeMode("Video")
            }

            LaunchedEffect(current, loadedRequestId, playerState?.mediaStatus) {
                if (current?.item?.isVod != true || loadedRequestId != current.requestId) return@LaunchedEffect
                if (playerState?.mediaStatus == MediaStatus.Ended) {
                    saveCheckpoint()
                } else if (restartCheckpoint.consume(current.requestId, playerState?.mediaStatus == MediaStatus.Ready)) {
                    // A failed restart must leave the previous checkpoint intact. Once ready, even
                    // Back within the first second should reopen at the beginning, not stale progress.
                    if (current.local != null) {
                        if (!localResume.save(current.local, 0, 0, ended = true)) {
                            System.err.println("[thysttv] Could not clear local resume point")
                        }
                    } else saveState(library.withProgress(current.item, 0))
                }
            }

            LaunchedEffect(player, hardware, settings.volume) {
                if (hardware == null) return@LaunchedEffect
                hardware.setPropertyString("volume", settings.volume.toString())
                // All mute and volume are stream-only; never touch system volume.
                hardware.setPropertyBoolean("mute", settings.muted)
            }

            val playbackActive = current != null && loadedRequestId == current.requestId
            val countWatch = playbackActive && playbackMode != "Chat only" && playerState?.isPlaying == true
            LaunchedEffect(current, countWatch) {
                if (countWatch) {
                    val start = System.nanoTime()
                    watchingItem = current.item
                    watchingSince = start
                    try { awaitCancellation() } finally {
                        if (watchingSince == start) flushWatchTime()
                    }
                }
            }

            LaunchedEffect(sleepDeadline, current?.requestId) {
                if (sleepDeadline == 0L || current == null) {
                    sleepLabel = null
                    return@LaunchedEffect
                }
                while (true) {
                    val left = (sleepDeadline - System.nanoTime()).coerceAtLeast(0L)
                    if (left == 0L) break
                    val sec = (left + 999_999_999L) / 1_000_000_000L
                    sleepLabel = "${sec / 60}:${(sec % 60).toString().padStart(2, '0')}"
                    delay(1_000)
                }
                resumeAfterChat = false
                player?.pause()
                saveCheckpoint()
                sleepStep = 0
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
                    if (player.state.value.mediaStatus != MediaStatus.Idle) player.stopPlayback()
                    if (current != null) {
                        if (current.local != null) checkNotNull(hardware) { "Local file isolation is unavailable." }
                        hardware?.let { configureMediaSource(it, bundled = current.local == null) }
                        hardware?.setPropertyString("loop-file", if (current.item.isVod || current.dvr != null) "no" else "inf")
                        hardware?.setPropertyString("vid", "auto")
                        speedControl?.set(1f)
                        speedIndex = 0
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
                        val source = current.local?.uri ?: current.replay?.uri ?: current.dvr?.liveUri ?: withContext(Dispatchers.IO) {
                            fixture.uriFor(current.item.playlistName)
                        }
                        player.playUri(source, startPositionMillis = current.startMillis)
                        loadedRequestId = current.requestId
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    fixtureError = when {
                        current?.dvr != null -> "Couldn’t play the local HLS feed."
                        current?.local != null -> "Can't play this video. Check the file or try another format."
                        else -> e.message ?: "Could not load local fixture"
                    }
                }
            }

            LaunchedEffect(current, player, loadedRequestId) {
                if (hardware == null || current == null || loadedRequestId != current.requestId) return@LaunchedEffect
                var observedAdvance = false
                while (true) {
                    val decoder = hardware.getPropertyString("hwdec-current")
                    val drops = hardware.getPropertyLongOrNull("frame-drop-count")
                    val position = player.currentPositionMillis.value
                    diagnostics = buildList {
                        if (!decoder.isNullOrBlank() && decoder != "no") add(decoder)
                        else if (decoder == "no") add("software decode")
                        else if (position > 0) add("decode unknown")
                        if (drops != null) add("$drops dropped")
                    }.joinToString(" · ")
                    if (!observedAdvance && position >= current.startMillis + 1_000) {
                        observedAdvance = true
                        println("[thysttv] ${current.item.id} advanced to ${position}ms; ${diagnostics.ifEmpty { "decode unknown" }}")
                    }
                    delay(1_000)
                }
            }

            Window(
                onCloseRequest = { saveCheckpoint(); flushWatchTime(); exitApplication() }, state = windowState,
                title = "ThystTV Desktop • Windows preview",
                // Bubble shortcuts after buttons, sliders and text fields have handled the key.
                onKeyEvent = { event ->
                    if (event.type != KeyEventType.KeyDown || event.isAltPressed || event.isMetaPressed ||
                        event.isShiftPressed || activeDialog != null || pickingFile || pickingChat || pickingFeed || fileError || chatFileError || feedError) false
                    else if (event.isCtrlPressed) {
                        if (event.key == Key.O) { pickingFile = true; true } else false
                    } else {
                        when (event.key) {
                            Key.M -> if (current != null) { toggleMute(); player != null } else false
                            Key.F, Key.F11 -> if (current != null) { toggleFullscreen(); true } else false
                            Key.K, Key.Spacebar -> if (current != null && playbackMode != "Chat only") { togglePlayback(); true } else false
                            Key.J -> skip(false)
                            Key.L -> skip(true)
                            Key.DirectionUp, Key.DirectionDown -> if (current != null && playbackMode != "Chat only") {
                                val change = if (event.key == Key.DirectionUp) 5 else -5
                                saveSettings(settings.withVolume(settings.volume + change))
                                true
                            } else false
                            Key.Escape -> when {
                                isFull -> { toggleFullscreen(); true }
                                current != null -> { goBack(); true }
                                else -> false
                            }
                            else -> false
                        }
                    }
                }
            ) {
                SideEffect { window.minimumSize = java.awt.Dimension(560, 360) }
                LaunchedEffect(pickingFile) {
                    if (!pickingFile) return@LaunchedEffect
                    try {
                        val path = withContext(Dispatchers.Main) { chooseLocalVideo(window) } ?: return@LaunchedEffect
                        val file = withContext(Dispatchers.IO) { LocalVideo.open(path) }
                        if (open?.requestId != current?.requestId) return@LaunchedEffect
                        saveCheckpoint()
                        flushWatchTime()
                        val resume = localResume.positionFor(file)
                        sleepStep = 0
                        sleepDeadline = 0
                        twitchAccount.stopWatching()
                        wantLocalPlayer = true
                        open = OpenPlayback(file.asItem(), resume, nextRequestId++, file)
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
                        val path = withContext(Dispatchers.Main) { chooseLocalPlaylist(window) } ?: return@LaunchedEffect
                        withContext(Dispatchers.IO) { prepared = AuthorizedHlsDvr.open(path) }
                        val feed = prepared ?: return@LaunchedEffect
                        if (open?.requestId != request) return@LaunchedEffect
                        saveCheckpoint()
                        flushWatchTime()
                        sleepStep = 0
                        sleepDeadline = 0
                        twitchAccount.stopWatching()
                        wantLocalPlayer = true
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
                        val path = withContext(Dispatchers.Main) { chooseLocalChat(window) } ?: return@LaunchedEffect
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
                MaterialTheme(colorScheme = darkColorScheme()) {
                    Box(Modifier.fillMaxSize().measureFirstVisiblePaint(
                        isShowing = { window.isShowing },
                        onBenchmarkClose = { exitApplication() },
                    )) {
                        if (fileError) AlertDialog(
                            onDismissRequest = { fileError = false },
                            title = { Text("Couldn’t open that file") },
                            text = { Text("Select a readable local MP4, M4V, MOV, MKV, WebM or AVI video. Playlists and shortcuts aren’t supported.") },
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
                            title = { Text("Couldn’t load chat replay") },
                            text = { Text("Select a readable Android ThystTV chat export or a supported local chat JSON file.") },
                            confirmButton = { TextButton({ chatFileError = false }) { Text("OK") } },
                        )
                        if (current == null) {
                            browseState.SaveableStateProvider("library") {
                                LibraryUi(
                                    items = DemoLibrary.items,
                                    bookmarks = library.bookmarks,
                                    resumePositions = DemoLibrary.items.associate { it.id to library.resumeFor(it) },
                                    onOpen = { item, resume ->
                                        wantLocalPlayer = true
                                        open = OpenPlayback(item, if (resume) library.resumeFor(item) else 0, nextRequestId++)
                                    },
                                    onBookmark = { saveState(library.toggleBookmark(it)) },
                                    spoilerShield = settings.spoilerShield,
                                    onSettings = { activeDialog = LibraryDialog.Settings },
                                    onStats = { activeDialog = LibraryDialog.Stats },
                                    onTwitch = { activeDialog = LibraryDialog.Twitch },
                                    twitchAccount = twitchAccount,
                                    settings = settings,
                                    onOpenFile = { pickingFile = true },
                                    onOpenFeed = { pickingFeed = true },
                                )
                            }
                        } else {
                            val error = playerResult?.exceptionOrNull()?.let { "Player unavailable: ${it.message ?: it.javaClass.simpleName}" }
                                ?: fixtureError ?: playerState?.errorOrNull?.let {
                                    if (current.local != null) "Can't play this video. Check the file or try another format."
                                    else "Playback error: ${it.message}"
                                }
                            val active = loadedRequestId == current.requestId
                            val vod = current.item.isVod
                            val local = current.local
                            val properties = if (local != null && active) player?.mediaProperties?.collectAsState()?.value else null
                            val duration = properties?.durationMillis ?: current.item.durationMillis
                            val width = properties?.videoWidth ?: 0
                            val height = properties?.videoHeight ?: 0
                            val aspect = if (width > 0 && height > 0) width.toFloat() / height else 16f / 9f
                            val status = error ?: modeNotice ?: if (!active) "Preparing ${current.item.title}" else
                                listOfNotNull(current.item.title, diagnostics.ifEmpty { null }).joinToString(" · ")
                            // Read fast-moving progress in the player subtree, not while browsing.
                            val position = if (vod && !settings.spoilerShield && active && playbackMode != "Chat only") {
                                player?.currentPositionMillis?.collectAsState()?.value ?: 0L
                            } else 0L
                            var savedChatLayout by remember(current.item.channel) {
                                mutableStateOf(chatLayoutStore.load(current.item.channel))
                            }
                            val replay = importedChat
                            val playerChat: (@Composable (Modifier) -> Unit)? = when {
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
                            SpikeUi(
                                status = status, playing = active && playerState?.playWhenReady == true,
                                muted = settings.muted, fullscreen = isFull,
                                onPlayPause = ::togglePlayback,
                                onMute = ::toggleMute, onFullscreen = ::toggleFullscreen, onRestart = ::restart,
                                onBack = ::goBack,
                                positionMillis = position, durationMillis = duration,
                                onSeek = if (vod && active && playbackMode != "Chat only") { target -> player?.seekTo(target) } else null,
                                spoilerShield = settings.spoilerShield,
                                onToggleSpoilers = if (vod) ({ saveSettings(settings.copy(spoilerShield = !settings.spoilerShield)) }) else null,
                                speed = "${Speeds[speedIndex].toString().removeSuffix(".0")}×",
                                onSpeed = if (vod && active && speedControl != null) ({
                                    speedIndex = (speedIndex + 1) % Speeds.size
                                    speedControl.set(Speeds[speedIndex])
                                }) else null,
                                localFile = local != null || activeDvr != null, videoAspect = aspect,
                                onDvrRewind = if (activeDvr != null && current.replay == null && !rewinding && active)
                                    ::rewindLocalFeed else null,
                                onDvrLive = if (activeDvr != null && current.replay != null)
                                    ::returnToLocalLive else null,
                                liveChatTitle = if (importedChat != null) "Chat replay"
                                    else selectedRoom?.let { "Live · ${it.login}" },
                                onEnableLiveChat = if (selectedRoom != null && !enableRoom && importedChat == null)
                                    ({ enableRoom = true }) else null,
                                onImportChat = if (local != null) ({ pickingChat = true }) else null,
                                onRemoveImportedChat = if (importedChat != null) ({ importedChat = null }) else null,
                                liveChat = playerChat,
                                sourceLabel = when {
                                    playbackMode != "Video" -> playbackMode
                                    activeDvr != null -> if (current.replay == null) "Live buffer" else "Buffered replay"
                                    local != null -> if (width > 0 && height > 0) "${width}×$height" else "Local video"
                                    vod -> "1080p30   HLS"
                                    else -> "1080p60   HLS"
                                },
                                volume = settings.volume, onVolume = { saveSettings(settings.withVolume(it)) },
                                initialChatMode = settings.chatMode.name,
                                chatFontScale = settings.chatFontSize.spSize / 13f, chatTimestamps = settings.timestamps,
                                playbackMode = playbackMode, onPlaybackMode = if (active) ::changeMode else null,
                                chatLayoutKey = current.item.channel,
                                chatLayout = savedChatLayout,
                                onChatLayout = {
                                    savedChatLayout = it
                                    if (!chatLayoutStore.save(current.item.channel, it)) System.err.println("[thysttv] Could not save chat layout")
                                },
                                showSleepTimer = active, onSleepTimer = ::toggleSleepTimer, sleepLabel = sleepLabel,
                                video = { modifier ->
                                    // Keep the same native surface attached when changing tracks.
                                    Box(modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
                                        if (player != null) MpvMediampPlayerSurface(player, Modifier.fillMaxSize())
                                        if (player == null || playbackMode != "Video") {
                                            Box(Modifier.fillMaxSize().background(Color(0xFF13151F)), contentAlignment = Alignment.Center) {
                                                Text(when {
                                                    playerResult == null -> "Starting player…"
                                                    player == null -> "Player unavailable"
                                                    else -> playbackMode
                                                })
                                            }
                                        }
                                    }
                                },
                            )
                        }
                        when (activeDialog) {
                            LibraryDialog.Settings -> DesktopSettingsDialog(settings, ::saveSettings) { activeDialog = null }
                            LibraryDialog.Stats -> WatchStatsDialog(stats) { activeDialog = null }
                            LibraryDialog.Twitch -> TwitchLinksDialog { activeDialog = null }
                            null -> Unit
                        }
                    }
                }
            }
        }
    } finally {
        try {
            fixture.close()
        } catch (e: java.io.IOException) {
            System.err.println("[thysttv] Fixture cleanup incomplete: ${e.message}")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            System.err.println("[thysttv] Fixture cleanup interrupted")
        }
    }
}
