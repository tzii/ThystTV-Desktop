package thysttv

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TwitchOAuthTest {
    private val sessionScopes = setOf("user:read:follows", "user:read:chat")
    private fun session() = TwitchSession("desktop", "privateAccess", "23", "tester", sessionScopes, 3_600_000, "r+/&=%")
    private fun valid(id: String = "23", clientId: String = "desktop", includeChat: Boolean = true) = TwitchAuthReply(200,
        """{"client_id":"$clientId","login":"tester","user_id":"$id","scopes":["user:read:follows"${if (includeChat) ""","user:read:chat"""" else ""},"user:write:chat"],"expires_in":3600}""")
    private val issued = TwitchAuthReply(200,
        """{"access_token":"newPrivateAccess","refresh_token":"rotatedToken","expires_in":3600,"token_type":"bearer"}""")

    private fun fields(query: String) = query.split('&').associate {
        it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8)
    }

    /** Exercise the real loopback socket with no desktop browser or connection to Twitch. */
    private fun redirect(query: String): Int {
        val conn = URI.create(TwitchOAuth.REDIRECT_URI + "?" + query)
            .toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
        conn.connectTimeout = 2_000
        conn.readTimeout = 2_000
        conn.instanceFollowRedirects = false
        return try {
            val status = conn.responseCode
            val body = (if (status in 200..299) conn.inputStream else conn.errorStream).bufferedReader().use { it.readText() }
            assertEquals("no-store", conn.getHeaderField("Cache-Control"))
            assertEquals("no-referrer", conn.getHeaderField("Referrer-Policy"))
            assertFalse(body.contains("privateCode"))
            status
        } finally { conn.disconnect() }
    }

    @Test fun challengeMatchesRfc7636AndEachAttemptIsFresh() {
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            TwitchPkce.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))
        val one = TwitchPkce()
        val two = TwitchPkce()
        assertTrue(one.verifier.matches(Regex("[a-zA-Z0-9_-]{43}")))
        val url = one.authorization("desktop", sessionScopes)
        assertEquals("https://id.twitch.tv/oauth2/authorize", url.toASCIIString().substringBefore('?'))
        val q = fields(url.rawQuery)
        assertEquals("true", q["force_verify"])
        assertEquals("code", q["response_type"])
        assertEquals("S256", q["code_challenge_method"])
        assertEquals(TwitchPkce.challenge(one.verifier), q["code_challenge"])
        assertFalse(url.toString().contains(one.verifier))
        assertTrue(one.verifier != two.verifier)
        assertTrue(q["state"] != fields(two.authorization("desktop", sessionScopes).rawQuery)["state"])
    }

    @Test fun invalidRequestsAreIgnoredWithoutCancellingRealAttempt() {
        val attempt = TwitchPkce()
        val state = fields(attempt.authorization("desktop", sessionScopes).rawQuery).getValue("state")
        val host = URI.create(TwitchOAuth.REDIRECT_URI).authority
        val good = "/callback?state=$state&code=ok"
        val invalid = listOf("/other?state=$state&code=ok", "//host$good", "https://evil.example$good",
            "/call%62ack?state=$state&code=ok", "/callback?code=ok", "/callback?state=bad&error=declined",
            "/callback?state=$state&code=", "/callback?state=$state&code=ok%0D%0A", "$good&error=no",
            "$good&state=bad", "$good&%63ode=another", "$good#fragment", good + "x".repeat(9000))
        invalid.forEach { assertNull(attempt.callback("GET", host, URI.create(it))) }
        assertNull(attempt.callback("POST", host, URI.create(good)))
        assertNull(attempt.callback("GET", "untrusted.test", URI.create(good)))
        assertTrue(attempt.callback("GET", host, URI.create("/callback?state=$state&error=denied"))!!.isFailure)
        assertEquals("ok", attempt.callback("GET", host, URI.create(good))!!.getOrThrow())
    }

    @Test fun browserLoginCompletesOnRealLoopbackWithFakeTokenAndValidation() = runBlocking {
        var challenge = ""
        val requests = mutableListOf<String>()
        val auth = TwitchOAuth(browse = { uri ->
            val q = fields(uri.rawQuery)
            assertEquals(TwitchOAuth.REDIRECT_URI, q["redirect_uri"])
            assertEquals(sessionScopes.joinToString(" "), q["scope"])
            challenge = q.getValue("code_challenge")
            assertEquals(400, redirect("state=wrong&code=privateCode"))
            assertEquals(200, redirect("state=${q["state"]}&code=privateCode%2B%2F"))
        }, send = { endpoint, access, form ->
            requests += endpoint
            when (endpoint) {
                "token" -> {
                    assertNull(access)
                    val f = fields(assertNotNull(form))
                    assertEquals(setOf("client_id", "code", "code_verifier", "grant_type", "redirect_uri"), f.keys)
                    assertEquals("privateCode+/", f["code"])
                    assertEquals("desktop", f["client_id"])
                    assertEquals("authorization_code", f["grant_type"])
                    assertEquals(TwitchOAuth.REDIRECT_URI, f["redirect_uri"])
                    assertEquals(challenge, TwitchPkce.challenge(f.getValue("code_verifier")))
                    issued
                }
                "validate" -> {
                    assertEquals("newPrivateAccess", access)
                    assertNull(form)
                    valid()
                }
                else -> error("Unexpected endpoint")
            }
        }, clock = { 10_000L })
        val result = auth.signIn(" desktop ")
        assertEquals(listOf("token", "validate"), requests)
        assertEquals("tester", result.login)
        assertEquals("23", result.userId)
        assertEquals(3_610_000L, result.expiresAtMillis)
        assertEquals(sessionScopes, result.scopes)
        assertFalse(result.toString().contains(result.accessToken))
        assertFalse(result.toString().contains(result.refreshToken!!))
    }

    @Test fun cancellationTimeoutDenialAndRetryReleaseThePort() = runBlocking {
        val opened = CompletableDeferred<Unit>()
        val auth = TwitchOAuth(send = { _, _, _ -> error("Did not expect HTTP") }, browse = { opened.complete(Unit) })
        val waiting = launch { auth.signIn("desktop") }
        withTimeout(5_000) { opened.await() }
        waiting.cancelAndJoin()
        val timeout = TwitchOAuth(browse = {}, loginTimeoutMillis = 100)
        assertTrue(assertFailsWith<TwitchAuthException> { timeout.signIn("desktop") }.message!!.contains("timed out"))
        val denied = TwitchOAuth(browse = { uri ->
            val q = fields(uri.rawQuery)
            assertEquals("user:read:follows", q["scope"])
            assertEquals(200, redirect("state=${q["state"]}&error=access_denied&error_description=privateCode"))
        })
        assertTrue(assertFailsWith<TwitchAuthException> { denied.signIn("desktop", readChat = false) }.message!!.contains("declined"))
        val write = TwitchOAuth(browse = { uri ->
            val q = fields(uri.rawQuery)
            assertEquals("user:read:follows user:read:chat user:write:chat user:read:emotes clips:edit", q["scope"])
            throw IOException("privateCode")
        })
        val failure = assertFailsWith<TwitchAuthException> { write.signIn("desktop", writeChat = true) }
        assertFalse(failure.message!!.contains("privateCode"))
        assertNull(failure.cause)
    }

    @Test fun invalidClientIdDoesNotOpenAnyBrowser() = runBlocking {
        val auth = TwitchOAuth(browse = { throw AssertionError("Unexpected browser") })
        listOf("", "a/b", "client&state=z", "too long", "a".repeat(129)).forEach {
            assertFailsWith<TwitchAuthException> { auth.signIn(it) }
        }
    }

    @Test fun deviceCodeSignInWaitsForApprovalWithoutShowingTheSecretCode() = runBlocking {
        val replies = ArrayDeque(listOf(
            TwitchAuthReply(200, """{"device_code":"secretDevice","expires_in":1800,"interval":5,"user_code":"ABCDEFGH","verification_uri":"https://evil.example"}"""),
            TwitchAuthReply(400, """{"status":400,"message":"authorization_pending"}"""),
            TwitchAuthReply(503, ""),
            TwitchAuthReply(400, """{"status":400,"message":"slow_down"}"""),
            issued, valid()))
        val waits = mutableListOf<Long>()
        val opened = mutableListOf<URI>()
        var shown: TwitchDevicePrompt? = null
        val auth = TwitchOAuth(send = { endpoint, _, form ->
            if (endpoint == "token") assertEquals(mapOf("client_id" to "desktop", "scopes" to sessionScopes.joinToString(" "),
                "device_code" to "secretDevice", "grant_type" to "urn:ietf:params:oauth:grant-type:device_code"), fields(form!!))
            replies.removeFirst()
        }, browse = { opened += it }, pause = { waits += it })
        val result = auth.deviceSignIn("desktop", sessionScopes) { shown = it }
        assertEquals("newPrivateAccess", result.accessToken)
        assertEquals("rotatedToken", result.refreshToken)
        assertEquals(listOf(5_000L, 5_000L, 5_000L, 10_000L), waits)
        assertEquals("ABCDEFGH", shown?.userCode)
        assertEquals(listOf(URI("https://www.twitch.tv/activate?public=true&device-code=ABCDEFGH")), opened)
    }

    @Test fun deviceCodeSignInStopsWhenDeclinedExpiredOrMalformed() = runBlocking {
        val code = """{"device_code":"secretDevice","expires_in":60,"interval":30,"user_code":"ABCD-1234"}"""
        suspend fun fails(vararg replies: TwitchAuthReply): String {
            val queue = ArrayDeque(replies.toList())
            val auth = TwitchOAuth(send = { _, _, _ -> if (queue.size > 1) queue.removeFirst() else queue.first() },
                browse = { throw IOException("no browser") }, pause = {})
            return assertFailsWith<TwitchAuthException> { auth.deviceSignIn("desktop", sessionScopes) {} }.message!!
        }
        val pending = TwitchAuthReply(400, """{"message":"authorization_pending"}""")
        assertTrue(fails(TwitchAuthReply(200, code), pending).contains("expired"))
        assertTrue(fails(TwitchAuthReply(200, code), TwitchAuthReply(400, """{"message":"access_denied"}""")).contains("declined"))
        assertTrue(fails(TwitchAuthReply(200, code), TwitchAuthReply(400, """{"message":"invalid device code"}""")).contains("expired"))
        assertTrue(fails(TwitchAuthReply(400, "{}")).contains("couldn’t start"))
        assertFalse(fails(TwitchAuthReply(200, code.replace("ABCD-1234", "<b>"))).contains("<b>"))
    }

    @Test fun signsInWithTheAddressTheBrowserEndsOn() = runBlocking {
        suspend fun attempt(use: (TwitchAddressPrompt, String) -> Unit): TwitchSession {
            val opened = mutableListOf<URI>()
            lateinit var prompt: TwitchAddressPrompt
            val auth = TwitchOAuth(send = { endpoint, access, _ ->
                assertEquals("validate" to "newPrivateAccess", endpoint to access)
                valid()
            }, browse = {
                opened += it
                use(prompt, fields(it.rawQuery).getValue("state"))
            })
            val result = auth.addressSignIn("desktop", sessionScopes) { prompt = it }
            val asked = fields(opened.single().rawQuery)
            assertEquals(listOf("desktop", "https://localhost", "token", sessionScopes.joinToString(" ")),
                listOf("client_id", "redirect_uri", "response_type", "scope").map(asked::get))
            return result
        }
        val session = attempt { prompt, state ->
            listOf("", "https://localhost/", "https://localhost/#access_token=newPrivateAccess&state=other",
                "https://localhost/#access_token=newPrivateAccess", "https://localhost/#access_token=a%20b&state=$state",
                "https://example.com/#access_token=newPrivateAccess&state=$state", "x".repeat(9000)).forEach {
                assertFalse(prompt.paste(it), it.take(80))
            }
            assertTrue(prompt.paste("  https://localhost/#access_token=newPrivateAccess&scope=user%3Aread%3Afollows&state=$state&token_type=bearer\n"))
        }
        assertEquals("newPrivateAccess", session.accessToken)
        assertNull(session.refreshToken)
        // Some browsers leave the scheme out when copying.
        assertEquals("23", attempt { prompt, state -> assertTrue(prompt.paste("localhost/#access_token=newPrivateAccess&state=$state")) }.userId)
        val declined = assertFailsWith<TwitchAuthException> {
            attempt { prompt, state -> assertTrue(prompt.paste("https://localhost/?error=access_denied&state=$state")) }
        }
        assertTrue(declined.message!!.contains("declined"))
    }

    @Test fun validatesIdentityScopeAndServerErrorsWithoutLeakingBody() = runBlocking {
        val invalid = listOf(valid(id = "24"), valid(clientId = "other"), valid(includeChat = false),
            TwitchAuthReply(200, "{}"), TwitchAuthReply(200, "privateAccess"), TwitchAuthReply(400, "privateAccess"),
            TwitchAuthReply(302, "privateAccess"))
        for (reply in invalid) {
            val auth = TwitchOAuth(send = { _, _, _ -> reply })
            val error = assertFailsWith<TwitchAuthException> { auth.validate(session()) }
            assertFalse(error.retryable)
            assertFalse(error.message!!.contains("privateAccess"))
            assertNull(error.cause)
        }
        val auth = TwitchOAuth(send = { _, _, _ -> throw IOException("privateAccess") })
        val error = assertFailsWith<TwitchAuthException> { auth.validate(session()) }
        assertTrue(error.retryable)
        assertNull(error.cause)
        assertFalse(error.message!!.contains("privateAccess"))
    }

    @Test fun concurrent401RotatesRefreshExactlyOnceAndRevocationUsesLatest() = runBlocking {
        val s = session()
        val refreshes = AtomicInteger()
        val revokes = AtomicInteger()
        val auth = TwitchOAuth(send = { endpoint, access, form ->
            when (endpoint) {
                "validate" -> if (access == s.accessToken) TwitchAuthReply(401, "{}") else valid()
                "token" -> {
                    assertEquals(mapOf("client_id" to "desktop", "refresh_token" to "r+/&=%",
                        "grant_type" to "refresh_token"), fields(form!!))
                    refreshes.incrementAndGet()
                    issued
                }
                "revoke" -> {
                    assertEquals(mapOf("client_id" to "desktop", "token" to "newPrivateAccess"), fields(form!!))
                    revokes.incrementAndGet()
                    TwitchAuthReply(200, "")
                }
                else -> error("Unexpected endpoint")
            }
        })
        val next = List(3) { async { auth.validate(s) } }.awaitAll()
        assertTrue(next.all { it.accessToken == "newPrivateAccess" && it.refreshToken == "rotatedToken" })
        assertEquals(1, refreshes.get())
        auth.revoke(s)
        auth.revoke(next.first())
        assertEquals(1, revokes.get())
        assertFailsWith<TwitchAuthException> { auth.validate(next.last()) }
        Unit
    }

    @Test fun transientValidationFailureAfterRotationDoesNotReuseSpentToken() = runBlocking {
        val calls = mutableListOf<String>()
        val auth = TwitchOAuth(send = { endpoint, _, _ ->
            calls += endpoint
            when (calls.size) {
                1 -> TwitchAuthReply(401, "")
                2 -> issued
                3 -> TwitchAuthReply(503, "")
                else -> valid()
            }
        })
        val s = session()
        val kept = mutableListOf<String?>()
        s.grant.onRenewed = { kept += it.refreshToken }
        assertTrue(assertFailsWith<TwitchAuthException> { auth.validate(s) }.retryable)
        assertEquals(listOf<String?>("rotatedToken"), kept, "Saved before the check that failed")
        assertEquals("rotatedToken", auth.validate(s).refreshToken)
        assertEquals(listOf("validate", "token", "validate", "validate"), calls)
    }

    @Test fun refreshCannotChangeAccountOrLoopOnRejection() = runBlocking {
        for (refreshed in listOf(issued, TwitchAuthReply(400, "invalid refresh"))) {
            var requests = 0
            val auth = TwitchOAuth(send = { _, _, _ ->
                when (++requests) {
                    1 -> TwitchAuthReply(401, "")
                    2 -> refreshed
                    else -> valid(id = "999")
                }
            })
            assertFalse(assertFailsWith<TwitchAuthException> { auth.validate(session()) }.retryable)
            assertEquals(if (refreshed === issued) 3 else 2, requests)
        }
    }
}
