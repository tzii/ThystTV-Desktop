package thysttv

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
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

    @Test fun aStretchedChatIsKeptAndAnOlderFileStillLoads() {
        val dir = Files.createTempDirectory("thyst-layout-test-")
        try {
            val store = ChatLayoutStore(dir)
            val stretched = DesktopChatLayout(.5f, 0f, 1f, 2f, .5f)
            assertTrue(store.save("A", stretched))
            assertEquals(stretched, store.load("A"))
            val file = dir.toFile().listFiles()!!.single()
            file.writeText(file.readText().trim().split(',', ' ', '\n').filter { it.isNotBlank() }.take(3).joinToString(","))
            assertEquals(DesktopChatLayout(.5f, 0f, 1f), store.load("A"))
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun resizingKeepsTheOppositeSideAndStaysInTheRoom() {
        val room = Size(1000f, 600f)
        val least = Size(120f, 80f)
        val chat = ChatFrame(700f, 100f, 280f, 300f)
        assertEquals(ChatFrame(500f, 100f, 480f, 350f), chat.resized(Offset(-200f, 50f), true, room, least))
        assertEquals(ChatFrame(0f, 100f, 980f, 500f), chat.resized(Offset(-5000f, 5000f), true, room, least))
        assertEquals(ChatFrame(860f, 100f, 120f, 80f), chat.resized(Offset(5000f, -5000f), true, room, least))
        assertEquals(ChatFrame(700f, 100f, 300f, 300f), chat.resized(Offset(5000f, 0f), false, room, least))
        val layout = ChatFrame(500f, 100f, 480f, 350f).layout(DesktopChatLayout(1f, .3f, 1f), Size(240f, 350f), room)
        assertEquals(listOf(500f / 520f, .4f, 2f, 1f), listOf(layout.x, layout.y, layout.wide, layout.tall))
    }
}
