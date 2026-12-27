package com.juwei.t9ppro.data

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 本机设备（运行本 App 的手机/平板）实时电池遥测数据。
 */
data class DeviceBatteryInfo(
    val levelPct: Int? = null,
    val voltageV: Double? = null,
    val currentMa: Double? = null,
    val isCharging: Boolean? = null,
    val statusLabel: String = "未知",
    val rawCurrent: Int? = null,
    val unitLabel: String = "--",
    val signInverted: Boolean? = null
) {
    /** 本机电池充放电功率 (W)，正=充电，负=放电。 */
    val powerW: Double?
        get() = if (voltageV != null && currentMa != null) voltageV * currentMa / 1000.0 else null
}

/**
 * 读取运行本 App 设备的实时电量(%)、电压(V)、电流(mA)。
 *
 * 自动兼容不同 Android 厂商内核差异：
 * 1. 电压：EXTRA_VOLTAGE 标准为 mV（极少数异常内核为 µV 时自动换算）。
 * 2. 电流单位：标准 API 为 µA，部分旧机型/厂商内核返回 mA；
 *    一旦观测到 |raw| >= 20_000 则锁定为 µA（并持久化到 SharedPreferences）。
 * 3. 电流符号：统一归一化为「正(+) = 充电入电池，负(-) = 电池放电」。
 *    小米/高通/三星等内核常反向（负=充电、正=放电），结合充电状态自动纠偏。
 */
class DeviceBatteryReader(context: Context) {

    private val ctx = context.applicationContext
    private val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager

    @Volatile
    private var detectedMicroAmp: Boolean? = if (prefs.contains(KEY_UNIT_UA)) {
        prefs.getBoolean(KEY_UNIT_UA, true)
    } else {
        null
    }

    @Volatile
    private var signInverted: Boolean? = null

    fun read(): DeviceBatteryInfo {
        val intent = try {
            ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        } catch (_: Exception) {
            null
        }

        // 1. 实时电量 (%)
        var pct: Int? = null
        if (intent != null) {
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (level >= 0 && scale > 0) {
                pct = ((level * 100f) / scale.toFloat()).roundToInt().coerceIn(0, 100)
            }
        }
        if (pct == null && bm != null) {
            val propCap = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            if (propCap in 0..100) pct = propCap
        }

        // 2. 实时电池电压 (V)
        val rawMv = intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1) ?: -1
        val voltageV: Double? = when {
            rawMv <= 0 -> null
            rawMv > 100_000 -> rawMv / 1_000_000.0
            else -> rawMv / 1000.0
        }

        // 3. 充电状态
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val isCharging: Boolean? = when (status) {
            BatteryManager.BATTERY_STATUS_CHARGING -> true
            BatteryManager.BATTERY_STATUS_FULL -> true
            BatteryManager.BATTERY_STATUS_DISCHARGING,
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> false
            else -> if (plugged != 0) true else null
        }
        val statusLabel = when (status) {
            BatteryManager.BATTERY_STATUS_CHARGING -> "充电中"
            BatteryManager.BATTERY_STATUS_FULL -> "已满"
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> if (plugged != 0) "未充电" else "放电中"
            BatteryManager.BATTERY_STATUS_DISCHARGING -> "放电中"
            else -> "未知"
        }

        // 4. 实时电池电流 (mA)
        val rawNow = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
            ?.takeIf { it != Int.MIN_VALUE && it != Int.MAX_VALUE }
        val rawAvg = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE)
            ?.takeIf { it != Int.MIN_VALUE && it != Int.MAX_VALUE }
        val chosenRaw = rawNow ?: rawAvg

        var currentMa: Double? = null
        var unitLabel = "--"
        if (chosenRaw != null) {
            // 检测并锁定 µA / mA 单位
            if (detectedMicroAmp != true) {
                val maxAbs = maxOf(abs(chosenRaw.toLong()), abs((rawAvg ?: 0).toLong()))
                if (maxAbs >= 20_000L) {
                    detectedMicroAmp = true
                    prefs.edit().putBoolean(KEY_UNIT_UA, true).apply()
                }
            }
            val isUa = detectedMicroAmp ?: false
            unitLabel = if (isUa) "µA" else "mA"
            val magMa = if (isUa) chosenRaw / 1000.0 else chosenRaw.toDouble()

            // 自动检测并纠正符号（统一：正=充电，负=放电）
            when {
                status == BatteryManager.BATTERY_STATUS_DISCHARGING && abs(magMa) > 50.0 -> {
                    signInverted = magMa > 0.0
                }
                signInverted == null && status == BatteryManager.BATTERY_STATUS_CHARGING && abs(magMa) > 150.0 -> {
                    signInverted = magMa < 0.0
                }
            }

            val normalized = if (signInverted == true) -magMa else magMa
            currentMa = if (abs(normalized) < 0.5) 0.0 else normalized
        }

        return DeviceBatteryInfo(
            levelPct = pct,
            voltageV = voltageV,
            currentMa = currentMa,
            isCharging = isCharging,
            statusLabel = statusLabel,
            rawCurrent = chosenRaw,
            unitLabel = unitLabel,
            signInverted = signInverted
        )
    }

    companion object {
        private const val PREFS_NAME = "power_monitor_prefs"
        private const val KEY_UNIT_UA = "battery_unit_is_ua"
    }
}
