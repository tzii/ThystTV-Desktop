package thysttv

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.*
import java.net.URI
import java.security.SecureRandom
import java.time.Instant
import javax.net.ssl.HttpsURLConnection

private const val GQL_LIMIT = 4 * 1024 * 1024
private const val PAGE = 30
private val digits = Regex("[0-9]{1,20}")
private val loginName = Regex("[A-Za-z0-9_]{1,25}")
private val clipSlug = Regex("[A-Za-z0-9_-]{1,160}")

/** A public image, or null when it is missing or too large. */
internal suspend fun webBytes(uri: URI, limit: Int): ByteArray? = runInterruptible(Dispatchers.IO) {
    require(uri.scheme == "https")
    val connection = uri.toURL().openConnection() as HttpsURLConnection
    try {
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = 6_000
        connection.readTimeout = 10_000
        if (connection.responseCode != 200) return@runInterruptible null
        connection.inputStream.use { it.readNBytes(limit + 1) }.takeIf { it.size <= limit }
    } finally {
        connection.disconnect()
    }
}

/** Bounded HTTPS request. Redirects are not followed, so headers can't reach another host. */
internal suspend fun webRequest(
    uri: URI, headers: Map<String, String> = emptyMap(), body: String? = null, limit: Int = GQL_LIMIT, through: ProxyRoute? = null,
): HelixReply = runInterruptible(Dispatchers.IO) {
    require(uri.scheme == "https")
    val connection = uri.toURL().let { if (through == null) it.openConnection() else it.openConnection(through.proxy) } as HttpsURLConnection
    try {
        through?.login?.let(connection::setAuthenticator)
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = 8_000
        connection.readTimeout = 12_000
        headers.forEach(connection::setRequestProperty)
        if (body != null) {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write(body.toByteArray()) }
        }
        val status = connection.responseCode
        val stream = if (status in 200..299) connection.inputStream else connection.errorStream
        val bytes = stream?.use { it.readNBytes(limit + 1) } ?: ByteArray(0)
        if (bytes.size > limit) throw HelixException(tr("Twitch returned an unreadable response. Try again."))
        HelixReply(status, bytes.toString(Charsets.UTF_8))
    } finally {
        connection.disconnect()
    }
}

// The public web client used by the Android app's signed-out requests. It is an identifier, not a secret.
internal const val PUBLIC_CLIENT = "kd1unb4b3q4t58fwlpcbzcbnm76a8fp"
private val deviceId = SecureRandom().let { random ->
    val alphabet = "abcdefghijklmnopqrstuvwxyz0123456789"
    String(CharArray(32) { alphabet[random.nextInt(alphabet.length)] })
}

private suspend fun gqlPost(body: String, through: ProxyRoute? = null): HelixReply = webRequest(
    URI("https://gql.twitch.tv/gql"), mapOf("Client-Id" to PUBLIC_CLIENT, "X-Device-Id" to deviceId), body, through = through,
)

internal fun gqlThrough(proxy: ProxyRoute) = TwitchGql { gqlPost(it, proxy) }

internal class PlaybackToken(val signature: String, val value: String) {
    override fun toString() = "PlaybackToken(redacted)"
}

internal data class TwitchRecording(val videoId: String, val lengthMillis: Long)
internal data class TwitchChapter(val title: String, val positionMillis: Long)
internal data class EmoteOrigin(val type: String, val tier: String, val owner: String, val login: String)
internal data class TwitchPerson(val login: String, val name: String, val picture: String, val created: Instant?)
/** Who Twitch lists in a channel's chat: everyone with a role and some of the other viewers. */
internal data class ChannelViewers(val count: Long, val groups: List<Pair<String, List<String>>>)
internal data class VodCommentPage(val lines: List<TwitchChatLine>, val next: String?)

/**
 * Signed-out browsing, playback tokens and recorded chat, ported from the Android app's requests.
 * No account token is ever sent here; account features stay on the documented Helix API.
 */
internal class TwitchGql(private val post: suspend (String) -> HelixReply = { gqlPost(it) }) {
    /** Live streams everywhere or in one category. */
    suspend fun streams(gameId: String? = null, options: BrowseOptions = BrowseOptions(), after: String? = null): CatalogRows {
        val chosen = "o" to buildJsonObject {
            put("sort", options.streams.code)
            if (options.languages.isNotEmpty()) putJsonArray("broadcasterLanguages") { options.languages.forEach { add(it) } }
            if (options.tags.isNotEmpty()) putJsonArray("freeformTags") { options.tags.forEach { add(it) } }
        }
        if (gameId == null) return listing("query(\$n:Int,\$a:Cursor,\$o:StreamOptions){streams(first:\$n,after:\$a,options:\$o){${rows(STREAM)}}}",
            listOf("streams"), after, chosen) { node, _ -> stream(node) }
        return listing("query(\$id:ID!,\$n:Int,\$a:Cursor,\$o:GameStreamOptions){game(id:\$id){streams(first:\$n,after:\$a,options:\$o){${rows(STREAM)}}}}",
            listOf("game", "streams"), after, "id" to id(gameId), chosen) { node, _ -> stream(node) }
    }

    suspend fun games(after: String? = null): CatalogRows = listing("query(\$n:Int,\$a:Cursor){games(first:\$n,after:\$a){${rows(GAME)}}}",
        listOf("games"), after) { node, _ -> game(node) }

    suspend fun search(text: String, after: String? = null): CatalogRows =
        listing("query(\$q:String!,\$n:Int,\$a:Cursor){searchUsers(userQuery:\$q,first:\$n,after:\$a){${rows(CHANNEL)}}}",
            listOf("searchUsers"), after, "q" to term(text)) { node, _ -> channel(node) }

    suspend fun searchGames(text: String, after: String? = null): CatalogRows =
        listing("query(\$q:String!,\$n:Int,\$a:Cursor){searchCategories(query:\$q,first:\$n,after:\$a){${rows(GAME)}}}",
            listOf("searchCategories"), after, "q" to term(text)) { node, _ -> game(node) }

    suspend fun searchStreams(text: String, after: String? = null): CatalogRows =
        listing("query(\$q:String!,\$n:Int,\$a:Cursor){searchStreams(userQuery:\$q,first:\$n,after:\$a){${rows(STREAM)}}}",
            listOf("searchStreams"), after, "q" to term(text)) { node, _ -> stream(node) }

    suspend fun searchVideos(text: String, after: String? = null): CatalogRows {
        val found = query("query(\$q:String!,\$n:Int,\$a:String){searchFor(userQuery:\$q,platform:\"web\",target:{cursor:\$a,index:VOD,limit:\$n})" +
            "{videos{cursor items{$VIDEO owner{id login displayName}} pageInfo{hasNextPage}}}}",
            "q" to term(text), "n" to JsonPrimitive(PAGE), "a" to cursor(after)).obj("searchFor")?.obj("videos") ?: notLoaded()
        return CatalogRows((found["items"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let { node -> video(node, node.obj("owner")) } },
            found.text("cursor").takeIf { found.more() })
    }

    /** Tags streamers use that look like [text]. */
    suspend fun searchTags(text: String): List<String> = nodes(query(
        "query(\$q:String!){searchFreeformTags(userQuery:\$q,first:10){edges{node{tagName}}}}", "q" to term(text)).obj("searchFreeformTags"))
        .mapNotNull { it.text("tagName")?.takeIf(streamTag::matches) }

    suspend fun videos(channelId: String, options: BrowseOptions = BrowseOptions(), after: String? = null): CatalogRows =
        listing("query(\$id:ID!,\$n:Int,\$a:Cursor,\$t:[BroadcastType!],\$s:VideoSort){user(id:\$id){id login displayName " +
            "videos(first:\$n,after:\$a,types:\$t,sort:\$s){${rows(VIDEO)}}}}", listOf("user", "videos"), after,
            "id" to id(channelId), *videoOptions(options), parse = ::video)

    suspend fun gameVideos(gameId: String, options: BrowseOptions = BrowseOptions(), after: String? = null): CatalogRows =
        listing("query(\$id:ID!,\$n:Int,\$a:Cursor,\$t:[BroadcastType!],\$s:VideoSort,\$l:[String!]){game(id:\$id){" +
            "videos(first:\$n,after:\$a,types:\$t,sort:\$s,languages:\$l){${rows("$VIDEO owner{id login displayName}")}}}}", listOf("game", "videos"), after,
            "id" to id(gameId), *videoOptions(options), "l" to languages(options)) { node, _ -> video(node, node.obj("owner")) }

    private fun videoOptions(options: BrowseOptions) = arrayOf("s" to JsonPrimitive(options.videos.code),
        "t" to (options.type.code?.let { JsonArray(listOf(JsonPrimitive(it))) } ?: JsonNull))

    private fun languages(options: BrowseOptions): JsonElement =
        if (options.languages.isEmpty()) JsonNull else JsonArray(options.languages.map(::JsonPrimitive))

    suspend fun clips(channelId: String, options: BrowseOptions = BrowseOptions(), after: String? = null): CatalogRows =
        listing("query(\$id:ID!,\$n:Int,\$a:Cursor,\$p:ClipsPeriod){user(id:\$id){id login displayName " +
            "clips(first:\$n,after:\$a,criteria:{period:\$p}){${rows(CLIP)}}}}", listOf("user", "clips"), after,
            "id" to id(channelId), "p" to JsonPrimitive(options.clips.code), parse = ::clip)

    suspend fun gameClips(gameId: String, options: BrowseOptions = BrowseOptions(), after: String? = null): CatalogRows =
        listing("query(\$id:ID!,\$n:Int,\$a:Cursor,\$p:ClipsPeriod,\$l:[Language!]){game(id:\$id){" +
            "clips(first:\$n,after:\$a,criteria:{period:\$p,languages:\$l}){${rows("$CLIP broadcaster{id login displayName}")}}}}", listOf("game", "clips"), after,
            "id" to id(gameId), "p" to JsonPrimitive(options.clips.code), "l" to languages(options)) { node, _ -> clip(node, node.obj("broadcaster")) }

    /** Asks about many channels in groups, a few at a time, and gives the answers in the order of the channels. */
    private suspend fun <T> inGroups(channelIds: List<String>, size: Int = 100, ask: suspend (List<String>) -> List<T>): List<T> = coroutineScope {
        val free = Semaphore(4)
        channelIds.filter(digits::matches).distinct().chunked(size).map { ids -> async { free.withPermit { ask(ids) } } }.awaitAll().flatten()
    }

    /** The newest videos of several channels together. */
    suspend fun newVideos(channelIds: List<String>): List<HelixItem> = inGroups(channelIds) { ids ->
            val data = query("query(\$ids:[ID!]){users(ids:\$ids){id login displayName videos(first:3,sort:TIME){edges{node{$VIDEO}}}}}",
                "ids" to JsonArray(ids.map(::JsonPrimitive)))
            data.users().flatMap { user -> nodes(user.obj("videos")).mapNotNull { video(it, user) } }
        }.sortedByDescending { it.startedAt ?: 0 }.take(150)

    /** When each channel was last live. Channels that never were are left out. */
    suspend fun lastLive(channelIds: List<String>): Map<String, Long> = inGroups(channelIds) { ids ->
            query("query(\$ids:[ID!]){users(ids:\$ids){id lastBroadcast{startedAt}}}", "ids" to JsonArray(ids.map(::JsonPrimitive))).users()
        }.mapNotNull { user -> user.obj("lastBroadcast")?.time("startedAt")?.let { (user.text("id") ?: return@mapNotNull null) to it.toEpochMilli() } }.toMap()

    /** Small profile pictures by login. Channels that don't exist are left out. */
    /**
     * Streams these channels have announced for this week and the next. Twitch gives a plan out by the week, and what began
     * yesterday can still be on in a new one. With [whole],
     * an answer that lacks something fails, because a missing plan would look like a cancelled one.
     */
    suspend fun schedule(channelIds: List<String>, now: Long = System.currentTimeMillis(), whole: Boolean = false): List<PlannedStream> =
        inGroups(channelIds, 50) { ids ->
            val segments = "{id startAt endAt title isCancelled categories{id name}}"
            query("query(\$ids:[ID!],\$a:Time!,\$b:Time!,\$c:Time!){users(ids:\$ids){id login displayName channel{schedule{interruption{startAt endAt} " +
                "a:segments(relativeDate:\$a)$segments b:segments(relativeDate:\$b)$segments c:segments(relativeDate:\$c)$segments}}}}", "ids" to JsonArray(ids.map(::JsonPrimitive)),
                "a" to day(now, -1), "b" to day(now, 0), "c" to day(now, 7), whole = whole)
                .users().flatMap { planned(it, now) }
        }.sortedBy { it.startsAt }

    private fun day(now: Long, after: Int) = JsonPrimitive(Instant.ofEpochMilli(now + after * 86_400_000L).toString())

    private fun planned(user: JsonObject, now: Long): List<PlannedStream> {
        val plan = user.obj("channel")?.obj("schedule") ?: return emptyList()
        val id = user.text("id")?.takeIf(digits::matches) ?: return emptyList()
        val login = user.text("login")?.takeIf { it.isNotBlank() } ?: return emptyList()
        // A break the channel announced, such as holidays.
        val away = plan.obj("interruption")?.let { (it.time("startAt")?.toEpochMilli() ?: 0)..(it.time("endAt")?.toEpochMilli() ?: Long.MAX_VALUE) }
        return listOf("a", "b", "c").flatMap { (plan[it] as? JsonArray).orEmpty() }.filterIsInstance<JsonObject>().mapNotNull { row ->
            val start = row.time("startAt")?.toEpochMilli() ?: return@mapNotNull null
            val end = row.time("endAt")?.toEpochMilli()
            if ((row["isCancelled"] as? JsonPrimitive)?.booleanOrNull == true || away != null && start in away) return@mapNotNull null
            val game = (row["categories"] as? JsonArray)?.firstOrNull() as? JsonObject
            PlannedStream(row.text("id")?.takeIf { it.length in 1..PlannedStream.MOST_ID } ?: return@mapNotNull null,
                HelixItem(HelixKind.CHANNEL, id, user.label("displayName").ifBlank { login }, row.label("title"), id, login,
                    url = "https://www.twitch.tv/$login", gameId = game?.text("id").orEmpty(), gameName = game?.label("name").orEmpty()), start, end).takeIf { it.lasts(now) }
        }.distinctBy { it.id }
    }

    suspend fun avatars(logins: List<String>): Map<String, String> {
        val asked = logins.filter(loginName::matches).distinct().take(100)
        if (asked.isEmpty()) return emptyMap()
        return query("query(\$l:[String!]){users(logins:\$l){login profileImageURL(width:70)}}", "l" to JsonArray(asked.map(::JsonPrimitive))).users()
            .mapNotNull { user -> image(user.text("profileImageURL")).ifEmpty { null }?.let { (user.text("login") ?: return@mapNotNull null).lowercase() to it } }.toMap()
    }

    suspend fun about(channelId: String): ChannelAbout? {
        val user = query("query(\$id:ID!){user(id:\$id){$CHANNEL description createdAt followers{totalCount} lastBroadcast{startedAt} " +
            "roles{isAffiliate isPartner} channel{socialMedias{title url}} " +
            "panels(hideExtensions:true){...on DefaultPanel{description imageURL linkURL title}} primaryTeam{name displayName}}}",
            "id" to id(channelId)).obj("user") ?: return null
        fun JsonObject.web(key: String) = text(key)?.trim()?.takeIf(::isWebUrl)
        val roles = user.obj("roles")
        fun role(key: String) = (roles?.get(key) as? JsonPrimitive)?.booleanOrNull == true
        return ChannelAbout(channel(user) ?: return null, user.prose("description", 2_000), user.obj("followers")?.whole("totalCount"),
            user.time("createdAt"), user.obj("lastBroadcast")?.time("startedAt"),
            if (role("isPartner")) tr("Twitch Partner") else if (role("isAffiliate")) tr("Twitch Affiliate") else null,
            (user.obj("channel")?.get("socialMedias") as? JsonArray).orEmpty().mapNotNull { row ->
                (row as? JsonObject)?.let { it.label("title").ifBlank { null } to it.web("url") }?.let { (title, url) -> if (url == null) null else (title ?: url) to url }
            }.take(30),
            (user["panels"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().map {
                ChannelPanel(it.label("title"), it.prose("description", 8_000), image(it.text("imageURL")), it.web("linkURL"))
            }.filter { it.title.isNotEmpty() || it.text.isNotEmpty() || it.picture.isNotEmpty() }.take(60),
            user.obj("primaryTeam")?.let { team -> team.text("name")?.takeIf(teamName::matches)?.let { it to team.label("displayName").ifBlank { it } } })
    }

    suspend fun team(name: String, after: String? = null): CatalogRows {
        if (!teamName.matches(name)) throw HelixException(tr("That team isn’t available on Twitch."))
        return listing("query(\$t:String!,\$n:Int,\$a:Cursor){team(name:\$t){members(first:\$n,after:\$a){${rows(CHANNEL)}}}}",
            listOf("team", "members"), after, "t" to JsonPrimitive(name)) { node, _ -> channel(node) }
    }

    /** Live channels that people who watch this one watch too, as next to it on Twitch's page. */
    suspend fun similar(login: String): List<HelixItem> {
        val channel = login(login)
        val sections = persisted("SideNav", "b9660765905e84e7b6a1ed18937b49ef0569e9b2a1c8f7a40a1bf289fbe2ced6") {
            put("creatorAnniversariesFeature", false)
            putJsonObject("input") {
                put("contextChannelName", channel)
                putJsonObject("recommendationContext") { put("channelName", channel); put("clientApp", "twilight"); put("location", "channel"); put("platform", "web") }
            }
            put("isLoggedIn", false)
            put("withFreeformTags", true)
        }.obj("sideNav")?.obj("sections") ?: notLoaded()
        val found = nodes(sections).firstOrNull { it.text("id").orEmpty().startsWith("provider-side-nav-similar-streamer") }?.obj("content")
        // These answers have no pictures of the streams.
        return live(nodes(found).mapNotNull { it.obj("broadcaster")?.text("id") }).filterNot { it.login.equals(login, true) }
    }

    /** Where a video changes category. A video with a single category has no chapters worth listing. */
    suspend fun chapters(videoId: String): List<TwitchChapter> = nodes(query(
        "query(\$id:ID!){video(id:\$id){moments(first:100,sort:ASC,types:[GAME_CHANGE],momentRequestType:VIDEO_CHAPTER_MARKERS)" +
            "{edges{node{positionMilliseconds description details{...on GameChangeMomentDetails{game{displayName}}}}}}}}",
        "id" to id(videoId)).obj("video")?.obj("moments")).mapNotNull { moment ->
            val title = moment.obj("details")?.obj("game")?.label("displayName")?.ifBlank { null } ?: moment.label("description")
            moment.whole("positionMilliseconds")?.takeIf { title.isNotBlank() }?.let { TwitchChapter(title, it) }
        }.sortedBy { it.positionMillis }.takeIf { it.size > 1 }.orEmpty()

    /** Pictures from all over a recording, to show along the seek bar. */
    suspend fun storyboard(videoId: String): Storyboard? =
        query("query(\$id:ID!){video(id:\$id){seekPreviewsURL}}", "id" to id(videoId)).obj("video")?.text("seekPreviewsURL")?.let { Storyboard.of(it) }

    /** The given channels that are live now, with the most watched first. */
    suspend fun live(channelIds: List<String>): List<HelixItem> = inGroups(channelIds) { ids ->
            val data = query("query(\$ids:[ID!]){users(ids:\$ids){stream{$STREAM}}}",
                "ids" to JsonArray(ids.map(::JsonPrimitive)))
            data.users().mapNotNull { it.obj("stream")?.let(::stream) }
        }.sortedByDescending { it.viewers ?: 0 }

    /** The given channels (by login) that are live now, with the most watched first. */
    suspend fun liveByLogins(logins: List<String>): List<HelixItem> {
        val clean = logins.map { it.lowercase() }.filter(loginName::matches).distinct()
        if (clean.isEmpty()) return emptyList()
        return coroutineScope {
            val free = Semaphore(4)
            clean.chunked(100).map { chunk ->
                async {
                    free.withPermit {
                        val data = query(
                            "query(\$l:[String!]){users(logins:\$l){stream{$STREAM}}}",
                            "l" to JsonArray(chunk.map(::JsonPrimitive)),
                        )
                        data.users().mapNotNull { it.obj("stream")?.let(::stream) }
                    }
                }
            }.awaitAll().flatten()
        }.sortedByDescending { it.viewers ?: 0 }
    }

    suspend fun channel(login: String): HelixItem? {
        val data = query("query(\$l:String!){user(login:\$l){$CHANNEL}}", "l" to login(login))
        return data.obj("user")?.let(::channel)
    }

    suspend fun video(videoId: String): HelixItem? {
        val node = query("query(\$id:ID!){video(id:\$id){$VIDEO owner{id login displayName}}}", "id" to id(videoId)).obj("video") ?: return null
        return video(node, node.obj("owner"))
    }

    suspend fun clip(slug: String): HelixItem? {
        if (!clipSlug.matches(slug)) return null
        val node = query("query(\$s:ID!){clip(slug:\$s){$CLIP broadcaster{id login displayName}}}", "s" to JsonPrimitive(slug)).obj("clip") ?: return null
        return clip(node, node.obj("broadcaster"))
    }

    /** Twitch links the recording to the exact broadcast, so no matching by time is needed. */
    suspend fun recording(login: String, streamId: String?): TwitchRecording? {
        val stream = query("query(\$l:String!){user(login:\$l){stream{id archiveVideo{id lengthSeconds}}}}",
            "l" to login(login)).obj("user")?.obj("stream") ?: return null
        if (streamId != null && stream.text("id") != streamId) return null
        val video = stream.obj("archiveVideo") ?: return null
        return TwitchRecording(video.text("id")?.takeIf(digits::matches) ?: return null,
            (video.whole("lengthSeconds") ?: return null).coerceIn(0L, TWITCH_MAX_RESUME_MS / 1000) * 1000)
    }

    suspend fun liveToken(login: String): PlaybackToken = token(login = login(login).content)
    suspend fun vodToken(videoId: String, android: Boolean = false): PlaybackToken =
        token(vod = id(videoId).content, platform = if (android) "android" else "web")

    private suspend fun token(login: String = "", vod: String = "", platform: String = "web"): PlaybackToken {
        val data = persisted("PlaybackAccessToken", "ed230aa1e33e07eebb8928504583da78a5173989fadfb1ac94be06a04f3cdbe9") {
            put("isLive", login.isNotEmpty()); put("login", login)
            put("isVod", vod.isNotEmpty()); put("vodID", vod)
            put("platform", platform); put("playerType", "site")
        }
        val token = data.obj(if (login.isNotEmpty()) "streamPlaybackAccessToken" else "videoPlaybackAccessToken")
            ?: throw PlaybackUnavailable(if (login.isNotEmpty()) tr("This channel isn’t available.") else tr("This video isn’t available."))
        return PlaybackToken(token.text("signature") ?: unreadable(), token.text("value") ?: unreadable())
    }

    suspend fun clipQualities(slug: String): List<TwitchQuality> {
        if (!clipSlug.matches(slug)) throw PlaybackUnavailable(tr("This clip isn’t available."))
        val clip = query("query(\$s:ID!){clip(slug:\$s){playbackAccessToken(params:{platform:\"web\",playerType:\"site\"}){signature value} " +
            "assets{aspectRatio videoQualities{frameRate quality sourceURL}}}}", "s" to JsonPrimitive(slug)).obj("clip")
            ?: throw PlaybackUnavailable(tr("This clip isn’t available."))
        val token = clip.obj("playbackAccessToken") ?: throw PlaybackUnavailable(tr("This clip isn’t available."))
        val credentials = "sig=${encode(token.text("signature") ?: unreadable())}&token=${encode(token.text("value") ?: unreadable())}"
        val assets = (clip["assets"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        // A portrait recut can be listed next to the original landscape video.
        val asset = assets.maxByOrNull { (it["aspectRatio"] as? JsonPrimitive)?.doubleOrNull ?: 0.0 }
        return (asset?.get("videoQualities") as? JsonArray).orEmpty().mapNotNull { entry ->
            val row = entry as? JsonObject ?: return@mapNotNull null
            val url = row.text("sourceURL")?.takeIf(::isSecureUrl) ?: return@mapNotNull null
            val height = row.text("quality")?.toIntOrNull()
            val fps = (row["frameRate"] as? JsonPrimitive)?.doubleOrNull?.let { Math.round(it).toInt() }
            TwitchQuality(qualityLabel(height, fps) ?: "Clip", "$url${if ('?' in url) '&' else '?'}$credentials", height, fps)
        }.distinctBy { it.name }.sortedByDescending { it.height ?: 0 }
            .ifEmpty { throw PlaybackUnavailable(tr("This clip isn’t available.")) }
    }

    /** One page of recorded chat, from a position in the video or a previous page's cursor. */
    suspend fun comments(videoId: String, offsetSeconds: Long? = null, cursor: String? = null): VodCommentPage =
        commentPage(send(askComments(videoId, offsetSeconds, cursor)))

    /** Pages of recorded chat in one request, in the order of [offsets]. One that is incomplete is null. */
    suspend fun commentPages(videoId: String, offsets: List<Long>): List<VodCommentPage?> {
        val answers = read(JsonArray(offsets.map { askComments(videoId, it, null) }).toString()) as? JsonArray ?: unreadable()
        if (answers.size != offsets.size) unreadable()
        return answers.map { try { commentPage(data(it as? JsonObject ?: unreadable(), whole = true)) } catch (_: HelixException) { null } }
    }

    private fun askComments(videoId: String, offsetSeconds: Long?, cursor: String?) =
        stored("VideoCommentsByOffsetOrCursor", "b70a3591ff0f4e0313d126c6a1502d79a1c02baebb288227c582044aa76adf6a") {
            put("videoID", id(videoId))
            if (cursor != null) put("cursor", cursor) else put("contentOffsetSeconds", offsetSeconds ?: 0)
        }

    private fun commentPage(data: JsonObject): VodCommentPage {
        // A video without recorded chat, or one whose chat was removed, has no comments object.
        val comments = data.obj("video")?.obj("comments") ?: return VodCommentPage(emptyList(), null)
        val edges = (comments["edges"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        val more = (comments.obj("pageInfo")?.get("hasNextPage") as? JsonPrimitive)?.booleanOrNull == true
        return VodCommentPage(edges.mapNotNull { it.obj("node")?.let(::comment) },
            edges.lastOrNull()?.text("cursor")?.takeIf { more && it.length in 1..4096 })
    }

    /** Badge images keyed by "set/version"; a channel's own badges replace the global ones. */
    suspend fun badges(channelId: String): Map<String, String> {
        val data = query("query(\$id:ID!){badges{setID version imageURL(size:DOUBLE)} user(id:\$id){broadcastBadges{setID version imageURL(size:DOUBLE)}}}",
            "id" to id(channelId))
        val result = HashMap<String, String>()
        for (rows in listOf(data["badges"], data.obj("user")?.get("broadcastBadges"))) for (row in (rows as? JsonArray).orEmpty()) {
            val badge = row as? JsonObject ?: continue
            val url = badge.text("imageURL")?.takeIf { it.startsWith("https://static-cdn.jtvnw.net/badges/") } ?: continue
            result["${badge.text("setID") ?: continue}/${badge.text("version") ?: continue}"] = url
        }
        return result
    }

    /** Someone in a chat. */
    suspend fun person(userId: String, login: String): TwitchPerson? {
        val byId = digits.matches(userId)
        val node = query("query(\$id:ID,\$l:String){user(id:\$id,login:\$l,lookupType:ALL){login displayName createdAt profileImageURL(width:300)}}",
            "id" to if (byId) id(userId) else JsonNull, "l" to if (byId) JsonNull else login(login)).obj("user") ?: return null
        val name = node.text("login")?.takeIf(loginName::matches) ?: return null
        return TwitchPerson(name, node.label("displayName").ifBlank { name }, image(node.text("profileImageURL")), node.time("createdAt"))
    }

    /** Where one of Twitch's own emotes comes from, or null when Twitch doesn't say. */
    suspend fun emoteOrigin(emoteId: String): EmoteOrigin? {
        if (chatEmoteUrl(emoteId) == null) return null
        val node = query("query(\$id:ID!){emote(id:\$id){type subscriptionTier owner{login displayName}}}", "id" to JsonPrimitive(emoteId)).obj("emote") ?: return null
        val owner = node.obj("owner")
        val login = owner?.text("login")?.takeIf(loginName::matches).orEmpty()
        return EmoteOrigin(node.text("type").orEmpty(), node.text("subscriptionTier")?.removePrefix("TIER_")?.takeIf { it in setOf("1", "2", "3") }.orEmpty(),
            owner?.label("displayName")?.ifBlank { login }.orEmpty(), login)
    }

    suspend fun viewers(login: String): ChannelViewers? {
        val found = query("query(\$l:String!){user(login:\$l){channel{chatters{count broadcasters{login} moderators{login} vips{login} viewers{login}}}}}",
            "l" to login(login)).obj("user")?.obj("channel")?.obj("chatters") ?: return null
        return ChannelViewers(found.whole("count") ?: 0, listOf(word("Broadcaster") to "broadcasters", word("Moderators") to "moderators", "VIPs" to "vips", word("Viewers") to "viewers")
            .map { (label, key) -> label to (found[key] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.text("login")?.takeIf(loginName::matches) }.distinct() }
            .filter { it.second.isNotEmpty() })
    }

    /**
     * One page of the list at [path], such as a category and its streams. Twitch now and then answers a list with
     * nothing but an error, which must not look like an empty one.
     */
    private suspend fun listing(
        text: String, path: List<String>, after: String?, vararg variables: Pair<String, JsonElement>, parse: (JsonObject, JsonObject) -> HelixItem?,
    ): CatalogRows {
        repeat(2) {
            val reply = answer(question(text, *variables, "n" to JsonPrimitive(PAGE), "a" to cursor(after)))
            var owner = reply.obj("data") ?: unreadable()
            // Without an error next to it, the channel or category is really gone.
            for (key in path.dropLast(1)) owner = owner.obj(key) ?: if ("errors" in reply) return@repeat else return CatalogRows(emptyList())
            val list = owner.obj(path.last()) ?: return@repeat
            val last = (list["edges"] as? JsonArray)?.lastOrNull() as? JsonObject
            return CatalogRows(nodes(list).mapNotNull { parse(it, owner) }, last?.text("cursor").takeIf { list.more() })
        }
        notLoaded()
    }

    private fun notLoaded(): Nothing = throw HelixException(tr("Twitch couldn’t load this list. Try again."), 503)
    private fun cursor(value: String?): JsonElement = value?.let(::JsonPrimitive) ?: JsonNull
    private fun JsonObject.more() = (obj("pageInfo")?.get("hasNextPage") as? JsonPrimitive)?.booleanOrNull == true

    /** The channels of an answer. Twitch leaves the whole list out when something went wrong. */
    private fun JsonObject.users() = (this["users"] as? JsonArray ?: notLoaded()).filterIsInstance<JsonObject>()

    private fun question(text: String, vararg variables: Pair<String, JsonElement>) =
        buildJsonObject { put("query", text); put("variables", JsonObject(variables.toMap())) }

    private suspend fun query(text: String, vararg variables: Pair<String, JsonElement>, whole: Boolean = false): JsonObject = send(question(text, *variables), whole)

    private suspend fun persisted(name: String, hash: String, variables: JsonObjectBuilder.() -> Unit): JsonObject = send(stored(name, hash, variables))

    /** A question that Twitch already knows by its hash. */
    private fun stored(name: String, hash: String, variables: JsonObjectBuilder.() -> Unit): JsonObject = buildJsonObject {
        put("operationName", name)
        putJsonObject("extensions") { putJsonObject("persistedQuery") { put("version", 1); put("sha256Hash", hash) } }
        putJsonObject("variables", variables)
    }

    private suspend fun send(body: JsonObject, whole: Boolean = false): JsonObject = data(answer(body), whole)

    // Twitch can return usable data next to an error about one field.
    private fun data(answer: JsonObject, whole: Boolean): JsonObject {
        if (whole && !(answer["errors"] as? JsonArray).isNullOrEmpty()) unreadable()
        return answer.obj("data") ?: unreadable()
    }

    private suspend fun answer(body: JsonObject): JsonObject = read(body.toString()) as? JsonObject ?: unreadable()

    private suspend fun read(body: String): JsonElement {
        val reply = try {
            post(body)
        } catch (e: CancellationException) {
            throw e
        } catch (e: HelixException) {
            throw e
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            throw HelixException(tr("Couldn’t reach Twitch. Check your connection and retry."))
        }
        if (reply.status == 429) throw HelixException(tr("Twitch’s request limit was reached. Wait a minute before retrying."), 429)
        if (reply.status !in 200..299) throw HelixException(tr("Twitch is temporarily unavailable. Try again shortly."),
            // These requests are signed out, so a refusal says nothing about the viewer's sign-in.
            reply.status.takeIf { it != 401 })
        return try { Json.parseToJsonElement(reply.body) } catch (_: IllegalArgumentException) { unreadable() }
    }

    private fun nodes(connection: JsonObject?) = (connection?.get("edges") as? JsonArray).orEmpty()
        .mapNotNull { (it as? JsonObject)?.obj("node") }

    private fun stream(node: JsonObject): HelixItem? {
        val user = node.obj("broadcaster") ?: return null
        val login = user.text("login")?.takeIf(loginName::matches)?.lowercase() ?: return null
        val game = node.obj("game")
        return HelixItem(HelixKind.STREAM, node.text("id")?.takeIf(digits::matches) ?: return null,
            user.label("displayName").ifBlank { login },
            joined(game?.label("displayName"), user.obj("broadcastSettings")?.label("title")),
            user.text("id")?.takeIf(digits::matches) ?: return null, login, node.whole("viewersCount")?.toInt(),
            image(node.text("previewImageURL")), live = true, url = "https://www.twitch.tv/$login",
            gameId = game?.text("id").orEmpty(), gameName = game?.label("displayName").orEmpty(), startedAt = node.time("createdAt")?.toEpochMilli())
    }

    private fun channel(node: JsonObject): HelixItem? {
        val id = node.text("id")?.takeIf(digits::matches) ?: return null
        val login = node.text("login")?.takeIf(loginName::matches)?.lowercase() ?: return null
        val stream = node.obj("stream")
        val game = stream?.obj("game")
        return HelixItem(HelixKind.CHANNEL, id, node.label("displayName").ifBlank { login },
            if (stream == null) "@$login" else joined(game?.label("displayName"), stream.label("title")), id, login,
            stream?.whole("viewersCount")?.toInt(), image(node.text("profileImageURL")), live = stream != null,
            url = "https://www.twitch.tv/$login", gameId = game?.text("id").orEmpty(), gameName = game?.label("displayName").orEmpty(),
            startedAt = stream?.time("createdAt")?.toEpochMilli())
    }

    private fun game(node: JsonObject): HelixItem? = HelixItem(HelixKind.GAME,
        node.text("id")?.takeIf(digits::matches) ?: return null, node.label("displayName").ifBlank { return null },
        viewers = node.whole("viewersCount")?.toInt(), thumbnail = image(node.text("boxArtURL")))

    private fun video(node: JsonObject, owner: JsonObject?): HelixItem? {
        if (owner == null) return null
        val id = node.text("id")?.takeIf(digits::matches) ?: return null
        val login = owner.text("login")?.takeIf(loginName::matches)?.lowercase() ?: return null
        val game = node.obj("game")
        return HelixItem(HelixKind.VIDEO, id, node.label("title").ifBlank { "Video $id" },
            joined(owner.label("displayName").ifBlank { login }, node.label("createdAt").take(10)),
            owner.text("id")?.takeIf(digits::matches) ?: return null, login, node.whole("viewCount")?.toInt(), image(node.text("previewThumbnailURL")),
            url = "https://www.twitch.tv/videos/$id",
            vodDurationMillis = node.whole("lengthSeconds")?.times(1000)?.takeIf { it in 1..TWITCH_MAX_RESUME_MS },
            gameId = game?.text("id").orEmpty(), gameName = game?.label("displayName").orEmpty(), startedAt = node.time("createdAt")?.toEpochMilli(),
            expiresAt = node.time("deletedAt")?.toEpochMilli())
    }

    private fun clip(node: JsonObject, owner: JsonObject?): HelixItem? {
        if (owner == null) return null
        val slug = node.text("slug")?.takeIf(clipSlug::matches) ?: return null
        val login = owner.text("login")?.takeIf(loginName::matches)?.lowercase() ?: return null
        val game = node.obj("game")
        return HelixItem(HelixKind.CLIP, slug, node.label("title").ifBlank { "Clip" },
            joined(owner.label("displayName").ifBlank { login }, node.label("createdAt").take(10)),
            owner.text("id")?.takeIf(digits::matches) ?: return null, login, node.whole("viewCount")?.toInt(),
            image(node.text("thumbnailURL")), url = "https://clips.twitch.tv/$slug",
            vodDurationMillis = node.whole("durationSeconds")?.times(1000)?.takeIf { it > 0 },
            gameId = game?.text("id").orEmpty(), gameName = game?.label("displayName").orEmpty(),
            sourceVodId = node.obj("video")?.text("id")?.takeIf { digits.matches(it) && node.whole("videoOffsetSeconds") != null }.orEmpty(),
            sourceOffsetMillis = (node.whole("videoOffsetSeconds") ?: 0).coerceAtMost(TWITCH_MAX_RESUME_MS / 1000) * 1000)
    }

    private fun comment(node: JsonObject): TwitchChatLine? {
        val id = node.text("id")?.takeIf { it.length in 1..160 } ?: return null
        val at = node.whole("contentOffsetSeconds")?.takeIf { it in 0..TWITCH_MAX_RESUME_MS / 1000 } ?: return null
        val message = node.obj("message") ?: return null
        val author = node.obj("commenter")
        val text = StringBuilder()
        val emotes = mutableListOf<ChatEmoteSpan>()
        for (fragment in (message["fragments"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()) {
            val part = chatText(fragment.text("text").orEmpty())
            if (text.length + part.length > 2000) break
            val emote = fragment.obj("emote")?.text("emoteID")
            if (emote != null && chatEmoteUrl(emote) != null && part.isNotBlank() && emotes.size < MAX_LINE_EMOTES)
                emotes += ChatEmoteSpan(text.length, text.length + part.length, emote)
            text.append(part)
        }
        if (text.isBlank()) return null
        val badges = (message["userBadges"] as? JsonArray).orEmpty().mapNotNull { row ->
            (row as? JsonObject)?.let { "${it.text("setID")}/${it.text("version")}" }
        }
        return TwitchChatLine(id, author?.text("id").orEmpty(), author?.label("displayName")?.ifBlank { author.label("login") }
            ?.ifBlank { null } ?: tr("Deleted user"), text.toString(), null, chatColor(message.text("userColor")),
            chatRole(badges.map { it.substringBefore('/') }), emotes, at * 1000, badges)
    }

    private fun id(value: String): JsonPrimitive {
        if (!digits.matches(value)) throw HelixException(tr("Choose a valid Twitch channel or category."))
        return JsonPrimitive(value)
    }

    private fun login(value: String): JsonPrimitive {
        if (!loginName.matches(value)) throw HelixException(tr("Choose a valid Twitch channel or category."))
        return JsonPrimitive(value.lowercase())
    }

    private fun term(value: String): JsonPrimitive {
        if (value.trim().length !in 1..150) throw HelixException(tr("Use a shorter search term."))
        return JsonPrimitive(value.trim())
    }

    private companion object {
        const val STREAM = "id createdAt viewersCount previewImageURL(width:320,height:180) game{id displayName} " +
            "broadcaster{id login displayName broadcastSettings{title}}"
        const val CHANNEL = "id login displayName profileImageURL(width:300) stream{id createdAt title viewersCount game{id displayName}}"
        const val GAME = "id displayName viewersCount boxArtURL(width:180,height:240)"
        const val VIDEO = "id title createdAt deletedAt lengthSeconds viewCount previewThumbnailURL(width:320,height:180) game{id displayName}"
        const val CLIP = "slug title createdAt durationSeconds viewCount thumbnailURL videoOffsetSeconds video{id} game{id displayName}"
        fun rows(fields: String) = "edges{cursor node{$fields}} pageInfo{hasNextPage}"
        val teamName = Regex("[A-Za-z0-9_-]{1,80}")
    }
}

private fun unreadable(): Nothing = throw HelixException(tr("Twitch returned an unreadable response. Try again."))
internal fun encode(value: String): String = java.net.URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20")
private fun JsonObject.obj(key: String) = get(key) as? JsonObject
private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.whole(key: String) = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it >= 0 }
private fun JsonObject.time(key: String) = text(key)?.let { runCatching { Instant.parse(it) }.getOrNull() }
private fun JsonObject.label(key: String) = text(key).orEmpty().take(500).filterNot(Char::isISOControl).trim()
/** Text that can span lines. */
private fun JsonObject.prose(key: String, limit: Int) = text(key).orEmpty().take(limit).filterNot { it != '\n' && it.isISOControl() }.trim()
private fun joined(vararg parts: String?) = parts.filter { !it.isNullOrBlank() }.joinToString(" · ")
private fun image(url: String?) = url?.takeIf { it.length <= 2048 && runCatching { isThumbnailUri(URI(it)) }.getOrDefault(false) }.orEmpty()
internal fun isSecureUrl(url: String) = isWebUrl(url) && url.startsWith("https:")
/** An address that may be handed to the browser. */
internal fun isWebUrl(url: String) = url.length <= 8192 &&
    runCatching { URI(url).let { it.scheme?.lowercase() in setOf("http", "https") && !it.host.isNullOrBlank() && it.rawUserInfo == null } }.getOrDefault(false)
