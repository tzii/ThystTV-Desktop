package thysttv

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.awt.Desktop
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.util.Base64
import java.util.concurrent.Executors

/** Memory-only. No data class / generated toString for credentials or HTTP payloads. */
internal class TwitchSession(
    val clientId: String,
    val accessToken: String,
    val userId: String,
    val login: String,
    val scopes: Set<String>,
    val expiresAtMillis: Long,
    val refreshToken: String? = null,
) {
    internal class Grant {
        val mutex = Mutex()
        var latest: TwitchSession? = null
        // A refresh may rotate tokens before /validate times out. Don't retry a spent refresh token.
        var pending: TwitchSession? = null
            set(value) { field = value; if (value != null) onRenewed(value) }
        // The spent token is worthless, so a saved sign-in must follow at once: the app can close before the check.
        var onRenewed: (TwitchSession) -> Unit = {}
        var signedOut = false
    }
    internal var grant = Grant()
    override fun toString() = "TwitchSession(redacted)"
}

internal class TwitchAuthException(message: String, val retryable: Boolean = false) : Exception(message)
internal class TwitchAuthReply(val status: Int, val body: String)

private const val OAUTH_HOST = "https://id.twitch.tv/oauth2/"
private const val CONNECTION_ERROR = "Couldn’t reach Twitch sign-in. Check your connection and try again."
private const val INVALID_SESSION = "Twitch couldn’t verify this session. Please sign in again."
private fun invalidSession(): Nothing = throw TwitchAuthException(INVALID_SESSION)
private fun encodeForm(vararg fields: Pair<String, String>): String =
    fields.joinToString("&") { (k, v) -> "$k=" + URLEncoder.encode(v, Charsets.UTF_8) }

private val authHttpClient by lazy {
    HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build()
}

private fun authHttp(endpoint: String, access: String?, form: String?): TwitchAuthReply {
    val request = HttpRequest.newBuilder(URI.create(OAUTH_HOST + endpoint)).timeout(Duration.ofSeconds(20))
    if (access != null) request.header("Authorization", "OAuth $access")
    if (form != null) request.header("Content-Type", "application/x-www-form-urlencoded")
        .POST(HttpRequest.BodyPublishers.ofString(form))
    val response = authHttpClient.send(request.build(), HttpResponse.BodyHandlers.ofString(Charsets.UTF_8))
    return TwitchAuthReply(response.statusCode(), response.body())
}

/** A fresh verifier / state pair is created for every browser launch. */
internal class TwitchPkce {
    companion object {
        private val rng = SecureRandom()
        private val base64 = Base64.getUrlEncoder().withoutPadding()
        fun nonce() = base64.encodeToString(ByteArray(32).also(rng::nextBytes))
        fun challenge(verifier: String): String =
            base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
    }
    val verifier = nonce()
    private val state = nonce()

    fun authorization(clientId: String, scopes: Set<String>): URI = URI.create(OAUTH_HOST + "authorize?" + encodeForm(
        "client_id" to clientId, "redirect_uri" to TwitchOAuth.REDIRECT_URI, "response_type" to "code",
        "scope" to scopes.joinToString(" "), "state" to state, "force_verify" to "true",
        "code_challenge" to challenge(verifier), "code_challenge_method" to "S256",
    ))

    /** Null = unrelated or malformed request; never close the real login flow for one of these. */
    fun callback(method: String, host: String?, uri: URI): Result<String>? {
        val target = URI.create(TwitchOAuth.REDIRECT_URI)
        if (method != "GET" || !target.rawAuthority.equals(host, ignoreCase = true) ||
            uri.isAbsolute || uri.rawAuthority != null || uri.rawPath != target.rawPath || uri.rawFragment != null) return null
        val query = uri.rawQuery?.takeIf { it.length in 1..8192 } ?: return null
        fun decode(s: String) = URLDecoder.decode(s, Charsets.UTF_8)
        val fields = mutableMapOf<String, String>()
        try {
            for (field in query.split('&')) {
                if ('=' !in field) return null
                val key = decode(field.substringBefore('='))
                if (fields.put(key, decode(field.substringAfter('='))) != null) return null
            }
        } catch (_: IllegalArgumentException) { return null }
        val returned = fields["state"] ?: return null
        if (!MessageDigest.isEqual(state.toByteArray(), returned.toByteArray())) return null
        if ("error" in fields) {
            if ("code" in fields) return null
            return Result.failure(TwitchAuthException("Twitch sign-in was declined."))
        }
        val code = fields["code"]?.takeIf { it.length in 1..2048 && it.all { c -> c.code in 33..126 } } ?: return null
        return Result.success(code)
    }
}

/** The code the viewer confirms on twitch.tv. The secret half of the pair never leaves [TwitchOAuth]. */
internal class TwitchDevicePrompt(val userCode: String) {
    val url: URI = URI.create("https://www.twitch.tv/activate?public=true&device-code=$userCode")
}

/**
 * A sign-in made in the browser that ends on an address nothing answers, as ThystTV for Android offers too.
 * The address bar then holds the sign-in, and the viewer copies it into the app.
 */
internal class TwitchAddressPrompt(clientId: String, scopes: Set<String>) {
    private val state = TwitchPkce.nonce()
    internal val access = CompletableDeferred<String>()
    val url: URI = URI.create(OAUTH_HOST + "authorize?" + encodeForm("client_id" to clientId, "redirect_uri" to ADDRESS,
        "response_type" to "token", "scope" to scopes.joinToString(" "), "state" to state, "force_verify" to "true"))

    /** False when [text] is not the address this sign-in ended on. */
    fun paste(text: String): Boolean {
        val address = text.trim().takeIf { it.length <= 8192 } ?: return false
        if (!address.removePrefix("https://").startsWith("localhost")) return false
        val fields = address.substringAfter('#', address.substringAfter('?', "")).split('&')
            .associate { it.substringBefore('=') to it.substringAfter('=', "") }
        if (!MessageDigest.isEqual(state.toByteArray(), fields["state"].orEmpty().toByteArray())) return false
        if ("error" in fields) return access.completeExceptionally(TwitchAuthException("Twitch sign-in was declined."))
        val token = fields["access_token"]?.takeIf { it.length in 1..2048 && it.all { c -> c.isLetterOrDigit() && c.code < 128 } }
        return token != null && access.complete(token)
    }

    private companion object { const val ADDRESS = "https://localhost" }
}

/**
 * The Twitch app ThystTV for Android uses. Twitch renews its sign-ins only with a secret that can't ship in an app,
 * so a sign-in by code ends after about four hours. One made in the browser lasts much longer.
 */
internal const val THYSTTV_CLIENT_ID = "ilfexgv3nnljz3isbm257gzwrzr7bi"
internal const val CLIP_SCOPE = "clips:edit"
internal const val EMOTES_SCOPE = "user:read:emotes"

internal fun signInScopes(readChat: Boolean, writeChat: Boolean): Set<String> = buildSet {
    add("user:read:follows")
    if (readChat || writeChat) add("user:read:chat")
    if (writeChat) { add("user:write:chat"); add(EMOTES_SCOPE); add(CLIP_SCOPE) }
}

/**
 * Public-client PKCE: https://dev.twitch.tv/docs/authentication/getting-tokens-oauth/
 * The caller owns the coroutine; leaving the sign-in flow cancels it and closes the loopback socket.
 */
internal class TwitchOAuth(
    private val send: (endpoint: String, access: String?, form: String?) -> TwitchAuthReply = ::authHttp,
    private val browse: (URI) -> Unit = { Desktop.getDesktop().browse(it) },
    private val loginTimeoutMillis: Long = 300_000,
    private val clock: () -> Long = System::currentTimeMillis,
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    companion object {
        const val REDIRECT_URI = "http://localhost:37417/callback"
        private val clientIdPattern = Regex("[a-zA-Z0-9]{1,128}")
    }

    suspend fun signIn(clientId: String, readChat: Boolean = true, writeChat: Boolean = false): TwitchSession {
        val client = clientId.trim()
        if (!clientIdPattern.matches(client)) throw TwitchAuthException("Enter a public Twitch client ID.")
        val scopes = signInScopes(readChat, writeChat)
        val attempt = TwitchPkce()
        val code = withTimeoutOrNull(loginTimeoutMillis) { browserCode(attempt, client, scopes) }
            ?: throw TwitchAuthException("Twitch sign-in timed out. Please try again.")
        return exchange(client, scopes, null, encodeForm(
            "client_id" to client, "code" to code, "code_verifier" to attempt.verifier,
            "grant_type" to "authorization_code", "redirect_uri" to REDIRECT_URI,
        ))
    }

    /**
     * Sign in by confirming a short code on twitch.tv, which needs no redirect address:
     * https://dev.twitch.tv/docs/authentication/getting-tokens-oauth/#device-code-grant-flow
     */
    suspend fun deviceSignIn(clientId: String, scopes: Set<String>, show: (TwitchDevicePrompt) -> Unit): TwitchSession {
        if (!clientIdPattern.matches(clientId)) throw TwitchAuthException("Enter a public Twitch client ID.")
        val requested = scopes.joinToString(" ")
        val started = request("device", form = encodeForm("client_id" to clientId, "scopes" to requested))
        if (started.status != 200) throw TwitchAuthException("Twitch couldn’t start sign-in. Please try again later.")
        val json = started.parse()
        fun seconds(key: String, fallback: Long, range: LongRange) =
            ((json[key] as? JsonPrimitive)?.content?.toLongOrNull() ?: fallback).coerceIn(range)
        val device = json.string("device_code")
        val prompt = TwitchDevicePrompt(json.string("user_code").takeIf(Regex("[A-Za-z0-9-]{1,32}")::matches) ?: invalidSession())
        var interval = seconds("interval", 5, 5L..60L)
        var remaining = seconds("expires_in", 1_800, 60L..3_600L)
        show(prompt)
        // The same page can be opened again from the app, so a missing browser is not the end.
        try { runInterruptible(Dispatchers.IO) { browse(prompt.url) } }
        catch (e: CancellationException) { throw e } catch (_: Exception) {}
        val form = encodeForm("client_id" to clientId, "scopes" to requested, "device_code" to device,
            "grant_type" to "urn:ietf:params:oauth:grant-type:device_code")
        while (remaining > 0) {
            pause(interval * 1_000)
            remaining -= interval
            val reply = try { request("token", form = form) }
                catch (e: TwitchAuthException) { if (e.retryable) continue else throw e }
            if (reply.status == 200) return accept(reply, clientId, scopes, null)
            val reason = try { (Json.parseToJsonElement(reply.body.take(4096)) as? JsonObject)?.get("message") as? JsonPrimitive }
                catch (_: IllegalArgumentException) { null }?.content.orEmpty().replace(' ', '_')
            when (reason) {
                "authorization_pending" -> {}
                "slow_down" -> interval = (interval + 5).coerceAtMost(60)
                "access_denied" -> throw TwitchAuthException("Twitch sign-in was declined.")
                else -> break
            }
        }
        throw TwitchAuthException("The sign-in code expired. Please try again.")
    }

    /** Sign in through the browser, with the address it ends on pasted into [TwitchAddressPrompt.paste]. */
    suspend fun addressSignIn(clientId: String, scopes: Set<String>, show: (TwitchAddressPrompt) -> Unit): TwitchSession {
        if (!clientIdPattern.matches(clientId)) throw TwitchAuthException("Enter a public Twitch client ID.")
        val prompt = TwitchAddressPrompt(clientId, scopes)
        show(prompt)
        try { runInterruptible(Dispatchers.IO) { browse(prompt.url) } }
        catch (e: CancellationException) { throw e } catch (_: Exception) {}
        val access = prompt.access.await()
        return verified(request("validate", access), clientId, scopes, null, access, null)
    }

    private suspend fun browserCode(attempt: TwitchPkce, clientId: String, scopes: Set<String>) = withContext(Dispatchers.IO) {
        val port = URI.create(REDIRECT_URI).port
        val result = CompletableDeferred<Result<String>>()
        val server = try {
            HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 8)
        } catch (_: Exception) {
            throw TwitchAuthException("Can’t open localhost:$port. Close any other sign-in window and try again.")
        }
        val executor = Executors.newFixedThreadPool(2) { task ->
            Thread(task, "ThystTV sign-in").apply { isDaemon = true }
        }
        try {
            server.executor = executor
            server.createContext("/") { exchange ->
                exchange.use { request ->
                    val host = request.requestHeaders["Host"]?.singleOrNull()
                    val outcome = if (request.remoteAddress.address.isLoopbackAddress) {
                        attempt.callback(request.requestMethod, host, request.requestURI)
                    } else null
                    // No echo of the URL, state, codes or server-supplied error text.
                    try {
                        respond(request, outcome != null)
                    } finally {
                        if (outcome != null) result.complete(outcome)
                    }
                }
            }
            server.start()
            try {
                runInterruptible { browse(attempt.authorization(clientId, scopes)) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { throw TwitchAuthException("Couldn’t open your default browser. Check your browser settings.") }
            result.await().getOrThrow()
        } finally {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    private fun respond(request: HttpExchange, accepted: Boolean) {
        val text = if (accepted) "Response received. Return to ThystTV and close this tab."
            else "Not a valid ThystTV sign-in response."
        request.responseHeaders.apply {
            set("Content-Type", "text/plain; charset=utf-8")
            set("Cache-Control", "no-store")
            set("Referrer-Policy", "no-referrer")
            set("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'")
            set("X-Content-Type-Options", "nosniff")
            set("Connection", "close")
        }
        val bytes = text.toByteArray()
        request.sendResponseHeaders(if (accepted) 200 else 400, bytes.size.toLong())
        request.responseBody.use { it.write(bytes) }
    }

    /** Validate on login, hourly thereafter, and after API 401. Never refresh two copies of one grant at once. */
    suspend fun validate(session: TwitchSession): TwitchSession = session.grant.mutex.withLock {
        val grant = session.grant
        if (grant.signedOut) invalidSession()
        val current = grant.pending ?: grant.latest ?: session
        val response = request("validate", access = current.accessToken)
        val replacement = if (response.status == 401) {
            exchange(current.clientId, current.scopes, current.userId, encodeForm(
                "client_id" to current.clientId, "refresh_token" to (current.refreshToken ?: invalidSession()),
                "grant_type" to "refresh_token",
            )) { access, refresh ->
                grant.pending = TwitchSession(current.clientId, access, current.userId, current.login,
                    current.scopes, current.expiresAtMillis, refresh)
            }
        } else {
            verified(response, current.clientId, current.scopes, current.userId, current.accessToken, current.refreshToken)
        }
        replacement.grant = grant
        grant.pending = null
        grant.latest = replacement
        replacement
    }

    /** Drop local state even if the remote revoke fails. */
    suspend fun revoke(session: TwitchSession) = session.grant.mutex.withLock {
        val grant = session.grant
        if (grant.signedOut) return@withLock
        val current = grant.pending ?: grant.latest ?: session
        grant.signedOut = true
        grant.pending = null
        grant.latest = null
        val response = request("revoke", form = encodeForm("client_id" to current.clientId, "token" to current.accessToken))
        if (response.status != 200 && response.status != 400) throw TwitchAuthException("Twitch couldn’t confirm sign-out.")
    }

    private suspend fun exchange(
        clientId: String, scopes: Set<String>, expectedUser: String?, form: String,
        onRotated: (String, String) -> Unit = { _, _ -> },
    ): TwitchSession = accept(request("token", form = form), clientId, scopes, expectedUser, onRotated)

    private suspend fun accept(
        reply: TwitchAuthReply, clientId: String, scopes: Set<String>, expectedUser: String?,
        onRotated: (String, String) -> Unit = { _, _ -> },
    ): TwitchSession {
        val json = reply.parse()
        if (!json.string("token_type").equals("bearer", ignoreCase = true)) invalidSession()
        val access = json.string("access_token")
        // Without one the sign-in simply ends when it expires. A renewal must return a new one.
        val refresh = if (expectedUser == null && json["refresh_token"] == null) null else json.string("refresh_token")
        if (refresh != null) onRotated(access, refresh)
        return verified(request("validate", access), clientId, scopes, expectedUser, access, refresh)
    }

    private fun verified(
        response: TwitchAuthReply, clientId: String, scopes: Set<String>, expectedUser: String?, access: String, refresh: String?,
    ): TwitchSession {
        val json = response.parse()
        val userId = json.string("user_id")
        val login = json.string("login")
        val granted = (json["scopes"] as? JsonArray)?.map { (it as? JsonPrimitive)?.content ?: invalidSession() }
            ?: invalidSession()
        val lifetime = (json["expires_in"] as? JsonPrimitive)?.content?.toLongOrNull()?.takeIf { it in 1..315_360_000L }
            ?: invalidSession()
        if (json.string("client_id") != clientId || (expectedUser != null && userId != expectedUser) ||
            !Regex("[0-9]{1,32}").matches(userId) || !Regex("[A-Za-z0-9_]{1,25}").matches(login) ||
            !granted.containsAll(scopes)) invalidSession()
        // Never implicitly activate a scope not requested this time, e.g. a previous write grant.
        return TwitchSession(clientId, access, userId, login, scopes, clock() + lifetime * 1000, refresh)
    }

    private suspend fun request(endpoint: String, access: String? = null, form: String? = null): TwitchAuthReply {
        val response = try {
            runInterruptible(Dispatchers.IO) { send(endpoint, access, form) }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { throw TwitchAuthException(CONNECTION_ERROR, retryable = true) }
        if (response.status == 429 || response.status >= 500) throw TwitchAuthException("Twitch sign-in is busy. Please try again later.", retryable = true)
        return response
    }

    private fun TwitchAuthReply.parse(): JsonObject {
        if (status != 200 || body.length !in 2..65536) invalidSession()
        return try { Json.parseToJsonElement(body).jsonObject } catch (_: Exception) { invalidSession() }
    }

    private fun JsonObject.string(key: String) =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { it.length in 1..8192 && it.all { c -> c.code in 33..126 } } ?: invalidSession()
}
