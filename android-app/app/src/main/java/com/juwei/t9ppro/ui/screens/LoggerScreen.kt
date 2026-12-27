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
    val meterOnline = s?.isMeterConnected == true
    val visibleSamples = remember(state.samples, state.chartWindowSec) {
        val all = state.samples
        if (all.isEmpty() || state.chartWindowSec == 0) all
        else {
            val cutoff = all.last().timestampMs - state.chartWindowSec * 1000L
            all.filter { it.timestampMs >= cutoff }
        }
    }
    val hasMeterInView = remember(visibleSamples) { visibleSamples.any { it.isMeterConnected } }
    // 未连接电流表且用户未手动勾选本机电池通道时，自动在曲线上显示本机电池电压与电流
    val effectiveChannels = remember(state.enabledChannels, hasMeterInView) {
        val hasBatChannel = state.enabledChannels.any {
            it == ChartChannel.DEV_SOC || it == ChartChannel.DEV_V || it == ChartChannel.DEV_MA
        }
        if (!hasMeterInView && !hasBatChannel) {
            setOf(ChartChannel.DEV_V, ChartChannel.DEV_MA)
        } else {
            state.enabledChannels
        }
    }
    val showingAutoBatFallback = !hasMeterInView && effectiveChannels != state.enabledChannels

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
        // 1. 顶部紧凑 3 联 KPI（未连接电流表时显示 0.00 并标明未连接）
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MeterColors.Bg1)
                .padding(horizontal = 6.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            CompactKpi(
                label = "VBUS",
                value = if (meterOnline) String.format(Locale.US, "%.2f", s!!.vbus) else "0.00",
                unit = "V",
                sub = if (meterOnline) {
                    seg?.let { String.format(Locale.US, "低%.2f 峰%.2f", it.vMin, it.vMax) } ?: "低-- 峰--"
                } else "未连接",
                color = if (meterOnline) MeterColors.Voltage else MeterColors.Text3,
                modifier = Modifier.weight(1f)
            )
            CompactKpi(
                label = "IBUS",
                value = if (meterOnline) String.format(Locale.US, "%.2f", s!!.ibus) else "0.00",
                unit = "A",
                sub = if (meterOnline) {
                    seg?.let { String.format(Locale.US, "均%.2f 峰%.2f", it.iAvg, it.iMax) } ?: "均-- 峰--"
                } else "未连接",
                color = if (meterOnline) MeterColors.Current else MeterColors.Text3,
                modifier = Modifier.weight(1f)
            )
            CompactKpi(
                label = "POWER",
                value = if (meterOnline) String.format(Locale.US, "%.2f", s!!.power) else "0.00",
                unit = "W",
                sub = if (meterOnline) {
                    seg?.let { String.format(Locale.US, "均%.2f 峰%.2f", it.pAvg, it.pMax) } ?: "均-- 峰--"
                } else "未连接",
                color = if (meterOnline) MeterColors.Power else MeterColors.Text3,
                modifier = Modifier.weight(1f)
            )
        }

        // 1.5 本机设备实时电池状态条（电量 / 电压 / 电流 / 功率，离线持续监控）
        val bat = state.deviceBattery
        val batPctText = bat?.levelPct?.let { "$it%" } ?: "--"
        val batVText = bat?.voltageV?.let { String.format(Locale.US, "%.3fV", it) } ?: "--"
        val batMaText = bat?.currentMa?.let { String.format(Locale.US, "%+.0fmA", it) } ?: "--"
        val batWText = bat?.powerW?.let { String.format(Locale.US, "%+.2fW", it) } ?: "--"
        val batStatusText = bat?.statusLabel ?: "未知"
        val batCol = when {
            bat?.isCharging == true -> MeterColors.Online
            bat?.levelPct != null && bat.levelPct <= 20 -> MeterColors.Danger
            else -> MeterColors.Text2
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MeterColors.Bg2)
                .border(0.5.dp, MeterColors.Line)
                .padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(batCol))
                Text("本机", color = MeterColors.Text3, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                Text(batStatusText, color = batCol, fontSize = 10.sp)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(batPctText, color = Color(0xFF3DE09A), fontSize = 10.5.sp, fontWeight = FontWeight.Bold, style = monoStyle())
                Text(batVText, color = Color(0xFF2AF5FF), fontSize = 10.5.sp, style = monoStyle())
                Text(batMaText, color = Color(0xFFB28CFF), fontSize = 10.5.sp, style = monoStyle())
                Text(batWText, color = MeterColors.Power, fontSize = 10.5.sp, style = monoStyle())
            }
        }

        // 2. 工具条：时间窗 + 框选 + 暂停/自动日志/重连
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
                enabled = effectiveChannels,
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
            if (showingAutoBatFallback && visibleSamples.isNotEmpty() && cursorFrac == null && !(r != null && selectMode)) {
                Text(
                    text = "电流表未连接 · 自动显示本机电池电压(V) / 电流(mA)",
                    color = Color(0xFF9EEAF9),
                    fontSize = 9.5.sp,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 4.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(Color(0xCC111317))
                        .border(1.dp, Color(0x662AF5FF), RoundedCornerShape(3.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )
            } else if (r != null && selectMode) {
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
                val batPart = buildString {
                    cs.deviceBatteryPct?.let { append("  电池$it%") }
                    cs.deviceBatteryV?.let { append(String.format(Locale.US, "/%.3fV", it)) }
                    cs.deviceBatteryMa?.let { append(String.format(Locale.US, "/%+.0fmA", it)) }
                }
                val meterTag = if (cs.isMeterConnected) "" else "[未连接] "
                Text(
                    text = String.format(
                        Locale.US,
                        "%s  %s%.2fV  %.2fA  %.2fW  %.0f°C%s",
                        fmtTime(cs.timestampMs), meterTag, cs.vbus, cs.ibus, cs.power, cs.cpuTemp, batPart
                    ),
                    color = MeterColors.Text,
                    fontSize = 9.5.sp,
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
                        when (ch) {
                            ChartChannel.TEMP, ChartChannel.DEV_SOC, ChartChannel.DEV_MA ->
                                String.format(Locale.US, if (ch == ChartChannel.DEV_MA) " %+.0f%s" else " %.0f%s", it, ch.unit)
                            ChartChannel.DEV_V ->
                                String.format(Locale.US, " %.3f%s", it, ch.unit)
                            else ->
                                String.format(Locale.US, " %.2f%s", it, ch.unit)
                        }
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
        // 表头（横向可滑动，含表状态、表体参数与本机实时电池电量/电压/电流/功率）
        val tableScroll = rememberScrollState()
        val tableWidth = 656.dp
        Column(modifier = Modifier.fillMaxWidth().horizontalScroll(tableScroll)) {
            Row(
                modifier = Modifier
                    .width(tableWidth)
                    .background(MeterColors.Bg1)
                    .padding(horizontal = 8.dp, vertical = 3.dp)
            ) {
                Text("时间", color = MeterColors.Text3, fontSize = 9.sp, modifier = Modifier.width(62.dp))
                Text("表状态", color = MeterColors.Text3, fontSize = 9.sp, modifier = Modifier.width(44.dp))
                Text("电压(V)", color = MeterColors.Text3, fontSize = 9.sp, modifier = Modifier.width(54.dp))
                Text("电流(A)", color = MeterColors.Text3, fontSize = 9.sp, modifier = Modifier.width(54.dp))
                Text("功率(W)", color = MeterColors.Text3, fontSize = 9.sp, modifier = Modifier.width(56.dp))
                Text("表温", color = MeterColors.Text3, fontSize = 9.sp, modifier = Modifier.width(40.dp))
                Text("电量%", color = MeterColors.Text3, fontSize = 9.sp, modifier = Modifier.width(46.dp))
                Text("电池(V)", color = MeterColors.Text3, fontSize = 9.sp, modifier = Modifier.width(60.dp))
                Text("电池(mA)", color = MeterColors.Text3, fontSize = 9.sp, modifier = Modifier.width(64.dp))
                Text("电池(W)", color = MeterColors.Text3, fontSize = 9.sp, modifier = Modifier.width(58.dp))
                Text("段", color = MeterColors.Text3, fontSize = 9.sp, modifier = Modifier.width(34.dp))
            }
            HorizontalDivider(color = MeterColors.Line, thickness = 1.dp, modifier = Modifier.width(tableWidth))

            val recentRows = remember(state.samples) { state.samples.takeLast(60).asReversed() }
            LazyColumn(
                modifier = Modifier
                    .width(tableWidth)
                    .height(176.dp)
                    .background(MeterColors.Bg0)
            ) {
                if (recentRows.isEmpty()) {
                    item {
                        Box(
                            modifier = Modifier.width(tableWidth).padding(vertical = 28.dp),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            Text(
                                "  正在采样本机电池充放电数据…",
                                color = MeterColors.Text3,
                                fontSize = 11.sp
                            )
                        }
                    }
                } else {
                    items(recentRows) { r ->
                        val online = r.isMeterConnected
                        Row(
                            modifier = Modifier
                                .width(tableWidth)
                                .padding(horizontal = 8.dp, vertical = 3.5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(fmtTime(r.timestampMs), color = MeterColors.Text2, fontSize = 10.sp, style = monoStyle(), modifier = Modifier.width(62.dp))
                            Text(if (online) "已连" else "未连", color = if (online) MeterColors.Online else MeterColors.Text3, fontSize = 9.5.sp, modifier = Modifier.width(44.dp))
                            Text(String.format(Locale.US, "%.2f", r.vbus), color = if (online) MeterColors.Voltage else MeterColors.Text3, fontSize = 10.sp, style = monoStyle(), modifier = Modifier.width(54.dp))
                            Text(String.format(Locale.US, "%.2f", r.ibus), color = if (online) MeterColors.Current else MeterColors.Text3, fontSize = 10.sp, style = monoStyle(), modifier = Modifier.width(54.dp))
                            Text(String.format(Locale.US, "%.2f", r.power), color = if (online) MeterColors.Power else MeterColors.Text3, fontSize = 10.sp, style = monoStyle(), modifier = Modifier.width(56.dp))
                            Text(if (online) String.format(Locale.US, "%.0f°", r.cpuTemp) else "0°", color = if (online) MeterColors.Temp else MeterColors.Text3, fontSize = 10.sp, style = monoStyle(), modifier = Modifier.width(40.dp))
                            Text(r.deviceBatteryPct?.let { "$it%" } ?: "--", color = Color(0xFF3DE09A), fontSize = 10.sp, style = monoStyle(), modifier = Modifier.width(46.dp))
                            Text(r.deviceBatteryV?.let { String.format(Locale.US, "%.3f", it) } ?: "--", color = Color(0xFF2AF5FF), fontSize = 10.sp, style = monoStyle(), modifier = Modifier.width(60.dp))
                            Text(r.deviceBatteryMa?.let { String.format(Locale.US, "%+.0f", it) } ?: "--", color = Color(0xFFB28CFF), fontSize = 10.sp, style = monoStyle(), modifier = Modifier.width(64.dp))
                            Text(r.deviceBatteryW?.let { String.format(Locale.US, "%+.2f", it) } ?: "--", color = MeterColors.Power, fontSize = 10.sp, style = monoStyle(), modifier = Modifier.width(58.dp))
                            Text(if (online) "#${r.segId}" else "--", color = MeterColors.Text3, fontSize = 10.sp, style = monoStyle(), modifier = Modifier.width(34.dp))
                        }
                        HorizontalDivider(color = Color(0xFF191D25), thickness = 0.5.dp)
                    }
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
                "等待数据采集中…",
                padL + pw / 2f,
                padT + ph / 2f,
                paint
            )
            return@Canvas
        }

        val leftChs = enabled.filter { it.isLeftAxis && !it.selfScale }
        val rightChs = enabled.filter { !it.isLeftAxis && !it.selfScale }
        val selfLeft = enabled.firstOrNull { it.isLeftAxis && it.selfScale }
        val selfRight = enabled.firstOrNull { !it.isLeftAxis && it.selfScale }

        fun bounds(chs: List<ChartChannel>, allowNegative: Boolean = false): Pair<Double, Double> {
            var mn = Double.MAX_VALUE
            var mx = -Double.MAX_VALUE
            chs.forEach { ch ->
                samples.forEach { s ->
                    val v = channelValue(s, ch) ?: return@forEach
                    if (v < mn) mn = v
                    if (v > mx) mx = v
                }
            }
            if (mn == Double.MAX_VALUE) return 0.0 to 1.0
            val minSpan = chs.maxOfOrNull { it.minSpan } ?: 1.0
            val span = (mx - mn).coerceAtLeast(minSpan)
            val lo = if (allowNegative) mn - span * 0.14 else (mn - span * 0.14).coerceAtLeast(0.0)
            return lo to (mx + span * 0.14)
        }

        val lb = if (leftChs.isNotEmpty()) bounds(leftChs) else selfLeft?.let { bounds(listOf(it)) }
        val rb = if (rightChs.isNotEmpty()) bounds(rightChs) else selfRight?.let { bounds(listOf(it), allowNegative = it == ChartChannel.DEV_MA) }
        val leftLabelColor = leftChs.firstOrNull()?.colorHex ?: selfLeft?.colorHex
        val rightLabelColor = rightChs.firstOrNull()?.colorHex ?: selfRight?.colorHex
        val leftFmt = if (leftChs.isEmpty() && selfLeft == ChartChannel.DEV_V) "%.3f" else "%.2f"
        val rightFmt = if (rightChs.isEmpty() && (selfRight == ChartChannel.DEV_MA || selfRight == ChartChannel.DEV_SOC)) "%.0f" else "%.2f"

        if (lb != null && leftLabelColor != null) {
            paint.color = leftLabelColor.toInt()
            paint.textAlign = android.graphics.Paint.Align.RIGHT
            for (i in 0..4) {
                val v = lb.second - (lb.second - lb.first) * i / 4.0
                drawContext.canvas.nativeCanvas.drawText(
                    String.format(Locale.US, leftFmt, v),
                    padL - 4.dp.toPx(),
                    padT + ph * i / 4f + 3.dp.toPx(),
                    paint
                )
            }
        }
        if (rb != null && rightLabelColor != null) {
            paint.color = rightLabelColor.toInt()
            paint.textAlign = android.graphics.Paint.Align.LEFT
            for (i in 0..4) {
                val v = rb.second - (rb.second - rb.first) * i / 4.0
                drawContext.canvas.nativeCanvas.drawText(
                    String.format(Locale.US, rightFmt, v),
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
            val b = if (ch.selfScale) {
                bounds(listOf(ch), allowNegative = ch == ChartChannel.DEV_MA)
            } else if (ch.isLeftAxis) {
                lb
            } else {
                rb
            }
            if (b != null) {
                val path = Path()
                var started = false
                samples.forEachIndexed { idx, s ->
                    val v = channelValue(s, ch) ?: return@forEachIndexed
                    val x = padL + idx * stepX
                    val ratio = ((v - b.first) / (b.second - b.first).coerceAtLeast(0.0001))
                        .toFloat()
                        .coerceIn(0f, 1f)
                    val y = padT + ph - ratio * ph
                    if (!started) {
                        path.moveTo(x, y)
                        started = true
                    } else {
                        path.lineTo(x, y)
                    }
                }
                if (started) {
                    drawPath(path, Color(ch.colorHex), style = Stroke(2.2f, cap = StrokeCap.Round))
                }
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

private fun channelValue(s: TelemetrySample, ch: ChartChannel): Double? = when (ch) {
    ChartChannel.VBUS -> s.vbus
    ChartChannel.IBUS -> s.ibus
    ChartChannel.POWER -> s.power
    ChartChannel.TEMP -> s.cpuTemp
    ChartChannel.DEV_SOC -> s.deviceBatteryPct?.toDouble()
    ChartChannel.DEV_V -> s.deviceBatteryV
    ChartChannel.DEV_MA -> s.deviceBatteryMa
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
