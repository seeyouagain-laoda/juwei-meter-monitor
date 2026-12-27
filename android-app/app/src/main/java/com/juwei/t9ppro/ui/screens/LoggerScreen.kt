package com.juwei.t9ppro.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.juwei.t9ppro.model.ChartChannel
import com.juwei.t9ppro.model.RangeSummary
import com.juwei.t9ppro.model.TelemetrySample
import com.juwei.t9ppro.ui.MeterUiState
import com.juwei.t9ppro.ui.theme.MeterColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val WINDOW_OPTS = listOf(30 to "30s", 60 to "1m", 300 to "5m", 900 to "15m", 0 to "全部")

/**
 * 手机端竖屏 POWER-Z 风格「记录仪」主屏：
 * 上 KPI 紧凑条 + 状态健康条 + 中双 Y 轴精密示波图（支持框选与十字游标）+ 通道开关 + 下实时采样表。
 */
@Composable
fun LoggerScreen(
    state: MeterUiState,
    onToggleChannel: (ChartChannel) -> Unit,
    onSelectWindow: (Int) -> Unit,
    onRangeChange: (RangeSummary?) -> Unit,
    onTogglePause: () -> Unit,
    onToggleAutoLog: () -> Unit,
    onReconnect: () -> Unit
) {
    val s = state.currentSample
    val seg = state.curSegment
    val visibleSamples = remember(state.samples, state.chartWindowSec) {
        val all = state.samples
        if (all.isEmpty() || state.chartWindowSec == 0) all
        else {
            val cutoff = all.last().timestampMs - state.chartWindowSec * 1000L
            all.filter { it.timestampMs >= cutoff }
        }
    }

    var cursorFrac by remember { mutableStateOf<Float?>(null) }
    var selectMode by remember { mutableStateOf(false) }
    var selA by remember { mutableStateOf<Float?>(null) }
    var selB by remember { mutableStateOf<Float?>(null) }

    fun recomputeRange(a: Float?, b: Float?) {
        if (a == null || b == null || visibleSamples.size < 2) {
            onRangeChange(null)
            return
        }
        val i0 = (minOf(a, b).coerceIn(0f, 1f) * (visibleSamples.size - 1)).toInt()
        val i1 = (maxOf(a, b).coerceIn(0f, 1f) * (visibleSamples.size - 1)).toInt()
        if (i1 <= i0) {
            onRangeChange(null)
            return
        }
        val sl = visibleSamples.subList(i0, i1 + 1)
        val dt = ((sl.last().timestampMs - sl.first().timestampMs) / 1000.0).coerceAtLeast(0.1)
        var wh = 0.0
        var mah = 0.0
        for (k in 1 until sl.size) {
            val ds = ((sl[k].timestampMs - sl[k - 1].timestampMs) / 1000.0).coerceIn(0.0, 5.0)
            wh += sl[k].power * (ds / 3600.0)
            mah += sl[k].ibus * 1000.0 * (ds / 3600.0)
        }
        onRangeChange(
            RangeSummary(
                durationSec = dt,
                deltaMah = mah,
                deltaWh = wh,
                avgVoltage = sl.map { it.vbus }.average(),
                avgCurrent = sl.map { it.ibus }.average(),
                avgPower = sl.map { it.power }.average(),
                maxPower = sl.maxOf { it.power }
            )
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MeterColors.Bg0)
    ) {
        // 1. 顶部紧凑 3 联 KPI（金黄 V / 亮蓝 I / 玫红 W）
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MeterColors.Bg1)
                .padding(horizontal = 6.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            CompactKpi(
                label = "VBUS",
                value = s?.let { String.format(Locale.US, "%.2f", it.vbus) } ?: "--",
                unit = "V",
                sub = seg?.let { String.format(Locale.US, "低%.2f 峰%.2f", it.vMin, it.vMax) } ?: "低-- 峰--",
                color = MeterColors.Voltage,
                modifier = Modifier.weight(1f)
            )
            CompactKpi(
                label = "IBUS",
                value = s?.let { String.format(Locale.US, "%.2f", it.ibus) } ?: "--",
                unit = "A",
                sub = seg?.let { String.format(Locale.US, "均%.2f 峰%.2f", it.iAvg, it.iMax) } ?: "均-- 峰--",
                color = MeterColors.Current,
                modifier = Modifier.weight(1f)
            )
            CompactKpi(
                label = "POWER",
                value = s?.let { String.format(Locale.US, "%.2f", it.power) } ?: "--",
                unit = "W",
                sub = seg?.let { String.format(Locale.US, "均%.2f 峰%.2f", it.pAvg, it.pMax) } ?: "均-- 峰--",
                color = MeterColors.Power,
                modifier = Modifier.weight(1f)
            )
        }

        // 2. 工具条：时间窗 + 框选 + 暂停/自动日志/重连（已移除 5V 供电提示条）
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MeterColors.Bg1)
                .padding(horizontal = 6.dp, vertical = 4.dp)
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            WINDOW_OPTS.forEach { (sec, lbl) ->
                val active = state.chartWindowSec == sec
                MiniBtn(lbl, active, MeterColors.Voltage) {
                    selA = null; selB = null; onRangeChange(null)
                    onSelectWindow(sec)
                }
            }
            Spacer(Modifier.width(4.dp))
            MiniBtn(if (selectMode) "框选中" else "框选", selectMode, MeterColors.Warn) {
                selectMode = !selectMode
                if (!selectMode) { selA = null; selB = null; onRangeChange(null) }
                else cursorFrac = null
            }
            MiniBtn(if (state.isPaused) "继续" else "暂停", state.isPaused, MeterColors.Current, onTogglePause)
            MiniBtn(if (state.autoLog) "自动日志:开" else "自动日志:关", state.autoLog, MeterColors.Online, onToggleAutoLog)
            MiniBtn("重连", false, MeterColors.Current, onReconnect)
        }
        HorizontalDivider(color = MeterColors.Line, thickness = 1.dp)

        // 4. 双 Y 轴精密示波画布
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1.0f)
                .background(Color(0xFF090B0F))
        ) {
            DualAxisChart(
                samples = visibleSamples,
                enabled = state.enabledChannels,
                cursorFrac = cursorFrac,
                selA = selA,
                selB = selB,
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(selectMode, visibleSamples.size) {
                        detectTapGestures { off ->
                            val padL = 40.dp.toPx()
                            val padR = 40.dp.toPx()
                            val f = ((off.x - padL) / (size.width - padL - padR).coerceAtLeast(1f)).coerceIn(0f, 1f)
                            if (selectMode) {
                                selA = f; selB = null; onRangeChange(null)
                            } else {
                                cursorFrac = f
                            }
                        }
                    }
                    .pointerInput(selectMode, visibleSamples.size) {
                        detectHorizontalDragGestures(
                            onDragStart = { off ->
                                val padL = 40.dp.toPx()
                                val padR = 40.dp.toPx()
                                val f = ((off.x - padL) / (size.width - padL - padR).coerceAtLeast(1f)).coerceIn(0f, 1f)
                                if (selectMode) { selA = f; selB = f } else cursorFrac = f
                            },
                            onHorizontalDrag = { change, _ ->
                                change.consume()
                                val padL = 40.dp.toPx()
                                val padR = 40.dp.toPx()
                                val f = ((change.position.x - padL) / (size.width - padL - padR).coerceAtLeast(1f)).coerceIn(0f, 1f)
                                if (selectMode) { selB = f; recomputeRange(selA, selB) } else cursorFrac = f
                            }
                        )
                    }
            )

            // 浮层：区间框选结果 或 十字游标读数
            val r = state.rangeSummary
            if (r != null && selectMode) {
                Text(
                    text = String.format(
                        Locale.US,
                        "框选 %.0fs | Δ%.1fmAh | Δ%.3fWh | 均%.2f/峰%.2fW",
                        r.durationSec, r.deltaMah, r.deltaWh, r.avgPower, r.maxPower
                    ),
                    color = Color(0xFFFFD47A),
                    fontSize = 10.sp,
                    style = monoStyle(),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 4.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(Color(0xEE1D2129))
                        .border(1.dp, MeterColors.Warn.copy(alpha = 0.7f), RoundedCornerShape(3.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )
            } else if (cursorFrac != null && visibleSamples.isNotEmpty()) {
                val idx = (cursorFrac!!.coerceIn(0f, 1f) * (visibleSamples.size - 1)).toInt()
                val cs = visibleSamples[idx]
                Text(
                    text = String.format(
                        Locale.US,
                        "%s  %.2fV  %.2fA  %.2fW  %.0f°C",
                        fmtTime(cs.timestampMs), cs.vbus, cs.ibus, cs.power, cs.cpuTemp
                    ),
                    color = MeterColors.Text,
                    fontSize = 10.sp,
                    style = monoStyle(),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 4.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(Color(0xE6111317))
                        .border(1.dp, MeterColors.LineHi, RoundedCornerShape(3.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
        }

        // 5. 通道开关横滑栏
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MeterColors.Bg1)
                .border(0.5.dp, MeterColors.Line)
                .padding(horizontal = 6.dp, vertical = 5.dp)
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            ChartChannel.entries.forEach { ch ->
                val on = ch in state.enabledChannels
                val col = Color(ch.colorHex)
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(3.dp))
                        .background(if (on) MeterColors.Bg3 else MeterColors.Bg0)
                        .border(1.dp, if (on) col else MeterColors.Line, RoundedCornerShape(3.dp))
                        .clickable { onToggleChannel(ch) }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(Modifier.size(6.dp).clip(CircleShape).background(if (on) col else MeterColors.Text3))
                    Spacer(Modifier.width(4.dp))
                    val latest = s?.let { channelValue(it, ch) }
                    val num = latest?.let {
                        if (ch == ChartChannel.TEMP) String.format(Locale.US, " %.0f°C", it)
                        else String.format(Locale.US, " %.2f%s", it, ch.unit)
                    } ?: ""
                    Text(
                        text = "${ch.label}$num",
                        color = if (on) col else MeterColors.Text3,
                        fontSize = 10.sp,
                        style = monoStyle()
                    )
                }
            }
        }

        // 6. 底部紧凑实时采样明细表（最新在顶，竖屏一眼可见所有数值在跳动）
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MeterColors.Bg2)
                .padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("实时采样记录（最新在顶）", color = MeterColors.Text2, fontSize = 10.sp, fontWeight = FontWeight.Bold)
            Text("共 ${state.samples.size} 条 · 段 #${seg?.id ?: 1}", color = MeterColors.Text3, fontSize = 10.sp, style = monoStyle())
        }
        // 表头（极简：时间 | V | A | W | 表温 | 段）
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MeterColors.Bg1)
                .padding(horizontal = 8.dp, vertical = 3.dp)
        ) {
            Text("时间", color = MeterColors.Text3, fontSize = 9.sp, modifier = Modifier.weight(1.3f))
            Text("电压(V)", color = MeterColors.Text3, fontSize = 9.sp, modifier = Modifier.weight(1.0f))
            Text("电流(A)", color = MeterColors.Text3, fontSize = 9.sp, modifier = Modifier.weight(1.0f))
            Text("功率(W)", color = MeterColors.Text3, fontSize = 9.sp, modifier = Modifier.weight(1.0f))
            Text("表温(°C)", color = MeterColors.Text3, fontSize = 9.sp, modifier = Modifier.weight(0.95f))
            Text("段", color = MeterColors.Text3, fontSize = 9.sp, modifier = Modifier.weight(0.55f))
        }
        HorizontalDivider(color = MeterColors.Line, thickness = 1.dp)

        val recentRows = remember(state.samples) { state.samples.takeLast(60).asReversed() }
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .height(176.dp)
                .background(MeterColors.Bg0)
        ) {
            if (recentRows.isEmpty()) {
                item {
                    Box(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 28.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            "暂无实测数据 · 点击顶部设备条连接 UC96_SPP / BLE / OTG",
                            color = MeterColors.Text3,
                            fontSize = 11.sp
                        )
                    }
                }
            } else {
                items(recentRows) { r ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 3.5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(fmtTime(r.timestampMs), color = MeterColors.Text2, fontSize = 10.sp, style = monoStyle(), modifier = Modifier.weight(1.3f))
                        Text(String.format(Locale.US, "%.2f", r.vbus), color = MeterColors.Voltage, fontSize = 10.sp, style = monoStyle(), modifier = Modifier.weight(1.0f))
                        Text(String.format(Locale.US, "%.2f", r.ibus), color = MeterColors.Current, fontSize = 10.sp, style = monoStyle(), modifier = Modifier.weight(1.0f))
                        Text(String.format(Locale.US, "%.2f", r.power), color = MeterColors.Power, fontSize = 10.sp, style = monoStyle(), modifier = Modifier.weight(1.0f))
                        Text(String.format(Locale.US, "%.0f", r.cpuTemp), color = MeterColors.Temp, fontSize = 10.sp, style = monoStyle(), modifier = Modifier.weight(0.95f))
                        Text("#${r.segId}", color = MeterColors.Text3, fontSize = 10.sp, style = monoStyle(), modifier = Modifier.weight(0.55f))
                    }
                    HorizontalDivider(color = Color(0xFF191D25), thickness = 0.5.dp)
                }
            }
        }
    }
}

@Composable
private fun CompactKpi(
    label: String,
    value: String,
    unit: String,
    sub: String,
    color: Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(4.dp))
            .background(MeterColors.Bg0)
            .border(1.dp, MeterColors.Line, RoundedCornerShape(4.dp))
            .padding(start = 6.dp, end = 6.dp, top = 5.dp, bottom = 4.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.width(3.dp).height(10.dp).background(color))
            Spacer(Modifier.width(3.dp))
            Text(label, color = color, fontSize = 9.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            Text(unit, color = MeterColors.Text3, fontSize = 9.sp)
        }
        Text(
            text = value,
            color = color,
            fontSize = 23.sp,
            fontWeight = FontWeight.Bold,
            style = monoStyle().copy(letterSpacing = (-0.8).sp),
            maxLines = 1
        )
        Text(sub, color = MeterColors.Text3, fontSize = 8.5.sp, style = monoStyle(), maxLines = 1)
    }
}

@Composable
fun MiniBtn(label: String, active: Boolean, accent: Color, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(3.dp))
            .background(if (active) accent.copy(alpha = 0.2f) else MeterColors.Bg0)
            .border(1.dp, if (active) accent else MeterColors.Line, RoundedCornerShape(3.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 3.dp)
    ) {
        Text(
            text = label,
            color = if (active) accent else MeterColors.Text2,
            fontSize = 10.sp,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium
        )
    }
}

@Composable
private fun DualAxisChart(
    samples: List<TelemetrySample>,
    enabled: Set<ChartChannel>,
    cursorFrac: Float?,
    selA: Float?,
    selB: Float?,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val padL = 40.dp.toPx()
        val padR = 40.dp.toPx()
        val padT = 10.dp.toPx()
        val padB = 18.dp.toPx()
        val pw = size.width - padL - padR
        val ph = size.height - padT - padB
        if (pw <= 10f || ph <= 10f) return@Canvas

        // 精密网格
        val dash = PathEffect.dashPathEffect(floatArrayOf(4f, 4f))
        for (i in 0..4) {
            val y = padT + ph * i / 4f
            drawLine(Color(0xFF1D232E), Offset(padL, y), Offset(padL + pw, y), 1f, pathEffect = dash)
        }
        for (i in 0..4) {
            val x = padL + pw * i / 4f
            drawLine(Color(0xFF1D232E), Offset(x, padT), Offset(x, padT + ph), 1f, pathEffect = dash)
        }
        drawRect(
            color = Color(0xFF2B3342),
            topLeft = Offset(padL, padT),
            size = Size(pw, ph),
            style = Stroke(1f)
        )

        val paint = android.graphics.Paint().apply {
            isAntiAlias = true
            textSize = 9.sp.toPx()
            typeface = android.graphics.Typeface.MONOSPACE
        }

        if (samples.size < 2) {
            paint.color = android.graphics.Color.parseColor("#525D70")
            paint.textAlign = android.graphics.Paint.Align.CENTER
            paint.textSize = 11.sp.toPx()
            drawContext.canvas.nativeCanvas.drawText(
                "等待真实串口数据流入…",
                padL + pw / 2f,
                padT + ph / 2f,
                paint
            )
            return@Canvas
        }

        val leftChs = enabled.filter { it.isLeftAxis }
        val rightChs = enabled.filter { !it.isLeftAxis }

        fun bounds(chs: List<ChartChannel>): Pair<Double, Double> {
            var mn = Double.MAX_VALUE
            var mx = -Double.MAX_VALUE
            chs.forEach { ch ->
                samples.forEach { s ->
                    val v = channelValue(s, ch)
                    if (v < mn) mn = v
                    if (v > mx) mx = v
                }
            }
            val minSpan = chs.maxOfOrNull { it.minSpan } ?: 1.0
            val span = (mx - mn).coerceAtLeast(minSpan)
            return (mn - span * 0.14).coerceAtLeast(0.0) to (mx + span * 0.14)
        }

        val lb = if (leftChs.isNotEmpty()) bounds(leftChs) else null
        val rb = if (rightChs.isNotEmpty()) bounds(rightChs) else null

        if (lb != null) {
            paint.color = leftChs.first().colorHex.toInt()
            paint.textAlign = android.graphics.Paint.Align.RIGHT
            for (i in 0..4) {
                val v = lb.second - (lb.second - lb.first) * i / 4.0
                drawContext.canvas.nativeCanvas.drawText(
                    String.format(Locale.US, "%.2f", v),
                    padL - 4.dp.toPx(),
                    padT + ph * i / 4f + 3.dp.toPx(),
                    paint
                )
            }
        }
        if (rb != null) {
            paint.color = rightChs.first().colorHex.toInt()
            paint.textAlign = android.graphics.Paint.Align.LEFT
            for (i in 0..4) {
                val v = rb.second - (rb.second - rb.first) * i / 4.0
                drawContext.canvas.nativeCanvas.drawText(
                    String.format(Locale.US, "%.2f", v),
                    padL + pw + 4.dp.toPx(),
                    padT + ph * i / 4f + 3.dp.toPx(),
                    paint
                )
            }
        }

        // X 轴时间刻度
        paint.color = android.graphics.Color.parseColor("#7A8599")
        paint.textAlign = android.graphics.Paint.Align.CENTER
        for (i in 0..4) {
            val idx = ((samples.size - 1) * i / 4)
            drawContext.canvas.nativeCanvas.drawText(
                fmtTime(samples[idx].timestampMs),
                padL + pw * i / 4f,
                padT + ph + 13.dp.toPx(),
                paint
            )
        }

        // 框选阴影
        if (selA != null && selB != null) {
            val x0 = padL + minOf(selA, selB) * pw
            val x1 = padL + maxOf(selA, selB) * pw
            drawRect(
                color = MeterColors.Warn.copy(alpha = 0.16f),
                topLeft = Offset(x0, padT),
                size = Size((x1 - x0).coerceAtLeast(2f), ph)
            )
            drawLine(MeterColors.Warn, Offset(x0, padT), Offset(x0, padT + ph), 1.5f)
            drawLine(MeterColors.Warn, Offset(x1, padT), Offset(x1, padT + ph), 1.5f)
        }

        val stepX = pw / (samples.size - 1)
        enabled.forEach { ch ->
            val b = if (ch.isLeftAxis) lb else rb
            if (b != null) {
                val path = Path()
                samples.forEachIndexed { idx, s ->
                    val x = padL + idx * stepX
                    val ratio = ((channelValue(s, ch) - b.first) / (b.second - b.first).coerceAtLeast(0.0001))
                        .toFloat()
                        .coerceIn(0f, 1f)
                    val y = padT + ph - ratio * ph
                    if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(path, Color(ch.colorHex), style = Stroke(2.2f, cap = StrokeCap.Round))
            }
        }

        if (cursorFrac != null) {
            val x = padL + cursorFrac.coerceIn(0f, 1f) * pw
            drawLine(
                Color.White.copy(alpha = 0.55f),
                Offset(x, padT),
                Offset(x, padT + ph),
                1.2f,
                pathEffect = dash
            )
        }
    }
}

private fun channelValue(s: TelemetrySample, ch: ChartChannel): Double = when (ch) {
    ChartChannel.VBUS -> s.vbus
    ChartChannel.IBUS -> s.ibus
    ChartChannel.POWER -> s.power
    ChartChannel.TEMP -> s.cpuTemp
}

fun monoStyle(): TextStyle = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontFeatureSettings = "tnum"
)

fun fmtTime(ms: Long): String =
    SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(Date(ms))

fun fmtDuration(totalSec: Long): String {
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) String.format(Locale.US, "%dh%02dm%02ds", h, m, s)
    else if (m > 0) String.format(Locale.US, "%dm%02ds", m, s)
    else "${s}s"
}
