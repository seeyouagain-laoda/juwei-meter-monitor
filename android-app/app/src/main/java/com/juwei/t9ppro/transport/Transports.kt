package com.juwei.t9ppro.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.juwei.t9ppro.model.ConnectionState
import com.juwei.t9ppro.model.DiscoveredDevice
import com.juwei.t9ppro.model.TelemetrySample
import com.juwei.t9ppro.model.TransportMode
import com.juwei.t9ppro.protocol.AtorchBleParser
import com.juwei.t9ppro.protocol.T9pHidParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException

/**
 * 传输层统一回调（仅真实硬件）。
 */
interface MeterListener {
    fun onStateChanged(state: ConnectionState)
    fun onSample(sample: TelemetrySample)
    fun onDeviceFound(device: DiscoveredDevice)
    fun onEvent(level: String, message: String)
}

/**
 * BLE 低功耗蓝牙链路（ATorch FFE0 / FFE1 透传）。
 */
@SuppressLint("MissingPermission")
class BleTransport(
    private val context: Context,
    private val listener: MeterListener
) {
    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter? get() = btManager?.adapter
    private val parser = AtorchBleParser(TransportMode.BLE)
    private val handler = Handler(Looper.getMainLooper())
    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var scanning = false

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val dev = result.device ?: return
            val name = dev.name ?: result.scanRecord?.deviceName ?: return
            listener.onDeviceFound(
                DiscoveredDevice(
                    name = name,
                    address = dev.address,
                    mode = TransportMode.BLE,
                    rssi = result.rssi,
                    bonded = dev.bondState == BluetoothDevice.BOND_BONDED
                )
            )
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                g.requestMtu(128)
                g.discoverServices()
                val label = g.device.name ?: g.device.address
                listener.onStateChanged(ConnectionState.Connected(label, TransportMode.BLE))
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                writeChar = null
                try { g.close() } catch (_: Exception) {}
                gatt = null
                listener.onStateChanged(ConnectionState.Disconnected)
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) return
            val svc = g.getService(AtorchBleParser.BLE_SERVICE_UUID)
            val ch = svc?.getCharacteristic(AtorchBleParser.BLE_CHAR_UUID)
            if (ch != null) {
                subscribe(g, ch)
                return
            }
            for (s in g.services) {
                for (c in s.characteristics) {
                    if ((c.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
                        subscribe(g, c)
                        return
                    }
                }
            }
        }

        private fun subscribe(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            writeChar = ch
            g.setCharacteristicNotification(ch, true)
            ch.getDescriptor(AtorchBleParser.CCCD_UUID)?.let { d ->
                @Suppress("DEPRECATION")
                d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                g.writeDescriptor(d)
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val value = c.value ?: return
            handleBytes(value)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleBytes(value)
        }
    }

    private fun handleBytes(chunk: ByteArray) {
        val now = System.currentTimeMillis()
        for (sample in parser.feed(chunk, now)) {
            listener.onSample(sample)
        }
    }

    fun startScan(timeoutMs: Long = 10_000L) {
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null) {
            listener.onStateChanged(ConnectionState.Error("请先开启手机蓝牙"))
            return
        }
        stopScan()
        scanning = true
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(null, settings, scanCallback)
        handler.postDelayed({ stopScan() }, timeoutMs)
    }

    fun stopScan() {
        if (!scanning) return
        scanning = false
        try { adapter?.bluetoothLeScanner?.stopScan(scanCallback) } catch (_: Exception) {}
    }

    fun connect(address: String) {
        stopScan()
        disconnect()
        val dev = try {
            adapter?.getRemoteDevice(address)
        } catch (_: Exception) {
            null
        } ?: run {
            listener.onStateChanged(ConnectionState.Error("无效 BLE 地址: $address"))
            return
        }
        parser.reset()
        listener.onStateChanged(ConnectionState.Connecting(dev.name ?: address))
        gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            dev.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } else {
            dev.connectGatt(context, false, gattCallback)
        }
    }

    fun sendCommand(cmd: ByteArray): Boolean {
        val g = gatt ?: return false
        val ch = writeChar ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(ch, cmd, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) ==
                android.bluetooth.BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            ch.value = cmd
            @Suppress("DEPRECATION")
            g.writeCharacteristic(ch)
        }
    }

    val deviceType: Int get() = parser.lastDeviceType

    fun disconnect() {
        stopScan()
        try { gatt?.disconnect(); gatt?.close() } catch (_: Exception) {}
        gatt = null
        writeChar = null
    }
}

/**
 * 通用蓝牙连接（经典蓝牙 SPP 00001101-...，常见配对码 1234）。
 */
@SuppressLint("MissingPermission")
class SppTransport(
    private val context: Context,
    private val listener: MeterListener,
    private val scope: CoroutineScope
) {
    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter? get() = btManager?.adapter
    private val parser = AtorchBleParser(TransportMode.SPP)
    private var socket: BluetoothSocket? = null
    private var readJob: Job? = null
    private var receiverRegistered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (BluetoothDevice.ACTION_FOUND == intent.action) {
                @Suppress("DEPRECATION")
                val dev = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                val nm = dev.name ?: return
                listener.onDeviceFound(
                    DiscoveredDevice(
                        name = nm,
                        address = dev.address,
                        mode = TransportMode.SPP,
                        bonded = dev.bondState == BluetoothDevice.BOND_BONDED
                    )
                )
            }
        }
    }

    fun listBonded(): List<DiscoveredDevice> {
        return try {
            adapter?.bondedDevices?.map { dev ->
                DiscoveredDevice(
                    name = dev.name ?: dev.address,
                    address = dev.address,
                    mode = TransportMode.SPP,
                    bonded = true
                )
            } ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun listBondedAndScan() {
        val a = adapter ?: run {
            listener.onStateChanged(ConnectionState.Error("请先开启手机蓝牙"))
            return
        }
        listBonded().forEach { listener.onDeviceFound(it) }
        if (!receiverRegistered) {
            context.registerReceiver(receiver, IntentFilter(BluetoothDevice.ACTION_FOUND))
            receiverRegistered = true
        }
        try {
            if (a.isDiscovering) a.cancelDiscovery()
            a.startDiscovery()
        } catch (_: Exception) {}
    }

    fun stopScan() {
        try { adapter?.cancelDiscovery() } catch (_: Exception) {}
        if (receiverRegistered) {
            try { context.unregisterReceiver(receiver) } catch (_: Exception) {}
            receiverRegistered = false
        }
    }

    fun connect(address: String) {
        stopScan()
        disconnect()
        val dev = try {
            adapter?.getRemoteDevice(address)
        } catch (_: Exception) {
            null
        } ?: run {
            listener.onStateChanged(ConnectionState.Error("无法获取 SPP 设备"))
            return
        }
        parser.reset()
        listener.onStateChanged(ConnectionState.Connecting(dev.name ?: address))
        readJob = scope.launch(Dispatchers.IO) {
            try {
                val sock = dev.createRfcommSocketToServiceRecord(AtorchBleParser.SPP_UUID)
                socket = sock
                sock.connect()
                listener.onStateChanged(ConnectionState.Connected(dev.name ?: address, TransportMode.SPP))
                val input = sock.inputStream
                val buf = ByteArray(4096)
                val burstBuf = java.io.ByteArrayOutputStream(4096)
                while (isActive) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    burstBuf.reset()
                    burstBuf.write(buf, 0, n)
                    // 后台/息屏唤醒后可能连续吐出多帧积压数据，短暂合并读空缓冲再统一按时间回推
                    if (n >= AtorchBleParser.FRAME_LEN) {
                        var idleLoops = 0
                        while (idleLoops < 2 && burstBuf.size() < 65536 && isActive) {
                            val avail = try { input.available() } catch (_: Exception) { 0 }
                            if (avail > 0) {
                                val r = input.read(buf, 0, minOf(avail, buf.size))
                                if (r > 0) {
                                    burstBuf.write(buf, 0, r)
                                    idleLoops = 0
                                } else {
                                    break
                                }
                            } else {
                                idleLoops++
                                try { Thread.sleep(25L) } catch (_: InterruptedException) { break }
                            }
                        }
                    }
                    val now = System.currentTimeMillis()
                    for (sample in parser.feed(burstBuf.toByteArray(), now)) {
                        listener.onSample(sample)
                    }
                }
                listener.onStateChanged(ConnectionState.Disconnected)
            } catch (e: IOException) {
                listener.onStateChanged(ConnectionState.Error("SPP 断开: ${e.message ?: "连接超时"}"))
            } finally {
                try { socket?.close() } catch (_: Exception) {}
                socket = null
            }
        }
    }

    fun sendCommand(cmd: ByteArray): Boolean {
        return try {
            socket?.outputStream?.write(cmd)
            socket?.outputStream?.flush()
            true
        } catch (_: Exception) {
            false
        }
    }

    val deviceType: Int get() = parser.lastDeviceType

    fun disconnect() {
        stopScan()
        readJob?.cancel()
        readJob = null
        try { socket?.close() } catch (_: Exception) {}
        socket = null
    }
}

/**
 * USB OTG Host HID 直连链路（VID=0x0483, PID=0x5750, 64 字节遥测）。
 */
class UsbHidTransport(
    private val context: Context,
    private val listener: MeterListener,
    private val scope: CoroutineScope
) {
    private val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager
    private var connection: UsbDeviceConnection? = null
    private var usbInterface: UsbInterface? = null
    private var readJob: Job? = null

    fun findDevices(): List<UsbDevice> {
        val map = usbManager?.deviceList ?: return emptyList()
        return map.values.filter {
            it.vendorId == T9pHidParser.VENDOR_ID && it.productId == T9pHidParser.PRODUCT_ID
        }
    }

    fun connect(device: UsbDevice) {
        disconnect()
        val mgr = usbManager ?: run {
            listener.onStateChanged(ConnectionState.Error("系统不支持 USB Host"))
            return
        }
        val intf = (0 until device.interfaceCount)
            .map { device.getInterface(it) }
            .firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_HID }
            ?: device.getInterface(0)
        val inEp: UsbEndpoint? = (0 until intf.endpointCount)
            .map { intf.getEndpoint(it) }
            .firstOrNull { it.direction == UsbConstants.USB_DIR_IN }

        if (inEp == null) {
            listener.onStateChanged(ConnectionState.Error("未找到 USB HID 输入端点"))
            return
        }
        val conn = mgr.openDevice(device) ?: run {
            listener.onStateChanged(ConnectionState.Error("打开 USB 失败，请授予 OTG 权限"))
            return
        }
        if (!conn.claimInterface(intf, true)) {
            conn.close()
            listener.onStateChanged(ConnectionState.Error("无法占用 USB HID 接口"))
            return
        }

        connection = conn
        usbInterface = intf
        val startMs = System.currentTimeMillis()
        listener.onStateChanged(ConnectionState.Connected(device.productName ?: "T9P USB-HID", TransportMode.USB_HID))

        readJob = scope.launch(Dispatchers.IO) {
            val buf = ByteArray(maxOf(inEp.maxPacketSize, 65))
            try {
                while (isActive) {
                    val n = conn.bulkTransfer(inEp, buf, buf.size, 1000)
                    if (n >= 64) {
                        val now = System.currentTimeMillis()
                        val raw = buf.copyOf(n)
                        val sample = T9pHidParser.parseTelemetry(raw, now, startMs)
                        if (sample != null) {
                            listener.onSample(
                                sample.copy(
                                    checksumOk = true,
                                    rawHex = AtorchBleParser.toHex(raw, 48)
                                )
                            )
                        }
                    }
                }
            } finally {
                disconnect()
                listener.onStateChanged(ConnectionState.Disconnected)
            }
        }
    }

    fun disconnect() {
        readJob?.cancel()
        readJob = null
        try {
            usbInterface?.let { connection?.releaseInterface(it) }
            connection?.close()
        } catch (_: Exception) {}
        usbInterface = null
        connection = null
    }
}
