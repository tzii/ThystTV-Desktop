package thysttv

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Lightweight bundled vector icons drawn cleanly on a 24×24 grid (zero external icon pack bloat). */
internal enum class TIcon {
    Following,
    Channels,
    NewVideos,
    Popular,
    Games,
    Saved,
    History,
    Downloads,
    Stats,
    Settings,
    Shield,
    ShieldOff,
    Search,
    Refresh,
    More,
    Back,
    ChevronDown,
    ChevronRight,
    Menu,
    SidebarToggle,
    Play,
    Pause,
    Replay,
    VolumeHigh,
    VolumeLow,
    VolumeMute,
    Fullscreen,
    FullscreenExit,
    MiniPlayer,
    Chat,
    ChatDock,
    ChatFloat,
    Clock,
    Moon,
    Send,
    Captions,
    EvenSound,
    Sliders,
    ExternalLink,
    Folder,
    User,
    Close,
    Plus,
    Minus,
    Check,
    Record,
    Clip,
    Video,
    Filter,
    Heart,
    HeartFilled,
    Star,
    StarFilled,
    Info,
    Bell,
    BellOff,
    TextSize,
    Tiles,
    TilesFocus,
    Schedule,
    Pin,
    Edit,
}

@Composable
internal fun ThystLogo(modifier: Modifier = Modifier, size: Dp = 22.dp) {
    val look = LocalLook.current
    Canvas(modifier.size(size)) {
        val s = this.size.width
        drawLine(look.accent, Offset(s * .12f, s * .23f), Offset(s * .90f, s * .23f), s * .20f, StrokeCap.Round)
        drawLine(look.accent, Offset(s * .56f, s * .22f), Offset(s * .33f, s * .90f), s * .20f, StrokeCap.Round)
        drawCircle(look.text, s * .115f, Offset(s * .78f, s * .78f))
    }
}

@Composable
internal fun TIconGlyph(
    icon: TIcon,
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
    strokeWidth: Float = 1.8f,
) {
    Canvas(modifier.size(size)) {
        val u = this.size.minDimension / 24f
        val stroke = Stroke(width = strokeWidth * u, cap = StrokeCap.Round, join = StrokeJoin.Round)
        fun line(x1: Float, y1: Float, x2: Float, y2: Float, w: Float = strokeWidth) {
            drawLine(tint, Offset(x1 * u, y1 * u), Offset(x2 * u, y2 * u), w * u, StrokeCap.Round)
        }
        fun rect(x: Float, y: Float, w: Float, h: Float, r: Float = 2f) {
            drawRoundRect(tint, Offset(x * u, y * u), Size(w * u, h * u), CornerRadius(r * u, r * u), style = stroke)
        }
        fun path(filled: Boolean = false, build: Path.() -> Unit) {
            val p = Path().apply(build)
            if (filled) drawPath(p, tint) else drawPath(p, tint, style = stroke)
        }
        when (icon) {
            TIcon.Following, TIcon.Heart, TIcon.HeartFilled -> {
                path(filled = icon == TIcon.HeartFilled) {
                    moveTo(12f * u, 20.2f * u)
                    cubicTo(4.5f * u, 15.2f * u, 3f * u, 11.4f * u, 3f * u, 8.2f * u)
                    cubicTo(3f * u, 5.5f * u, 5.1f * u, 3.8f * u, 7.6f * u, 3.8f * u)
                    cubicTo(9.4f * u, 3.8f * u, 11f * u, 4.8f * u, 12f * u, 6.2f * u)
                    cubicTo(13f * u, 4.8f * u, 14.6f * u, 3.8f * u, 16.4f * u, 3.8f * u)
                    cubicTo(18.9f * u, 3.8f * u, 21f * u, 5.5f * u, 21f * u, 8.2f * u)
                    cubicTo(21f * u, 11.4f * u, 19.5f * u, 15.2f * u, 12f * u, 20.2f * u)
                    close()
                }
            }
            TIcon.Star, TIcon.StarFilled -> {
                path(filled = icon == TIcon.StarFilled) {
                    for (i in 0 until 10) {
                        val angle = Math.PI * i / 5 - Math.PI / 2
                        val reach = if (i % 2 == 0) 9.6f else 4.3f
                        val x = (12f + reach * kotlin.math.cos(angle).toFloat()) * u
                        val y = (12.8f + reach * kotlin.math.sin(angle).toFloat()) * u
                        if (i == 0) moveTo(x, y) else lineTo(x, y)
                    }
                    close()
                }
            }
            TIcon.Channels -> {
                drawCircle(tint, 3.4f * u, Offset(9.5f * u, 8.5f * u), style = stroke)
                path {
                    moveTo(3.5f * u, 19.5f * u)
                    cubicTo(3.5f * u, 15.8f * u, 6.2f * u, 14.2f * u, 9.5f * u, 14.2f * u)
                    cubicTo(12.8f * u, 14.2f * u, 15.5f * u, 15.8f * u, 15.5f * u, 19.5f * u)
                }
                drawCircle(tint, 2.5f * u, Offset(16.8f * u, 9.5f * u), style = stroke)
                path {
                    moveTo(16.8f * u, 14.5f * u)
                    cubicTo(19f * u, 14.6f * u, 20.8f * u, 16f * u, 20.8f * u, 19.2f * u)
                }
            }
            TIcon.NewVideos, TIcon.Video -> {
                rect(3f, 5.5f, 18f, 13f, 2.5f)
                path(filled = true) {
                    moveTo(10f * u, 9.2f * u)
                    lineTo(15.2f * u, 12f * u)
                    lineTo(10f * u, 14.8f * u)
                    close()
                }
            }
            TIcon.Popular -> {
                path {
                    moveTo(12.5f * u, 3f * u)
                    cubicTo(13.2f * u, 6.5f * u, 17.5f * u, 8.4f * u, 17.5f * u, 13.6f * u)
                    cubicTo(17.5f * u, 17.4f * u, 15f * u, 20.5f * u, 11.8f * u, 20.5f * u)
                    cubicTo(8.5f * u, 20.5f * u, 6.2f * u, 17.8f * u, 6.2f * u, 14.4f * u)
                    cubicTo(6.2f * u, 11.4f * u, 7.8f * u, 9.2f * u, 9.4f * u, 7.6f * u)
                    cubicTo(9.3f * u, 9.6f * u, 10.6f * u, 10.4f * u, 11.2f * u, 10.4f * u)
                    cubicTo(11f * u, 7.6f * u, 11.8f * u, 4.9f * u, 12.5f * u, 3f * u)
                    close()
                }
            }
            TIcon.Games -> {
                rect(3.5f, 3.5f, 7.2f, 7.2f, 1.8f)
                rect(13.3f, 3.5f, 7.2f, 7.2f, 1.8f)
                rect(3.5f, 13.3f, 7.2f, 7.2f, 1.8f)
                rect(13.3f, 13.3f, 7.2f, 7.2f, 1.8f)
            }
            TIcon.Saved -> {
                path {
                    moveTo(6f * u, 4f * u)
                    lineTo(18f * u, 4f * u)
                    lineTo(18f * u, 20.2f * u)
                    lineTo(12f * u, 16f * u)
                    lineTo(6f * u, 20.2f * u)
                    close()
                }
            }
            TIcon.History, TIcon.Clock -> {
                drawCircle(tint, 8.5f * u, Offset(12f * u, 12f * u), style = stroke)
                line(12f, 7.2f, 12f, 12.2f)
                line(12f, 12.2f, 15.6f, 14.2f)
            }
            TIcon.Schedule -> {
                drawRoundRect(tint, Offset(4f * u, 5.5f * u), Size(16f * u, 14.5f * u), CornerRadius(2.5f * u), style = stroke)
                line(4.5f, 10f, 19.5f, 10f)
                line(8.5f, 3.5f, 8.5f, 7f)
                line(15.5f, 3.5f, 15.5f, 7f)
            }
            TIcon.Info -> {
                drawCircle(tint, 8.5f * u, Offset(12f * u, 12f * u), style = stroke)
                line(12f, 11.2f, 12f, 16.2f)
                drawCircle(tint, 1.15f * u, Offset(12f * u, 8f * u))
            }
            TIcon.Bell, TIcon.BellOff -> {
                path {
                    moveTo(5f * u, 17f * u)
                    cubicTo(6.8f * u, 15f * u, 6.6f * u, 13f * u, 6.6f * u, 10f * u)
                    cubicTo(6.6f * u, 6.6f * u, 9f * u, 4.4f * u, 12f * u, 4.4f * u)
                    cubicTo(15f * u, 4.4f * u, 17.4f * u, 6.6f * u, 17.4f * u, 10f * u)
                    cubicTo(17.4f * u, 13f * u, 17.2f * u, 15f * u, 19f * u, 17f * u)
                    close()
                }
                line(10.4f, 20.2f, 13.6f, 20.2f)
                if (icon == TIcon.BellOff) line(4f, 4f, 20f, 20.5f)
            }
            TIcon.Moon -> {
                path {
                    moveTo(19.5f * u, 14.2f * u)
                    cubicTo(18.2f * u, 17.5f * u, 14.7f * u, 19.8f * u, 10.9f * u, 19.3f * u)
                    cubicTo(6.9f * u, 18.8f * u, 4.1f * u, 15.2f * u, 4.6f * u, 11.2f * u)
                    cubicTo(5f * u, 7.6f * u, 7.9f * u, 4.9f * u, 11.4f * u, 4.6f * u)
                    cubicTo(9.8f * u, 7.2f * u, 10.2f * u, 10.7f * u, 12.5f * u, 12.8f * u)
                    cubicTo(14.5f * u, 14.6f * u, 17.2f * u, 15.1f * u, 19.5f * u, 14.2f * u)
                    close()
                }
            }
            TIcon.Send -> {
                path(filled = false) {
                    moveTo(20.5f * u, 3.8f * u)
                    lineTo(10.6f * u, 13.7f * u)
                }
                path(filled = false) {
                    moveTo(20.5f * u, 3.8f * u)
                    lineTo(14.2f * u, 20.5f * u)
                    lineTo(10.6f * u, 13.7f * u)
                    lineTo(3.8f * u, 10.1f * u)
                    close()
                }
            }
            TIcon.Downloads -> {
                line(12f, 4f, 12f, 15f)
                path {
                    moveTo(7.5f * u, 11.2f * u)
                    lineTo(12f * u, 15.8f * u)
                    lineTo(16.5f * u, 11.2f * u)
                }
                path {
                    moveTo(4.5f * u, 17f * u)
                    lineTo(4.5f * u, 19.5f * u)
                    lineTo(19.5f * u, 19.5f * u)
                    lineTo(19.5f * u, 17f * u)
                }
            }
            TIcon.Stats -> {
                line(5.5f, 19.5f, 5.5f, 13.5f, 2.4f)
                line(10f, 19.5f, 10f, 8.5f, 2.4f)
                line(14.5f, 19.5f, 14.5f, 11.5f, 2.4f)
                line(19f, 19.5f, 19f, 5f, 2.4f)
            }
            TIcon.Settings -> {
                drawCircle(tint, 3.2f * u, Offset(12f * u, 12f * u), style = stroke)
                drawCircle(tint, 7.2f * u, Offset(12f * u, 12f * u), style = stroke)
                for (i in 0 until 8) {
                    val angle = i * Math.PI / 4.0
                    val cos = kotlin.math.cos(angle).toFloat()
                    val sin = kotlin.math.sin(angle).toFloat()
                    line(12f + cos * 7.2f, 12f + sin * 7.2f, 12f + cos * 9.5f, 12f + sin * 9.5f, 2.1f)
                }
            }
            TIcon.Shield, TIcon.ShieldOff -> {
                path {
                    moveTo(12f * u, 3.2f * u)
                    lineTo(19.2f * u, 6.2f * u)
                    lineTo(19.2f * u, 11.8f * u)
                    cubicTo(19.2f * u, 16.4f * u, 16.1f * u, 19.5f * u, 12f * u, 21f * u)
                    cubicTo(7.9f * u, 19.5f * u, 4.8f * u, 16.4f * u, 4.8f * u, 11.8f * u)
                    lineTo(4.8f * u, 6.2f * u)
                    close()
                }
                if (icon == TIcon.ShieldOff) line(4.5f, 4.5f, 19.5f, 19.5f)
            }
            TIcon.Search -> {
                drawCircle(tint, 6.6f * u, Offset(10.6f * u, 10.6f * u), style = stroke)
                line(15.6f, 15.6f, 20.2f, 20.2f)
            }
            TIcon.Refresh, TIcon.Replay -> {
                drawArc(
                    tint, -130f, 300f, false,
                    Offset(4.2f * u, 4.2f * u), Size(15.6f * u, 15.6f * u),
                    style = stroke,
                )
                line(6.6f, 2.5f, 6.6f, 7.2f)
                line(6.6f, 7.2f, 11.3f, 7.2f)
            }
            TIcon.More -> {
                drawCircle(tint, 1.55f * u, Offset(6f * u, 12f * u))
                drawCircle(tint, 1.55f * u, Offset(12f * u, 12f * u))
                drawCircle(tint, 1.55f * u, Offset(18f * u, 12f * u))
            }
            TIcon.Back -> {
                line(5f, 12f, 19f, 12f)
                path {
                    moveTo(11f * u, 6f * u)
                    lineTo(5f * u, 12f * u)
                    lineTo(11f * u, 18f * u)
                }
            }
            TIcon.ChevronDown -> {
                path {
                    moveTo(6.5f * u, 9.2f * u)
                    lineTo(12f * u, 14.8f * u)
                    lineTo(17.5f * u, 9.2f * u)
                }
            }
            TIcon.ChevronRight -> {
                path {
                    moveTo(9.2f * u, 6.5f * u)
                    lineTo(14.8f * u, 12f * u)
                    lineTo(9.2f * u, 17.5f * u)
                }
            }
            TIcon.Menu -> {
                line(4.5f, 7f, 19.5f, 7f)
                line(4.5f, 12f, 19.5f, 12f)
                line(4.5f, 17f, 19.5f, 17f)
            }
            TIcon.SidebarToggle -> {
                rect(3.5f, 4.5f, 17f, 15f, 2.4f)
                line(9.2f, 4.8f, 9.2f, 19.2f)
            }
            TIcon.Play -> {
                path(filled = true) {
                    moveTo(6.8f * u, 4.4f * u)
                    lineTo(19.4f * u, 12f * u)
                    lineTo(6.8f * u, 19.6f * u)
                    close()
                }
            }
            TIcon.Pause -> {
                line(8.2f, 5.5f, 8.2f, 18.5f, 3.2f)
                line(15.8f, 5.5f, 15.8f, 18.5f, 3.2f)
            }
            TIcon.VolumeHigh, TIcon.VolumeLow, TIcon.VolumeMute -> {
                path(filled = true) {
                    moveTo(3.2f * u, 9.2f * u)
                    lineTo(7.4f * u, 9.2f * u)
                    lineTo(12.2f * u, 5f * u)
                    lineTo(12.2f * u, 19f * u)
                    lineTo(7.4f * u, 14.8f * u)
                    lineTo(3.2f * u, 14.8f * u)
                    close()
                }
                if (icon == TIcon.VolumeMute) {
                    line(15.8f, 9.2f, 20.6f, 14.8f)
                    line(20.6f, 9.2f, 15.8f, 14.8f)
                } else {
                    val radii = if (icon == TIcon.VolumeLow) listOf(4.2f) else listOf(4.2f, 7.6f)
                    for (r in radii) {
                        drawArc(
                            tint, -42f, 84f, false,
                            Offset((12.4f - r) * u, (12f - r) * u), Size(2f * r * u, 2f * r * u),
                            style = stroke,
                        )
                    }
                }
            }
            TIcon.Fullscreen, TIcon.FullscreenExit -> {
                val a = if (icon == TIcon.Fullscreen) 4.2f else 9f
                val b = if (icon == TIcon.Fullscreen) 9.2f else 4.2f
                for (x in listOf(a, 24f - a)) for (y in listOf(a, 24f - a)) {
                    line(x, y, if (x == a) b else 24f - b, y)
                    line(x, y, x, if (y == a) b else 24f - b)
                }
            }
            TIcon.MiniPlayer -> {
                rect(3f, 5f, 18f, 14f, 2.2f)
                drawRoundRect(tint, Offset(11.6f * u, 11.4f * u), Size(7.4f * u, 5.4f * u), CornerRadius(1.2f * u))
            }
            TIcon.Chat -> {
                path {
                    moveTo(4.2f * u, 6.2f * u)
                    lineTo(19.8f * u, 6.2f * u)
                    lineTo(19.8f * u, 16.4f * u)
                    lineTo(10.5f * u, 16.4f * u)
                    lineTo(6.2f * u, 20f * u)
                    lineTo(6.2f * u, 16.4f * u)
                    lineTo(4.2f * u, 16.4f * u)
                    close()
                }
            }
            TIcon.ChatDock -> {
                rect(3.5f, 4.5f, 17f, 15f, 2.4f)
                line(14.8f, 4.8f, 14.8f, 19.2f)
            }
            TIcon.ChatFloat -> {
                rect(3.5f, 4.5f, 17f, 15f, 2.4f)
                drawRoundRect(tint, Offset(12.2f * u, 7.6f * u), Size(6f * u, 8.8f * u), CornerRadius(1.3f * u))
            }
            TIcon.Tiles -> {
                rect(3.5f, 4.5f, 17f, 15f, 2.4f)
                line(12f, 4.8f, 12f, 19.2f)
                line(3.8f, 12f, 20.2f, 12f)
            }
            TIcon.TilesFocus -> {
                rect(3.5f, 4.5f, 17f, 15f, 2.4f)
                line(14.8f, 4.8f, 14.8f, 19.2f)
                line(15f, 12f, 20.2f, 12f)
            }
            TIcon.TextSize -> {
                // "Aa"
                line(2.5f, 18.5f, 7.7f, 5.5f)
                line(7.7f, 5.5f, 12.9f, 18.5f)
                line(4.4f, 14f, 11f, 14f)
                drawCircle(tint, 2.9f * u, Offset(18f * u, 15.4f * u), style = stroke)
                line(20.9f, 12.2f, 20.9f, 18.5f)
            }
            TIcon.Captions -> {
                rect(3f, 5.5f, 18f, 13f, 2.4f)
                line(7f, 10.5f, 10.2f, 10.5f)
                line(7f, 13.8f, 11.5f, 13.8f)
                line(13.8f, 10.5f, 17f, 10.5f)
                line(14.2f, 13.8f, 17f, 13.8f)
            }
            TIcon.EvenSound -> {
                line(5f, 10f, 5f, 14f, 2.1f)
                line(9.5f, 6.5f, 9.5f, 17.5f, 2.1f)
                line(14.5f, 8.2f, 14.5f, 15.8f, 2.1f)
                line(19f, 5f, 19f, 19f, 2.1f)
            }
            TIcon.Sliders, TIcon.Filter -> {
                line(4.5f, 7f, 19.5f, 7f)
                line(4.5f, 12f, 19.5f, 12f)
                line(4.5f, 17f, 19.5f, 17f)
                drawCircle(tint, 2.1f * u, Offset(9f * u, 7f * u))
                drawCircle(tint, 2.1f * u, Offset(15.5f * u, 12f * u))
                drawCircle(tint, 2.1f * u, Offset(10.5f * u, 17f * u))
            }
            TIcon.ExternalLink -> {
                path {
                    moveTo(14.5f * u, 4.5f * u)
                    lineTo(19.5f * u, 4.5f * u)
                    lineTo(19.5f * u, 9.5f * u)
                }
                line(11.5f, 12.5f, 19.2f, 4.8f)
                path {
                    moveTo(18f * u, 13.5f * u)
                    lineTo(18f * u, 19.2f * u)
                    lineTo(4.8f * u, 19.2f * u)
                    lineTo(4.8f * u, 6f * u)
                    lineTo(10.5f * u, 6f * u)
                }
            }
            TIcon.Folder -> {
                path {
                    moveTo(3.5f * u, 6.5f * u)
                    lineTo(9.5f * u, 6.5f * u)
                    lineTo(11.5f * u, 8.8f * u)
                    lineTo(20.5f * u, 8.8f * u)
                    lineTo(20.5f * u, 18.5f * u)
                    lineTo(3.5f * u, 18.5f * u)
                    close()
                }
            }
            TIcon.User -> {
                drawCircle(tint, 3.8f * u, Offset(12f * u, 8.2f * u), style = stroke)
                path {
                    moveTo(5f * u, 19.5f * u)
                    cubicTo(5f * u, 15.5f * u, 8f * u, 14f * u, 12f * u, 14f * u)
                    cubicTo(16f * u, 14f * u, 19f * u, 15.5f * u, 19f * u, 19.5f * u)
                }
            }
            TIcon.Close -> {
                line(6.2f, 6.2f, 17.8f, 17.8f)
                line(17.8f, 6.2f, 6.2f, 17.8f)
            }
            TIcon.Plus -> {
                line(5.5f, 12f, 18.5f, 12f)
                line(12f, 5.5f, 12f, 18.5f)
            }
            TIcon.Minus -> {
                line(5.5f, 12f, 18.5f, 12f)
            }
            TIcon.Check -> {
                path {
                    moveTo(5.2f * u, 12.6f * u)
                    lineTo(9.8f * u, 17.2f * u)
                    lineTo(18.8f * u, 7.2f * u)
                }
            }
            TIcon.Record -> {
                drawCircle(tint, 7.5f * u, Offset(12f * u, 12f * u), style = stroke)
                drawCircle(tint, 3.6f * u, Offset(12f * u, 12f * u))
            }
            TIcon.Clip -> {
                rect(3.5f, 5.5f, 17f, 13f, 2.2f)
                line(3.8f, 9.8f, 20.2f, 9.8f)
                line(8.2f, 5.8f, 10.2f, 9.8f)
                line(13.8f, 5.8f, 15.8f, 9.8f)
            }
            TIcon.Pin -> {
                path {
                    moveTo(14.5f * u, 3.8f * u)
                    lineTo(20.2f * u, 9.5f * u)
                    lineTo(18.6f * u, 11.1f * u)
                    lineTo(15.2f * u, 11.8f * u)
                    lineTo(13.6f * u, 15.6f * u)
                    lineTo(8.4f * u, 10.4f * u)
                    lineTo(12.2f * u, 8.8f * u)
                    lineTo(12.9f * u, 5.4f * u)
                    close()
                }
                line(11f, 13f, 4.2f, 19.8f)
            }
            TIcon.Edit -> {
                path {
                    moveTo(16.2f * u, 4.2f * u)
                    lineTo(19.8f * u, 7.8f * u)
                    lineTo(8.6f * u, 19f * u)
                    lineTo(4.4f * u, 19.6f * u)
                    lineTo(5f * u, 15.4f * u)
                    close()
                }
                line(13.8f, 6.6f, 17.4f, 10.2f)
            }
        }
    }
}
