package thysttv

import java.nio.file.Files
import kotlin.test.*

class ChatLayoutStoreTest {
    @Test fun channelsAreIsolatedAndLayoutCannotEscapeBounds() {
        val dir = Files.createTempDirectory("thyst-layout-test-").toFile()
        try {
            val store = ChatLayoutStore(dir.toPath())
            val original = DesktopChatLayout(.25f,.9f,1.1f)
            assertTrue(store.save("A", original))
            assertNull(store.load("B"))
            assertTrue(store.save("../B", DesktopChatLayout(2f,-1f,5f)))
            assertEquals(original, ChatLayoutStore(dir.toPath()).load("A"))
            assertEquals(DesktopChatLayout(1f,0f,1.35f), store.load("../B"))
            assertFalse(store.save("A", DesktopChatLayout(Float.NaN,.5f,1f)))
            assertEquals(original, store.load("A"))
            assertEquals(2, dir.listFiles()?.size)
        } finally { dir.deleteRecursively() }
    }
}
