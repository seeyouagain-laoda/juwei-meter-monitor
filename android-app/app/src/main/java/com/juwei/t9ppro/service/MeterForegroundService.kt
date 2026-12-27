package com.juwei.t9ppro.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.juwei.t9ppro.MainActivity
import com.juwei.t9ppro.R
import com.juwei.t9ppro.core.MeterEngine
import com.juwei.t9ppro.model.ConnectionState
import com.juwei.t9ppro.ui.MeterUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * 后台/息屏持续采集前台服务。
 *
 * 作用：
 * 1. 以 connectedDevice 前台服务提升进程优先级，避免切后台/息屏后被系统冻结；
 * 2. 持有 PARTIAL_WAKE_LOCK（仅连接或录制期间），保证蓝牙/USB 读取线程与每秒时间戳持续稳定推进；
 * 3. 在通知栏实时展示 V/A/W、本机电池电量/电压/电流及录制行数。
 */
class MeterForegroundService : Service() {

    companion object {
        const val CHANNEL_ID = "juwei_meter_monitor"
        const val NOTIF_ID = 18960
        const val ACTION_START = "com.juwei.t9ppro.action.START_KEEP_ALIVE"
        const val ACTION_STOP = "com.juwei.t9ppro.action.STOP_KEEP_ALIVE"

        fun start(context: Context) {
            val intent = Intent(context, MeterForegroundService::class.java).setAction(ACTION_START)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (_: Exception) {
                try {
                    context.startService(intent)
                } catch (_: Exception) {
                }
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, MeterForegroundService::class.java).setAction(ACTION_STOP)
            try {
                context.startService(intent)
            } catch (_: Exception) {
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var observeJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotifyMs = 0L
    private var lastRecState = false
    private var lastConnLabel = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            releaseWakeLock()
            observeJob?.cancel()
            observeJob = null
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val engine = MeterEngine.getInstance(applicationContext)
        promoteForeground(buildNotification(engine.state.value))
        acquireWakeLock()

        if (observeJob == null) {
            observeJob = serviceScope.launch {
                engine.state.collect { st ->
                    val now = System.currentTimeMillis()
                    val connLabel = when (val c = st.connectionState) {
                        is ConnectionState.Connected -> c.deviceName
                        is ConnectionState.Connecting -> "连接中"
                        is ConnectionState.Error -> "重连中"
                        ConnectionState.Disconnected -> "未连接"
                    }
                    val force = (st.isRecording != lastRecState) || (connLabel != lastConnLabel)
                    if (force || now - lastNotifyMs >= 2_000L) {
                        lastNotifyMs = now
                        lastRecState = st.isRecording
                        lastConnLabel = connLabel
                        val nm = getSystemService(NotificationManager::class.java)
                        try {
                            nm?.notify(NOTIF_ID, buildNotification(st))
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }

        return START_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        observeJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun promoteForeground(notification: Notification) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (hasConnectedDevicePermission()) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
        } else {
            0
        }
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, notification, type)
        } catch (_: SecurityException) {
            val fallbackType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            }
            try {
                ServiceCompat.startForeground(this, NOTIF_ID, notification, fallbackType)
            } catch (_: Exception) {
                stopSelf()
            }
        } catch (_: Exception) {
            stopSelf()
        }
    }

    private fun hasConnectedDevicePermission(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val scanOk = ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED
            val connOk = ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
            return scanOk || connOk
        }
        return true
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "JuweiMeter:SamplingWakeLock").apply {
            setReferenceCounted(false)
            try {
                acquire()
            } catch (_: Exception) {
            }
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "炬为监控后台采集",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "保持后台与息屏期间蓝牙/USB 数据持续采集并校准时间戳"
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
                setSound(null, null)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(st: MeterUiState): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, MeterForegroundService::class.java).setAction(ACTION_STOP)
        val stopPi = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val s = st.currentSample
        val title = when (st.connectionState) {
            is ConnectionState.Connected -> if (s != null && s.isMeterConnected) {
                String.format(Locale.US, "炬为监控 · %.2fV  %.2fA  %.2fW", s.vbus, s.ibus, s.power)
            } else {
                "炬为监控 · 电流表已连接，等待数据"
            }
            is ConnectionState.Connecting -> "炬为监控 · 正在连接（0.00V 0.00A）"
            is ConnectionState.Error -> "炬为监控 · 等待重连（0.00V 0.00A）"
            ConnectionState.Disconnected -> "炬为监控 · 电流表未连接（0.00V 0.00A）"
        }

        val bat = st.deviceBattery
        val batParts = mutableListOf<String>()
        if (bat?.levelPct != null) batParts += "本机${bat.levelPct}%"
        if (bat?.voltageV != null) batParts += String.format(Locale.US, "%.3fV", bat.voltageV)
        if (bat?.currentMa != null) batParts += String.format(Locale.US, "%+.0fmA", bat.currentMa)
        if (st.isRecording) batParts += "REC ${st.activeRecordRows}行"

        val content = if (batParts.isNotEmpty()) batParts.joinToString(" · ") else "后台采集保活中"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_fg)
            .setContentTitle(title)
            .setContentText(content)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openPi)
            .addAction(0, "停止保活", stopPi)
            .build()
    }
}
