package com.radio.app.utils

import java.net.URL

/**
 * v3.2.132: 播放地址合法性校验。
 *
 * 背景：源站 2017-09 ~ 2018 年的 playUrl 返回的是畸形串——
 * http://vod.stream.hndt.com/["/20170915/xinwen_0000_0500_FRs5Fq8k.m4a"]
 * （一个字符串里塞了 JSON 数组原文，甚至两条用逗号拼在一起）。
 * 这类串直接送去请求必然失败，`substringAfterLast("/")` 还会提取出带引号方括号的怪文件名。
 *
 * 处理口径：含 `[` `]` `"` 空格 反斜杠 等一律视为非法 → 当作无音频处理，不发请求、不提取文件名。
 */
object PlayUrlSanity {

    /** 一律视为非法的字符（畸形 URL 的典型特征）。 */
    private val ILLEGAL_CHARS = charArrayOf(
        '[', ']', '"', '\'', ' ', '\t', '\n', '\r', '\\', '<', '>', '{', '}', '|', '^', '`'
    )

    /** 合法返回规范化后的地址，非法返回 null。 */
    fun sanitize(url: String?): String? {
        val s = url?.trim().orEmpty()
        if (s.isEmpty()) return null
        if (s.any { c -> ILLEGAL_CHARS.contains(c) }) return null
        val lower = s.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return null
        val host = try {
            URL(s).host
        } catch (_: Exception) {
            return null
        }
        if (host.isNullOrBlank()) return null
        return s
    }

    fun isValid(url: String?): Boolean = sanitize(url) != null

    /** 记录一次非法地址（交给调用方决定日志去处）。 */
    fun isMalformed(url: String?): Boolean {
        val s = url ?: return false
        if (s.isBlank()) return false
        return sanitize(s) == null
    }
}
