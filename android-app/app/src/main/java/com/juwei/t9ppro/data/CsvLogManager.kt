package com.juwei.t9ppro.data

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.juwei.t9ppro.model.LogFileInfo
import com.juwei.t9ppro.model.TelemetrySample
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * CSV 会话录制与导出管理器（UTF-8 BOM，Excel 打开中文不乱码）。
 *
 * 保存路径：
 * - Android 10+ (API 29+)：通过 MediaStore.Downloads 直接写入公共目录「下载/JuweiMeter/」，免存储权限；
 * - Android 7~9 (API 24~28)：写入 Environment.DIRECTORY_DOWNLOADS/JuweiMeter/。
 */
class CsvLogManager(private val context: Context) {

    companion object {
        const val SUB_DIR = "JuweiMeter"
        const val DISPLAY_DIR = "下载/JuweiMeter/"
        private const val CSV_HEADER =
            "时间,电流表状态,电压(V),电流(A),功率(W),D+(V),D-(V),CC1(V),CC2(V),表体温度(C),设备电量(%),设备电压(V),设备电流(mA),设备功率(W),分段,本段备注,表体累计(mAh),表体累计(Wh),校验\n"
    }

    private var writer: BufferedWriter? = null
    private var outputStream: OutputStream? = null
    private var activeUri: Uri? = null
    private var activeFile: File? = null
    private var activeName: String? = null
    var activeRows: Int = 0
        private set

    val isRecording: Boolean get() = writer != null

    @Suppress("DEPRECATION")
    private fun legacyDownloadsDir(): File {
        val base = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        return File(base, SUB_DIR).apply { if (!exists()) mkdirs() }
    }

    @Synchronized
    fun startSession(prefix: String = "Juwei"): String {
        stopSession()
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.CHINA).format(Date())
        val safePrefix = prefix.replace(Regex("[^A-Za-z0-9_-]"), "").ifBlank { "Juwei" }
        val fileName = "${safePrefix}_${ts}.csv"

        val os: OutputStream = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "text/csv")
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$SUB_DIR")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("无法在下载/JuweiMeter/ 创建 CSV 文件")
            activeUri = uri
            activeFile = null
            resolver.openOutputStream(uri, "w")
                ?: throw IllegalStateException("无法打开 CSV 输出流")
        } else {
            val dir = legacyDownloadsDir()
            val file = File(dir, fileName)
            activeFile = file
            activeUri = null
            FileOutputStream(file)
        }

        // 写入 UTF-8 BOM 防止 Excel 打开中文乱码
        os.write(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()))
        val bw = BufferedWriter(OutputStreamWriter(os, StandardCharsets.UTF_8))
        bw.write(CSV_HEADER)
        bw.flush()

        outputStream = os
        writer = bw
        activeName = fileName
        activeRows = 0
        return fileName
    }

    @Synchronized
    fun append(sample: TelemetrySample, segLabel: String = "") {
        val bw = writer ?: return
        val tStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date(sample.timestampMs))
        val safeNote = segLabel.replace(",", " ").replace("\n", " ").replace("\r", " ").trim()
        val meterStatus = if (sample.isMeterConnected) "已连接" else "未连接"
        val batPctStr = sample.deviceBatteryPct?.toString() ?: ""
        val batVStr = sample.deviceBatteryV?.let { String.format(Locale.US, "%.3f", it) } ?: ""
        val batMaStr = sample.deviceBatteryMa?.let { String.format(Locale.US, "%.0f", it) } ?: ""
        val batWStr = sample.deviceBatteryW?.let { String.format(Locale.US, "%.2f", it) } ?: ""
        bw.write(
            String.format(
                Locale.US,
                "%s,%s,%.3f,%.3f,%.3f,%.2f,%.2f,%.2f,%.2f,%.1f,%s,%s,%s,%s,%d,%s,%.1f,%.2f,%s\n",
                tStr,
                meterStatus,
                sample.vbus, sample.ibus, sample.power,
                sample.dp, sample.dm, sample.cc1, sample.cc2,
                sample.cpuTemp,
                batPctStr, batVStr, batMaStr, batWStr,
                sample.segId,
                safeNote,
                sample.capMah, sample.eleWh,
                if (sample.checksumOk) "OK" else "ERR"
            )
        )
        activeRows++
        // 每 5 行刷新一次缓冲区，异常断电尽量不丢数据
        if (activeRows % 5 == 0) {
            try { bw.flush() } catch (_: Exception) {}
        }
    }

    @Synchronized
    fun stopSession(): LogFileInfo? {
        val bw = writer
        val os = outputStream
        val uri = activeUri
        val file = activeFile
        val name = activeName
        val rows = activeRows

        writer = null
        outputStream = null
        activeUri = null
        activeFile = null
        activeName = null
        activeRows = 0

        try { bw?.flush(); bw?.close() } catch (_: Exception) {}
        try { os?.close() } catch (_: Exception) {}

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && uri != null) {
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                context.contentResolver.update(uri, values, null, null)
            } catch (_: Exception) {}
            val size = try {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: 0L
            } catch (_: Exception) { 0L }
            return LogFileInfo(
                name = name ?: "Juwei.csv",
                path = "$DISPLAY_DIR${name ?: ""}",
                sizeBytes = size.coerceAtLeast(0L),
                lastModifiedMs = System.currentTimeMillis(),
                rowCount = rows,
                uriString = uri.toString()
            )
        }

        return file?.takeIf { it.exists() }?.let {
            LogFileInfo(
                name = it.name,
                path = it.absolutePath,
                sizeBytes = it.length(),
                lastModifiedMs = it.lastModified(),
                rowCount = rows,
                uriString = ""
            )
        }
    }

    fun listFiles(): List<LogFileInfo> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val result = mutableListOf<LogFileInfo>()
            val projection = arrayOf(
                MediaStore.Downloads._ID,
                MediaStore.Downloads.DISPLAY_NAME,
                MediaStore.Downloads.SIZE,
                MediaStore.Downloads.DATE_MODIFIED,
                MediaStore.Downloads.RELATIVE_PATH
            )
            val selection = "${MediaStore.Downloads.RELATIVE_PATH} LIKE ? AND ${MediaStore.Downloads.DISPLAY_NAME} LIKE ?"
            val args = arrayOf("%$SUB_DIR%", "%.csv")
            val sort = "${MediaStore.Downloads.DATE_MODIFIED} DESC"
            try {
                context.contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    args,
                    sort
                )?.use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID)
                    val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME)
                    val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.SIZE)
                    val modCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DATE_MODIFIED)
                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(idCol)
                        val name = cursor.getString(nameCol) ?: continue
                        val size = cursor.getLong(sizeCol)
                        val mtimeMs = cursor.getLong(modCol) * 1000L
                        val uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                        val rows = countLines(uri)
                        result.add(
                            LogFileInfo(
                                name = name,
                                path = "$DISPLAY_DIR$name",
                                sizeBytes = size,
                                lastModifiedMs = mtimeMs,
                                rowCount = rows,
                                uriString = uri.toString()
                            )
                        )
                    }
                }
            } catch (_: Exception) {}
            return result
        }

        val dir = legacyDownloadsDir()
        return dir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".csv") }
            ?.sortedByDescending { it.lastModified() }
            ?.map { f ->
                val rows = try { (f.useLines { it.count() } - 1).coerceAtLeast(0) } catch (_: Exception) { 0 }
                LogFileInfo(f.name, f.absolutePath, f.length(), f.lastModified(), rows, "")
            } ?: emptyList()
    }

    private fun countLines(uri: Uri): Int {
        return try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { br ->
                    var count = 0
                    while (br.readLine() != null) count++
                    (count - 1).coerceAtLeast(0)
                }
            } ?: 0
        } catch (_: Exception) { 0 }
    }

    fun deleteFile(info: LogFileInfo): Boolean {
        return if (info.uriString.isNotBlank()) {
            try {
                context.contentResolver.delete(Uri.parse(info.uriString), null, null) > 0
            } catch (_: Exception) { false }
        } else {
            val f = File(info.path)
            f.exists() && f.parentFile?.absolutePath == legacyDownloadsDir().absolutePath && f.delete()
        }
    }

    fun shareCsv(fileInfo: LogFileInfo) {
        val uri: Uri = if (fileInfo.uriString.isNotBlank()) {
            Uri.parse(fileInfo.uriString)
        } else {
            val file = File(fileInfo.path)
            if (!file.exists()) return
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/csv"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, fileInfo.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(Intent.createChooser(intent, "导出 CSV 测量记录").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }
}
