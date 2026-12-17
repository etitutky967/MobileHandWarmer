package com.wifiradar.app.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridItemSpanScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wifiradar.app.model.ConnStatus
import com.wifiradar.app.model.RadarEvent
import com.wifiradar.app.model.RadarState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

private const val HISTORY_MAX = 600

private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

@Composable
fun BentoScreen(
    state: RadarState,
    status: ConnStatus,
    events: List<RadarEvent>,
    ratioHistory: List<Float>,
    demo: Boolean,
    onConnect: () -> Unit,
    onRescan: () -> Unit,
    onRecal: () -> Unit,
    onDemoChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    onTtest: () -> Unit = {},
) {
    val connected = status is ConnStatus.Connected
    var showRescanDialog by remember { mutableStateOf(false) }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(WrColors.Bg)
            .systemBarsPadding(),
    ) {
        val cols = if (maxWidth < 600.dp) 2 else 4
        val fullSpan: LazyGridItemSpanScope.() -> GridItemSpan = { GridItemSpan(maxLineSpan) }
        val halfSpan: LazyGridItemSpanScope.() -> GridItemSpan = { GridItemSpan(min(2, maxLineSpan)) }
        val radarSpan: LazyGridItemSpanScope.() -> GridItemSpan = {
            GridItemSpan(if (cols == 2) maxLineSpan else 2)
        }

        LazyVerticalGrid(
            columns = GridCells.Fixed(cols),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(span = fullSpan) {
                Header(status = status, demo = demo)
            }

            if (state.thermal) {
                item(span = fullSpan) { ThermalBanner(state) }
            }

            // Radar
            item(span = radarSpan) {
                Tile(Modifier.fillMaxWidth()) {
                    TileLabel("Radar")
                    Spacer(Modifier.height(10.dp))
                    RadarCanvas(state = state, status = status, demo = demo)
                }
            }

            // Durum
            item {
                Tile(Modifier.fillMaxWidth().height(190.dp), glow = state.human) {
                    TileLabel("Durum")
                    Spacer(Modifier.weight(1f))
                    PersonGlyph(
                        color = if (state.human) WrColors.Accent else WrColors.TextSecondary.copy(alpha = 0.5f),
                    )
                    Spacer(Modifier.height(6.dp))
                    BigNumber(
                        text = if (state.human) "VAR" else "YOK",
                        color = if (state.human) WrColors.Accent else WrColors.TextPrimary,
                    )
                }
            }

            // Mesafe
            item {
                val band = distanceBand(state.dist, state.human)
                Tile(Modifier.fillMaxWidth().height(190.dp)) {
                    TileLabel("Mesafe")
                    Spacer(Modifier.weight(1f))
                    BigNumber(
                        text = band ?: "—",
                        color = bandColor(band),
                        size = 36.sp,
                    )
                    Spacer(Modifier.height(10.dp))
                    MeterBar(
                        fraction = if (band == null) 0f else state.dist,
                        color = bandColor(band),
                    )
                }
            }

            // Hareket grafiği
            item(span = halfSpan) {
                Tile(Modifier.fillMaxWidth().height(170.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TileLabel("Hareket grafiği")
                        Text(
                            text = "oran " + String.format(Locale.US, "%.2f", state.ratio),
                            color = WrColors.TextSecondary,
                            style = TextStyle(fontSize = 12.sp, fontFeatureSettings = "tnum"),
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    RatioChart(
                        values = ratioHistory,
                        human = state.human,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    )
                }
            }

            // Sinyal kaynağı
            item {
                Tile(Modifier.fillMaxWidth().height(190.dp)) {
                    TileLabel("Sinyal kaynağı")
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = state.ssid.ifEmpty { "—" },
                        color = WrColors.TextPrimary,
                        style = TextStyle(fontSize = 17.sp, fontWeight = FontWeight.SemiBold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.weight(1f))
                    KeyValue(label = "Kanal", value = if (state.ch > 0) state.ch.toString() else "—")
                    KeyValue(label = "RSSI", value = "${state.rssi} dBm")
                    if (state.pps < 30) {
                        KeyValue(
                            label = "Paket",
                            value = "${state.pps}/sn · zayıf",
                            valueColor = WrColors.Warn,
                        )
                    } else {
                        KeyValue(label = "Paket", value = "${state.pps}/sn")
                    }
                }
            }

            // Kalibrasyon
            item {
                Tile(Modifier.fillMaxWidth().height(190.dp)) {
                    TileLabel("Kalibrasyon")
                    Spacer(Modifier.height(8.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        ArcProgress(progress = state.cal, modifier = Modifier.size(56.dp))
                        Column {
                            Text(
                                text = phaseText(state.phase),
                                color = WrColors.TextPrimary,
                                style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                            )
                            Text(
                                text = if (state.phase == "run") "tamam" else "devam ediyor",
                                color = WrColors.TextSecondary,
                                style = TextStyle(fontSize = 12.sp),
                            )
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    Button(
                        onClick = onRecal,
                        enabled = connected,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = WrColors.Accent,
                            contentColor = WrColors.Bg,
                        ),
                    ) {
                        Text("Yeniden kalibre et")
                    }
                }
            }

            // Olaylar
            item(span = halfSpan) {
                Tile(Modifier.fillMaxWidth().height(250.dp)) {
                    TileLabel("Olaylar")
                    Spacer(Modifier.height(8.dp))
                    if (events.isEmpty()) {
                        Text(
                            text = "Henüz olay yok",
                            color = WrColors.TextSecondary,
                            style = TextStyle(fontSize = 13.sp),
                        )
                    }
                    events.take(8).forEach { e ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 2.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = timeFormat.format(Date(e.timeMs)),
                                color = WrColors.TextSecondary,
                                style = TextStyle(fontSize = 13.sp, fontFeatureSettings = "tnum"),
                            )
                            Text(
                                text = eventLabel(e.ev),
                                color = eventColor(e.ev),
                                style = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                            )
                        }
                    }
                }
            }

            // Cihaz
            item(span = halfSpan) {
                Tile(Modifier.fillMaxWidth().height(270.dp)) {
                    TileLabel("Cihaz")
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(statusDotColor(status)),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = statusText(status),
                            color = WrColors.TextPrimary,
                            style = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.Medium),
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "Çalışma süresi " + formatUptime(state.up) +
                            (if (state.temp > 0f) " · Çip %.1f °C".format(state.temp) else ""),
                        color = WrColors.TextSecondary,
                        style = TextStyle(fontSize = 13.sp, fontFeatureSettings = "tnum"),
                    )
                    Spacer(Modifier.weight(1f))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = onConnect,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = WrColors.Accent,
                                contentColor = WrColors.Bg,
                            ),
                        ) {
                            Text("Bağlan")
                        }
                        OutlinedButton(
                            onClick = { showRescanDialog = true },
                            enabled = connected,
                        ) {
                            Text("Kaynağı değiştir")
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    OutlinedButton(onClick = onTtest, enabled = connected && !demo) {
                        Text("Termal testi")
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "Demo (sentetik veri)",
                            color = WrColors.TextSecondary,
                            style = TextStyle(fontSize = 13.sp),
                        )
                        Switch(
                            checked = demo,
                            onCheckedChange = onDemoChange,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = WrColors.Bg,
                                checkedTrackColor = WrColors.Accent,
                                uncheckedThumbColor = WrColors.TextSecondary,
                                uncheckedTrackColor = WrColors.TileBorder,
                            ),
                        )
                    }
                }
            }
        }

        if (showRescanDialog) {
            AlertDialog(
                onDismissRequest = { showRescanDialog = false },
                title = { Text("Kaynak değiştirilsin mi?") },
                text = { Text("Cihaz yeni bir WiFi kaynağı seçecek ve yeniden başlayacak.") },
                confirmButton = {
                    TextButton(
                        onClick = {
                            showRescanDialog = false
                            onRescan()
                        },
                    ) {
                        Text("Değiştir")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showRescanDialog = false }) {
                        Text("Vazgeç")
                    }
                },
            )
        }
    }
}

@Composable
private fun Header(status: ConnStatus, demo: Boolean) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "WifiRadar",
            color = WrColors.TextPrimary,
            style = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.Bold),
        )
        ConnPill(status = status, demo = demo)
    }
}

@Composable
private fun ConnPill(status: ConnStatus, demo: Boolean) {
    val label: String
    val color: Color
    when {
        demo -> { label = "DEMO"; color = WrColors.Info }
        status is ConnStatus.Connected -> { label = "Bağlı"; color = WrColors.Accent }
        status is ConnStatus.NeedsPermission -> { label = "İzin gerekli"; color = WrColors.Warn }
        else -> { label = "Bağlantı yok"; color = WrColors.Danger }
    }
    val pill = RoundedCornerShape(percent = 50)
    Row(
        modifier = Modifier
            .clip(pill)
            .background(color.copy(alpha = 0.14f), pill)
            .border(1.dp, color.copy(alpha = 0.4f), pill)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(color),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            color = color,
            style = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Medium),
        )
    }
}

@Composable
private fun KeyValue(
    label: String,
    value: String,
    valueColor: Color = WrColors.TextPrimary,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            color = WrColors.TextSecondary,
            style = TextStyle(fontSize = 13.sp),
        )
        Text(
            text = value,
            color = valueColor,
            style = TextStyle(
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                fontFeatureSettings = "tnum",
            ),
        )
    }
}

@Composable
private fun ArcProgress(progress: Float, modifier: Modifier = Modifier) {
    val animated by animateFloatAsState(
        targetValue = progress.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 200),
        label = "calArc",
    )
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val stroke = 6.dp.toPx()
            val inset = stroke / 2f
            val arcSize = Size(size.width - stroke, size.height - stroke)
            val topLeft = Offset(inset, inset)
            drawArc(
                color = WrColors.TileBorder,
                startAngle = -90f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = stroke),
            )
            drawArc(
                color = WrColors.Accent,
                startAngle = -90f,
                sweepAngle = 360f * animated,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = stroke, cap = StrokeCap.Round),
            )
        }
        Text(
            text = "${(animated * 100f).roundToInt()}%",
            color = WrColors.TextPrimary,
            style = TextStyle(
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                fontFeatureSettings = "tnum",
            ),
        )
    }
}

@Composable
private fun RatioChart(values: List<Float>, human: Boolean, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val top = maxOf(2f, (values.maxOrNull() ?: 0f) * 1.1f)
        fun yOf(v: Float): Float = h - (v.coerceAtLeast(0f) / top) * h

        // Threshold at ratio 1.0 (mv == thr), dashed
        drawLine(
            color = WrColors.TextSecondary.copy(alpha = 0.7f),
            start = Offset(0f, yOf(1f)),
            end = Offset(w, yOf(1f)),
            strokeWidth = 1.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 6.dp.toPx())),
        )

        if (values.size >= 2) {
            val offset = HISTORY_MAX - values.size
            val line = Path()
            val area = Path()
            var firstX = 0f
            var lastX = 0f
            values.forEachIndexed { i, v ->
                val x = w * (offset + i) / (HISTORY_MAX - 1f)
                val y = yOf(v)
                if (i == 0) {
                    firstX = x
                    line.moveTo(x, y)
                    area.moveTo(x, h)
                    area.lineTo(x, y)
                } else {
                    line.lineTo(x, y)
                    area.lineTo(x, y)
                }
                lastX = x
            }
            area.lineTo(lastX, h)
            area.lineTo(firstX, h)
            area.close()

            if (human) {
                drawPath(
                    path = area,
                    brush = Brush.verticalGradient(
                        colors = listOf(WrColors.Accent.copy(alpha = 0.35f), Color.Transparent),
                        startY = 0f,
                        endY = h,
                    ),
                )
            }
            drawPath(
                path = line,
                color = if (human) WrColors.Accent else WrColors.Info,
                style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
        }
    }
}

private fun distanceBand(dist: Float, human: Boolean): String? {
    if (!human || dist < 0f) return null
    return when {
        dist < 0.35f -> "YAKIN"
        dist < 0.7f -> "ORTA"
        else -> "UZAK"
    }
}

private fun bandColor(band: String?): Color = when (band) {
    "YAKIN" -> WrColors.Accent
    "ORTA" -> WrColors.Warn
    "UZAK" -> WrColors.Info
    else -> WrColors.TextSecondary
}

private fun phaseText(phase: String): String = when (phase) {
    "scan" -> "WiFi aranıyor"
    "select" -> "Kaynak seçiliyor"
    "baseline" -> "Taban çizgisi"
    "run" -> "Hazır"
    "thermal" -> "Termal koruma"
    else -> phase
}

private fun eventLabel(ev: String): String = when (ev) {
    "human_in" -> "İnsan girdi"
    "human_out" -> "İnsan çıktı"
    "calibrated" -> "Kalibrasyon bitti"
    "object" -> "Nesne filtrelendi"
    "calibration_loaded" -> "Kayıtlı kalibrasyon yüklendi"
    "thermal_shutdown" -> "Termal koruma: algılama kapatıldı"
    "thermal_resume" -> "Soğudu: algılama devam ediyor"
    else -> ev
}

private fun eventColor(ev: String): Color = when (ev) {
    "human_in" -> WrColors.Accent
    "human_out" -> WrColors.TextSecondary
    "calibrated" -> WrColors.Info
    "object" -> WrColors.Warn
    "thermal_shutdown" -> WrColors.Danger
    "thermal_resume" -> WrColors.Info
    "calibration_loaded" -> WrColors.Info
    else -> WrColors.TextSecondary
}

private fun statusDotColor(status: ConnStatus): Color = when (status) {
    is ConnStatus.Connected -> WrColors.Accent
    is ConnStatus.NeedsPermission -> WrColors.Warn
    else -> WrColors.Danger
}

private fun statusText(status: ConnStatus): String = when (status) {
    is ConnStatus.Connected -> "Bağlı · WifiRadar fw ${status.fw}"
    is ConnStatus.NeedsPermission -> "USB izni bekleniyor"
    else -> "Bağlantı yok"
}

private fun formatUptime(sec: Int): String {
    val h = sec / 3600
    val m = (sec % 3600) / 60
    val s = sec % 60
    return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
}


@Composable
private fun ThermalBanner(state: RadarState) {
    val tr = rememberInfiniteTransition(label = "thermal")
    val a by tr.animateFloat(
        initialValue = 1f, targetValue = 0.35f,
        animationSpec = infiniteRepeatable(tween(500), RepeatMode.Reverse), label = "blink",
    )
    val detail = (if (state.treason == 2) "Sıcaklık sensörü okunamadı (güvenli mod). "
        else "Çip %.1f °C. ".format(state.temp)) +
        "WiFi algılama kapatıldı. " +
        (if (state.tcool > 0) "Soğuyor: ${state.tcool}/30 sn." else "65 °C altına inip 30 sn kalınca devam edecek.")
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(Color(0xFF3A0D0D))
            .border(1.dp, WrColors.Danger.copy(alpha = a), RoundedCornerShape(24.dp))
            .padding(18.dp),
    ) {
        Text(
            "TERMAL KORUMA",
            color = WrColors.Danger.copy(alpha = a),
            style = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.Bold),
        )
        Spacer(Modifier.height(4.dp))
        Text(detail, color = Color(0xFFFFD6D6), style = TextStyle(fontSize = 14.sp))
    }
}
