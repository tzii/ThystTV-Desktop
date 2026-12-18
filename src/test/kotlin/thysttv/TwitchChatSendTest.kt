package thysttv

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class TwitchChatSendTest {
    private fun session(
        scopes: Set<String> = setOf("user:read:chat", CHAT_WRITE_SCOPE),
        expires: Long = Long.MAX_VALUE,
        access: String = "placeholder-token",
    ) = TwitchSession("public-id", access, "903", "reader", scopes, expires)

    private val posted = """{"data":[{"message_id":"chat-id","is_sent":true,"drop_reason":null}]}"""

    @Test fun requiresWriteScopeValidRoomAndSameLiveGrantBeforePosting() = runBlocking {
        var requests = 0
        val wire = ChatSendTransport { _, _ -> requests++; ChatSendReply(200, posted) }
        assertIs<ChatSendResult.Rejected>(sendTwitchChatMessage(session(setOf("user:read:chat")), "52", "hello", wire))
        assertIs<ChatSendResult.Rejected>(sendTwitchChatMessage(session(expires = 0), "52", "hello", wire))
        assertIs<ChatSendResult.Rejected>(sendTwitchChatMessage(session(), "not-a-room", "hello", wire))
        val signedOut = session().also { it.grant.signedOut = true }
        assertIs<ChatSendResult.Rejected>(sendTwitchChatMessage(signedOut, "52", "hello", wire))
        val pending = session().also { it.grant.pending = session(access = "not-validated") }
        assertIs<ChatSendResult.Rejected>(sendTwitchChatMessage(pending, "52", "hello", wire))
        assertEquals(0, requests)
    }

    @Test fun rejectsOversizeBlankSlashCommandsAndNewlinesWithoutARequest() = runBlocking {
        val wire = ChatSendTransport { _, _ -> fail("A rejected draft must not post") }
        listOf("", " ", "👋".repeat(251), "a".repeat(501), "line1\nline2", "hello\n", "   /ban someone",
            "x\u2029y", "x\u0000y").forEach { draft ->
            assertIs<ChatSendResult.Rejected>(sendTwitchChatMessage(session(), "52", draft, wire))
        }
    }

    @Test fun singlePostUsesCurrentUserTokenAndDocumentedBodyOnly() = runBlocking {
        val old = session()
        val current = session(access = "rotated")
        old.grant.latest = current
        var requests = 0
        val wire = ChatSendTransport { credential, body ->
            requests++
            assertSame(current, credential)
            val payload = Json.parseToJsonElement(body).jsonObject
            assertEquals(
                mapOf("broadcaster_id" to "52", "sender_id" to "903", "message" to "hello \"👋\""),
                payload.mapValues { it.value.jsonPrimitive.content },
            )
            assertFalse(body.contains("rotated"))
            ChatSendReply(200, posted)
        }
        assertEquals(ChatSendResult.Sent, sendTwitchChatMessage(old, "52", "  hello \"👋\"  ", wire))
        assertEquals(1, requests)
    }

    @Test fun rateLimitNetworkAndExpiredTokenNeverTriggerAnAutomaticRetry() = runBlocking {
        var requests = 0
        val lost = ChatSendTransport { _, _ -> requests++; throw IOException("fake-sensitive-host") }
        val uncertain = assertIs<ChatSendResult.AwaitingConfirmation>(
            sendTwitchChatMessage(session(), "52", "hi", lost)
        )
        assertFalse(uncertain.text.contains("fake-sensitive-host"))
        assertEquals(1, requests)
        for (code in listOf(401, 403, 429, 500)) {
            val previous = requests
            val reply = sendTwitchChatMessage(session(), "52", "hi",
                ChatSendTransport { _, _ -> requests++; ChatSendReply(code, "ignore this sensitive error body") })
            if (code == 500) assertIs<ChatSendResult.AwaitingConfirmation>(reply)
            else assertIs<ChatSendResult.Rejected>(reply)
            assertFalse(reply.toString().contains("sensitive"))
            assertEquals(previous + 1, requests)
        }
    }

    @Test fun explicitDropReasonHttp200IsNotSuccessAndAutomodIsNotARetry() {
        val slow = decodeChatSendReply(200, """{"data":[{"is_sent":false,"drop_reason":{
            "code":"slow_mode","message":"untrusted reply text"}}]}""")
        assertContains(assertIs<ChatSendResult.Rejected>(slow).text, "Slow mode")
        assertIs<ChatSendResult.AwaitingConfirmation>(decodeChatSendReply(200,
            """{"data":[{"is_sent":false,"drop_reason":{"code":"automod_held"}}]}"""))
        for (malformed in listOf("", "[]", "{}", """{"data":[{"is_sent":"true"}]}""", "x".repeat(16385))) {
            assertIs<ChatSendResult.AwaitingConfirmation>(decodeChatSendReply(200, malformed))
        }
    }

    @Test fun cancellationNeverReplaysAndReleasesGrantLock() = runBlocking {
        val active = session()
        val posted = CompletableDeferred<Unit>()
        var attempts = 0
        val job = launch {
            sendTwitchChatMessage(active, "52", "hi", ChatSendTransport { _, _ ->
                attempts++
                posted.complete(Unit)
                awaitCancellation()
            })
        }
        withTimeout(1_000) { posted.await() }
        job.cancelAndJoin()
        assertFalse(active.grant.mutex.isLocked)
        assertEquals(1, attempts)
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun nativeComposerRendersWithFixedRoomAndOfflineFixture() {
        val scene = ImageComposeScene(352, 490)
        try {
            scene.setContent {
                TwitchChatContent(TwitchChatState("Fixture chat", online = true), "thysttv_test", {}, {},
                    composer = {
                        TwitchChatComposer("reader", connected = true, post = { fail("No real post in render test") })
                    })
            }
            scene.render().use { rendered ->
                requireNotNull(rendered.encodeToData()).use { encoded ->
                    val bytes = encoded.bytes
                    assertTrue(bytes.size > 2000, "Expected native panel and composer")
                    System.getenv("THYSTTV_SCREENSHOT_DIR")?.let { directory ->
                        Files.write(Files.createDirectories(Path.of(directory))
                            .resolve("ThystTV-Desktop-chat-composer.png"), bytes)
                    }
                }
            }
        } finally { scene.close() }
    }
}
