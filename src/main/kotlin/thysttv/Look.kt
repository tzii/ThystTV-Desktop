package thysttv

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance

enum class ThemeChoice { System, Dark, Black, Light }

/** The app's colors. Each screen names the ones it needs at the end of its file. */
internal data class Look(
    val light: Boolean,
    val page: Color,
    val card: Color,
    val control: Color,
    val controlHover: Color,
    /** Thin lines between things, and the stronger ones around a field. */
    val line: Color,
    val outline: Color,
    val text: Color,
    val quiet: Color,
    val accent: Color,
    val onAccent: Color,
    val good: Color,
    val warning: Color,
    /** A card that stands out, and the start of its gradient. */
    val highlight: Color,
    val glow: Color,
) {
    /** Video and the chat on top of it stay dark, as in a cinema. */
    val forVideo: Look get() = if (light) Dark else this

    val scheme: ColorScheme get() {
        val base = if (light) lightColorScheme() else darkColorScheme()
        return base.copy(
            primary = accent, onPrimary = onAccent, background = page, onBackground = text, surface = card, onSurface = text,
            surfaceVariant = control, onSurfaceVariant = text, surfaceContainer = card, surfaceContainerHigh = card,
            surfaceContainerHighest = control, outline = outline, outlineVariant = line, error = warning,
        )
    }

    /** A name or message color that can be read on this look's cards. */
    fun readable(color: Color): Color = when {
        light -> if (color.luminance() > .28f) lerp(color, Color.Black, .5f) else color
        color.luminance() < .26f -> lerp(color, Color.White, .58f)
        else -> color
    }

    companion object {
        val Dark = Look(
            light = false, page = Color(0xFF101118), card = Color(0xFF1B1D29), control = Color(0xFF242633), controlHover = Color(0xFF373549),
            line = Color(0xFF2D303D), outline = Color(0xFF53546D), text = Color(0xFFF5F5FB), quiet = Color(0xFFB4B5C5),
            accent = Color(0xFFC1ADFF), onAccent = Color(0xFF101118), good = Color(0xFF89DFC7), warning = Color(0xFFFFB9B7),
            highlight = Color(0xFF28233C), glow = Color(0xFF33274F),
        )
        val Black = Dark.copy(
            page = Color.Black, card = Color(0xFF0E0E14), control = Color(0xFF1B1C26), line = Color(0xFF24252F),
            onAccent = Color.Black, highlight = Color(0xFF1A1528), glow = Color(0xFF211837),
        )
        val Light = Look(
            light = true, page = Color(0xFFF6F5FA), card = Color.White, control = Color(0xFFE8E6F1), controlHover = Color(0xFFD8D3EA),
            line = Color(0xFFDEDCE8), outline = Color(0xFF8B8899), text = Color(0xFF1A1B24), quiet = Color(0xFF585A6C),
            accent = Color(0xFF6441C4), onAccent = Color.White, good = Color(0xFF0A5F49), warning = Color(0xFF9C2523),
            highlight = Color(0xFFEAE4FB), glow = Color(0xFFE0D6FB),
        )

        fun of(choice: ThemeChoice, systemDark: Boolean): Look = when (choice) {
            ThemeChoice.System -> if (systemDark) Dark else Light
            ThemeChoice.Dark -> Dark
            ThemeChoice.Black -> Black
            ThemeChoice.Light -> Light
        }
    }
}

internal val LocalLook = staticCompositionLocalOf { Look.Dark }

@Composable
internal fun ThystTheme(choice: ThemeChoice, content: @Composable () -> Unit) {
    val look = Look.of(choice, isSystemInDarkTheme())
    CompositionLocalProvider(LocalLook provides look) { MaterialTheme(colorScheme = look.scheme, content = content) }
}
