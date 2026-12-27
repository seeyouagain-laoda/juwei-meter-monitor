package com.juwei.t9ppro

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.juwei.t9ppro.model.AppTab
import com.juwei.t9ppro.model.ConnectionState
import com.juwei.t9ppro.model.DiscoveredDevice
import com.juwei.t9ppro.model.TransportMode
import com.juwei.t9ppro.ui.MeterUiState
import com.juwei.t9ppro.ui.MeterViewModel
import com.juwei.t9ppro.ui.screens.LoggerScreen
import com.juwei.t9ppro.ui.screens.LogsScreen
import com.juwei.t9ppro.ui.screens.MiniBtn
import com.juwei.t9ppro.ui.screens.RecordsScreen
import com.juwei.t9ppro.ui.screens.StatsScreen
import com.juwei.t9ppro.ui.screens.fmtTime
import com.juwei.t9ppro.ui.screens.monoStyle
import com.juwei.t9ppro.ui.theme.MeterColors
import com.juwei.t9ppro.ui.theme.T9PTheme
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {

    private val vm: MeterViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleUsbIntent(intent)
        setContent {
            T9PTheme {
                PowerMonitorApp(
                    vm = vm,
                    onKeepScreenChanged = { on ->
                        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleUsbIntent(intent)
    }

    private fun handleUsbIntent(intent: Intent?) {
        if (intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            vm.tryAutoConnectUsb()
        }
    }
}

@Composable
private fun PowerMonitorApp(
    vm: MeterViewModel,
    onKeepScreenChanged: (Boolean) -> Unit
) {
    val state by vm.state.collectAsState()
    val ctx = LocalContext.current
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    LaunchedEffect(Unit) {
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(1000L)
        }
    }

    LaunchedEffect(state.keepScreenOn) {
        onKeepScreenChanged(state.keepScreenOn)
    }

    LaunchedEffect(state.statusToast) {
        state.statusToast?.let {
            Toast.makeText(ctx, it, Toast.LENGTH_SHORT).show()
            vm.clearToast()
        }
    }

    val btPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { vm.startScan() }

    // Android 7~9 写入公共下载目录需要运行时存储权限；Android 10+ 走 MediaStore 免权限
    var pendingStorageAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val storagePermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            pendingStorageAction?.invoke()
        } else {
            Toast.makeText(ctx, "需要存储权限才能写入 下载/JuweiMeter/", Toast.LENGTH_SHORT).show()
        }
        pendingStorageAction = null
    }

    fun runWithPublicDownloadPermission(action: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            action()
        } else {
            val granted = androidx.core.content.ContextCompat.checkSelfPermission(
                ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (granted) {
                action()
            } else {
                pendingStorageAction = action
                storagePermLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
    }

    fun requestBtAndScan() {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            buildList {
                add(Manifest.permission.BLUETOOTH_SCAN)
                add(Manifest.permission.BLUETOOTH_CONNECT)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    add(Manifest.permission.POST_NOTIFICATIONS)
                }
            }.toTypedArray()
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        btPermLauncher.launch(perms)
    }

    @SuppressLint("BatteryLife")
    fun requestIgnoreBatteryOpt() {
        val pm = ctx.getSystemService(PowerManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (pm?.isIgnoringBatteryOptimizations(ctx.packageName) == true) {
                Toast.makeText(ctx, "已开启后台无限制保活", Toast.LENGTH_SHORT).show()
                return
            }
            try {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:${ctx.packageName}")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                ctx.startActivity(intent)
            } catch (_: Exception) {
                try {
                    ctx.startActivity(
                        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    )
                } catch (_: Exception) {
                    Toast.makeText(ctx, "请在系统设置中将本应用设为「无限制」", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    Scaffold(
        containerColor = MeterColors.Bg0,
        topBar = {
            WorkbenchTopBar(
                state = state,
                nowMs = nowMs,
                onConnectClick = { vm.openConnectSheet() }
            )
        },
        bottomBar = {
            WorkbenchBottomBar(
                state = state,
                nowMs = nowMs,
                onSelect = vm::selectTab
            )
        }
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            when (state.activeTab) {
                AppTab.LOGGER -> LoggerScreen(
                    state = state,
                    onToggleChannel = vm::toggleChannel,
                    onSelectWindow = vm::setChartWindowSec,
                    onRangeChange = vm::updateRangeSummary,
                    onTogglePause = vm::togglePause,
                    onToggleAutoLog = {
                        if (state.autoLog) vm.toggleAutoLog()
                        else runWithPublicDownloadPermission { vm.toggleAutoLog() }
                    },
                    onReconnect = vm::reconnectNow
                )
                AppTab.STATS -> StatsScreen(
                    state = state,
                    onUpdatePrice = vm::updatePrice,
                    onNewSegment = vm::manualNewSegment,
                    onClearBuffer = vm::clearBuffer,
                    onSendCommand = vm::sendMeterCommand,
                    onToggleKeepScreen = vm::toggleKeepScreenOn,
                    onRequestBatteryOpt = ::requestIgnoreBatteryOpt,
                    onCaptureIdle = vm::captureCableIdle,
                    onCaptureLoad = vm::captureCableLoad,
                    onClearCable = vm::clearCableTest
                )
                AppTab.RECORDS -> RecordsScreen(
                    state = state,
                    onToggleAutoLog = {
                        if (state.autoLog) vm.toggleAutoLog()
                        else runWithPublicDownloadPermission { vm.toggleAutoLog() }
                    },
                    onSetLogInterval = vm::setLogIntervalSec,
                    onToggleAutoStopLowA = vm::toggleAutoStopLowA,
                    onToggleRecord = {
                        if (state.isRecording) vm.toggleRecording()
                        else runWithPublicDownloadPermission { vm.toggleRecording() }
                    },
                    onNewSegment = vm::manualNewSegment,
                    onShare = vm::shareLog,
                    onDelete = vm::deleteLog
                )
                AppTab.LOGS -> LogsScreen(state = state)
            }
        }
    }

    if (state.showConnectSheet) {
        ConnectDialog(
            state = state,
            onSelectMode = vm::selectScanMode,
            onScan = {
                if (state.scanMode == TransportMode.USB_HID) vm.startScan()
                else requestBtAndScan()
            },
            onConnectDevice = vm::connectDevice,
            onDisconnect = {
                vm.disconnectAll(userInitiated = true)
                vm.closeConnectSheet()
            },
            onDismiss = vm::closeConnectSheet
        )
    }
}

@Composable
private fun WorkbenchTopBar(
    state: MeterUiState,
    nowMs: Long,
    onConnectClick: () -> Unit
) {
    val (dotCol, devLabel) = when (val c = state.connectionState) {
        is ConnectionState.Connected -> MeterColors.Online to "${c.mode.shortLabel}·${c.deviceName}"
        is ConnectionState.Connecting -> MeterColors.Warn to "连接中…"
        is ConnectionState.Error -> MeterColors.Danger to "重连中"
        is ConnectionState.Disconnected -> MeterColors.Text3 to "未连接"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MeterColors.Bg1)
            .statusBarsPadding()
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(Brush.linearGradient(listOf(Color(0xFFF6C945), Color(0xFFFF8E3C)))),
                contentAlignment = Alignment.Center
            ) {
                Text("炬", color = Color(0xFF111317), fontSize = 11.sp, fontWeight = FontWeight.Black)
            }
            Spacer(Modifier.width(5.dp))
            Text("炬为监控", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.ExtraBold)
        }

        // 设备连接胶囊（点击弹出真实设备列表）
        Row(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 8.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(MeterColors.Bg0)
                .border(1.dp, dotCol.copy(alpha = 0.65f), RoundedCornerShape(3.dp))
                .clickable(onClick = onConnectClick)
                .padding(horizontal = 7.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Box(Modifier.size(7.dp).clip(CircleShape).background(dotCol))
            Spacer(Modifier.width(5.dp))
            Text(
                text = devLabel,
                color = MeterColors.Text,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        // 右侧实时时钟
        Text(
            text = fmtTime(nowMs),
            color = MeterColors.Voltage,
            fontSize = 11.sp,
            style = monoStyle(),
            modifier = Modifier
                .clip(RoundedCornerShape(3.dp))
                .background(MeterColors.Bg0)
                .border(1.dp, MeterColors.Line, RoundedCornerShape(3.dp))
                .padding(horizontal = 6.dp, vertical = 3.dp)
        )
    }
}

@Composable
private fun WorkbenchBottomBar(
    state: MeterUiState,
    nowMs: Long,
    onSelect: (AppTab) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MeterColors.Bg1)
            .navigationBarsPadding()
    ) {
        HorizontalDivider(color = MeterColors.Line, thickness = 1.dp)
        // 4 栏竖屏导航
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            AppTab.entries.forEach { tab ->
                val active = tab == state.activeTab
                val col = if (active) MeterColors.Voltage else MeterColors.Text3
                Column(
                    modifier = Modifier
                        .clip(RoundedCornerShape(3.dp))
                        .clickable { onSelect(tab) }
                        .padding(horizontal = 16.dp, vertical = 3.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        Modifier
                            .width(18.dp)
                            .height(2.dp)
                            .background(
                                when {
                                    tab == AppTab.RECORDS && state.isRecording -> MeterColors.Rec
                                    active -> MeterColors.Voltage
                                    else -> Color.Transparent
                                }
                            )
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = tab.label,
                        color = col,
                        fontSize = 11.sp,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium
                    )
                }
            }
        }
        // 极细底部状态条
        val meterOnline = state.connectionState is ConnectionState.Connected
        val statusText = if (meterOnline) {
            val ago = if (state.lastRxMs > 0L) String.format("%.1fs前", (nowMs - state.lastRxMs).coerceAtLeast(0L) / 1000.0) else "--"
            "表帧 ${state.rxCount} · 更新 $ago"
        } else {
            "电流表未连接 · 本机采样 ${state.samples.size} 条"
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MeterColors.Bg2)
                .padding(horizontal = 8.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                statusText,
                color = MeterColors.Text3,
                fontSize = 9.sp,
                style = monoStyle()
            )
            Text(
                if (state.isRecording) "REC ${state.activeRecordRows}行" else "待录制",
                color = if (state.isRecording) MeterColors.Rec else MeterColors.Text3,
                fontSize = 9.sp,
                style = monoStyle()
            )
        }
    }
}

@Composable
private fun ConnectDialog(
    state: MeterUiState,
    onSelectMode: (TransportMode) -> Unit,
    onScan: () -> Unit,
    onConnectDevice: (DiscoveredDevice) -> Unit,
    onDisconnect: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MeterColors.Bg1,
        title = {
            Text("连接真实电流表", color = MeterColors.Text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TransportMode.entries.forEach { m ->
                        val active = state.scanMode == m
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(3.dp))
                                .background(if (active) MeterColors.Voltage else MeterColors.Bg0)
                                .border(1.dp, if (active) MeterColors.Voltage else MeterColors.Line, RoundedCornerShape(3.dp))
                                .clickable { onSelectMode(m) }
                                .padding(vertical = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = m.shortLabel,
                                color = if (active) Color(0xFF111317) else MeterColors.Text2,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }

                val tip = when (state.scanMode) {
                    TransportMode.SPP -> "蓝牙连接（先在系统蓝牙配对电流表，常见配对码 1234）"
                    TransportMode.BLE -> "低功耗蓝牙（ATorch FFE0/FFE1 透传）"
                    TransportMode.USB_HID -> "OTG 有线直连 T9P（0483:5750，含 CC1/CC2）"
                }
                Text(tip, color = MeterColors.Text3, fontSize = 10.sp)

                MiniBtn(if (state.isScanning) "重新扫描" else "扫描设备", true, MeterColors.Current, onScan)

                if (state.discoveredDevices.isEmpty()) {
                    Text(
                        if (state.isScanning) "正在扫描附近真实设备…" else "暂无列表，点击「扫描设备」",
                        color = MeterColors.Text3,
                        fontSize = 11.sp
                    )
                } else {
                    state.discoveredDevices.take(8).forEach { dev ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(3.dp))
                                .background(MeterColors.Bg0)
                                .border(
                                    1.dp,
                                    if (dev.bonded || dev.name.contains("T9P", true) || dev.name.contains("ATORCH", true))
                                        MeterColors.Online
                                    else MeterColors.Line,
                                    RoundedCornerShape(3.dp)
                                )
                                .clickable { onConnectDevice(dev) }
                                .padding(horizontal = 8.dp, vertical = 7.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(dev.name, color = MeterColors.Text, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                Text(
                                    dev.address + if (dev.bonded) " · 已配对" else "",
                                    color = MeterColors.Text3,
                                    fontSize = 10.sp,
                                    style = monoStyle()
                                )
                            }
                            dev.rssi?.let {
                                Text("${it}dBm", color = MeterColors.Current, fontSize = 10.sp, style = monoStyle())
                            }
                        }
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDisconnect) { Text("断开", color = MeterColors.Danger) }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭", color = MeterColors.Voltage) }
        }
    )
}
