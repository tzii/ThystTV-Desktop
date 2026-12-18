package thysttv

import kotlinx.coroutines.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class SharedVodProgressTest {
    private val viewer = TwitchSession("client", "", "42", "viewer", emptySet(), Long.MAX_VALUE)
    private val length = 3_600_000L

    private fun test(block: suspend CoroutineScope.(Path, (String) -> TwitchVodSessionProgress) -> Unit) = runBlocking {
        val root = Files.createTempDirectory("thysttv-shared-")
        val shared = Files.createDirectory(root.resolve("shared"))
        try {
            withTimeout(20_000) {
                coroutineScope {
                    block(shared) { device ->
                        val folder = WindowsResumeFolderSettings(root.resolve("$device.txt"))
                        assertTrue(folder.select("42", shared))
                        TwitchVodSessionProgress(this, TwitchVodProgressStore(root.resolve("$device-local.txt")), folder) { signedIn }
                    }
                }
            }
        } finally { root.toFile().deleteRecursively() }
    }
    private var signedIn: String? = "42"

    @Test fun anotherDeviceOffersToContinueFurtherAhead() = test { _, device ->
        val laptop = SharedVodProgress(this, device("laptop"), viewer, "100")
        val desktop = SharedVodProgress(this, device("desktop"), viewer, "100")
        assertNull(desktop.offer(0, length))
        laptop.save(600_000, length)
        laptop.save(900_000, length)
        laptop.settle()
        assertEquals(900_000L, desktop.offer(0, length)?.position)
        assertNull(desktop.offer(890_000, length), "Not worth asking for a few seconds")
        assertNull(desktop.offer(1_200_000, length), "Never backwards")
        assertNull(SharedVodProgress(this, device("desktop"), viewer, "101").offer(0, length), "Only the same video")
        desktop.save(60_000, length)
        desktop.settle()
        assertEquals(900_000L, laptop.offer(0, length)?.position, "Watching the start again doesn’t lose the place")
        laptop.complete()
        laptop.settle()
        assertNull(desktop.offer(0, length), "A finished video starts from the beginning")
    }

    @Test fun nothingIsSharedAfterSigningOutOrWithoutAFolder() = test { shared, device ->
        val laptop = SharedVodProgress(this, device("laptop"), viewer, "100")
        signedIn = null
        laptop.save(600_000, length)
        laptop.complete()
        laptop.settle()
        assertNull(laptop.offer(0, length))
        assertEquals(0, Files.walk(shared).use { files -> files.filter(Files::isRegularFile).count() })
        signedIn = "42"
        val none = TwitchVodSessionProgress(this, folder = WindowsResumeFolderSettings(shared.resolveSibling("none.txt"))) { "42" }
        SharedVodProgress(this, none, viewer, "100").run { save(600_000, length); settle(); assertNull(offer(0, length)) }
    }
}
