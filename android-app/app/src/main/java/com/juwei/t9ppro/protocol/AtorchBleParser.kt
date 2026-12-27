package com.juwei.t9ppro.protocol

import com.juwei.t9ppro.model.TelemetrySample
import com.juwei.t9ppro.model.TransportMode
import java.io.ByteArrayOutputStream
import java.util.UUID

/**
 * 炬为（ATorch）通用 BLE / SPP FF 55 协议解析与远控指令构造器。
 * 校验和与扩展字段（ovpV / ocpA / backlight）已在真实经典蓝牙 SPP 36B 帧上逐帧实测验证。
 */
class AtorchBleParser(private val mode: TransportMode) {

    companion object {
        val BLE_SERVICE_UUID: UUID = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb")
        val BLE_CHAR_UUID: UUID = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")
        const val FRAME_LEN = 36

        fun checksum(bytes: ByteArray, from: Int = 3, toExclusive: Int = bytes.size - 1): Int {
            var sum = 0
            for (i in from until toExclusive) {
                sum += bytes[i].toInt() and 0xFF
            }
            return (sum and 0xFF) xor 0x44
        }

        fun buildCommand(
            cmd: Int,
            devType: Int = 0x03,
            d0: Int = 0,
            d1: Int = 0,
            d2: Int = 0,
            d3: Int = 0
        ): ByteArray {
            val pkt = byteArrayOf(
                0xFF.toByte(),
                0x55.toByte(),
                0x11.toByte(),
                devType.toByte(),
                cmd.toByte(),
                d0.toByte(),
                d1.toByte(),
                d2.toByte(),
                d3.toByte(),
                0x00
            )
            pkt[9] = checksum(pkt, 2, 9).toByte()
            return pkt
        }

        fun cmdResetWh(devType: Int = 0x03): ByteArray = buildCommand(0x01, devType)
        fun cmdResetAh(devType: Int = 0x03): ByteArray = buildCommand(0x02, devType)
        fun cmdResetTime(devType: Int = 0x03): ByteArray = buildCommand(0x03, devType)
        fun cmdResetAll(devType: Int = 0x03): ByteArray = buildCommand(0x05, devType)
        fun cmdNextPage(devType: Int = 0x03): ByteArray = buildCommand(0x31, devType)
        fun cmdBacklight(seconds: Int, devType: Int = 0x03): ByteArray =
            buildCommand(0x21, devType, 0, 0, 0, seconds.coerceIn(0, 60))

        private fun u16be(b: ByteArray, o: Int): Int =
            ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)

        private fun u24be(b: ByteArray, o: Int): Int =
            ((b[o].toInt() and 0xFF) shl 16) or
                ((b[o + 1].toInt() and 0xFF) shl 8) or
                (b[o + 2].toInt() and 0xFF)

        private fun u32be(b: ByteArray, o: Int): Long =
            ((b[o].toLong() and 0xFFL) shl 24) or
                ((b[o + 1].toLong() and 0xFFL) shl 16) or
                ((b[o + 2].toLong() and 0xFFL) shl 8) or
                (b[o + 3].toLong() and 0xFFL)

        fun toHex(bytes: ByteArray, limit: Int = 64): String {
            val n = minOf(bytes.size, limit)
            val sb = StringBuilder(n * 3)
            for (i in 0 until n) {
                if (i > 0) sb.append(' ')
                sb.append(String.format("%02X", bytes[i].toInt() and 0xFF))
            }
            if (bytes.size > limit) sb.append(" ...")
            return sb.toString()
        }
    }

    private val streamBuf = ByteArrayOutputStream(128)
    var lastDeviceType: Int = 0x03
        private set
    private var lastAssignedMs: Long = 0L

    fun reset() {
        streamBuf.reset()
        lastAssignedMs = 0L
    }

    fun feed(chunk: ByteArray, nowMs: Long): List<TelemetrySample> {
        streamBuf.write(chunk)
        var data = streamBuf.toByteArray()
        val rawFrames = mutableListOf<TelemetrySample>()

        while (data.size >= FRAME_LEN) {
            val idx = findHeader(data)
            if (idx < 0) {
                val keepLast = data.lastOrNull() == 0xFF.toByte()
                data = if (keepLast) byteArrayOf(0xFF.toByte()) else ByteArray(0)
                break
            }
            if (idx > 0) {
                data = data.copyOfRange(idx, data.size)
            }
            if (data.size < FRAME_LEN) break

            val frame = data.copyOfRange(0, FRAME_LEN)
            data = data.copyOfRange(FRAME_LEN, data.size)

            val actual = frame[FRAME_LEN - 1].toInt() and 0xFF
            val ok = (actual == checksum(frame, 3, FRAME_LEN - 1)) ||
                (actual == checksum(frame, 2, FRAME_LEN - 1))
            val msgType = frame[2].toInt() and 0xFF
            val devType = frame[3].toInt() and 0xFF

            if (msgType == 0x01 && (devType == 0x03 || devType == 0x02)) {
                lastDeviceType = devType
                rawFrames += decodeMeterFrame(frame, devType, nowMs, ok)
            }
        }

        if (data.size > 256) {
            data = data.copyOfRange(data.size - 64, data.size)
        }
        streamBuf.reset()
        streamBuf.write(data)
        return assignTimestamps(rawFrames, nowMs)
    }

    /**
     * 处理后台/息屏唤醒后的积压突发帧：
     * - 单帧正常到达时直接使用真实到达时间 nowMs；
     * - 单次读出多帧时以最后一帧锚定 nowMs，优先按表体硬件计时器 elapsedSec 的增量回推，
     *   若硬件计时器未推进则按 1000ms 回推，避免所有积压帧全部写成同一个时间戳。
     */
    private fun assignTimestamps(frames: List<TelemetrySample>, nowMs: Long): List<TelemetrySample> {
        if (frames.isEmpty()) return emptyList()
        if (frames.size == 1) {
            val ts = if (lastAssignedMs > 0L && nowMs <= lastAssignedMs) lastAssignedMs + 1L else nowMs
            lastAssignedMs = ts
            return listOf(frames[0].copy(timestampMs = ts))
        }

        val n = frames.size
        val tsArr = LongArray(n)
        tsArr[n - 1] = if (lastAssignedMs > 0L && nowMs <= lastAssignedMs) {
            lastAssignedMs + n
        } else {
            nowMs
        }
        for (i in n - 2 downTo 0) {
            val de = frames[i + 1].elapsedSec - frames[i].elapsedSec
            val stepMs = if (de in 1..600) de * 1000L else 1000L
            tsArr[i] = tsArr[i + 1] - stepMs
        }

        // 若回推首帧早于或等于上一批最后一帧，则均匀压缩到 (lastAssignedMs, lastTs] 内保持严格递增
        if (lastAssignedMs > 0L && tsArr[0] <= lastAssignedMs) {
            val span = (tsArr[n - 1] - lastAssignedMs).coerceAtLeast(n.toLong())
            for (i in 0 until n) {
                tsArr[i] = lastAssignedMs + ((i + 1) * span) / n
            }
        }

        lastAssignedMs = tsArr[n - 1]
        return frames.mapIndexed { idx, sample -> sample.copy(timestampMs = tsArr[idx]) }
    }

    private fun findHeader(buf: ByteArray): Int {
        for (i in 0 until buf.size - 1) {
            if (buf[i] == 0xFF.toByte() && buf[i + 1] == 0x55.toByte()) return i
        }
        return -1
    }

    private fun decodeMeterFrame(
        frame: ByteArray,
        devType: Int,
        nowMs: Long,
        checksumOk: Boolean
    ): TelemetrySample {
        val hex = toHex(frame, FRAME_LEN)
        return if (devType == 0x03) {
            val v = u24be(frame, 4) / 100.0
            val a = u24be(frame, 7) / 100.0
            val mah = u24be(frame, 10).toDouble()
            val wh = u32be(frame, 13) / 100.0
            val dm = u16be(frame, 17) / 100.0
            val dp = u16be(frame, 19) / 100.0
            val temp = u16be(frame, 21).toDouble()
            val hours = u16be(frame, 23).toLong()
            val mins = (frame[25].toInt() and 0xFF).toLong()
            val secs = (frame[26].toInt() and 0xFF).toLong()
            val bl = frame[27].toInt() and 0xFF
            val ovpV = u16be(frame, 28) / 100.0
            val ocpA = u16be(frame, 32) / 100.0
            TelemetrySample(
                timestampMs = nowMs,
                vbus = v,
                ibus = a,
                power = v * a,
                dp = dp,
                dm = dm,
                cc1 = 0.0,
                cc2 = 0.0,
                cpuTemp = temp,
                extTemp = 0.0,
                capAh = mah / 1000.0,
                eleWh = wh,
                elapsedSec = hours * 3600 + mins * 60 + secs,
                source = mode,
                hasCc = false,
                backlightSec = bl,
                ovpV = ovpV,
                ocpA = ocpA,
                checksumOk = checksumOk,
                rawHex = hex
            )
        } else {
            val v = u24be(frame, 4) / 10.0
            val a = u24be(frame, 7) / 1000.0
            val ah = u24be(frame, 10) / 100.0
            val wh = u32be(frame, 13) / 100.0
            val temp = u16be(frame, 24).toDouble()
            val hours = u16be(frame, 26).toLong()
            val mins = (frame[28].toInt() and 0xFF).toLong()
            val secs = (frame[29].toInt() and 0xFF).toLong()
            val bl = frame[30].toInt() and 0xFF
            TelemetrySample(
                timestampMs = nowMs,
                vbus = v,
                ibus = a,
                power = v * a,
                dp = 0.0,
                dm = 0.0,
                cc1 = 0.0,
                cc2 = 0.0,
                cpuTemp = temp,
                extTemp = 0.0,
                capAh = ah,
                eleWh = wh,
                elapsedSec = hours * 3600 + mins * 60 + secs,
                source = mode,
                hasCc = false,
                backlightSec = bl,
                checksumOk = checksumOk,
                rawHex = hex
            )
        }
    }
}
