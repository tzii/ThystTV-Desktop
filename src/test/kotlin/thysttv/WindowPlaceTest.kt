package thysttv

import java.awt.Rectangle
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WindowPlaceTest {
    private val main = Rectangle(0, 0, 1920, 1040)
    private val left = Rectangle(-2560, 0, 2560, 1400)

    @Test fun aPlaceThatFitsStays() {
        for (place in listOf(WindowPlace(100, 80, 1160, 750), WindowPlace(-2000, 100, 1400, 900, true), WindowPlace(-7, 0, 974, 1047)))
            assertEquals(place, place.on(listOf(main, left)))
    }

    @Test fun aWindowComesBackToAScreen() {
        // Its monitor is gone: the size stays and Windows chooses the place.
        assertEquals(WindowPlace(null, null, 1400, 900), WindowPlace(-2000, 100, 1400, 900).on(listOf(main)))
        // The screen got smaller, or the window hung over its edge.
        val small = Rectangle(0, 0, 1280, 680)
        val moved = WindowPlace(900, 500, 1800, 1000).on(listOf(small))
        assertTrue(Rectangle(small).apply { grow(12, 12) }.contains(Rectangle(moved.x!!, moved.y!!, moved.width, moved.height)))
        val above = WindowPlace(100, -300, 1160, 750).on(listOf(main))
        assertEquals(-12, above.y)
        assertEquals(560 to 360, WindowPlace(0, 0, 1, 1).on(listOf(main)).let { it.width to it.height })
        assertNull(WindowPlace.usual.on(emptyList()).x)
    }

    @Test fun itIsKeptAndDamageIsIgnored() {
        val file = Files.createTempDirectory("window").resolve("window-v1.txt")
        val store = WindowPlaceStore(file)
        assertNull(store.load())
        val place = WindowPlace(-300, 20, 1200, 800, true)
        assertTrue(store.save(place))
        assertEquals(place, WindowPlaceStore(file).load())
        assertFalse(store.save(WindowPlace.usual))
        for (bad in listOf("", "x", "thysttv-window/1 1 2 3 4", "thysttv-window/1 1 2 x 4 true", "thysttv-window/1 1 2 3 4 maybe", "thysttv-window/1 1 2 3 999999999 true")) {
            Files.writeString(file, bad)
            assertNull(store.load(), bad)
        }
    }
}
