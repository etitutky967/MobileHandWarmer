package com.wifiradar.app.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val TileShape = RoundedCornerShape(24.dp)

/** Bento tile: 24dp radius, #15181D fill, 1dp #232830 border, 18dp padding. Glows lime when [glow] is true. */
@Composable
fun Tile(
    modifier: Modifier = Modifier,
    glow: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val glowAmount by animateFloatAsState(
        targetValue = if (glow) 1f else 0f,
        animationSpec = tween(durationMillis = 200),
        label = "tileGlow",
    )
    val borderColor = lerp(WrColors.TileBorder, WrColors.Accent.copy(alpha = 0.55f), glowAmount)
    Column(
        modifier = modifier
            .drawBehind {
                val a = glowAmount
                if (a > 0f) {
                    val radius = 24.dp.toPx()
                    for (spread in listOf(12.dp.toPx(), 5.dp.toPx())) {
                        drawRoundRect(
                            color = WrColors.Accent.copy(alpha = 0.30f * a),
                            topLeft = Offset(-spread, -spread),
                            size = Size(size.width + spread * 2f, size.height + spread * 2f),
                            cornerRadius = CornerRadius(radius + spread),
                        )
                    }
                }
            }
            .clip(TileShape)
            .background(WrColors.Tile, TileShape)
            .border(1.dp, borderColor, TileShape)
            .padding(18.dp),
        content = content,
    )
}

@Composable
fun TileLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        modifier = modifier,
        color = WrColors.TextSecondary,
        style = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium),
    )
}

/** Large tabular-figure value (e.g. VAR / YAKIN / 2.41). */
@Composable
fun BigNumber(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    size: TextUnit = 52.sp,
) {
    Text(
        text = text,
        modifier = modifier,
        color = color,
        style = TextStyle(
            fontSize = size,
            fontWeight = FontWeight.Bold,
            fontFeatureSettings = "tnum",
        ),
    )
}

/** Simple person glyph: head circle plus rounded body. */
@Composable
fun PersonGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier.size(28.dp)) {
        val w = size.width
        val h = size.height
        drawCircle(color = color, radius = w * 0.18f, center = Offset(w / 2f, h * 0.22f))
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.22f, h * 0.45f),
            size = Size(w * 0.56f, h * 0.5f),
            cornerRadius = CornerRadius(w * 0.28f),
        )
    }
}

/** Thin horizontal meter bar, fraction clamped to 0..1, animated. */
@Composable
fun MeterBar(fraction: Float, color: Color, modifier: Modifier = Modifier) {
    val animated by animateFloatAsState(
        targetValue = fraction.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 200),
        label = "meter",
    )
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(6.dp)
            .clip(CircleShape)
            .background(WrColors.TileBorder),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(animated)
                .height(6.dp)
                .clip(CircleShape)
                .background(color),
        )
    }
}
