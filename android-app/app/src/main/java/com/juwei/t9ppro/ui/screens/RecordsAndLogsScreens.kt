package com.juwei.t9ppro.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.juwei.t9ppro.model.LogFileInfo
import com.juwei.t9ppro.ui.MeterUiState
import com.juwei.t9ppro.ui.theme.MeterColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 竖屏「记录」页：换设备自动归档分段记录 + CSV 文件录制/导出管理。
 */
@Composable
fun RecordsScreen(
    state: MeterUiState,
    onToggleAutoLog: () -> Unit,
    onSetLogInterval: (Int) -> Unit,
    onToggleAutoStopLowA: () -> Unit,
    onToggleRecord: () -> Unit,
    onNewSegment: () -> Unit,
    onShare: (LogFileInfo) -> Unit,
    onDelete: (LogFileInfo) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // CSV 自动日志开关与保存控制（默认关闭，仅手动点击后开始写入公共下载目录）
        PanelBox(
            title = if (state.isRecording) "正在保存日志（已写 ${state.activeRecordRows} 行）" else "CSV 日志自动保存（默认关闭）",
            rightAction = (if (state.autoLog) "● 自动保存: 开" else "○ 自动保存: 关") to onToggleAutoLog
        ) {
            Text(
                text = "保存位置：手机公共目录「下载/JuweiMeter/」· 未连接电流表时仍记录本机电池（表体列置 0 并标记未连接）",
                color = MeterColors.Voltage,
                fontSize = 10.sp
            )
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("记录间隔", color = MeterColors.Text3, fontSize = 10.sp)
                listOf(1, 2, 5).forEach { sec ->
                    MiniBtn("${sec}s", state.logIntervalSec == sec, MeterColors.Voltage) {
                        onSetLogInterval(sec)
                    }
                }
                MiniBtn(
                    if (state.autoStopLowA) "满电停录:开" else "满电停录:关",
                    state.autoStopLowA,
                    MeterColors.Warn,
                    onToggleAutoStopLowA
                )
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = state.activeRecordName?.let { "当前文件：$it" }
                        ?: if (state.autoLog) "已开启自动保存，收到真实帧即写入 CSV"
                        else "自动保存已关闭：仅手动开启「自动保存」或点「手动录制」才写入",
                    color = MeterColors.Text2,
                    fontSize = 10.sp,
                    modifier = Modifier.weight(1f)
                )
                CtrlBtn(
                    label = if (state.isRecording) "封存保存" else "手动录制",
                    bg = if (state.isRecording) MeterColors.Rec else MeterColors.Online,
                    fg = if (state.isRecording) Color.White else Color(0xFF04140D),
                    modifier = Modifier.padding(start = 8.dp).fillMaxWidth(0.32f),
                    onClick = onToggleRecord
                )
            }
        }

        // 换设备分段归档表
        PanelBox("换设备历史分段（无电或<0.03A持续2s自动归档）", rightAction = "手动归档" to onNewSegment) {
            if (state.segments.isEmpty()) {
                Text("尚无已归档分段。拔掉当前负载换新设备后自动生成。", color = MeterColors.Text3, fontSize = 11.sp)
            } else {
                state.segments.forEach { g ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(3.dp))
                            .background(MeterColors.Bg0)
                            .border(1.dp, MeterColors.Line, RoundedCornerShape(3.dp))
                            .padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(
                                "段 #${g.id} · ${fmtTime(g.startMs)} - ${fmtTime(g.endMs)}",
                                color = MeterColors.Voltage,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                style = monoStyle()
                            )
                            Text(fmtDuration(g.durationSec.toLong()), color = MeterColors.Text2, fontSize = 10.sp, style = monoStyle())
                        }
                        Text(
                            String.format(
                                Locale.US,
                                "均%.2fV(%.2f~%.2f)  均%.2f/峰%.2fA  峰%.2fW  Δ%.1fmAh/%.4fWh",
                                g.vAvg, g.vMin, g.vMax, g.iAvg, g.iMax, g.pMax, g.mah, g.wh
                            ),
                            color = MeterColors.Text,
                            fontSize = 10.sp,
                            style = monoStyle()
                        )
                    }
                }
            }
        }

        // 已保存 CSV 文件列表
        PanelBox("下载/JuweiMeter/ 文件（${state.logFiles.size}）") {
            if (state.logFiles.isEmpty()) {
                Text("暂无录制文件", color = MeterColors.Text3, fontSize = 11.sp)
            } else {
                state.logFiles.forEach { info ->
                    val dateStr = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(info.lastModifiedMs))
                    val sz = if (info.sizeBytes >= 1024) String.format(Locale.US, "%.1fKB", info.sizeBytes / 1024.0) else "${info.sizeBytes}B"
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(3.dp))
                            .background(MeterColors.Bg0)
                            .border(1.dp, MeterColors.Line, RoundedCornerShape(3.dp))
                            .padding(8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(info.name, color = MeterColors.Text, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                            Text("$dateStr · ${info.rowCount}条 · $sz", color = MeterColors.Text3, fontSize = 10.sp, style = monoStyle())
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            MiniBtn("导出", true, MeterColors.Current) { onShare(info) }
                            MiniBtn("删除", false, MeterColors.Danger) { onDelete(info) }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 竖屏「日志」页：最新 36B/64B 原始帧 + 精确到秒的连接事件时间线。
 */
@Composable
fun LogsScreen(state: MeterUiState) {
    val s = state.currentSample
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        PanelBox("最新原始帧 (${if (s?.hasCc == true) "64B HID" else "36B SPP/BLE"})") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    text = s?.let { "${it.source.shortLabel} · ${fmtTime(it.timestampMs)}" } ?: "等待数据",
                    color = MeterColors.Text2,
                    fontSize = 10.sp,
                    style = monoStyle()
                )
                Text(
                    text = if (s == null) "--" else if (s.checksumOk) "校验 OK" else "校验 ERR",
                    color = if (s == null) MeterColors.Text3 else if (s.checksumOk) MeterColors.Online else MeterColors.Danger,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    style = monoStyle()
                )
            }
            Text(
                text = s?.rawHex?.ifBlank { "--" } ?: "暂无报文",
                color = MeterColors.Text,
                fontSize = 10.sp,
                style = monoStyle(),
                lineHeight = 14.sp,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(3.dp))
                    .background(MeterColors.Bg0)
                    .border(1.dp, MeterColors.Line, RoundedCornerShape(3.dp))
                    .padding(7.dp)
            )
        }

        PanelBox("连接与重连事件日志（${state.events.size}）") {
            if (state.events.isEmpty()) {
                Text("暂无事件", color = MeterColors.Text3, fontSize = 11.sp)
            } else {
                state.events.forEach { ev ->
                    val col = when (ev.level) {
                        "ok" -> MeterColors.Online
                        "warn" -> MeterColors.Warn
                        else -> MeterColors.Danger
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(3.dp))
                            .background(MeterColors.Bg0)
                            .padding(horizontal = 7.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(fmtTime(ev.timestampMs), color = MeterColors.Text3, fontSize = 10.sp, style = monoStyle())
                        Text(ev.message, color = col, fontSize = 10.sp)
                    }
                }
            }
        }
    }
}
