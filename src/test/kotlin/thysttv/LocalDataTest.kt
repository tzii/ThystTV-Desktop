package thysttv

import java.nio.file.Files
import kotlin.test.*

class LocalDataTest {
    @Test fun onlyOneCopyUsesTheDataFolder() {
        val dir = Files.createTempDirectory("thysttv-data")
        try {
            val file = dir.resolve("new").resolve("app.lock")
            val first = assertNotNull(claimDataFolder(file, 0))
            assertNull(claimDataFolder(file, 0))
            // Closing the first copy lets a waiting one in.
            Thread { Thread.sleep(200); first.close() }.start()
            assertNotNull(claimDataFolder(file, 10_000)).close()
        } finally { dir.toFile().deleteRecursively() }
    }
}
