package thysttv

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import org.jetbrains.skia.Codec
import org.jetbrains.skia.Data
import org.jetbrains.skia.Image
import java.net.URI
import kotlin.math.roundToInt

/** Small pictures from all over a recording, which Twitch keeps as a few sheets with a grid of them each. */
internal data class Storyboard(
    val count: Int, val width: Int, val height: Int, val cols: Int, val rows: Int, val intervalMillis: Long, val sheets: List<String>,
) {
    /** One picture: the sheet it is on, and where. */
    data class Cell(val sheet: String, val left: Int, val top: Int)

    fun cell(positionMillis: Long): Cell? {
        val index = positionMillis.coerceAtLeast(0) / intervalMillis
        // The recording of a running broadcast can be longer than its pictures reach. The last one would be wrong there.
        if (index > count) return null
        val picture = index.toInt().coerceAtMost(count - 1)
        val each = cols * rows
        val sheet = sheets.getOrNull(picture / each) ?: return null
        return Cell(sheet, picture % each % cols * width, picture % each / cols * height)
    }

    companion object {
        private const val SHEET_PIXELS = 16_000_000L
        private val name = Regex("[A-Za-z0-9_.-]{1,200}")

        /** Twitch lists the same pictures in more than one size. */
        fun parse(json: String, address: String): Storyboard? {
            val base = address.substringBeforeLast('/', "").takeIf { isStoryboardAddress(address) } ?: return null
            val sets = try { Json.parseToJsonElement(json) as? JsonArray } catch (_: IllegalArgumentException) { null }
            return sets.orEmpty().filterIsInstance<JsonObject>().mapNotNull { set ->
                fun number(key: String) = (set[key] as? JsonPrimitive)?.doubleOrNull ?: 0.0
                val images = (set["images"] as? JsonArray).orEmpty().map { (it as? JsonPrimitive)?.content.orEmpty() }
                val board = Storyboard(number("count").toInt(), number("width").toInt(), number("height").toInt(), number("cols").toInt(), number("rows").toInt(),
                    (number("interval") * 1000).toLong(), images.map { "$base/$it" })
                board.takeIf {
                    it.count in 1..100_000 && it.width in 1..1024 && it.height in 1..1024 && it.cols in 1..100 && it.rows in 1..100 && it.intervalMillis > 0 &&
                        images.isNotEmpty() && images.all(name::matches) && it.width.toLong() * it.cols * it.height * it.rows <= SHEET_PIXELS
                }
            }.maxByOrNull { it.width }
        }

        fun isStoryboardAddress(address: String): Boolean {
            val uri = runCatching { URI(address) }.getOrNull() ?: return false
            val host = uri.host ?: return false
            return uri.scheme == "https" && uri.rawAuthority == host && uri.rawQuery == null && uri.rawFragment == null &&
                listOf(".cloudfront.net", ".ttvnw.net", ".jtvnw.net").any(host::endsWith)
        }

        /** [address] is what Twitch says a video's list of pictures is at. */
        suspend fun of(address: String): Storyboard? {
            if (!isStoryboardAddress(address)) return null
            return webBytes(URI(address), 256 * 1024)?.let { parse(it.toString(Charsets.UTF_8), address) }
        }

        /** Reads the size first, so that a wrong file can't take all the memory. */
        fun decode(bytes: ByteArray): ImageBitmap? = Data.makeFromBytes(bytes).use { data ->
            Codec.makeFromData(data).use { if (it.width.toLong() * it.height > SHEET_PIXELS) return null }
            Image.makeFromEncoded(bytes).use { it.toComposeImageBitmap() }
        }
    }
}

/** The pictures of one recording. A sheet is loaded when the pointer first gets to it. */
@Stable
internal class SeekPreviews(
    private val board: Storyboard,
    private val fetch: suspend (String) -> ImageBitmap? = { url -> webBytes(URI(url), 8 * 1024 * 1024)?.let { withContext(Dispatchers.Default) { Storyboard.decode(it) } } },
) {
    private val kept = object : LinkedHashMap<String, ImageBitmap>(8, .75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, ImageBitmap>) = size > 6
    }

    val width get() = board.width
    val height get() = board.height
    fun cell(positionMillis: Long) = board.cell(positionMillis)
    fun peek(sheet: String): ImageBitmap? = kept[sheet]

    suspend fun load(sheet: String): ImageBitmap? = kept[sheet] ?: try {
        fetch(sheet)?.also { kept[sheet] = it }
    } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
}

/** What is at [positionMillis], above the point of the bar at [fraction] of its width. Takes no room itself. */
@Composable
internal fun SeekPreview(previews: SeekPreviews, positionMillis: Long, fraction: Float, chapter: String? = null) {
    val cell = previews.cell(positionMillis) ?: return
    val sheet by produceState(previews.peek(cell.sheet), cell.sheet) { value = previews.peek(cell.sheet) ?: previews.load(cell.sheet) }
    val look = LocalLook.current
    Column(
        Modifier.layout { measurable, bar ->
            val card = measurable.measure(Constraints())
            val pad = 7.dp.toPx()
            val middle = pad + (bar.maxWidth - pad * 2) * fraction
            layout(bar.maxWidth, 0) {
                card.place((middle - card.width / 2f).roundToInt().coerceIn(0, (bar.maxWidth - card.width).coerceAtLeast(0)), -card.height - 14.dp.roundToPx())
            }
        }.shadow(8.dp, ThystShape.sm).background(look.raised).padding(3.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val wide = 176.dp
        Canvas(Modifier.size(wide, wide * previews.height / previews.width).clip(ThystShape.xs).background(look.control)) {
            sheet?.takeIf { cell.left + previews.width <= it.width && cell.top + previews.height <= it.height }?.let {
                drawImage(it, IntOffset(cell.left, cell.top), IntSize(previews.width, previews.height),
                    dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()), filterQuality = FilterQuality.Medium)
            }
        }
        Text(listOfNotNull(timeLabel(positionMillis), chapter).joinToString("  "), Modifier.widthIn(max = wide).padding(horizontal = 4.dp, vertical = 3.dp),
            color = look.text, style = ThystType.tabular, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
    }
}
