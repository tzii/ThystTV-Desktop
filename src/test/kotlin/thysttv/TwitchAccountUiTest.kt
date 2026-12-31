package thysttv

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.*
import kotlinx.coroutines.*

private fun sampleSession(id: String = "12", value: String = "fake-access") = TwitchSession(
    "publicid", value, id, "sample_account", setOf("user:read:follows", "user:read:chat"),
    System.currentTimeMillis() + 85_000_000L,
)

private class SampleTwitchGateway : TwitchGateway {
    var consent = false to false
    var connect: suspend () -> TwitchSession = { sampleSession() }
    var verify: suspend (TwitchSession) -> TwitchSession = { it }
    var fetch: suspend (TwitchSession, CatalogPage) -> List<HelixItem> = { _, _ -> emptyList() }
    var archive: suspend (TwitchSession, HelixItem) -> TwitchLiveArchive? = { _, _ -> null }
    override suspend fun liveArchive(session: TwitchSession, item: HelixItem) = archive(session, item)
    var resolveLink: suspend (TwitchLink) -> HelixItem? = { null }
    override suspend fun resolve(link: TwitchLink) = resolveLink(link)
    val revoked = mutableListOf<String>()
    override suspend fun login(client: String, readChat: Boolean, writeChat: Boolean, moderate: Boolean): TwitchSession {
        consent = readChat to writeChat
        return connect()
    }
    override suspend fun revoke(session: TwitchSession) { revoked.add(session.userId) }
    override suspend fun validate(session: TwitchSession) = verify(session)
    override suspend fun list(session: TwitchSession, page: CatalogPage) = fetch(session, page)
    var last = emptyMap<String, Long>()
    var plans: suspend (List<String>) -> List<PlannedStream> = { emptyList() }
    override suspend fun schedule(channelIds: List<String>, whole: Boolean) = plans(channelIds)
    override suspend fun lastLive(channelIds: List<String>) = last
    var public: suspend (CatalogPage, String?) -> CatalogRows = { _, _ -> CatalogRows(emptyList()) }
    override suspend fun browse(page: CatalogPage, follows: List<HelixItem>, after: String?) = public(page, after)
}

@OptIn(ExperimentalComposeUiApi::class)
class TwitchAccountUiTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val backend = SampleTwitchGateway()
    private val state = TwitchAccountState(scope, backend, "publicid")
    private val first = HelixItem(HelixKind.STREAM, "3", "Sample channel", "Illustration · Live drawing session",
        "35", "sample_channel", 213, live = true, url = "https://www.twitch.tv/sample_channel")

    @AfterTest fun finish() { scope.cancel() }

    private fun plan(id: String, startsAt: Long) = PlannedStream(id, channelOf(first)!!.copy(subtitle = "Drawing"), startsAt, null)

    @Test fun theScheduleListsWhatFollowedChannelsAnnounceAndUpdatesReminders() {
        val now = System.currentTimeMillis()
        var asked = emptyList<String>()
        backend.public = { page, _ -> CatalogRows(if (page.section == TwitchSection.Channels) listOf(channelOf(first)!!) else emptyList()) }
        backend.plans = { asked = it; listOf(plan("a", now + 7_200_000)) }
        state.toggleReminder(plan("a", now + 3_600_000))
        state.load(CatalogPage(TwitchSection.Schedule))
        assertEquals(listOf("35"), asked)
        assertEquals("a", state.planned.single().id)
        assertEquals(now + 7_200_000, state.shelf.reminders.single().startsAt, "It was put off")
        state.load(CatalogPage(TwitchSection.Saved))
        assertTrue(state.planned.isEmpty())
    }

    @Test fun aReminderIsGivenOnceAndNotForACancelledStream() = runBlocking {
        val now = System.currentTimeMillis()
        state.toggleReminder(plan("soon", now + 120_000))
        state.toggleReminder(plan("gone", now + 120_000))
        state.toggleReminder(plan("later", now + 7_200_000))
        backend.plans = {
            // Taken away while Twitch is asked.
            if (state.shelf.reminders.any { r -> r.id == "later" }) state.toggleReminder(plan("later", 0))
            listOf(plan("soon", now + 120_000))
        }
        assertEquals(listOf("soon"), state.dueReminders(now).map { it.id })
        assertEquals(emptyList(), state.shelf.reminders)
        assertEquals(emptyList(), state.dueReminders(now))
    }

    @Test fun aReminderChangedWhileTwitchIsAskedKeepsItsNewTime() = runBlocking {
        val now = System.currentTimeMillis()
        state.toggleReminder(plan("soon", now + 120_000))
        state.toggleReminder(plan("b", now + 7_200_000))
        backend.plans = {
            state.toggleReminder(plan("b", 0))
            state.toggleReminder(plan("b", now + 3_600_000))
            throw HelixException("gone")
        }
        assertEquals(listOf("soon"), state.dueReminders(now).map { it.id })
        assertEquals(listOf(now + 3_600_000), state.shelf.reminders.map { it.startsAt })
    }

    @Test fun chatSendingIsOptInAndRequiresChatReading() {
        state.signIn()
        assertEquals(true to false, backend.consent)
        state.disconnect()
        state.wantChat = false
        state.wantChatWrite = true
        state.signIn()
        assertEquals(false to false, backend.consent)
        state.disconnect()
        state.wantChat = true
        state.signIn()
        assertEquals(true to true, backend.consent)
    }

    private fun vault(dir: Path) = TwitchSessionStore(SealedFile(dir.resolve("session.bin"), { it.reversedArray() }, { it.reversedArray() }))

    @Test fun savedSignInIsRestoredRenewedAndForgottenOnSignOut() = runBlocking {
        val dir = Files.createTempDirectory("thysttv-session")
        try {
            val one = TwitchAccountState(scope, backend, vault = vault(dir))
            one.signInWithCode()
            assertEquals("12", one.session?.userId)
            assertTrue(vault(dir).exists())

            // The next launch checks the saved sign-in and keeps the renewed one.
            backend.verify = { sampleSession(value = "renewed") }
            val two = TwitchAccountState(scope, backend, vault = vault(dir))
            withTimeout(5_000) { while (two.restoring) delay(5) }
            assertEquals("renewed", two.session?.accessToken)
            assertEquals("renewed", vault(dir).load()?.accessToken)

            // Offline at launch: an unexpired sign-in stays usable.
            backend.verify = { throw TwitchAuthException("offline", retryable = true) }
            val three = TwitchAccountState(scope, backend, vault = vault(dir))
            withTimeout(5_000) { while (three.restoring) delay(5) }
            assertEquals("renewed", three.session?.accessToken)
            three.disconnect()
            assertNull(three.session)
            assertFalse(vault(dir).exists())

            three.staySignedIn = false
            three.signInWithCode()
            assertNotNull(three.session)
            assertFalse(vault(dir).exists(), "Kept in memory only")
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun aRenewedSignInIsSavedEvenWhenTheCheckAfterItFails() = runBlocking {
        val dir = Files.createTempDirectory("thysttv-session")
        try {
            assertTrue(vault(dir).save(sampleSession()))
            lateinit var saved: TwitchSession
            backend.verify = {
                saved = it
                it.grant.pending = sampleSession(value = "renewed")
                throw TwitchAuthException("offline", retryable = true)
            }
            val account = TwitchAccountState(scope, backend, vault = vault(dir))
            withTimeout(5_000) { while (account.restoring) delay(5) }
            assertEquals("renewed", vault(dir).load()?.accessToken)
            account.disconnect()
            saved.grant.pending = sampleSession(value = "late")
            assertFalse(vault(dir).exists(), "A renewal that arrives after signing out must not bring the sign-in back")
        } finally { dir.toFile().deleteRecursively() }
    }

    /** Restoring that is over before the constructor goes on, which a slow computer does by itself. */
    @Test fun restoringMayFinishBeforeEverythingElseIsSetUp() = runBlocking {
        val dir = Files.createTempDirectory("thysttv-session")
        try {
            assertTrue(vault(dir).save(sampleSession()))
            val caller = Thread.currentThread()
            val resumed = java.util.concurrent.CountDownLatch(1)
            val inOrder = object : CoroutineDispatcher() {
                @Volatile var restorer: Thread? = null
                override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                    val thread = Thread.currentThread()
                    if (thread === caller) { block.run(); assertTrue(resumed.await(5, java.util.concurrent.TimeUnit.SECONDS)) }
                    // What it starts itself runs inside of it.
                    else if (restorer != null) block.run()
                    else { restorer = thread; block.run(); resumed.countDown() }
                }
            }
            val account = TwitchAccountState(CoroutineScope(scope.coroutineContext + inOrder), backend, vault = vault(dir))
            assertFalse(account.restoring)
            assertNull(account.accountError)
            assertNotNull(account.session)
            assertTrue(vault(dir).exists())
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun aSignInThatCannotBeReadIsKeptForTheNextLaunch() = runBlocking {
        org.junit.Assume.assumeTrue(com.sun.jna.Platform.isWindows())
        val dir = Files.createTempDirectory("thysttv-session")
        try {
            assertTrue(vault(dir).save(sampleSession()))
            java.nio.channels.FileChannel.open(dir.resolve("session.bin"), java.nio.file.StandardOpenOption.WRITE).use {
                it.lock()
                val account = TwitchAccountState(scope, backend, vault = vault(dir))
                withTimeout(5_000) { while (account.restoring) delay(5) }
                assertNull(account.session)
            }
            assertNotNull(vault(dir).load())
            // A damaged one is of no use any more.
            Files.writeString(dir.resolve("session.bin"), "damaged")
            val account = TwitchAccountState(scope, backend, vault = vault(dir))
            withTimeout(5_000) { while (account.restoring) delay(5) }
            assertFalse(vault(dir).exists())
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun aLateFailureDoesNotDeleteANewSignIn() = runBlocking {
        val dir = Files.createTempDirectory("thysttv-session")
        try {
            assertTrue(vault(dir).save(sampleSession()))
            val asked = CompletableDeferred<Unit>()
            val answer = CompletableDeferred<Unit>()
            backend.verify = { asked.complete(Unit); answer.await(); throw TwitchAuthException("revoked") }
            val account = TwitchAccountState(scope, backend, vault = vault(dir))
            withTimeout(5_000) { asked.await() }
            backend.verify = { it }
            backend.connect = { sampleSession(value = "new") }
            account.signInWithCode()
            answer.complete(Unit)
            withTimeout(5_000) { while (account.restoring) delay(5) }
            assertEquals("new", account.session?.accessToken)
            assertNull(account.accountError)
            assertEquals("new", vault(dir).load()?.accessToken)
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun rejectedOrDamagedSavedSignInIsDeleted() = runBlocking {
        val dir = Files.createTempDirectory("thysttv-session")
        try {
            assertTrue(vault(dir).save(sampleSession()))
            backend.verify = { throw TwitchAuthException("revoked") }
            val one = TwitchAccountState(scope, backend, vault = vault(dir))
            withTimeout(5_000) { while (one.restoring) delay(5) }
            assertNull(one.session)
            assertNotNull(one.accountError)
            assertFalse(vault(dir).exists())
            Files.writeString(dir.resolve("session.bin"), "not a session")
            val two = TwitchAccountState(scope, backend, vault = vault(dir))
            withTimeout(5_000) { while (two.restoring) delay(5) }
            assertNull(two.session)
            assertFalse(vault(dir).exists())
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun windowsEncryptsTheSavedSignIn() {
        if (!com.sun.jna.Platform.isWindows()) return
        val dir = Files.createTempDirectory("thysttv-session")
        try {
            val store = TwitchSessionStore(SealedFile(dir.resolve("session.bin")))
            assertTrue(store.save(sampleSession()))
            val raw = Files.readAllBytes(dir.resolve("session.bin")).toString(Charsets.ISO_8859_1)
            for (secret in listOf("fake-access", "sample_account", "publicid")) assertFalse(raw.contains(secret))
            val read = assertNotNull(store.load())
            assertEquals("fake-access", read.accessToken)
            assertEquals(setOf("user:read:follows", "user:read:chat"), read.scopes)
            assertNull(read.refreshToken)
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun signingOutDropsEveryAccountBoundValueAndCancelsStaleResponses() = runBlocking {
        val delayed = CompletableDeferred<List<HelixItem>>()
        backend.fetch = { _, _ -> withContext(NonCancellable) { delayed.await() } }
        state.signIn()
        assertTrue(state.loading)
        state.query = "private query"
        state.chatRoom = first
        state.watch(first)
        assertNotNull(state.watchSelection)
        state.disconnect()
        assertNull(state.session)
        assertNull(state.chatRoom)
        assertNull(state.watchSelection)
        assertFalse(state.loading)
        assertEquals("", state.query)
        assertEquals(listOf("12"), backend.revoked)
        backend.connect = { sampleSession("23") }
        backend.fetch = { _, _ -> emptyList() }
        state.signIn()
        delayed.complete(listOf(first))
        yield()
        assertEquals("23", state.session?.userId)
        assertTrue(state.rows.isEmpty())
        assertNull(state.pageError)
    }

    @Test fun liveArchiveCheckKeepsLiveAndExplicitCatchUpCanReturnToIt() {
        state.signIn()
        state.watch(first)
        val live = state.watchSelection
        state.checkLiveArchive()
        assertSame(live, state.watchSelection)
        assertTrue(state.archiveNotice.orEmpty().contains("No public recording"))
        backend.archive = { _, _ ->
            TwitchLiveArchive(HelixItem(HelixKind.VIDEO, "76", "Approved archive"), first.id, 95_000L)
        }
        state.checkLiveArchive()
        assertSame(live, state.watchSelection)
        state.watchArchive(120_000L) // recording is shorter, do not switch
        assertSame(live, state.watchSelection)
        state.watchArchive(30_000L)
        assertEquals(65_000L, state.watchSelection?.explicitStartMs)
        assertEquals(first, state.watchSelection?.returnLive)
        state.goLive()
        assertEquals(first, state.watchSelection?.item)
        assertNull(state.watchSelection?.returnLive)
        assertNull(state.liveArchive)
    }

    @Test fun aNativeCatchUpCanSwitchPlayersAndGoLiveOnlyInAnActiveSession() {
        val archive = HelixItem(HelixKind.VIDEO, "76", "Approved archive")
        val selection = assertNotNull(TwitchPlay(archive, returnLive = first).watchSelection(61_000L, hidden = false))
        state.watch(selection)
        assertNull(state.watchSelection)
        state.signIn()
        state.watch(selection)
        assertEquals(61_000L, state.watchSelection?.explicitStartMs)
        state.goLive()
        assertEquals(first, state.watchSelection?.item)
        assertNull(state.watchSelection?.explicitStartMs)
        state.disconnect()
        state.watch(selection)
        assertNull(state.watchSelection)
    }

    @Test fun importedTimestampIsAnExplicitStartIncludingZeroAndNeedsAccount() {
        val zero = assertNotNull(TwitchVodHandoff.parseLink("https://www.twitch.tv/videos/42?t=0s"))
        state.watchHandoff(zero)
        assertNull(state.watchSelection)
        state.signIn()
        state.watchHandoff(zero)
        assertEquals(0L, state.watchSelection?.explicitStartMs)
        assertEquals("42", state.watchSelection?.target?.value)
        assertFalse(assertNotNull(state.watchSelection).allowsFolder)
        val later = assertNotNull(TwitchVodHandoff.parseLink("https://www.twitch.tv/videos/42?t=1m5s"))
        state.watchHandoff(later)
        assertEquals(65_000L, state.watchSelection?.explicitStartMs)
        assertFalse(assertNotNull(state.watchSelection).allowsFolder)
    }

    @Test fun aTimedSearchLinkStaysLocalThroughNativePlaybackAndSwitchingPlayers() {
        state.signIn()
        backend.resolveLink = { HelixItem(HelixKind.VIDEO, "42", "Recording") }
        for ((suffix, start) in listOf("?t=0s" to 0L, "?t=1m5s" to 65_000L, "" to null)) {
            state.query = "https://www.twitch.tv/videos/42$suffix"
            state.search()
            val play = assertNotNull(state.nativePlay)
            assertEquals(start, play.startMillis)
            assertEquals(start == null, play.sharesPosition)
            state.watch(assertNotNull(play.watchSelection(130_500, hidden = false)))
            val hosted = assertNotNull(state.watchSelection)
            assertEquals(130_500L, hosted.explicitStartMs)
            assertEquals(start == null, hosted.allowsFolder)
            state.stopWatching()
        }
    }

    @Test fun aDelayedLinkCanPopulateResultsButCannotReplaceALaterHostedPlayerSelection() {
        state.signIn()
        val result = HelixItem(HelixKind.VIDEO, "99", "Older request")
        state.query = "https://www.twitch.tv/videos/99"
        fun whileResolving(choose: () -> Unit) {
            val link = CompletableDeferred<HelixItem>()
            backend.resolveLink = { link.await() }
            state.search()
            assertTrue(state.loading)
            choose()
            val selected = assertNotNull(state.watchSelection)
            link.complete(result)
            assertEquals(listOf(result), state.rows)
            assertFalse(state.loading)
            assertNull(state.nativePlay)
            assertSame(selected, state.watchSelection)
        }

        val handoff = assertNotNull(TwitchVodHandoff.parseLink("https://www.twitch.tv/videos/42?t=1m5s"))
        whileResolving { state.watchHandoff(handoff) }
        assertEquals(65_000L, state.watchSelection?.explicitStartMs)
        val selected = assertNotNull(TwitchPlay(result).watchSelection(0L, hidden = false))
        whileResolving { state.watch(selected) }
        assertEquals(0L, state.watchSelection?.explicitStartMs)
        whileResolving { state.watch(first) }
        assertEquals(first, state.watchSelection?.item)
        backend.archive = { _, _ -> TwitchLiveArchive(HelixItem(HelixKind.VIDEO, "76", "Archive"), first.id, 95_000L) }
        state.checkLiveArchive()
        whileResolving { state.watchArchive(30_000L) }
        assertEquals("76", state.watchSelection?.item?.id)
        whileResolving { state.goLive() }
        assertEquals(first, state.watchSelection?.item)
        state.search()
        assertEquals(result, state.nativePlay?.item, "A fresh request can still open the native player")
    }

    @Test fun delayedArchiveCannotRepopulateAfterSignOut() = runBlocking {
        val delayed = CompletableDeferred<TwitchLiveArchive?>()
        backend.archive = { _, _ -> withContext(NonCancellable) { delayed.await() } }
        state.signIn()
        state.watch(first)
        state.checkLiveArchive()
        assertTrue(state.checkingArchive)
        state.disconnect()
        delayed.complete(TwitchLiveArchive(HelixItem(HelixKind.VIDEO, "88", "Old recording"), first.id, 80_000L))
        yield()
        assertNull(state.liveArchive)
        assertNull(state.watchSelection)
        assertFalse(state.checkingArchive)
    }

    @Test fun loginCancelledBeforeBrowserReturnsKeepsTheCatalogEmpty() = runBlocking {
        val callback = CompletableDeferred<TwitchSession>()
        backend.connect = { withContext(NonCancellable) { callback.await() } }
        state.signIn()
        assertTrue(state.signingIn)
        state.disconnect()
        callback.complete(sampleSession())
        yield()
        assertFalse(state.signingIn)
        assertNull(state.session)
        assertTrue(state.rows.isEmpty())
        assertNull(state.accountError)
    }

    private fun numbered(range: IntRange) = range.map { first.copy(id = "$it", broadcasterId = "$it") }

    @Test fun listsGrowWithoutRepeatingRowsAndCanBeRetried() = runBlocking {
        val asked = mutableListOf<String?>()
        val answers = ArrayDeque(listOf(
            CatalogRows(numbered(1..3), "a"), CatalogRows(numbered(2..3), "b"), CatalogRows(numbered(3..5), "c"), null, CatalogRows(numbered(6..6), "c")))
        backend.public = { _, after -> asked += after; answers.removeFirst() ?: throw HelixException("busy", 503) }
        state.load(CatalogPage(TwitchSection.Popular))
        state.loadMore()
        assertEquals(listOf("1", "2", "3", "4", "5"), state.rows.map { it.id })
        assertEquals(listOf(null, "a", "b"), asked, "A page with nothing new is skipped")
        state.loadMore()
        assertEquals("busy", state.moreError)
        assertEquals(5, state.rows.size)
        state.loadMore()
        assertNull(state.moreError)
        assertEquals(6, state.rows.size)
        state.loadMore()
        assertEquals(5, asked.size, "The same place again means the end")
    }

    @Test fun followingIsLookedAtAgainWithoutTheListGoingAway() = runBlocking {
        var now = 0L
        var live = numbered(1..2)
        var answer: suspend () -> List<HelixItem> = { live }
        backend.fetch = { _, page -> if (page.section == TwitchSection.Following) answer() else emptyList() }
        val state = TwitchAccountState(scope, backend, "publicid", clock = { now })
        state.signIn()
        assertEquals(2, state.rows.size)
        assertEquals(0, state.followedAge)

        now = 90_000
        assertEquals(90_000, state.followedAge)
        live = numbered(1..3)
        val waiting = CompletableDeferred<List<HelixItem>>()
        answer = { waiting.await() }
        val look = scope.async { state.followedLive() }
        assertEquals(2, state.rows.size, "The old list stays until the new one is there")
        assertFalse(state.loading)
        waiting.complete(live)
        assertEquals(3, look.await()?.size)
        assertEquals(3, state.rows.size)
        assertEquals(0, state.followedAge)

        answer = { throw HelixException("No network") }
        assertFailsWith<HelixException> { state.followedLive() }
        assertEquals(3, state.rows.size)
        assertNull(state.pageError)

        // Someone who opened another page meanwhile stays there.
        val late = CompletableDeferred<List<HelixItem>>()
        answer = { late.await() }
        val again = scope.async { state.followedLive() }
        backend.public = { _, _ -> CatalogRows(numbered(7..7)) }
        state.load(CatalogPage(TwitchSection.Popular))
        late.complete(numbered(1..1))
        assertEquals(1, again.await()?.size)
        assertEquals(listOf("7"), state.rows.map { it.id })
    }

    @Test fun rowsOfAListLeftBehindAreDropped() = runBlocking {
        val late = CompletableDeferred<CatalogRows>()
        backend.public = { page, after ->
            if (after != null) withContext(NonCancellable) { late.await() }
            else CatalogRows(if (page.section == TwitchSection.Popular) numbered(1..2) else numbered(8..9), "next")
        }
        state.load(CatalogPage(TwitchSection.Popular))
        state.loadMore()
        assertTrue(state.loadingMore)
        state.load(CatalogPage(TwitchSection.Games))
        assertFalse(state.loadingMore)
        late.complete(CatalogRows(numbered(3..4)))
        yield()
        assertEquals(listOf("8", "9"), state.rows.map { it.id })
    }

    @Test fun aListGoesOnWhenASignInStartsAndFails() = runBlocking {
        val late = CompletableDeferred<CatalogRows>()
        backend.public = { _, after -> if (after != null) late.await() else CatalogRows(numbered(1..2), "next") }
        backend.connect = { throw TwitchAuthException("Nobody answered.") }
        state.load(CatalogPage(TwitchSection.Popular))
        state.loadMore()
        state.signIn()
        assertFalse(state.signingIn)
        late.complete(CatalogRows(numbered(3..4)))
        yield()
        assertFalse(state.loadingMore)
        assertEquals(4, state.rows.size)
    }

    @Test fun aTagIsOnlyUsedOnce() {
        assertEquals(setOf("speedrun"), setOf("speedrun").withTag("Speedrun").withTag("").withTag("no spaces"))
        assertEquals(setOf("a", "b"), setOf("a").withTag("b"))
        assertEquals(MAX_TAGS, (1..20).fold(emptySet<String>()) { tags, n -> tags.withTag("tag$n") }.size)
    }

    @Test fun tabsKeepTheWayBackAndFiltersAreSaved() = runBlocking {
        val game = HelixItem(HelixKind.GAME, "743", "Chess", viewers = 9)
        state.load(CatalogPage(TwitchSection.Games))
        state.drill(TwitchSection.Streams, game)
        state.show(TwitchSection.GameClips)
        assertEquals(ClipPeriod.Week, state.page.options.clips)
        assertEquals("743", state.page.argument)
        assertEquals(TwitchSection.Games, state.origin?.section)
        state.show(TwitchSection.Streams)
        state.arrange(state.page.options.copy(languages = setOf("DE")))
        state.keepFilter(state.page.options)
        val saved = state.shelf.filters.single()
        assertEquals("Chess · German", saved.name)
        assertEquals(saved.page, state.page, "The saved filter is shown as chosen")
        // A video opens its channel, whose tabs stay on that channel.
        state.drill(TwitchSection.Videos, HelixItem(HelixKind.VIDEO, "5", "A title", broadcasterId = "44", login = "sample"))
        assertEquals("sample", state.page.heading)
        state.show(TwitchSection.About)
        assertEquals("44", state.page.argument)
        assertNotNull(state.pageError, "This sample knows no channel")
        assertEquals(TwitchSection.Streams, state.origin?.section)
    }

    @Test fun channelsTheAccountFollowsShowAsFollowedAndAreUnfollowedOnTwitch() {
        val opened = mutableListOf<String>()
        val state = TwitchAccountState(scope, backend, "publicid", openPage = { opened += it })
        val offline = HelixItem(HelixKind.CHANNEL, "36", "Offline", broadcasterId = "36", login = "offline")
        var channels = listOf(channelOf(first)!!, offline)
        backend.fetch = { _, page -> if (page.section == TwitchSection.Following) listOf(first) else channels }
        assertFalse(state.isFollowing(first))
        state.toggleFollow(first)
        state.signIn()
        assertTrue(state.isFollowing(first))
        assertTrue(state.isFollowing(offline), "Known without opening Channels")
        assertFalse(state.isFollowing(first.copy(broadcasterId = "37")))

        state.toggleFollow(offline)
        assertTrue(state.shelf.follows.none { it.id == "36" }, "Not followed a second time on this PC")
        state.toggleFollow(first)
        assertTrue(state.shelf.follows.isEmpty())
        assertEquals(listOf("https://www.twitch.tv/offline", "https://www.twitch.tv/sample_channel"), opened)

        // Unfollowed on Twitch meanwhile.
        channels = listOf(channelOf(first)!!)
        state.load(CatalogPage(TwitchSection.Channels))
        assertFalse(state.isFollowing(offline))
        state.disconnect()
        assertFalse(state.isFollowing(first))
    }

    @Test fun followsAreReadAgainAfterTwitchWasOpenedOnReloadAndAfterAFailure() = runBlocking {
        val state = TwitchAccountState(scope, backend, "publicid", openPage = {})
        val offline = HelixItem(HelixKind.CHANNEL, "36", "Offline", broadcasterId = "36", login = "offline")
        var channels: List<HelixItem>? = null
        var reads = 0
        backend.fetch = { _, page ->
            if (page.section == TwitchSection.Following) listOf(first)
            else { reads++; channels ?: throw HelixException("No network") }
        }
        state.signIn()
        assertTrue(state.isFollowing(first))
        assertFalse(state.isFollowing(offline))
        channels = listOf(channelOf(first)!!, offline)
        state.followedLive()
        assertTrue(state.isFollowing(offline), "Tried again after the failure")
        state.followedLive()
        assertEquals(2, reads, "Once is enough")
        assertTrue(state.isFollowing(offline), "Who is live says nothing about the others")

        state.returned()
        assertEquals(2, reads, "Only after Twitch was opened")
        state.toggleFollow(offline)
        channels = listOf(channelOf(first)!!)
        state.returned()
        assertFalse(state.isFollowing(offline))
        channels = listOf(channelOf(first)!!, offline)
        state.reload()
        assertTrue(state.isFollowing(offline), "Followed on Twitch meanwhile")
    }

    @Test fun followedChannelsCanBeSorted() {
        val names = listOf("b" to "1", "C" to "2", "a" to "3").map { (name, id) -> HelixItem(HelixKind.CHANNEL, id, name, broadcasterId = id, login = name.lowercase()) }
        backend.fetch = { _, _ -> names }
        backend.last = mapOf("2" to 5L, "3" to 9L)
        state.signIn()
        fun shown(order: ChannelOrder): String {
            state.load(CatalogPage(TwitchSection.Channels, options = BrowseOptions(channels = order)))
            return state.rows.joinToString("") { it.title }
        }
        assertEquals(listOf("bCa", "abC", "aCb"), ChannelOrder.entries.map(::shown))
        // Without an account, a channel followed from the player takes its place in the order too.
        state.disconnect()
        backend.public = { _, _ -> CatalogRows(state.shelf.follows) }
        names.take(2).forEach(state::toggleFollow)
        shown(ChannelOrder.Name)
        state.toggleFollow(names[2])
        assertEquals("abC", state.rows.joinToString("") { it.title })
    }

    @Test fun staleSearchCantReplaceNewerCategory() = runBlocking {
        val delayed = CompletableDeferred<CatalogRows>()
        backend.public = { page, _ ->
            if (page.section == TwitchSection.Search) withContext(NonCancellable) { delayed.await() }
            else CatalogRows(listOf(first))
        }
        state.signIn()
        state.query = "   art  "
        state.search()
        assertEquals("art", state.page.argument)
        state.show(TwitchSection.SearchGames)
        delayed.complete(CatalogRows(emptyList()))
        yield()
        assertEquals(TwitchSection.SearchGames, state.page.section)
        assertEquals(listOf(first), state.rows)
        state.drill(TwitchSection.Videos, first)
        assertEquals(first.broadcasterId, state.page.argument)
        assertEquals(TwitchSection.SearchGames, state.origin?.section)
        // Every step back leads to the page before, not only the last one.
        state.openTeam("team-one", "Team One")
        state.drill(TwitchSection.Clips, HelixItem(HelixKind.CHANNEL, "77", "Other", broadcasterId = "77", login = "other"))
        state.show(TwitchSection.About)
        state.back()
        assertEquals(TwitchSection.Team, state.page.section)
        state.back()
        assertEquals(first.broadcasterId, state.page.argument)
        state.back()
        assertEquals(TwitchSection.SearchGames, state.page.section)
        assertNull(state.origin)
    }

    @Test fun invalidatedTokenRevalidatedOnceAndCrossAccountRefreshRejected() {
        var attempts = 0
        var checks = 0
        backend.fetch = { session, page ->
            // Every followed channel is read after sign-in too.
            if (page.section == TwitchSection.Following) attempts++
            if (session.accessToken == "fake-access") throw HelixException("Unauthorized", 401)
            listOf(first)
        }
        backend.verify = { checks++; sampleSession(value = "replacement") }
        state.signIn()
        assertEquals(2, attempts)
        assertEquals(1, checks)
        assertEquals(listOf(first), state.rows)
        backend.fetch = { _, _ -> throw HelixException("Unauthorized", 401) }
        backend.verify = { checks++; sampleSession(id = "666") }
        state.reload()
        assertNull(state.session)
        assertTrue(state.rows.isEmpty())
        assertNotNull(state.accountError)
        assertEquals(2, checks)
    }

    @Test fun transientValidationFailureKeepsTheGrantOnlyWhileItIsValid() {
        backend.fetch = { _, _ -> throw HelixException("Unauthorized", 401) }
        backend.verify = { throw TwitchAuthException("Offline", retryable = true) }
        state.signIn()
        assertNotNull(state.session)
        assertTrue(state.pageError.orEmpty().contains("retry"))
        assertFalse(state.loading)
        backend.fetch = { _, _ -> listOf(first) }
        state.reload()
        assertEquals(listOf(first), state.rows)
        state.disconnect()
        backend.connect = { TwitchSession("publicid", "sample", "23", "sample", emptySet(), 1L) }
        backend.fetch = { _, _ -> throw HelixException("Unauthorized", 401) }
        state.signIn()
        assertNull(state.session)
        assertNotNull(state.accountError)
    }

    @Test fun secondRejectionIsTerminalAndUnknownFailuresAreRedacted() {
        var tries = 0
        backend.fetch = { _, _ -> tries++; throw HelixException("Unauthorized", 401) }
        state.signIn()
        assertEquals(2, tries)
        assertNull(state.session)
        backend.fetch = { _, _ -> error("sensitive-transport-details") }
        state.signIn()
        assertFalse(requireNotNull(state.pageError).contains("sensitive"))
        assertFalse(state.loading)
        backend.fetch = { _, _ -> listOf(first) }
        state.reload()
        assertNull(state.pageError)
        assertEquals(listOf(first), state.rows)
    }

    @Test fun deadlineIsWithinAnHourAndNeverBusyLoops() {
        assertEquals(3_600_000L, validationDelay(4_000_000, 10_000))
        assertEquals(50_000L, validationDelay(120_000L, 10_000))
        assertEquals(15_000L, validationDelay(1, 10_000))
    }

    @Test fun thumbnailsRejectUnexpectedDestinationsAndOversizeImages() {
        assertTrue(isThumbnailUri(URI("https://static-cdn.jtvnw.net/example.png")))
        for (invalid in listOf("https://fakejtvnw.net/preview", "http://host.jtvnw.net/image",
            "https://example.com@host.ttvnw.net/image", "https://host.ttvnw.net:443/image",
            "https://host.ttvnw.net/image?auth=test", "https://host.ttvnw.net.example.com/image")) {
            assertFalse(isThumbnailUri(URI(invalid)), invalid)
        }
        fun png(width: Int): ByteArray = ByteArrayOutputStream().use {
            ImageIO.write(BufferedImage(width, 10, BufferedImage.TYPE_INT_RGB), "png", it)
            it.toByteArray()
        }
        assertNull(decodeThumbnail(png(1281)))
        assertNull(decodeThumbnail(ByteArray(1024 * 1024 + 1)))
        assertEquals(100, decodeThumbnail(png(100))?.width)
    }

    @Test fun loggedOutAndSampleFollowingRenderThroughLibraryEntryPoint() {
        val screenshot = System.getenv("THYSTTV_SCREENSHOT_DIR")
        state.clientId = ""
        for ((w, h) in listOf(560 to 360, 1160 to 750)) {
            val scene = ImageComposeScene(w, h)
            try {
                scene.setContent {
                    MaterialTheme(colorScheme = darkColorScheme()) {
                        LibraryUi(DemoLibrary.items, emptySet(), emptyMap(), { _, _ -> }, {},
                            onSettings = {}, onStats = {}, onTwitch = {}, twitchAccount = state, onOpenFile = {})
                    }
                }
                fun render(name: String): ByteArray {
                    scene.render().close()
                    return scene.render().use { rendered ->
                        requireNotNull(rendered.encodeToData()).use { encoded ->
                            val bytes = encoded.bytes
                            assertTrue(bytes.size > 5000)
                            if (screenshot != null && w == 1160)
                                Files.write(Files.createDirectories(Path.of(screenshot)).resolve("ThystTV-$name.png"), bytes)
                            bytes
                        }
                    }
                }
                val signedOut = render("sign-in")
                state.clientId = "publicid"
                backend.fetch = { _, _ -> listOf(first,
                    first.copy(id = "4", title = "Sample studio", subtitle = "Music · Evening piano"),
                    first.copy(id = "5", title = "Sample arcade", subtitle = "Retro · Speedruns")) }
                state.signIn()
                val following = render("sample-following")
                assertFalse(signedOut.contentEquals(following))
                state.disconnect()
                state.clientId = ""
            } finally { scene.close() }
        }
    }
}
