package thysttv

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import kotlin.math.abs
import kotlin.test.*

class PictureTest {
    private val wide = 16f / 9
    private val ultra = Size(2100f, 900f)
    private fun near(expected: Double, actual: Double) = assertTrue(abs(expected - actual) < .001, "$expected, was $actual")

    @Test
    fun fillCutsAndStretchBends() {
        assertEquals(Size(1600f, 900f), PictureFit.Fit.size(wide, ultra))
        assertEquals(Size(2100f, 1181.25f), PictureFit.Fill.size(wide, ultra))
        assertEquals(ultra, PictureFit.Stretch.size(wide, ultra))
        assertEquals(PicturePlace(), PicturePlace.of(PictureFit.Fit, PictureZoom(), wide, ultra))
        PicturePlace.of(PictureFit.Fill, PictureZoom(), wide, ultra).let { near(1.3125, it.scaleX); near(1.3125, it.scaleY) }
        PicturePlace.of(PictureFit.Stretch, PictureZoom(), wide, ultra).let { near(1.3125, it.scaleX); near(1.0, it.scaleY) }
        assertEquals(PicturePlace(), PicturePlace.of(PictureFit.Fill, PictureZoom(), wide, Size.Zero))
    }

    @Test
    fun whatIsUnderThePointerStaysThere() {
        val stage = Size(1600f, 900f)
        val at = Offset(400f, -200f)
        val zoom = PictureZoom().by(2f, at, stage, stage)
        assertEquals(2f, zoom.scale)
        // The point was 400 right of the middle. The picture's middle now has to be 400 to the left.
        near(-400.0, zoom.x * 3200.0)
        near(200.0, zoom.y * 1800.0)
        val back = zoom.by(.5f, at, stage, stage)
        assertEquals(PictureZoom(), back)
    }

    @Test
    fun noGapOpensBesideTheZoomedPicture() {
        val stage = Size(1600f, 900f)
        val far = PictureZoom(2f).moved(Offset(9_000f, -9_000f), stage, stage)
        near(.25, far.x.toDouble())
        near(-.25, far.y.toDouble())
        // Moves again at once in the other direction.
        assertTrue(far.moved(Offset(-10f, 0f), stage, stage).x < far.x)
        // With bars left above and below, there is nothing to move there yet.
        assertEquals(0f, PictureZoom(1.2f).moved(Offset(0f, 50f), PictureFit.Fit.size(wide, Size(900f, 900f)), Size(900f, 900f)).y)
        assertEquals(PictureZoom.MAX, PictureZoom().by(100f, Offset.Zero, stage, stage).scale)
        assertEquals(PictureZoom(), PictureZoom().by(.5f, Offset.Zero, stage, stage))
    }

    @Test fun theWheelCountsWholeSteps() {
        val wheel = WheelSteps()
        assertEquals(1, wheel.add(-1f))
        assertEquals(-2, wheel.add(2f))
        // A touchpad.
        assertEquals(listOf(0, 0, 0, 1), List(4) { wheel.add(-0.25f) })
        // Turning around starts over.
        assertEquals(0, wheel.add(-0.75f))
        assertEquals(0, wheel.add(0.5f))
        assertEquals(-1, wheel.add(0.5f))
        assertEquals(4, wheel.add(-50f))
    }
}
