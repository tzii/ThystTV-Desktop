package thysttv

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.TooltipPlacement
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.roundToInt

internal enum class ButtonVariant { Primary, Secondary, Subtle, Ghost, Danger }

/** Unified desktop button primitive with clear visual hierarchy (no competing button walls). */
@Composable
internal fun TButton(
    label: String,
    variant: ButtonVariant = ButtonVariant.Secondary,
    modifier: Modifier = Modifier,
    icon: TIcon? = null,
    trailingIcon: TIcon? = null,
    active: Boolean = false,
    compact: Boolean = false,
    enabled: Boolean = true,
    description: String? = null,
    shape: Shape = ThystShape.sm,
    onClick: () -> Unit,
) {
    val look = LocalLook.current
    val source = remember { MutableInteractionSource() }
    val hover by source.collectIsHoveredAsState()
    val focus by source.collectIsFocusedAsState()
    val effectiveVariant = if (active && variant == ButtonVariant.Secondary) ButtonVariant.Primary else variant

    val background = when (effectiveVariant) {
        // Ink on paper: the accent stays for what is chosen or running.
        ButtonVariant.Primary -> if (hover) look.text.copy(alpha = 0.88f) else look.text
        ButtonVariant.Secondary -> if (hover || focus) look.controlHover else look.control
        ButtonVariant.Subtle -> when {
            active -> look.accentSubtle
            // Lies on the page as well as on the frame.
            hover || focus -> look.text.copy(alpha = .12f)
            else -> look.text.copy(alpha = .07f)
        }
        ButtonVariant.Ghost -> when {
            active -> look.accentSubtle
            hover || focus -> look.text.copy(alpha = .09f)
            else -> Color.Transparent
        }
        ButtonVariant.Danger -> if (hover) look.live.copy(alpha = 0.9f) else look.live
    }
    val contentColor = when (effectiveVariant) {
        ButtonVariant.Primary -> look.page
        ButtonVariant.Danger -> look.onLive
        ButtonVariant.Subtle, ButtonVariant.Ghost -> if (active) look.accent else look.text
        ButtonVariant.Secondary -> look.text
    }
    val hPad = if (compact) 9.dp else 12.dp
    val vPad = if (compact) 6.dp else 7.dp

    Row(
        modifier
            .clip(shape)
            .background(if (enabled) background else background.copy(alpha = 0.45f))
            .then(if (focus) Modifier.border(1.5.dp, look.accent, shape) else Modifier)
            .semantics {
                if (active) selected = true
                if (description != null) contentDescription = description
            }
            .pointerHoverIcon(if (enabled) PointerIcon.Hand else PointerIcon.Default)
            .clickable(interactionSource = source, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = hPad, vertical = vPad),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
    ) {
        icon?.let { TIconGlyph(it, contentColor, size = if (compact) 14.dp else 15.dp) }
        Text(
            label,
            color = if (enabled) contentColor else contentColor.copy(alpha = 0.5f),
            style = if (compact) ThystType.caption.copy(fontWeight = FontWeight.SemiBold) else ThystType.label,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        trailingIcon?.let { TIconGlyph(it, contentColor.copy(alpha = 0.8f), size = 13.dp) }
    }
}

/** Crisp icon-only button for top bars, media transport, and card overflow actions. */
@Composable
internal fun TIconButton(
    icon: TIcon,
    contentDescription: String,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    highlight: Boolean = false,
    tint: Color? = null,
    size: Dp = 34.dp,
    iconSize: Dp = 17.dp,
    strokeWidth: Float = 1.9f,
    shape: Shape = ThystShape.sm,
    onClick: () -> Unit,
) {
    val look = LocalLook.current
    val source = remember { MutableInteractionSource() }
    val hover by source.collectIsHoveredAsState()
    val focus by source.collectIsFocusedAsState()
    val bg = when {
        highlight -> if (hover) look.text.copy(alpha = 0.88f) else look.text
        active -> look.accentSubtle
        hover || focus -> look.text.copy(alpha = .09f)
        else -> Color.Transparent
    }
    val fg = tint ?: when {
        highlight -> look.page
        active -> look.accent
        else -> look.text
    }
    Box(
        modifier
            .size(size)
            .clip(shape)
            .background(bg)
            .then(if (focus) Modifier.border(1.5.dp, look.accent, shape) else Modifier)
            .semantics {
                this.contentDescription = contentDescription
                if (active) selected = true
            }
            .pointerHoverIcon(PointerIcon.Hand)
            .clickable(interactionSource = source, indication = null, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        TIconGlyph(icon, fg, size = iconSize, strokeWidth = strokeWidth)
    }
}

/** Single-track segmented picker for mutually exclusive choices (tabs, theme, time range, chat mode). */
@Composable
internal fun <T> TSegmentedControl(
    options: List<T>,
    selected: T,
    label: (T) -> String,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    fillWidth: Boolean = false,
    onSelect: (T) -> Unit,
) {
    val look = LocalLook.current
    Row(
        modifier
            .clip(ThystShape.sm)
            .background(look.text.copy(alpha = .08f))
            .padding(2.dp)
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        options.forEach { option ->
            val isSelected = option == selected
            val source = remember { MutableInteractionSource() }
            val hover by source.collectIsHoveredAsState()
            val focus by source.collectIsFocusedAsState()
            val bg = when {
                isSelected -> if (look.light) look.raised else Color.White.copy(alpha = .14f)
                hover -> look.controlHover.copy(alpha = 0.6f)
                else -> Color.Transparent
            }
            Box(
                Modifier
                    .then(if (fillWidth) Modifier.weight(1f) else Modifier)
                    .clip(RoundedCornerShape(6.dp))
                    .background(bg)
                    .then(if (focus) Modifier.border(1.5.dp, look.accent, RoundedCornerShape(6.dp)) else Modifier)
                    .pointerHoverIcon(PointerIcon.Hand)
                    .selectable(
                        selected = isSelected,
                        interactionSource = source,
                        indication = null,
                        role = Role.RadioButton,
                        onClick = { onSelect(option) },
                    )
                    .padding(horizontal = if (compact) 8.dp else 11.dp, vertical = if (compact) 4.dp else 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label(option),
                    color = if (isSelected) look.text else look.quiet,
                    style = if (compact) ThystType.caption.copy(fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal)
                    else ThystType.label.copy(fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * Sleek desktop slider with a single thin track and crisp circular thumb (no Material 3 end-stop dots).
 * Supports tap-to-seek and smooth horizontal dragging.
 */
@Composable
internal fun TSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    onValueChangeFinished: (() -> Unit)? = null,
    activeColor: Color = LocalLook.current.accent,
    trackColor: Color = LocalLook.current.outline.copy(alpha = 0.45f),
    thumbColor: Color = if (LocalLook.current.light) LocalLook.current.accent else Color.White,
    height: Dp = 24.dp,
    /** Optional normalized 0..1 chapter boundary positions drawn as crisp ticks along the seek bar. */
    markers: List<Float> = emptyList(),
    /** Heights from 0 to 1, drawn above the bar from its start to its end. The bar is then at the bottom. */
    curve: List<Float> = emptyList(),
    /** Where on the bar the curve ends, when there is more now than it knows about. */
    curveEnd: Float = 1f,
    /** Points of the curve to look at, as parts of the bar's length. */
    peaks: List<Float> = emptyList(),
    /** Where the pointer is on the bar, as a part of its length, or null once it has left. */
    onHover: ((Float?) -> Unit)? = null,
) {
    val span = (valueRange.endInclusive - valueRange.start).takeIf { it > 0f } ?: 1f
    val fraction = ((value - valueRange.start) / span).coerceIn(0f, 1f)
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var dragging by remember { mutableStateOf(false) }
    val latestOnChange by rememberUpdatedState(onValueChange)
    val latestOnFinished by rememberUpdatedState(onValueChangeFinished)
    val latestOnHover by rememberUpdatedState(onHover)

    fun fractionToValue(f: Float) = valueRange.start + f.coerceIn(0f, 1f) * span

    Canvas(
        modifier
            .height(height)
            .pointerHoverIcon(PointerIcon.Hand)
            .hoverable(interaction)
            .then(if (onHover == null) Modifier else Modifier.pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val pad = 7.dp.toPx()
                        latestOnHover?.invoke(if (event.type == PointerEventType.Exit) null
                            else event.changes.firstOrNull()?.let { ((it.position.x - pad) / (size.width - pad * 2).coerceAtLeast(1f)).coerceIn(0f, 1f) })
                    }
                }
            })
            .pointerInput(valueRange) {
                detectTapGestures { offset ->
                    val pad = 7.dp.toPx()
                    val usable = (size.width - pad * 2).coerceAtLeast(1f)
                    val target = ((offset.x - pad) / usable).coerceIn(0f, 1f)
                    latestOnChange(fractionToValue(target))
                    latestOnFinished?.invoke()
                }
            }
            .pointerInput(valueRange) {
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        dragging = true
                        val pad = 7.dp.toPx()
                        val usable = (size.width - pad * 2).coerceAtLeast(1f)
                        latestOnChange(fractionToValue((offset.x - pad) / usable))
                    },
                    onDragEnd = {
                        dragging = false
                        latestOnFinished?.invoke()
                    },
                    onDragCancel = {
                        dragging = false
                        latestOnFinished?.invoke()
                    },
                ) { change, _ ->
                    change.consume()
                    val pad = 7.dp.toPx()
                    val usable = (size.width - pad * 2).coerceAtLeast(1f)
                    latestOnChange(fractionToValue((change.position.x - pad) / usable))
                }
            },
    ) {
        val pad = 7.dp.toPx()
        val trackHeight = if (hovered || dragging) 5.dp.toPx() else 3.5.dp.toPx()
        val cy = if (curve.isEmpty()) size.height / 2f else size.height - 12.dp.toPx()
        val startX = pad
        val endX = (size.width - pad).coerceAtLeast(startX + 1f)
        val width = endX - startX
        val activeX = startX + width * fraction

        if (curve.size > 1) {
            val floor = cy - trackHeight / 2f - 2.dp.toPx()
            val room = floor - 4.dp.toPx()
            val reach = width * curveEnd.coerceIn(0.01f, 1f)
            fun at(i: Int) = Offset(startX + reach * i / (curve.size - 1), floor - room * curve[i].coerceIn(0f, 1f))
            val shape = Path().apply {
                moveTo(startX, floor)
                for (i in curve.indices) at(i).let { lineTo(it.x, it.y) }
                lineTo(startX + reach, floor)
                close()
            }
            drawPath(shape, trackColor)
            clipRect(right = activeX) { drawPath(shape, activeColor.copy(alpha = .55f)) }
            for (peak in peaks) {
                val i = (width * peak / reach * (curve.size - 1)).roundToInt().coerceIn(curve.indices)
                drawCircle(thumbColor, 2.dp.toPx(), Offset(startX + width * peak.coerceIn(0f, 1f), (at(i).y - 1.dp.toPx()).coerceAtLeast(2.dp.toPx())))
            }
        }
        drawRoundRect(
            color = trackColor,
            topLeft = Offset(startX, cy - trackHeight / 2f),
            size = Size(width, trackHeight),
            cornerRadius = CornerRadius(trackHeight / 2f),
        )
        if (fraction > 0f) {
            drawRoundRect(
                color = activeColor,
                topLeft = Offset(startX, cy - trackHeight / 2f),
                size = Size((activeX - startX).coerceAtLeast(trackHeight), trackHeight),
                cornerRadius = CornerRadius(trackHeight / 2f),
            )
        }
        // Crisp chapter boundary notches visible on both played and unplayed track segments
        for (marker in markers) {
            if (marker in 0.01f..0.99f) {
                val mx = startX + width * marker
                drawRect(
                    color = Color(0xFF0A0B12),
                    topLeft = Offset(mx - 2.dp.toPx(), cy - trackHeight / 2f - 1.5.dp.toPx()),
                    size = Size(4.dp.toPx(), trackHeight + 3.dp.toPx()),
                )
                drawRect(
                    color = Color.White.copy(alpha = 0.80f),
                    topLeft = Offset(mx - 0.9.dp.toPx(), cy - trackHeight / 2f - 1.dp.toPx()),
                    size = Size(1.8.dp.toPx(), trackHeight + 2.dp.toPx()),
                )
            }
        }
        val thumbRadius = if (dragging) 7.dp.toPx() else if (hovered) 6.dp.toPx() else 5.dp.toPx()
        drawCircle(thumbColor, thumbRadius, Offset(activeX, cy))
    }
}

/** Says that something is live. Red is only for this, so a dot is enough. */
@Composable
internal fun TLiveBadge(
    text: String = tr("Live"),
    modifier: Modifier = Modifier,
) {
    val look = LocalLook.current
    Row(
        modifier.clip(ThystShape.xs).background(look.control).padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(Modifier.size(6.dp).background(if (look.light) look.live else LiveDot, CircleShape))
        Text(text, color = look.text, style = ThystType.badge, maxLines = 1)
    }
}

/** What there is to know about a picture, on the picture: viewers, length or what kind of video it is. */
@Composable
internal fun TMediaPill(
    text: String,
    modifier: Modifier = Modifier,
    live: Boolean = false,
) {
    val look = LocalLook.current
    Row(
        modifier.clip(ThystShape.xs).background(look.scrim)
            // The dot says it to the eye only.
            .then(if (live && text != tr("Live")) Modifier.semantics { contentDescription = tr("Live, {0}", text) } else Modifier)
            .padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (live) Box(Modifier.size(6.dp).background(LiveDot, CircleShape))
        Text(text, color = look.onScrim, style = ThystType.badge, maxLines = 1)
    }
}

/** Brighter than the red behind white text, to be seen when it is this small. */
private val LiveDot = Color(0xFFFF4D5E)

/** Deterministic monogram avatar for channels when Twitch profile images are absent or offline. */
private val AvatarPalette = listOf(
    Color(0xFF6B4FE0),
    Color(0xFF2E8A99),
    Color(0xFFB84D7E),
    Color(0xFF3E6FD4),
    Color(0xFF2F8F6B),
    Color(0xFFC46A3C),
)

@Composable
internal fun TChannelAvatar(
    name: String,
    modifier: Modifier = Modifier,
    size: Dp = 34.dp,
    live: Boolean = false,
    /** Whose picture to show, for a [name] that isn't one on Twitch, such as one in Japanese. */
    login: String = "",
) {
    val look = LocalLook.current
    val clean = name.trim().removePrefix("@").ifBlank { "?" }
    val who = login.ifBlank { clean }.lowercase()
    val avatars = LocalAvatars.current
    val picture by produceState(avatars?.peek(who), who, avatars) {
        value = avatars?.peek(who)
        if (value == null) value = avatars?.load(who)
    }
    val color = AvatarPalette[abs(clean.lowercase().hashCode()) % AvatarPalette.size]
    val initials = clean.take(1).uppercase()
    Box(
        modifier
            .size(size)
            .then(if (live) Modifier.border(1.5.dp, look.live, CircleShape).padding(2.dp) else Modifier)
            .clip(CircleShape)
            .background(color),
        contentAlignment = Alignment.Center,
    ) {
        picture?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, filterQuality = FilterQuality.Medium) } ?: Text(
            initials,
            color = Color.White,
            fontSize = (size.value * 0.40f).sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
        )
    }
}

/** A place in the sidebar. */
@Composable
internal fun TNavItem(
    icon: TIcon,
    label: String,
    selected: Boolean,
    expanded: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val look = LocalLook.current
    val source = remember { MutableInteractionSource() }
    val hover by source.collectIsHoveredAsState()
    val focus by source.collectIsFocusedAsState()
    val bg = onFrame(selected, hover || focus)
    val fg = if (selected || hover) look.text else look.quiet
    Row(
        modifier
            .fillMaxWidth()
            .height(34.dp)
            .clip(ThystShape.sm)
            .background(bg)
            .then(if (focus) Modifier.border(1.5.dp, look.accent, ThystShape.sm) else Modifier)
            .semantics {
                this.selected = selected
                contentDescription = label
            }
            .pointerHoverIcon(PointerIcon.Hand)
            .clickable(interactionSource = source, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = if (expanded) 10.dp else 0.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = if (expanded) Arrangement.spacedBy(10.dp) else Arrangement.Center,
    ) {
        TIconGlyph(icon, fg, size = 17.dp)
        if (expanded) {
            Text(
                label,
                Modifier.weight(1f),
                color = if (selected) look.text else fg,
                style = ThystType.body.copy(fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** A panel in Watch stats or an entry in Downloads. */
@Composable
internal fun TSectionCard(
    modifier: Modifier = Modifier,
    title: String? = null,
    subtitle: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val look = LocalLook.current
    Column(
        modifier
            .fillMaxWidth()
            .clip(ThystShape.lg)
            .background(look.card)
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (title != null || trailing != null) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    title?.let { Text(it, color = look.text, style = ThystType.title) }
                    subtitle?.let { Text(it, color = look.quiet, style = ThystType.bodySmall) }
                }
                trailing?.invoke()
            }
        }
        content()
    }
}

/** On or off. The row it is in takes the clicks. */
@Composable
internal fun TSwitch(checked: Boolean, modifier: Modifier = Modifier) {
    val look = LocalLook.current
    val on by animateFloatAsState(if (checked) 1f else 0f, tween(150))
    Box(
        modifier.size(34.dp, 20.dp).clip(ThystShape.pill).background(lerp(look.outline, look.accent, on)).padding(3.dp),
    ) {
        Box(Modifier.offset { IntOffset((14.dp.toPx() * on).roundToInt(), 0) }.size(14.dp).clip(CircleShape).background(lerp(Color.White, look.onAccent, on)))
    }
}

/** Compact viewer count formatter (e.g. 12.5K, 3,420) for tight media badges. */
internal fun compactCount(amount: Int): String = when {
    amount >= 1_000_000 -> "%.1fM".format(java.util.Locale.ROOT, amount / 1_000_000.0).replace(".0M", "M")
    amount >= 10_000 -> "%.1fK".format(java.util.Locale.ROOT, amount / 1_000.0).replace(".0K", "K")
    else -> counted(amount)
}

/** A page or picture lying on the frame, which is one plain tint that the title bar runs into. */
@Composable
internal fun Modifier.sheet(): Modifier = shadow(if (LocalLook.current.light) 2.dp else 6.dp, ThystShape.lg).clip(ThystShape.lg)

/** On the frame, so translucent instead of a color of its own. */
@Composable
internal fun onFrame(selected: Boolean, hover: Boolean, resting: Float = 0f): Color {
    val look = LocalLook.current
    return when {
        selected -> if (look.light) look.raised else Color.White.copy(alpha = .11f)
        else -> (if (look.light) look.raised else Color.White).copy(alpha = (if (look.light) 7f else 1f) * (resting + if (hover) .055f else 0f))
    }
}

/** How to leave a page where there is no sidebar to do it. */
internal val LocalPageBack = staticCompositionLocalOf<(() -> Unit)?> { null }

/** The top row of Settings, Watch stats and Downloads. */
@Composable
internal fun PageHeader(title: String, gutter: Dp, actions: @Composable RowScope.() -> Unit = {}) = Row(
    Modifier.fillMaxWidth().height(48.dp).padding(horizontal = gutter),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(8.dp),
) {
    LocalPageBack.current?.let { TIconButton(TIcon.Back, tr("Back"), size = 32.dp, iconSize = 16.dp, onClick = it) }
    Text(title, Modifier.weight(1f), color = LocalLook.current.text, style = ThystType.heading, maxLines = 1, overflow = TextOverflow.Ellipsis)
    actions()
}

/** Says what an icon is for once the pointer rests on it. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun THint(text: String, below: Boolean = false, content: @Composable () -> Unit) {
    val look = LocalLook.current
    TooltipArea(
        tooltip = {
            Text(
                text, Modifier.shadow(4.dp, ThystShape.sm).background(look.raised, ThystShape.sm).padding(horizontal = 9.dp, vertical = 5.dp),
                color = look.text, style = ThystType.caption, maxLines = 1,
            )
        },
        delayMillis = 450,
        tooltipPlacement = if (below) TooltipPlacement.ComponentRect(Alignment.BottomCenter, Alignment.BottomCenter, DpOffset(0.dp, 4.dp))
            else TooltipPlacement.ComponentRect(Alignment.TopCenter, Alignment.TopCenter, DpOffset(0.dp, (-4).dp)),
        content = content,
    )
}
