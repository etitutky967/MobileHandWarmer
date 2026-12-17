package com.wifiradar.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wifiradar.app.model.ConnStatus
import com.wifiradar.app.model.RadarState
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

private const val BIN_COUNT = 120
private const val BIN_DEG = 360f / BIN_COUNT
private const val SWEEP_MS = 3000L
private const val ECHO_MS = 3000L

// Dotted ring positions as dist values; labels match the Mesafe tile bands (<0.35 yakın, <0.7 orta, else uzak).
private val RING_DIST = floatArrayOf(0.175f, 0.525f, 0.85f)
private val RING_LABELS = arrayOf("yakın", "orta", "uzak")

private fun sweepDeg(t: Long): Float = (t % SWEEP_MS).toFloat() / SWEEP_MS.toFloat() * 360f

/** Radius for a normalized distance: r = (0.15 + 0.8 * dist) * R. */
private fun radiusFor(dist: Float, outer: Float): Float = (0.15f + 0.8f * dist.coerceIn(0f, 1f)) * outer

/**
 * Full-circle radar with sweep, echo bins and person glyph.
 * Direction is not measured, so no angle is shown; only range rings and a caption.
 */
@Composable
fun RadarCanvas(
    state: RadarState,
    status: ConnStatus,
    demo: Boolean,
    modifier: Modifier = Modifier,
) {
    val latest by rememberUpdatedState(state)
    val frameMs = remember { mutableLongStateOf(0L) }
    val hitMs = remember { LongArray(BIN_COUNT) { -1L } }
    val hitDist = remember { FloatArray(BIN_COUNT) }
    val measurer = rememberTextMeasurer()

    // Per-frame clock. Records echo hits for the bin the sweep is currently passing.
    LaunchedEffect(Unit) {
        while (true) {
            withFrameMillis { t ->
                frameMs.longValue = t
                val s = latest
                if (s.phase == "run" && s.human && !s.periodic && !s.obj) {
                    val bin = (sweepDeg(t) / BIN_DEG).toInt().coerceIn(0, BIN_COUNT - 1)
                    hitMs[bin] = t
                    hitDist[bin] = if (s.dist < 0f) 0.5f else s.dist
                }
            }
        }
    }

    val dim = status is ConnStatus.Disconnected && !demo
    val overlay = when {
        dim -> "Bağlantı yok"
        state.phase == "scan" -> "WiFi kaynağı aranıyor"
        state.phase == "select" || state.phase == "baseline" ->
            "Kalibre ediliyor · %${(state.cal * 100f).roundToInt()}"
        else -> null
    }

    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = if (dim) 0.35f else 1f },
            ) {
                val t = frameMs.longValue
                drawRadarFrame(t, state, hitMs, hitDist, measurer)
            }
            if (overlay != null) {
                Text(
                    text = overlay,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 24.dp),
                    color = WrColors.TextSecondary,
                    style = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(
            text = "Yön ölçülmez · mesafe yaklaşık",
            color = WrColors.TextSecondary,
            style = TextStyle(fontSize = 12.sp),
        )
    }
}

private fun DrawScope.drawRadarFrame(
    t: Long,
    s: RadarState,
    hitMs: LongArray,
    hitDist: FloatArray,
    measurer: TextMeasurer,
) {
    val w = size.width
    val h = size.height
    val c = Offset(w / 2f, h / 2f)
    val outer = min(w, h) / 2f - 6.dp.toPx()
    val angle = sweepDeg(t)
    val accent = WrColors.Accent
    val labelStyle = TextStyle(
        fontSize = 10.sp,
        fontFeatureSettings = "tnum",
        color = WrColors.TextSecondary,
    )

    // Outer edge
    drawCircle(
        color = WrColors.TileBorder,
        radius = outer,
        center = c,
        style = Stroke(width = 1.dp.toPx()),
    )

    // Dotted range rings with labels
    val dash = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 5.dp.toPx()))
    for (i in RING_DIST.indices) {
        val r = radiusFor(RING_DIST[i], outer)
        drawCircle(
            color = WrColors.TextSecondary.copy(alpha = 0.5f),
            radius = r,
            center = c,
            style = Stroke(width = 1.dp.toPx(), pathEffect = dash),
        )
        drawText(
            textMeasurer = measurer,
            text = RING_LABELS[i],
            topLeft = Offset(c.x + 6.dp.toPx(), c.y - r - 14.sp.toPx()),
            style = labelStyle,
        )
    }

    // Echo arcs: 120 bins, each fades over ECHO_MS, painted at the distance recorded when hit.
    for (i in 0 until BIN_COUNT) {
        val hit = hitMs[i]
        if (hit < 0L) continue
        val age = t - hit
        if (age < 0L || age > ECHO_MS) continue
        val fade = 1f - age / ECHO_MS.toFloat()
        val r = radiusFor(hitDist[i], outer)
        drawArc(
            color = accent.copy(alpha = 0.9f * fade),
            startAngle = i * BIN_DEG - 90f - BIN_DEG / 2f,
            sweepAngle = BIN_DEG,
            useCenter = false,
            topLeft = Offset(c.x - r, c.y - r),
            size = Size(r * 2f, r * 2f),
            style = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Butt),
        )
    }

    // Sweep with trailing wedge (lime alpha gradient behind the leading edge). 0 degrees = top.
    rotate(degrees = angle - 90f, pivot = c) {
        drawArc(
            brush = Brush.sweepGradient(
                0f to Color.Transparent,
                0.80f to Color.Transparent,
                1f to accent.copy(alpha = 0.45f),
                center = c,
            ),
            startAngle = -70f,
            sweepAngle = 70f,
            useCenter = true,
            topLeft = Offset(c.x - outer, c.y - outer),
            size = Size(outer * 2f, outer * 2f),
        )
        drawLine(
            color = accent,
            start = c,
            end = Offset(c.x + outer, c.y),
            strokeWidth = 2.dp.toPx(),
            cap = StrokeCap.Round,
        )
    }

    // Person glyph where the sweep meets the ring for the current distance
    if (s.phase == "run" && s.human && !s.periodic && !s.obj) {
        val rg = radiusFor(if (s.dist < 0f) 0.5f else s.dist, outer)
        val rad = Math.toRadians((angle - 90f).toDouble())
        val px = c.x + rg * cos(rad).toFloat()
        val py = c.y + rg * sin(rad).toFloat()
        drawCircle(color = accent, radius = 3.dp.toPx(), center = Offset(px, py - 7.dp.toPx()))
        drawRoundRect(
            color = accent,
            topLeft = Offset(px - 4.dp.toPx(), py - 3.dp.toPx()),
            size = Size(8.dp.toPx(), 10.dp.toPx()),
            cornerRadius = CornerRadius(4.dp.toPx()),
        )
    }

    // Sensor at center
    drawCircle(color = WrColors.TextPrimary, radius = 3.dp.toPx(), center = c)
}
