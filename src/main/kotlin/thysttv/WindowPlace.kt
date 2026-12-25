package thysttv

import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.awt.Toolkit
import java.nio.file.Path

/** The window's size and place when it isn't maximized, and whether it was. A null place leaves it to Windows. */
internal data class WindowPlace(val x: Int?, val y: Int?, val width: Int, val height: Int, val maximized: Boolean = false) {
    /** The same on one of [screens], which are the parts that no taskbar covers. A monitor can be gone, or have another size or scale. */
    fun on(screens: List<Rectangle>): WindowPlace {
        val wide = width.coerceAtLeast(MIN_WIDTH)
        val high = height.coerceAtLeast(MIN_HEIGHT)
        val before = if (x != null && y != null) Rectangle(x, y, wide, high) else null
        val screen = before?.let { screens.maxByOrNull { screen -> screen.intersection(it).let { part -> if (part.isEmpty) 0L else part.width.toLong() * part.height } } }
            ?.takeIf { it.intersects(before) }
        if (before == null || screen == null) {
            val room = screens.firstOrNull() ?: return WindowPlace(null, null, wide, high, maximized)
            return WindowPlace(null, null, minOf(wide, room.width), minOf(high, room.height), maximized)
        }
        // The frame that Windows doesn't draw reaches a little over the edges of the screen.
        val room = Rectangle(screen).apply { grow(EDGE, EDGE) }
        val w = minOf(wide, room.width)
        val h = minOf(high, room.height)
        return WindowPlace(before.x.coerceIn(room.x, room.x + room.width - w), before.y.coerceIn(room.y, room.y + room.height - h), w, h, maximized)
    }

    companion object {
        const val MIN_WIDTH = 560
        const val MIN_HEIGHT = 360
        private const val EDGE = 12
        val usual = WindowPlace(null, null, 1160, 750)

        /** The main screen first. */
        fun screens(): List<Rectangle> = try {
            val all = GraphicsEnvironment.getLocalGraphicsEnvironment()
            (listOf(all.defaultScreenDevice) + all.screenDevices).distinct().map { device ->
                val config = device.defaultConfiguration
                val edge = Toolkit.getDefaultToolkit().getScreenInsets(config)
                config.bounds.let { Rectangle(it.x + edge.left, it.y + edge.top, it.width - edge.left - edge.right, it.height - edge.top - edge.bottom) }
            }
        } catch (_: java.awt.AWTError) { emptyList() } catch (_: java.awt.HeadlessException) { emptyList() }
    }
}

/** A file of its own, because it belongs to this PC and not into a backup. */
internal class WindowPlaceStore(private val file: Path = LocalData.path("window-v1.txt")) {
    fun load(): WindowPlace? {
        val parts = LocalData.read(file, 200)?.toString(Charsets.UTF_8)?.trim()?.split(' ') ?: return null
        val numbers = parts.drop(1).take(4).mapNotNull { it.toIntOrNull()?.takeIf { number -> number in -100_000..100_000 } }
        if (parts.size != 6 || parts[0] != HEADER || numbers.size != 4) return null
        return WindowPlace(numbers[0], numbers[1], numbers[2], numbers[3], parts[5].toBooleanStrictOrNull() ?: return null)
    }

    fun save(place: WindowPlace): Boolean {
        if (place.x == null || place.y == null) return false
        return LocalData.write(file, "$HEADER ${place.x} ${place.y} ${place.width} ${place.height} ${place.maximized}".toByteArray())
    }

    private companion object { const val HEADER = "thysttv-window/1" }
}
