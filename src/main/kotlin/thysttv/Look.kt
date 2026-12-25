package thysttv

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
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
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp

enum class ThemeChoice { System, Dark, Black, Light;

    val shown get() = when (this) { System -> tr("System"); Dark -> tr("Dark"); Black -> tr("Black"); Light -> tr("Light") }
}

/** Consistent shape scale across the desktop shell, cards, controls, and overlays. */
internal object ThystShape {
    val xs = RoundedCornerShape(5.dp)
    val inner = RoundedCornerShape(6.dp)
    val sm = RoundedCornerShape(8.dp)
    val md = RoundedCornerShape(9.dp)
    val lg = RoundedCornerShape(10.dp)
    val xl = RoundedCornerShape(12.dp)
    val pill = RoundedCornerShape(50)
}

/** Material's menus and dialogs take the corners of everything else. */
internal val ThystShapes = Shapes(
    extraSmall = ThystShape.lg, small = ThystShape.sm, medium = ThystShape.lg, large = ThystShape.lg, extraLarge = ThystShape.xl,
)

/** Semantic typography scale tuned for desktop readability, tight line heights, and tabular numerals. */
internal object ThystType {
    /** Arabic letters are joined. Closer together, they are also measured too narrow and lose their end. */
    private fun tight(spacing: TextUnit) = if (spokenLanguage == AppLanguage.Arabic) TextUnit.Unspecified else spacing

    val display get() = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 24.sp,
        lineHeight = 30.sp,
        letterSpacing = tight((-0.3).sp),
    )
    val heading get() = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 17.sp,
        lineHeight = 24.sp,
        letterSpacing = tight((-0.2).sp),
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
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontFeatureSettings = "tnum",
    )
    val badge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        fontFeatureSettings = "tnum",
    )
    /** The name of a group. */
    val overline = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    )
    val metric get() = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 24.sp,
        lineHeight = 32.sp,
        letterSpacing = tight((-0.4).sp),
        fontFeatureSettings = "tnum",
    )
    val tabular = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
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
    /** What lies on top of something else: menus, dialogs and the chosen part of a control. */
    val raised: Color,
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
    /** Translucent dark scrim for badges and overlay HUDs on top of media. */
    val scrim: Color = Color(0xCC121114),
    val onScrim: Color = Color(0xFFF7F5F8),
) {
    /** Video and the chat on top of it stay dark, as in a cinema. */
    val forVideo: Look get() = if (light) Dark else this

    val scheme: ColorScheme get() {
        val base = if (light) lightColorScheme() else darkColorScheme()
        return base.copy(
            primary = accent, onPrimary = onAccent, primaryContainer = accentSubtle, onPrimaryContainer = text,
            background = page, onBackground = text, surface = card, onSurface = text,
            surfaceVariant = control, onSurfaceVariant = quiet, surfaceContainer = raised, surfaceContainerHigh = raised,
            surfaceContainerHighest = control, outline = outline, outlineVariant = line, error = warning,
        )
    }

    /** A name or message color that can be read on this look's cards. */
    fun readable(color: Color): Color = when {
        light -> if (color.luminance() > .25f) lerp(color, Color.Black, .5f) else color
        color.luminance() < .26f -> lerp(color, Color.White, .58f)
        else -> color
    }

    companion object {
        val Dark = Look(
            light = false,
            page = Color(0xFF151417),
            sidebar = Color(0xFF242128),
            card = Color(0xFF1D1C20),
            cardHover = Color(0xFF242227),
            raised = Color(0xFF27252B),
            control = Color(0xFF2A282E),
            controlHover = Color(0xFF38353D),
            line = Color(0xFF2B292F),
            outline = Color(0xFF5C5863),
            text = Color(0xFFF2F0F3),
            quiet = Color(0xFFABA7B1),
            accent = Color(0xFFC9B8EE),
            accentSubtle = Color(0xFF342F3D),
            onAccent = Color(0xFF1B181F),
            live = Color(0xFFD92B3C),
            onLive = Color(0xFFFFFFFF),
            good = Color(0xFF8FD9BF),
            warning = Color(0xFFFFB4AE),
        )
        val Black = Dark.copy(
            page = Color.Black,
            sidebar = Color(0xFF121114),
            card = Color(0xFF111013),
            cardHover = Color(0xFF19181B),
            raised = Color(0xFF1B1A1E),
            control = Color(0xFF1F1E22),
            controlHover = Color(0xFF2D2B31),
            line = Color(0xFF232226),
            accentSubtle = Color(0xFF28242F),
        )
        val Light = Look(
            light = true,
            page = Color(0xFFFDFCFB),
            sidebar = Color(0xFFE9E5EA),
            card = Color(0xFFF5F3F5),
            cardHover = Color(0xFFEFECEF),
            raised = Color(0xFFFFFFFF),
            control = Color(0xFFECE9EC),
            controlHover = Color(0xFFDFDBE0),
            line = Color(0xFFE6E2E6),
            outline = Color(0xFF8A8590),
            text = Color(0xFF1E1B22),
            quiet = Color(0xFF5B5661),
            accent = Color(0xFF6243A6),
            accentSubtle = Color(0xFFE7E0F0),
            onAccent = Color(0xFFFFFFFF),
            live = Color(0xFFC92435),
            onLive = Color(0xFFFFFFFF),
            good = Color(0xFF0A5F49),
            warning = Color(0xFF9E2124),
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
        MaterialTheme(colorScheme = look.scheme, typography = ThystType.material, shapes = ThystShapes, content = content)
    }
}
