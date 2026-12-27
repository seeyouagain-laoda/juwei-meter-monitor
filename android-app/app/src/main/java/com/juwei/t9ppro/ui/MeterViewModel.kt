package com.juwei.t9ppro.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import com.juwei.t9ppro.core.MeterEngine
import com.juwei.t9ppro.data.DeviceBatteryInfo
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
import kotlinx.coroutines.flow.StateFlow

/**
 * UI 主状态（纯真实硬件 + 本机实时电池状态，无虚拟演示）。
 */
data class MeterUiState(
    val activeTab: AppTab = AppTab.LOGGER,
    val connectionState: ConnectionState = ConnectionState.Disconnected,
    val currentSample: TelemetrySample? = null,
    val deviceBattery: DeviceBatteryInfo? = null,
    val samples: List<TelemetrySample> = emptyList(),
    val curSegment: DeviceSegment? = null,
    val segments: List<DeviceSegment> = emptyList(),
    val rxCount: Int = 0,
    val lastRxMs: Long = 0L,
    val isPaused: Boolean = false,
    val showConnectSheet: Boolean = false,
    val scanMode: TransportMode = TransportMode.SPP,
    val isScanning: Boolean = false,
    val discoveredDevices: List<DiscoveredDevice> = emptyList(),
    val enabledChannels: Set<ChartChannel> = ChartChannel.entries
        .filter { it.defaultEnabled }
        .toSet(),
    val chartWindowSec: Int = 60,
    val rangeSummary: RangeSummary? = null,
    val pricePerKwh: Double = 0.60,
    val autoLog: Boolean = false,
    val logIntervalSec: Int = 1,
    val autoStopLowA: Boolean = false,
    val isRecording: Boolean = false,
    val activeRecordName: String? = null,
    val activeRecordRows: Int = 0,
    val logFiles: List<LogFileInfo> = emptyList(),
    val events: List<EventLogEntry> = emptyList(),
    val cableV0: Double? = null,
    val cableV1: Double? = null,
    val cableI1: Double? = null,
    val keepScreenOn: Boolean = true,
    val lastDeviceName: String = "",
    val lastDeviceAddr: String = "",
    val lastDeviceMode: TransportMode = TransportMode.SPP,
    val statusToast: String? = null
)

/**
 * 薄层 ViewModel：所有连接、采样、电池采集与 CSV 录制均托管于进程级 MeterEngine，
 * Activity 重建或系统回收界面时不断连、不丢帧、不关闭录制文件。
 */
class MeterViewModel(application: Application) : AndroidViewModel(application) {

    private val engine = MeterEngine.getInstance(application.applicationContext)
    val state: StateFlow<MeterUiState> = engine.state

    fun selectTab(tab: AppTab) = engine.selectTab(tab)
    fun openConnectSheet() = engine.openConnectSheet()
    fun closeConnectSheet() = engine.closeConnectSheet()
    fun selectScanMode(mode: TransportMode) = engine.selectScanMode(mode)
    fun startScan() = engine.startScan()
    fun connectDevice(device: DiscoveredDevice) = engine.connectDevice(device)
    fun reconnectNow() = engine.reconnectNow()
    fun tryAutoConnectUsb() = engine.tryAutoConnectUsb()
    fun disconnectAll(userInitiated: Boolean = true) = engine.disconnectAll(userInitiated)
    fun togglePause() = engine.togglePause()
    fun toggleKeepScreenOn() = engine.toggleKeepScreenOn()
    fun clearBuffer() = engine.clearBuffer()
    fun updatePrice(price: Double) = engine.updatePrice(price)
    fun sendMeterCommand(kind: String) = engine.sendMeterCommand(kind)
    fun toggleChannel(ch: ChartChannel) = engine.toggleChannel(ch)
    fun setChartWindowSec(sec: Int) = engine.setChartWindowSec(sec)
    fun updateRangeSummary(summary: RangeSummary?) = engine.updateRangeSummary(summary)
    fun captureCableIdle() = engine.captureCableIdle()
    fun captureCableLoad() = engine.captureCableLoad()
    fun clearCableTest() = engine.clearCableTest()
    fun setLogIntervalSec(sec: Int) = engine.setLogIntervalSec(sec)
    fun toggleAutoStopLowA() = engine.toggleAutoStopLowA()
    fun toggleAutoLog() = engine.toggleAutoLog()
    fun toggleRecording() = engine.toggleRecording()
    fun manualNewSegment() = engine.manualNewSegment()
    fun refreshLogFiles() = engine.refreshLogFiles()
    fun shareLog(info: LogFileInfo) = engine.shareLog(info)
    fun deleteLog(info: LogFileInfo) = engine.deleteLog(info)
    fun clearToast() = engine.clearToast()
}
