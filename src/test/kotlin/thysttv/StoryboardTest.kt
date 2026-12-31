package thysttv

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.graphics.Color
import org.jetbrains.skia.Image
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import kotlin.test.*

class StoryboardTest {
    private val address = "https://d111.cloudfront.net/abc_channel_1_2/storyboards/55-info.json"
    private fun set(quality: String, width: Int, height: Int, rows: Int, images: String, more: String = "") =
        """{"count":200,"width":$width,"rows":$rows,"images":[$images],"interval":91,"quality":"$quality","cols":5,"height":$height$more}"""

    @Test
    fun findsThePictureOfAPosition() {
        val board = assertNotNull(Storyboard.parse("[" + set("low", 160, 90, 40, "\"55-low-0.jpg\"") + "," +
            set("high", 220, 124, 10, "\"55-high-0.jpg\",\"55-high-1.jpg\",\"55-high-2.jpg\",\"55-high-3.jpg\"") + "]", address))
        assertEquals(220, board.width, "The larger pictures")
        val folder = "https://d111.cloudfront.net/abc_channel_1_2/storyboards/"
        assertEquals(Storyboard.Cell("${folder}55-high-0.jpg", 0, 0), board.cell(0))
        assertEquals(Storyboard.Cell("${folder}55-high-0.jpg", 0, 0), board.cell(90_999))
        assertEquals(Storyboard.Cell("${folder}55-high-0.jpg", 220, 124), board.cell(6 * 91_000L))
        assertEquals(Storyboard.Cell("${folder}55-high-1.jpg", 0, 0), board.cell(50 * 91_000L))
        assertEquals(Storyboard.Cell("${folder}55-high-3.jpg", 880, 1116), board.cell(200 * 91_000L), "The very end is still the last picture")
        assertNull(board.cell(260 * 91_000L), "No picture has been made of this part yet")
    }

    @Test
    fun ignoresWhatIsNotAStoryboard() {
        val good = set("high", 220, 124, 10, "\"a.jpg\"")
        assertNotNull(Storyboard.parse("[$good]", address))
        for (bad in listOf("", "{}", "[]", "[1]", "[${set("high", 0, 124, 10, "\"a.jpg\"")}]", "[${set("high", 220, 124, 10, "")}]",
            "[${set("high", 1024, 1024, 100, "\"a.jpg\"")}]", "[${set("high", 220, 124, 10, "\"../../x.jpg\"")}]", "[${set("high", 220, 124, 10, "\"//evil.example/x.jpg\"")}]"))
            assertNull(Storyboard.parse(bad, address), bad)
        for (elsewhere in listOf("http://d111.cloudfront.net/a/b.json", "https://example.com/a/b.json", "https://me@d111.cloudfront.net/a/b.json", "https://cloudfront.net.example.com/a/b.json"))
            assertNull(Storyboard.parse("[$good]", elsewhere), elsewhere)
    }

    @OptIn(ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
    @Test
    fun showsThePictureWhereThePointerIsButNeverUnderTheSpoilerShield() {
        val red = BufferedImage(1100, 1240, BufferedImage.TYPE_INT_RGB).apply { createGraphics().run { color = java.awt.Color.RED; fillRect(0, 0, width, height); dispose() } }
        val sheet = java.io.ByteArrayOutputStream().also { ImageIO.write(red, "png", it) }.toByteArray().let { Image.makeFromEncoded(it).toComposeImageBitmap() }
        val board = assertNotNull(Storyboard.parse("[" + set("high", 220, 124, 10, "\"0.jpg\",\"1.jpg\",\"2.jpg\",\"3.jpg\"") + "]", address))
        val item = HelixItem(HelixKind.VIDEO, "42", "Recording", broadcasterId = "35", login = "sample")
        val media = TwitchMedia(TwitchPlay(item)).apply { previews = SeekPreviews(board) { sheet } }
        fun reds(shield: SpoilerView): Int {
            val scene = ImageComposeScene(960, 600)
            try {
                scene.setContent {
                    SpikeUi("Fixture", true, false, false, {}, {}, {}, {}, positionMillis = 0, durationMillis = 200 * 91_000L, onSeek = {}, spoilerShield = shield.title,
                        localFile = true, seekPreviews = media.seekPreviews(shield)) { Box(it.background(Color.Black)) }
                }
                scene.render(0).close()
                // The seek bar is above the row of buttons.
                scene.sendPointerEvent(PointerEventType.Enter, Offset(480f, 534f))
                scene.sendPointerEvent(PointerEventType.Move, Offset(480f, 536f))
                repeat(5) { scene.render(16_000_000L * (it + 1)).close(); Thread.sleep(20) }
                return scene.render(200_000_000).use { image -> requireNotNull(image.encodeToData()).use { data ->
                    val pixels = ImageIO.read(ByteArrayInputStream(data.bytes))
                    (0 until pixels.width).sumOf { x -> (0 until pixels.height).count { y -> pixels.getRGB(x, y) and 0xffffff == 0xff0000 } }
                } }
            } finally { scene.close() }
        }
        val shield = SpoilerShield()
        assertTrue(reds(shield.view(item, false)) > 10_000)
        assertEquals(0, reds(shield.view(item, true)))
        shield.update(SpoilerRules(hideTitles = false, hideThumbnails = true))
        val previewOnly = shield.view(item, true)
        assertFalse(previewOnly.title)
        assertEquals(0, reds(previewOnly))
        shield.toggleReveal(item)
        assertTrue(reds(shield.view(item, true)) > 10_000)
    }
}
