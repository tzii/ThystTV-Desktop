package thysttv

import kotlinx.coroutines.*
import org.junit.Assume.assumeTrue
import java.awt.Canvas
import java.awt.EventQueue
import java.awt.Frame
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.name
import kotlin.test.*

/** The real Windows helper with a real stream, in its own window and inside one like the app's. */
class TwitchPlayerHostSmokeTest {
    private val helper = System.getenv("THYSTTV_PLAYER_HOST")?.takeIf { it.isNotBlank() }?.let(Path::of)

    private fun profiles(): Set<String> = Files.list(Path.of(System.getenv("TEMP"))).use { all ->
        all.map { it.name }.filter { it.startsWith("ThystTV.WebView2-") }.toList().toSet()
    }

    @Test fun loadsInsideTheWindowAndCleansUp() = check(embedded = true)
    @Test fun loadsInItsOwnWindowAndCleansUp() = check(embedded = false)

    private fun check(embedded: Boolean) = runBlocking {
        assumeTrue("Set THYSTTV_PLAYER_HOST to a built ThystTV.PlayerHost.exe to check it with Twitch", helper != null)
        val target = assertNotNull(TwitchEmbedTarget.from(TwitchGql().streams().items.first()))
        val before = profiles()
        val canvas = Canvas()
        val frame = Frame("ThystTV player check")
        EventQueue.invokeAndWait { frame.add(canvas); frame.setSize(1000, 700); frame.isVisible = true }
        try {
            val first = CompletableDeferred<TwitchEmbedEvent>()
            val play = launch(Dispatchers.Default) {
                TwitchEmbedHost(locate = { helper }).launch(target, parent = canvas.takeIf { embedded }).collect { first.complete(it) }
            }
            assertEquals(TwitchEmbedEvent.Ready, withTimeout(45_000) { first.await() })
            delay(2_000)
            // Like leaving the player: its surface goes away while the helper is told to close.
            EventQueue.invokeAndWait { frame.remove(canvas) }
            val asked = System.nanoTime()
            withTimeout(10_000) { play.cancelAndJoin() }
            println("[smoke] player helper, embedded $embedded, closed after ${(System.nanoTime() - asked) / 1_000_000} ms")
            assertEquals(emptySet(), profiles() - before, "Its temporary browser profile is deleted")
        } finally {
            EventQueue.invokeAndWait { frame.dispose() }
        }
    }
}
