package thysttv

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assume.assumeTrue
import org.openani.mediamp.mpv.MPVHandle
import org.openani.mediamp.mpv.MpvMediampPlayer
import org.openani.mediamp.playUri
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private fun requireTwitch() =
    assumeTrue("Set THYSTTV_LIVE_SMOKE=1 to check against the real Twitch service", System.getenv("THYSTTV_LIVE_SMOKE") == "1")

/**
 * Opt-in: plays whatever is popular right now, signed out. Output names no channel and no playlist URL.
 * Each scenario has its own class, so Gradle runs them at the same time.
 */
abstract class TwitchPlayback {
    /** Not the folder of a ThystTV that may be running on this PC. */
    internal val folder: Path by lazy { Files.createTempDirectory("thysttv-smoke").also { it.toFile().deleteOnExit() } }

    internal fun play(limitMillis: Long = 45_000, players: Int = 1, block: suspend CoroutineScope.(List<MpvMediampPlayer>) -> Unit) = runBlocking {
        requireTwitch()
        withContext(Dispatchers.Main) {
            // The player belongs to one event thread. Without a window, AWT would end that thread whenever it is idle.
            val awake = launch { while (true) delay(200) }
            preparePlayer()
            val opened = List(players) { MpvMediampPlayer(Any(), coroutineContext) { it.option("ao", "null") } }
            try { withTimeout(limitMillis) { block(opened) } } finally { opened.forEach { it.close() }; awake.cancel() }
        }
    }

    internal suspend fun open(player: MpvMediampPlayer, play: TwitchPlay, quality: String = "480p", start: Long = 0, rewind: RewindKeep = RewindKeep.Memory): TwitchMedia {
        val handle = player.impl as MPVHandle
        val media = TwitchMedia(play)
        val began = System.nanoTime()
        media.opened(start)
        configureMediaSource(handle, bundled = true)
        configureNetworkPlayback(handle, play, rewind, folder)
        player.playUri(media.source(quality), startPositionMillis = start)
        player.currentPositionMillis.first { it > start + 500 }
        println("[smoke] ${play.item.kind} ${media.quality?.name} playing after ${(System.nanoTime() - began) / 1_000_000} ms, of ${media.qualities.map { it.name }}")
        return media
    }

}

class TwitchBrowsingTest {
    /** Every list the app offers, with options, against the real service. Output names nobody. */
    @Test fun everyListLoadsAndGoesOn() = runBlocking<Unit> {
        requireTwitch()
        val gql = TwitchGql()
        val options = BrowseOptions(languages = setOf("EN"), tags = setOf("English"), videos = VideoOrder.Views, type = VideoType.Broadcasts, clips = ClipPeriod.Week)
        val channel = gql.streams().items.first().broadcasterId
        // The biggest single stream can be a lone event in a category with no English streams.
        // Exercise category pagination with the most popular category across all channels.
        val game = gql.games().items.first().id
        val lists = mapOf<String, suspend (String?) -> CatalogRows>(
            "popular" to { gql.streams(after = it) },
            "popular, filtered" to { gql.streams(options = options.copy(streams = StreamOrder.Recent), after = it) },
            "categories" to { gql.games(it) },
            "category live" to { gql.streams(game, options, it) },
            "category videos" to { gql.gameVideos(game, options, it) },
            "category clips" to { gql.gameClips(game, options, it) },
            "found channels" to { gql.search("chess", it) },
            "found categories" to { gql.searchGames("craft", it) },
            "found streams" to { gql.searchStreams("chess", it) },
            "found videos" to { gql.searchVideos("chess", it) },
        )
        lists.map { (name, load) ->
            async {
                val first = load(null)
                assertTrue(first.items.isNotEmpty(), name)
                val next = assertNotNull(first.next, name)
                val second = load(next)
                val fresh = second.items.map { it.id } - first.items.map { it.id }.toSet()
                println("[smoke] $name: ${first.items.size}, then ${second.items.size}, of which ${fresh.size} are new")
                assertTrue(fresh.isNotEmpty(), "$name goes on")
            }
        }.awaitAll()
        // These can rightly be empty for one channel; they only have to be understood.
        val videos = gql.videos(channel, options).items
        val clips = gql.clips(channel, options).items
        assertTrue(clips.all { it.broadcasterId == channel })
        val about = assertNotNull(gql.about(channel))
        assertTrue(gql.streams().items.take(5).any { gql.similar(it.login).isNotEmpty() }, "Similar channels")
        assertEquals("GLOBALS", assertNotNull(gql.emoteOrigin("25")).type)
        val team = gql.streams().items.firstNotNullOfOrNull { gql.about(it.broadcasterId)?.team }
        val members = team?.let { gql.team(it.first).items.size }
        val followed = gql.streams().items.map { it.broadcasterId }
        val fresh = gql.newVideos(followed)
        assertEquals(fresh.sortedByDescending { it.startedAt ?: 0 }, fresh)
        println("[smoke] channel: ${videos.size} videos, ${clips.size} clips, ${about.panels.size} panels, ${about.links.size} links; team of $members; " +
            "${fresh.size} new videos, ${gql.lastLive(followed).size} of ${followed.size} last live, ${gql.searchTags("spe").size} tags")
        assertTrue(fresh.isNotEmpty() && gql.lastLive(followed).isNotEmpty() && gql.searchTags("spe").isNotEmpty())
    }
}

class TwitchLiveRewindTest : TwitchPlayback() {
    /** Ads can come first and last a minute, so several streams start at once and the first to finish decides. */
    @Test fun liveStreamPlaysAndRewinds() = play(limitMillis = 75_000, players = 4) { players ->
        val streams = TwitchGql().streams().items
        val done = CompletableDeferred<Unit>()
        val tries = players.mapIndexed { index, player -> launch { rewind(player, streams[index]); done.complete(Unit) } }
        done.await()
        tries.forEach { it.cancel() }
    }

    private suspend fun rewind(player: MpvMediampPlayer, stream: HelixItem) {
        val handle = player.impl as MPVHandle
        val media = open(player, TwitchPlay(stream))
        suspend fun follow(until: (LiveWindow) -> Boolean): LiveWindow {
            while (true) {
                media.follow(handle, player.currentPositionMillis.value)
                if (until(media.window)) return media.window
                delay(250)
            }
        }
        // After an ad the stream's own clock is far beyond the ad's. Without one the player counts from the start, like
        // in an ad, but few ads are that long.
        val before = try { follow { it.positionMillis - it.startMillis > if (it.startMillis > 120_000) 14_000 else 33_000 } }
            finally { println("[smoke] rewinding, or stopped waiting, at ${media.window}") }
        media.seekLive(handle, before.target(13_000))
        val rewound = withTimeout(6_000) { follow { it.positionMillis < before.positionMillis - 2_000 } }
        assertEquals(before.startMillis, rewound.startMillis)
        assertTrue(rewound.behindMillis > 6_000, "Behind live: $rewound")
        val at = rewound.positionMillis
        withTimeout(6_000) { follow { it.positionMillis in at + 1_000..at + 5_000 } }
        media.seekLive(handle, media.window.target(0))
        val live = withTimeout(6_000) { follow { it.behindMillis < 7_000 } }
        println("[smoke] live before=$before rewound=$rewound live again=$live avsync=${handle.getPropertyString("avsync")}")
    }

}

class TwitchDiskRewindTest : TwitchPlayback() {
    /** The space of what is too old comes back while the player still writes to the file, and playing isn't disturbed. */
    @Test fun aLiveStreamOnDiskGivesBackItsOldestPart() = play(limitMillis = 170_000) { (player) ->
        val handle = player.impl as MPVHandle
        val media = open(player, TwitchPlay(TwitchGql().streams().items.first()), quality = "1080p60", rewind = RewindKeep.HalfHour)
        media.disk = RewindDisk(1_000, folder, step = 1024 * 1024)
        val file = Files.newDirectoryStream(folder, "*.dat").use { it.single() }
        suspend fun follow(until: () -> Boolean) { while (!until()) { media.follow(handle, player.currentPositionMillis.value); delay(500) } }
        follow { Files.size(file) - spaceTaken(file) > 4 * 1024 * 1024 }
        println("[smoke] rewind file of ${Files.size(file) shr 20} MB takes ${spaceTaken(file) shr 20} MB, window ${media.window}")
        val before = media.window
        // The oldest point that is still offered.
        media.seekLive(handle, before.startMillis)
        withTimeout(8_000) { follow { media.window.positionMillis < before.positionMillis - 15_000 } }
        val at = media.window.positionMillis
        withTimeout(8_000) { follow { media.window.positionMillis in at + 2_000..at + 8_000 } }
        println("[smoke] plays on ${media.window.behindMillis} ms behind")
        player.stopPlayback()
        withTimeout(8_000) { while (Files.exists(file)) delay(100) }
    }
}

class TwitchLiveRecordingTest : TwitchPlayback() {
    @Test fun liveStreamContinuesFromTheStartOfItsRecording() = play { (player) ->
        val gql = TwitchGql()
        val (stream, recording) = gql.streams().items.firstNotNullOf { item ->
            // Some channels keep their recordings for subscribers.
            gql.recording(item.login, item.id)?.takeIf {
                it.lengthMillis > 600_000 && try { TwitchStreams(gql).video(it.videoId); true } catch (_: PlaybackUnavailable) { false }
            }?.let { item to it }
        }
        val play = TwitchPlay(HelixItem(HelixKind.VIDEO, recording.videoId, "Recording", broadcasterId = stream.broadcasterId, login = stream.login,
            vodDurationMillis = recording.lengthMillis), 0L, stream)
        val media = open(player, play)
        val started = player.currentPositionMillis.value
        println("[smoke] recording of ${recording.lengthMillis / 60_000} min started at $started, player length ${player.mediaProperties.value?.durationMillis}")
        assertTrue(started < 10_000, "Starts at the beginning, not at $started")
        assertTrue(media.duration(player.mediaProperties.value?.durationMillis) >= recording.lengthMillis)
        suspend fun arrives(target: Long) {
            val position = withTimeout(12_000) { player.currentPositionMillis.first { it in target + 300..target + 15_000 } }
            println("[smoke] recording at $position for $target")
        }
        // Further than the player has loaded, back again, and opening directly at a later point.
        val later = recording.lengthMillis / 2
        media.seek(this, player.impl as MPVHandle, later)
        arrives(later)
        media.seek(this, player.impl as MPVHandle, 60_000)
        arrives(60_000)
        player.stopPlayback()
        open(player, play, start = later + 60_000)
        arrives(later + 60_000)
    }

}

class TwitchVideoTest : TwitchPlayback() {
    @Test fun finishedVideoResumesSeeksAndShowsItsChat() = play { (player) ->
        val gql = TwitchGql()
        val video = gql.streams().items.firstNotNullOf { stream -> finishedVideo(gql, stream.broadcasterId) }
        val duration = assertNotNull(video.vodDurationMillis)
        val start = duration / 3
        val media = open(player, TwitchPlay(video), start = start)
        // Some recordings have gaps, so the player's own clock can be minutes ahead.
        val reaching = launch { player.currentPositionMillis.collect { media.reached(it) } }
        media.look(player.impl as MPVHandle, start)
        delay(1_000)
        println("[smoke] video of $duration ms opened at ${media.position.value} for $start, player at ${player.currentPositionMillis.value} of ${player.mediaProperties.value?.durationMillis}")
        assertTrue(media.position.value in start..start + 15_000)
        assertTrue(abs((player.mediaProperties.value?.durationMillis ?: 0) - duration) < 60_000)
        val chat = VodChat { offset, cursor -> gql.comments(video.id, offset, cursor) }
        val following = launch { chat.follow { media.position.value } }
        chat.state.first { it.online }
        val target = duration / 2
        media.seek(this, player.impl as MPVHandle, target)
        media.position.first { it in target + 300..target + 15_000 }
        delay(3_000)
        val now = media.position.value
        val lines = chat.state.value.lines
        println("[smoke] video chat after seeking: ${lines.size} messages, status ${chat.state.value.status}")
        assertTrue(lines.all { (it.replayPositionMs ?: 0) <= now + 500 }, "No message from later in the video")
        assertEquals(lines.size, lines.map { it.id }.distinct().size)
        following.cancel()
        reaching.cancel()
    }

    /** Skip subscriber-only and still running recordings. */
    private suspend fun finishedVideo(gql: TwitchGql, channelId: String): HelixItem? {
        val video = gql.videos(channelId).items.drop(1).firstOrNull { (it.vodDurationMillis ?: 0) > 30 * 60_000 } ?: return null
        return try {
            TwitchStreams(gql).video(video.id)
            video.takeIf { gql.comments(it.id, 60).lines.isNotEmpty() }
        } catch (_: PlaybackUnavailable) { null }
    }
}

class TwitchClipTest : TwitchPlayback() {
    @Test fun clipPlays() = play { (player) ->
        val gql = TwitchGql()
        val clip = gql.streams().items.firstNotNullOf { stream -> gql.clips(stream.broadcasterId).items.firstOrNull { (it.vodDurationMillis ?: 0) > 5_000 } }
        open(player, TwitchPlay(clip))
        assertTrue((player.mediaProperties.value?.durationMillis ?: 0) > 4_000)
    }
}

/** Opt-in: every signed-out list, live chat and emote images. */
class TwitchLiveDataTest {
    private val gql = TwitchGql()
    private fun check(block: suspend CoroutineScope.() -> Unit) = runBlocking { requireTwitch(); withTimeout(40_000, block) }

    @Test fun everySignedOutListReturnsItems() = check {
        val streams = gql.streams().items
        assertTrue(streams.size > 10 && streams.all { it.live && it.login.isNotBlank() && it.thumbnail.isNotBlank() })
        val games = gql.games().items
        assertTrue(games.size > 10)
        assertTrue(gql.streams(games.first().id).items.isNotEmpty())
        val channel = streams.first()
        assertTrue(gql.search(channel.login).items.any { it.login == channel.login })
        assertTrue(gql.searchGames(games.first().title).items.isNotEmpty())
        assertNotNull(gql.channel(channel.login))
        val live = gql.live(streams.take(3).map { it.broadcasterId })
        assertTrue(live.size >= 2, "Followed channels that are live: ${live.size}")
        val videos = streams.take(6).flatMap { gql.videos(it.broadcasterId).items }
        assertTrue(videos.isNotEmpty())
        assertEquals(videos.first().id, gql.video(videos.first().id)?.id)
        val clips = streams.take(6).flatMap { gql.clips(it.broadcasterId).items }
        assertTrue(clips.isNotEmpty())
        assertEquals(clips.first().id, gql.clip(clips.first().id)?.id)
        // Most videos keep to one category, so look at several at once.
        val chapters = videos.groupBy { it.broadcasterId }.values.flatMap { it.take(5) }.map { async { gql.chapters(it.id) } }.awaitAll()
        println("[smoke] ${chapters.count { it.isNotEmpty() }} of ${chapters.size} videos have chapters")
        assertTrue(chapters.any { it.size > 1 })
        println("[smoke] ${streams.size} streams, ${games.size} games, ${videos.size} videos, ${clips.size} clips, ${clips.count { it.sourceVodId.isNotEmpty() }} with a source video")
    }

    @Test fun plansOfManyChannelsArriveAtOnce() = check {
        val gql = TwitchGql()
        val first = gql.streams()
        val channels = (first.items + gql.streams(after = first.next).items).map { it.broadcasterId }
        val plans = gql.schedule(channels)
        println("[smoke] ${channels.size} channels have announced ${plans.size} streams, ${plans.count { it.channel.gameName.isNotEmpty() }} with a category")
        assertTrue(plans.map { it.channel.id }.distinct().size >= 3)
        assertTrue(plans.any { it.startsAt > System.currentTimeMillis() + 7 * 86_400_000L }, "Next week too")
    }

    @Test fun highlightsOfARecordingAreFound() = check {
        val gql = TwitchGql()
        val video = gql.streams().items.firstNotNullOf { stream ->
            gql.videos(stream.broadcasterId).items.drop(1).firstOrNull { (it.vodDurationMillis ?: 0) in 3_600_000..14_400_000 && gql.comments(it.id, 600).lines.isNotEmpty() }
        }
        // Pages have to start at or before what was asked for, or silence would be taken for granted.
        val first = gql.comments(video.id, 1_800).lines.mapNotNull { it.replayPositionMs }.min()
        val requests = java.util.concurrent.atomic.AtomicInteger()
        val pages = java.util.concurrent.atomic.AtomicInteger()
        val highlights = ChatHighlights(pages = { requests.incrementAndGet(); pages.addAndGet(it.size); gql.commentPages(video.id, it) })
        val began = System.nanoTime()
        withTimeoutOrNull(30_000) { highlights.load(video.vodDurationMillis!!) }
        val found = highlights.state.value
        println("[smoke] highlights of ${video.vodDurationMillis!! / 60_000} min: ${(found.done * 100).toInt()}% with $pages pages in $requests requests in ${(System.nanoTime() - began) / 1_000_000} ms, page at 1800 s starts at ${first / 1000} s, ${found.moments.map { "${it.positionMillis / 1000} s ${it.times}x" }}")
        assertFalse(found.failed)
        assertTrue(found.done > .3f && found.curve.isNotEmpty())
    }

    @Test fun qualitiesArriveThroughAnHttpProxyWithAPassword() = check {
        val login = gql.streams().items.first().login
        TestProxy(connects = true).use { proxy ->
            val settings = PlaylistProxy(proxyToken = true, proxyPlaylist = true, host = "127.0.0.1", port = proxy.port, user = "viewer", password = "p:ss")
            assertTrue(TwitchStreams(proxy = { settings }) { error("Not asked directly") }.live(login).isNotEmpty())
            val reached = proxy.asked.filter { it.second != null }.map { it.first.substringAfter(' ').substringBefore(':') }
            assertEquals(setOf("gql.twitch.tv", "usher.ttvnw.net"), reached.toSet())
        }
    }

    @Test fun channelEventsArriveSignedOut() = check {
        val stream = gql.streams().items.first()
        val event = channelEvents(stream.broadcasterId).first { it is ChannelEvent.Viewers } as ChannelEvent.Viewers
        println("[smoke] channel events report ${event.count} viewers, the list said ${stream.viewers}")
        assertTrue(event.count > 0)
    }

    @Test fun liveChatConnectsAndEmotesDecode() = check {
        val stream = gql.streams().items.first()
        val assets = loadChatAssets(stream.broadcasterId, services = EmoteService.entries.toSet())
        println("[smoke] ${assets.emotes.size} third-party emotes, ${assets.badges.size} badges")
        assertTrue(assets.emotes.size > 50 && assets.badges.size > 50)
        val state = anonymousChat(stream.login, history = ::recentMessages).first { it.online && it.lines.size >= 10 }
        println("[smoke] chat joined with ${state.lines.size} messages, ${state.lines.count { it.badges.isNotEmpty() }} with badges")
        val urls = listOf("7tv", "betterttv", "frankerfacez").mapNotNull { host -> assets.emotes.values.firstOrNull { host in it.url }?.url } +
            assets.badges.values.first() + "https://static-cdn.jtvnw.net/emoticons/v2/25/default/dark/2.0"
        for (url in urls) assertNotNull(ChatImages.decode(assertNotNull(webBytes(java.net.URI(url), 1_000_000), "Loads $url")), "Decodes $url")
        val sample = assets.emotes.values.map { it.url }.filter { "7tv" in it }.take(40)
        val loaded = sample.mapNotNull { ChatImages.load(it) }
        val animated = loaded.count { it.animated }
        println("[smoke] ${loaded.size} of ${sample.size} 7TV emotes decoded, $animated animated, ${loaded.maxOf { it.frames.size }} frames at most")
        assertTrue(animated > 0)
    }

    @Test fun sevenTvStylesAndLiveEmotes() = check {
        val stream = gql.streams().items.first { channel -> loadChatAssets(channel.broadcasterId, services = EmoteService.entries.toSet()).sevenTv?.owner != null }
        val set = sevenTvChannel(stream.broadcasterId, ::publicJson)!!
        // 7TV answers a subscription with an acknowledgement; closing the connection would make the flow try again.
        val socket = JdkChatSocket(chatClient, java.net.URI("wss://events.7tv.io/v3"))
        val answers = socket.use {
            assertTrue("heartbeat_interval" in it.frames.receive())
            it.send("""{"op":35,"d":{"type":"emote_set.update","condition":{"object_id":"${set.id}"}}}""")
            generateSequence(0) { n -> n + 1 }.take(5).map { _ -> kotlinx.coroutines.runBlocking { socket.frames.receive() } }.first { "\"op\":5" in it }
        }
        assertTrue(set.id in answers, answers)
        val lines = anonymousChat(stream.login, history = ::recentMessages).first { it.online && it.lines.size >= 30 }.lines
        val ids = lines.map { it.userId }.distinct()
        kotlinx.coroutines.coroutineScope {
            var asked = 0
            val people = SevenTvPeople(this, post = { body -> asked++; webRequest(java.net.URI("https://7tv.io/v4/gql"), body = body, limit = 4 shl 20).also { assertEquals(200, it.status) }.let { kotlinx.serialization.json.Json.parseToJsonElement(it.body) }.also { assertTrue("errors" !in it.toString(), it.toString().take(300)) } }, gapMillis = 100)
            people.seen(ids + "71092938")
            while (people["71092938"] == null) kotlinx.coroutines.delay(50)
            val styles = ids.mapNotNull { people[it] }
            println("[smoke] ${set.emotes.size} 7TV emotes; ${styles.size} of ${ids.size} chatters use 7TV, ${styles.count { it.paint != null }} with a paint, ${styles.count { it.emotes.isNotEmpty() }} with own emotes, in $asked requests")
            val style = people["71092938"]!!
            val pictures = listOfNotNull(style.badge) + style.paint?.layers.orEmpty().filterIsInstance<PaintLayer.Picture>().map { it.url }
            for (url in pictures) assertNotNull(ChatImages.load(url), "Loads $url")
        }
    }
}

class TwitchLiveDownloadTest : TwitchPlayback() {
    /** Saves part of a real recording and of a running stream, then plays both files like any local video. */
    @Test fun savedFilesPlayAndSeek() = play(limitMillis = 100_000) { (player) ->
        val folder = java.nio.file.Files.createTempDirectory("thysttv-saved")
        val work = CoroutineScope(Dispatchers.IO)
        try {
            val gql = TwitchGql()
            val downloads = TwitchDownloads(work)
            val popular = gql.streams().items
            val videos = popular.take(6).mapNotNull { gql.recording(it.login, it.id)?.takeIf { found -> found.lengthMillis > 900_000 }?.let { found -> it to found.videoId } }
            val part = videos.take(3).map { (stream, id) ->
                downloads.start(DownloadRequest(HelixItem(HelixKind.VIDEO, id, "Saved", broadcasterId = stream.broadcasterId, login = stream.login), "360p", 300_000, 420_000), folder)
            }
            val live = popular.take(3).map { downloads.start(DownloadRequest(it, "360p", wait = true), folder) }
            withTimeout(60_000) { while (live.none { it.savedMillis > 30_000 } || part.none { it.status == DownloadStatus.Done }) delay(200) }
            // One finished video is enough; a busy chat can keep the others going for a while.
            part.forEach(downloads::stop)
            live.forEach(downloads::stop)
            val stopping = System.nanoTime()
            withTimeoutOrNull(10_000) { while (downloads.active > 0) delay(100) }
            println("[smoke] recordings stopped after ${(System.nanoTime() - stopping) / 1_000_000} ms")
            assertEquals(emptyList(), live.filter { it.active }.map { "${it.status} after ${it.savedMillis} ms" }, "Recordings end soon after being stopped")
            val saved = part.first { it.status == DownloadStatus.Done }
            for (download in listOf(saved, live.filter { it.status == DownloadStatus.Done }.maxBy { it.savedMillis })) {
                val file = LocalVideo.open(assertNotNull(download.file))
                val handle = player.impl as MPVHandle
                configureMediaSource(handle, bundled = false)
                configureNetworkPlayback(handle, null)
                player.playUri(file.uri)
                player.currentPositionMillis.first { it > 500 }
                val length = assertNotNull(player.mediaProperties.value?.durationMillis)
                println("[smoke] saved ${if (download.live) "stream" else "video"} ${download.extension} ${download.quality}, ${sizeText(download.bytes)}, " +
                    "${download.savedMillis} ms, player length $length, chat ${download.chatFile != null}, ${download.message}")
                assertTrue(abs(length - download.savedMillis) < 4_000, "The whole file is one continuous video")
                player.seekTo(length - 8_000)
                withTimeout(6_000) { player.currentPositionMillis.first { it in length - 9_000..length - 4_000 } }
                player.stopPlayback()
            }
            val chat = ImportedChatReplay.open(assertNotNull(saved.chatFile), images = true)
            println("[smoke] ${chat.messageCount} saved chat messages")
            assertTrue(chat.visible(chat.window(100_000)).isNotEmpty())
        } finally {
            work.coroutineContext[kotlinx.coroutines.Job]!!.let { it.cancel(); it.join() }
            folder.toFile().deleteRecursively()
        }
    }
}
