package thysttv

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/** Room around a painted name, because its shadows reach past the letters. */
internal const val PAINT_MARGIN = 2

/** A chat name in its 7TV paint: shadows first, then the name in [color], then each layer inside the letters. */
@Composable
internal fun PaintedName(name: TextLayoutResult, color: Color, paint: NamePaint, outline: Boolean, animate: Boolean, ticker: ChatTicker) {
    val pictures = paint.layers.filterIsInstance<PaintLayer.Picture>().map { layer ->
        val image by produceState(ChatImages.cached(layer.url), layer.url) { value = ChatImages.load(layer.url) }
        layer to image
    }.toMap()
    if (animate && pictures.values.any { it?.animated == true }) KeepTicking(ticker)
    Canvas(Modifier.fillMaxSize()) {
        val start = Offset(PAINT_MARGIN.dp.toPx(), (size.height - name.size.height) / 2)
        val box = Size(name.size.width.toFloat(), name.size.height.toFloat())
        if (outline) drawText(name, color, start, shadow = Shadow(Color.Black, blurRadius = 4f))
        for (shadow in paint.shadows) drawText(name, color, start, shadow = Shadow(shadow.color, shadow.offset * density, shadow.blur * density))
        val canvas = drawContext.canvas
        canvas.saveLayer(Rect(start, box).inflate(size.height), Paint())
        drawText(name, color, start)
        drawContext.transform.translate(start.x, start.y)
        for (layer in paint.layers) if (layer is PaintLayer.Picture) pictures[layer]?.let { image ->
            val frame = image.frameAt(if (animate) ticker.millis else 0L)
            val fit = maxOf(box.width / frame.width, box.height / frame.height)
            val drawn = IntSize(ceil(frame.width * fit).toInt(), ceil(frame.height * fit).toInt())
            drawImage(frame, dstOffset = IntOffset(((box.width - drawn.width) / 2).toInt(), ((box.height - drawn.height) / 2).toInt()),
                dstSize = drawn, blendMode = BlendMode.SrcAtop)
        } else drawLayer(layer, box)
        drawContext.transform.translate(-start.x, -start.y)
        canvas.restore()
    }
}

private fun DrawScope.drawLayer(layer: PaintLayer, box: Size) {
    val center = Offset(box.width / 2, box.height / 2)
    when (layer) {
        is PaintLayer.Solid -> drawRect(layer.color, size = box, blendMode = BlendMode.SrcAtop)
        is PaintLayer.Linear -> {
            val angle = layer.angle * PI.toFloat() / 180
            // The same line CSS uses: just long enough for its ends to reach the corners.
            val reach = (abs(box.width * sin(angle)) + abs(box.height * cos(angle))) / 2
            val step = Offset(sin(angle), -cos(angle)) * reach
            val (from, to) = if (layer.repeating) layer.stops.first().first to layer.stops.last().first else 0f to 1f
            drawRect(Brush.linearGradient(*spread(layer.stops, from, to), start = center + step * (from * 2 - 1), end = center + step * (to * 2 - 1),
                tileMode = if (layer.repeating && to > from) TileMode.Repeated else TileMode.Clamp), size = box, blendMode = BlendMode.SrcAtop)
        }
        is PaintLayer.Radial -> {
            // CSS lets the last color reach the farthest corner, in a circle or in an ellipse with the box's proportions.
            val radius = if (layer.circle) hypot(center.x, center.y) else center.x * sqrt(2f)
            val to = if (layer.repeating) layer.stops.last().first.coerceAtLeast(.01f) else 1f
            val brush = Brush.radialGradient(*spread(layer.stops, 0f, to), center = center, radius = (radius * to).coerceAtLeast(.5f),
                tileMode = if (layer.repeating) TileMode.Repeated else TileMode.Clamp)
            clipRect(right = box.width, bottom = box.height) {
                scale(1f, if (layer.circle) 1f else box.height / box.width, center) {
                    drawRect(brush, Offset(0f, center.y - radius), Size(box.width, radius * 2), blendMode = BlendMode.SrcAtop)
                }
            }
        }
        is PaintLayer.Picture -> Unit
    }
}

/** The stops between [from] and [to], spread over the whole brush. A brush needs at least two. */
private fun spread(stops: List<Pair<Float, Color>>, from: Float, to: Float): Array<Pair<Float, Color>> {
    val length = (to - from).takeIf { it > 0 } ?: return arrayOf(0f to stops.last().second, 1f to stops.last().second)
    val placed = stops.map { (at, color) -> ((at - from) / length).coerceIn(0f, 1f) to color }
    return if (placed.size > 1) placed.toTypedArray() else arrayOf(0f to placed[0].second, 1f to placed[0].second)
}
