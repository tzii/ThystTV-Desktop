package thysttv

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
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

internal enum class TwitchSection(val label: String) {
    Following("Following"), Channels("Channels"), Popular("Popular"), Games("Games"),
    Search("Search"), SearchGames("Categories"), Streams("Streams"), Videos("Videos"), Clips("Clips"),
    Saved("Saved"), History("History")
}

internal data class CatalogPage(
    val section: TwitchSection = TwitchSection.Following,
    val argument: String = "",
    val heading: String = section.label,
)

private const val SIGN_IN_ENDED = "Your Twitch sign-in has ended. Please sign in again."

internal interface TwitchGateway {
    suspend fun login(client: String, readChat: Boolean, writeChat: Boolean): TwitchSession
    /** Sign in by confirming a code on twitch.tv, without a Client ID of one's own. */
    suspend fun deviceLogin(readChat: Boolean, writeChat: Boolean, show: (TwitchDevicePrompt) -> Unit): TwitchSession = login(THYSTTV_CLIENT_ID, readChat, writeChat)
    /** Sign in through the browser and an address copied from it, which Twitch lets last much longer. */
    suspend fun addressLogin(readChat: Boolean, writeChat: Boolean, show: (TwitchAddressPrompt) -> Unit): TwitchSession = login(THYSTTV_CLIENT_ID, readChat, writeChat)
    suspend fun validate(session: TwitchSession): TwitchSession
    suspend fun revoke(session: TwitchSession)
    suspend fun list(session: TwitchSession, page: CatalogPage): List<HelixItem>
    suspend fun liveArchive(session: TwitchSession, item: HelixItem): TwitchLiveArchive? = null
    /** Browsing without an account. [follows] are the channels followed on this computer. */
    suspend fun guest(page: CatalogPage, follows: List<HelixItem>): List<HelixItem> = emptyList()
    suspend fun resolve(link: TwitchLink): HelixItem? = null
    suspend fun recording(item: HelixItem): TwitchRecording? = null
}

private class RealTwitchGateway : TwitchGateway {
    private val oauth = TwitchOAuth()
    override suspend fun login(client: String, readChat: Boolean, writeChat: Boolean) = oauth.signIn(client, readChat, writeChat)
    override suspend fun deviceLogin(readChat: Boolean, writeChat: Boolean, show: (TwitchDevicePrompt) -> Unit) =
        oauth.deviceSignIn(THYSTTV_CLIENT_ID, signInScopes(readChat, writeChat), show)
    override suspend fun addressLogin(readChat: Boolean, writeChat: Boolean, show: (TwitchAddressPrompt) -> Unit) =
        oauth.addressSignIn(THYSTTV_CLIENT_ID, signInScopes(readChat, writeChat), show)
    override suspend fun validate(session: TwitchSession) = oauth.validate(session)
    override suspend fun revoke(session: TwitchSession) { oauth.revoke(session) }
    override suspend fun liveArchive(session: TwitchSession, item: HelixItem): TwitchLiveArchive? =
        withContext(Dispatchers.IO) { TwitchHelix(session.clientId, session.accessToken, session.userId).liveArchive(item) }
    override suspend fun list(session: TwitchSession, page: CatalogPage): List<HelixItem> =
        withContext(Dispatchers.IO) {
            val api = TwitchHelix(session.clientId, session.accessToken, session.userId)
            when (page.section) {
                TwitchSection.Following -> api.following()
                TwitchSection.Channels -> api.followedChannels()
                TwitchSection.Popular -> api.popular()
                TwitchSection.Games -> api.games()
                TwitchSection.Search -> api.search(page.argument)
                TwitchSection.SearchGames -> api.searchGames(page.argument)
                TwitchSection.Streams -> api.popular(page.argument)
                TwitchSection.Videos -> api.videos(page.argument)
                TwitchSection.Clips -> api.clips(page.argument)
                TwitchSection.Saved, TwitchSection.History -> emptyList()
            }
        }

    private val public = TwitchGql()
    override suspend fun guest(page: CatalogPage, follows: List<HelixItem>): List<HelixItem> = when (page.section) {
        TwitchSection.Following -> public.live(follows.map { it.id })
        TwitchSection.Channels -> follows
        TwitchSection.Popular -> public.popular()
        TwitchSection.Games -> public.games()
        TwitchSection.Search -> public.search(page.argument)
        TwitchSection.SearchGames -> public.searchGames(page.argument)
        TwitchSection.Streams -> public.popular(page.argument)
        TwitchSection.Videos -> public.videos(page.argument)
        TwitchSection.Clips -> public.clips(page.argument)
        TwitchSection.Saved, TwitchSection.History -> emptyList()
    }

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
        if (session == null && page.section == TwitchSection.Channels) rows = next.follows
        if (page.section == TwitchSection.Saved) rows = next.saved
        if (page.section == TwitchSection.History) rows = next.history
    }

    fun toggleFollow(item: HelixItem) = updateShelf(shelf.toggleFollow(item))
    fun toggleSaved(item: HelixItem) = updateShelf(shelf.toggleSaved(item))
    fun watched(item: HelixItem) = updateShelf(shelf.watched(item))
    fun clearHistory() = updateShelf(shelf.copy(history = emptyList()))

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
    var addressPrompt by mutableStateOf<TwitchAddressPrompt?>(null)
        private set
    var restoring by mutableStateOf(false)
        private set
    private var remembered = false
    var watchSelection by mutableStateOf<TwitchWatchSelection?>(null)
        private set
    val watchProgress = TwitchVodSessionProgress(scope, activeUser = { session?.userId })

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
    var origin by mutableStateOf<CatalogPage?>(null)
        private set
    var epoch by mutableLongStateOf(0L)
        private set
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

    /** Sign in through the browser, for longer than a code allows. */
    fun signInForLonger() = start { run ->
        gateway.addressLogin(wantChat, wantChat && wantChatWrite) { if (epoch == run) addressPrompt = it }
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
        addressPrompt = null
        signingIn = true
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
                if (epoch == run) { signingIn = false; devicePrompt = null; addressPrompt = null }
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
        addressPrompt = null
        loading = false
        pageError = null
        accountError = message
        query = ""
        page = CatalogPage()
        navigationProbe = null
        origin = null
        rows = emptyList()
    }

    fun search(games: Boolean = false) {
        val q = query.trim()
        if (q.isEmpty()) return
        if ('/' in q && openLink(q)) return
        load(CatalogPage(if (games) TwitchSection.SearchGames else TwitchSection.Search, q,
            if (games) "Categories · $q" else "Channels · $q"))
    }

    /** A pasted channel, video or clip link opens directly, including a video's ?t= position. */
    private fun openLink(text: String): Boolean {
        val handoff = TwitchVodHandoff.parseLink(TwitchLink.withScheme(text))
        val link = TwitchLink.parse(text) ?: handoff?.let { TwitchLink.parse("https://www.twitch.tv/videos/${it.vodId}") } ?: return false
        val run = epoch
        val serial = ++request
        loadJob?.cancel()
        pageError = null
        page = CatalogPage(TwitchSection.Search, text, link.label)
        rows = emptyList()
        loading = true
        loadJob = scope.launch {
            try {
                val item = gateway.resolve(link)
                if (epoch != run || serial != request) return@launch
                if (item == null) pageError = "That link isn’t available on Twitch."
                else {
                    rows = listOf(item)
                    play(item, handoff?.positionMillis)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (epoch == run && serial == request) pageError = (e as? HelixException)?.message ?: "Couldn’t open that link."
            } finally {
                if (epoch == run && serial == request) loading = false
            }
        }
        return true
    }

    fun drill(section: TwitchSection, item: HelixItem) {
        val argument = if (section == TwitchSection.Streams) item.id else item.broadcasterId
        if (argument.isBlank()) return
        load(CatalogPage(section, argument, "${item.title}  /  ${section.label}"), parent = page)
    }

    fun reload() = load(page, origin)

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
                val followed = if (session == null && shelf.follows.isEmpty()) emptyList() else fetch(CatalogPage(TwitchSection.Following), run) ?: return@launch
                val rows = followed.ifEmpty { fetch(CatalogPage(TwitchSection.Popular), run) ?: return@launch }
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
        if (session == null && shelf.follows.isEmpty()) null else fetch(CatalogPage(TwitchSection.Following), epoch)

    /** One page from the account or, without one, from public data. Null when the sign-in ended meanwhile. */
    private suspend fun fetch(target: CatalogPage, run: Long): List<HelixItem>? {
        val initial = session ?: return gateway.guest(target, shelf.follows)
        return try {
            val own = gateway.list(initial, target)
            // Channels followed on this computer are listed next to the account's own follows.
            val local = shelf.follows.takeIf { it.isNotEmpty() && (target.section == TwitchSection.Following || target.section == TwitchSection.Channels) }
            if (local == null) own
            else own + gateway.guest(target, local).filter { extra -> own.none { it.broadcasterId == extra.broadcasterId } }
        } catch (e: HelixException) {
            if (e.status != 401) throw e
            currentCoroutineContext().ensureActive()
            val replacement = checkSession(initial, run) ?: return null
            gateway.list(replacement, target)
        }
    }

    fun load(target: CatalogPage, parent: CatalogPage? = null) {
        val initial = session
        val run = epoch
        val serial = ++request
        loadJob?.cancel()
        pageError = null
        page = target
        navigationProbe = DesktopPerformance.beginCatalog(target.section)
        origin = parent
        rows = when (target.section) {
            TwitchSection.Saved -> shelf.saved
            TwitchSection.History -> shelf.history
            else -> emptyList()
        }
        loading = target.section != TwitchSection.Saved && target.section != TwitchSection.History
        if (!loading) return
        loadJob = scope.launch {
            try {
                val result = fetch(target, run) ?: return@launch
                if (isActive && epoch == run && serial == request) rows = result
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (epoch != run || serial != request) return@launch
                if (initial != null && e is HelixException && e.status == 401) clear("Twitch rejected this session. Please sign in again.")
                else pageError = when (e) {
                    is TwitchAuthException -> "Couldn’t verify access with Twitch. Check your connection and retry."
                    is HelixException -> e.message
                    else -> "Unable to load Twitch. Please try again."
                }
            } finally {
                if (epoch == run && serial == request) loading = false
            }
        }
    }
}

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
) {
    val user = account.session
    val search = remember { FocusRequester() }
    val embedHost = remember { TwitchEmbedHost() }
    val canWatch = remember(embedHost) { embedHost.available() }
    val selection = account.watchSelection
    var handoffDialog by remember(account.epoch) { mutableStateOf(false) }
    var folderDialog by remember(account.epoch) { mutableStateOf(false) }
    if (folderDialog && user != null) WindowsResumeFolderDialog(account.watchProgress.folder, user.userId) { folderDialog = false }
    if (handoffDialog && user != null) TwitchVodHandoffDialog(user, onWatch = {
        handoffDialog = false
        account.watchHandoff(it)
    }, onDismiss = { handoffDialog = false })
    BoxWithConstraints(Modifier.fillMaxSize().background(Ink)) {
        val viewportWidth = maxWidth
        val gutter = if (viewportWidth < 750.dp) 16.dp else 30.dp
        Column(Modifier.fillMaxSize().onPreviewKeyEvent {
            if (it.type != KeyEventType.KeyDown) false
            else when {
                it.key == Key.Escape && account.signingIn -> { account.disconnect(); true }
                it.key == Key.Escape && selection != null -> { account.stopWatching(); true }
                it.key == Key.Escape && account.chatRoom != null -> { account.chatRoom = null; true }
                it.key == Key.Escape && account.origin != null -> { account.load(account.origin!!); true }
                it.key == Key.F && it.isCtrlPressed && !account.showLogin && !account.signingIn && selection == null &&
                    (account.chatRoom == null || viewportWidth >= 900.dp) -> { search.requestFocus(); true }
                else -> false
            }
        }) {
            Row(Modifier.fillMaxWidth().padding(horizontal = gutter, vertical = 13.dp)
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("ThystTV", color = MainText, fontSize = 21.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(10.dp))
                LibraryAction("Twitch", true) {
                    account.showLogin = false
                    if (selection != null) account.stopWatching()
                    else account.load(CatalogPage(if (user == null && account.shelf.follows.isEmpty()) TwitchSection.Popular else TwitchSection.Following))
                }
                LibraryAction("Previews", false) {
                    if (account.signingIn) account.disconnect()
                    account.stopWatching()
                    account.showingTwitch = false
                }
                openFile?.let { open -> LibraryAction("Open file", false) {
                    account.stopWatching()
                    open()
                } }
                LibraryAction(account.downloads.active.let { if (it > 0) "Downloads  $it" else "Downloads" }, account.downloads.active > 0) { account.showDownloads = true }
                links?.let { LibraryAction("Saved links", false, it) }
                stats?.let { LibraryAction("Stats", false, it) }
                preferences?.let { LibraryAction("Settings", false, it) }
                if (user != null && canWatch && selection == null) {
                    LibraryAction("Open VoD position", false) { handoffDialog = true }
                    LibraryAction("Shared VoD folder", false) { folderDialog = true }
                }
                if (selection != null) LibraryAction("Sign out", false) { account.disconnect() }
            }
            HorizontalDivider(color = LocalLook.current.line)
            if (user == null && (account.showLogin || account.signingIn)) {
                LoginView(account, Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                    .padding(horizontal = gutter, vertical = 24.dp))
            } else if (selection != null && user != null) {
                key(account.epoch, selection) {
                    TwitchPlaybackUi(selection, user, settings, embedHost, account.watchProgress, account::stopWatching,
                        extraControls = if (selection.returnLive != null) ({
                            LibraryAction("Back to live channel", true, account::goLive)
                        }) else if (selection.target.kind == TwitchWatchTarget.Kind.Live) ({
                            LiveArchiveControls(account)
                        }) else null)
                }
            } else key(account.epoch) {
                val room = account.chatRoom.takeIf { user != null }
                LaunchedEffect(account.restoring) {
                    if (!account.restoring && user == null && account.rows.isEmpty() && !account.loading && account.pageError == null)
                        account.load(CatalogPage(if (account.shelf.follows.isEmpty()) TwitchSection.Popular else TwitchSection.Following))
                }
                Row(Modifier.fillMaxSize()) {
                    if (room == null || viewportWidth >= 900.dp) {
                        Column(Modifier.weight(1f).fillMaxHeight().padding(horizontal = gutter)) {
                            Catalog(account, user, search, settings, onSettings)
                        }
                    }
                    if (room != null && user != null) {
                        val pane = if (viewportWidth < 900.dp) Modifier.fillMaxWidth() else Modifier.width(350.dp)
                        key(room.broadcasterId) {
                            TwitchChatPanel(user, room.broadcasterId, room.login, { account.chatRoom = null },
                                pane.fillMaxHeight(), settings)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveArchiveControls(account: TwitchAccountState) {
    val archive = account.liveArchive
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        if (archive == null) {
            if (account.checkingArchive) Text("Checking for a public recording…", color = Quiet, fontSize = 12.sp)
            else LibraryAction("Check recording", false, account::checkLiveArchive)
            account.archiveNotice?.let { Text(it, color = Quiet, fontSize = 12.sp) }
        } else {
            LibraryAction("Archive from start", false) { account.watchArchive(null) }
            listOf(30L, 60L, 120L).forEach { seconds ->
                val millis = seconds * 1000
                if (archive.covers(millis)) LibraryAction("${seconds}s behind archive", false) {
                    account.watchArchive(millis)
                }
            }
        }
    }
}

@Composable
private fun LoginView(account: TwitchAccountState, modifier: Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Column(Modifier.widthIn(max = 700.dp).fillMaxWidth().clip(RoundedCornerShape(22.dp))
            .background(Brush.linearGradient(listOf(LocalLook.current.glow, CardSurface)))
            .padding(26.dp), verticalArrangement = Arrangement.spacedBy(13.dp)) {
            Text("TWITCH   /   DESKTOP", fontSize = 11.sp, color = Accent,
                letterSpacing = 1.4.sp, fontWeight = FontWeight.ExtraBold)
            Text("See who’s live", fontSize = 30.sp, lineHeight = 36.sp,
                fontWeight = FontWeight.Bold, color = MainText)
            Text("See the channels you follow on Twitch, write in chat and create clips. Watching and browsing work without an account.",
                fontSize = 15.sp, lineHeight = 22.sp, color = MainText)
            val prompt = account.devicePrompt
            val address = account.addressPrompt
            if (prompt != null) DeviceCodeView(prompt) { account.disconnect() }
            else if (address != null) AddressView(address) { account.disconnect() }
            else if (account.signingIn) {
                LinearProgressIndicator(Modifier.fillMaxWidth(), color = Accent)
                Text(if (account.ownApp) "Finish signing in in your browser. This window will update automatically." else "Asking Twitch for a sign-in code…", color = Quiet)
                LibraryAction("Cancel sign-in", false) { account.disconnect() }
            } else {
                if (account.ownApp) {
                    TwitchInput(account.clientId, "Public Twitch Client ID", Modifier.fillMaxWidth(),
                        onChange = { account.clientId = it.take(128) }, submit = account::signIn)
                    SelectionContainer {
                        Text("Use a Public Twitch app with this exact redirect URL:\n${TwitchOAuth.REDIRECT_URI}",
                            color = Quiet, fontSize = 13.sp, lineHeight = 19.sp)
                    }
                    LoginOption("Read live chat", account.wantChat) {
                        account.wantChat = it
                        if (!it) account.wantChatWrite = false
                    }
                }
                if (account.wantChat) LoginOption("Allow sending chat messages and creating clips", account.wantChatWrite,
                    "Messages and clips are posted from your Twitch account.") { account.wantChatWrite = it }
                if (account.canStaySignedIn) LoginOption("Stay signed in on this PC", account.staySignedIn,
                    "Windows encrypts the sign-in for your Windows account.") { account.staySignedIn = it }
                account.accountError?.let { Text(it, color = Warning, fontSize = 14.sp) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (account.ownApp) LibraryAction("Sign in with Twitch", true, account::signIn)
                    else {
                        LibraryAction("Sign in with a code", true) { account.signInWithCode() }
                        LibraryAction("Sign in for longer", false) { account.signInForLonger() }
                    }
                    LibraryAction("Not now", false) { account.showLogin = false }
                    LibraryAction(if (account.ownApp) "Use a code instead" else "Use your own Twitch app", false) { account.ownApp = !account.ownApp }
                }
                if (!account.ownApp) Text("Twitch ends a sign-in by code after about four hours. Signing in for longer takes one more step: copying an address from your browser.",
                    color = Quiet, fontSize = 13.sp, lineHeight = 19.sp)
                Text("Your password stays with Twitch." + if (account.canStaySignedIn) "" else " The sign-in is kept in memory until you quit.",
                    color = Quiet, fontSize = 12.sp, lineHeight = 18.sp)
            }
        }
        if (!account.signingIn) {
            Spacer(Modifier.height(18.dp))
            Text("You can browse, watch and follow channels on this computer without signing in.",
                color = Quiet, fontSize = 13.sp, lineHeight = 19.sp)
        }
    }
}

/** Twitch shows the same code, which proves the page belongs to this sign-in. */
@Composable
private fun DeviceCodeView(prompt: TwitchDevicePrompt, cancel: () -> Unit) {
    var browserError by remember(prompt) { mutableStateOf(false) }
    Text("Confirm this code on twitch.tv", color = MainText, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
    SelectionContainer {
        Text(prompt.userCode, color = Accent, fontSize = 38.sp, lineHeight = 46.sp, fontWeight = FontWeight.Bold, letterSpacing = 4.sp)
    }
    Text("Your browser should open by itself. Approve only if the page shows this exact code.", color = Quiet, fontSize = 14.sp, lineHeight = 20.sp)
    LinearProgressIndicator(Modifier.fillMaxWidth(), color = Accent)
    if (browserError) Text("Couldn’t open your browser. Go to twitch.tv/activate and enter the code.", color = Warning, fontSize = 13.sp)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        LibraryAction("Open twitch.tv again", true) {
            browserError = runCatching { java.awt.Desktop.getDesktop().browse(prompt.url) }.isFailure
        }
        LibraryAction("Cancel sign-in", false, cancel)
    }
}

/** The browser ends on a page that can't load; its address is the sign-in. */
@Composable
private fun AddressView(prompt: TwitchAddressPrompt, cancel: () -> Unit) {
    var text by remember(prompt) { mutableStateOf("") }
    var problem by remember(prompt) { mutableStateOf<String?>(null) }
    fun finish() {
        if (!prompt.paste(text)) problem = "That isn’t the address of this sign-in. It starts with https://localhost/# and is very long."
    }
    Text("Finish in your browser", color = MainText, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
    Text("1.  Approve ThystTV on the Twitch page that opened.\n2.  The browser then says it can’t reach localhost. That is expected.\n3.  Copy the whole address from the address bar and paste it here.",
        color = MainText, fontSize = 14.sp, lineHeight = 21.sp)
    TwitchInput(text, "Address from your browser", Modifier.fillMaxWidth(), onChange = { text = it.take(8192); problem = null }, submit = { finish() })
    Text("The address is your sign-in. Don’t share it with anyone.", color = Quiet, fontSize = 13.sp)
    problem?.let { Text(it, color = Warning, fontSize = 13.sp) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        LibraryAction("Finish sign-in", true) { finish() }
        LibraryAction("Open twitch.tv again", false) {
            if (runCatching { java.awt.Desktop.getDesktop().browse(prompt.url) }.isFailure) problem = "Couldn’t open your browser."
        }
        LibraryAction("Cancel sign-in", false, cancel)
    }
}

@Composable
private fun LoginOption(label: String, checked: Boolean, detail: String? = null, change: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, change, modifier = Modifier.semantics { contentDescription = label })
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(label, color = MainText, fontSize = 14.sp)
            detail?.let { Text(it, color = Quiet, fontSize = 12.sp) }
        }
    }
}

@Composable
private fun TwitchInput(
    value: String, hint: String, modifier: Modifier = Modifier,
    onChange: (String) -> Unit, submit: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(10.dp)
    BasicTextField(
        value = value, onValueChange = onChange, singleLine = true,
        cursorBrush = SolidColor(Accent), textStyle = TextStyle(color = MainText, fontSize = 14.sp),
        modifier = modifier.height(42.dp).keepTyping().onFocusChanged { focused = it.isFocused }
            .semantics { contentDescription = hint }
            .clip(shape).background(Ink).border(1.dp, if (focused) Accent else LocalLook.current.outline, shape)
            .onPreviewKeyEvent {
                if (it.type == KeyEventType.KeyDown && (it.key == Key.Enter || it.key == Key.NumPadEnter)) {
                    submit()
                    true
                } else false
            },
        decorationBox = { input ->
            Box(Modifier.fillMaxSize().padding(horizontal = 13.dp), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) Text(hint, color = Quiet, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                input()
            }
        },
    )
}

@Composable
private fun ColumnScope.Catalog(
    account: TwitchAccountState,
    user: TwitchSession?,
    search: FocusRequester,
    settings: DesktopSettings,
    onSettings: ((DesktopSettings) -> Unit)?,
) {
    var shieldDialog by remember { mutableStateOf(false) }
    if (shieldDialog) SpoilerShieldDialog(account.shield, settings.spoilerShield, { onSettings?.invoke(settings.copy(spoilerShield = it)) }) { shieldDialog = false }
    val scope = rememberCoroutineScope()
    var browserError by remember { mutableStateOf(false) }
    fun browse(item: HelixItem) {
        val link = item.url?.let { TwitchLink.parse(it) } ?: return
        scope.launch {
            browserError = !browseTwitch(link)
        }
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 11.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
        val problem = account.accountError.takeIf { user == null }
        Text(if (user != null) "@${user.login}" else problem ?: if (account.restoring) "Restoring your sign-in…" else "Browsing without an account",
            color = if (user != null) Active else if (problem != null) Warning else Quiet, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        LibraryAction("Refresh", false) { account.reload() }
        if (user == null) LibraryAction("Sign in", true) { account.showLogin = true }
        else LibraryAction("Sign out", false) { account.disconnect() }
    }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(TwitchSection.Following, TwitchSection.Channels, TwitchSection.Popular, TwitchSection.Games,
            TwitchSection.Saved, TwitchSection.History).forEach {
            LibraryAction(it.label, account.page.section == it) { account.load(CatalogPage(it)) }
        }
    }
    Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        TwitchInput(account.query, "Search Twitch or paste a link   ·   Ctrl F", Modifier.weight(1f).focusRequester(search),
            onChange = { account.query = it.take(150) }, submit = { account.search() })
        LibraryAction("Channels", account.page.section == TwitchSection.Search) { account.search() }
        LibraryAction("Games", account.page.section == TwitchSection.SearchGames) { account.search(true) }
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        account.origin?.let { previous -> LibraryAction("Back", false) { account.load(previous) } }
        Text(account.page.heading, color = MainText, fontSize = 22.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (account.page.section == TwitchSection.History && account.rows.isNotEmpty())
            LibraryAction("Clear history", false) { account.clearHistory() }
        LibraryAction("Spoiler Shield", settings.spoilerShield || account.shield.rules.rules.isNotEmpty()) { shieldDialog = true }
    }
    if (browserError) Text("Couldn’t open your default browser.", color = Warning, fontSize = 13.sp)
    if (account.loading) {
        LinearProgressIndicator(Modifier.fillMaxWidth(), color = Accent)
        Text("Loading from Twitch…", color = Quiet, modifier = Modifier.padding(vertical = 16.dp))
    } else if (account.rows.isEmpty()) {
        val error = account.pageError
        Column(Modifier.fillMaxWidth()
            .measureCatalogPaint(account.navigationProbe, if (error == null) NavigationOutcome.Empty else NavigationOutcome.Error)
            .verticalScroll(rememberScrollState()).background(CardSurface, RoundedCornerShape(14.dp)).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(error ?: when (account.page.section) {
                TwitchSection.Following -> "Nobody you follow is live right now. Try Popular or browse your channels."
                TwitchSection.Channels -> "You don’t follow any channels yet. Use Follow on any channel to keep it here."
                TwitchSection.Saved -> "Nothing saved yet. Use Save on a video or clip to keep it here."
                TwitchSection.History -> "Streams and videos you watch appear here. History stays on this computer."
                TwitchSection.Search, TwitchSection.SearchGames -> "No results. Try a different name."
                else -> "There’s nothing to show here right now."
            }, color = if (error == null) Quiet else Warning, fontSize = 15.sp)
            if (error != null) LibraryAction("Retry", true) { account.reload() }
            else LibraryAction("Browse popular streams", true) { account.load(CatalogPage(TwitchSection.Popular)) }
        }
    } else {
        val allowChat = user != null && "user:read:chat" in user.scopes
        key(account.page) {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(263.dp),
                modifier = Modifier.fillMaxWidth().weight(1f).measureCatalogPaint(account.navigationProbe, NavigationOutcome.Rows),
                contentPadding = PaddingValues(bottom = 22.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                items(account.rows, key = { "${it.kind}:${it.id}" }) { item ->
                    CatalogCard(item, account.shield, settings.spoilerShield, allowChat,
                        onOpen = { browse(item) },
                        onWatch = if (TwitchPlay.from(item) != null) { { account.play(item); Unit } } else null,
                        drill = { account.drill(it, item) },
                        chat = { account.chatRoom = item },
                        following = account.shelf.isFollowing(item),
                        onFollow = if (item.broadcasterId.isNotBlank()) { { account.toggleFollow(item) } } else null,
                        saved = account.shelf.isSaved(item),
                        onSave = if (item.kind == HelixKind.VIDEO || item.kind == HelixKind.CLIP) { { account.toggleSaved(item) } } else null,
                        onDownload = if (item.kind == HelixKind.VIDEO || item.kind == HelixKind.CLIP) { { account.downloading = item } } else null)
                }
            }
        }
    }
}

@Composable
private fun CatalogCard(
    item: HelixItem, shield: SpoilerShield, shieldAll: Boolean, allowChat: Boolean, onOpen: () -> Unit,
    onWatch: (() -> Unit)?,
    drill: (TwitchSection) -> Unit, chat: () -> Unit,
    following: Boolean, onFollow: (() -> Unit)?, saved: Boolean, onSave: (() -> Unit)?, onDownload: (() -> Unit)?,
) {
    val game = item.kind == HelixKind.GAME
    val channel = item.kind == HelixKind.CHANNEL || item.kind == HelixKind.STREAM
    val spoilers = shield.view(item, shieldAll)
    var spoilerMenu by remember { mutableStateOf(false) }
    val label = when {
        item.live -> if (spoilers.title) "LIVE" else item.viewers?.let { "LIVE   ·   $it viewers" } ?: "LIVE"
        item.kind == HelixKind.STREAM -> "STREAM"
        item.kind == HelixKind.GAME -> "GAME"
        item.kind == HelixKind.CHANNEL -> "CHANNEL"
        item.kind == HelixKind.VIDEO -> "VIDEO"
        else -> "CLIP"
    }
    // A channel that is offline has nothing to play, so its card leads to its videos.
    val open = { if (game) drill(TwitchSection.Streams) else if (onWatch == null && channel) drill(TwitchSection.Videos) else (onWatch ?: onOpen)() }
    val openLabel = when {
        game -> "Live streams"
        onWatch != null -> "Watch"
        channel -> "Videos"
        else -> "Open on Twitch ↗"
    }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(CardSurface)) {
        Box(Modifier.fillMaxWidth().height(if (game) 166.dp else 124.dp)
            .background(Brush.linearGradient(listOf(LocalLook.current.glow, LocalLook.current.control)))
            .clickable(onClickLabel = openLabel, onClick = open),
            contentAlignment = Alignment.Center) {
            val url = if (spoilers.thumbnail) "" else item.thumbnail
            val bitmap by produceState<ImageBitmap?>(null, url) {
                value = null
                if (url.isNotEmpty()) value = fetchThumbnail(url)
            }
            bitmap?.takeUnless { spoilers.thumbnail }?.let {
                Image(it, null, Modifier.fillMaxSize(),
                    contentScale = if (game || item.kind == HelixKind.CHANNEL) ContentScale.Fit else ContentScale.Crop)
            } ?: Text(if (spoilers.thumbnail) "Preview hidden" else item.title.take(2).uppercase(),
                color = Accent, fontSize = if (spoilers.thumbnail) 14.sp else 32.sp, fontWeight = FontWeight.Bold)
            Text(label, color = if (item.live) Active else MainText, fontWeight = FontWeight.Bold, fontSize = 11.sp,
                modifier = Modifier.align(Alignment.TopStart).padding(9.dp)
                    .background(Ink.copy(alpha = .9f), RoundedCornerShape(5.dp)).padding(horizontal = 8.dp, vertical = 4.dp))
        }
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Text(if (spoilers.title && !channel) "Title hidden" else item.title, color = MainText, fontSize = 17.sp,
                fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!game) Text(if (spoilers.title) listOf("@${item.login}", item.gameName).filter { it.length > 1 }.joinToString(" · ") else item.subtitle, color = Quiet, fontSize = 13.sp,
                lineHeight = 17.sp, maxLines = 2, minLines = 2, overflow = TextOverflow.Ellipsis)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                LibraryAction(openLabel, true, open)
                onSave?.let { LibraryAction(if (saved) "Saved ✓" else "Save", false, it) }
                if (channel) onFollow?.let { LibraryAction(if (following) "Following ✓" else "Follow", false, it) }
                if (channel && allowChat) LibraryAction("Chat", false, chat)
            }
            if (!game) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (channel) {
                    if (onWatch != null) LibraryAction("Videos", false) { drill(TwitchSection.Videos) }
                    LibraryAction("Clips", false) { drill(TwitchSection.Clips) }
                }
                onDownload?.let { LibraryAction("Download", false, it) }
                Box {
                    LibraryAction("Spoilers", spoilers.covered) { spoilerMenu = true }
                    SpoilerMenu(shield, item, spoilers, spoilerMenu) { spoilerMenu = false }
                }
            }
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
        listOf(".ttvnw.net", ".jtvnw.net", ".twitchcdn.net").any { host.endsWith(it) }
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
