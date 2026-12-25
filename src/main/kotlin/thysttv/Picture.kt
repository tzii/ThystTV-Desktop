package thysttv

import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.toSize
import org.openani.mediamp.mpv.MPVHandle
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** What happens to the space the picture leaves free: bars, cut edges or a stretched picture. */
enum class PictureFit { Fit, Fill, Stretch;

    val shown get() = when (this) { Fit -> tr("Fit"); Fill -> tr("Fill"); Stretch -> tr("Stretch") }

    /** Size of a picture that is [aspect] times as wide as it is high. */
    internal fun size(aspect: Float, stage: Size): Size {
        if (stage.width <= 0f || stage.height <= 0f || aspect <= 0f) return stage
        val wide = stage.height * aspect
        return when (this) {
            Fit -> min(stage.width, wide).let { Size(it, it / aspect) }
            Fill -> max(stage.width, wide).let { Size(it, it / aspect) }
            Stretch -> stage
        }
    }
}

/** How far the viewer went into the picture. [x] and [y] are how far its middle is from the stage's, as a part of its size. */
internal data class PictureZoom(val scale: Float = 1f, val x: Float = 0f, val y: Float = 0f) {
    val on get() = scale > 1f

    /** Zooms in or out by [factor] around [at], which is measured from the middle of the stage. [base] is the picture without zoom. */
    fun by(factor: Float, at: Offset, base: Size, stage: Size): PictureZoom {
        val next = (scale * factor).coerceIn(1f, MAX)
        if (next < NEAR_ONE) return PictureZoom()
        val way = next / scale
        return PictureZoom(next).at(at.x - (at.x - x * base.width * scale) * way, at.y - (at.y - y * base.height * scale) * way, base, stage)
    }

    fun moved(delta: Offset, base: Size, stage: Size): PictureZoom {
        // From where it is drawn: in a smaller window the picture can't be as far off as it was in a larger one.
        val now = within(base, stage)
        return at(now.x * base.width * scale + delta.x, now.y * base.height * scale + delta.y, base, stage)
    }

    fun within(base: Size, stage: Size) = at(x * base.width * scale, y * base.height * scale, base, stage)

    /** Moved to these pixels, but never so far that there is a gap beside the picture. */
    private fun at(left: Float, top: Float, base: Size, stage: Size): PictureZoom {
        fun part(offset: Float, base: Float, stage: Float): Float {
            val size = base * scale
            val limit = max(0f, (size - stage) / 2)
            return if (size > 0f) offset.coerceIn(-limit, limit) / size else 0f
        }
        return copy(x = part(left, base.width, stage.width), y = part(top, base.height, stage.height))
    }

    companion object {
        const val MAX = 6f
        private const val NEAR_ONE = 1.04f
    }
}

/** The same for the player, whose own sizes are relative to a picture that fits. */
internal data class PicturePlace(val scaleX: Double = 1.0, val scaleY: Double = 1.0, val panX: Double = 0.0, val panY: Double = 0.0) {
    fun send(handle: MPVHandle) {
        for ((name, value) in listOf("video-scale-x" to scaleX, "video-scale-y" to scaleY, "video-pan-x" to panX, "video-pan-y" to panY))
            handle.setPropertyString(name, String.format(Locale.ROOT, "%.5f", value))
    }

    companion object {
        fun of(fit: PictureFit, zoom: PictureZoom, aspect: Float, stage: Size): PicturePlace {
            if (fit == PictureFit.Fit && !zoom.on) return PicturePlace()
            val fits = PictureFit.Fit.size(aspect, stage)
            if (fits.width <= 0f || fits.height <= 0f) return PicturePlace()
            val base = fit.size(aspect, stage)
            val at = zoom.within(base, stage)
            return PicturePlace((base.width / fits.width * zoom.scale).toDouble(), (base.height / fits.height * zoom.scale).toDouble(), at.x.toDouble(), at.y.toDouble())
        }
    }
}

/** Whole steps of a wheel. Touchpads send many small parts of one. */
internal class WheelSteps {
    private var rest = 0f

    /** How many steps up, or down if it is negative. */
    fun add(delta: Float): Int {
        if (rest * delta < 0) rest = 0f
        rest += delta
        val whole = rest.toInt()
        rest -= whole
        return -whole.coerceIn(-4, 4)
    }
}

/** The mouse wheel without Ctrl. */
@Composable
internal fun Modifier.wheel(change: (Int) -> Unit): Modifier {
    val send by rememberUpdatedState(change)
    return pointerInput(Unit) {
        val steps = WheelSteps()
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent()
                val move = event.changes.firstOrNull() ?: continue
                if (event.type != PointerEventType.Scroll || event.keyboardModifiers.isCtrlPressed || move.isConsumed || move.scrollDelta.y == 0f) continue
                move.consume()
                steps.add(move.scrollDelta.y).let { if (it != 0) send(it) }
            }
        }
    }
}

/** The mouse wheel with Ctrl zooms to where the pointer is, and dragging moves a zoomed picture. */
@Composable
internal fun Modifier.zooming(fit: PictureFit, aspect: Float, zoom: PictureZoom, change: (PictureZoom) -> Unit): Modifier {
    val latest by rememberUpdatedState(Triple(fit, aspect, zoom))
    val send by rememberUpdatedState(change)
    return pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent()
                val move = event.changes.firstOrNull() ?: continue
                if (event.type != PointerEventType.Scroll || !event.keyboardModifiers.isCtrlPressed || move.isConsumed || move.scrollDelta.y == 0f) continue
                move.consume()
                val stage = size.toSize()
                val (now, shape, before) = latest
                send(before.by(1.15f.pow(-move.scrollDelta.y.coerceIn(-4f, 4f)), move.position - Offset(stage.width / 2, stage.height / 2), now.size(shape, stage), stage))
            }
        }
    }.then(if (!zoom.on) Modifier else Modifier.pointerInput(Unit) {
        detectDragGestures { move, delta ->
            move.consume()
            val stage = size.toSize()
            val (now, shape, before) = latest
            send(before.moved(delta, now.size(shape, stage), stage))
        }
    })
}
