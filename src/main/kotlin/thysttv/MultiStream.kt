package thysttv

import androidx.compose.runtime.*
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.openani.mediamp.MediaStatus
import org.openani.mediamp.errorOrNull
import org.openani.mediamp.mpv.MPVHandle
import org.openani.mediamp.mpv.MpvMediampPlayer
import org.openani.mediamp.playUri
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** How several streams share the window. */
enum class MultiLook { Grid, Focus;

    val shown get() = when (this) { Grid -> tr("All the same size"); Focus -> tr("One large") }
}

internal const val MULTI_MOST = 4
private const val WIDE = 16f / 9f

/** Where each of [count] pictures goes on [stage], in pixels. In [MultiLook.Focus], [large] is the one with the most space. */
internal fun multiPlaces(count: Int, look: MultiLook, large: Int, stage: IntSize, gap: Int): List<IntRect> {
    if (count <= 0 || stage.width <= 0 || stage.height <= 0) return emptyList()
    if (count == 1) return listOf(IntRect(0, 0, stage.width, stage.height))
    if (look == MultiLook.Grid) {
        val columns = (1..count).maxBy { grid(count, it, stage, gap).width }
        val rows = (count + columns - 1) / columns
        // As large as the pictures, so that what is left over is around all of them and not between them.
        val cell = grid(count, columns, stage, gap)
        val above = (stage.height - rows * cell.height - (rows - 1) * gap) / 2
        return List(count) { index ->
            val row = index / columns
            val inRow = if (row == rows - 1) count - row * columns else columns
            // A row that isn't full stands in the middle.
            val left = (stage.width - inRow * cell.width - (inRow - 1) * gap) / 2 + index % columns * (cell.width + gap)
            val top = above + row * (cell.height + gap)
            IntRect(left, top, left + cell.width, top + cell.height)
        }
    }
    val others = count - 1
    // Beside the large picture or under it, wherever it stays larger. The others get what it leaves free, and enough to be seen.
    val side = min(max(stage.width - gap - stage.height * WIDE, stage.width * .2f).coerceAtMost(stage.width * .4f), ((stage.height - gap * (others - 1)) / others) * WIDE).roundToInt()
    val below = min(max(stage.height - gap - stage.width / WIDE, stage.height * .2f).coerceAtMost(stage.height * .4f), ((stage.width - gap * (others - 1)) / others) / WIDE).roundToInt()
    val beside = fitted(stage.width - gap - side, stage.height).width >= fitted(stage.width, stage.height - gap - below).width
    val main = if (beside) IntRect(0, 0, stage.width - gap - side, stage.height) else IntRect(0, 0, stage.width, stage.height - gap - below)
    val small = if (beside) IntSize(side, (side / WIDE).roundToInt()) else IntSize((below * WIDE).roundToInt(), below)
    val start = if (beside) (stage.height - others * small.height - (others - 1) * gap) / 2 else (stage.width - others * small.width - (others - 1) * gap) / 2
    var next = 0
    return List(count) { index ->
        if (index == large.coerceIn(0, count - 1)) main
        else (start + next++ * ((if (beside) small.height else small.width) + gap)).let { at ->
            if (beside) IntRect(main.right + gap, at, main.right + gap + small.width, at + small.height)
            else IntRect(at, main.bottom + gap, at + small.width, main.bottom + gap + small.height)
        }
    }
}

private fun grid(count: Int, columns: Int, stage: IntSize, gap: Int): IntSize {
    val rows = (count + columns - 1) / columns
    return fitted((stage.width - gap * (columns - 1)) / columns, (stage.height - gap * (rows - 1)) / rows)
}

/** The size of a wide picture in this space. */
internal fun fitted(width: Int, height: Int): IntSize {
    val used = min(width.toFloat(), height * WIDE).coerceAtLeast(0f)
    return IntSize(used.roundToInt(), (used / WIDE).roundToInt())
}

/**
 * What is worth loading for a picture that is [pixels] high, best first: nothing that would only be made smaller again.
 * [most] is the viewer's own limit in lines, or 0 for none.
 */
internal fun worthLoading(all: List<TwitchQuality>, pixels: Int, most: Int = 0): List<TwitchQuality> {
    val video = all.filter { !it.audioOnly && it.height != null }.ifEmpty { return all }
    val allowed = video.filter { most <= 0 || it.height!! <= most }.ifEmpty { listOf(video.minBy { it.height!! }) }
    // A little larger than its lines looks as good.
    val enough = allowed.map { it.height!! }.filter { it >= pixels * .87f }.minOrNull() ?: return allowed
    return allowed.filter { it.height!! <= enough }
}

/** Scales a per-tile volume (0..100) against the master volume (0..100). Non-zero inputs never silently round to 0. */
internal fun mixedVolume(master: Int, tileMix: Int): Int {
    val m = master.coerceIn(0, 100)
    val t = tileMix.coerceIn(0, 100)
    if (m == 0 || t == 0) return 0
    return ((m * t + 50) / 100).coerceIn(1, 100)
}

/** A player for one tile. Behind an interface, so that what a tile does can be tested without Twitch and a screen. */
internal interface StreamDeck {
    /** Loads the address and returns once its picture is there. */
    suspend fun play(address: String)
    fun pause(paused: Boolean)
    fun sound(volume: Int, even: Boolean)
    /** Whether it ended or broke off. */
    fun lost(): Boolean
    /** Whether it stands still to load. */
    fun loading(): Boolean
    /** Up to where the stream is loaded. */
    fun loadedMillis(): Long
    fun captions(wanted: Boolean)
    /** Whether the graphics card decodes it, or null while that isn't known. */
    fun hardware(): Boolean? = null
    fun stop()
    fun close()
}

internal class MpvDeck(val player: MpvMediampPlayer) : StreamDeck {
    val handle = player.impl as MPVHandle
    private var lastEven: Boolean? = null

    override suspend fun play(address: String) {
        lastEven = null
        configureMediaSource(handle, bundled = true)
        // Live only, and nobody rewinds here, so nothing that was played is kept.
        for ((name, value) in listOf("cache-on-disk" to "no", "cache" to "yes", "demuxer-seekable-cache" to "no", "demuxer-max-bytes" to "24MiB",
            "demuxer-max-back-bytes" to "0", "sid" to "no", "network-timeout" to "15", "demuxer-lavf-o" to "", "loop-file" to "no", "vid" to "auto",
            "video-scale-x" to "1", "video-scale-y" to "1", "video-pan-x" to "0", "video-pan-y" to "0")) handle.setPropertyString(name, value)
        handle.setPropertyBoolean("mute", true)
        val before = player.currentPositionMillis.value
        player.playUri(address)
        player.currentPositionMillis.first { it > 0 && it != before }
        while (handle.getPropertyString("vo-configured") != "yes") delay(30)
        // The first frame still has to be drawn.
        delay(120)
    }

    override fun pause(paused: Boolean) { if (paused) player.pause() else player.play() }

    override fun sound(volume: Int, even: Boolean) {
        if (volume > 0) {
            if (even != lastEven) {
                handle.setPropertyString("af", if (even) EVEN_SOUND else "")
                lastEven = even
            }
            handle.setPropertyString("volume", volume.toString())
        }
        handle.setPropertyBoolean("mute", volume <= 0)
    }

    override fun lost() = player.state.value.let { it.errorOrNull != null || it.mediaStatus == MediaStatus.Ended || it.mediaStatus == MediaStatus.Idle }
    override fun loading() = player.state.value.isBuffering
    override fun loadedMillis() = ((handle.getPropertyString("demuxer-cache-time")?.toDoubleOrNull() ?: 0.0) * 1_000).toLong()
    override fun captions(wanted: Boolean) { showCaptions(handle, wanted) }
    override fun hardware() = onGraphicsCard(handle.getPropertyString("hwdec-current"))
    override fun stop() { if (player.state.value.mediaStatus != MediaStatus.Idle) player.stopPlayback() }
    override fun close() = player.close()
}

/**
 * The players of all tiles. One that is no longer needed is kept: a new one has to set up its own graphics first, which
 * would hold up every picture for a tenth of a second.
 */
internal class StreamDecks(private val make: () -> StreamDeck) : AutoCloseable {
    private val all = mutableSetOf<StreamDeck>()
    private var spare: StreamDeck? = null
    private var closed = false

    fun take(): StreamDeck = spare?.also { spare = null } ?: own(make())

    /** From now on this one is closed with the others. */
    fun own(deck: StreamDeck): StreamDeck { check(!closed); all += deck; return deck }

    fun give(deck: StreamDeck) {
        if (closed) return
        deck.stop()
        if (spare == null) spare = deck else { all -= deck; deck.close() }
    }

    override fun close() {
        closed = true
        spare = null
        all.forEach { it.close() }
        all.clear()
    }
}

/** One of several streams. It keeps itself running, in a quality that fits how large it is shown. */
@Stable
internal class StreamTile(
    val media: TwitchMedia,
    private val decks: StreamDecks,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    val play get() = media.play
    val item get() = play.item
    val now = ChannelNow()
    /** The player with the picture. */
    var shown by mutableStateOf<StreamDeck?>(null)
        private set
    /** Another one that is about to take its place, drawn behind it until its picture is there. */
    var coming by mutableStateOf<StreamDeck?>(null)
        private set
    var quality by mutableStateOf<TwitchQuality?>(null)
        private set
    /** Why there is no picture, once that is known. */
    var problem by mutableStateOf<String?>(null)
        private set
    /** How high the picture is on the screen, in pixels. */
    var pixels by mutableIntStateOf(0)
    var most by mutableIntStateOf(0)
    var volume by mutableIntStateOf(0)
    /** Independent per-tile volume (0..100), scaled by the master volume. */
    var mixVolume by mutableIntStateOf(100)
    var mixMuted by mutableStateOf(true)
    internal var lastNonZeroMixVolume: Int = 100
    val effectiveMix: Int get() = if (mixMuted) 0 else mixVolume.coerceIn(0, 100)
    val tileAudible: Boolean get() = effectiveMix > 0
    var evenSound by mutableStateOf(false)
    var captions by mutableStateOf(false)
    var paused by mutableStateOf(false)
        private set
    /** Nobody sees or hears it. */
    var resting by mutableStateOf(false)
    private val auto = AutoQuality(clock)
    private var failures = 0
    private val asked = MutableStateFlow(0)
    private var answered = 0
    private var adoptedAt: Long? = null
    private val decoder = DecoderWatch(clock)

    /** Goes on with a player that already shows this stream. It is replaced soon, because it keeps much more for rewinding. */
    fun adopt(deck: StreamDeck) {
        shown = decks.own(deck)
        quality = media.quality
        adoptedAt = clock()
        auto.opened()
    }

    /** Loads it again, or tries again at once after a failure. */
    fun reload() { asked.value++ }

    /** The visible player must respond even while a replacement is opening or retrying. */
    fun pause(wanted: Boolean) {
        if (paused == wanted) return
        paused = wanted
        shown?.pause(wanted)
    }

    suspend fun run() = coroutineScope {
        launch { snapshotFlow { Triple(shown, volume, evenSound) }.collect { (deck, volume, even) -> deck?.sound(volume, even) } }
        try {
            while (true) {
                if (resting) { release(); snapshotFlow { resting }.first { !it } }
                snapshotFlow { pixels }.first { it > 0 }
                val next = if (shown == null) Next.Load else watch()
                when (next) {
                    Next.Rest -> continue
                    Next.Lost -> media.expire()
                    Next.Load -> {}
                }
                answered = asked.value
                try {
                    load()
                    problem = null
                    // Asked for while it was loading, so this was it.
                    answered = asked.value
                } catch (e: CancellationException) {
                    // Its own time limit is a failure like any other.
                    if (e !is TimeoutCancellationException) throw e
                    failed(null)
                } catch (e: Exception) {
                    failed(e)
                }
            }
        } finally {
            release()
        }
        @Suppress("UNREACHABLE_CODE") Unit
    }

    private suspend fun load() {
        val address = media.source { found -> auto.pick(worthLoading(found, pixels, most)) }
        val picked = media.quality
        val deck = decks.take()
        coming = deck
        try {
            withTimeout(OPEN_LIMIT) { deck.play(address) }
        } catch (e: Throwable) {
            coming = null
            decks.give(deck)
            throw e
        }
        val before = shown
        // Both at once, so that there is never a moment without a picture or with two sounds.
        before?.sound(0, false)
        shown = deck
        coming = null
        adoptedAt = null
        quality = picked
        if (paused) deck.pause(true)
        deck.sound(volume, evenSound)
        auto.opened()
        before?.let(decks::give)
    }

    private suspend fun failed(error: Exception?) {
        media.expire()
        // The old picture goes on when only another quality couldn't be opened.
        val running = shown?.lost() == false
        if (!running) {
            shown?.let { shown = null; decks.give(it) }
            problem = if (error is PlaybackUnavailable || error is HelixException) error.message else tr("Twitch playback couldn’t start. Try again.")
        }
        val wait = if (error is ChannelOffline) 60_000L else 1_000L shl failures.coerceAtMost(5)
        failures++
        if (failures > 1) media.avoidServer()
        // Someone may have asked for another try while this one was still loading.
        withTimeoutOrNull(wait) { merge(asked.filter { it != answered }, snapshotFlow { resting }.filter { it }).first() }
    }

    private enum class Next { Load, Lost, Rest }

    /** Looks after the running stream until something else has to be loaded. */
    private suspend fun watch(): Next {
        val deck = shown ?: return Next.Load
        var steady = 0
        decoder.opened()
        var fits = clock()
        var adsAt = clock()
        var pausedAt: Long? = if (paused) clock() else null
        while (true) {
            if (resting) return Next.Rest
            if (deck.lost()) return Next.Lost
            if (paused) {
                if (pausedAt == null) pausedAt = clock()
                snapshotFlow { paused && !resting }.first { !it }
                continue
            }
            pausedAt?.let {
                pausedAt = null
                fits = clock()
                auto.opened()
                // Several streams belong to now, so a long pause isn't caught up with.
                if (clock() - it > LONG_PAUSE) return Next.Load
            }
            if (asked.value != answered) { answered = asked.value; return Next.Lost }
            if (++steady >= 30) failures = 0
            adoptedAt?.let { if (clock() - it > 15_000) return Next.Load }
            val playing = quality
            val worth = worthLoading(media.qualities, pixels, most)
            if (playing != null && worth.isNotEmpty()) {
                if (auto.watch(playing, worth, deck.loading(), deck.loadedMillis())) return Next.Load
                val wanted = auto.pick(worth)
                // The window may still be changing its size. Less than now isn't urgent.
                val patience = if ((wanted?.height ?: 0) > (playing.height ?: 0)) 1_500L else 6_000L
                if (wanted?.name == playing.name) fits = clock() else if (clock() - fits > patience) return Next.Load
            } else if (clock() - fits > 60_000) return Next.Load // The addresses were given up after another quality failed.
            deck.captions(captions)
            // Such as after a long damaged part. Another player is ready behind the picture, so nothing stands still.
            if (decoder.lost(deck.hardware())) return Next.Load
            if (clock() - adsAt > (if (volume > 0) 5_000 else 15_000)) {
                adsAt = clock()
                if (media.adGotThrough()) { media.avoidServer(); media.expire(); return Next.Load }
            }
            withTimeoutOrNull(1_000) { snapshotFlow { paused || resting }.first { it } }
        }
    }

    private fun release() {
        // A player that is still loading was given back by load().
        shown?.let { shown = null; decks.give(it) }
        quality = null
    }

    private companion object {
        const val OPEN_LIMIT = 30_000L
        const val LONG_PAUSE = 10_000L
    }
}

/** Up to four live streams at once, with independent per-stream volume/mute and one focused chat. */
@Stable
internal class MultiStream(
    private val scope: CoroutineScope,
    private val decks: StreamDecks,
    private val makeTile: (TwitchMedia) -> StreamTile = { StreamTile(it, decks) },
) : AutoCloseable {
    private val list = mutableStateListOf<StreamTile>()
    private val jobs = HashMap<StreamTile, Job>()
    val tiles: List<StreamTile> get() = list
    var active by mutableStateOf<StreamTile?>(null)
        private set
    val full get() = list.size >= MULTI_MOST
    var paused by mutableStateOf(false)
        private set
    private var volume = 0
    private var evenSound = false
    private var captions = false
    private var most = 0
    private var resting = false

    fun has(item: HelixItem) = list.any { it.item.login.equals(item.login, true) }

    /** Null when it is already there or there is no space left. */
    fun add(item: HelixItem): StreamTile? {
        if (full || item.login.isBlank() || has(item)) return null
        return start(TwitchMedia(TwitchPlay(item)), list.size)
    }

    /** A disk cache belongs to the single player and its monitor. A tile can keep its first deck indefinitely. */
    fun adopt(media: TwitchMedia, deck: StreamDeck): Boolean {
        if (media.disk != null) return false
        start(media, list.size, deck)
        return true
    }

    /** Another stream in the same place, such as after a raid. */
    fun replace(tile: StreamTile, item: HelixItem) {
        val at = list.indexOf(tile)
        if (at < 0 || item.login.isBlank()) return
        list.firstOrNull { it !== tile && it.item.login.equals(item.login, true) }?.let { existing ->
            if (active === tile) active = existing
            if (tile.tileAudible && !existing.tileAudible) {
                existing.mixMuted = false
                existing.mixVolume = tile.mixVolume.coerceIn(1, 100)
                existing.lastNonZeroMixVolume = tile.lastNonZeroMixVolume.coerceIn(1, 100)
            }
            remove(tile)
            return
        }
        val wasActive = active === tile
        val oldMuted = tile.mixMuted
        val oldVolume = tile.mixVolume
        val oldLast = tile.lastNonZeroMixVolume
        stop(tile)
        val next = start(TwitchMedia(TwitchPlay(item)), at)
        next.mixMuted = oldMuted
        next.mixVolume = oldVolume
        next.lastNonZeroMixVolume = oldLast
        if (wasActive) active = next
        share()
    }

    private fun start(media: TwitchMedia, at: Int, deck: StreamDeck? = null): StreamTile {
        val tile = makeTile(media)
        deck?.let(tile::adopt)
        val first = list.isEmpty()
        tile.mixMuted = !first
        tile.mixVolume = 100
        tile.lastNonZeroMixVolume = 100
        list.add(at, tile)
        if (active == null) active = tile
        share()
        jobs[tile] = scope.launch { tile.run() }
        return tile
    }

    fun remove(tile: StreamTile) {
        val at = list.indexOf(tile)
        if (at < 0) return
        val wasOnlyAudible = tile.tileAudible && list.count { it.tileAudible } == 1
        stop(tile)
        if (active === tile) active = list.getOrNull(at.coerceAtMost(list.lastIndex))
        if (list.size == 1) {
            // With one stream left, per-tile controls hide so the master volume slider controls it at full range.
            val lone = list.single()
            lone.mixMuted = false
            lone.mixVolume = 100
            lone.lastNonZeroMixVolume = 100
        } else if (wasOnlyAudible) {
            active?.let { next ->
                next.mixMuted = false
                if (next.mixVolume <= 0) next.mixVolume = next.lastNonZeroMixVolume.coerceIn(1, 100)
            }
        }
        share()
    }

    private fun stop(tile: StreamTile) {
        list.remove(tile)
        jobs.remove(tile)?.cancel()
    }

    /** Focuses [tile] for chat and Focus layout. Moves sound only when the previously active tile was the sole audible stream. */
    fun activate(tile: StreamTile) {
        if (tile !in list || active === tile) return
        val prev = active
        val wasSoloActive = prev != null && prev.tileAudible && list.count { it.tileAudible } == 1
        active = tile
        if (wasSoloActive) {
            list.forEach { other ->
                if (other === tile) {
                    other.mixMuted = false
                    if (other.mixVolume <= 0) other.mixVolume = other.lastNonZeroMixVolume.coerceIn(1, 100)
                } else {
                    other.mixMuted = true
                }
            }
        }
        share()
    }

    /** Focuses [tile] and solos its audio, muting all other tiles (used by keys 1–4). */
    fun solo(tile: StreamTile) {
        if (tile !in list) return
        active = tile
        list.forEach { other ->
            if (other === tile) {
                other.mixMuted = false
                if (other.mixVolume <= 0) other.mixVolume = other.lastNonZeroMixVolume.coerceIn(1, 100)
            } else {
                other.mixMuted = true
            }
        }
        share()
    }

    /** Adjusts [tile]'s independent mix level (0..100) without disturbing other tiles or active chat focus. */
    fun setTileVolume(tile: StreamTile, level: Int) {
        if (tile !in list) return
        val clamped = level.coerceIn(0, 100)
        if (clamped == 0) {
            tile.mixVolume = 0
            tile.mixMuted = true
        } else {
            tile.mixVolume = clamped
            tile.lastNonZeroMixVolume = clamped
            tile.mixMuted = false
        }
        share()
    }

    /** Toggles [tile]'s independent mute state, restoring its previous non-zero volume on unmute. */
    fun toggleTileMute(tile: StreamTile) {
        if (tile !in list) return
        if (tile.tileAudible) {
            tile.lastNonZeroMixVolume = tile.mixVolume.coerceIn(1, 100)
            tile.mixMuted = true
        } else {
            tile.mixMuted = false
            if (tile.mixVolume <= 0) tile.mixVolume = tile.lastNonZeroMixVolume.coerceIn(1, 100)
        }
        share()
    }

    /** True when the user has customized per-tile volumes or is listening to more than one stream. */
    val hasCustomMix: Boolean
        get() = list.count { it.tileAudible } > 1 ||
            list.any { it.mixVolume != 100 } ||
            (active != null && !active!!.tileAudible)

    /** Resets all tiles to 100% and solos the active tile. */
    fun resetMix() {
        list.forEach { tile ->
            tile.mixVolume = 100
            tile.lastNonZeroMixVolume = 100
            tile.mixMuted = tile !== active
        }
        share()
    }

    fun pause(wanted: Boolean) { paused = wanted; share() }

    fun set(volume: Int, evenSound: Boolean, captions: Boolean, most: Int) {
        this.volume = volume
        this.evenSound = evenSound
        this.captions = captions
        this.most = most
        share()
    }

    /** While the window can't be seen, only audible tiles and the active tile stay running. */
    fun rest(wanted: Boolean) { resting = wanted; share() }

    private fun share() = list.forEach { tile ->
        val focused = tile === active
        val level = mixedVolume(volume, tile.effectiveMix)
        tile.volume = level
        tile.evenSound = evenSound && level > 0
        tile.captions = captions && focused
        tile.most = most
        tile.pause(paused)
        tile.resting = resting && !focused && level <= 0
    }

    override fun close() {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        list.clear()
        active = null
        decks.close()
    }
}
