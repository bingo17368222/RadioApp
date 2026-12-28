package com.radio.app.utils

import android.util.Log
import com.radio.app.RadioApplication
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * v3.1.44: 统一的日志文件写入工具。
 * 将 Log.e 异常日志自动保存到 logs/error/ 目录下，方便排查问题。
 * 所有 info 文件相关日志也保存到 logs/audio_segment/ 目录。
 *
 * 使用方式：FileLogUtils.e(TAG, "message", exception)
 * 等价于 Log.e(TAG, "message", exception) + 写入文件
 */
object FileLogUtils {

    private const val TAG = "FileLogUtils"

    /** v3.2.122: 全局日志轮转上限，与 precache.log 一致（5MB），超过即改名 .old.log 备份。 */
    private const val MAX_ROTATE_BYTES = 5_000_000L

    /**
     * v3.2.122: 通用日志轮转——单文件超过上限（默认 5MB）时改名为 xxx.old.log 备份并新建。
     * 与 precache.log 的轮转行为保持一致，覆盖所有持续追加的运行日志，
     * 防止 fingerprint_segment.log 等高频日志无界膨胀（曾接近 20MB）。
     * 同一文件被多线程并发写入时，rename 竞态无害：rename 后 FileWriter 会自动新建文件。
     */
    @JvmStatic
    @Synchronized
    fun rotateIfTooLarge(logFile: File, maxBytes: Long = MAX_ROTATE_BYTES) {
        try {
            if (logFile.exists() && logFile.length() > maxBytes) {
                val name = logFile.name
                val oldName = if (name.endsWith(".log")) name.dropLast(4) + ".old.log" else "$name.old"
                val oldFile = File(logFile.parentFile, oldName)
                if (oldFile.exists()) oldFile.delete()
                logFile.renameTo(oldFile)
            }
        } catch (_: Exception) {}
    }

    // ===== Log.e 异常日志 =====

    /**
     * 写入 Log.e 级别的日志，同时输出到 Logcat 和文件。
     */
    @JvmStatic
    fun e(tag: String, msg: String, tr: Throwable? = null) {
        // 输出到 Logcat
        if (tr != null) {
            Log.e(tag, msg, tr)
        } else {
            Log.e(tag, msg)
        }
        // 写入文件
        writeErrorLog(tag, msg, tr)
    }

    /**
     * 写入 Log.w 级别的日志，同时输出到 Logcat 和文件。
     */
    @JvmStatic
    fun w(tag: String, msg: String) {
        Log.w(tag, msg)
        writeErrorLog(tag, "[WARN] $msg", null)
    }

    /**
     * 写入 Log.i 级别的日志到文件（不输出到 Logcat 避免刷屏）。
     */
    @JvmStatic
    fun i(tag: String, msg: String) {
        Log.i(tag, msg)
        writeErrorLog(tag, "[INFO] $msg", null)
    }

    /**
     * 将异常日志写入 logs/error/error.log 文件。
     */
    private fun writeErrorLog(tag: String, msg: String, tr: Throwable?) {
        try {
            val context = RadioApplication.instance
            val logDir = File(RadioApplication.getLogDir(context), "error")
            if (!logDir.exists()) logDir.mkdirs()

            val logFile = File(logDir, "error.log")
            val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            val versionTag = RadioApplication.appVersionTag()
            val sb = StringBuilder()
            sb.append("[$timestamp][$versionTag][$tag] $msg\n")
            if (tr != null) {
                sb.append("  Exception: ${tr.javaClass.simpleName}: ${tr.message}\n")
                // 写入前5行堆栈
                val stackLines = tr.stackTraceToString().split("\n")
                stackLines.take(5).forEach { line ->
                    sb.append("    $line\n")
                }
            }

            FileWriter(logFile, true).use { it.append(sb.toString()) }

            // v3.2.122: 超限改为改名备份（与 precache.log 一致），不再截断丢弃历史
            rotateIfTooLarge(logFile)
        } catch (_: Exception) {
            // 静默失败，不影响主流程
        }
    }

    /**
     * 写入 info 文件相关的详细日志到 logs/audio_segment/ 目录。
     * 与 AudioSegmentAnalyzer 的 vadLog 互补。
     */
    @JvmStatic
    fun logInfoFile(msg: String) {
        try {
            val context = RadioApplication.instance
            val logDir = File(RadioApplication.getLogDir(context), "audio_segment")
            if (!logDir.exists()) logDir.mkdirs()

            val logFile = File(logDir, "audio_segment.log")
            val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            val versionTag = RadioApplication.appVersionTag()
            FileWriter(logFile, true).use { it.append("[$timestamp][$versionTag] [InfoFile] $msg\n") }

            // v3.2.122: 超限改为改名备份（与 precache.log 一致），不再截断丢弃历史
            rotateIfTooLarge(logFile)
        } catch (_: Exception) {}
    }
}