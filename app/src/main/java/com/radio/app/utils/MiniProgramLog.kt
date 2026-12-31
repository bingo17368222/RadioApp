package com.radio.app.utils

import android.content.Context
import com.radio.app.BuildConfig
import com.radio.app.RadioApplication
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * v3.2.127: 小节目专用日志 miniprogram.log。
 * 与 fingerprint_segment.log 同目录、同一轮转工具与阈值（FileLogUtils.MAX_ROTATE_BYTES），
 * 每行统一前缀 [MP] 便于 grep。事件：
 * open 打开界面 / edit 改起止或名称 / split 按手动时间切分 / extract 提取独立分段 /
 * save 写入小节目库 / gold 写金指纹 / rename 改名改时间 / delete 管理页删除。
 */
object MiniProgramLog {
    private const val PREFIX = "[MP]"
    private val tsFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    fun log(
        context: Context?,
        event: String,
        episodeId: String,
        mini: String,
        range: String,
        source: String,
        result: String
    ) {
        if (context == null) return
        try {
            val dir = File(RadioApplication.getLogDir(context), "fingerprint")
            if (!dir.exists()) dir.mkdirs()
            val f = File(dir, "miniprogram.log")
            FileLogUtils.rotateIfTooLarge(f)
            val line = "${tsFmt.format(Date())} [[v${BuildConfig.VERSION_NAME}]] $PREFIX " +
                "event=$event episode=$episodeId mini=${mini.ifBlank { "-" }} range=${range.ifBlank { "-" }} " +
                "src=$source result=$result"
            f.appendText("$line\n")
            android.util.Log.i("MiniProgramLog", line)
        } catch (_: Exception) {
        }
    }
}
