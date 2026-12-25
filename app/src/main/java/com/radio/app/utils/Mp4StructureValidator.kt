package com.radio.app.utils

import java.io.File
import java.io.RandomAccessFile

/**
 * v3.2.118: 本地 MP4 结构校验——整档下载写盘后、写缓存标记前必须先过这一关。
 *
 * 背景（12-25 实机归因）：源站 19:00–23:59 档（sijiache_*_1900_2359.mp4）尾部 8MB 内没有 moov，
 * 而 App 只按 Content-Length 校验字节数，于是把 140MB 的坏文件当成"整档缓存"写进
 * delay_play_cache（files + full_files），节目单显示「已缓存」，但该文件根本放不出来。
 *
 * 判定口径（纯结构，不做解码，不需要 Android 依赖）：
 * 1) 文件大小 > 1KB；
 * 2) 能在文件头 256KB 或文件尾 8MB 内定位到 moov，且 moov 盒子边界不越出文件；
 * 3) moov 内 mvhd 可解析，timescale>0 且 duration>0（能拿到时长）；
 * 4) moov 内至少一条音频轨（trak→mdia→hdlr 的 handler_type == "soun"），且该轨 mdhd duration>0。
 * 任一不满足即判坏，理由用于日志与坏文件记录。
 */
object Mp4StructureValidator {

    /** 文件头扫描窗口：覆盖 faststart（moov 在头）布局。 */
    private const val HEAD_SCAN = 256 * 1024

    /** 文件尾扫描窗口：源站 5 小时节目 moov 约 4.5MB，8MB 足够覆盖。 */
    private const val TAIL_SCAN = 8 * 1024 * 1024

    data class Result(
        val ok: Boolean,
        val reason: String,
        val durationMs: Long = 0L,
        val moovAtEnd: Boolean = false
    )

    fun validate(file: File): Result {
        if (!file.exists()) return Result(false, "文件不存在")
        val len = try {
            file.length()
        } catch (e: Exception) {
            return Result(false, "读取文件长度异常: ${e.message}")
        }
        if (len <= 1024) return Result(false, "文件过小(${len}B)")
        return try {
            val headLen = minOf(len, HEAD_SCAN.toLong()).toInt()
            val head = readRange(file, 0L, headLen)
            val tailStart = maxOf(0L, len - TAIL_SCAN)
            val tail = readRange(file, tailStart, (len - tailStart).toInt())
            validate(len, head, tail, tailStart)
        } catch (e: Exception) {
            Result(false, "读取文件异常: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /**
     * 纯函数版本，便于用网络采样的 head/tail 做正负样本验证。
     * @param length 文件总长
     * @param head   文件头若干字节（0 起）
     * @param tail   从 tailStart 起到文件尾的字节
     */
    fun validate(length: Long, head: ByteArray, tail: ByteArray, tailStart: Long): Result {
        if (length <= 1024) return Result(false, "文件过小(${length}B)")
        try {
            // 1) 定位 moov：先尾后头（正常整档 moov 在尾部）
            var moov: Pair<Long, ByteArray>? = null
            var atEnd = false
            val tailIdx = lastIndexOfBox(tail, "moov")
            if (tailIdx >= 0) {
                val size = u32be(tail, tailIdx - 4)
                val start = tailStart + tailIdx - 4
                if (size >= 8 && start + size <= length) {
                    moov = start to tail.copyOfRange(tailIdx - 4, tail.size)
                    atEnd = start + size == length
                }
            }
            if (moov == null) {
                val headIdx = lastIndexOfBox(head, "moov")
                if (headIdx >= 0) {
                    val size = u32be(head, headIdx - 4)
                    if (size >= 8 && size <= length) {
                        moov = 0L to head.copyOfRange(headIdx - 4, head.size)
                        atEnd = size == length
                    }
                }
            }
            val (moovStart, buf) = moov ?: return Result(false, "找不到 moov 盒（头 256KB / 尾 8MB 内均无）")

            // 2) mvhd：时长
            val mvhd = findChild(buf, 8, buf.size, "mvhd")
                ?: return Result(false, "moov 内找不到 mvhd")
            val v = buf[mvhd[0]].toInt() and 0xFF
            val timescale: Long
            val duration: Long
            if (v == 0) {
                if (mvhd[0] + 20 > mvhd[1]) return Result(false, "mvhd 长度不足")
                timescale = u32be(buf, mvhd[0] + 12)
                duration = u32be(buf, mvhd[0] + 16)
            } else {
                if (mvhd[0] + 32 > mvhd[1]) return Result(false, "mvhd 长度不足(v1)")
                timescale = u32be(buf, mvhd[0] + 20)
                duration = u64be(buf, mvhd[0] + 24)
            }
            if (timescale <= 0) return Result(false, "mvhd timescale 无效($timescale)")
            if (duration <= 0) return Result(false, "mvhd duration 无效($duration)")

            // 3) 至少一条可解析的音频轨
            var audioTracks = 0
            var p = 8
            while (p + 8 <= buf.size) {
                val sz = u32be(buf, p).toInt()
                if (sz < 8 || p + sz > buf.size) break
                if (boxType(buf, p) == "trak") {
                    val mdia = findChild(buf, p + 8, p + sz, "mdia")
                    if (mdia != null) {
                        val hdlr = findChild(buf, mdia[0], mdia[1], "hdlr")
                        val isSound = hdlr != null && hdlr[0] + 12 <= hdlr[1] &&
                            String(buf, hdlr[0] + 8, 4, Charsets.ISO_8859_1) == "soun"
                        if (isSound) {
                            val mdhd = findChild(buf, mdia[0], mdia[1], "mdhd")
                            val okDur = mdhd != null && run {
                                val mv = buf[mdhd[0]].toInt() and 0xFF
                                val d = if (mv == 0) {
                                    if (mdhd[0] + 20 <= mdhd[1]) u32be(buf, mdhd[0] + 16) else 0L
                                } else {
                                    if (mdhd[0] + 32 <= mdhd[1]) u64be(buf, mdhd[0] + 24) else 0L
                                }
                                d > 0
                            }
                            if (okDur) audioTracks++
                        }
                    }
                }
                p += sz
            }
            if (audioTracks <= 0) return Result(false, "moov 内没有可解析的音频轨")

            val durationMs = duration * 1000 / timescale
            return Result(true, "OK moov@${moovStart}${if (atEnd) "(尾部)" else ""}", durationMs, atEnd)
        } catch (e: Exception) {
            return Result(false, "解析异常: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun readRange(file: File, start: Long, len: Int): ByteArray {
        if (len <= 0) return ByteArray(0)
        val out = ByteArray(len)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            var off = 0
            while (off < len) {
                val r = raf.read(out, off, len - off)
                if (r <= 0) break
                off += r
            }
            if (off < len) return out.copyOf(off)
        }
        return out
    }

    /** 返回 'moov' 四字节的类型位置（盒子起点 = 返回值 - 4），找不到返回 -1。 */
    private fun lastIndexOfBox(b: ByteArray, type: String): Int {
        val t = type.toByteArray(Charsets.ISO_8859_1)
        if (b.size < 8 || t.size != 4) return -1
        var i = b.size - 4
        while (i >= 4) {
            if (b[i] == t[0] && b[i + 1] == t[1] && b[i + 2] == t[2] && b[i + 3] == t[3]) return i
            i--
        }
        return -1
    }

    private fun findChild(b: ByteArray, start: Int, end: Int, type: String): IntArray? {
        var p = start
        while (p + 8 <= end) {
            val sz = u32be(b, p).toInt()
            if (sz < 8 || p + sz > end) return null
            if (boxType(b, p) == type) return intArrayOf(p + 8, p + sz)
            p += sz
        }
        return null
    }

    private fun u32be(b: ByteArray, o: Int): Long =
        ((b[o].toLong() and 0xFF) shl 24) or ((b[o + 1].toLong() and 0xFF) shl 16) or
            ((b[o + 2].toLong() and 0xFF) shl 8) or (b[o + 3].toLong() and 0xFF)

    private fun u64be(b: ByteArray, o: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (b[o + i].toLong() and 0xFF)
        return v
    }

    private fun boxType(b: ByteArray, o: Int): String = String(b, o + 4, 4, Charsets.ISO_8859_1)
}
