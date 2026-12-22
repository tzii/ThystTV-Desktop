package thysttv

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.io.ByteArrayInputStream
import java.net.URI
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.net.ssl.HttpsURLConnection

/** A list in the library. [tab] names it next to the lists about the same thing. */
internal enum class TwitchSection(val label: String, val tab: String = label) {
    Following("Following"), Channels("Channels"), NewVideos("New videos"), Popular("Popular"),
    Games("Games", "Popular"), MyGames("Followed games", "Followed"),
    Search("Channels"), SearchStreams("Streams", "Live"), SearchVideos("Videos"), SearchGames("Games"),
    Streams("Streams", "Live"), GameVideos("Videos"), GameClips("Clips"),
    Videos("Videos"), Clips("Clips"), About("About"), Team("Team"),
    Saved("Saved"), History("History")
}

internal data class CatalogPage(
    val section: TwitchSection = TwitchSection.Following,
    val argument: String = "",
    val heading: String = section.label,
    val options: BrowseOptions = BrowseOptions(),
    /** The channel or category this page is about. */
    val subject: HelixItem? = null,
) {
    companion object {
        fun of(section: TwitchSection, subject: HelixItem) = CatalogPage(section, subject.id, subject.title,
            // The best clips of a category ever are the same for years, and its newest videos only just started.
            BrowseOptions(clips = if (section == TwitchSection.GameClips) ClipPeriod.Week else ClipPeriod.All,
                videos = if (section == TwitchSection.GameVideos) VideoOrder.Views else VideoOrder.Newest), subject)
    }
}

private const val SIGN_IN_ENDED = "Your Twitch sign-in has ended. Please sign in again."

internal interface TwitchGateway {
    suspend fun login(client: String, readChat: Boolean, writeChat: Boolean): TwitchSession
    /** Sign in by confirming a code on twitch.tv, without a Client ID of one's own. */
    suspend fun deviceLogin(readChat: Boolean, writeChat: Boolean, show: (TwitchDevicePrompt) -> Unit): TwitchSession = login(THYSTTV_CLIENT_ID, readChat, writeChat)
    suspend fun validate(session: TwitchSession): TwitchSession
    suspend fun revoke(session: TwitchSession)
    /** What only the account knows: the channels it follows, or those of them that are live. */
    suspend fun list(session: TwitchSession, page: CatalogPage): List<HelixItem>
    suspend fun liveArchive(session: TwitchSession, item: HelixItem): TwitchLiveArchive? = null
    /** Public lists. [follows] are followed channels, and [after] is where the page before ended. */
    suspend fun browse(page: CatalogPage, follows: List<HelixItem>, after: String? = null): CatalogRows = CatalogRows(emptyList())
    suspend fun about(channelId: String): ChannelAbout? = null
    /** When each of these channels was last live. */
    suspend fun lastLive(channelIds: List<String>): Map<String, Long> = emptyMap()
    suspend fun resolve(link: TwitchLink): HelixItem? = null
    suspend fun recording(item: HelixItem): TwitchRecording? = null
}

private class RealTwitchGateway : TwitchGateway {
    private val oauth = TwitchOAuth()
    override suspend fun login(client: String, readChat: Boolean, writeChat: Boolean) = oauth.signIn(client, readChat, writeChat)
    override suspend fun deviceLogin(readChat: Boolean, writeChat: Boolean, show: (TwitchDevicePrompt) -> Unit) =
        oauth.deviceSignIn(THYSTTV_CLIENT_ID, signInScopes(readChat, writeChat), show)
    override suspend fun validate(session: TwitchSession) = oauth.validate(session)
    override suspend fun revoke(session: TwitchSession) { oauth.revoke(session) }
    override suspend fun liveArchive(session: TwitchSession, item: HelixItem): TwitchLiveArchive? =
        withContext(Dispatchers.IO) { TwitchHelix(session.clientId, session.accessToken, session.userId).liveArchive(item) }
    override suspend fun list(session: TwitchSession, page: CatalogPage): List<HelixItem> =
        withContext(Dispatchers.IO) {
            val api = TwitchHelix(session.clientId, session.accessToken, session.userId)
            if (page.section == TwitchSection.Following) api.following() else api.followedChannels()
        }

    private val public = TwitchGql()
    override suspend fun browse(page: CatalogPage, follows: List<HelixItem>, after: String?): CatalogRows = when (page.section) {
        TwitchSection.Following -> CatalogRows(public.live(follows.map { it.id }))
        TwitchSection.Channels -> CatalogRows(follows)
        TwitchSection.NewVideos -> CatalogRows(public.newVideos(follows.map { it.id }))
        TwitchSection.Popular -> public.streams(null, page.options, after)
        TwitchSection.Games -> public.games(after)
        TwitchSection.Search -> public.search(page.argument, after)
        TwitchSection.SearchStreams -> public.searchStreams(page.argument, after)
        TwitchSection.SearchVideos -> public.searchVideos(page.argument, after)
        TwitchSection.SearchGames -> public.searchGames(page.argument, after)
        TwitchSection.Streams -> public.streams(page.argument, page.options, after)
        TwitchSection.GameVideos -> public.gameVideos(page.argument, page.options, after)
        TwitchSection.GameClips -> public.gameClips(page.argument, page.options, after)
        TwitchSection.Videos -> public.videos(page.argument, page.options, after)
        TwitchSection.Clips -> public.clips(page.argument, page.options, after)
        TwitchSection.Team -> public.team(page.argument, after)
        TwitchSection.About, TwitchSection.MyGames, TwitchSection.Saved, TwitchSection.History -> CatalogRows(emptyList())
    }
    override suspend fun about(channelId: String) = public.about(channelId)
    override suspend fun lastLive(channelIds: List<String>) = public.lastLive(channelIds)

    override suspend fun resolve(link: TwitchLink): HelixItem? {
        val path = URI(link.url).path.trim('/')
        return when {
            link.url.startsWith("https://clips.twitch.tv/") -> public.clip(path)
            path.startsWith("videos/") -> public.video(path.removePrefix("videos/"))
            else -> public.channel(path)
        }
    }

    /** Checked before the live stream is closed: a recording can be for subscribers only. */
    override suspend fun recording(item: HelixItem): TwitchRecording? =
        public.recording(item.login, item.id.takeIf { item.kind == HelixKind.STREAM })?.also { TwitchStreams(public).video(it.videoId) }
}

// State is owned by the window, not a catalog card or a route. Nothing here is saveable.
// A cancelled request returning late must never put account A's rows into account B's session.
@Stable
internal class TwitchAccountState(
    private val scope: CoroutineScope,
    private val gateway: TwitchGateway = RealTwitchGateway(),
    initialClientId: String = System.getenv("THYSTTV_TWITCH_CLIENT_ID").orEmpty(),
    private val shelfStore: TwitchShelfStore? = null,
    private val vault: TwitchSessionStore? = null,
    val shield: SpoilerShield = SpoilerShield(),
    val downloads: TwitchDownloads = TwitchDownloads(scope),
    /** Where the viewer stopped in recordings. */
    val positions: TwitchVodProgressStore = TwitchVodProgressStore(),
) {
    /** What the viewer is about to download or record. The window shows the dialog, over the player or the catalog. */
    var downloading by mutableStateOf<HelixItem?>(null)
    var showDownloads by mutableStateOf(false)
    /** The next item for the native player. The window takes it and sets this back to null. */
    var nativePlay by mutableStateOf<TwitchPlay?>(null)
    var showLogin by mutableStateOf(false)
    var shelf by mutableStateOf(shelfStore?.load() ?: TwitchShelf())
        private set

    private fun updateShelf(next: TwitchShelf) {
        if (next == shelf) return
        shelf = next
        shelfStore?.let { store -> if (!store.save(next)) System.err.println("[thysttv] Could not save the Twitch library") }
        if (session == null && page.section == TwitchSection.Channels) {
            val added = next.follows.filter { channel -> rows.none { it.id == channel.id } }
            rows = added + rows.filter(next::isFollowing)
            // Another order is worked out again for a new channel.
            if (added.isNotEmpty() && page.options.channels != ChannelOrder.Followed) load(page, trail)
        }
        kept(page.section)?.let { rows = it }
    }

    /** Lists that are on this computer. */
    private fun kept(section: TwitchSection): List<HelixItem>? = when (section) {
        TwitchSection.Saved -> shelf.saved
        TwitchSection.History -> shelf.history
        TwitchSection.MyGames -> shelf.games
        else -> null
    }

    fun toggleFollow(item: HelixItem) = updateShelf(shelf.toggleFollow(item))
    fun toggleSaved(item: HelixItem) = updateShelf(shelf.toggleSaved(item))
    fun watched(item: HelixItem) = updateShelf(shelf.watched(item))
    fun clearHistory(forgetPositions: Boolean) {
        updateShelf(shelf.copy(history = emptyList()))
        if (forgetPositions) scope.launch(Dispatchers.IO) {
            watchProgress.gate.withLock { if (!positions.clearAll()) System.err.println("[thysttv] Could not delete the saved positions") }
        }
    }
    fun clearSearches() = updateShelf(shelf.copy(searches = emptyList()))
    fun forget(filter: SavedFilter) = updateShelf(shelf.copy(filters = shelf.filters - filter))

    /** Keep how the streams on this page are chosen, named after what it is. */
    fun keepFilter(options: BrowseOptions) {
        val game = page.subject.takeIf { page.section == TwitchSection.Streams }
        val name = listOfNotNull(game?.title) + options.tags + options.languages.map { streamLanguages[it] ?: it }
        updateShelf(shelf.keep(SavedFilter(name.joinToString(" · ").take(60), game, options.copy(
            videos = VideoOrder.Newest, type = VideoType.All, clips = ClipPeriod.All, channels = ChannelOrder.Followed))))
    }

    fun play(item: HelixItem, startMillis: Long? = null): Boolean {
        nativePlay = TwitchPlay.from(item)?.copy(startMillis = startMillis) ?: return false
        return true
    }

    /**
     * Continue a live stream from its recording. Null [backMillis] starts at the beginning. Nothing happens if it is no
     * longer [wanted] when Twitch answers. Returns whether there is a recording.
     */
    suspend fun playRecording(live: HelixItem, backMillis: Long?, wanted: () -> Boolean = { true }): Boolean {
        val found = gateway.recording(live) ?: return false
        if (!wanted()) return true
        val item = HelixItem(HelixKind.VIDEO, found.videoId, live.title, live.subtitle, live.broadcasterId, live.login,
            url = "https://www.twitch.tv/videos/${found.videoId}", vodDurationMillis = found.lengthMillis.takeIf { it > 0 },
            gameId = live.gameId, gameName = live.gameName)
        nativePlay = TwitchPlay(item, if (backMillis == null) 0L else (found.lengthMillis - backMillis).coerceAtLeast(0), live)
        return true
    }

    var showingTwitch by mutableStateOf(true)
    var clientId by mutableStateOf(initialClientId.take(128))
    var wantChat by mutableStateOf(true)
    var wantChatWrite by mutableStateOf(false)
    /** Whether the next sign-in is kept, encrypted, for the next launch. */
    var staySignedIn by mutableStateOf(true)
    val canStaySignedIn get() = vault != null
    /** Use the viewer's own Twitch app instead of a code. */
    var ownApp by mutableStateOf(initialClientId.isNotBlank())
    var devicePrompt by mutableStateOf<TwitchDevicePrompt?>(null)
        private set
    var restoring by mutableStateOf(false)
        private set
    private var remembered = false
    var watchSelection by mutableStateOf<TwitchWatchSelection?>(null)
        private set
    val watchProgress = TwitchVodSessionProgress(scope, positions, activeUser = { session?.userId })

    var liveArchive by mutableStateOf<TwitchLiveArchive?>(null)
        private set
    var checkingArchive by mutableStateOf(false)
        private set
    var archiveNotice by mutableStateOf<String?>(null)
        private set
    private var archiveJob: Job? = null

    fun watch(item: HelixItem) {
        val target = TwitchWatchTarget.from(item) ?: return
        if (session != null) {
            discardArchive()
            watchSelection = TwitchWatchSelection(item, target)
        }
    }

    fun watchHandoff(handoff: TwitchVodHandoff) {
        if (session == null) return
        val item = HelixItem(HelixKind.VIDEO, handoff.vodId, "Twitch VoD")
        val target = TwitchWatchTarget.from(item) ?: return
        discardArchive()
        watchSelection = TwitchWatchSelection(item, target, explicitStartMs = handoff.positionMillis)
    }

    fun checkLiveArchive() {
        val selection = watchSelection ?: return
        val current = session ?: return
        if (selection.target.kind != TwitchWatchTarget.Kind.Live || checkingArchive) return
        val run = epoch
        checkingArchive = true
        archiveNotice = null
        liveArchive = null
        archiveJob = scope.launch {
            try {
                val match = try {
                    gateway.liveArchive(current, selection.item)
                } catch (e: HelixException) {
                    if (e.status != 401) throw e
                    val renewed = checkSession(current, run) ?: return@launch
                    gateway.liveArchive(renewed, selection.item)
                }
                currentCoroutineContext().ensureActive()
                if (epoch == run && watchSelection === selection) {
                    liveArchive = match
                    archiveNotice = if (match == null) "No public recording for this broadcast yet. Twitch may publish one after it ends." else null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (epoch == run && watchSelection === selection) archiveNotice = "Couldn’t check the live recording."
            } finally {
                if (epoch == run && watchSelection === selection) checkingArchive = false
            }
        }
    }

    fun watchArchive(backMillis: Long?) {
        val selection = watchSelection ?: return
        val archive = liveArchive ?: return
        if (selection.target.kind != TwitchWatchTarget.Kind.Live || session == null) return
        if (backMillis != null && !archive.covers(backMillis)) return
        val target = TwitchWatchTarget.from(archive.item) ?: return
        discardArchive()
        watchSelection = TwitchWatchSelection(archive.item, target, archive.startMillis(backMillis), selection.item)
    }

    fun goLive() {
        val item = watchSelection?.returnLive ?: return
        watch(item)
    }

    fun stopWatching() {
        discardArchive()
        watchSelection = null
    }

    private fun discardArchive() {
        archiveJob?.cancel()
        archiveJob = null
        liveArchive = null
        checkingArchive = false
        archiveNotice = null
    }
    var session by mutableStateOf<TwitchSession?>(null)
        private set
    var signingIn by mutableStateOf(false)
        private set
    var accountError by mutableStateOf<String?>(null)
        private set
    var query by mutableStateOf("")
    var page by mutableStateOf(CatalogPage())
        private set
    var rows by mutableStateOf<List<HelixItem>>(emptyList())
        private set
    var loading by mutableStateOf(false)
        private set
    var pageError by mutableStateOf<String?>(null)
        private set
    var chatRoom by mutableStateOf<HelixItem?>(null)
    var navigationProbe by mutableStateOf<NavigationProbe?>(null)
        private set
    /** The pages that led to this one. */
    private var trail by mutableStateOf<List<CatalogPage>>(emptyList())
    val origin get() = trail.lastOrNull()
    var epoch by mutableLongStateOf(0L)
        private set
    /** Numbers what is listed. Starting to sign in leaves the list alone, unlike [epoch]. */
    private var request = 0L
    private var loginJob: Job? = null
    private var loadJob: Job? = null
    private var validationJob: Job? = null
    private val validationLock = Mutex()

    init { if (vault?.exists() == true) restore(vault) }

    /** Continue the saved sign-in. Twitch asks apps to check it again at every launch. */
    private fun restore(vault: TwitchSessionStore) {
        restoring = true
        val run = epoch
        scope.launch {
            try {
                val saved = withContext(Dispatchers.IO) { vault.load() }
                if (epoch != run) return@launch
                if (saved == null) { vault.clear(); return@launch }
                saved.grant.onRenewed = { if (epoch == run) vault.save(it) }
                val current = try { gateway.validate(saved) }
                    catch (e: TwitchAuthException) {
                        if (!e.retryable) throw e
                        // Offline: keep using a sign-in that has not expired, and check it as soon as possible.
                        if (saved.expiresAtMillis <= System.currentTimeMillis()) {
                            if (epoch == run) accountError = "Couldn’t reach Twitch to restore your sign-in. Restart the app to try again."
                            return@launch
                        }
                        saved
                    }
                if (epoch != run || session != null) return@launch
                if (current.accessToken != saved.accessToken) vault.save(current)
                remembered = true
                session = current
                startValidation(run, if (current === saved) 60_000L else null)
                load(CatalogPage())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // After a new sign-in the file holds that one.
                if (epoch != run) return@launch
                vault.clear()
                accountError = SIGN_IN_ENDED
            } finally {
                restoring = false
            }
        }
    }

    /** Sign in with a code confirmed on twitch.tv. */
    fun signInWithCode() = start { run ->
        gateway.deviceLogin(wantChat, wantChat && wantChatWrite) { if (epoch == run) devicePrompt = it }
    }

    /** Sign in through the viewer's own Twitch app. */
    fun signIn() {
        val id = clientId.trim()
        if (!signingIn && session == null && !id.matches(Regex("[A-Za-z0-9]{1,128}"))) {
            accountError = "Enter the public Client ID of your Twitch desktop app."
            return
        }
        start { gateway.login(id, wantChat, wantChat && wantChatWrite) }
    }

    private fun start(login: suspend (Long) -> TwitchSession) {
        if (signingIn || session != null) return
        accountError = null
        devicePrompt = null
        signingIn = true
        liveJob?.cancel()
        loadingLive = false
        val run = ++epoch
        loginJob = scope.launch {
            try {
                val signedIn = login(run)
                if (epoch != run || !isActive) return@launch
                session = signedIn
                showLogin = false
                remembered = vault != null && staySignedIn && vault.save(signedIn)
                if (!remembered) vault?.clear()
                signedIn.grant.onRenewed = { if (epoch == run && remembered) vault?.save(it) }
                startValidation(run)
                load(CatalogPage())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (epoch == run) accountError = (e as? TwitchAuthException)?.message
                    ?: "Sign-in failed. Check your network, then retry."
            } finally {
                if (epoch == run) { signingIn = false; devicePrompt = null }
            }
        }
    }

    private fun startValidation(run: Long, firstCheck: Long? = null) {
        validationJob = scope.launch {
            var retryAfter = firstCheck
            while (isActive && epoch == run) {
                val active = session ?: break
                delay(retryAfter ?: validationDelay(active.expiresAtMillis, System.currentTimeMillis()))
                try {
                    checkSession(active, run) ?: break
                    retryAfter = null
                } catch (_: TwitchAuthException) {
                    // Only temporary failures on a still-current grant reach here.
                    // Retry at most once per minute, or at expiry if sooner.
                    retryAfter = (active.expiresAtMillis - System.currentTimeMillis()).coerceIn(1L, 60_000L)
                }
            }
        }
    }

    private suspend fun checkSession(old: TwitchSession, run: Long): TwitchSession? = validationLock.withLock {
        if (epoch != run) return@withLock null
        val active = session ?: return@withLock null
        if (old !== active) return@withLock active
        try {
            val replacement = gateway.validate(active)
            currentCoroutineContext().ensureActive()
            if (epoch != run) return@withLock null
            if (replacement.userId != active.userId || replacement.clientId != active.clientId) {
                clear("Account changed. Please sign in again.")
                return@withLock null
            }
            session = replacement
            // Twitch replaces the refresh token on every use, so the saved copy must follow.
            if (remembered && replacement.accessToken != active.accessToken) vault?.save(replacement)
            replacement
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (epoch != run) return@withLock null
            if (e is TwitchAuthException && e.retryable && System.currentTimeMillis() < active.expiresAtMillis)
                throw e
            // A network problem at expiry must not delete a sign-in that can still be renewed at the next launch.
            clear(SIGN_IN_ENDED, forget = !(e is TwitchAuthException && e.retryable))
            null
        }
    }

    fun disconnect() {
        val old = session
        clear(null)
        if (old != null) {
            val run = epoch
            scope.launch {
                try {
                    gateway.revoke(old)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (run == epoch) accountError =
                        "Signed out here. Twitch couldn’t confirm disconnection. Check your Twitch connections."
                }
            }
        }
    }

    private fun clear(message: String?, forget: Boolean = true) {
        if (forget && remembered) vault?.clear()
        remembered = false
        ++epoch
        ++request
        loginJob?.cancel()
        loadJob?.cancel()
        validationJob?.cancel()
        liveJob?.cancel()
        liveNow = emptyList()
        loadingLive = false
        loginJob = null
        loadJob = null
        validationJob = null
        session = null
        chatRoom = null
        stopWatching()
        signingIn = false
        devicePrompt = null
        loading = false
        pageError = null
        accountError = message
        query = ""
        page = CatalogPage()
        navigationProbe = null
        trail = emptyList()
        rows = emptyList()
        resetList()
    }

    private fun resetList() {
        next = null
        moreJob?.cancel()
        loadingMore = false
        moreError = null
        about = null
    }

    /** Search again in the kind of results shown last. */
    fun search(section: TwitchSection = page.section.takeIf { TwitchSection.Search in it.tabs } ?: TwitchSection.Search) {
        val q = query.trim()
        if (q.isEmpty()) return
        if ('/' in q && openLink(q)) return
        updateShelf(shelf.searched(q))
        load(CatalogPage(section, q, "Results for “$q”"))
    }

    /** A pasted channel, video or clip link opens directly, including a video's ?t= position. */
    private fun openLink(text: String): Boolean {
        val handoff = TwitchVodHandoff.parseLink(TwitchLink.withScheme(text))
        val link = TwitchLink.parse(text) ?: handoff?.let { TwitchLink.parse("https://www.twitch.tv/videos/${it.vodId}") } ?: return false
        val serial = ++request
        loadJob?.cancel()
        pageError = null
        page = CatalogPage(TwitchSection.Search, text, link.label)
        trail = emptyList()
        rows = emptyList()
        resetList()
        loading = true
        loadJob = scope.launch {
            try {
                val item = gateway.resolve(link)
                if (serial != request) return@launch
                if (item == null) pageError = "That link isn’t available on Twitch."
                else {
                    rows = listOf(item)
                    play(item, handoff?.positionMillis)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (serial == request) pageError = (e as? HelixException)?.message ?: "Couldn’t open that link."
            } finally {
                if (serial == request) loading = false
            }
        }
        return true
    }

    /** Open a list about this category, or about the channel of this item. */
    fun drill(section: TwitchSection, item: HelixItem) {
        val subject = if (item.kind == HelixKind.GAME) item.copy(viewers = null) else channelOf(item) ?: return
        load(CatalogPage.of(section, subject), if (page.subject == subject) trail else further())
    }

    private fun further() = (trail + page).takeLast(MAX_TRAIL)
    fun back() { origin?.let { load(it, trail.dropLast(1)) } }

    /** Another tab of this page. */
    fun show(section: TwitchSection) {
        val subject = page.subject
        when {
            subject != null -> load(CatalogPage.of(section, subject), trail)
            TwitchSection.Search in section.tabs -> load(page.copy(section = section), trail)
            else -> load(CatalogPage(section))
        }
    }

    fun arrange(options: BrowseOptions) = load(page.copy(options = options), trail)
    /** For the player, without leaving what is open. */
    suspend fun channelInfo(channelId: String): ChannelAbout? = gateway.about(channelId)

    fun openTeam(name: String, label: String) = load(CatalogPage(TwitchSection.Team, name, label), further())

    fun reload() = load(page, trail)

    /** Live channels offered inside the player: the ones followed, or popular ones when none of those is live. */
    var liveNow by mutableStateOf<List<HelixItem>>(emptyList())
        private set
    var livePopular by mutableStateOf(false)
        private set
    var loadingLive by mutableStateOf(false)
        private set
    private var liveJob: Job? = null

    fun refreshLive() {
        if (loadingLive) return
        val run = epoch
        loadingLive = true
        liveJob = scope.launch {
            try {
                val followed = if (session == null && shelf.follows.isEmpty()) emptyList() else fetch(CatalogPage(TwitchSection.Following), run)?.items ?: return@launch
                val rows = followed.ifEmpty { fetch(CatalogPage(TwitchSection.Popular), run)?.items ?: return@launch }
                if (epoch != run) return@launch
                livePopular = followed.isEmpty()
                liveNow = rows.filter { it.live }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The previous list stays; the menu says when there is none.
            } finally {
                if (epoch == run) loadingLive = false
            }
        }
    }

    /** Followed channels that are live, or null when there is nothing to look at. */
    suspend fun followedLive(): List<HelixItem>? =
        if (session == null && shelf.follows.isEmpty()) null else fetch(CatalogPage(TwitchSection.Following), epoch)?.items

    /** Rows from the account or from public lists. Null when the sign-in ended meanwhile. */
    private suspend fun fetch(target: CatalogPage, run: Long, after: String? = null): CatalogRows? {
        val found = if (session == null || target.section !in setOf(TwitchSection.Following, TwitchSection.Channels, TwitchSection.NewVideos))
            gateway.browse(target, shelf.follows, after)
        else {
            val videos = target.section == TwitchSection.NewVideos
            val own = fromAccount(if (videos) CatalogPage(TwitchSection.Channels) else target, run) ?: return null
            // Channels followed on this computer are listed next to the account's own follows.
            if (videos) gateway.browse(target, own + shelf.follows)
            else if (shelf.follows.isEmpty()) CatalogRows(own)
            else CatalogRows(own + gateway.browse(target, shelf.follows).items.filter { extra -> own.none { it.broadcasterId == extra.broadcasterId } })
        }
        if (target.section != TwitchSection.Channels) return found
        return CatalogRows(when (target.options.channels) {
            ChannelOrder.Followed -> found.items
            ChannelOrder.Name -> found.items.sortedBy { it.title.lowercase() }
            ChannelOrder.LastLive -> gateway.lastLive(found.items.map { it.id }).let { last -> found.items.sortedByDescending { last[it.id] ?: 0 } }
        })
    }

    private suspend fun fromAccount(target: CatalogPage, run: Long): List<HelixItem>? {
        val initial = session ?: return null
        return try {
            gateway.list(initial, target)
        } catch (e: HelixException) {
            if (e.status != 401) throw e
            currentCoroutineContext().ensureActive()
            gateway.list(checkSession(initial, run) ?: return null, target)
        }
    }

    /** Where the list shown goes on. */
    private var next: String? = null
    private var moreJob: Job? = null
    var loadingMore by mutableStateOf(false)
        private set
    var moreError by mutableStateOf<String?>(null)
        private set
    var about by mutableStateOf<ChannelAbout?>(null)
        private set

    private fun describe(e: Exception) = when (e) {
        is TwitchAuthException -> "Couldn’t verify access with Twitch. Check your connection and retry."
        is HelixException -> e.message
        else -> "Unable to load Twitch. Please try again."
    }

    /** Add the next rows to the list, when its end comes into view. */
    fun loadMore() {
        val first = next ?: return
        if (loading || loadingMore) return
        val run = epoch
        val serial = request
        val target = page
        loadingMore = true
        moreError = null
        moreJob = scope.launch {
            try {
                var cursor = first
                val known = rows.mapTo(HashSet()) { it.kind to it.id }
                // Streams move between pages while they are read, so a page can hold nothing new.
                for (attempt in 1..5) {
                    val found = fetch(target, run, cursor) ?: return@launch
                    if (serial != request) return@launch
                    val fresh = found.items.filter { known.add(it.kind to it.id) }
                    rows = rows + fresh
                    next = found.next.takeIf { it != cursor }
                    cursor = next ?: break
                    if (fresh.isNotEmpty()) break
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (serial == request) moreError = describe(e)
            } finally {
                if (serial == request) loadingMore = false
            }
        }
    }

    /** Without a [path] this starts over, and there is no way back. */
    fun load(target: CatalogPage, path: List<CatalogPage> = emptyList()) {
        val initial = session
        val run = epoch
        val serial = ++request
        loadJob?.cancel()
        pageError = null
        page = target
        navigationProbe = DesktopPerformance.beginCatalog(target.section)
        trail = path
        resetList()
        val local = kept(target.section)
        rows = local.orEmpty()
        loading = local == null
        if (!loading) return
        loadJob = scope.launch {
            try {
                if (target.section == TwitchSection.About) {
                    val found = gateway.about(target.argument)
                    if (!isActive || serial != request) return@launch
                    about = found
                    if (found == null) pageError = "That channel isn’t available on Twitch."
                    return@launch
                }
                val result = fetch(target, run) ?: return@launch
                if (!isActive || serial != request) return@launch
                rows = result.items.distinctBy { it.kind to it.id }
                next = result.next
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (serial != request) return@launch
                if (initial != null && e is HelixException && e.status == 401) clear(SIGN_IN_ENDED)
                else pageError = describe(e)
            } finally {
                if (serial == request) loading = false
            }
        }
    }
}

private const val MAX_TRAIL = 30

internal fun validationDelay(expiry: Long, now: Long) =
    (expiry - now - 60_000L).coerceIn(15_000L, 3_600_000L)

@Composable
internal fun rememberTwitchAccount(): TwitchAccountState {
    val scope = rememberCoroutineScope()
    return remember(scope) { TwitchAccountState(scope, shelfStore = TwitchShelfStore(), vault = TwitchSessionStore.forThisComputer(),
        shield = SpoilerShield(SpoilerRulesStore()), downloads = TwitchDownloads(scope, TwitchDownloadStore())) }
}

private val Ink @Composable get() = LocalLook.current.page
private val CardSurface @Composable get() = LocalLook.current.card
private val Accent @Composable get() = LocalLook.current.accent
private val MainText @Composable get() = LocalLook.current.text
private val Quiet @Composable get() = LocalLook.current.quiet
private val Warning @Composable get() = LocalLook.current.warning
private val Active @Composable get() = LocalLook.current.good

@Composable
internal fun TwitchAccountUi(
    account: TwitchAccountState,
    settings: DesktopSettings = DesktopSettings(),
    links: (() -> Unit)? = null,
    preferences: (() -> Unit)? = null,
    stats: (() -> Unit)? = null,
    openFile: (() -> Unit)? = null,
    onSettings: ((DesktopSettings) -> Unit)? = null,
    activeShellView: ShellView = ShellView.Browse,
    onSelectShellView: ((ShellView) -> Unit)? = null,
    shellViewContent: (@Composable (ShellView) -> Unit)? = null,
) {
    val look = LocalLook.current
    val user = account.session
    val search = remember { FocusRequester() }
    val embedHost = remember { TwitchEmbedHost() }
    val canWatch = remember(embedHost) { embedHost.available() }
    val selection = account.watchSelection
    var handoffDialog by remember(account.epoch) { mutableStateOf(false) }
    var folderDialog by remember(account.epoch) { mutableStateOf(false) }
    var shieldDialog by remember { mutableStateOf(false) }
    var sidebarCollapsed by remember { mutableStateOf(false) }
    var compactSearchOpen by remember { mutableStateOf(false) }

    // Remember the latest live followed channels so the sidebar quick-switch list stays populated across Games, Stats, and Settings.
    var cachedFollowedLive by remember(account.epoch) { mutableStateOf<List<HelixItem>>(emptyList()) }
    var showAllSidebarLive by remember { mutableStateOf(false) }
    LaunchedEffect(account.page.section, account.rows) {
        if (account.page.section == TwitchSection.Following && account.rows.isNotEmpty()) {
            cachedFollowedLive = account.rows.filter { it.live }.take(24)
        }
    }
    val allSidebarLive = remember(cachedFollowedLive, account.liveNow) {
        if (cachedFollowedLive.isNotEmpty()) cachedFollowedLive else account.liveNow.filter { it.live }
    }

    if (folderDialog && user != null) WindowsResumeFolderDialog(account.watchProgress.folder, user.userId) { folderDialog = false }
    if (handoffDialog && user != null) TwitchVodHandoffDialog(user, onWatch = {
        handoffDialog = false
        account.watchHandoff(it)
    }, onDismiss = { handoffDialog = false })
    if (shieldDialog) SpoilerShieldDialog(account.shield, settings.spoilerShield, { onSettings?.invoke(settings.copy(spoilerShield = it)) }) { shieldDialog = false }

    fun navigateSection(section: TwitchSection) {
        account.showLogin = false
        onSelectShellView?.invoke(ShellView.Browse)
        if (selection != null) account.stopWatching()
        account.load(CatalogPage(section))
    }

    fun openShellDestination(view: ShellView) {
        when (view) {
            ShellView.Browse -> onSelectShellView?.invoke(ShellView.Browse)
            ShellView.Downloads -> if (onSelectShellView != null && shellViewContent != null) onSelectShellView(ShellView.Downloads) else account.showDownloads = true
            ShellView.Stats -> if (onSelectShellView != null && shellViewContent != null) onSelectShellView(ShellView.Stats) else stats?.invoke()
            ShellView.Settings -> if (onSelectShellView != null && shellViewContent != null) onSelectShellView(ShellView.Settings) else preferences?.invoke()
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().frame()) {
        val viewportWidth = maxWidth
        val viewportHeight = maxHeight
        val isCompact = viewportWidth < 680.dp
        val isWide = viewportWidth >= 1020.dp
        // Keep the sidebar hidden or rail-only when embedding WebView2 so we never trip its 820dp detach threshold.
        val showSidebar = !isCompact && selection == null
        val sidebarExpanded = showSidebar && isWide && !sidebarCollapsed
        val gutter = if (isCompact) 12.dp else if (viewportWidth < 900.dp) 18.dp else 24.dp

        Row(
            Modifier.fillMaxSize().onPreviewKeyEvent {
                if (it.type != KeyEventType.KeyDown) false
                else when {
                    it.key == Key.Escape && account.signingIn -> { account.disconnect(); true }
                    it.key == Key.Escape && selection != null -> { account.stopWatching(); true }
                    it.key == Key.Escape && activeShellView != ShellView.Browse -> { onSelectShellView?.invoke(ShellView.Browse); true }
                    it.key == Key.Escape && account.chatRoom != null -> { account.chatRoom = null; true }
                    it.key == Key.Escape && account.origin != null -> { account.back(); true }
                    (it.key == Key.F || it.key == Key.K) && it.isCtrlPressed && activeShellView == ShellView.Browse &&
                        !account.showLogin && !account.signingIn && selection == null &&
                        (account.chatRoom == null || viewportWidth >= 900.dp) -> {
                        if (isCompact) compactSearchOpen = true
                        else search.requestFocus()
                        true
                    }
                    else -> false
                }
            },
        ) {
            if (showSidebar) {
                val maxSidebarRows = if (showAllSidebarLive) allSidebarLive.size else ((viewportHeight.value - 420f) / 38f).toInt().coerceIn(6, 12)
                AmethystSidebar(
                    expanded = sidebarExpanded,
                    showLiveList = sidebarExpanded && viewportHeight >= 520.dp && allSidebarLive.isNotEmpty(),
                    activeSection = if (activeShellView == ShellView.Browse && !account.showLogin) account.page.section else null,
                    activeShellView = activeShellView,
                    liveChannels = allSidebarLive.take(maxSidebarRows),
                    hiddenLiveCount = (allSidebarLive.size - maxSidebarRows).coerceAtLeast(0),
                    downloadsActive = account.downloads.active,
                    spoilerShield = settings.spoilerShield,
                    shield = account.shield,
                    hasStats = stats != null || (onSelectShellView != null && shellViewContent != null),
                    hasSettings = preferences != null || (onSelectShellView != null && shellViewContent != null),
                    onToggleExpand = { sidebarCollapsed = !sidebarCollapsed },
                    onShowMoreLive = { showAllSidebarLive = true },
                    onSelectSection = ::navigateSection,
                    onPlayLive = { item -> account.play(item) },
                    onSelectShellView = ::openShellDestination,
                )
            }

            // Beside the sidebar the page is a sheet lying on the frame; without it, it fills the window.
            Column((if (showSidebar) Modifier.weight(1f).fillMaxHeight().padding(end = 8.dp, bottom = 8.dp).sheet() else Modifier.weight(1f).fillMaxHeight()).pageGlow()) {
                if (selection != null && user != null) {
                    // Minimal single top strip during embedded Twitch playback
                    Row(
                        Modifier.fillMaxWidth().height(44.dp).padding(horizontal = gutter),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        ThystLogo(size = 18.dp)
                        Text("ThystTV", color = MainText, style = ThystType.title)
                        Spacer(Modifier.weight(1f))
                        TButton("Sign out", ButtonVariant.Ghost, compact = true) { account.disconnect() }
                    }
                    HorizontalDivider(color = look.line)
                    key(account.epoch, selection) {
                        TwitchPlaybackUi(
                            selection, user, settings, embedHost, account.watchProgress, account::stopWatching,
                            extraControls = if (selection.returnLive != null) ({
                                TButton("Back to live channel", ButtonVariant.Primary, compact = true, onClick = account::goLive)
                            }) else if (selection.target.kind == TwitchWatchTarget.Kind.Live) ({
                                LiveArchiveControls(account)
                            }) else null,
                        )
                    }
                } else if (activeShellView != ShellView.Browse && shellViewContent != null) {
                    // Full-page Settings, Watch Stats, or Downloads inside the unified Amethyst Stage shell
                    if (isCompact) {
                        CompactSubpageBar(
                            title = when (activeShellView) {
                                ShellView.Downloads -> "Downloads"
                                ShellView.Stats -> "Watch stats"
                                ShellView.Settings -> "Settings"
                                ShellView.Browse -> ""
                            },
                            onBack = { onSelectShellView?.invoke(ShellView.Browse) },
                        )
                        HorizontalDivider(color = look.line)
                    }
                    Box(Modifier.fillMaxSize()) {
                        shellViewContent(activeShellView)
                    }
                } else if (user == null && (account.showLogin || account.signingIn)) {
                    Row(
                        Modifier.fillMaxWidth().height(48.dp).padding(horizontal = gutter),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TIconButton(TIcon.Back, "Back to browse") {
                            if (account.signingIn) account.disconnect()
                            account.showLogin = false
                        }
                        Text("Sign in to Twitch", color = MainText, style = ThystType.heading)
                    }
                    HorizontalDivider(color = look.line)
                    LoginView(
                        account,
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = gutter, vertical = 24.dp),
                    )
                } else key(account.epoch) {
                    val room = account.chatRoom.takeIf { user != null }
                    LaunchedEffect(account.restoring) {
                        if (!account.restoring && user == null && account.rows.isEmpty() && !account.loading && account.pageError == null)
                            account.load(CatalogPage(if (account.shelf.follows.isEmpty()) TwitchSection.Popular else TwitchSection.Following))
                    }
                    var clearing by remember { mutableStateOf(false) }
                    if (clearing) ClearHistoryDialog(account) { clearing = false }

                    AmethystTopBar(
                        account = account,
                        user = user,
                        search = search,
                        settings = settings,
                        isCompact = isCompact,
                        viewportWidth = viewportWidth,
                        compactSearchOpen = compactSearchOpen,
                        onToggleCompactSearch = { compactSearchOpen = !compactSearchOpen },
                        canWatch = canWatch,
                        gutter = gutter,
                        onNavigateSection = ::navigateSection,
                        onOpenShellView = ::openShellDestination,
                        onOpenShield = { shieldDialog = true },
                        onOpenClearHistory = { clearing = true },
                        onOpenFile = openFile?.let { open -> { account.stopWatching(); open() } },
                        onOpenPreviews = {
                            if (account.signingIn) account.disconnect()
                            account.stopWatching()
                            account.showingTwitch = false
                        },
                        onOpenLinks = links,
                        onOpenHandoff = if (user != null && canWatch) ({ handoffDialog = true }) else null,
                        onOpenFolder = if (user != null && canWatch) ({ folderDialog = true }) else null,
                    )

                    Row(Modifier.fillMaxSize()) {
                        if (room == null || viewportWidth >= 900.dp) {
                            Column(Modifier.weight(1f).fillMaxHeight().padding(horizontal = gutter)) {
                                Catalog(account, user, settings, isCompact, viewportWidth)
                            }
                        }
                        if (room != null && user != null) {
                            val pane = if (viewportWidth < 900.dp) Modifier.fillMaxWidth() else Modifier.width(340.dp)
                            key(room.broadcasterId) {
                                TwitchChatPanel(
                                    user, room.broadcasterId, room.login, { account.chatRoom = null },
                                    pane.fillMaxHeight(), settings,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactSubpageBar(title: String, onBack: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(44.dp).padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TIconButton(TIcon.Back, "Back", size = 32.dp, iconSize = 16.dp, onClick = onBack)
        Text(title, color = MainText, style = ThystType.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun AmethystSidebar(
    expanded: Boolean,
    showLiveList: Boolean,
    activeSection: TwitchSection?,
    activeShellView: ShellView,
    liveChannels: List<HelixItem>,
    hiddenLiveCount: Int,
    downloadsActive: Int,
    spoilerShield: Boolean,
    shield: SpoilerShield,
    hasStats: Boolean,
    hasSettings: Boolean,
    onToggleExpand: () -> Unit,
    onShowMoreLive: () -> Unit,
    onSelectSection: (TwitchSection) -> Unit,
    onPlayLive: (HelixItem) -> Unit,
    onSelectShellView: (ShellView) -> Unit,
) {
    val look = LocalLook.current
    Row(Modifier.fillMaxHeight()) {
        Column(
            Modifier
                .width(if (expanded) 216.dp else 56.dp)
                .fillMaxHeight()
                .padding(bottom = 10.dp),
        ) {
            // Brand header aligned with the 48dp top bar
            Row(
                Modifier.fillMaxWidth().height(48.dp).padding(horizontal = if (expanded) 14.dp else 0.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = if (expanded) Arrangement.spacedBy(9.dp) else Arrangement.Center,
            ) {
                ThystLogo(
                    modifier = if (!expanded) Modifier.pointerHoverIcon(PointerIcon.Hand).clickable(role = Role.Button, onClick = onToggleExpand) else Modifier,
                    size = 20.dp,
                )
                if (expanded) {
                    Text("ThystTV", Modifier.weight(1f), color = MainText, style = ThystType.title)
                    TIconButton(TIcon.SidebarToggle, "Collapse sidebar", size = 28.dp, iconSize = 15.dp, onClick = onToggleExpand)
                }
            }

            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 8.dp).padding(top = 2.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                val games = activeSection == TwitchSection.Games || activeSection == TwitchSection.MyGames
                if (expanded) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TNavTile(TIcon.Following, "Following", activeSection == TwitchSection.Following) { onSelectSection(TwitchSection.Following) }
                    TNavTile(TIcon.Popular, "Popular", activeSection == TwitchSection.Popular) { onSelectSection(TwitchSection.Popular) }
                    TNavTile(TIcon.Games, "Games", games) { onSelectSection(TwitchSection.Games) }
                } else {
                    TNavItem(TIcon.Following, "Following", activeSection == TwitchSection.Following, false) { onSelectSection(TwitchSection.Following) }
                    TNavItem(TIcon.Popular, "Popular", activeSection == TwitchSection.Popular, false) { onSelectSection(TwitchSection.Popular) }
                    TNavItem(TIcon.Games, "Games", games, false) { onSelectSection(TwitchSection.Games) }
                }

                if (expanded) {
                    Text("LIBRARY", color = Quiet, style = ThystType.overline, modifier = Modifier.padding(start = 10.dp, top = 10.dp, bottom = 3.dp))
                } else {
                    HorizontalDivider(Modifier.padding(vertical = 8.dp, horizontal = 6.dp), color = look.line)
                }

                TNavItem(TIcon.Channels, "Channels", activeSection == TwitchSection.Channels, expanded) { onSelectSection(TwitchSection.Channels) }
                TNavItem(TIcon.NewVideos, "New videos", activeSection == TwitchSection.NewVideos, expanded) { onSelectSection(TwitchSection.NewVideos) }
                TNavItem(TIcon.Saved, "Saved", activeSection == TwitchSection.Saved, expanded) { onSelectSection(TwitchSection.Saved) }
                TNavItem(TIcon.History, "History", activeSection == TwitchSection.History, expanded) { onSelectSection(TwitchSection.History) }

                if (showLiveList) {
                    Text("LIVE CHANNELS", color = Quiet, style = ThystType.overline, modifier = Modifier.padding(start = 10.dp, top = 12.dp, bottom = 3.dp))
                    liveChannels.forEach { channel ->
                        val hidden = shield.view(channel, spoilerShield).title
                        SidebarLiveRow(channel, hidden) { onPlayLive(channel) }
                    }
                    if (hiddenLiveCount > 0) {
                        TButton(
                            label = "Show $hiddenLiveCount more",
                            variant = ButtonVariant.Ghost,
                            compact = true,
                            modifier = Modifier.padding(top = 2.dp),
                            onClick = onShowMoreLive,
                        )
                    }
                }
            }

            Spacer(Modifier.height(6.dp))
            Column(Modifier.padding(horizontal = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                TNavItem(
                    TIcon.Downloads, "Downloads",
                    selected = activeShellView == ShellView.Downloads,
                    expanded = expanded,
                    badge = downloadsActive.takeIf { it > 0 }?.toString(),
                ) { onSelectShellView(ShellView.Downloads) }
                if (hasStats) TNavItem(TIcon.Stats, "Watch stats", activeShellView == ShellView.Stats, expanded) { onSelectShellView(ShellView.Stats) }
                if (hasSettings) TNavItem(TIcon.Settings, "Settings", activeShellView == ShellView.Settings, expanded) { onSelectShellView(ShellView.Settings) }
            }
        }
    }
}

@Composable
private fun SidebarLiveRow(item: HelixItem, spoilerHidden: Boolean, onClick: () -> Unit) {
    val look = LocalLook.current
    val source = remember { MutableInteractionSource() }
    val hover by source.collectIsHoveredAsState()
    Row(
        Modifier
            .fillMaxWidth()
            .clip(ThystShape.sm)
            .background(onFrame(false, hover))
            .pointerHoverIcon(PointerIcon.Hand)
            .clickable(interactionSource = source, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TChannelAvatar(item.title, size = 26.dp, live = false, login = item.login)
        Column(Modifier.weight(1f)) {
            Text(item.title, color = MainText, style = ThystType.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (item.gameName.isNotBlank()) {
                Text(item.gameName, color = Quiet, style = ThystType.caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Box(Modifier.size(6.dp).background(look.live, CircleShape))
            if (!spoilerHidden) {
                item.viewers?.let {
                    Text(compactCount(it), color = Quiet, style = ThystType.caption, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun AmethystTopBar(
    account: TwitchAccountState,
    user: TwitchSession?,
    search: FocusRequester,
    settings: DesktopSettings,
    isCompact: Boolean,
    viewportWidth: androidx.compose.ui.unit.Dp,
    compactSearchOpen: Boolean,
    onToggleCompactSearch: () -> Unit,
    canWatch: Boolean,
    gutter: androidx.compose.ui.unit.Dp,
    onNavigateSection: (TwitchSection) -> Unit,
    onOpenShellView: (ShellView) -> Unit,
    onOpenShield: () -> Unit,
    onOpenClearHistory: () -> Unit,
    onOpenFile: (() -> Unit)?,
    onOpenPreviews: () -> Unit,
    onOpenLinks: (() -> Unit)?,
    onOpenHandoff: (() -> Unit)?,
    onOpenFolder: (() -> Unit)?,
) {
    val look = LocalLook.current
    var navMenuOpen by remember { mutableStateOf(false) }
    var toolsMenuOpen by remember { mutableStateOf(false) }
    var accountMenuOpen by remember { mutableStateOf(false) }
    val shieldActive = settings.spoilerShield || account.shield.rules.rules.isNotEmpty()

    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().height(if (isCompact) 44.dp else 48.dp).padding(horizontal = gutter),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (isCompact) 6.dp else 10.dp),
        ) {
            if (isCompact) {
                Box {
                    TIconButton(TIcon.Menu, "Navigation menu", size = 32.dp, iconSize = 17.dp) { navMenuOpen = true }
                    DropdownMenu(navMenuOpen, { navMenuOpen = false }) {
                        listOf(
                            TwitchSection.Following, TwitchSection.Popular, TwitchSection.Games,
                            TwitchSection.Channels, TwitchSection.NewVideos, TwitchSection.Saved, TwitchSection.History,
                        ).forEach { section ->
                            DropdownMenuItem(
                                text = { Text(section.label, fontWeight = if (account.page.section == section) FontWeight.Bold else null) },
                                onClick = { navMenuOpen = false; onNavigateSection(section) },
                            )
                        }
                        HorizontalDivider()
                        DropdownMenuItem({ Text("Downloads") }, { navMenuOpen = false; onOpenShellView(ShellView.Downloads) })
                        DropdownMenuItem({ Text("Watch stats") }, { navMenuOpen = false; onOpenShellView(ShellView.Stats) })
                        DropdownMenuItem({ Text("Settings") }, { navMenuOpen = false; onOpenShellView(ShellView.Settings) })
                    }
                }
            }

            if (account.origin != null) {
                TIconButton(TIcon.Back, "Back", size = 30.dp, iconSize = 16.dp) { account.back() }
            }

            // Section / Page Heading
            Text(
                account.page.heading,
                color = MainText,
                style = if (isCompact) ThystType.title else ThystType.heading,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = if (isCompact) Modifier.weight(1f) else Modifier.widthIn(max = 220.dp),
            )

            // Context actions for channel/game drill-in pages
            account.page.subject?.let { subject ->
                if (!isCompact) {
                    val following = account.shelf.isFollowing(subject)
                    TButton(
                        label = if (following) "Following" else "Follow",
                        variant = ButtonVariant.Subtle,
                        icon = if (following) TIcon.HeartFilled else TIcon.Heart,
                        active = following,
                        compact = true,
                    ) { account.toggleFollow(subject) }
                    if (subject.kind == HelixKind.CHANNEL) {
                        TButton("Record", ButtonVariant.Subtle, icon = TIcon.Record, compact = true) { account.downloading = subject }
                    }
                }
            }
            if (account.page.section == TwitchSection.History && account.rows.isNotEmpty() && !isCompact) {
                TButton("Clear", ButtonVariant.Ghost, compact = true, onClick = onOpenClearHistory)
            }

            if (!isCompact) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    TopSearchField(
                        account = account,
                        search = search,
                        modifier = Modifier.widthIn(max = 380.dp).fillMaxWidth(),
                    )
                }
            }

            // Right utility controls
            if (isCompact) {
                TIconButton(TIcon.Search, "Search", active = compactSearchOpen, size = 32.dp, iconSize = 16.dp, onClick = onToggleCompactSearch)
            } else {
                TIconButton(TIcon.Refresh, "Refresh", size = 32.dp, iconSize = 16.dp) { account.reload() }
            }

            if (shieldActive && viewportWidth >= 860.dp) {
                TButton(
                    label = if (settings.spoilerShield) "Shield on" else "Shield rules",
                    variant = ButtonVariant.Subtle,
                    icon = TIcon.Shield,
                    active = true,
                    compact = true,
                    onClick = onOpenShield,
                )
            } else {
                TIconButton(
                    icon = if (shieldActive) TIcon.Shield else TIcon.ShieldOff,
                    contentDescription = if (shieldActive) "Spoiler Shield active" else "Spoiler Shield off",
                    active = shieldActive,
                    size = 32.dp,
                    iconSize = 16.dp,
                    onClick = onOpenShield,
                )
            }

            Box {
                TIconButton(TIcon.More, "More tools", size = 32.dp, iconSize = 16.dp) { toolsMenuOpen = true }
                DropdownMenu(toolsMenuOpen, { toolsMenuOpen = false }) {
                    if (isCompact) DropdownMenuItem({ Text("Refresh") }, { toolsMenuOpen = false; account.reload() })
                    onOpenFile?.let { DropdownMenuItem({ Text("Open local video…") }, { toolsMenuOpen = false; it() }) }
                    DropdownMenuItem({ Text("Offline previews") }, { toolsMenuOpen = false; onOpenPreviews() })
                    onOpenLinks?.let { DropdownMenuItem({ Text("Saved Twitch links") }, { toolsMenuOpen = false; it() }) }
                    onOpenHandoff?.let { DropdownMenuItem({ Text("Open VoD position…") }, { toolsMenuOpen = false; it() }) }
                    onOpenFolder?.let { DropdownMenuItem({ Text("Shared VoD folder…") }, { toolsMenuOpen = false; it() }) }
                    if (user != null) {
                        HorizontalDivider()
                        DropdownMenuItem({ Text("Sign out (@${user.login})") }, { toolsMenuOpen = false; account.disconnect() })
                    }
                }
            }

            // Account chip or Sign in button
            if (user != null) {
                Box {
                    val source = remember { MutableInteractionSource() }
                    val hover by source.collectIsHoveredAsState()
                    Row(
                        Modifier
                            .clip(ThystShape.pill)
                            .background(if (hover) look.control else Color.Transparent)
                            .pointerHoverIcon(PointerIcon.Hand)
                            .clickable(interactionSource = source, indication = null, role = Role.Button) { accountMenuOpen = true }
                            .padding(horizontal = if (viewportWidth >= 740.dp) 6.dp else 2.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        TChannelAvatar(user.login, size = 24.dp)
                        if (viewportWidth >= 740.dp) {
                            Text("@${user.login}", color = MainText, style = ThystType.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    DropdownMenu(accountMenuOpen, { accountMenuOpen = false }) {
                        DropdownMenuItem({ Text("Signed in as @${user.login}", color = Quiet) }, { accountMenuOpen = false }, enabled = false)
                        HorizontalDivider()
                        DropdownMenuItem({ Text("Sign out") }, { accountMenuOpen = false; account.disconnect() })
                    }
                }
            } else {
                TButton("Sign in", ButtonVariant.Primary, compact = true) { account.showLogin = true }
            }
        }

        if (isCompact && compactSearchOpen) {
            Row(
                Modifier.fillMaxWidth().padding(start = gutter, end = gutter, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                TopSearchField(account = account, search = search, modifier = Modifier.weight(1f))
                TButton("Go", ButtonVariant.Primary, compact = true) { account.search() }
            }
        }
    }
}

@Composable
private fun TopSearchField(account: TwitchAccountState, search: FocusRequester, modifier: Modifier = Modifier) {
    val look = LocalLook.current
    var focused by remember { mutableStateOf(false) }
    BasicTextField(
        value = account.query,
        onValueChange = { account.query = it.take(150) },
        singleLine = true,
        cursorBrush = SolidColor(Accent),
        textStyle = ThystType.bodySmall.copy(color = MainText),
        modifier = modifier
            .height(34.dp)
            .keepTyping()
            .focusRequester(search)
            .onFocusChanged { focused = it.isFocused }
            .semantics { contentDescription = "Search Twitch or paste a link" }
            .clip(ThystShape.sm)
            .background(if (look.light) look.sidebar else look.card)
            .border(1.dp, if (focused) Accent else if (look.light) look.outline.copy(alpha = 0.45f) else look.line, ThystShape.sm)
            .onPreviewKeyEvent {
                if (it.type == KeyEventType.KeyDown && (it.key == Key.Enter || it.key == Key.NumPadEnter)) {
                    account.search()
                    true
                } else false
            },
        decorationBox = { input ->
            Row(
                Modifier.fillMaxSize().padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                TIconGlyph(TIcon.Search, Quiet, size = 14.dp)
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (account.query.isEmpty()) {
                        Text("Search Twitch or paste a link…", color = Quiet, style = ThystType.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    input()
                }
                if (account.query.isNotEmpty()) {
                    TIconButton(TIcon.Close, "Clear search", size = 22.dp, iconSize = 12.dp) { account.query = "" }
                } else if (!focused) {
                    Box(
                        Modifier.clip(ThystShape.xs).background(look.control).padding(horizontal = 5.dp, vertical = 1.dp),
                    ) {
                        Text("Ctrl F", color = Quiet, style = ThystType.caption)
                    }
                }
                RecentSearches(account)
            }
        },
    )
}

@Composable
private fun ClearHistoryDialog(account: TwitchAccountState, close: () -> Unit) {
    var positions by remember { mutableStateOf(false) }
    AlertDialog(close, title = { Text("Clear history?") },
        confirmButton = { TextButton({ close(); account.clearHistory(positions) }) { Text("Clear") } },
        dismissButton = { TextButton(close) { Text("Cancel") } },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("This empties the list of what you watched on this PC. Watch stats are kept.")
                SettingSwitch("Also forget where you stopped in videos", positions) { positions = it }
            }
        })
}

@Composable
private fun LiveArchiveControls(account: TwitchAccountState) {
    val archive = account.liveArchive
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (archive == null) {
            if (account.checkingArchive) Text("Checking for a public recording…", color = Quiet, style = ThystType.caption)
            else TButton("Check recording", ButtonVariant.Subtle, compact = true, onClick = account::checkLiveArchive)
            account.archiveNotice?.let { Text(it, color = Quiet, style = ThystType.caption) }
        } else {
            TButton("Archive from start", ButtonVariant.Subtle, compact = true) { account.watchArchive(null) }
            listOf(30L, 60L, 120L).forEach { seconds ->
                val millis = seconds * 1000
                if (archive.covers(millis)) TButton("${seconds}s behind archive", ButtonVariant.Subtle, compact = true) {
                    account.watchArchive(millis)
                }
            }
        }
    }
}

@Composable
private fun LoginView(account: TwitchAccountState, modifier: Modifier) {
    val look = LocalLook.current
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Column(
            Modifier.widthIn(max = 640.dp).fillMaxWidth().clip(ThystShape.xl)
                .background(Brush.linearGradient(listOf(look.glow, CardSurface)))
                .border(1.dp, look.line, ThystShape.xl)
                .padding(26.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text("TWITCH  ·  DESKTOP", style = ThystType.overline, color = Accent)
            Text("See who’s live", style = ThystType.display, color = MainText)
            Text(
                "See the channels you follow on Twitch, write in chat and create clips. Watching and browsing work without an account.",
                style = ThystType.body, color = MainText,
            )
            val prompt = account.devicePrompt
            if (prompt != null) DeviceCodeView(prompt) { account.disconnect() }
            else if (account.signingIn) {
                LinearProgressIndicator(Modifier.fillMaxWidth(), color = Accent)
                Text(
                    if (account.ownApp) "Finish signing in in your browser. This window will update automatically."
                    else "Asking Twitch for a sign-in code…",
                    color = Quiet, style = ThystType.body,
                )
                TButton("Cancel sign-in", ButtonVariant.Secondary) { account.disconnect() }
            } else {
                if (account.ownApp) {
                    TwitchInput(
                        account.clientId, "Public Twitch Client ID", Modifier.fillMaxWidth(),
                        onChange = { account.clientId = it.take(128) }, submit = account::signIn,
                    )
                    SelectionContainer {
                        Text(
                            "Use a Public Twitch app with this exact redirect URL:\n${TwitchOAuth.REDIRECT_URI}",
                            color = Quiet, style = ThystType.bodySmall,
                        )
                    }
                    LoginOption("Read live chat", account.wantChat) {
                        account.wantChat = it
                        if (!it) account.wantChatWrite = false
                    }
                }
                if (account.wantChat) LoginOption(
                    "Allow sending chat messages and creating clips", account.wantChatWrite,
                    "Messages and clips are posted from your Twitch account.",
                ) { account.wantChatWrite = it }
                if (account.canStaySignedIn) LoginOption(
                    "Stay signed in on this PC", account.staySignedIn,
                    "Windows encrypts the sign-in for your Windows account.",
                ) { account.staySignedIn = it }
                account.accountError?.let { Text(it, color = Warning, style = ThystType.body) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (account.ownApp) TButton("Sign in with Twitch", ButtonVariant.Primary, onClick = account::signIn)
                    else TButton("Sign in with a code", ButtonVariant.Primary) { account.signInWithCode() }
                    TButton("Not now", ButtonVariant.Secondary) { account.showLogin = false }
                    TButton(if (account.ownApp) "Use a code instead" else "Use your own Twitch app", ButtonVariant.Ghost) {
                        account.ownApp = !account.ownApp
                    }
                }
                Text(
                    "Your password stays with Twitch." + if (account.canStaySignedIn) "" else " The sign-in is kept in memory until you quit.",
                    color = Quiet, style = ThystType.caption,
                )
            }
        }
        if (!account.signingIn) {
            Spacer(Modifier.height(16.dp))
            Text(
                "You can browse, watch and follow channels on this computer without signing in.",
                color = Quiet, style = ThystType.bodySmall,
            )
        }
    }
}

/** Twitch shows the same code, which proves the page belongs to this sign-in. */
@Composable
private fun DeviceCodeView(prompt: TwitchDevicePrompt, cancel: () -> Unit) {
    var browserError by remember(prompt) { mutableStateOf(false) }
    Text("Confirm this code on twitch.tv", color = MainText, style = ThystType.title)
    SelectionContainer {
        Text(prompt.userCode, color = Accent, style = ThystType.metric.copy(fontSize = 36.sp, letterSpacing = 4.sp))
    }
    Text("Your browser should open by itself. Approve only if the page shows this exact code.", color = Quiet, style = ThystType.body)
    LinearProgressIndicator(Modifier.fillMaxWidth(), color = Accent)
    if (browserError) Text("Couldn’t open your browser. Go to twitch.tv/activate and enter the code.", color = Warning, style = ThystType.bodySmall)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TButton("Open twitch.tv again", ButtonVariant.Primary, trailingIcon = TIcon.ExternalLink) {
            browserError = runCatching { java.awt.Desktop.getDesktop().browse(prompt.url) }.isFailure
        }
        TButton("Cancel sign-in", ButtonVariant.Secondary, onClick = cancel)
    }
}

@Composable
private fun LoginOption(label: String, checked: Boolean, detail: String? = null, change: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, change, modifier = Modifier.semantics { contentDescription = label })
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, color = MainText, style = ThystType.body)
            detail?.let { Text(it, color = Quiet, style = ThystType.caption) }
        }
    }
}

@Composable
private fun TwitchInput(
    value: String, hint: String, modifier: Modifier = Modifier,
    onChange: (String) -> Unit, submit: () -> Unit,
) {
    val look = LocalLook.current
    var focused by remember { mutableStateOf(false) }
    BasicTextField(
        value = value, onValueChange = onChange, singleLine = true,
        cursorBrush = SolidColor(Accent), textStyle = ThystType.body.copy(color = MainText),
        modifier = modifier.height(40.dp).keepTyping().onFocusChanged { focused = it.isFocused }
            .semantics { contentDescription = hint }
            .clip(ThystShape.sm).background(Ink).border(1.dp, if (focused) Accent else look.outline, ThystShape.sm)
            .onPreviewKeyEvent {
                if (it.type == KeyEventType.KeyDown && (it.key == Key.Enter || it.key == Key.NumPadEnter)) {
                    submit()
                    true
                } else false
            },
        decorationBox = { input ->
            Box(Modifier.fillMaxSize().padding(horizontal = 12.dp), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) Text(hint, color = Quiet, style = ThystType.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                input()
            }
        },
    )
}

@Composable
private fun ColumnScope.Catalog(
    account: TwitchAccountState,
    user: TwitchSession?,
    settings: DesktopSettings,
    isCompact: Boolean,
    viewportWidth: androidx.compose.ui.unit.Dp,
) {
    val look = LocalLook.current
    val scope = rememberCoroutineScope()
    var browserError by remember { mutableStateOf(false) }
    fun browse(item: HelixItem) {
        val link = item.url?.let { TwitchLink.parse(it) } ?: return
        scope.launch { browserError = !browseTwitch(link) }
    }

    val topGap = if (isCompact) 10.dp else 14.dp
    Spacer(Modifier.height(topGap))

    // Subtle status banner ONLY when there is a real account error or restoring state
    val accountProblem = account.accountError.takeIf { user == null }
    if (accountProblem != null || (user == null && account.restoring)) {
        Row(
            Modifier.fillMaxWidth().padding(bottom = 10.dp)
                .clip(ThystShape.sm).background(look.card).border(1.dp, look.line, ThystShape.sm)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                accountProblem ?: "Restoring your sign-in…",
                color = if (accountProblem != null) Warning else Quiet,
                style = ThystType.bodySmall,
                modifier = Modifier.weight(1f),
            )
            if (accountProblem != null) TButton("Sign in", ButtonVariant.Primary, compact = true) { account.showLogin = true }
        }
    }

    BrowseBar(account)

    if (browserError) Text("Couldn’t open your default browser.", color = Warning, style = ThystType.bodySmall, modifier = Modifier.padding(bottom = 8.dp))

    val about = account.about
    if (about != null) AboutPage(about, account::openTeam, Modifier.weight(1f))
    else if (account.loading) {
        LinearProgressIndicator(Modifier.fillMaxWidth(), color = Accent)
        Text("Loading from Twitch…", color = Quiet, style = ThystType.bodySmall, modifier = Modifier.padding(vertical = 16.dp))
    } else if (account.rows.isEmpty()) {
        val error = account.pageError
        Column(
            Modifier.fillMaxWidth()
                .measureCatalogPaint(account.navigationProbe, if (error == null) NavigationOutcome.Empty else NavigationOutcome.Error)
                .verticalScroll(rememberScrollState())
                .clip(ThystShape.lg).background(CardSurface).border(1.dp, look.line, ThystShape.lg).padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                error ?: when (account.page.section) {
                    TwitchSection.Following -> "Nobody you follow is live right now. Try Popular or browse your channels."
                    TwitchSection.Channels -> "You don’t follow any channels yet. Use Follow on any channel to keep it here."
                    TwitchSection.Saved -> "Nothing saved yet. Use Save on a video or clip to keep it here."
                    TwitchSection.History -> "Streams and videos you watch appear here. History stays on this computer."
                    TwitchSection.NewVideos -> "The channels you follow have no videos."
                    TwitchSection.MyGames -> "You don’t follow any games yet. Use Follow on a game to keep it here."
                    TwitchSection.Search, TwitchSection.SearchStreams, TwitchSection.SearchVideos, TwitchSection.SearchGames -> "No results. Try a different name."
                    else -> if (account.page.options == BrowseOptions()) "There’s nothing to show here right now." else "Nothing fits what you chose above."
                },
                color = if (error == null) Quiet else Warning,
                style = ThystType.body,
            )
            if (error != null) TButton("Retry", ButtonVariant.Primary) { account.reload() }
            else TButton("Browse popular streams", ButtonVariant.Primary) { account.load(CatalogPage(TwitchSection.Popular)) }
        }
    } else {
        val allowChat = user != null && "user:read:chat" in user.scopes
        val isGamesGrid = account.rows.all { it.kind == HelixKind.GAME }
        val gap = if (isCompact) 12.dp else 16.dp
        key(account.page) {
            val grid = rememberLazyGridState()
            LaunchedEffect(grid) {
                snapshotFlow { ((grid.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) >= account.rows.size - 12) to account.rows.size }
                    .collect { (near, _) -> if (near) account.loadMore() }
            }
            BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                val gridWidth = maxWidth
                val columnCount = when {
                    isGamesGrid && isCompact -> (gridWidth / 132.dp).toInt().coerceAtLeast(2)
                    isGamesGrid -> (gridWidth / 172.dp).toInt().coerceIn(3, 7)
                    isCompact -> (gridWidth / 240.dp).toInt().coerceAtLeast(1)
                    viewportWidth >= 1680.dp -> (gridWidth / 330.dp).toInt().coerceAtLeast(4)
                    viewportWidth >= 1020.dp && account.rows.size in 4..6 -> 3
                    else -> (gridWidth / 290.dp).toInt().coerceAtLeast(2)
                }
                // Compute one exact integer dp height for all game covers in a row so rounding never creates a 2px baseline offset.
                val uniformGameCoverHeight = if (isGamesGrid) {
                    val colWidth = ((gridWidth.value - gap.value * (columnCount - 1)) / columnCount).coerceAtLeast(100f)
                    (colWidth * (4f / 3f)).toInt().dp
                } else null

                LazyVerticalGrid(
                    columns = GridCells.Fixed(columnCount),
                    state = grid,
                    modifier = Modifier.fillMaxSize().measureCatalogPaint(account.navigationProbe, NavigationOutcome.Rows),
                    contentPadding = PaddingValues(bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(if (isGamesGrid) 18.dp else 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(gap),
                ) {
                    // This runs again on its own when the rows change, also to none.
                    val spotlight = account.rows.firstOrNull()?.takeIf {
                        it.kind == HelixKind.STREAM && it.live && !isCompact && gridWidth >= 720.dp && account.rows.size > columnCount &&
                            (account.page.section == TwitchSection.Following || account.page.section == TwitchSection.Popular)
                    }
                    if (spotlight != null) item("spotlight", { GridItemSpan(maxLineSpan) }) {
                        Spotlight(
                            spotlight, account.shield.view(spotlight, settings.spoilerShield),
                            following = account.shelf.isFollowing(spotlight),
                            onWatch = { account.play(spotlight) },
                            onFollow = { account.toggleFollow(spotlight) },
                            onAbout = { account.drill(TwitchSection.About, spotlight) },
                        )
                    }
                    items(if (spotlight == null) account.rows else account.rows.drop(1), key = { "${it.kind}:${it.id}" }) { item ->
                        CatalogCard(
                            item = item,
                            shield = account.shield,
                            shieldAll = settings.spoilerShield,
                            allowChat = allowChat,
                            compact = isCompact,
                            gameCoverHeight = uniformGameCoverHeight,
                            onOpen = { browse(item) },
                            onWatch = if (TwitchPlay.from(item) != null) { { account.play(item); Unit } } else null,
                            drill = { account.drill(it, item) },
                            chat = { account.chatRoom = item },
                            following = account.shelf.isFollowing(item),
                            onFollow = if (item.broadcasterId.isNotBlank() || item.kind == HelixKind.GAME) { { account.toggleFollow(item) } } else null,
                            openChannel = item.broadcasterId.isNotBlank() && item.broadcasterId != account.page.subject?.id,
                            saved = account.shelf.isSaved(item),
                            keeps = account.page.section == TwitchSection.Saved,
                            onSave = if (item.kind == HelixKind.VIDEO || item.kind == HelixKind.CLIP) { { account.toggleSaved(item) } } else null,
                            onDownload = if (item.kind == HelixKind.VIDEO || item.kind == HelixKind.CLIP || item.kind == HelixKind.STREAM) { { account.downloading = item } } else null,
                        )
                    }
                    val problem = account.moreError
                    if (account.loadingMore || problem != null) item("more", { GridItemSpan(maxLineSpan) }) {
                        if (problem == null) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Accent)
                        else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(problem, color = Warning, style = ThystType.bodySmall)
                            TButton("Retry", ButtonVariant.Primary, compact = true, onClick = account::loadMore)
                        }
                    }
                }
            }
        }
    }
}

/** Extract clean broadcast title from Twitch's "Category · Stream title" subtitle format. */
private fun streamHeadline(item: HelixItem): String {
    if (item.kind != HelixKind.STREAM) return item.title
    val sub = item.subtitle.trim()
    if (sub.isEmpty()) return item.title
    val prefix = item.gameName.trim()
    if (prefix.isNotEmpty() && sub.startsWith("$prefix · ", ignoreCase = true)) {
        return sub.substring(prefix.length + 3).trim().ifEmpty { item.title }
    }
    return sub
}

@Composable
private fun CatalogCard(
    item: HelixItem,
    shield: SpoilerShield,
    shieldAll: Boolean,
    allowChat: Boolean,
    compact: Boolean,
    gameCoverHeight: androidx.compose.ui.unit.Dp? = null,
    onOpen: () -> Unit,
    onWatch: (() -> Unit)?,
    drill: (TwitchSection) -> Unit,
    chat: () -> Unit,
    following: Boolean,
    onFollow: (() -> Unit)?,
    openChannel: Boolean,
    saved: Boolean,
    keeps: Boolean,
    onSave: (() -> Unit)?,
    onDownload: (() -> Unit)?,
) {
    val look = LocalLook.current
    val game = item.kind == HelixKind.GAME
    val channel = item.kind == HelixKind.CHANNEL || item.kind == HelixKind.STREAM
    val spoilers = shield.view(item, shieldAll)
    var menuOpen by remember { mutableStateOf(false) }
    var spoilerMenu by remember { mutableStateOf(false) }
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val focused by interaction.collectIsFocusedAsState()

    val open = {
        if (game) drill(TwitchSection.Streams)
        else if (onWatch == null && channel) drill(TwitchSection.Videos)
        else (onWatch ?: onOpen)()
    }
    val openLabel = when {
        game -> "Browse ${item.title}"
        onWatch != null -> "Watch ${item.title}"
        channel -> "Open ${item.title} videos"
        else -> "Open on Twitch"
    }

    if (game) {
        GameCoverCard(
            item = item,
            following = following,
            hovered = hovered,
            focused = focused,
            coverHeight = gameCoverHeight,
            interaction = interaction,
            openLabel = openLabel,
            onOpen = open,
            onFollow = onFollow,
        )
        return
    }

    val url = if (spoilers.thumbnail) "" else item.thumbnail
    val loader = LocalThumbnailLoader.current
    val bitmap by produceState(loader.peek(url), url, loader) {
        value = loader.peek(url) ?: if (url.isNotEmpty()) loader.load(url) else null
    }
    // Spoiler Shield hides BOTH VOD duration and live stream uptime so match lengths are never leaked.
    val time = when {
        spoilers.title || spoilers.hidden -> null
        item.live -> uptime(item.startedAt)
        else -> item.vodDurationMillis?.let(::length)
    }

    // The picture carries the card; a frame only shows where the pointer or the keyboard is.
    val lift by animateFloatAsState(if (hovered || focused) 1f else 0f, tween(160))
    Column(
        Modifier
            .fillMaxWidth()
            .clip(ThystShape.lg)
            .background(look.cardHover.copy(alpha = lift))
            .border(if (focused) 1.5.dp else 1.dp, Accent.copy(alpha = if (focused) 1f else .5f * lift), ThystShape.lg),
    ) {
        // Consistent 16:9 media frame across both normal and shielded states so toggling Spoiler Shield never reflows the grid
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(ThystShape.lg)
                .background(Brush.linearGradient(listOf(look.glow, look.control)))
                .pointerHoverIcon(PointerIcon.Hand)
                .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClickLabel = openLabel, onClick = open),
            contentAlignment = Alignment.Center,
        ) {
            if (spoilers.thumbnail) {
                SpoilerThumbnailPlaceholder()
            } else if (bitmap != null) {
                Image(
                    bitmap!!,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize().scale(1f + .04f * lift),
                    contentScale = if (item.kind == HelixKind.CHANNEL) ContentScale.Fit else ContentScale.Crop,
                )
                // Soft bottom scrim ensures badge legibility over bright scenes
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .align(Alignment.BottomCenter)
                        .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xA608090F)))),
                )
            } else {
                Text(item.title.take(2).uppercase(), color = Accent, style = ThystType.display)
            }

            // Top-left status pill
            Box(Modifier.align(Alignment.TopStart).padding(8.dp)) {
                when {
                    item.live -> TLiveBadge("LIVE")
                    keeps && item.expiresAt != null -> TMediaPill(keptFor(item.expiresAt))
                    item.kind == HelixKind.VIDEO -> TMediaPill("VOD")
                    item.kind == HelixKind.CLIP -> TMediaPill("CLIP")
                    item.kind == HelixKind.CHANNEL -> TMediaPill("OFFLINE")
                    else -> TMediaPill("STREAM")
                }
            }

            // Top-right consolidated viewer & duration pill (keeps both lower corners completely clear of presenter insets)
            if (!spoilers.title) {
                val statsMeta = listOfNotNull(
                    item.viewers?.let { count ->
                        if (item.live) {
                            if (compact) compactCount(count) else "${compactCount(count)} viewers"
                        } else {
                            "${compactCount(count)} views"
                        }
                    },
                    time,
                ).joinToString("  ·  ")
                if (statsMeta.isNotBlank()) {
                    TMediaPill(statsMeta, Modifier.align(Alignment.TopEnd).padding(8.dp))
                }
            }

            // Hover play disc
            if (hovered && onWatch != null) {
                Box(
                    Modifier.size(44.dp).clip(CircleShape).background(look.scrim),
                    contentAlignment = Alignment.Center,
                ) {
                    TIconGlyph(TIcon.Play, Color.White, size = 19.dp)
                }
            }
        }

        // Clean metadata block + single quiet overflow trigger (zero button wall)
        Row(
            Modifier
                .fillMaxWidth()
                .pointerHoverIcon(PointerIcon.Hand)
                .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClickLabel = openLabel, onClick = open)
                .padding(start = 10.dp, end = 6.dp, top = if (compact) 8.dp else 10.dp, bottom = if (compact) 8.dp else 10.dp),
            verticalAlignment = if (spoilers.title) Alignment.CenterVertically else Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            val channelName = if (channel) item.title else "@${item.login}"
            // Avoid repeating red ring on cards that already display the red LIVE badge
            TChannelAvatar(channelName, size = if (compact) 28.dp else 34.dp, live = false, login = item.login)

            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (spoilers.title) {
                    // When Spoiler Shield is active, elevate channel identity cleanly with zero redundant "Title hidden" filler or blank lines
                    Text(
                        if (channel) item.title else "@${item.login}".ifBlank { "Channel" },
                        color = MainText,
                        style = ThystType.title,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        item.gameName.ifBlank { "Spoilers hidden" },
                        color = Quiet,
                        style = ThystType.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    Text(
                        streamHeadline(item),
                        color = MainText,
                        style = ThystType.cardTitle,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val secondLine = when {
                        item.kind == HelixKind.STREAM -> listOfNotNull(item.title, item.gameName.ifBlank { null }).joinToString(" · ")
                        else -> listOfNotNull("@${item.login}".takeIf { item.login.isNotBlank() }, item.gameName.ifBlank { null }).joinToString(" · ")
                    }
                    Text(
                        secondLine,
                        color = Quiet,
                        style = ThystType.caption,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Box {
                TIconButton(
                    icon = TIcon.More,
                    contentDescription = "More actions for ${item.title}",
                    size = 28.dp,
                    iconSize = 15.dp,
                    tint = Quiet,
                ) { menuOpen = true }
                DropdownMenu(menuOpen, { menuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text(if (onWatch != null) "Watch now" else if (channel) "Browse videos" else "Open on Twitch ↗") },
                        onClick = { menuOpen = false; open() },
                    )
                    onFollow?.let { follow ->
                        DropdownMenuItem(
                            text = { Text(if (following) "Unfollow" else "Follow") },
                            onClick = { menuOpen = false; follow() },
                        )
                    }
                    if (channel || openChannel) {
                        if (onWatch != null || openChannel) {
                            DropdownMenuItem({ Text("Channel videos") }, { menuOpen = false; drill(TwitchSection.Videos) })
                        }
                        if (channel) {
                            DropdownMenuItem({ Text("Channel clips") }, { menuOpen = false; drill(TwitchSection.Clips) })
                            DropdownMenuItem({ Text("About channel") }, { menuOpen = false; drill(TwitchSection.About) })
                        }
                    }
                    if (channel && allowChat) {
                        DropdownMenuItem({ Text("Open live chat") }, { menuOpen = false; chat() })
                    }
                    onSave?.let { save ->
                        DropdownMenuItem({ Text(if (saved) "Remove from Saved" else "Save for later") }, { menuOpen = false; save() })
                    }
                    onDownload?.let { dl ->
                        DropdownMenuItem({ Text(if (item.live) "Record stream…" else "Download…") }, { menuOpen = false; dl() })
                    }
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = { Text(if (spoilers.covered) "Spoiler Shield options…" else "Hide spoilers…") },
                        onClick = { menuOpen = false; spoilerMenu = true },
                    )
                    DropdownMenuItem({ Text("Open on Twitch ↗") }, { menuOpen = false; onOpen() })
                }
                SpoilerMenu(shield, item, spoilers, spoilerMenu) { spoilerMenu = false }
            }
        }
    }
}

/** The first live channel, shown large at the top of Following and Popular. */
@Composable
private fun Spotlight(item: HelixItem, spoilers: SpoilerView, following: Boolean, onWatch: () -> Unit, onFollow: () -> Unit, onAbout: () -> Unit) {
    // Its own colours are always dark, because the text lies on the picture's colours.
    CompositionLocalProvider(LocalLook provides LocalLook.current.forVideo) {
        val look = LocalLook.current
        val picture = rememberPicture(if (spoilers.thumbnail) "" else item.thumbnail)
        val source = remember { MutableInteractionSource() }
        val hover by source.collectIsHoveredAsState()
        val lift by animateFloatAsState(if (hover) 1f else 0f, tween(200))
        Box(
            Modifier.fillMaxWidth().height(248.dp).clip(ThystShape.xl).background(look.card)
                .border(1.dp, lerp(look.line, look.accent, .55f * lift), ThystShape.xl)
                .pointerHoverIcon(PointerIcon.Hand)
                .clickable(source, null, role = Role.Button, onClickLabel = "Watch ${item.title}", onClick = onWatch),
        ) {
            picture?.let { Ambient(it, .8f, Modifier.matchParentSize()) }
            Box(Modifier.matchParentSize().background(Brush.horizontalGradient(listOf(look.page.copy(alpha = .86f), look.page.copy(alpha = .5f)))))
            Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(horizontal = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TChannelAvatar(item.title, size = 40.dp, login = item.login)
                        Column(Modifier.weight(1f)) {
                            Text(item.title, color = look.text, style = ThystType.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (item.gameName.isNotBlank()) Text(item.gameName, color = look.quiet, style = ThystType.caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    Text(if (spoilers.title) "Live now" else streamHeadline(item), color = look.text, style = ThystType.display, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TButton("Watch", ButtonVariant.Primary, icon = TIcon.Play, onClick = onWatch)
                        TButton(if (following) "Following" else "Follow", ButtonVariant.Secondary, icon = if (following) TIcon.HeartFilled else TIcon.Heart, onClick = onFollow)
                        TIconButton(TIcon.Info, "About ${item.title}", size = 32.dp, onClick = onAbout)
                    }
                }
                Box(Modifier.fillMaxHeight().padding(10.dp).aspectRatio(16f / 9f).clip(ThystShape.lg).background(look.control), contentAlignment = Alignment.Center) {
                    if (spoilers.thumbnail) SpoilerThumbnailPlaceholder()
                    else if (picture != null) Image(picture, null, Modifier.fillMaxSize().scale(1f + .03f * lift), contentScale = ContentScale.Crop, filterQuality = FilterQuality.Medium)
                    TLiveBadge("LIVE", Modifier.align(Alignment.TopStart).padding(10.dp))
                    if (!spoilers.title) {
                        val facts = listOfNotNull(item.viewers?.let { "${compactCount(it)} viewers" }, uptime(item.startedAt)).joinToString("  ·  ")
                        if (facts.isNotBlank()) TMediaPill(facts, Modifier.align(Alignment.TopEnd).padding(10.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun SpoilerThumbnailPlaceholder() {
    val look = LocalLook.current
    Box(
        Modifier.fillMaxSize().background(Brush.linearGradient(listOf(look.glow, look.card))),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val step = 18.dp.toPx()
            val lineColor = look.accent.copy(alpha = 0.08f)
            var x = -size.height
            while (x < size.width + size.height) {
                drawLine(lineColor, Offset(x, size.height), Offset(x + size.height, 0f), 1.dp.toPx())
                x += step
            }
        }
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                Modifier.size(36.dp).clip(CircleShape).background(look.accentSubtle).border(1.dp, look.accent.copy(alpha = 0.35f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                TIconGlyph(TIcon.Shield, look.accent, size = 17.dp)
            }
            Text("Preview hidden", color = look.quiet, style = ThystType.caption)
        }
    }
}

@Composable
private fun GameCoverCard(
    item: HelixItem,
    following: Boolean,
    hovered: Boolean,
    focused: Boolean,
    coverHeight: androidx.compose.ui.unit.Dp?,
    interaction: MutableInteractionSource,
    openLabel: String,
    onOpen: () -> Unit,
    onFollow: (() -> Unit)?,
) {
    val look = LocalLook.current
    var menuOpen by remember { mutableStateOf(false) }
    val loader = LocalThumbnailLoader.current
    val bitmap by produceState(loader.peek(item.thumbnail), item.thumbnail, loader) {
        value = loader.peek(item.thumbnail) ?: if (item.thumbnail.isNotEmpty()) loader.load(item.thumbnail) else null
    }
    Column(
        Modifier
            .fillMaxWidth()
            .pointerHoverIcon(PointerIcon.Hand)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClickLabel = openLabel, onClick = onOpen),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Uniform 3:4 portrait box-art frame locked to exact row height (zero rounding misalignment)
        val coverModifier = if (coverHeight != null) Modifier.fillMaxWidth().height(coverHeight)
        else Modifier.fillMaxWidth().aspectRatio(3f / 4f)
        Box(
            coverModifier
                .clip(ThystShape.md)
                .background(Brush.verticalGradient(listOf(look.glow, look.card)))
                .border(
                    width = if (focused) 1.5.dp else 1.dp,
                    color = when {
                        focused -> Accent
                        hovered -> Accent.copy(alpha = 0.65f)
                        else -> look.line
                    },
                    shape = ThystShape.md,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (bitmap != null) {
                Image(bitmap!!, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else {
                Text(item.title.take(2).uppercase(), color = Accent, style = ThystType.display)
            }
            if (following) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(7.dp)
                        .size(24.dp)
                        .clip(CircleShape)
                        .background(look.scrim),
                    contentAlignment = Alignment.Center,
                ) {
                    TIconGlyph(TIcon.HeartFilled, Accent, size = 12.dp)
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 2.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(item.title, color = MainText, style = ThystType.cardTitle, maxLines = 2, overflow = TextOverflow.Ellipsis)
                item.viewers?.let {
                    Text("${compactCount(it)} viewers", color = Quiet, style = ThystType.caption, maxLines = 1)
                }
            }
            if (onFollow != null) {
                Box {
                    TIconButton(TIcon.More, "More options for ${item.title}", size = 24.dp, iconSize = 14.dp, tint = Quiet) { menuOpen = true }
                    DropdownMenu(menuOpen, { menuOpen = false }) {
                        DropdownMenuItem({ Text("Browse live streams") }, { menuOpen = false; onOpen() })
                        DropdownMenuItem({ Text(if (following) "Unfollow game" else "Follow game") }, { menuOpen = false; onFollow() })
                    }
                }
            }
        }
    }
}

internal interface ThumbnailLoader {
    fun peek(url: String): ImageBitmap? = null
    suspend fun load(url: String): ImageBitmap?
}

/** Bounded in-memory LRU cache so scrolling through streams and games stays instant without re-fetching. */
private object ThumbnailCache {
    private const val MAX_ENTRIES = 140
    private val map = object : LinkedHashMap<String, ImageBitmap>(160, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>?): Boolean = size > MAX_ENTRIES
    }

    @Synchronized fun get(url: String): ImageBitmap? = map[url]
    @Synchronized fun put(url: String, bitmap: ImageBitmap) { map[url] = bitmap }
}

internal val LocalThumbnailLoader = staticCompositionLocalOf<ThumbnailLoader> {
    object : ThumbnailLoader {
        override fun peek(url: String): ImageBitmap? = if (url.isEmpty()) null else ThumbnailCache.get(url)
        override suspend fun load(url: String): ImageBitmap? {
            if (url.isEmpty()) return null
            ThumbnailCache.get(url)?.let { return it }
            return fetchThumbnail(url)?.also { ThumbnailCache.put(url, it) }
        }
    }
}

// Decode only CDN thumbnails. Disable redirects and disk caching, cap concurrency,
// bytes and pixel dimensions, and never attach Twitch credentials to image requests.
private val imageSlots = Semaphore(4)
private const val IMAGE_LIMIT = 1024 * 1024
internal fun isThumbnailUri(uri: URI): Boolean {
    val host = uri.host ?: return false
    return uri.scheme == "https" && uri.rawAuthority == host && uri.rawQuery == null && uri.rawFragment == null &&
        (host == "panels.twitch.tv" || listOf(".ttvnw.net", ".jtvnw.net", ".twitchcdn.net").any { host.endsWith(it) })
}

internal suspend fun fetchThumbnail(url: String): ImageBitmap? = imageSlots.withPermit {
    try {
        runInterruptible(Dispatchers.IO) {
            val uri = URI.create(url)
            if (!isThumbnailUri(uri)) return@runInterruptible null
            val connection = uri.toURL().openConnection() as HttpsURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.connectTimeout = 4_000
                connection.readTimeout = 6_000
                if (connection.responseCode != 200 || connection.contentLengthLong > IMAGE_LIMIT) return@runInterruptible null
                val bytes = connection.inputStream.use { it.readNBytes(IMAGE_LIMIT + 1) }
                if (bytes.size > IMAGE_LIMIT) return@runInterruptible null
                decodeThumbnail(bytes)
            } finally { connection.disconnect() }
        }
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { null }
}

internal fun decodeThumbnail(bytes: ByteArray): ImageBitmap? {
    if (bytes.size > IMAGE_LIMIT) return null
    MemoryCacheImageInputStream(ByteArrayInputStream(bytes)).use { input ->
        val readers = ImageIO.getImageReaders(input)
        if (!readers.hasNext()) return null
        val reader = readers.next()
        try {
            reader.setInput(input, true, true)
            if (reader.getWidth(0) !in 1..1280 || reader.getHeight(0) !in 1..720) return null
            return reader.read(0).toComposeImageBitmap()
        } finally { reader.dispose() }
    }
}
