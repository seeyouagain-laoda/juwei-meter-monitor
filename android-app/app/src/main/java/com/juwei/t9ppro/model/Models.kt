package com.juwei.t9ppro.model

/**
 * 真实硬件传输链路类型（无虚拟演示模式）。
 */
enum class TransportMode(val label: String, val shortLabel: String) {
    SPP("经典蓝牙 SPP", "SPP"),
    BLE("BLE 低功耗蓝牙", "BLE"),
    USB_HID("USB OTG HID", "HID")
}

/**
 * 单帧真实测量采样点（兼容 蓝牙 SPP 36B / BLE 36B / T9P USB HID 64B）。
 */
data class TelemetrySample(
    val timestampMs: Long,
    val vbus: Double,
    val ibus: Double,
    val power: Double,
    val dp: Double,
    val dm: Double,
    val cc1: Double,
    val cc2: Double,
    val cpuTemp: Double,
    val extTemp: Double,
    val capAh: Double,
    val eleWh: Double,
    val elapsedSec: Long,
    val flag: Int = 0,
    val source: TransportMode = TransportMode.SPP,
    val hasCc: Boolean = false,
    val backlightSec: Int = 0,
    val ovpV: Double = 0.0,
    val ocpA: Double = 0.0,
    val checksumOk: Boolean = true,
    val segId: Int = 1,
    val rawHex: String = "",
    // 运行本 App 的手机/平板实时电池状态（采样那一秒）
    val isMeterConnected: Boolean = true,
    val deviceBatteryPct: Int? = null,
    val deviceBatteryV: Double? = null,
    val deviceBatteryMa: Double? = null,
    val deviceBatteryCharging: Boolean? = null
) {
    val deviceBatteryW: Double?
        get() = if (deviceBatteryV != null && deviceBatteryMa != null) {
            deviceBatteryV * deviceBatteryMa / 1000.0
        } else {
            null
        }
    val capMah: Double get() = capAh * 1000.0
    val resistanceOhm: Double?
        get() = if (ibus >= 0.02) vbus / ibus else null

    /** 客观供电档位（不瞎猜手机厂商私有协议名）。 */
    val tierLabel: String
        get() = when {
            vbus < 2.0 -> "未供电"
            vbus >= 23.0 -> "28V+ 高压"
            vbus >= 18.0 -> "20V 高压"
            vbus >= 13.8 -> "15V 快充"
            vbus >= 10.8 -> "12V 快充"
            vbus >= 7.8 -> "9V 快充"
            vbus > 5.7 -> String.format("%.1fV 调压", vbus)
            else -> "5V 供电"
        }

    /** 直白健康状态提示（级别: ok / warn / danger / idle）。 */
    val healthStatus: Pair<String, String>
        get() = when {
            cpuTemp >= 45.0 -> "danger" to String.format("温度偏高（%.0f°C）", cpuTemp)
            vbus < 2.0 -> "idle" to "无输入电压"
            vbus in 2.0..4.69 -> "danger" to String.format("5V 严重偏低（%.2fV）", vbus)
            vbus in 4.70..4.89 -> "warn" to String.format("5V 略低（压降 -%.2fV）", 5.0 - vbus)
            vbus < 5.7 && ibus < 0.05 -> "idle" to "轻载待机 / 可能已满"
            vbus < 5.7 -> "ok" to "5V 供电稳定"
            else -> "ok" to "$tierLabel 供电正常"
        }
}

/**
 * 换设备分段统计记录（电流 < 0.03A 持续 5s 后自动归档新段）。
 */
data class DeviceSegment(
    val id: Int,
    val startMs: Long,
    val endMs: Long,
    val durationSec: Double,
    val samples: Int,
    val mah: Double,
    val wh: Double,
    val vAvg: Double,
    val vMin: Double,
    val vMax: Double,
    val iAvg: Double,
    val iMax: Double,
    val pAvg: Double,
    val pMax: Double
)

/**
 * 发现的蓝牙 / USB 设备。
 */
data class DiscoveredDevice(
    val name: String,
    val address: String,
    val mode: TransportMode,
    val rssi: Int? = null,
    val bonded: Boolean = false
)

/**
 * 连接与重连事件日志条目。
 */
data class EventLogEntry(
    val timestampMs: Long,
    val level: String, // ok / warn / danger
    val message: String
)

/**
 * 已保存 CSV 文件信息（保存在手机公共目录 Download/JuweiMeter/）。
 */
data class LogFileInfo(
    val name: String,
    val path: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val rowCount: Int,
    val uriString: String = ""
)

/**
 * 连接状态。
 */
sealed class ConnectionState {
    data object Disconnected : ConnectionState()
    data class Connecting(val label: String) : ConnectionState()
    data class Connected(val deviceName: String, val mode: TransportMode) : ConnectionState()
    data class Error(val message: String) : ConnectionState()
}

/**
 * 底部 4 栏导航（专为手机竖屏优化）。
 */
enum class AppTab(val label: String) {
    LOGGER("记录仪"),
    STATS("统计"),
    RECORDS("记录"),
    LOGS("日志")
}

/**
 * 波形曲线通道定义（默认显示 V / A / W，其余可按需开关）。
 */
enum class ChartChannel(
    val label: String,
    val unit: String,
    val colorHex: Long,
    val isLeftAxis: Boolean,
    val defaultEnabled: Boolean,
    val minSpan: Double,
    val selfScale: Boolean = false
) {
    VBUS("电压", "V", 0xFFF6C945, true, true, 0.4),
    IBUS("电流", "A", 0xFF3AB8FF, false, true, 0.25),
    POWER("功率", "W", 0xFFFF5C8A, false, true, 1.2),
    TEMP("表体温度", "°C", 0xFFFF8E3C, false, false, 4.0),
    DEV_SOC("设备电量", "%", 0xFF3DE09A, false, false, 5.0, selfScale = true),
    DEV_V("设备电压", "V", 0xFF2AF5FF, true, false, 0.2, selfScale = true),
    DEV_MA("设备电流", "mA", 0xFFB28CFF, false, false, 200.0, selfScale = true)
}

/**
 * 曲线区间框选统计结果。
 */
data class RangeSummary(
    val durationSec: Double,
    val deltaMah: Double,
    val deltaWh: Double,
    val avgVoltage: Double,
    val avgCurrent: Double,
    val avgPower: Double,
    val maxPower: Double
)
