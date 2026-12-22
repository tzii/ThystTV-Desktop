package thysttv

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.sun.jna.Function
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val DARK_MODE = 20
private const val CAPTION_COLOR = 35

/** Windows wants the colors the other way around: 0x00BBGGRR. */
internal fun captionColor(color: Color): Int = color.toArgb().let { (it and 0xFF shl 16) or (it and 0xFF00) or (it shr 16 and 0xFF) }

/** Windows draws the title bar; it takes the frame's color on Windows 11 and goes dark or light on Windows 10. */
@Composable
internal fun TitleBar(window: ComposeWindow, look: Look) {
    LaunchedEffect(window, look) {
        val handle = window.windowHandle
        if (handle == 0L || !System.getProperty("os.name").startsWith("Windows")) return@LaunchedEffect
        // Loading JNA takes a moment, so not while the first frame is drawn.
        withContext(Dispatchers.IO) {
            runCatching {
                val set = Function.getFunction("dwmapi", "DwmSetWindowAttribute")
                for ((attribute, value) in listOf(DARK_MODE to (if (look.light) 0 else 1), CAPTION_COLOR to captionColor(look.sidebar)))
                    set.invokeInt(arrayOf(Pointer(handle), attribute, IntByReference(value), Int.SIZE_BYTES))
            }
        }
    }
}
