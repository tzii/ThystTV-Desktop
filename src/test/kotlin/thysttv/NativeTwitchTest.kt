package thysttv

import kotlinx.coroutines.*
import java.nio.file.Files
import kotlin.test.*

class NativeTwitchTest {
    private val stream = HelixItem(HelixKind.STREAM, "7", "Sample", "Art · Drawing", "35", "sample", 213, live = true)
    private val video = HelixItem(HelixKind.VIDEO, "42", "A recording", "Sample", "35", "sample", vodDurationMillis = 600_000)
    private val clip = HelixItem(HelixKind.CLIP, "Nice-Clip_1", "A clip", "Sample", "35", "sample", sourceVodId = "42", sourceOffsetMillis = 90_000)

    @Test fun onlyPlayableItemsOpenInTheNativePlayer() {
        assertTrue(assertNotNull(TwitchPlay.from(stream)).live)
        assertNotNull(TwitchPlay.from(clip))
        assertNull(TwitchPlay.from(stream.copy(kind = HelixKind.CHANNEL, live = false)))
        assertNull(TwitchPlay.from(video.copy(id = "42/../1")))
        assertNull(TwitchPlay.from(stream.copy(login = "a b")))
        assertNull(TwitchPlay.from(HelixItem(HelixKind.GAME, "1", "Art")))
        assertTrue(TwitchPlay(video).keepsPosition)
        assertFalse(TwitchPlay(video, returnLive = stream).keepsPosition, "A rewound live stream leaves no resume point")
    }

    private fun cache(start: Int, end: Int) = """{"cache-end":$end.0,"seekable-ranges":[{"start":$start.0,"end":$end.0}]}"""

    @Test fun liveWindowStaysInsideThePartWithoutAClockJump() {
        var now = 0L
        val timeline = LiveTimeline { now }
        fun play(from: Long, seconds: Int, state: (Long) -> String): LiveWindow {
            var window = LiveWindow()
            repeat(seconds) { window = timeline.update(state(from + it * 1_000L), from + it * 1_000L); now += 1_000 }
            return window
        }
        // Two ads, each starting its own clock at zero. mpv keeps reporting the longer first range.
        assertEquals(LiveWindow(0, 18_000, 13_000), play(0, 14) { cache(0, 18) })
        val second = play(0, 10) { """{"cache-end":12.0,"seekable-ranges":[{"start":0.0,"end":18.0}]}""" }
        assertEquals(12_000, second.endMillis, "The end is the newest data, not the longest range")
        // Then the stream, two hours in.
        var window = play(7_200_000, 40) { cache(0, (it / 1000 + 4).toInt()) }
        assertEquals(LiveWindow(7_200_000, 7_243_000, 7_239_000), window)
        assertTrue(window.atLive)
        assertEquals(7_200_000, window.target(500_000), "Never back into the ad")
        assertEquals(7_239_000, window.target(0), "Live keeps a little distance from the newest data")
        // A rewind moves the clock on purpose.
        timeline.seeking(7_210_000)
        window = timeline.update(cache(0, 7_244), 7_210_400)
        assertEquals(LiveWindow(7_200_000, 7_244_000, 7_210_400, wentBack = true), window)
        assertFalse(window.atLive)
        now += 500
        assertEquals(7_205_000, timeline.update(cache(7_205, 7_244), 7_210_900).startMillis, "Dropped data moves the start")
        val noEnd = """{"seekable-ranges":[{"start":0.0,"end":18.0},{"start":7205.0,"end":7244.5}]}"""
        assertEquals(LiveWindow(7_205_000, 7_244_500, 7_210_950, wentBack = true), timeline.update(noEnd, 7_210_950), "Some streams only report ranges")
        for (bad in listOf(null, "", "{", "[]", """{"seekable-ranges":[{"start":"x"}]}"""))
            assertEquals(0, timeline.update(bad, 7_211_000).availableMillis)
    }

    @Test fun anAdDoesNotLookHoursBehindWhenTheStreamIsLoadedBehindIt() {
        var now = 0L
        val timeline = LiveTimeline { now }
        timeline.update("""{"cache-end":15.0,"seekable-ranges":[{"start":0.0,"end":15.0}]}""", 1_000)
        now += 1_000
        for (state in listOf("""{"cache-end":86990.0,"seekable-ranges":[{"start":0.0,"end":86990.0}]}""", """{"seekable-ranges":[{"start":0.0,"end":86990.0}]}"""))
            assertEquals(LiveWindow(1_000, 2_000, 2_000, valid = false), timeline.update(state, 2_000))
    }

    @Test fun aShortRewindKeepsTheWholeWindow() {
        var now = 0L
        val timeline = LiveTimeline { now }
        val state = """{"cache-end":7220.0,"seekable-ranges":[{"start":7200.0,"end":7220.0}]}"""
        timeline.update(state, 7_200_000)
        repeat(14) { now += 1_000; timeline.update(state, 7_201_000L + it * 1_000) }
        timeline.seeking(7_211_000)
        // The player still reports the place it is leaving, which is close to the target.
        now += 100
        assertEquals(7_200_000, timeline.update(state, 7_214_100).startMillis)
        now += 250
        assertEquals(LiveWindow(7_200_000, 7_220_000, 7_211_000), timeline.update(state, 7_211_000))
    }

    @Test fun aDeclinedSeekReturnsToLiveAfterMpvReportsIdle() {
        var now = 0L
        val timeline = LiveTimeline { now }
        timeline.update(cache(0, 4), 0)
        now = 40_000
        timeline.update(cache(0, 44), now)
        timeline.seeking(0)
        now += 100
        assertTrue(timeline.update(cache(0, 44), now, seeking = false).seekPending, "A poll can beat the command")
        now = 44_000
        val declined = timeline.update(cache(4, 48), now, seeking = false)
        assertFalse(declined.seekPending)
        assertTrue(declined.atLive)
        assertFalse(declined.rewound(before = true))
    }

    @Test fun aSeekCanLandBeforeTheCacheEndIsKnown() {
        var now = 0L
        val timeline = LiveTimeline { now }
        timeline.update(cache(0, 4), 0)
        now = 40_000
        timeline.update(cache(0, 44), now)
        timeline.seeking(10_000)
        now += 500
        val landed = timeline.update(null, 10_100)
        assertFalse(landed.valid)
        assertFalse(landed.seekPending)
        now += 8_000
        val resumed = timeline.update(cache(0, 52), 18_100)
        assertTrue(resumed.valid)
        assertFalse(resumed.seekPending, "The position is now beyond the landing tolerance")
        assertFalse(resumed.atLive)
        assertEquals(0L, resumed.startMillis)
    }

    @Test fun goingBackALittleIsNotLiveUntilTheViewerReturnsOrCatchesUp() {
        var now = 0L
        val timeline = LiveTimeline { now }
        fun at(position: Long, end: Int): LiveWindow { now += 1_000; return timeline.update(cache(0, end), position) }
        repeat(40) { at(it * 1_000L, it + 5) }
        var window = at(40_000, 44)
        assertTrue(window.atLive)
        timeline.seeking(window.target(window.behindMillis + 10_000))
        assertFalse(at(40_500, 44).atLive, "Also while the player still leaves the old place")
        window = at(31_000, 45)
        assertEquals(14_000, window.behindMillis)
        assertFalse(window.atLive)
        timeline.seeking(window.target(0))
        assertTrue(at(41_000, 46).atLive)
        timeline.seeking(32_000)
        repeat(6) { window = at(32_000 + it * 1_000L, 47 + it) }
        assertFalse(window.atLive)
        repeat(8) { window = at(38_000 + it * 2_000L, 53 + it) }
        assertTrue(window.atLive, "Caught up at a higher speed: $window")
    }

    @Test fun aSmallDragIsLiveAtOnceAndAnUnclearReadingChangesNothing() {
        var now = 0L
        val timeline = LiveTimeline { now }
        fun at(position: Long, state: String): LiveWindow { now += 1_000; return timeline.update(state, position) }
        repeat(40) { at(it * 1_000L, cache(0, it + 5)) }
        timeline.seeking(37_000)
        repeat(6) { assertTrue(at(37_000L + it * 1_000, cache(0, 44 + it)).atLive, "Not first behind and then live") }
        timeline.seeking(30_000)
        repeat(5) { assertFalse(at(30_000L + it * 1_000, cache(0, 49 + it)).atLive) }
        at(35_000, "{}")
        assertFalse(at(36_000, cache(0, 55)).atLive, "A reading without the newest data says nothing")
        assertTrue(at(500, cache(0, 8)).atLive, "An ad or a reload starts at its newest part")
    }

    @Test fun favoritesComeFirstAndShareOneRow() {
        val rows = (1..8).map { stream.copy(id = "s$it", broadcasterId = "$it", login = "c$it") }
        fun ids(items: List<HelixItem>) = items.map { it.broadcasterId }
        var shelf = TwitchShelf()
        fun large(width: Float, section: TwitchSection = TwitchSection.Following) = ids(spotlights(shelf.favoritesFirst(rows), section, shelf.favorites, width, 6))
        assertEquals(listOf("1"), large(2_280f), "The first stream without favorites")
        for (id in listOf("7", "99", "3", "5", "2")) shelf = shelf.toggleFavorite(id)
        assertEquals(listOf("7", "3", "5", "2", "1", "4", "6", "8"), ids(shelf.favoritesFirst(rows)), "In the order they were added")
        assertEquals(listOf("7", "3", "5"), large(2_280f))
        assertEquals(listOf("7", "3", "5"), large(1_980f))
        assertEquals(listOf("7", "3"), large(1_979f))
        assertEquals(listOf("7", "3"), large(1_640f))
        assertEquals(listOf("7", "3"), large(1_419f))
        assertEquals(listOf("7", "3"), large(1_160f))
        assertEquals(listOf("7"), large(1_159f))
        assertEquals(listOf("7"), large(900f))
        assertEquals(emptyList(), large(700f))
        assertEquals(3, large(5_000f).size)
        assertEquals(listOf("7"), ids(spotlights(rows.filter { it.broadcasterId == "7" }, TwitchSection.Following, shelf.favorites, 900f, 6)), "Also when nobody else is live")
        assertEquals(listOf("1"), ids(spotlights(rows, TwitchSection.Popular, setOf("1", "2"), 2_280f, 6)))
        assertEquals(rows, shelf.copy(favorites = emptySet()).favoritesFirst(rows))
        assertFalse("7" in shelf.toggleFavorite("7").favorites)
    }

    @Test fun multiSpotlightMetricsAndColumnsStayBalanced() {
        val single = spotlightMetrics(1_419f, 1)
        assertFalse(single.compact)
        assertEquals(244f, single.thumbHeight)

        val two1168 = spotlightMetrics(1_168f, 2)
        assertTrue(two1168.compact)
        assertEquals(576f, two1168.cardWidth)
        assertTrue(two1168.thumbWidth in 310f..312f)
        assertTrue(two1168.thumbHeight in 174f..176f)

        val two1419 = spotlightMetrics(1_419f, 2)
        assertTrue(two1419.thumbWidth in 378f..380f)
        assertTrue(two1419.thumbHeight in 212f..214f)

        val two1632 = spotlightMetrics(1_632f, 2)
        assertEquals(434f, two1632.thumbWidth, "Caps thumbnail width at single-spotlight size")

        // 4–6 live channels: 3-column override applies without multi-spotlight, but is skipped when 2+ spotlights show.
        assertEquals(3, catalogColumnCount(1_248f, 1_536f, rowCount = 5, isGamesGrid = false, isCompact = false, multiSpotlight = false))
        assertEquals(4, catalogColumnCount(1_248f, 1_536f, rowCount = 5, isGamesGrid = false, isCompact = false, multiSpotlight = true))
        val gridCardWidth = (1_248f - 16f * 3) / 4f
        assertTrue(spotlightMetrics(1_248f, 2).thumbWidth > gridCardWidth, "Spotlight thumbnails stay wider than grid cards below")
    }

    @Test fun playlistIsReusedUntilItExpires() = runBlocking {
        var requests = 0
        var now = 0L
        val token = """{"data":{"videoPlaybackAccessToken":{"signature":"s","value":"v"}}}"""
        val media = TwitchMedia(TwitchPlay(video), TwitchStreams(TwitchGql { HelixReply(200, token) }) {
            requests++
            HelixReply(200, "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=2,RESOLUTION=1280x720,FRAME-RATE=60\nhttps://a.example/720\n" +
                "#EXT-X-STREAM-INF:BANDWIDTH=1,RESOLUTION=640x360,FRAME-RATE=30\nhttps://a.example/360")
        }, clock = { now })
        assertEquals("https://a.example/720", media.source(""))
        assertEquals("https://a.example/360", media.source("480p"))
        assertEquals(1, requests)
        now = 11 * 60_000L
        media.source("")
        media.expire()
        media.source("")
        assertEquals(3, requests)
    }

    @Test fun shelfKeepsFollowsSavedVideosAndHistoryAcrossRestarts() {
        val folder = Files.createTempDirectory("thysttv-shelf")
        try {
            val store = TwitchShelfStore(folder.resolve("shelf.json"))
            var shelf = TwitchShelf().toggleFollow(stream).toggleSaved(video).toggleSaved(clip).toggleSaved(stream)
            shelf = shelf.watched(video).watched(stream).watched(stream.copy(id = "8")).watched(video)
            assertEquals(listOf("42", "35"), shelf.history.map { it.id }, "Most recent first, each channel once")
            assertTrue(shelf.isFollowing(video))
            assertTrue(store.save(shelf))
            val loaded = store.load()
            assertEquals(shelf.follows.map { it.id }, loaded.follows.map { it.id })
            assertEquals(listOf(clip.id to 90_000L, video.id to 0L), loaded.saved.map { it.id to it.sourceOffsetMillis })
            assertEquals(600_000, loaded.saved.last().vodDurationMillis)
            assertTrue(loaded.toggleFollow(stream).follows.isEmpty())
            assertTrue(store.save(shelf.toggleSaved(video.copy(id = "43", expiresAt = 5_000_000_000))))
            assertEquals(listOf(5_000_000_000, null), store.load().saved.take(2).map { it.expiresAt })
            assertEquals(listOf("deleted by Twitch", "less than a day left", "1 day left", "13 days left"),
                listOf(0L, 86_399_999, 86_400_000, 14 * 86_400_000L - 1).map { keptFor(it, 0) })
            val chess = HelixItem(HelixKind.GAME, "743", "Chess", viewers = 12)
            val filter = SavedFilter("Chess · German", chess.copy(viewers = null), BrowseOptions(StreamOrder.Recent, setOf("DE"), setOf("Schach")))
            val wide = SavedFilter("Speedrun", null, BrowseOptions(tags = setOf("Speedrun")))
            val more = shelf.toggleFollow(chess).searched("art").searched("chess").searched("Art").keep(filter).keep(wide)
            assertTrue(store.save(more))
            val again = store.load()
            assertTrue(again.isFollowing(chess))
            assertEquals(listOf("Art", "chess"), again.searches)
            assertEquals(listOf(filter.page, wide.page), again.filters.map { it.page })
            assertEquals(1, again.keep(wide.copy(name = "Other name")).filters.count { it.page == wide.page })
            assertFalse(again.toggleFollow(chess).isFollowing(chess))
            assertTrue(store.save(more.toggleNotices("35").toggleNotices("36").toggleNotices("36")))
            assertEquals(setOf("35"), store.load().quiet)
            assertTrue(store.save(more.toggleFavorite("36").toggleFavorite("35")))
            assertEquals(listOf("36", "35"), store.load().favorites.toList(), "In the same order")
            for (bad in listOf("", "{", "[]", """{"format":"other"}""",
                """{"format":"thysttv-twitch-shelf/1","saved":[{"kind":"VIDEO","id":"../x","login":"a"},{"kind":"NOPE"},7],
                    "games":[{"kind":"GAME","id":""}],"searches":[7,""],"filters":[{"name":"x","game":{"kind":"CHANNEL","id":"1","login":"a"}},{"name":""},1]}""")) {
                Files.writeString(folder.resolve("shelf.json"), bad)
                assertEquals(TwitchShelf(), store.load())
            }
        } finally { folder.toFile().deleteRecursively() }
    }

    private class GuestGateway : TwitchGateway {
        val pages = mutableListOf<CatalogPage>()
        var found: HelixItem? = null
        var resolveGate: CompletableDeferred<Unit>? = null
        var recording: TwitchRecording? = null
        override suspend fun login(client: String, readChat: Boolean, writeChat: Boolean, moderate: Boolean): TwitchSession = error("not used")
        override suspend fun validate(session: TwitchSession) = session
        override suspend fun revoke(session: TwitchSession) = Unit
        override suspend fun list(session: TwitchSession, page: CatalogPage): List<HelixItem> = error("needs an account")
        override suspend fun browse(page: CatalogPage, follows: List<HelixItem>, after: String?): CatalogRows { pages += page; return CatalogRows(follows) }
        override suspend fun resolve(link: TwitchLink): HelixItem? {
            resolveGate?.await()
            return found
        }
        override suspend fun recording(item: HelixItem) = recording
    }

    @Test fun hidingOrChangingPlayersWhileResolvingALinkCancelsOnlyItsAutoplay() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val gateway = GuestGateway().apply { found = video }
            val state = TwitchAccountState(scope, gateway, "")
            state.query = "https://www.twitch.tv/videos/42"
            fun resolving(): CompletableDeferred<Unit> {
                val gate = CompletableDeferred<Unit>()
                gateway.resolveGate = gate
                state.search()
                assertTrue(state.loading)
                return gate
            }
            val hidden = resolving()
            state.stopWatching()
            hidden.complete(Unit)
            assertNull(state.nativePlay)
            assertFalse(state.loading)
            assertEquals(listOf(video), state.rows)
            val replaced = resolving()
            assertTrue(state.play(stream))
            replaced.complete(Unit)
            assertEquals(stream, state.nativePlay?.item)
            state.several = stream
            state.stopWatching()
            assertNull(state.nativePlay)
            assertNull(state.several)
            resolving().complete(Unit)
            assertEquals(video, state.nativePlay?.item, "A new search can still play")
        } finally { scope.cancel() }
    }

    @Test fun browsingPlayingAndFollowingWorkWithoutAnAccount() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val gateway = GuestGateway()
            val state = TwitchAccountState(scope, gateway, "")
            state.load(CatalogPage(TwitchSection.Popular))
            assertEquals(TwitchSection.Popular, gateway.pages.single().section)
            assertFalse(state.loading)
            state.toggleFollow(stream)
            state.load(CatalogPage(TwitchSection.Channels))
            assertEquals(listOf("35"), state.rows.map { it.id })
            state.toggleFollow(stream)
            assertTrue(state.rows.isEmpty(), "Unfollowing updates the open list")
            state.toggleFollow(stream)
            assertEquals(listOf("35"), state.rows.map { it.id }, "Following again, too")
            state.toggleFollow(stream)
            state.toggleSaved(video)
            state.load(CatalogPage(TwitchSection.Saved))
            assertEquals(listOf(video), state.rows)
            assertTrue(state.play(stream))
            assertEquals(stream, state.nativePlay?.item)

            gateway.found = video
            state.query = "https://www.twitch.tv/videos/42?t=1m5s"
            state.search()
            assertEquals(65_000L, state.nativePlay?.startMillis)
            gateway.found = null
            state.query = "https://www.twitch.tv/videos/43"
            state.search()
            assertNotNull(state.pageError)

            assertFalse(state.playRecording(stream, null))
            gateway.recording = TwitchRecording("99", 600_000)
            assertTrue(state.playRecording(stream, 180_000))
            val rewound = assertNotNull(state.nativePlay)
            assertEquals("99", rewound.item.id)
            assertEquals(420_000L, rewound.startMillis)
            assertEquals(stream, rewound.returnLive)
            assertTrue(state.playRecording(stream, null) { false })
            assertSame(rewound, state.nativePlay, "The viewer moved on before Twitch answered")
        } finally { scope.cancel() }
    }
}
