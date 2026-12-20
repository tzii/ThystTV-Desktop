package thysttv

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LookTest {
    private val looks = listOf("dark" to Look.Dark, "black" to Look.Black, "light" to Look.Light)

    private fun contrast(a: Color, b: Color): Float {
        val (low, high) = listOf(a.luminance(), b.luminance()).sorted()
        return (high + .05f) / (low + .05f)
    }

    @Test fun textCanBeReadInEveryTheme() {
        for ((name, look) in looks) {
            for (back in listOf(look.page, look.sidebar, look.card, look.cardHover, look.control, look.highlight, look.glow, look.accentSubtle))
                for ((what, color) in listOf("text" to look.text, "quiet" to look.quiet, "accent" to look.accent, "good" to look.good, "warning" to look.warning))
                    assertTrue(contrast(color, back) >= 4.5f, "$name: $what on $back is ${contrast(color, back)}")
            assertTrue(contrast(look.onAccent, look.accent) >= 4.5f, "$name: onAccent on accent")
            assertTrue(contrast(look.onLive, look.live) >= 4.5f, "$name: onLive on live")
            // The colors Twitch gives to names, from one end to the other.
            for (chat in listOf(0xFFFF0000, 0xFF0000FF, 0xFF008000, 0xFFB22222, 0xFFFF7F50, 0xFF9ACD32, 0xFFFF4500, 0xFF2E8B57, 0xFFDAA520, 0xFFD2691E,
                0xFF5F9EA0, 0xFF1E90FF, 0xFFFF69B4, 0xFF8A2BE2, 0xFF00FF7F, 0xFFFFFFFF, 0xFF000000, 0xFFFFFF00))
                assertTrue(contrast(look.readable(Color(chat)), look.card) >= 3f, "$name: ${chat.toString(16)} is ${contrast(look.readable(Color(chat)), look.card)}")
        }
    }

    @Test fun aLightThemeKeepsVideoDark() {
        assertEquals(Look.Dark, Look.Light.forVideo)
        assertEquals(Look.Black, Look.Black.forVideo)
        assertEquals(Look.Light, Look.of(ThemeChoice.System, systemDark = false))
        assertEquals(Look.Dark, Look.of(ThemeChoice.System, systemDark = true))
    }

    @Test fun titleBarColorIsInWindowsOrder() = assertEquals(0x00332211, captionColor(Color(0xFF112233)))

    @Test fun screensTakeTheColorsOfTheTheme() {
        for (choice in listOf(ThemeChoice.Dark, ThemeChoice.Black, ThemeChoice.Light)) {
            val scene = ImageComposeScene(1160, 750)
            try {
                scene.setContent {
                    ThystTheme(choice) {
                        LibraryUi(DemoLibrary.items, setOf(DemoLibrary.live.id), mapOf(DemoLibrary.vod.id to 12_000L), { _, _ -> }, {},
                            onSettings = {}, onStats = {}, onTwitch = {})
                    }
                }
                scene.render().use { image ->
                    val corner = org.jetbrains.skia.Bitmap.makeFromImage(image).getColor(5, 400)
                    assertEquals(Look.of(choice, true).page, Color(corner), choice.name)
                    System.getenv("THYSTTV_SCREENSHOT_DIR")?.let { directory ->
                        Files.write(Files.createDirectories(Path.of(directory)).resolve("ThystTV-theme-$choice.png"), requireNotNull(image.encodeToData()).bytes)
                    }
                }
            } finally { scene.close() }
        }
    }
}
