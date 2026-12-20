package thysttv

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.awt.Canvas
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class TwitchEmbedHostTest {
    private val video = HelixItem(
        HelixKind.VIDEO, "300", "Fixture VoD", broadcasterId = "44",
        login = "tester", url = "https://evil.invalid/?token=test-secret",
    )
    private val target = assertNotNull(TwitchEmbedTarget.from(video))
    private val path = Path.of("/fixture/app/player-host/ThystTV.PlayerHost.exe")

    private class Child(override val output: InputStream, private val closeWriter: () -> Unit = {}) : EmbedProcess {
        override val input = ByteArrayOutputStream()
        val finished = AtomicInteger()
        override fun finish() {
            finished.incrementAndGet()
            closeWriter()
            output.close()
        }
        companion object {
            fun frames(vararg lines: String) = Child(ByteArrayInputStream(lines.joinToString("\r\n", postfix = "\r\n").toByteArray()))
        }
    }

    private fun bridge(child: Child, timeout: Long = 1_000) = TwitchEmbedHost(
        locate = { path }, start = { exe, parent ->
            assertEquals(path, exe)
            assertEquals("0", parent)
            child
        }, startupTimeoutMs = timeout, busyTimeoutMs = 300,
    )

    @Test fun targetNeverTrustsRemoteUrlAndEncodesOnlyIds() {
        assertEquals("https://www.twitch.tv/videos/300", target.url)
        assertFalse(twitchEmbedRequest(target, Long.MAX_VALUE).contains("test-secret"))
        assertTrue(twitchEmbedRequest(target, Long.MAX_VALUE).contains("\"resumeMs\":$TWITCH_MAX_RESUME_MS"))
        assertNull(TwitchEmbedTarget.from(video.copy(id = "300%26payload")))
        assertNull(TwitchEmbedTarget.from(video.copy(kind = HelixKind.GAME)))
        assertNull(TwitchEmbedTarget.from(video.copy(kind = HelixKind.STREAM, login = "redirect")))
        val live = assertNotNull(TwitchEmbedTarget.from(video.copy(kind = HelixKind.CHANNEL, login = "StraSSe")))
        assertEquals("strasse", live.id)
        assertEquals("https://www.twitch.tv/strasse", live.url)
        assertEquals("""{"command":"play","kind":"channel","id":"strasse","resumeMs":0}""", twitchEmbedRequest(live, 9999L))
        val clip = assertNotNull(TwitchEmbedTarget.from(video.copy(kind = HelixKind.CLIP, id = "Great_Clip-1")))
        assertEquals("https://clips.twitch.tv/Great_Clip-1", clip.url)
    }

    @Test fun processReadsBoundedFramesAndUsesExactCommand() = runBlocking {
        val child = Child.frames("""{"event":"ready"}""", """{"event":"playing"}""",
            """{"event":"position","positionMs":4221,"durationMs":9400}""",
            """{"event":"paused"}""", """{"event":"ended"}""", """{"event":"closed"}""")
        val host = bridge(child)
        assertTrue(host.available())
        assertEquals(listOf(TwitchEmbedEvent.Ready, TwitchEmbedEvent.Playing,
            TwitchEmbedEvent.Position(4221L, 9400L), TwitchEmbedEvent.Paused, TwitchEmbedEvent.Ended,
            TwitchEmbedEvent.Closed), host.launch(target, 3500).toList())
        assertEquals("""{"command":"play","kind":"video","id":"300","resumeMs":3500}""" + "\n", child.input.toString(Charsets.UTF_8))
        assertEquals(1, child.finished.get())
    }

    @Test fun firstPartyVodPageSendsBoundedStartAndAcceptsNoPlayerEvents() = runBlocking {
        val page = Child.frames("""{"event":"ready"}""", """{"event":"closed"}""")
        assertEquals(listOf(TwitchEmbedEvent.Ready, TwitchEmbedEvent.Closed),
            bridge(page).launch(target, 1000, fullVodPage = true).toList())
        assertEquals("""{"command":"watch-page","kind":"video","id":"300","resumeMs":1000}""" + "\n", page.input.toString(Charsets.UTF_8))
        val bogus = Child.frames("""{"event":"ready"}""", """{"event":"position","positionMs":4221}""")
        assertEquals("malformed-ipc", assertIs<TwitchEmbedEvent.Failure>(
            bridge(bogus).launch(target, fullVodPage = true).toList().last()).code)
        val unused = Child.frames()
        val live = assertNotNull(TwitchEmbedTarget.from(video.copy(kind = HelixKind.CHANNEL)))
        assertEquals("invalid-request", assertIs<TwitchEmbedEvent.Failure>(
            bridge(unused).launch(live, fullVodPage = true).toList().single()).code)
        assertEquals("invalid-request", assertIs<TwitchEmbedEvent.Failure>(
            bridge(unused).launch(target, parent = Canvas(), fullVodPage = true).toList().single()).code)
        assertEquals(0, unused.finished.get())
    }

    @Test fun chatPageOpensForChannelsOnlyAndAcceptsNoPlayerEvents() = runBlocking {
        val live = assertNotNull(TwitchEmbedTarget.from(video.copy(kind = HelixKind.CHANNEL)))
        val page = Child.frames("""{"event":"ready"}""", """{"event":"closed"}""")
        assertEquals(listOf(TwitchEmbedEvent.Ready, TwitchEmbedEvent.Closed), bridge(page).launch(live, chat = true).toList())
        val sent = page.input.toString(Charsets.UTF_8)
        assertTrue(""""command":"chat","kind":"channel","id":"tester"""" in sent, sent)
        val bogus = Child.frames("""{"event":"ready"}""", """{"event":"playing"}""")
        assertEquals("malformed-ipc", assertIs<TwitchEmbedEvent.Failure>(bridge(bogus).launch(live, chat = true).toList().last()).code)
        val unused = Child.frames()
        for (refused in listOf(bridge(unused).launch(target, chat = true), bridge(unused).launch(live, parent = Canvas(), chat = true),
            bridge(unused).launch(live, chat = true, fullVodPage = true))) {
            assertEquals("invalid-request", assertIs<TwitchEmbedEvent.Failure>(refused.toList().single()).code)
        }
        assertEquals(0, unused.finished.get())
    }

    @Test fun chatFallsBackToTheBrowserAndForgetsItsSignIn() = runBlocking {
        val profile = Files.createTempDirectory("twitch-chat").resolve("twitch-browser")
        val opened = mutableListOf<String>()
        fun page(child: Child) = TwitchChatPage(this, bridge(child), profile, browser = { opened += it.toString() })
        suspend fun settle() = coroutineContext.job.children.forEach { it.join() }

        page(Child.frames("""{"event":"error","code":"runtime-missing"}""")).show("tester"); settle()
        assertEquals(listOf("https://www.twitch.tv/popout/tester/chat"), opened)
        // Once the window was there, a later problem must not open a second chat.
        val shown = page(Child.frames("""{"event":"ready"}""", """{"event":"error","code":"browser-process"}"""))
        shown.show("tester"); settle()
        shown.show("not a login"); settle()
        assertEquals(1, opened.size)

        assertFalse(shown.kept())
        Files.createDirectories(profile.resolve("EBWebView/Default"))
        Files.writeString(profile.resolve("EBWebView/Default/Cookies"), "x")
        assertTrue(shown.kept())
        assertTrue(shown.forget().await())
        assertFalse(Files.exists(profile))
        assertTrue(Files.exists(profile.parent))
        Files.delete(profile.parent)
    }

    /** Clicking quickly must never have two windows use the sign-in at once, or one while it is being deleted. */
    @Test fun chatWindowsAndForgettingWaitForEachOther() = runBlocking<Unit> {
        val profile = Files.createTempDirectory("twitch-chat").resolve("twitch-browser")
        val open = AtomicInteger()
        val signedInAtStart = mutableListOf<Boolean>()
        val ready = Channel<Unit>(Channel.UNLIMITED)
        val host = TwitchEmbedHost(locate = { path }, start = { _, _ ->
            assertEquals(1, open.incrementAndGet(), "One window at a time")
            signedInAtStart += Files.exists(profile)
            Files.writeString(Files.createDirectories(profile).resolve("Cookies"), "x")
            val writer = PipedOutputStream()
            val child = Child(PipedInputStream(writer)) {
                Thread.sleep(150) // The browser takes a moment to close, and writes to its files until then.
                Files.writeString(profile.resolve("Cookies"), "y")
                open.decrementAndGet()
                writer.close()
            }
            writer.write("{\"event\":\"ready\"}\n".toByteArray())
            writer.flush()
            ready.trySend(Unit)
            child
        })
        var recordingClosed = 0
        val page = TwitchChatPage(this, host, profile, { recordingClosed++ }, browser = { fail("The browser wasn't needed") })
        withTimeout(10_000) {
            page.show("one")
            ready.receive()
            page.show("two")
            page.show("three")
            val forgotten = page.forget()
            page.show("four")
            ready.receive()
            forgotten.join()
            assertEquals(listOf(false, false), signedInAtStart, "Only the first and the last window opened, the last one signed out")
            assertEquals(1, recordingClosed)
            assertTrue(page.forget().await())
        }
        assertEquals(0, open.get())
        assertFalse(Files.exists(profile))
        Files.delete(profile.parent)
    }

    @Test fun startupFailureAndUntrustedErrorAreRedacted() = runBlocking {
        val child = Child.frames("""{"event":"error","code":"runtime-missing","message":"secret"}""")
        val unavailable = assertIs<TwitchEmbedEvent.Failure>(bridge(child).launch(target).toList().single())
        assertEquals("runtime-missing", unavailable.code)
        assertFalse(unavailable.toString().contains("secret"))
        assertEquals(1, child.finished.get())
        val arbitrary = assertIs<TwitchEmbedEvent.Failure>(parseEmbedEvent(
            """{"event":"error","code":"C:\\unsafe\\local-secret.exe","message":"raw-secret"}"""))
        assertEquals("host-failed", arbitrary.code)
        assertFalse(arbitrary.toString().contains("secret"))
        val eof = Child.frames("""{"event":"ready"}""")
        assertEquals("disconnected", assertIs<TwitchEmbedEvent.Failure>(bridge(eof).launch(target).toList().last()).code)
    }

    @Test fun oversizedBadUtf8AndWithoutReadyAreRejected() = runBlocking {
        val malformed = listOf(
            Child.frames(" ".repeat(4097)),
            Child(ByteArrayInputStream(byteArrayOf(0xc0.toByte(), 0xaf.toByte(), 10))),
            Child(ByteArrayInputStream("""{"event":"ready"}""".toByteArray())),
            Child.frames("""{"event":"position","positionMs":123}"""),
            Child.frames("""{"event":"frame-loaded"}"""),
        )
        for (child in malformed) {
            assertEquals("malformed-ipc",
                assertIs<TwitchEmbedEvent.Failure>(bridge(child).launch(target).toList().single()).code)
            assertEquals(1, child.finished.get())
        }
        assertEquals("malformed-ipc", assertIs<TwitchEmbedEvent.Failure>(
            parseEmbedEvent("""{"event":"position","positionMs":"123"}""")).code)
        assertEquals("malformed-ipc", assertIs<TwitchEmbedEvent.Failure>(
            parseEmbedEvent("""{"event":"position","positionMs":-12}""")).code)
    }

    @Test fun unavailableHostAndInvalidParentNeverSpawn() = runBlocking {
        val noHost = TwitchEmbedHost(locate = { null }, start = { _, _ -> error("Must not launch") })
        assertFalse(noHost.available())
        assertEquals("native-unavailable", assertIs<TwitchEmbedEvent.Failure>(noHost.launch(target).first()).code)
        val invalid = TwitchEmbedHost(locate = { path }, start = { _, _ -> error("Must not launch") },
            parentHandle = { "12 & unsafe" })
        assertEquals("invalid-parent", assertIs<TwitchEmbedEvent.Failure>(invalid.launch(target, parent = Canvas()).first()).code)
        val fake = Child.frames("""{"event":"ready"}""", """{"event":"closed"}""")
        val native = TwitchEmbedHost(locate = { path }, start = { _, handle ->
            assertEquals("9827", handle)
            fake
        }, parentHandle = { "9827" })
        assertEquals(TwitchEmbedEvent.Ready, native.launch(target, parent = Canvas()).first())
        assertEquals(1, fake.finished.get())
    }

    @Test fun startupTimeoutAndCollectorCancellationClosePipes() = runBlocking {
        fun pipe(welcome: Boolean): Child {
            val stream = PipedInputStream()
            val writer = PipedOutputStream(stream)
            if (welcome) {
                writer.write("{\"event\":\"ready\"}\n".toByteArray())
                writer.flush()
            }
            return Child(stream) { writer.close() }
        }
        val silent = pipe(welcome = false)
        val error = withTimeout(3_000) { assertIs<TwitchEmbedEvent.Failure>(
            bridge(silent, timeout = 40).launch(target).toList().single()) }
        assertEquals("player-timeout", error.code)
        assertEquals(1, silent.finished.get())

        val responsive = pipe(welcome = true)
        val host = bridge(responsive)
        val ready = CompletableDeferred<Unit>()
        val play = launch { host.launch(target).collect { if (it == TwitchEmbedEvent.Ready) ready.complete(Unit) } }
        withTimeout(3_000) { ready.await() }
        assertEquals("host-busy", assertIs<TwitchEmbedEvent.Failure>(host.launch(target).first()).code)
        withTimeout(3_000) { play.cancelAndJoin() }
        assertEquals(1, responsive.finished.get())
    }

    @Test fun cancellationReapsARealChildWaitingOnStdin() = runBlocking {
        val javaBin = if (System.getProperty("os.name").startsWith("Windows", true)) "java.exe" else "java"
        val java = Path.of(System.getProperty("java.home"), "bin", javaBin)
        val classpath = listOf(EmbedProtocolFixture::class.java, Unit::class.java).joinToString(File.pathSeparator) {
            Path.of(it.protectionDomain.codeSource.location.toURI()).toString()
        }
        lateinit var launched: Process
        val host = TwitchEmbedHost(locate = { path }, start = { _, _ ->
            launched = ProcessBuilder(java.toString(), "-cp", classpath, EmbedProtocolFixture::class.java.name)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start()
            ProcessEmbed(launched)
        })
        assertEquals(TwitchEmbedEvent.Ready, withTimeout(8_000) { host.launch(target).first() })
        assertFalse(launched.isAlive)
        assertEquals(0, launched.exitValue(), "Fixture did not receive a polite close command")
    }

    @Test fun canonicalBrowserFallbackDoesNotRequireHelperOrCredentials() = runBlocking {
        var opened: URI? = null
        val host = TwitchEmbedHost(locate = { null }, browser = { opened = it })
        assertTrue(host.openBrowser(target))
        assertEquals(URI("https://www.twitch.tv/videos/300"), opened)
        assertFalse(TwitchEmbedHost(browser = { error("Unavailable") }).openBrowser(target))
    }
}

/** A local faux helper to exercise ProcessBuilder pipe ownership without Windows or OAuth. */
internal object EmbedProtocolFixture {
    @JvmStatic fun main(args: Array<String>) {
        val input = System.`in`.bufferedReader()
        check(input.readLine().contains("\"command\":\"play\""))
        println("{\"event\":\"ready\"}")
        System.out.flush()
        check(input.readLine() == "{\"command\":\"close\"}")
    }
}
