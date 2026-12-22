package thysttv

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

enum class ThemeChoice { System, Dark, Black, Light }

/** Consistent shape scale across the desktop shell, cards, controls, and overlays. */
internal object ThystShape {
    val xs = RoundedCornerShape(5.dp)
    val sm = RoundedCornerShape(8.dp)
    val md = RoundedCornerShape(10.dp)
    val lg = RoundedCornerShape(14.dp)
    val xl = RoundedCornerShape(18.dp)
    val pill = RoundedCornerShape(50)
}

/** Semantic typography scale tuned for desktop readability, tight line heights, and tabular numerals. */
internal object ThystType {
    val display = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 24.sp,
        lineHeight = 30.sp,
        letterSpacing = (-0.3).sp,
    )
    val heading = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 18.sp,
        lineHeight = 24.sp,
        letterSpacing = (-0.2).sp,
    )
    val title = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
        lineHeight = 20.sp,
    )
    val cardTitle = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 19.sp,
    )
    val body = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 13.5.sp,
        lineHeight = 19.sp,
    )
    val bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 12.5.sp,
        lineHeight = 17.sp,
    )
    val label = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 12.5.sp,
        lineHeight = 16.sp,
    )
    val caption = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontFeatureSettings = "tnum",
    )
    val badge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 10.5.sp,
        lineHeight = 13.sp,
        letterSpacing = 0.5.sp,
        fontFeatureSettings = "tnum",
    )
    val overline = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 10.5.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.9.sp,
    )
    val metric = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 26.sp,
        lineHeight = 32.sp,
        letterSpacing = (-0.4).sp,
        fontFeatureSettings = "tnum",
    )
    val tabular = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontFeatureSettings = "tnum",
    )

    val material = Typography(
        headlineMedium = display,
        headlineSmall = heading,
        titleLarge = heading,
        titleMedium = title,
        titleSmall = cardTitle,
        bodyLarge = body,
        bodyMedium = body,
        bodySmall = bodySmall,
        labelLarge = label,
        labelMedium = caption,
        labelSmall = overline,
    )
}

/** The app's semantic color tokens. */
internal data class Look(
    val light: Boolean,
    val page: Color,
    /** The frame around the page: title bar, sidebar and the player's controls. */
    val sidebar: Color,
    val card: Color,
    val cardHover: Color,
    val control: Color,
    val controlHover: Color,
    /** Thin lines between things, and the stronger ones around an input field. */
    val line: Color,
    val outline: Color,
    val text: Color,
    val quiet: Color,
    val accent: Color,
    val accentSubtle: Color,
    val onAccent: Color,
    val live: Color,
    val onLive: Color,
    val good: Color,
    val warning: Color,
    /** A card that stands out, and the start of its gradient. */
    val highlight: Color,
    val glow: Color,
    /** Translucent dark scrim for badges and overlay HUDs on top of media. */
    val scrim: Color = Color(0xD90A0B12),
    val onScrim: Color = Color(0xFFF6F7FC),
) {
    /** Video and the chat on top of it stay dark, as in a cinema. */
    val forVideo: Look get() = if (light) Dark else this

    val scheme: ColorScheme get() {
        val base = if (light) lightColorScheme() else darkColorScheme()
        return base.copy(
            primary = accent, onPrimary = onAccent, primaryContainer = accentSubtle, onPrimaryContainer = text,
            background = page, onBackground = text, surface = card, onSurface = text,
            surfaceVariant = control, onSurfaceVariant = quiet, surfaceContainer = card, surfaceContainerHigh = cardHover,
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
            light = false,
            page = Color(0xFF0E0F16),
            sidebar = Color(0xFF181427),
            card = Color(0xFF181A26),
            cardHover = Color(0xFF1F2232),
            control = Color(0xFF232636),
            controlHover = Color(0xFF30344A),
            line = Color(0xFF272B3C),
            outline = Color(0xFF4A4E68),
            text = Color(0xFFF4F5FA),
            quiet = Color(0xFFA7ABC0),
            accent = Color(0xFFC2AEFF),
            accentSubtle = Color(0xFF251F3E),
            onAccent = Color(0xFF0E0F16),
            live = Color(0xFFD92B3C),
            onLive = Color(0xFFFFFFFF),
            good = Color(0xFF7BE0C4),
            warning = Color(0xFFFFB2B4),
            highlight = Color(0xFF231E3A),
            glow = Color(0xFF2E244D),
        )
        val Black = Dark.copy(
            page = Color.Black,
            sidebar = Color(0xFF0C0A14),
            card = Color(0xFF0E0F15),
            cardHover = Color(0xFF161822),
            control = Color(0xFF1A1C27),
            controlHover = Color(0xFF272A3A),
            line = Color(0xFF222430),
            onAccent = Color.Black,
            accentSubtle = Color(0xFF1B1530),
            highlight = Color(0xFF19142B),
            glow = Color(0xFF22193A),
        )
        val Light = Look(
            light = true,
            page = Color(0xFFF5F4FA),
            sidebar = Color(0xFFE4DDF6),
            card = Color(0xFFFFFFFF),
            cardHover = Color(0xFFF7F5FC),
            control = Color(0xFFE6E3F0),
            controlHover = Color(0xFFD7D2E9),
            line = Color(0xFFDDDCE8),
            outline = Color(0xFF8A889B),
            text = Color(0xFF181924),
            quiet = Color(0xFF535568),
            accent = Color(0xFF613EC2),
            accentSubtle = Color(0xFFEBE4FC),
            onAccent = Color(0xFFFFFFFF),
            live = Color(0xFFC92435),
            onLive = Color(0xFFFFFFFF),
            good = Color(0xFF0A5F49),
            warning = Color(0xFF9E2124),
            highlight = Color(0xFFEAE4FB),
            glow = Color(0xFFDFD5FA),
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
    CompositionLocalProvider(LocalLook provides look, LocalContentColor provides look.text) {
        MaterialTheme(colorScheme = look.scheme, typography = ThystType.material, content = content)
    }
}
