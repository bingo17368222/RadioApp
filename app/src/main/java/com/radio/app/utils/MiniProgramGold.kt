package com.radio.app.utils

import android.content.Context
import com.radio.app.RadioApplication
import com.radio.app.database.AudioFingerprint
import com.radio.app.database.RadioDatabaseHelper
import java.io.File
import java.io.RandomAccessFile

/**
 * v3.2.127: 完整小节目 → 金指纹。
 * 复用现有 audio_fingerprints 的 is_gold_standard 字段（本来就有"金标准/自动晋升"语义），
 * 不再加列：金=人工确认的完整小节目，is_gold_standard=1，note 前缀「小节目金指纹」便于筛选。
 * 重复标记由调用方按 episode+起止 先查重，避免同一区间重复入库。
 */
object MiniProgramGold {

    /** 读本地 PCM 的区间提指纹并入库；返回 Pair(指纹id, 写入后指纹库总条数)，PCM 缺失返回 null */
    fun add(context: Context, episodeId: String, startMs: Long, endMs: Long): Pair<Long, Int>? {
        if (endMs <= startMs) return null
        val pcm = File(RadioApplication.getPcmCacheDir(context), "${episodeId}_full.pcm")
        if (!pcm.exists() || pcm.length() <= 0) return null
        val bytes = try {
            RandomAccessFile(pcm, "r").use { raf ->
                val offset = startMs * 16 * 2 / 1000
                val len = ((endMs - startMs) * 16 * 2 / 1000).toInt()
                if (offset >= raf.length()) return null
                val n = minOf(len.toLong(), raf.length() - offset).toInt()
                ByteArray(n).also { raf.seek(offset); raf.readFully(it) }
            }
        } catch (e: Exception) {
            return null
        }
        val fp = try {
            ChromaprintExtractor.extractFingerprint(bytes)
        } catch (e: Exception) {
            null
        } ?: return null
        val db = RadioDatabaseHelper.getInstance(context)
        val before = db.countAudioFingerprints()
        val id = db.saveAudioFingerprint(
            AudioFingerprint(
                episodeId = episodeId,
                startMs = startMs,
                endMs = endMs,
                fingerprint = fp,
                durationMs = endMs - startMs,
                note = "小节目金指纹",
                isGoldStandard = true
            )
        )
        return Pair(id, before + 1)
    }
}
