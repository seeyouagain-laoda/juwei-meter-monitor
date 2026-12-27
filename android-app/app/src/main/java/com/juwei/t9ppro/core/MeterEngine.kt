package com.juwei.t9ppro.core

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import com.juwei.t9ppro.data.CsvLogManager
import com.juwei.t9ppro.data.DeviceBatteryReader
import com.juwei.t9ppro.model.AppTab
import com.juwei.t9ppro.model.ChartChannel
import com.juwei.t9ppro.model.ConnectionState
import com.juwei.t9ppro.model.DeviceSegment
import com.juwei.t9ppro.model.DiscoveredDevice
import com.juwei.t9ppro.model.EventLogEntry
import com.juwei.t9ppro.model.LogFileInfo
import com.juwei.t9ppro.model.RangeSummary
import com.juwei.t9ppro.model.TelemetrySample
import com.juwei.t9ppro.model.TransportMode
import com.juwei.t9ppro.protocol.AtorchBleParser
import com.juwei.t9ppro.service.MeterForegroundService
import com.juwei.t9ppro.transport.BleTransport
import com.juwei.t9ppro.transport.MeterListener
import com.juwei.t9ppro.transport.SppTransport
import com.juwei.t9ppro.transport.UsbHidTransport
import com.juwei.t9ppro.ui.MeterUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.Executors

private const val ACTION_USB_PERMISSION = "com.juwei.t9ppro.USB_PERMISSION"
private const val PREFS_NAME = "power_monitor_prefs"
private const val MAX_HISTORY_POINTS = 7200
private const val MAX_EVENT_LOGS = 80

/**
 * 进程级采集引擎单例：
 * 独立于 Activity/ViewModel 生命周期运行，由 MeterForegroundService 保活，
 * 所有采样处理、时间戳校准、电池读取、分段积分与 CSV 写入均在后台单线程执行器串行运行，
 * 彻底避免后台/息屏时主线程冻结导致时间错乱与丢行。
 */
class MeterEngine private constructor(appContext: Context) : MeterListener {

    companion object {
        @Volatile
        private var instance: MeterEngine? = null

        fun getInstance(context: Context): MeterEngine {
            return instance ?: synchronized(this) {
                instance ?: MeterEngine(context.applicationContext).also { instance = it }
            }
        }
    }

    private val ctx: Context = appContext
    private val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(MeterUiState())
    val state: StateFlow<MeterUiState> = _state.asStateFlow()

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sampleDispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "JuweiSampleWorker").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY + 1
        }
    }.asCoroutineDispatcher()
    private val sampleScope = CoroutineScope(SupervisorJob() + sampleDispatcher)

    private val logManager = CsvLogManager(ctx)
    private val batteryReader = DeviceBatteryReader(ctx)
    private val ble = BleTransport(ctx, this)
    private val spp = SppTransport(ctx, this, ioScope)
    private val usb = UsbHidTransport(ctx, this, ioScope)

    private var activeMode: TransportMode? = null
    private var manualDisconnect = false
    private var reconnectJob: Job? = null
    private var batteryTickerJob: Job? = null
    private var retryDelayMs = 3_000L

    private val sampleRing = ArrayDeque<TelemetrySample>(MAX_HISTORY_POINTS)
    private val eventRing = ArrayDeque<EventLogEntry>(MAX_EVENT_LOGS)
    private val archivedSegments = mutableListOf<DeviceSegment>()

    // 当前设备分段累加器（仅在 sampleDispatcher 线程访问）
    private var segId = 1
    private var segStartMs = System.currentTimeMillis()
    private var segLastMs = 0L
    private var segDurSec = 0.0
    private var segSamples = 0
    private var segMah = 0.0
    private var segWh = 0.0
    private var segSumV = 0.0
    private var segSumI = 0.0
    private var segSumP = 0.0
    private var segVMin = Double.MAX_VALUE
    private var segVMax = 0.0
    private var segIMax = 0.0
    private var segPMax = 0.0
    private var lowCurrentSinceMs = 0L
    private var wasLowCurrent = false
    private var autoStopLowSinceMs = 0L
    private var lastLogWriteMs = 0L
    private var totalRxCount = 0
    private var lastMeterSampleMs = 0L

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ACTION_USB_PERMISSION) {
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                @Suppress("DEPRECATION")
                val dev = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                if (granted && dev != null) {
                    manualDisconnect = false
                    activeMode = TransportMode.USB_HID
                    saveLastDevice(dev.productName ?: "T9P USB-HID", dev.deviceName, TransportMode.USB_HID)
                    MeterForegroundService.start(ctx)
                    usb.connect(dev)
                } else {
                    logEvent("danger", "未授予 USB OTG 权限")
                }
            }
        }
    }

    init {
        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ctx.registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            ctx.registerReceiver(usbReceiver, filter)
        }

        val savedPrice = prefs.getFloat("price_kwh", 0.60f).toDouble()
        val savedAutoLog = prefs.getBoolean("auto_log", false)
        val savedInterval = prefs.getInt("log_interval_sec", 1).let { if (it in listOf(1, 2, 5)) it else 1 }
        val savedAutoStop = prefs.getBoolean("auto_stop_low_a", false)
        val savedName = prefs.getString("last_name", "") ?: ""
        val savedAddr = prefs.getString("last_addr", "") ?: ""
        val savedModeStr = prefs.getString("last_mode", TransportMode.SPP.name) ?: TransportMode.SPP.name
        val savedMode = runCatching { TransportMode.valueOf(savedModeStr) }.getOrDefault(TransportMode.SPP)
        val savedKeep = prefs.getBoolean("keep_screen_on", true)
        val initBat = batteryReader.read()

        _state.update {
            it.copy(
                pricePerKwh = savedPrice,
                autoLog = savedAutoLog,
                logIntervalSec = savedInterval,
                autoStopLowA = savedAutoStop,
                lastDeviceName = savedName,
                lastDeviceAddr = savedAddr,
                lastDeviceMode = savedMode,
                scanMode = savedMode,
                keepScreenOn = savedKeep,
                deviceBattery = initBat
            )
        }
        startBatteryTicker()
        refreshLogFiles()
        logEvent("warn", "已就绪，点击右上角设备栏连接真实电流表")

        if (savedAddr.isNotBlank() && savedMode != TransportMode.USB_HID) {
            logEvent("warn", "尝试自动重连上次设备：$savedName")
            activeMode = savedMode
            MeterForegroundService.start(ctx)
            when (savedMode) {
                TransportMode.SPP -> spp.connect(savedAddr)
                TransportMode.BLE -> ble.connect(savedAddr)
                TransportMode.USB_HID -> Unit
            }
        }
    }

    private fun startBatteryTicker() {
        batteryTickerJob?.cancel()
        batteryTickerJob = ioScope.launch {
            while (isActive) {
                val now = System.currentTimeMillis()
                sampleScope.launch {
                    val bat = batteryReader.read()
                    val meterActive = (_state.value.connectionState is ConnectionState.Connected) &&
                        (lastMeterSampleMs > 0L && now - lastMeterSampleMs < 2_500L)
                    if (!meterActive) {
                        // 未连接电流表时，仍每秒持续监控本机充放电，表体字段置 0 并标记未连接
                        val standalone = TelemetrySample(
                            timestampMs = now,
                            vbus = 0.0,
                            ibus = 0.0,
                            power = 0.0,
                            dp = 0.0,
                            dm = 0.0,
                            cc1 = 0.0,
                            cc2 = 0.0,
                            cpuTemp = 0.0,
                            extTemp = 0.0,
                            capAh = 0.0,
                            eleWh = 0.0,
                            elapsedSec = 0L,
                            checksumOk = true,
                            segId = segId,
                            isMeterConnected = false,
                            deviceBatteryPct = bat.levelPct,
                            deviceBatteryV = bat.voltageV,
                            deviceBatteryMa = bat.currentMa,
                            deviceBatteryCharging = bat.isCharging
                        )
                        processSampleLocked(standalone, bat)
                    } else {
                        _state.update { it.copy(deviceBattery = bat) }
                    }
                }
                delay(1000L)
            }
        }
    }

    private fun saveLastDevice(name: String, addr: String, mode: TransportMode) {
        prefs.edit()
            .putString("last_name", name)
            .putString("last_addr", addr)
            .putString("last_mode", mode.name)
            .apply()
        _state.update {
            it.copy(lastDeviceName = name, lastDeviceAddr = addr, lastDeviceMode = mode)
        }
    }

    private fun logEvent(level: String, message: String) {
        sampleScope.launch {
            val entry = EventLogEntry(System.currentTimeMillis(), level, message)
            if (eventRing.size >= MAX_EVENT_LOGS) eventRing.removeLast()
            eventRing.addFirst(entry)
            _state.update { it.copy(events = eventRing.toList()) }
        }
    }

    private fun scheduleReconnectIfNeeded() {
        if (manualDisconnect) return
        val addr = _state.value.lastDeviceAddr
        val mode = _state.value.lastDeviceMode
        if (addr.isBlank() || mode == TransportMode.USB_HID) return
        reconnectJob?.cancel()
        val delayMs = retryDelayMs
        retryDelayMs = (retryDelayMs + 3_000L).coerceAtMost(15_000L)
        logEvent("warn", "将在 ${delayMs / 1000}s 后自动重连 ${_state.value.lastDeviceName}")
        reconnectJob = ioScope.launch {
            delay(delayMs)
            if (!manualDisconnect && _state.value.connectionState !is ConnectionState.Connected) {
                activeMode = mode
                MeterForegroundService.start(ctx)
                when (mode) {
                    TransportMode.SPP -> spp.connect(addr)
                    TransportMode.BLE -> ble.connect(addr)
                    TransportMode.USB_HID -> Unit
                }
            }
        }
    }

    // ---- MeterListener ----

    override fun onEvent(level: String, message: String) {
        logEvent(level, message)
    }

    override fun onStateChanged(state: ConnectionState) {
        _state.update { it.copy(connectionState = state) }
        when (state) {
            is ConnectionState.Connected -> {
                retryDelayMs = 3_000L
                reconnectJob?.cancel()
                MeterForegroundService.start(ctx)
                logEvent("ok", "已连接 ${state.mode.shortLabel} · ${state.deviceName}")
            }
            is ConnectionState.Connecting -> {
                MeterForegroundService.start(ctx)
                logEvent("warn", "正在连接 ${state.label}...")
            }
            is ConnectionState.Error -> {
                logEvent("danger", state.message)
                scheduleReconnectIfNeeded()
            }
            ConnectionState.Disconnected -> {
                if (!manualDisconnect) {
                    logEvent("danger", "连接已断开")
                    scheduleReconnectIfNeeded()
                } else {
                    if (!logManager.isRecording && !_state.value.autoLog) {
                        MeterForegroundService.stop(ctx)
                    }
                    logEvent("warn", "已手动断开连接")
                }
            }
        }
    }

    override fun onSample(sample: TelemetrySample) {
        sampleScope.launch {
            val bat = batteryReader.read()
            lastMeterSampleMs = sample.timestampMs
            totalRxCount++
            val tagged = sample.copy(
                segId = segId,
                isMeterConnected = true,
                deviceBatteryPct = bat.levelPct,
                deviceBatteryV = bat.voltageV,
                deviceBatteryMa = bat.currentMa,
                deviceBatteryCharging = bat.isCharging
            )
            processSampleLocked(tagged, bat)
        }
    }

    private fun processSampleLocked(
        sample: TelemetrySample,
        bat: com.juwei.t9ppro.data.DeviceBatteryInfo
    ) {
        val now = sample.timestampMs
        var curSegId = segId

        // 仅真实电流表帧参与换设备分段与能量积分
        if (sample.isMeterConnected) {
            // 换设备自动分段：无供电(v<2V)或电流<0.03A 持续 >= 2s 后再回升 >= 0.05A
            val isIdle = sample.vbus < 2.0 || sample.ibus < 0.03
            if (isIdle) {
                if (lowCurrentSinceMs == 0L) {
                    lowCurrentSinceMs = now
                } else if (now - lowCurrentSinceMs >= 2_000L) {
                    wasLowCurrent = true
                }
            } else {
                if (wasLowCurrent && sample.vbus >= 2.0 && sample.ibus >= 0.05 && segSamples >= 2) {
                    archiveCurrentSegmentLocked(now)
                    logEvent("ok", "检测到换设备（断流≥2s），已归档并开启段 #$segId")
                }
                lowCurrentSinceMs = 0L
                wasLowCurrent = false
            }
            curSegId = segId

            if (segLastMs > 0L) {
                val dtSec = ((now - segLastMs) / 1000.0).coerceIn(0.0, 5.0)
                segDurSec += dtSec
                segMah += sample.ibus * 1000.0 * (dtSec / 3600.0)
                segWh += sample.power * (dtSec / 3600.0)
            }
            segLastMs = now
            segSamples++
            segSumV += sample.vbus
            segSumI += sample.ibus
            segSumP += sample.power
            if (sample.vbus < segVMin) segVMin = sample.vbus
            if (sample.vbus > segVMax) segVMax = sample.vbus
            if (sample.ibus > segIMax) segIMax = sample.ibus
            if (sample.power > segPMax) segPMax = sample.power
        }

        val tagged = sample.copy(segId = curSegId)

        // 仅在用户主动开启「自动日志」后才自动创建并写入公共目录 Download/JuweiMeter/
        if (_state.value.autoLog && !logManager.isRecording) {
            try {
                val prefix = if (tagged.isMeterConnected) {
                    "Juwei_${activeMode?.shortLabel ?: "SPP"}"
                } else {
                    "Juwei_BAT"
                }
                val name = logManager.startSession(prefix)
                lastLogWriteMs = 0L
                autoStopLowSinceMs = 0L
                MeterForegroundService.start(ctx)
                _state.update { it.copy(isRecording = true, activeRecordName = name, activeRecordRows = 0) }
                logEvent("ok", "已开始自动保存：${CsvLogManager.DISPLAY_DIR}$name")
            } catch (e: Exception) {
                _state.update { it.copy(autoLog = false) }
                prefs.edit().putBoolean("auto_log", false).apply()
                logEvent("danger", "创建日志失败：${e.message}")
                postToast("创建日志失败：${e.message}")
            }
        }

        if (logManager.isRecording) {
            val intervalMs = _state.value.logIntervalSec * 1000L
            // 使用 >= intervalMs - 150ms 容错，避免蓝牙正常 0.96s~1.00s 推帧抖动导致隔行丢帧
            if (lastLogWriteMs == 0L || (now - lastLogWriteMs) >= (intervalMs - 150L).coerceAtLeast(1L)) {
                val segLabel = if (tagged.isMeterConnected) "段#$curSegId" else "未连接"
                logManager.append(tagged, segLabel)
                lastLogWriteMs = now
            }
            // 仅在电流表已连接时判断表体低流满电停录，避免离线监测本机电池时 60s 后误停录
            if (_state.value.autoStopLowA && tagged.isMeterConnected) {
                if (sample.ibus < 0.05) {
                    if (autoStopLowSinceMs == 0L) {
                        autoStopLowSinceMs = now
                    } else if (now - autoStopLowSinceMs >= 60_000L) {
                        val saved = logManager.stopSession()
                        autoStopLowSinceMs = 0L
                        lastLogWriteMs = 0L
                        _state.update {
                            it.copy(
                                autoLog = false,
                                isRecording = false,
                                activeRecordName = null,
                                activeRecordRows = 0
                            )
                        }
                        prefs.edit().putBoolean("auto_log", false).apply()
                        refreshLogFiles()
                        logEvent("warn", "满电低流(<0.05A持续60s)已自动停录并封存 ${saved?.name ?: ""}")
                        postToast("低流持续60s，已自动封存日志")
                    }
                } else {
                    autoStopLowSinceMs = 0L
                }
            } else {
                autoStopLowSinceMs = 0L
            }
        }

        if (!_state.value.isPaused) {
            if (sampleRing.size >= MAX_HISTORY_POINTS) sampleRing.removeFirst()
            sampleRing.addLast(tagged)
        }

        val curSegSnap = buildSegmentSnapshotLocked(now)
        _state.update {
            it.copy(
                currentSample = tagged,
                deviceBattery = bat,
                samples = if (it.isPaused) it.samples else sampleRing.toList(),
                curSegment = if (tagged.isMeterConnected) curSegSnap else it.curSegment,
                segments = archivedSegments.toList(),
                rxCount = totalRxCount,
                lastRxMs = if (tagged.isMeterConnected) now else it.lastRxMs,
                activeRecordRows = logManager.activeRows
            )
        }
    }

    private fun buildSegmentSnapshotLocked(endMs: Long): DeviceSegment {
        val n = segSamples.coerceAtLeast(1)
        return DeviceSegment(
            id = segId,
            startMs = segStartMs,
            endMs = endMs,
            durationSec = segDurSec,
            samples = segSamples,
            mah = segMah,
            wh = segWh,
            vAvg = segSumV / n,
            vMin = if (segVMin == Double.MAX_VALUE) 0.0 else segVMin,
            vMax = segVMax,
            iAvg = segSumI / n,
            iMax = segIMax,
            pAvg = segSumP / n,
            pMax = segPMax
        )
    }

    private fun archiveCurrentSegmentLocked(nowMs: Long) {
        if (segSamples > 0) {
            archivedSegments.add(0, buildSegmentSnapshotLocked(nowMs))
            if (archivedSegments.size > 30) archivedSegments.removeAt(archivedSegments.lastIndex)
        }
        segId++
        segStartMs = nowMs
        segLastMs = nowMs
        segDurSec = 0.0
        segSamples = 0
        segMah = 0.0
        segWh = 0.0
        segSumV = 0.0
        segSumI = 0.0
        segSumP = 0.0
        segVMin = Double.MAX_VALUE
        segVMax = 0.0
        segIMax = 0.0
        segPMax = 0.0
    }

    fun manualNewSegment() {
        sampleScope.launch {
            val now = System.currentTimeMillis()
            archiveCurrentSegmentLocked(now)
            _state.update {
                it.copy(curSegment = buildSegmentSnapshotLocked(now), segments = archivedSegments.toList())
            }
            logEvent("ok", "手动新建分段 #$segId")
            postToast("已归档，开启分段 #$segId")
        }
    }

    override fun onDeviceFound(device: DiscoveredDevice) {
        _state.update { cur ->
            val list = cur.discoveredDevices.toMutableList()
            val idx = list.indexOfFirst { it.address == device.address && it.mode == device.mode }
            if (idx >= 0) list[idx] = device else list += device
            val sorted = list.sortedWith(
                compareByDescending<DiscoveredDevice> { isLikelyAtorch(it.name) }
                    .thenByDescending { it.bonded }
                    .thenByDescending { it.rssi ?: -999 }
            )
            cur.copy(discoveredDevices = sorted)
        }
    }

    private fun isLikelyAtorch(name: String): Boolean {
        val up = name.uppercase()
        return listOf("UC96", "T9P", "T3P", "T3", "UD18", "UD24", "DL24", "J7", "AT24", "DT24", "ATORCH", "B50")
            .any { up.contains(it) }
    }

    // ---- 交互控制 ----

    fun selectTab(tab: AppTab) = _state.update { it.copy(activeTab = tab) }

    fun openConnectSheet() {
        _state.update { it.copy(showConnectSheet = true) }
        if (_state.value.scanMode == TransportMode.SPP) {
            spp.listBonded().forEach { onDeviceFound(it) }
        }
    }

    fun closeConnectSheet() {
        ble.stopScan()
        spp.stopScan()
        _state.update { it.copy(showConnectSheet = false, isScanning = false) }
    }

    fun selectScanMode(mode: TransportMode) {
        ble.stopScan()
        spp.stopScan()
        _state.update { it.copy(scanMode = mode, discoveredDevices = emptyList(), isScanning = false) }
        if (mode == TransportMode.SPP) {
            spp.listBonded().forEach { onDeviceFound(it) }
        }
    }

    fun startScan() {
        _state.update { it.copy(discoveredDevices = emptyList(), isScanning = true) }
        when (_state.value.scanMode) {
            TransportMode.SPP -> spp.listBondedAndScan()
            TransportMode.BLE -> ble.startScan(10_000L)
            TransportMode.USB_HID -> {
                val found = usb.findDevices().map {
                    DiscoveredDevice(
                        name = it.productName ?: "T9P USB-HID (0483:5750)",
                        address = it.deviceName,
                        mode = TransportMode.USB_HID
                    )
                }
                _state.update { it.copy(discoveredDevices = found, isScanning = false) }
                if (found.isEmpty()) postToast("未检测到 T9P USB HID，请检查 OTG 线")
            }
        }
    }

    fun connectDevice(device: DiscoveredDevice) {
        reconnectJob?.cancel()
        manualDisconnect = false
        retryDelayMs = 3_000L
        closeConnectSheet()
        disconnectAll(userInitiated = false)
        saveLastDevice(device.name, device.address, device.mode)
        activeMode = device.mode
        MeterForegroundService.start(ctx)
        when (device.mode) {
            TransportMode.SPP -> spp.connect(device.address)
            TransportMode.BLE -> ble.connect(device.address)
            TransportMode.USB_HID -> connectUsbByName(device.address)
        }
    }

    fun reconnectNow() {
        val addr = _state.value.lastDeviceAddr
        val mode = _state.value.lastDeviceMode
        if (addr.isBlank()) {
            openConnectSheet()
            return
        }
        reconnectJob?.cancel()
        manualDisconnect = false
        retryDelayMs = 3_000L
        disconnectAll(userInitiated = false)
        activeMode = mode
        MeterForegroundService.start(ctx)
        when (mode) {
            TransportMode.SPP -> spp.connect(addr)
            TransportMode.BLE -> ble.connect(addr)
            TransportMode.USB_HID -> connectUsbByName(addr)
        }
    }

    fun tryAutoConnectUsb() {
        val dev = usb.findDevices().firstOrNull() ?: return
        val mgr = ctx.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return
        if (mgr.hasPermission(dev)) {
            manualDisconnect = false
            disconnectAll(userInitiated = false)
            activeMode = TransportMode.USB_HID
            saveLastDevice(dev.productName ?: "T9P USB-HID", dev.deviceName, TransportMode.USB_HID)
            MeterForegroundService.start(ctx)
            usb.connect(dev)
        } else {
            val pi = PendingIntent.getBroadcast(
                ctx, 0, Intent(ACTION_USB_PERMISSION).setPackage(ctx.packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            )
            mgr.requestPermission(dev, pi)
        }
    }

    private fun connectUsbByName(name: String) {
        val dev = usb.findDevices().firstOrNull { it.deviceName == name } ?: return
        val mgr = ctx.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return
        if (mgr.hasPermission(dev)) {
            usb.connect(dev)
        } else {
            val pi = PendingIntent.getBroadcast(
                ctx, 0, Intent(ACTION_USB_PERMISSION).setPackage(ctx.packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            )
            mgr.requestPermission(dev, pi)
        }
    }

    fun disconnectAll(userInitiated: Boolean = true) {
        if (userInitiated) {
            manualDisconnect = true
            reconnectJob?.cancel()
        }
        ble.disconnect()
        spp.disconnect()
        usb.disconnect()
        activeMode = null
        if (userInitiated) {
            lastMeterSampleMs = 0L
            if (!logManager.isRecording && !_state.value.autoLog) {
                MeterForegroundService.stop(ctx)
            }
            _state.update { it.copy(connectionState = ConnectionState.Disconnected) }
        }
    }

    fun togglePause() = _state.update { it.copy(isPaused = !it.isPaused) }

    fun toggleKeepScreenOn() {
        val next = !_state.value.keepScreenOn
        prefs.edit().putBoolean("keep_screen_on", next).apply()
        _state.update { it.copy(keepScreenOn = next) }
        postToast(if (next) "已开启常亮防息屏" else "已关闭常亮")
    }

    fun clearBuffer() {
        sampleScope.launch {
            sampleRing.clear()
            _state.update { it.copy(samples = emptyList(), rangeSummary = null) }
            postToast("已清空当前波形缓存")
        }
    }

    fun updatePrice(price: Double) {
        val v = price.coerceIn(0.0, 10.0)
        prefs.edit().putFloat("price_kwh", v.toFloat()).apply()
        _state.update { it.copy(pricePerKwh = v) }
    }

    fun sendMeterCommand(kind: String) {
        val devType = when (activeMode) {
            TransportMode.SPP -> spp.deviceType
            TransportMode.BLE -> ble.deviceType
            else -> 0x03
        }
        val bytes = when (kind) {
            "reset_all" -> AtorchBleParser.cmdResetAll(devType)
            "reset_ah" -> AtorchBleParser.cmdResetAh(devType)
            "reset_wh" -> AtorchBleParser.cmdResetWh(devType)
            "reset_time" -> AtorchBleParser.cmdResetTime(devType)
            "next_page" -> AtorchBleParser.cmdNextPage(devType)
            "backlight_60" -> AtorchBleParser.cmdBacklight(60, devType)
            else -> return
        }
        val ok = when (activeMode) {
            TransportMode.SPP -> spp.sendCommand(bytes)
            TransportMode.BLE -> ble.sendCommand(bytes)
            else -> false
        }
        val label = when (kind) {
            "reset_all" -> "全部清零"
            "reset_ah" -> "清零 mAh"
            "reset_wh" -> "清零 Wh"
            "reset_time" -> "清零计时"
            "next_page" -> "表屏翻页"
            "backlight_60" -> "背光 60s"
            else -> kind
        }
        if (ok) {
            logEvent("ok", "已下发远控指令：$label")
            postToast("已下发：$label")
        } else {
            logEvent("danger", "远控下发失败（仅 SPP/BLE 在线可用）：$label")
            postToast("当前未连接 SPP/BLE")
        }
    }

    fun toggleChannel(ch: ChartChannel) {
        _state.update { cur ->
            val set = cur.enabledChannels.toMutableSet()
            if (set.contains(ch)) {
                if (set.size > 1) set.remove(ch)
            } else {
                set.add(ch)
            }
            cur.copy(enabledChannels = set)
        }
    }

    fun setChartWindowSec(sec: Int) = _state.update { it.copy(chartWindowSec = sec, rangeSummary = null) }
    fun updateRangeSummary(summary: RangeSummary?) = _state.update { it.copy(rangeSummary = summary) }

    fun captureCableIdle() {
        val s = _state.value.currentSample ?: return
        _state.update { it.copy(cableV0 = s.vbus) }
        postToast(String.format("空载 V0 = %.3f V", s.vbus))
    }

    fun captureCableLoad() {
        val s = _state.value.currentSample ?: return
        if (s.ibus < 0.05) {
            postToast("需接入负载（≥ 0.05A）")
            return
        }
        _state.update { it.copy(cableV1 = s.vbus, cableI1 = s.ibus) }
        postToast(String.format("带载 V1=%.3fV / I1=%.2fA", s.vbus, s.ibus))
    }

    fun clearCableTest() = _state.update { it.copy(cableV0 = null, cableV1 = null, cableI1 = null) }

    fun setLogIntervalSec(sec: Int) {
        val valid = if (sec in listOf(1, 2, 5)) sec else 1
        prefs.edit().putInt("log_interval_sec", valid).apply()
        _state.update { it.copy(logIntervalSec = valid) }
        postToast("记录间隔已设为 ${valid}s")
    }

    fun toggleAutoStopLowA() {
        sampleScope.launch {
            val next = !_state.value.autoStopLowA
            prefs.edit().putBoolean("auto_stop_low_a", next).apply()
            autoStopLowSinceMs = 0L
            _state.update { it.copy(autoStopLowA = next) }
            postToast(if (next) "已开启满电停录 (<0.05A 持续60s)" else "已关闭满电停录")
        }
    }

    fun toggleAutoLog() {
        sampleScope.launch {
            val next = !_state.value.autoLog
            prefs.edit().putBoolean("auto_log", next).apply()
            if (!next && logManager.isRecording) {
                val saved = logManager.stopSession()
                lastLogWriteMs = 0L
                autoStopLowSinceMs = 0L
                _state.update { it.copy(autoLog = false, isRecording = false, activeRecordName = null, activeRecordRows = 0) }
                refreshLogFiles()
                logEvent("warn", "已关闭自动日志（已封存 ${CsvLogManager.DISPLAY_DIR}${saved?.name ?: ""}）")
                postToast("已保存至 ${CsvLogManager.DISPLAY_DIR}")
            } else {
                _state.update { it.copy(autoLog = next) }
                if (next) MeterForegroundService.start(ctx)
                logEvent("ok", if (next) "已开启自动日志，保存到 ${CsvLogManager.DISPLAY_DIR}" else "已关闭自动日志")
                postToast(if (next) "自动日志已开 → ${CsvLogManager.DISPLAY_DIR}" else "已关闭自动日志")
            }
        }
    }

    fun toggleRecording() {
        sampleScope.launch {
            if (logManager.isRecording) {
                val saved = logManager.stopSession()
                lastLogWriteMs = 0L
                autoStopLowSinceMs = 0L
                _state.update { it.copy(isRecording = false, activeRecordName = null, activeRecordRows = 0) }
                refreshLogFiles()
                if (saved != null) {
                    logEvent("ok", "已保存 CSV：${CsvLogManager.DISPLAY_DIR}${saved.name}（${saved.rowCount} 条）")
                    postToast("已保存至 ${CsvLogManager.DISPLAY_DIR}${saved.name}")
                }
            } else {
                try {
                    val name = logManager.startSession("Juwei_${activeMode?.shortLabel ?: "SPP"}")
                    lastLogWriteMs = 0L
                    autoStopLowSinceMs = 0L
                    MeterForegroundService.start(ctx)
                    _state.update { it.copy(isRecording = true, activeRecordName = name, activeRecordRows = 0) }
                    logEvent("ok", "开始录制 CSV：${CsvLogManager.DISPLAY_DIR}$name")
                    postToast("开始录制 → ${CsvLogManager.DISPLAY_DIR}$name")
                } catch (e: Exception) {
                    logEvent("danger", "创建日志失败：${e.message}")
                    postToast("创建日志失败：${e.message}")
                }
            }
        }
    }

    fun refreshLogFiles() {
        ioScope.launch {
            val files = logManager.listFiles()
            _state.update { it.copy(logFiles = files) }
        }
    }

    fun shareLog(info: LogFileInfo) {
        try { logManager.shareCsv(info) } catch (e: Exception) { postToast("导出失败: ${e.message}") }
    }

    fun deleteLog(info: LogFileInfo) {
        ioScope.launch {
            if (logManager.deleteFile(info)) {
                val files = logManager.listFiles()
                _state.update { it.copy(logFiles = files) }
                postToast("已删除 ${info.name}")
            }
        }
    }

    fun clearToast() = _state.update { it.copy(statusToast = null) }
    private fun postToast(msg: String) = _state.update { it.copy(statusToast = msg) }
}
