package com.juwei.t9ppro.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.juwei.t9ppro.ui.MeterUiState
import com.juwei.t9ppro.ui.theme.MeterColors
import java.util.Locale

/**
 * 竖屏「统计」页：当前分段统计、电费估算、表体累计与远控、线阻测试、屏幕常亮开关。
 */
@Composable
fun StatsScreen(
    state: MeterUiState,
    onUpdatePrice: (Double) -> Unit,
    onNewSegment: () -> Unit,
    onClearBuffer: () -> Unit,
    onSendCommand: (String) -> Unit,
    onToggleKeepScreen: () -> Unit,
    onRequestBatteryOpt: () -> Unit,
    onCaptureIdle: () -> Unit,
    onCaptureLoad: () -> Unit,
    onClearCable: () -> Unit
) {
    val s = state.currentSample
    val seg = state.curSegment
    var priceText by remember(state.pricePerKwh) { mutableStateOf(String.format(Locale.US, "%.2f", state.pricePerKwh)) }
    var confirmReset by remember { mutableStateOf<String?>(null) }

    val avgP = seg?.pAvg ?: s?.power ?: 0.0
    val dayKwh = avgP * 24.0 / 1000.0
    val monKwh = dayKwh * 30.0

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // 本机设备实时电池信息与后台保活
        val bat = state.deviceBattery
        PanelBox("本机设备电池（与采样同步写入 CSV）") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                KvCell("实时电量", bat?.levelPct?.let { "$it%" } ?: "--", Color(0xFF3DE09A), Modifier.weight(1f))
                KvCell("电池电压", bat?.voltageV?.let { String.format(Locale.US, "%.3f V", it) } ?: "--", Color(0xFF2AF5FF), Modifier.weight(1f))
                KvCell("电池电流", bat?.currentMa?.let { String.format(Locale.US, "%+.0f mA", it) } ?: "--", Color(0xFFB28CFF), Modifier.weight(1f))
            }
            Text(
                text = "状态：${bat?.statusLabel ?: "未知"} · 电池功率：${bat?.powerW?.let { String.format(Locale.US, "%+.2f W", it) } ?: "--"} · 原始电流：${bat?.rawCurrent ?: "--"} (${bat?.unitLabel ?: "--"})",
                color = MeterColors.Text3,
                fontSize = 10.sp,
                style = monoStyle()
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                CtrlBtn(
                    label = if (state.keepScreenOn) "屏幕常亮：开" else "屏幕常亮：关",
                    bg = if (state.keepScreenOn) MeterColors.Online.copy(alpha = 0.16f) else MeterColors.Bg2,
                    fg = if (state.keepScreenOn) MeterColors.Online else MeterColors.Text2,
                    modifier = Modifier.weight(1f),
                    onClick = onToggleKeepScreen
                )
                CtrlBtn(
                    label = "忽略电池优化（后台保活）",
                    bg = MeterColors.Bg2,
                    fg = MeterColors.Voltage,
                    modifier = Modifier.weight(1.25f),
                    onClick = onRequestBatteryOpt
                )
            }
        }

        // 当前段实时统计
        PanelBox("当前设备分段统计（段 #${seg?.id ?: 1}）", rightAction = "手动新段" to onNewSegment) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                KvCell("本段时长", fmtDuration((seg?.durationSec ?: 0.0).toLong()), MeterColors.Text, Modifier.weight(1f))
                KvCell("Δ容量", String.format(Locale.US, "%.1f mAh", seg?.mah ?: 0.0), MeterColors.Current, Modifier.weight(1f))
                KvCell("Δ能量", String.format(Locale.US, "%.4f Wh", seg?.wh ?: 0.0), MeterColors.Power, Modifier.weight(1f))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                KvCell("均压/最低", seg?.let { String.format(Locale.US, "%.2f/%.2fV", it.vAvg, it.vMin) } ?: "--", MeterColors.Voltage, Modifier.weight(1f))
                KvCell("均流/峰流", seg?.let { String.format(Locale.US, "%.2f/%.2fA", it.iAvg, it.iMax) } ?: "--", MeterColors.Current, Modifier.weight(1f))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                KvCell("均功/峰功", seg?.let { String.format(Locale.US, "%.2f/%.2fW", it.pAvg, it.pMax) } ?: "--", MeterColors.Power, Modifier.weight(1f))
                KvCell("等效电阻", s?.resistanceOhm?.let { String.format(Locale.US, "%.2f Ω", it) } ?: "-- Ω", MeterColors.Text, Modifier.weight(1f))
            }
        }

        // 电费估算（挂路由器 / NAS 刚需）
        PanelBox("电费估算（按当前平均功率）") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = priceText,
                    onValueChange = { txt ->
                        priceText = txt
                        txt.toDoubleOrNull()?.let { onUpdatePrice(it) }
                    },
                    label = { Text("电价（元/度）", fontSize = 10.sp) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    textStyle = monoStyle().copy(color = MeterColors.Text, fontSize = 13.sp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = MeterColors.Voltage,
                        unfocusedBorderColor = MeterColors.Line,
                        focusedLabelColor = MeterColors.Voltage,
                        unfocusedLabelColor = MeterColors.Text3
                    ),
                    modifier = Modifier.weight(1f)
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    KvCell("预计日耗", String.format(Locale.US, "%.3f度 / ¥%.2f", dayKwh, dayKwh * state.pricePerKwh), MeterColors.Text)
                    KvCell("预计月耗", String.format(Locale.US, "%.2f度 / ¥%.2f", monKwh, monKwh * state.pricePerKwh), MeterColors.Voltage)
                }
            }
        }

        // 表体累计参数与折叠控制（防误触清零）
        var showMeterCtrl by remember { mutableStateOf(false) }
        PanelBox(
            title = "表体累计参数",
            rightAction = (if (showMeterCtrl) "收起控制" else "按键/清零") to { showMeterCtrl = !showMeterCtrl }
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                KvCell("表体总容量", s?.let { String.format(Locale.US, "%.0f mAh", it.capMah) } ?: "--", MeterColors.Text, Modifier.weight(1f))
                KvCell("表体总能量", s?.let { String.format(Locale.US, "%.2f Wh", it.eleWh) } ?: "--", MeterColors.Text, Modifier.weight(1f))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                KvCell("表体计时", s?.let { fmtDuration(it.elapsedSec) } ?: "--", MeterColors.Text, Modifier.weight(1f))
                KvCell(
                    "保护阈值 / 背光",
                    s?.let { String.format(Locale.US, "%.1fV/%.1fA · %ds", it.ovpV, it.ocpA, it.backlightSec) } ?: "--",
                    MeterColors.Text2,
                    Modifier.weight(1f)
                )
            }
            if (showMeterCtrl) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    CtrlBtn("表屏翻页", MeterColors.Bg2, MeterColors.Text, Modifier.weight(1f)) { onSendCommand("next_page") }
                    CtrlBtn("背光 60s", MeterColors.Bg2, MeterColors.Text, Modifier.weight(1f)) { onSendCommand("backlight_60") }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    CtrlBtn("清零 Wh", MeterColors.Bg2, MeterColors.Danger, Modifier.weight(1f)) { confirmReset = "reset_wh" }
                    CtrlBtn("清零 mAh", MeterColors.Bg2, MeterColors.Danger, Modifier.weight(1f)) { confirmReset = "reset_ah" }
                    CtrlBtn("清曲线", MeterColors.Bg2, MeterColors.Text2, Modifier.weight(1f), onClick = onClearBuffer)
                }
            }
        }

        // 两步压降线阻估算
        val v0 = state.cableV0
        val v1 = state.cableV1
        val i1 = state.cableI1
        val mohm = if (v0 != null && v1 != null && i1 != null && i1 >= 0.05) ((v0 - v1) / i1) * 1000.0 else null
        PanelBox("两步压降线阻测试") {
            Text(
                "① 充电头直插表采空载 V0；② 串入待测线与负载（≥0.05A）采 V1/I1。",
                color = MeterColors.Text3,
                fontSize = 10.sp
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                CtrlBtn("① 空载 V0", MeterColors.Bg2, MeterColors.Voltage, Modifier.weight(1f), onCaptureIdle)
                CtrlBtn("② 带载 V1/I1", MeterColors.Bg2, MeterColors.Power, Modifier.weight(1f), onCaptureLoad)
                CtrlBtn("重置", MeterColors.Bg2, MeterColors.Text3, Modifier.weight(0.6f), onClearCable)
            }
            Text(
                String.format(
                    Locale.US,
                    "V0=%s | V1=%s | I1=%s",
                    v0?.let { String.format(Locale.US, "%.3fV", it) } ?: "--",
                    v1?.let { String.format(Locale.US, "%.3fV", it) } ?: "--",
                    i1?.let { String.format(Locale.US, "%.2fA", it) } ?: "--"
                ),
                color = MeterColors.Text2,
                fontSize = 11.sp,
                style = monoStyle()
            )
            if (mohm != null) {
                val (grade, col) = when {
                    mohm < 100 -> "极佳" to MeterColors.Online
                    mohm < 200 -> "良好" to MeterColors.Current
                    mohm < 350 -> "一般" to MeterColors.Warn
                    else -> "偏大" to MeterColors.Danger
                }
                Text(
                    String.format(Locale.US, "线阻 ≈ %.1f mΩ（%s）", mohm, grade),
                    color = col,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    style = monoStyle()
                )
            }
        }
        Spacer(Modifier.height(4.dp))
    }

    confirmReset?.let { act ->
        AlertDialog(
            onDismissRequest = { confirmReset = null },
            containerColor = MeterColors.Bg2,
            title = { Text("确认清零", color = MeterColors.Text, fontSize = 15.sp) },
            text = {
                Text(
                    "确定要向表体下发「${if (act == "reset_wh") "清零 Wh" else "清零 mAh"}」指令吗？",
                    color = MeterColors.Text2,
                    fontSize = 12.sp
                )
            },
            dismissButton = {
                TextButton(onClick = { confirmReset = null }) { Text("取消", color = MeterColors.Text2) }
            },
            confirmButton = {
                TextButton(onClick = { onSendCommand(act); confirmReset = null }) {
                    Text("确认下发", color = MeterColors.Danger)
                }
            }
        )
    }
}

@Composable
fun PanelBox(
    title: String,
    rightAction: Pair<String, () -> Unit>? = null,
    content: @Composable () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(4.dp))
            .background(MeterColors.Bg1)
            .border(1.dp, MeterColors.Line, RoundedCornerShape(4.dp))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MeterColors.Bg2)
                .padding(horizontal = 8.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(title, color = MeterColors.Text2, fontSize = 10.sp, fontWeight = FontWeight.Bold)
            if (rightAction != null) {
                MiniBtn(rightAction.first, false, MeterColors.Voltage, rightAction.second)
            }
        }
        Column(
            modifier = Modifier.fillMaxWidth().padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            content()
        }
    }
}

@Composable
private fun KvCell(label: String, value: String, color: Color, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(3.dp))
            .background(MeterColors.Bg0)
            .border(1.dp, MeterColors.Line, RoundedCornerShape(3.dp))
            .padding(horizontal = 7.dp, vertical = 5.dp)
    ) {
        Text(label, color = MeterColors.Text3, fontSize = 9.sp)
        Text(value, color = color, fontSize = 12.sp, fontWeight = FontWeight.Bold, style = monoStyle(), maxLines = 1)
    }
}

@Composable
fun CtrlBtn(
    label: String,
    bg: Color,
    fg: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(3.dp))
            .background(bg)
            .border(1.dp, MeterColors.Line, RoundedCornerShape(3.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(label, color = fg, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
    }
}
