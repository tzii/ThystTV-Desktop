package thysttv

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import org.openani.mediamp.mpv.MPVHandle
import java.lang.management.ManagementFactory
import java.nio.file.Path
import java.util.Locale
import kotlin.math.abs

/** A Twitch stream, video or clip opened in the native player. */
internal data class TwitchPlay(
    val item: HelixItem,
    val startMillis: Long? = null,
    /** Set while a live stream's recording plays, so the viewer can return to live. */
    val returnLive: HelixItem? = null,
) {
    val live get() = item.kind == HelixKind.STREAM || item.kind == HelixKind.CHANNEL
    val clip get() = item.kind == HelixKind.CLIP
    val recording get() = item.kind == HelixKind.VIDEO

    /** Only an ordinary video keeps a resume point. A rewound live stream would leave a misleading one. */
    val keepsPosition get() = item.kind == HelixKind.VIDEO && returnLive == null
    /** A timestamp imported from a link, including zero, stays local for this viewing. */
    val sharesPosition get() = keepsPosition && startMillis == null

    fun asItem() = DemoItem(
        if (live) "twitch-live" else if (clip) "twitch-clip" else "twitch-video",
        if (live) item.login.ifBlank { item.title } else item.title, item.login.ifBlank { "twitch" }, "",
        !live, item.vodDurationMillis ?: 0L, "",
    )

    companion object {
        private val login = Regex("[A-Za-z0-9_]{1,25}")
        private val number = Regex("[0-9]{1,20}")
        private val slug = Regex("[A-Za-z0-9_-]{1,160}")

        fun from(item: HelixItem): TwitchPlay? = TwitchPlay(item).takeIf {
            when (item.kind) {
                HelixKind.STREAM, HelixKind.CHANNEL -> item.live && login.matches(item.login)
                HelixKind.VIDEO -> number.matches(item.id)
                HelixKind.CLIP -> slug.matches(item.id)
                HelixKind.GAME -> false
            }
        }
    }
}

/** Progress of videos watched without an account. Not a Twitch identity, and never sent anywhere. */
internal val signedOutProgress = TwitchSession("signedout", "", "1", "guest", emptySet(), Long.MAX_VALUE)

/** What the player has kept of a live stream, on the player's own clock. */
internal data class LiveWindow(
    val startMillis: Long = 0, val endMillis: Long = 0, val positionMillis: Long = 0,
    /** The viewer went back and hasn't caught up since, however little that was. */
    val wentBack: Boolean = false,
    /** False when the player didn't say how far it has loaded. */
    val valid: Boolean = true,
    /** mpv can still report the old position while it is seeking. */
    val seekPending: Boolean = false,
) {
    val availableMillis get() = (endMillis - startMillis).coerceAtLeast(0)
    val behindMillis get() = (endMillis - positionMillis).coerceIn(0, availableMillis)
    val atLive get() = behindMillis < AT_LIVE && !wentBack && !seekPending

    /** Whether the chat follows the video. [before] says whether it did until now, so that it doesn't go back and forth near the end. */
    fun rewound(before: Boolean): Boolean = if (before) wentBack || behindMillis >= LiveChatRewind.EXIT_REWIND_MS else !atLive

    /** Stay far enough from the newest data that playback doesn't immediately stall. */
    fun target(behind: Long): Long = (endMillis - behind.coerceAtLeast(LIVE_SLACK)).coerceAtLeast(startMillis)

    companion object {
        const val AT_LIVE = 15_000L
        const val LIVE_SLACK = 4_000L
        /** Closer to the newest data than this is live, both for a seek and for catching up. Less than the smallest step back. */
        const val CAUGHT_UP = 9_000L
    }
}

/**
 * Follows a live stream on the player's clock. Twitch stitches ads into the stream with timestamps of their own, so
 * the clock jumps when one starts or ends. Only the part since the last jump is continuous and safe to seek in.
 */
internal class LiveTimeline(private val clock: () -> Long = { System.nanoTime() / 1_000_000L }) {
    private var sectionStart = 0L
    private var last = -1L
    private var lastAt = 0L
    private var sought = -1L
    private var soughtAt = 0L
    var seekPending = false
        private set
    private var newest = 0L
    private var wentBack = false
    private val openedAt = clock()

    /** A jump to [target] that the viewer asked for, so the current part stays valid. */
    fun seeking(target: Long) {
        sought = target
        soughtAt = clock()
        seekPending = true
        wentBack = target < newest - LiveWindow.CAUGHT_UP
    }

    /** [state] is mpv's `demuxer-cache-state`. [seeking] is null when mpv gives no seek status. */
    fun update(state: String?, position: Long, seeking: Boolean? = null): LiveWindow {
        val now = clock()
        val expected = sought >= 0 && abs(position - sought) < SEEK_SLACK
        // The position can land before mpv knows the cache end. An invalid window still holds disk trimming.
        // A refused seek never lands. Give mpv time to start before trusting an idle reading.
        if (expected || (seeking == false && now - soughtAt >= SEEK_START_GRACE)) seekPending = false
        // Keep recognizing short jumps for a while, but time alone never confirms a landing.
        if (!seekPending && now - soughtAt > 10_000) sought = -1
        if (last < 0) sectionStart = position
        else {
            if (!expected && (position < last - JITTER || position > last + (now - lastAt) * 2 + SEEK_SLACK)) {
                sectionStart = position
                wentBack = false
            }
        }
        last = position
        lastAt = now
        val root = try { state?.let(Json::parseToJsonElement) as? JsonObject } catch (_: IllegalArgumentException) { null }
            ?: return LiveWindow(position, position, position, wentBack, valid = false, seekPending = seekPending)
        fun JsonObject.millis(key: String) = (get(key) as? JsonPrimitive)?.doubleOrNull?.let { (it * 1000).toLong() }
        val range = (root["seekable-ranges"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            .filter { (it.millis("start") ?: Long.MAX_VALUE) <= position }.maxByOrNull { it.millis("start") ?: 0 }
        // Older data is dropped from memory, which moves the start of the range being played.
        val start = maxOf(sectionStart, range?.millis("start") ?: position)
        // For some streams mpv never reports "cache-end". Near the end of an ad the newest data is already on the
        // stream's own clock, hours away, while no more can be loaded than was broadcast since the stream was opened.
        val end = (root.millis("cache-end") ?: range?.millis("end"))?.takeIf { it - position in 0..now - openedAt + PLAYLIST }
        if (end != null) {
            newest = end
            if (!seekPending && now - soughtAt > 3_000 && end - position < LiveWindow.CAUGHT_UP) wentBack = false
        }
        return LiveWindow(start, end ?: position, position, wentBack, valid = end != null, seekPending = seekPending)
    }

    private companion object {
        const val JITTER = 1_500L
        const val SEEK_SLACK = 5_000L
        const val SEEK_START_GRACE = 1_000L
        /** More than Twitch lists when a stream is opened. */
        const val PLAYLIST = 60_000L
    }
}

/** Keep several minutes of live video in memory, scaled down on computers with little of it. */
private val rewindBytes: Long by lazy {
    val total = (ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean)?.totalMemorySize ?: 0L
    (total / 32).coerceIn(96L * 1024 * 1024, 512L * 1024 * 1024)
}

/** Options apply to the next file, so they are set for every load, including back to the local defaults. */
internal fun configureNetworkPlayback(handle: MPVHandle, play: TwitchPlay?, rewind: RewindKeep = RewindKeep.Memory, disk: Path = RewindDisk.folder()): RewindDisk? {
    val folder = RewindDisk.prepare(if (play?.live == true) rewind else RewindKeep.Memory, disk)
    handle.setPropertyString("cache-on-disk", if (folder != null) "yes" else "no")
    if (folder != null) {
        handle.setPropertyString("demuxer-cache-dir", folder.toString())
        // Windows doesn't let go of a file that is in use, which is the player's own choice.
        handle.setPropertyString("demuxer-cache-unlink-files", "whendone")
    }
    handle.setPropertyString("cache", if (play == null) "auto" else "yes")
    handle.setPropertyString("demuxer-seekable-cache", if (play == null) "auto" else "yes")
    handle.setPropertyString("demuxer-max-bytes", if (play == null) "150MiB" else "64MiB")
    handle.setPropertyString("demuxer-max-back-bytes", when {
        // Then only what the player needs to find its way in the file is in memory, about 50 MB an hour.
        folder != null -> maxOf(rewindBytes, 320L * 1024 * 1024).toString()
        play?.live == true -> rewindBytes.toString()
        else -> "50MiB"
    })
    // showCaptions() picks them once there are some. The subtitles of a local file stay mpv's choice.
    handle.setPropertyString("sid", if (play == null) "auto" else "no")
    handle.setPropertyString("network-timeout", if (play == null) "60" else "15")
    // The recording of a running broadcast looks live to the demuxer, which would start at its end.
    handle.setPropertyString("demuxer-lavf-o", if (play != null && !play.live) "live_start_index=0" else "")
    return folder?.let { RewindDisk(rewind.millis, it) }
}

/** Evens out the sound about as much as Android's player does, with slower times so that voices and music stay clean. */
internal const val EVEN_SOUND = "lavfi=[acompressor=threshold=-50dB:ratio=1.6:attack=5:release=100:knee=8:makeup=10dB]"

/** The track in mpv's `track-list` with captions from the picture data. Subtitles of a local file are something else. */
internal fun captionTrack(tracks: String?): String? {
    val list = try { tracks?.let(Json::parseToJsonElement) as? JsonArray } catch (_: IllegalArgumentException) { null }
    return list.orEmpty().firstNotNullOfOrNull { row ->
        (row as? JsonObject)?.takeIf { (it["codec"] as? JsonPrimitive)?.content == "eia_608" }?.let { (it["id"] as? JsonPrimitive)?.longOrNull?.toString() }
    }
}

/** Shows or hides captions and tells whether there are any so far. They can start at any time. */
internal fun showCaptions(handle: MPVHandle, wanted: Boolean): Boolean {
    val track = captionTrack(handle.getPropertyString("track-list")) ?: return false
    val shown = handle.getPropertyString("sid")
    if (wanted && shown == "no") handle.setPropertyString("sid", track)
    else if (!wanted && shown == track) handle.setPropertyString("sid", "no")
    return true
}

/** One opened Twitch item: its playlists, chosen quality and live position. */
@Stable
internal class TwitchMedia(
    val play: TwitchPlay,
    private val streams: TwitchStreams = TwitchStreams(),
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val findGaps: suspend (String) -> RecordingGaps? = { RecordingGaps.of(it) },
) {
    var qualities by mutableStateOf<List<TwitchQuality>>(emptyList())
        private set
    var quality by mutableStateOf<TwitchQuality?>(null)
        private set
    var window by mutableStateOf(LiveWindow())
    /** Whether enough of a live stream has been loaded to go back in it. */
    val rewinds: Boolean get() = play.live && window.availableMillis >= 20_000
    var chapters by mutableStateOf<List<TwitchChapter>>(emptyList())
    var previews by mutableStateOf<SeekPreviews?>(null)
    fun seekPreviews(spoilers: SpoilerView?) = previews?.takeUnless { spoilers?.thumbnail == true }
    /** Whether captions came with the picture so far. */
    var captioned by mutableStateOf(false)
    private var timeline = LiveTimeline(clock)
    private val recording = RecordingClock(clock)
    /** Where a live stream is kept for rewinding, if not only in memory. */
    var disk: RewindDisk? = null
        set(value) {
            if (field !== value) field?.close()
            field = value
        }
    private var memoryOnly = false
    var waitingForRestart = false
        private set
    fun rewindKeep(preferred: RewindKeep) = if (memoryOnly) RewindKeep.Memory else preferred

    enum class DiskFallback { ReloadLive, WaitForRestart }

    /** mpv only changes its cache on the next load. Keep the preference for the next stream. */
    fun diskFallback(playingVideo: Boolean): DiskFallback? {
        if (disk?.needsMemory != true) return null
        val resume = playingVideo && window.valid && window.atLive
        disk = null
        memoryOnly = true
        waitingForRestart = !resume
        window = LiveWindow()
        return if (resume) DiskFallback.ReloadLive else DiskFallback.WaitForRestart
    }

    private var gaps: RecordingGaps? = null
    private var jump: Job? = null
    private val reached = MutableStateFlow(0L)
    /** Where a recording is, on Twitch's timeline rather than the player's. */
    val position: StateFlow<Long> get() = reached
    /** Consecutive reconnects without healthy playback in between. */
    var failures by mutableIntStateOf(0)
    /** Something the viewer should know about how this was opened. */
    var notice by mutableStateOf<String?>(null)
        private set
    /** The ad blocking server this live stream came through, if any. */
    var server by mutableStateOf<AdServer?>(null)
        private set
    private val avoided = mutableSetOf<String>()
    private var resolvedAt = 0L
    private val openedAt = clock()

    /** Playlist URLs carry a token that expires, so an old one is replaced instead of reused. */
    suspend fun source(preferred: String, auto: AutoQuality? = null): String =
        source { if (preferred == AUTO_QUALITY && auto != null) auto.pick(it) else pickQuality(it, preferred.ifBlank { null }) }

    suspend fun source(pick: (List<TwitchQuality>) -> TwitchQuality?): String {
        if (qualities.isEmpty() || clock() - resolvedAt > 10 * 60_000L) {
            qualities = when {
                play.live -> {
                    notice = null
                    val found = streams.liveSource(play.item.login, avoided) { notice = tr("Ads can’t be blocked right now, so this stream is straight from Twitch.") }
                    server = found.server
                    found.qualities
                }
                play.clip -> streams.clip(play.item.id)
                else -> streams.video(play.item.id)
            }
            resolvedAt = clock()
        }
        val picked = pick(qualities) ?: throw PlaybackUnavailable(tr("Twitch returned no playable quality."))
        quality = picked
        return picked.url
    }

    fun expire() { qualities = emptyList() }

    /** Whether Twitch shows an ad in what is playing although it came through a server that should prevent it. */
    suspend fun adGotThrough(): Boolean = server != null && quality?.let { streams.adIn(it) } == true

    /** Asks the other servers from now on. */
    fun avoidServer() { server?.let { avoided += it.id } }
    fun forgetAvoided() { avoided.clear() }

    fun follow(handle: MPVHandle, positionMillis: Long) {
        val seeking = if (timeline.seekPending) handle.getPropertyBooleanOrNull("seeking") else null
        // MediaMP's last published position can predate the seek even when mpv has finished it.
        val landed = if (seeking == false) handle.getPropertyDoubleOrNull("time-pos")?.let { (it * 1000).toLong() } else null
        val state = handle.getPropertyString("demuxer-cache-state")
        val loaded = timeline.update(state, landed ?: positionMillis, seeking)
        window = disk?.follow(clock(), RewindDisk.written(state), loaded) ?: loaded
    }

    fun seekLive(handle: MPVHandle, targetMillis: Long) {
        timeline.seeking(targetMillis)
        send(handle, targetMillis)
    }

    /**
     * The player only knows how much of a running broadcast's recording it has downloaded, so Twitch's length is used
     * until the player's own is longer. A recording opened from its live stream keeps growing meanwhile.
     */
    fun duration(playerMillis: Long?): Long =
        maxOf(playerMillis ?: 0, (play.item.vodDurationMillis ?: 0) + if (play.returnLive != null) clock() - openedAt else 0)

    fun opened(startMillis: Long) {
        waitingForRestart = false
        if (play.live) timeline = LiveTimeline(clock)
        jump?.cancel()
        recording.sent(startMillis)
        reached.value = startMillis
    }

    /** Stops any in-flight seek landing coroutine so it cannot touch a closed player handle. */
    fun close() {
        disk = null
        jump?.cancel()
        jump = null
    }

    /** After [opened]: finds out whether the recording has gaps, and goes to the exact start if there are any before it. */
    suspend fun look(handle: MPVHandle, startMillis: Long) {
        if (!play.recording) return
        val before = jump
        if (gaps == null) gaps = quality?.let { findGaps(it.url) }
        val ahead = ahead(startMillis) ?: return
        if (startMillis <= 0 || jump !== before) return
        coroutineScope {
            jump = launch {
                recording.sent(startMillis, ahead, startMillis)
                land(handle, startMillis, ahead)
            }
        }
    }

    /** How far the player's clock is ahead at a point after the first gap, where that is known. */
    private suspend fun ahead(position: Long): Long? {
        if (gaps?.covers(position) == false) gaps = quality?.let { findGaps(it.url) } ?: gaps
        return gaps?.ahead(position)?.takeIf { it != 0L }
    }

    /** During a jump, the target is shown. */
    suspend fun reached(playerMillis: Long) {
        if (jump?.isActive == true) return
        val ahead = recording.ahead
        val from = reached.value
        val latest = jump
        reached.value = recording.update(playerMillis)
        if (recording.ahead == ahead) return
        // Played across a gap. How long it was shows only roughly, but the part after it tells.
        val exact = gaps?.aheadAfter(from, playerMillis) ?: return
        if (jump === latest) reached.value = recording.correct(playerMillis, exact)
    }

    fun seek(scope: CoroutineScope, handle: MPVHandle, targetMillis: Long) {
        jump?.cancel()
        reached.value = targetMillis
        jump = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val exact = ahead(targetMillis)
            val ahead = exact ?: recording.aheadAt(targetMillis)
            val loaded = if (ahead == 0L) null else handle.getPropertyString("demuxer-cache-state")
            if (ahead != null && ahead != 0L && inMemory(loaded, targetMillis + ahead)) {
                recording.sent(targetMillis, ahead, targetMillis + ahead)
                send(handle, targetMillis + ahead)
            } else {
                // The player would look the target up on its own clock and land somewhere else.
                if (inMemory(loaded, targetMillis)) handle.command("drop-buffers")
                recording.sent(targetMillis, exact)
                send(handle, targetMillis)
                if (exact != null) land(handle, targetMillis, exact)
            }
        }
    }

    /** Past a gap, the player starts at the beginning of the segment. Goes on to the target as soon as that is loaded. */
    private suspend fun land(handle: MPVHandle, target: Long, ahead: Long) {
        withTimeoutOrNull(LANDING) {
            while (!inMemory(handle.getPropertyString("demuxer-cache-state"), target + ahead)) {
                // The segment can start at the target, so that the player is there already.
                val now = ((handle.getPropertyDoubleOrNull("time-pos") ?: 0.0) * 1000).toLong()
                if (now - target - ahead in -100..LANDING) return@withTimeoutOrNull
                delay(50)
            }
            recording.sent(target, ahead, target + ahead)
            send(handle, target + ahead)
        }
    }

    /** Not MediaMP's own seek, which stops at the length the player knows about. */
    private fun send(handle: MPVHandle, clockMillis: Long) =
        handle.command("seek", String.format(Locale.ROOT, "%.3f", clockMillis / 1000.0), "absolute")

    private companion object { const val LANDING = 4_000L }
}

/** Where a live stream is in what has been loaded of it. Takes the place of a recording's seek bar. */
@Composable
internal fun RowScope.LiveRewind(media: TwitchMedia, onLiveSeek: (Long) -> Unit) {
    val window = media.window
    var pending by remember { mutableStateOf<Float?>(null) }
    val length = window.availableMillis.toFloat().coerceAtLeast(1f)
    RewindStepChip("−30s", tr("Back 30 seconds")) { onLiveSeek(window.target(window.behindMillis + 30_000)) }
    RewindStepChip("−10s", tr("Back 10 seconds")) { onLiveSeek(window.target(window.behindMillis + 10_000)) }
    TSlider(
        // How much is loaded ahead changes all the time, which says nothing to someone who watches live.
        value = pending ?: if (window.atLive) 1f else (1f - window.behindMillis / length).coerceIn(0f, 1f),
        onValueChange = { pending = it },
        onValueChangeFinished = {
            pending?.let { onLiveSeek(window.target(((1f - it) * length).toLong())) }
            pending = null
        },
        modifier = Modifier.weight(1f).semantics { contentDescription = tr("Live rewind") },
        activeColor = if (window.atLive) LocalLook.current.live else LocalLook.current.accent,
        trackColor = Color.White.copy(alpha = 0.25f),
    )
    if (!window.atLive) {
        RewindStepChip("+10s", tr("Forward 10 seconds")) { onLiveSeek(window.target(window.behindMillis - 10_000)) }
    }
    LiveNow(window, onLiveSeek)
}

@Composable
private fun RewindStepChip(label: String, description: String, onClick: () -> Unit) {
    val look = LocalLook.current
    val source = remember { MutableInteractionSource() }
    val hover by source.collectIsHoveredAsState()
    val focus by source.collectIsFocusedAsState()
    Box(
        Modifier
            .clip(ThystShape.xs)
            .background(if (hover || focus) look.text.copy(alpha = .09f) else Color.Transparent)
            .then(if (focus) Modifier.border(1.5.dp, look.accent, ThystShape.xs) else Modifier)
            .semantics { contentDescription = description }
            .pointerHoverIcon(PointerIcon.Hand)
            .clickable(interactionSource = source, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = if (hover || focus) look.text else look.quiet, style = ThystType.tabular)
    }
}

@Composable
private fun LiveNow(window: LiveWindow, onLiveSeek: (Long) -> Unit) {
    val look = LocalLook.current
    val seconds = window.behindMillis / 1000
    if (window.atLive) TLiveBadge()
    else {
        // Restrained tonal chip with red indicator dot so solid crimson stays exclusively for LIVE status badges
        val behind = "−${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
        Row(
            Modifier
                .clip(ThystShape.sm)
                .background(look.control)
                .semantics { contentDescription = tr("Go live ({0} behind)", behind) }
                .pointerHoverIcon(PointerIcon.Hand)
                .clickable(role = Role.Button) { onLiveSeek(window.target(0)) }
                .padding(horizontal = 9.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(Modifier.size(6.dp).background(look.live, CircleShape))
            Text(behind, color = look.quiet, style = ThystType.tabular)
            Text(tr("Go live"), color = look.text, style = ThystType.caption.copy(fontWeight = FontWeight.SemiBold))
        }
    }
}

/** Lower than Material's rows for fingers, so that all qualities fit in a small window. */
internal val MenuRow = Modifier.height(34.dp)

/** Consolidated playback settings menu items placed inside the single transport gear button. */
@Composable
internal fun ColumnScope.TwitchSettingsMenuItems(
    media: TwitchMedia,
    onQuality: (String) -> Unit,
    chapters: List<TwitchChapter> = emptyList(),
    onChapter: (Long) -> Unit = {},
    evenSound: Boolean = false,
    onEvenSound: () -> Unit = {},
    captions: Boolean = false,
    onCaptions: () -> Unit = {},
    /** The quality setting, which can be [AUTO_QUALITY] or [BEST_QUALITY]. */
    chosen: String = AUTO_QUALITY,
    ads: PlaylistProxy = PlaylistProxy(),
    onBlockAds: ((Boolean) -> Unit)? = null,
    dismiss: () -> Unit,
) {
    val look = LocalLook.current
    if (onBlockAds != null && media.play.live) {
        DropdownMenuItem(
            text = {
                Column {
                    Text(if (ads.blocking) "✓ " + tr("Block ads") else tr("Block ads"), fontWeight = if (ads.blocking) FontWeight.SemiBold else null)
                    Text(when {
                        !ads.blocking -> tr("Its server sees which channels you open")
                        ads.useAddress -> tr("Through your own address")
                        else -> media.server?.let { tr("Through {0}", it.name) } ?: tr("No server works right now")
                    }, color = look.quiet, style = ThystType.caption)
                }
            },
            onClick = { dismiss(); onBlockAds(!ads.blocking) },
        )
        androidx.compose.material3.HorizontalDivider()
    }
    Text(tr("Audio & captions"), Modifier.padding(horizontal = 12.dp, vertical = 6.dp), color = look.quiet, style = ThystType.caption)
    DropdownMenuItem(
        modifier = MenuRow,
        text = { Text(if (evenSound) "✓ " + tr("Even sound (on)") else tr("Even sound"), fontWeight = if (evenSound) FontWeight.SemiBold else null) },
        onClick = { dismiss(); onEvenSound() },
    )
    if (media.captioned) {
        DropdownMenuItem(
            modifier = MenuRow,
            text = { Text(if (captions) "✓ " + tr("Captions (CC on)") else tr("Captions (CC)"), fontWeight = if (captions) FontWeight.SemiBold else null) },
            onClick = { dismiss(); onCaptions() },
        )
    }
    val videoQualities = media.qualities.filterNot { it.audioOnly }
    if (videoQualities.isNotEmpty()) {
        androidx.compose.material3.HorizontalDivider()
        Text(tr("Video quality"), Modifier.padding(horizontal = 12.dp, vertical = 6.dp), color = look.quiet, style = ThystType.caption)
        val auto = chosen == AUTO_QUALITY && !media.play.clip
        val best = chosen == BEST_QUALITY || chosen == AUTO_QUALITY && media.play.clip
        // A clip is loaded at once, so there is nothing to adapt.
        if (!media.play.clip) DropdownMenuItem(
            modifier = MenuRow,
            text = { Text(if (auto) "✓ " + tr("Auto · {0}", media.quality?.name.orEmpty()) else tr("Auto"), fontWeight = if (auto) FontWeight.SemiBold else null) },
            onClick = { dismiss(); onQuality(AUTO_QUALITY) },
        )
        DropdownMenuItem(
            modifier = MenuRow,
            text = { Text(if (best) "✓ " + tr("Best available") else tr("Best available"), fontWeight = if (best) FontWeight.SemiBold else null) },
            onClick = { dismiss(); onQuality(BEST_QUALITY) },
        )
        for (option in videoQualities) {
            val active = !auto && !best && media.quality?.name == option.name
            DropdownMenuItem(
                modifier = MenuRow,
                text = { Text((if (active) "✓ " else "") + option.name + if (option.source) " · source" else "", fontWeight = if (active) FontWeight.SemiBold else null) },
                onClick = { dismiss(); onQuality(option.name) },
            )
        }
    }
    if (chapters.isNotEmpty()) {
        androidx.compose.material3.HorizontalDivider()
        Text(tr("Chapters"), Modifier.padding(horizontal = 12.dp, vertical = 6.dp), color = look.quiet, style = ThystType.caption)
        for (chapter in chapters) {
            DropdownMenuItem(
                modifier = MenuRow,
                text = { Text("${clockText(chapter.positionMillis)}  ${chapter.title}", style = ThystType.bodySmall) },
                onClick = { dismiss(); onChapter(chapter.positionMillis) },
            )
        }
    }
}

/** Quality, sound, recording and channel controls shown in the slim strip under the video. */
@Composable
internal fun RowScope.TwitchControls(
    media: TwitchMedia,
    onQuality: (String) -> Unit,
    onLiveSeek: (Long) -> Unit,
    onFromStart: (() -> Unit)?,
    onGoLive: (() -> Unit)?,
    onTwitchPlayer: (() -> Unit)?,
    /** Where another device got to in this video. */
    sharedMillis: Long? = null,
    onShared: () -> Unit = {},
    /** Blank while the Spoiler Shield is up, because chapters tell what happens when. */
    chapters: List<TwitchChapter> = emptyList(),
    onChapter: (Long) -> Unit = {},
    evenSound: Boolean = false,
    onEvenSound: () -> Unit = {},
    captions: Boolean = false,
    onCaptions: () -> Unit = {},
    channel: @Composable () -> Unit = {},
) {
    var choosing by remember { mutableStateOf(false) }
    var streamMenu by remember { mutableStateOf(false) }
    Box {
        TButton(
            label = media.quality?.let { if (it.source) tr("{0} (Source)", it.name) else it.name } ?: tr("Quality"),
            variant = ButtonVariant.Subtle,
            trailingIcon = TIcon.ChevronDown,
            compact = true,
            description = tr("Video quality"),
        ) { choosing = true }
        DropdownMenu(choosing, { choosing = false }) {
            val video = media.qualities.filterNot { it.audioOnly }
            DropdownMenuItem(text = { Text(tr("Best available")) }, onClick = { choosing = false; onQuality(BEST_QUALITY) })
            for (option in video) DropdownMenuItem(
                text = { Text(option.name + if (option.source) "  ·  source" else "") },
                onClick = { choosing = false; onQuality(option.name) },
            )
        }
    }
    TButton(
        label = tr("Even sound"),
        variant = ButtonVariant.Subtle,
        icon = TIcon.EvenSound,
        active = evenSound,
        compact = true,
        description = if (evenSound) tr("Stop evening out the sound") else tr("Make quiet parts louder and loud parts quieter"),
        onClick = onEvenSound,
    )
    if (media.captioned) {
        TButton(
            label = "CC",
            variant = ButtonVariant.Subtle,
            icon = TIcon.Captions,
            active = captions,
            compact = true,
            description = if (captions) tr("Hide captions") else tr("Show captions"),
            onClick = onCaptions,
        )
    }
    if (media.play.live && !media.rewinds) Box(Modifier.align(Alignment.CenterVertically)) { LiveNow(media.window, onLiveSeek) }
    if (chapters.isNotEmpty()) Box {
        var listing by remember { mutableStateOf(false) }
        TButton(tr("Chapters"), ButtonVariant.Subtle, trailingIcon = TIcon.ChevronDown, compact = true, description = tr("Jump to a chapter")) { listing = true }
        DropdownMenu(listing, { listing = false }) {
            for (chapter in chapters) DropdownMenuItem(
                text = { Text("${clockText(chapter.positionMillis)}   ${chapter.title}", style = ThystType.bodySmall) },
                onClick = { listing = false; onChapter(chapter.positionMillis) },
            )
        }
    }
    sharedMillis?.let {
        TButton(tr("Continue {0}", clockText(it)), ButtonVariant.Primary, compact = true, description = tr("Continue where you left off on another device"), onClick = onShared)
    }
    onGoLive?.let { TButton(tr("Go live"), ButtonVariant.Primary, compact = true, onClick = it) }

    channel()

    if (onFromStart != null || onTwitchPlayer != null) {
        Box {
            TButton(tr("Stream"), ButtonVariant.Ghost, trailingIcon = TIcon.ChevronDown, compact = true, description = tr("Stream options")) { streamMenu = true }
            DropdownMenu(streamMenu, { streamMenu = false }) {
                onFromStart?.let { DropdownMenuItem({ Text(tr("Watch from the beginning")) }, { streamMenu = false; it() }) }
                onTwitchPlayer?.let { DropdownMenuItem({ Text(tr("Open in Twitch’s player")) }, { streamMenu = false; it() }) }
            }
        }
    }
}

/** Chat for whatever is playing: live, or the recorded messages at the current position. */
@Composable
internal fun NativeTwitchChat(
    play: TwitchPlay,
    session: TwitchSession?,
    position: StateFlow<Long>?,
    settings: DesktopSettings,
    modifier: Modifier = Modifier,
    now: ChannelNow? = null,
    /** When rewinding a live stream, replays buffered chat from this window instead of spoiling live chat. */
    liveWindow: LiveWindow? = null,
    /** Opens Twitch's own chat, the only place where a viewer can vote. */
    onTwitchChat: () -> Unit = {},
    onRaid: (ChannelEvent.Raid) -> Unit = {},
) {
    val item = play.item
    val assets = rememberChatAssets(item.broadcasterId, settings, play.live)
    val people = chatPeople(settings)
    var attempt by remember(play) { mutableIntStateOf(0) }
    var state by remember(play, attempt) { mutableStateOf(TwitchChatState(if (play.live) tr("Connecting…") else tr("Loading chat…"))) }
    val late by rememberUpdatedState(settings.chatDelay)
    val chatRewind = remember(play) { if (play.live) LiveChatRewind(delay = { late * 1_000L }) else null }
    var rewindRevision by remember(play) { mutableIntStateOf(0) }
    if (play.live) {
        LaunchedEffect(item.login, attempt, settings.removedMessages) {
            chatRewind?.resetConnection(settings.removedMessages)
            anonymousChat(
                item.login,
                keepRemoved = settings.removedMessages,
                history = { if (settings.recentMessages) recentMessages(it) else emptyList() },
                onModeration = { event -> chatRewind?.enqueueModeration(event) },
            ).onEach {
                // When it was really written. The rewound chat adds the delay itself.
                chatRewind?.ingest(it, settings.removedMessages)
                rewindRevision++
            }.later { late * 1_000L }.collect { state = it }
        }
        LaunchedEffect(chatRewind, liveWindow) {
            if (chatRewind != null) {
                if (liveWindow != null) chatRewind.sync(liveWindow) else chatRewind.clearWindow()
                rewindRevision++
            }
        }
    } else {
        val video = if (play.clip) item.sourceVodId else item.id
        LaunchedEffect(play, attempt, position) {
            if (video.isBlank()) state = TwitchChatState(tr("No recorded chat for this clip."))
            else if (position != null) {
                val gql = TwitchGql()
                val chat = VodChat(growing = play.returnLive != null) { offset, cursor -> gql.comments(video, offset, cursor) }
                coroutineScope {
                    launch { chat.state.collect { state = it } }
                    chat.follow { position.value + item.sourceOffsetMillis }
                }
            }
        }
    }
    val rewound = play.live && liveWindow != null && chatRewind?.isRewound(liveWindow) == true
    val shown = remember(state, liveWindow, rewindRevision, chatRewind, late) {
        chatRewind?.snapshot(state, liveWindow) ?: state
    }
    val composing = remember(play) { ChatComposing() }
    val writer = session?.takeIf { play.live && !rewound && CHAT_WRITE_SCOPE in it.scopes && item.broadcasterId.isNotBlank() }
    Column(modifier.fillMaxSize()) {
        if (now != null && !rewound) ChannelCards(now, settings.voteCards, onRaid, modifier = Modifier.padding(horizontal = 4.dp), onVote = onTwitchChat)
        // Another channel starts without the viewer who was looked up in this one.
        key(item.login) { TwitchChatContent(
            shown, item.login, {}, { attempt++ }, Modifier.weight(1f),
            // Recorded timestamps would show how far the video goes.
            settings.copy(timestamps = settings.timestamps && (play.live || !settings.spoilerShield)), compact = true,
            composer = writer?.let { account -> {
                OwnChatComposer(account, item.broadcasterId, shown, assets, people, settings, composing)
            } },
            assets = assets, people = people, me = session?.login, composing = composing.takeIf { writer != null },
            moderator = rememberModerator(writer, item.broadcasterId),
            viewerId = session?.userId, roomId = item.broadcasterId,
            replay = !play.live || rewound,
        ) }
    }
}
