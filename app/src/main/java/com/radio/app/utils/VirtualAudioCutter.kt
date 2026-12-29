package com.radio.app.utils

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.File
import java.nio.ByteBuffer

/**
 * v3.2.124: 本地整档切片/拼接器（虚拟节目单专用）。
 *
 * 只做"已缓存源档文件 → 虚拟节目独立文件"的本地处理：
 *  - 用 MediaExtractor 按样本边界定位（seekTo PREVIOUS_SYNC 后跳过 < 起点 的样本）；
 *  - 用 MediaMuxer 重新封装，跨两个源档时把两段样本写进同一条音轨；
 *  - 不手搓 moov，也不走网络按区间取。
 *
 * 切点精度：音频 AAC 帧约 23ms，落点取"起点之后的第一个样本"，误差 <= 1 帧。
 */
object VirtualAudioCutter {

    private const val TAG = "VirtualAudioCutter"

    /** 单个源档上的切片：[offsetMs, offsetMs+durationMs)。 */
    data class Segment(val file: File, val offsetMs: Long, val durationMs: Long)

    /** 音频帧兜底时长（AAC 1024/44100≈23.2ms），用于段间 PTS 衔接。 */
    private const val FRAME_US = 23_220L

    /**
     * 执行切片/拼接。
     * @return null 表示成功；否则返回失败原因（调用方据此标「缓存异常」并允许流式回退）。
     */
    fun cut(segments: List<Segment>, outputFile: File): String? {
        if (segments.isEmpty()) return "无可切片段"
        try {
            outputFile.parentFile?.mkdirs()
            if (outputFile.exists()) outputFile.delete()
        } catch (e: Exception) {
            return "准备输出文件失败: ${e.message}"
        }
        var muxer: MediaMuxer? = null
        var trackIndex = -1
        var started = false
        var baseUs = 0L
        var wroteSamples = 0L
        var firstFormat: MediaFormat? = null
        try {
            for ((idx, seg) in segments.withIndex()) {
                if (!seg.file.exists() || seg.file.length() <= 1024) {
                    return "源档不存在或过小: ${seg.file.name}"
                }
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(seg.file.absolutePath)
                    var track = -1
                    var format: MediaFormat? = null
                    for (t in 0 until extractor.trackCount) {
                        val f = extractor.getTrackFormat(t)
                        val mime = if (f.containsKey(MediaFormat.KEY_MIME)) f.getString(MediaFormat.KEY_MIME) else null
                        if (mime != null && mime.startsWith("audio/")) {
                            track = t
                            format = f
                            break
                        }
                    }
                    if (track < 0 || format == null) return "源档无音频轨: ${seg.file.name}"
                    extractor.selectTrack(track)
                    if (muxer == null) {
                        firstFormat = format
                        val created = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                        muxer = created
                        trackIndex = created.addTrack(format)
                        created.start()
                        started = true
                    } else {
                        val mismatch = formatMismatch(firstFormat, format)
                        if (mismatch != null) return "源档音频格式不一致($mismatch): ${seg.file.name}"
                    }
                    val activeMuxer = muxer ?: return "封装器未初始化"
                    val seekUs = seg.offsetMs.coerceAtLeast(0L) * 1000L
                    val endUs = seekUs + seg.durationMs.coerceAtLeast(0L) * 1000L
                    extractor.seekTo(seekUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    val buffer = ByteBuffer.allocateDirect(512 * 1024)
                    val info = MediaCodec.BufferInfo()
                    var firstSampleUs = -1L
                    var lastSampleUs = -1L
                    while (true) {
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) break
                        val ptsUs = extractor.sampleTime
                        if (ptsUs < seekUs) {
                            extractor.advance()
                            continue
                        }
                        if (ptsUs >= endUs) break
                        if (firstSampleUs < 0) firstSampleUs = ptsUs
                        info.offset = 0
                        info.size = size
                        info.presentationTimeUs = baseUs + (ptsUs - firstSampleUs)
                        info.flags = extractor.sampleFlags
                        activeMuxer.writeSampleData(trackIndex, buffer, info)
                        wroteSamples++
                        lastSampleUs = ptsUs
                        extractor.advance()
                    }
                    if (firstSampleUs < 0) {
                        Log.w(TAG, "cut: 段$idx 无样本 file=${seg.file.name} offset=${seg.offsetMs}ms")
                        return "源档区间内无音频样本: ${seg.file.name}@${seg.offsetMs}ms"
                    }
                    baseUs += (lastSampleUs - firstSampleUs) + FRAME_US
                } finally {
                    try {
                        extractor.release()
                    } catch (_: Exception) {
                    }
                }
            }
            if (muxer == null || wroteSamples == 0L) return "未写入任何音频样本"
            val mx = muxer ?: return "未写入任何音频样本"
            mx.stop()
            started = false
            mx.release()
            muxer = null
            if (!outputFile.exists() || outputFile.length() <= 1024) return "输出文件过小"
            Log.i(TAG, "cut: ok segments=${segments.size} samples=$wroteSamples bytes=${outputFile.length()} out=${outputFile.name}")
            return null
        } catch (e: Exception) {
            Log.e(TAG, "cut failed: ${e.message}", e)
            return "本地切/拼异常: ${e.javaClass.simpleName}: ${e.message}"
        } finally {
            val m = muxer
            if (m != null) {
                try {
                    if (started) m.stop()
                } catch (_: Exception) {
                }
                try {
                    m.release()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun formatMismatch(a: MediaFormat?, b: MediaFormat): String? {
        if (a == null) return null
        val mimeA = if (a.containsKey(MediaFormat.KEY_MIME)) a.getString(MediaFormat.KEY_MIME) else null
        val mimeB = if (b.containsKey(MediaFormat.KEY_MIME)) b.getString(MediaFormat.KEY_MIME) else null
        if (mimeA != mimeB) return "mime $mimeA/$mimeB"
        val rateA = if (a.containsKey(MediaFormat.KEY_SAMPLE_RATE)) a.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 0
        val rateB = if (b.containsKey(MediaFormat.KEY_SAMPLE_RATE)) b.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 0
        if (rateA != rateB) return "sampleRate $rateA/$rateB"
        val chA = if (a.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) a.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 0
        val chB = if (b.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) b.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 0
        if (chA != chB) return "channels $chA/$chB"
        return null
    }
}
