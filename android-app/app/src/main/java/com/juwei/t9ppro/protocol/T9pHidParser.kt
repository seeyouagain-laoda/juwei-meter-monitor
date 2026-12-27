package com.juwei.t9ppro.protocol

import com.juwei.t9ppro.model.TelemetrySample
import com.juwei.t9ppro.model.TransportMode
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 炬为 T9P / T3P / C13P USB HID 64 字节二进制协议解析器。
 * 字段与比例因子均由官方 DcTester.exe (0x0042cb40) 逆向验证：
 *   - VID = 0x0483, PID = 0x5750, Report ID = 0x55
 *   - 实时遥测帧：AA 40 62 05 ... 11 个小端 uint32 (offset 8..51)，统一除以 1,000,000.0
 *   - 设备信息帧：AA 05 40 ... EE FF
 */
object T9pHidParser {
    const val VENDOR_ID = 0x0483
    const val PRODUCT_ID = 0x5750
    const val REPORT_ID: Byte = 0x55
    const val PACKET_LEN = 64
    private const val SCALE = 1_000_000.0

    /**
     * 设备信息解析结果。
     */
    data class DeviceInfo(
        val rawTag: ByteArray,
        val fields: List<Long>
    )

    /**
     * 剥离可选的前导 Report ID (0x55)，统一返回 64 字节载荷。
     */
    fun normalize(raw: ByteArray): ByteArray? {
        return when {
            raw.size >= 65 && raw[0] == REPORT_ID -> raw.copyOfRange(1, 65)
            raw.size >= PACKET_LEN -> raw.copyOfRange(0, PACKET_LEN)
            else -> null
        }
    }

    /**
     * 判断并解析 64 字节遥测帧（AA 40 62 05）。
     */
    fun parseTelemetry(
        raw: ByteArray,
        nowMs: Long,
        sessionStartMs: Long
    ): TelemetrySample? {
        val pkt = normalize(raw) ?: return null
        if (pkt[0] != 0xAA.toByte() ||
            pkt[1] != 0x40.toByte() ||
            pkt[2] != 0x62.toByte() ||
            pkt[3] != 0x05.toByte()
        ) {
            return null
        }

        val bb = ByteBuffer.wrap(pkt).order(ByteOrder.LITTLE_ENDIAN)
        fun u32(offset: Int): Double = (bb.getInt(offset).toLong() and 0xFFFF_FFFFL) / SCALE

        val vbus = u32(8)
        val ibus = u32(12)
        val powerRaw = u32(16)
        val dp = u32(20)
        val dm = u32(24)
        val cc1 = u32(28)
        val cc2 = u32(32)
        val cpuTemp = u32(36)
        val extTemp = u32(40)
        val capAh = u32(44)
        val eleWh = u32(48)
        val flag = pkt[60].toInt() and 0xFF

        return TelemetrySample(
            timestampMs = nowMs,
            vbus = vbus,
            ibus = ibus,
            power = if (powerRaw > 0.0 || ibus < 0.001) powerRaw else vbus * ibus,
            dp = dp,
            dm = dm,
            cc1 = cc1,
            cc2 = cc2,
            cpuTemp = cpuTemp,
            extTemp = extTemp,
            capAh = capAh,
            eleWh = eleWh,
            elapsedSec = ((nowMs - sessionStartMs).coerceAtLeast(0L)) / 1000L,
            flag = flag,
            source = TransportMode.USB_HID,
            hasCc = true
        )
    }

    /**
     * 解析设备信息帧（AA 05 40 ... EE FF）。
     */
    fun parseDeviceInfo(raw: ByteArray): DeviceInfo? {
        val pkt = normalize(raw) ?: return null
        if (pkt[0] != 0xAA.toByte() ||
            pkt[1] != 0x05.toByte() ||
            pkt[2] != 0x40.toByte() ||
            pkt[62] != 0xEE.toByte() ||
            pkt[63] != 0xFF.toByte()
        ) {
            return null
        }
        val tag = pkt.copyOfRange(8, 14)
        val bb = ByteBuffer.wrap(pkt).order(ByteOrder.BIG_ENDIAN)
        val fields = listOf(
            bb.getInt(16).toLong() and 0xFFFF_FFFFL,
            bb.getInt(20).toLong() and 0xFFFF_FFFFL,
            bb.getInt(24).toLong() and 0xFFFF_FFFFL,
            bb.getInt(28).toLong() and 0xFFFF_FFFFL
        )
        return DeviceInfo(tag, fields)
    }
}
