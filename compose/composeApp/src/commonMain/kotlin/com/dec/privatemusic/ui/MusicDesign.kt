package com.dec.privatemusic.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Typography
import androidx.compose.material3.Shapes
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage

// A restrained, neutral music-first palette. Private Music keeps its own green
// accent and glyphs; album artwork supplies colour rather than every UI panel.
internal val AppBackground = Color(0xFF101010)
internal val Panel = Color(0xFF181818)
internal val RaisedPanel = Color(0xFF252525)
internal val SelectedPanel = Color(0xFF263D30)
internal val TextStrong = Color(0xFFF7F7F7)
internal val TextMuted = Color(0xFFB5B5B5)
internal val Highlight = Color(0xFF70E49A)
internal val Border = Color(0xFF414141)
internal val ShellBackground = Color(0xFF090909)

private val MusicTypography = Typography(
    headlineLarge = TextStyle(fontWeight = FontWeight.Bold, fontSize = 32.sp, lineHeight = 38.sp, letterSpacing = (-0.8).sp),
    headlineMedium = TextStyle(fontWeight = FontWeight.Bold, fontSize = 27.sp, lineHeight = 33.sp, letterSpacing = (-0.5).sp),
    headlineSmall = TextStyle(fontWeight = FontWeight.Bold, fontSize = 23.sp, lineHeight = 29.sp, letterSpacing = (-0.3).sp),
    titleLarge = TextStyle(fontWeight = FontWeight.Bold, fontSize = 21.sp, lineHeight = 27.sp),
    titleMedium = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 16.sp, lineHeight = 22.sp),
    titleSmall = TextStyle(fontWeight = FontWeight.Medium, fontSize = 15.sp, lineHeight = 20.sp),
    bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 24.sp),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
    bodySmall = TextStyle(fontSize = 12.sp, lineHeight = 17.sp),
    labelLarge = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 14.sp, lineHeight = 18.sp),
    labelMedium = TextStyle(fontWeight = FontWeight.Medium, fontSize = 12.sp, lineHeight = 16.sp),
    labelSmall = TextStyle(fontWeight = FontWeight.Medium, fontSize = 11.sp, lineHeight = 15.sp),
)
private val MusicShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp), small = RoundedCornerShape(6.dp),
    medium = RoundedCornerShape(10.dp), large = RoundedCornerShape(14.dp),
    extraLarge = RoundedCornerShape(20.dp),
)

private val MusicColors = darkColorScheme(
    primary = Highlight,
    onPrimary = Color(0xFF092411),
    primaryContainer = SelectedPanel,
    onPrimaryContainer = Highlight,
    secondary = Color(0xFFACCAB6),
    onSecondary = Color(0xFF14251B),
    secondaryContainer = RaisedPanel,
    onSecondaryContainer = TextStrong,
    tertiary = Highlight,
    onTertiary = Color(0xFF092411),
    tertiaryContainer = SelectedPanel,
    onTertiaryContainer = Highlight,
    surfaceTint = Highlight,
    background = AppBackground,
    onBackground = TextStrong,
    surface = Panel,
    onSurface = TextStrong,
    surfaceVariant = RaisedPanel,
    onSurfaceVariant = TextMuted,
    surfaceContainerLowest = ShellBackground,
    surfaceContainerLow = AppBackground,
    surfaceContainer = Panel,
    surfaceContainerHigh = RaisedPanel,
    surfaceContainerHighest = RaisedPanel,
    outline = Border,
    outlineVariant = Border,
    error = Color(0xFFFFB4A8),
)

@Composable
internal fun MusicTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = MusicColors, typography = MusicTypography, shapes = MusicShapes, content = content)
}

@Composable
internal fun PageTitle(title: String, modifier: Modifier = Modifier) {
    Text(
        title,
        modifier.semantics { heading() },
        style = MaterialTheme.typography.headlineLarge,
        fontWeight = FontWeight.Bold,
    )
}

@Composable
internal fun EmptyState(icon: MusicIcon, title: String, detail: String) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Panel).padding(horizontal = 24.dp, vertical = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Glyph(icon, Modifier.size(28.dp), Highlight)
        Text(title, style = MaterialTheme.typography.titleLarge, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        Text(detail, style = MaterialTheme.typography.bodyMedium, color = TextMuted, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }
}

@Composable
internal fun ErrorNotice(message: String) {
    Text(
        message,
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.error.copy(alpha = 0.10f)).padding(14.dp),
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodyMedium,
    )
}

private val CoverColors = listOf(
    Color(0xFF254640) to Color(0xFF102423),
    Color(0xFF3D4265) to Color(0xFF202638),
    Color(0xFF573D49) to Color(0xFF2C202B),
    Color(0xFF4E472F) to Color(0xFF2A281C),
)

/** Stable per-track tint, including offline files without artwork; no network or image extraction. */
internal fun playerBackdrop(key: String): Color =
    CoverColors[(key.hashCode() and Int.MAX_VALUE) % CoverColors.size].first

@Composable
internal fun CoverArt(
    modifier: Modifier = Modifier,
    artwork: String? = null,
    key: String = "",
    radius: Int = 8,
) {
    val (light, dark) = CoverColors[(key.hashCode() and Int.MAX_VALUE) % CoverColors.size]
    val shape = RoundedCornerShape(radius.dp)
    BoxWithConstraints(
        modifier.clip(shape).background(Brush.linearGradient(listOf(light, dark)))
            .border(1.dp, Color.White.copy(alpha = 0.06f), shape),
        contentAlignment = Alignment.Center,
    ) {
        Glyph(MusicIcon.Note, Modifier.size(minOf(maxWidth, maxHeight) * 0.42f), TextStrong.copy(alpha = 0.72f))
        if (artwork?.startsWith("https://", ignoreCase = true) == true) {
            AsyncImage(
                model = artwork,
                contentDescription = null,
                modifier = Modifier.matchParentSize(),
                contentScale = ContentScale.Crop,
            )
        }
    }
}

/**
 * A consistent music control painted over the platform Slider. Discrete steps,
 * accessible range actions, keyboard focus and the caller's commit semantics
 * remain native. Bipolar sound controls highlight the distance from zero.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MusicSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier,
    onValueChangeFinished: () -> Unit,
    enabled: Boolean = true,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    activeColor: Color = Highlight,
    neutralValue: Float? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val dragged by interaction.collectIsDraggedAsState()
    val paint = if (enabled) activeColor else TextMuted.copy(alpha = 0.48f)
    val span = valueRange.endInclusive - valueRange.start
    fun fraction(v: Float) = ((v - valueRange.start) / span).takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
    Slider(
        value = value,
        onValueChange = onValueChange,
        onValueChangeFinished = onValueChangeFinished,
        modifier = modifier,
        enabled = enabled,
        valueRange = valueRange,
        steps = steps,
        interactionSource = interaction,
        colors = SliderDefaults.colors(activeTrackColor = paint, inactiveTrackColor = Border, thumbColor = TextStrong),
        thumb = {
            Box(Modifier.size(12.dp).clip(CircleShape).background(
                if (!enabled) TextMuted else if (focused || dragged) Highlight else TextStrong))
        },
        track = { slider ->
            val selected = fraction(slider.value)
            val origin = neutralValue?.let { fraction(it) } ?: 0f
            Canvas(Modifier.fillMaxWidth().height(4.dp)) {
                val corner = CornerRadius(size.height / 2f)
                drawRoundRect(Border, cornerRadius = corner)
                val from = minOf(origin, selected)
                val to = maxOf(origin, selected)
                val left = if (layoutDirection == LayoutDirection.Ltr) from else (1f - to)
                if (to > from) drawRoundRect(paint, topLeft = Offset(left * size.width, 0f),
                    size = Size((to - from) * size.width, size.height), cornerRadius = corner)
                if (neutralValue != null) {
                    val pivot = if (layoutDirection == LayoutDirection.Ltr) origin else 1f - origin
                    drawCircle(TextMuted, radius = 1.4.dp.toPx(), center = Offset(size.width * pivot, size.height / 2f))
                }
            }
        },
    )
}

internal enum class MusicIcon {
    Home, Search, Mix, Download, Profile, Note, Play, Pause, Previous, Next, Queue, Back, Expand,
    Volume, Mute, Trash, Check, Shuffle, Repeat, RepeatOne, Heart, HeartFilled, More, Lyrics, Equalizer, Timer,
}

@Composable
internal fun GlyphButton(
    icon: MusicIcon,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    active: Boolean = false,
) {
    IconButton(onClick, modifier.semantics { contentDescription = label }, enabled = enabled) {
        val color = when {
            !enabled -> TextMuted.copy(alpha = 0.45f)
            active -> Highlight
            else -> TextStrong
        }
        Glyph(icon, Modifier.size(22.dp), color)
    }
}

@Composable
internal fun Glyph(icon: MusicIcon, modifier: Modifier, color: Color = TextStrong) {
    Canvas(modifier) {
        scale(size.width / 24f, size.height / 24f, pivot = Offset.Zero) {
            when (icon) {
                MusicIcon.Shuffle -> {
                    outline(color, 3f, 6f, 7f, 6f, 16f, 18f, 21f, 18f)
                    outline(color, 18f, 15f, 21f, 18f, 18f, 21f)
                    outline(color, 3f, 18f, 7f, 18f, 10f, 14f)
                    outline(color, 14f, 10f, 17f, 6f, 21f, 6f)
                    outline(color, 18f, 3f, 21f, 6f, 18f, 9f)
                }
                MusicIcon.Repeat, MusicIcon.RepeatOne -> {
                    outline(color, 4f, 10f, 4f, 6f, 20f, 6f)
                    outline(color, 17f, 3f, 20f, 6f, 17f, 9f)
                    outline(color, 20f, 14f, 20f, 18f, 4f, 18f)
                    outline(color, 7f, 15f, 4f, 18f, 7f, 21f)
                    if (icon == MusicIcon.RepeatOne) outline(color, 10f, 11f, 12.5f, 9f, 12.5f, 15f)
                }
                MusicIcon.Heart, MusicIcon.HeartFilled -> {
                    val heart = Path().apply {
                        moveTo(12f, 21f)
                        cubicTo(10f, 19f, 2.5f, 14f, 2.5f, 8.9f)
                        cubicTo(2.5f, 3.8f, 9f, 2f, 12f, 6.8f)
                        cubicTo(15f, 2f, 21.5f, 3.8f, 21.5f, 8.9f)
                        cubicTo(21.5f, 14f, 14f, 19f, 12f, 21f)
                        close()
                    }
                    if (icon == MusicIcon.HeartFilled) drawPath(heart, color)
                    else drawPath(heart, color, style = Stroke(1.75f, cap = StrokeCap.Round))
                }
                MusicIcon.More -> {
                    for (x in listOf(5f, 12f, 19f)) drawCircle(color, 1.55f, Offset(x, 12f))
                }
                MusicIcon.Lyrics -> {
                    outline(color, 7f, 4f, 18f, 4f, 18f, 21f, 5f, 21f, 5f, 6f, 7f, 4f)
                    outline(color, 8f, 9f, 15f, 9f)
                    outline(color, 8f, 13f, 15f, 13f)
                    outline(color, 8f, 17f, 12f, 17f)
                }
                MusicIcon.Equalizer -> {
                    outline(color, 5f, 4f, 5f, 20f)
                    outline(color, 12f, 4f, 12f, 20f)
                    outline(color, 19f, 4f, 19f, 20f)
                    drawCircle(color, 2.4f, Offset(5f, 9f))
                    drawCircle(color, 2.4f, Offset(12f, 15f))
                    drawCircle(color, 2.4f, Offset(19f, 8f))
                }
                MusicIcon.Timer -> {
                    drawCircle(color, 7.2f, Offset(12f, 13f), style = Stroke(1.75f))
                    outline(color, 9f, 3f, 15f, 3f)
                    outline(color, 12f, 8f, 12f, 13f, 15f, 15f)
                }
                MusicIcon.Mute -> {
                    outline(color, 3f, 9f, 6f, 9f, 11f, 5f, 11f, 19f, 6f, 15f, 3f, 15f, 3f, 9f)
                    outline(color, 15f, 9f, 21f, 15f)
                    outline(color, 21f, 9f, 15f, 15f)
                }
                MusicIcon.Home -> outline(color, 3f, 10f, 12f, 3f, 21f, 10f, 21f, 20f, 15f, 20f, 15f, 14f, 9f, 14f, 9f, 20f, 3f, 20f, 3f, 10f)
                MusicIcon.Search -> {
                    drawCircle(color, 6f, Offset(10.5f, 10.5f), style = Stroke(1.75f))
                    outline(color, 15f, 15f, 20f, 20f)
                }
                MusicIcon.Mix -> {
                    outline(color, 3f, 14f, 6f, 14f, 9f, 7f, 13f, 18f, 16f, 11f, 21f, 11f)
                    outline(color, 19f, 8f, 22f, 11f, 19f, 14f)
                }
                MusicIcon.Download -> {
                    outline(color, 12f, 3f, 12f, 15f)
                    outline(color, 8f, 11f, 12f, 15f, 16f, 11f)
                    outline(color, 4f, 16f, 4f, 20f, 20f, 20f, 20f, 16f)
                }
                MusicIcon.Profile -> {
                    drawCircle(color, 3.4f, Offset(12f, 7.5f), style = Stroke(1.75f))
                    drawPath(Path().apply { moveTo(5f, 21f); quadraticTo(5f, 14f, 12f, 14f); quadraticTo(19f, 14f, 19f, 21f) },
                        color, style = Stroke(1.75f, cap = StrokeCap.Round))
                }
                MusicIcon.Note -> {
                    outline(color, 11f, 16f, 11f, 4f, 19f, 2.5f, 19f, 13.5f)
                    drawOval(color, Offset(4f, 15f), Size(8f, 5f))
                    drawOval(color, Offset(12f, 12.5f), Size(8f, 5f))
                }
                MusicIcon.Play -> triangle(color, 7f, 4.5f, 19.5f, 12f, 7f, 19.5f)
                MusicIcon.Pause -> {
                    bar(color, 7f, 5f, 3.5f, 14f)
                    bar(color, 13.5f, 5f, 3.5f, 14f)
                }
                MusicIcon.Previous -> {
                    bar(color, 4f, 5f, 2.5f, 14f)
                    triangle(color, 18.5f, 5f, 7.5f, 12f, 18.5f, 19f)
                }
                MusicIcon.Next -> {
                    triangle(color, 5.5f, 5f, 16.5f, 12f, 5.5f, 19f)
                    bar(color, 17.5f, 5f, 2.5f, 14f)
                }
                MusicIcon.Queue -> {
                    outline(color, 4f, 6f, 20f, 6f)
                    outline(color, 4f, 12f, 20f, 12f)
                    outline(color, 4f, 18f, 13f, 18f)
                }
                MusicIcon.Back -> {
                    outline(color, 20f, 12f, 4f, 12f)
                    outline(color, 10f, 6f, 4f, 12f, 10f, 18f)
                }
                MusicIcon.Expand -> {
                    outline(color, 7f, 17f, 17f, 7f)
                    outline(color, 9f, 7f, 17f, 7f, 17f, 15f)
                }
                MusicIcon.Volume -> {
                    outline(color, 4f, 9f, 8f, 9f, 13f, 5f, 13f, 19f, 8f, 15f, 4f, 15f, 4f, 9f)
                    drawPath(Path().apply { moveTo(16f, 8f); quadraticTo(20f, 12f, 16f, 16f) },
                        color, style = Stroke(1.75f, cap = StrokeCap.Round))
                }
                MusicIcon.Trash -> {
                    outline(color, 4f, 6f, 20f, 6f)
                    outline(color, 9f, 6f, 9f, 3f, 15f, 3f, 15f, 6f)
                    outline(color, 6f, 6f, 7f, 21f, 17f, 21f, 18f, 6f)
                }
                MusicIcon.Check -> outline(color, 5f, 12f, 10f, 17f, 19f, 7f)
            }
        }
    }
}

private fun DrawScope.outline(color: Color, vararg points: Float) {
    val path = Path().apply {
        moveTo(points[0], points[1])
        for (index in 2 until points.size step 2) lineTo(points[index], points[index + 1])
    }
    drawPath(path, color, style = Stroke(1.75f, cap = StrokeCap.Round, join = StrokeJoin.Round))
}

private fun DrawScope.triangle(color: Color, x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) {
    drawPath(Path().apply { moveTo(x1, y1); lineTo(x2, y2); lineTo(x3, y3); close() }, color)
}

private fun DrawScope.bar(color: Color, x: Float, y: Float, width: Float, height: Float) {
    drawRoundRect(color, Offset(x, y), Size(width, height), CornerRadius(0.8f))
}
