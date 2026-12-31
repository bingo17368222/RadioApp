package com.radio.app.utils

/**
 * v3.2.126: 小节目时间格式与自动命名。
 * 统一格式 mm:ss.mmm（分:秒.毫秒）；解析容忍 hh:mm:ss.mmm、mm:ss 与纯毫秒数。
 */
object MiniProgramFormat {

    /** 1:02:03.456 / 02:03.456 —— 显示用，始终带毫秒 */
    fun formatMs(ms: Long): String {
        val v = if (ms < 0) 0L else ms
        val h = v / 3_600_000
        val m = (v % 3_600_000) / 60_000
        val s = (v % 60_000) / 1000
        val mmm = v % 1000
        return if (h > 0) String.format("%d:%02d:%02d.%03d", h, m, s, mmm)
        else String.format("%02d:%02d.%03d", m, s, mmm)
    }

    /** 02:03 —— 命名用，不带毫秒，避免名称过长 */
    fun formatShort(ms: Long): String {
        val v = if (ms < 0) 0L else ms
        val h = v / 3_600_000
        val m = (v % 3_600_000) / 60_000
        val s = (v % 60_000) / 1000
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%02d:%02d", m, s)
    }

    /** 解析：mm:ss.mmm / hh:mm:ss.mmm / mm:ss / 纯毫秒。失败返回 null */
    fun parseMs(text: String): Long? {
        val t = text.trim()
        if (t.isEmpty()) return null
        if (t.matches(Regex("\\d+"))) return t.toLongOrNull()
        val parts = t.split(":")
        if (parts.size !in 2..3) return null
        return try {
            var h = 0L; var m = 0L; var s = 0.0
            if (parts.size == 3) {
                h = parts[0].toLong(); m = parts[1].toLong(); s = parts[2].toDouble()
            } else {
                m = parts[0].toLong(); s = parts[1].toDouble()
            }
            if (m < 0 || s < 0 || s >= 60 || m >= 60) null
            else h * 3_600_000L + m * 60_000L + (s * 1000).toLong()
        } catch (e: Exception) {
            null
        }
    }

    fun anchorCn(anchor: String): String = when (anchor) {
        "start" -> "开头"
        "end" -> "结尾"
        else -> "完整"
    }

    /** 自动命名：栏目/节目名 + 类型 + 起止时间 */
    fun autoName(base: String, anchor: String, startMs: Long, endMs: Long?): String {
        val b = base.ifBlank { "小节目" }
        return when (anchor) {
            "start" -> "$b 开头 ${formatShort(startMs)}"
            "end" -> "$b 结尾 ${formatShort(endMs ?: startMs)}"
            else -> "$b ${formatShort(startMs)}-${formatShort(endMs ?: startMs)}"
        }
    }
}
