package com.radio.app.utils

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.ResultReceiver
import android.util.Log
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import com.radio.app.BuildConfig
import com.radio.app.database.AudioFingerprint
import com.radio.app.database.FingerprintGroupInfo
import com.radio.app.database.FingerprintGroupMember
import com.radio.app.database.RadioDatabaseHelper
import com.radio.app.models.AppSettings
import com.radio.app.models.VoiceSegment
import com.radio.app.services.YamnetService
import com.radio.app.utils.ChromaprintExtractor
import com.radio.app.utils.PcmSegmentExtractor
import org.tensorflow.lite.Interpreter
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * v2.4.91: Shared segment generation utility.
 * Used by both RadioPlaybackService (pre-segmentation) and PlayerActivity (on-demand).
 *
 * Two modes:
 * 1. Fixed 15-minute segments (before subtitles are generated)
 * 2. Keyword-based "就AI听" segments (after subtitles are complete)
 */
object SegmentGenerator {
    private const val TAG = "SegmentGenerator"

    // v2.4.185: Track episodes currently being pre-segmented so that slow patrols or rapid
    // re-triggers do not start a second analysis while the first one is still running.
    // Without this, the shared segment notification flips between two progress values.
    private val segmentingEpisodes = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    // v3.1.50: 全局三层分段标志。generateJiuAiTingSegments 开始前设为 true，结束后设为 false。
    // SegmentNotificationHelper.startSession 检查此标志，防止并发分段导致通知栏循环。
    // 外部调用方（如 patrolSubtitleGeneration）也应先检查此标志。
    // v3.1.219-fix: 改为 AtomicBoolean 以原子化"检查-置位"，消除 check-then-set 竞态窗口。
    // 根因：v3.1.218 中 isThreeLayerSegmenting 是普通 volatile，两个并发请求在检查当初都读到 false，
    // 双双通过守卫，随后并发向同一个 :yamnet 进程发送 TFLite 推理批次，导致 SIGSEGV 风暴、
    // 45~60秒超时、逐区间重试堆积，以及旧任务 endSession() 误取消新任务的进度通知。
    @Volatile
    var isThreeLayerSegmenting: Boolean = false
        private set

    // v3.1.219-fix: 三层分段的原子互斥锁。compareAndSet(false→true) 一次性完成"检查+占用"，
    // 从根上杜绝两个 generateJiuAiTingSegments 并发进入。afterRun 必须成对释放。
    private val threeLayerSegmentLock = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * v3.1.219-fix: 原子获取全局三层分段锁。成功返回 true 且本任务持有锁，
     * 必须调用 [releaseThreeLayerSegmentLock] 释放；失败返回 false，调用方应直接返回。
     * 替代非原子的 if(isThreeLayerSegmenting){...} isThreeLayerSegmenting=true 检查。
     */
    private fun acquireThreeLayerSegmentLock(): Boolean {
        if (threeLayerSegmentLock.compareAndSet(false, true)) {
            isThreeLayerSegmenting = true
            return true
        }
        Log.w(TAG, "generateJiuAiTingSegments: 全局三层分段锁被占用，拒绝并发请求")
        return false
    }

    /**
     * v3.1.219-fix: 原子释放全局三层分段锁。仅由持有锁的任务调用（finally 中）。
     */
    private fun releaseThreeLayerSegmentLock() {
        threeLayerSegmentLock.set(false)
        isThreeLayerSegmenting = false
    }

    // v3.1.214-fix: 节目分段处理尝试时间戳缓存，防止巡逻在节目间切换时重复触发分段。
    // 键 = episodeId，值 = 最近一次 generateJiuAiTingSegments 开始的时间戳。
    // 分段完成后通过 removeProcessingAttempt() 立即清除，允许巡逻在同一会话中重试。
    // 进程重启后此缓存清空，不受影响。
    private val processingAttemptTimestamps = ConcurrentHashMap<String, Long>()

    // v3.1.214-fix: 分段尝试冷却时间（毫秒）。在此时间内对于同一节目的重复请求将被跳过。
    // 仅在分段未正常完成（崩溃/超时）且 processingAttemptTimestamps 未被清理时生效。
    // 正常情况下分段完成后会立即清除尝试标记，冷却机制不会触发。
    private const val PROCESSING_ATTEMPT_COOLDOWN_MS = 30 * 60 * 1000L // 30分钟

    // Default keywords for content-based classification (就AI听 scheme)
    private val DEFAULT_DRY_KEYWORDS = listOf(
        "新闻", "资讯", "报道", "访谈", "评论", "分析", "数据", "调查",
        "采访", "记者", "专家", "研究", "政策", "经济", "社会", "科技", "教育", "健康",
        "事故", "事件", "天气", "路况", "交通", "市场", "价格"
    )
    private val DEFAULT_WATER_KEYWORDS = listOf(
        "广告", "音乐", "歌曲", "休息", "片头", "片尾", "赞助",
        "微信", "公众号", "下载", "关注", "扫码", "二维码", "推广",
        "欢迎收听", "感谢收听", "这里是", "您正在收听", "广播电台",
        "接下来", "稍后", "马上回来", "不要走开",
        "早安", "晚安", "再见", "拜拜",
        "片花", "预告", "下周", "明天同一时间"
    )

    // v3.0.2: 音频指纹二次判定参数
    private const val FINGERPRINT_MATCH_THRESHOLD = 0.75f
    private const val MIN_SEGMENT_MS_FOR_FINGERPRINT = 3000L

    // v3.2.4-fix: 干货段最大长度限制，防止YAMNet失败后VAD回退段连续合并为1个巨段
    // 根因：YAMNet频繁SIGSEGV崩溃导致大批区间无推理结果，VAD回退将失败区间全标记为干货，
    // mergeAdjacentSegments/postProcessSegments合并干货段无上限 → 全部连成1个段
    // 30分钟是合理上限——正常干货段（主持人讲话/访谈）不会超过30分钟
    private const val MAX_DRY_SEGMENT_LENGTH_MS = 1_800_000L // 30分钟（绝对兜底，VAD回退长块）

    // v3.1.255-fix: 连续干段"合并上限"收紧（6分钟），取代合并链路中一概用 30 分钟的宽松限制。
    // 用户反馈：三层分段把"小节后半段+片花+主持人讲话+片花+小节前半段"合并成一个十几分钟
    // 的干货巨段，主持人讲话被并进大段中间、无法单独成段。根因是 mergeAdjacentSegments / 
    // mergeConsecutiveSameTypeSegments 对干段合并只设 30 分钟上限，片花与讲话均 hasVoice=true，
    // 于是被无脑连成超长干段。收紧后达到该长度即停止吸附、保留既有边界，
    // 使主持人讲话/小节交界处能保留为独立干段；MAX_DRY_SEGMENT_LENGTH_MS(30分钟)仍作绝对兜底。
    private const val DRY_MERGE_CAP_MS = 600_000L // 10分钟（连续干段合并上限，v3.2.47 由6分钟放宽——6分钟导致相邻干货无法归并、UI显示连续干货段）

    // v3.1.239-fix: 类级水段最大长度上限（供 mergeConsecutiveSameTypeSegments 最终归并使用）。
    // 与 mergeSilenceToAdjacentWater / mergeAdjacentSegments 内的局部 5 分钟上限保持一致。
    // v3.2.50-fix: 5分钟→10分钟。根因（用户报"仍然存在连续水分分段不合并"）：
    // 两个相邻水段（如 200s+150s）合并后 350s ≥ 300s 上限即被拒绝合并，
    // 而每个水段自身又都低于上限，结果两段永久并排残留（与干段 6 分钟拒绝是同一机制的水版）。
    // 放宽到 10 分钟与干段 DRY_MERGE_CAP_MS 对齐，覆盖绝大多数真实广告/歌曲块的归并需求。
    private const val MAX_WATER_SEGMENT_LENGTH_MS = 600_000L // 10分钟

    // v3.2.2: 三层架构参数
    // 第一层指纹快筛阈值（正式库匹配）
    private const val LAYER1_FAST_SCREEN_THRESHOLD = 0.70f
    // v3.1.252-fix: 窗口命中后精修边界时，允许向指纹真实覆盖区外扩展的余量。
    // 吸收 chromaprint 帧边界与音频对齐的微小抖动，避免精修过紧把真实水货切碎；
    // 但严格控制（1.5s），保证指纹边缘的独特讲话落在余量之外、不被连坐为水货。
    private const val HIT_ALIGN_SLACK_MS = 1500L
    // 第三层指纹漏判召回阈值（金标准匹配）
    private const val LAYER3_RECALL_THRESHOLD = 0.82f
    // v3.1.251: 自动晋升长指纹"整段口径复核"阈值，与观察池判定口径(0.82)保持一致
    private const val AUTO_FP_RECONFIRM_THRESHOLD = 0.82f
    // v3.2.10-fix: 长指纹全局对齐预扫参数。
    // 根因：晋升前观察池用"整段vs整段+1帧粒度全滑动"(compareFingerprints,阈值0.82)命中85%后晋升；
    // 晋升后原"宽松预筛+整段复核"的复核步长是 stepFrames(≈5秒/40~50帧)粗采样，而音频对齐位置是任意的，
    // 粗采样永远无法帧级对齐 → 自动晋升指纹晋升后从不匹配。
    // 修复：窗口循环外对每个长指纹候选做一次"粗扫(step=4帧)→精扫(±4帧,1帧粒度)"整段对齐，
    // 命中 AUTO_FP_RECONFIRM_THRESHOLD(0.82) 即把指纹覆盖区间直接标记为匹配。
    // 粗扫阈值0.58：随机数据整段等长raw相似度最高约0.51~0.55（tl=1800时σ≈0.002），不会误报；
    // 真实对齐位置±2帧内 chromaprint 帧强相关，raw通常≥0.65，稳定命中粗扫门槛。
    private const val LONG_FP_ALIGN_COARSE_STEP = 4          // 粗扫步长（帧）
    private const val LONG_FP_ALIGN_COARSE_THRESHOLD = 0.58f // 粗扫阈值（raw相似度）
    private const val LONG_FP_ALIGN_FINE_RADIUS = 4          // 精扫半径（帧，1帧粒度）
    // v3.2.11-fix: 多尺度中段裁剪探测参数。
    // 根因：自动晋升指纹晋升时直接复制观察池整段指纹（start_ms=0/end_ms=duration_ms），
    // 该整段包含大量边界污染帧（片头/片尾台呼、音效、静音等非核心内容，占比可达 r≈0.6~0.7）。
    // 晋升前观察池口径用"minLen滑动+0.3长度惩罚"(compareFingerprints)只比较较短一方，
    // 边界污染占比被滑动窗口稀释，命中0.82；晋升后预扫用"全长等长"对比（compareSliceRaw），
    // 边界污染帧逐帧计入误差，raw被稀释到0.82以下 → 晋升后从不匹配。
    // （决定性实验 repro_decisive.py：r=0.6~0.7 时池口径0.83命中、预扫0.77~0.81未命中、
    //   中段裁剪探测0.88~0.93可恢复命中，与生产日志观察池命中82~86%区间完全对应。）
    // 修复：全长对齐未达阈值时，对指纹中段做 90%/80%/70% 多尺度裁剪，
    // 裁剪掉首尾污染帧后仅对比核心内容，在"全长最佳对齐位置+裁剪起始偏移"附近精扫恢复命中。
    // v3.2.32-fix: 裁剪档位增加到 60%/50%。
    // 根因（用户三报"晋升后从不匹配"的残余机制）：观察池用 compareFingerprints 的 minLen 全滑动，
    // 只比较较短一方（=真实核心内容），完全忽略边界污染；晋升后预扫对"全长等长"对比，
    // 污染帧逐帧计入误差，原 90/80/70% 裁剪最多只能隔离 ~30% 的边界污染。
    // 对边界污染占比 >30%（核心只占中段 50%~60%）的晋升指纹，观察池能命中（核心对核心）而预扫永远无法匹配。
    // 增加 60%/50% 档位后，中段裁剪可隔离高达 50% 的边界污染，补齐"观察池命中口径"与
    // "晋升后预扫口径"的覆盖差（决定性实验：随机数据等长 raw 最高约 0.55，50% 裁剪命中 0.82 不会误报）。
    private const val CROP_PROBE_FINE_RADIUS = 8             // 裁剪探测精扫半径（帧），覆盖相位抖动
    private val CROP_PROBE_SCALES = floatArrayOf(0.9f, 0.8f, 0.7f, 0.6f, 0.5f) // 中段保留比例（100%已由全长对比覆盖）
    // v3.1.265-fix: 观察池"命中+1"阈值=0.82。
    // 原内外两道门都误用了 POOL_DUPLICATE_THRESHOLD(0.92)，而同一水段在跨节目/跨设备的指纹提取
    // 仅 82%~91% 相似，导致：
    //  1) 外层"是否重复"门禁(0.92)：82~91% 的跨节目重复全被判为"新水段"，每次各自新建候选
    //     → 观察池无限膨胀(152→157)、hit_count 卡在1、永不晋升；
    //  2) 内层"命中+1"(0.92)：即便进了门配到候选也 +1 不了。
    // 命中+1 降到 0.82，与"进池召回(0.82)/整段复核(0.82)"识别口径一致。
    // v3.2.37-fix: "正式库判重"恢复 0.92（POOL_DUPLICATE_THRESHOLD）。
    // 根因（用户反馈：很久没有生成新的候选指纹）：v3.1.265 把"是否重复"门禁也降到 0.82，
    // 而候选进池门禁是"与金标准相似度≥0.82"——任何达到进池门槛的片段必然与金标准>0.82，
    // 被 isDuplicateFingerprint(0.82) 判为重复 → 观察池永不新增候选（日志恒定7个候选、无"新候选入库"）。
    // 修复：观察池内判重(0.82)只负责"命中已有候选+1"；与正式库(金标准+自动晋升)的重复判定恢复 0.92，
    // 仅"几乎完全相同"才视为已被正式库覆盖跳过，其余达到进池门槛的片段正常入库。
    private const val POOL_HIT_THRESHOLD = 0.82f
    // v3.2.37-fix: 正式库重复判定阈值（新候选 vs 金标准/自动晋升）。几乎完全相同才判重跳过。
    private const val POOL_DUPLICATE_THRESHOLD = 0.92f
    // 观察池候选最小/最大时长
    private const val POOL_MIN_DURATION_MS = 15_000L   // 15秒
    private const val POOL_MAX_DURATION_MS = 600_000L  // 600秒
    // 观察池晋升默认阈值（跨节目出现次数）
    private const val POOL_PROMOTION_THRESHOLD_DEFAULT = 3
    // 指纹hash取前N字符作为快速索引
    private const val FINGERPRINT_HASH_PREFIX_LEN = 64
    // v3.1.131: 移除SILENCE_RMS_THRESHOLD和PCM_BYTES_PER_MS（第1层改用全量指纹提取，不再需要PCM切片）

    // v3.2.18-fix: 记录最近一次第一层指纹匹配的"指纹水货"区间（合并重叠后的精确覆盖范围）。
    // 用途1：抢救线（VAD锚点抢救/PCM短讲话扫描抢救）对落在该区间内的锚点不抢救——指纹区间是
    // 金标准库匹配确认的台标/片头/广告/音乐区，其内部口播属于音乐内容，不应被切碎成干段。
    // 用途2：最终合并后，cutByFingerprintWaterRanges 用该区间把大干段内部的片头/歌曲强制切出，
    // 解决"带音乐的片头(如42:10~42:24)被吞入大段主持人讲话"（边界宽松判据只扫段边45s、中部需>=25s）。
    // generateJiuAiTingSegments 受全局三层分段锁保护，单并发，字段无需额外同步。
    @Volatile
    private var lastLayer1WaterRanges: List<Pair<Long, Long>> = emptyList()

    // v3.2.111: 最近一次第一层实测的 HEAD（文件时间 − 播放器时间，逐文件量）。
    // 边界精修与标注特征都要把播放器时间换算到 PCM 文件时间，必须用同一份实测值，
    // 禁止任何"固定偏移"。generateJiuAiTingSegments 受全局锁保护，单并发，无需额外同步。
    @Volatile
    private var lastHeadOffsetMs: Long = 0L

    // v3.1.12: 指纹审核日志同时写入文件（logcat + 持久日志文件）
    // v3.1.175-fix: 每一行加上版本标志，避免版本混淆
    private fun writeFingerprintLog(context: Context, message: String) {
        try {
            val logDir = java.io.File(com.radio.app.RadioApplication.getLogDir(context), "fingerprint")
            if (!logDir.exists()) logDir.mkdirs()
            val logFile = java.io.File(logDir, "fingerprint_segment.log")
            val ts = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
            val versionTag = com.radio.app.RadioApplication.appVersionTag()
            java.io.FileWriter(logFile, true).use { it.append("[$ts] [$versionTag] $message\n") }
            com.radio.app.utils.FileLogUtils.rotateIfTooLarge(logFile)
        } catch (e: Exception) {
            Log.e(TAG, "writeFingerprintLog failed: ${e.message}")
        }
    }

    // v3.2.70: 毫秒→"mm:ss"（如 01:58）——分段日志命中记录用此格式写时间轴，
    // 用户重新分段后可直接按 1:58 这样的时间点搜索指纹命中记录。
    private fun fmtLogMmSs(ms: Long): String {
        val s = (ms / 1000).toInt().coerceAtLeast(0)
        return "%02d:%02d".format(s / 60, s % 60)
    }

    // v3.1.98: 耗时格式化：将毫秒转为"X分Y秒Z毫秒"格式
    private fun formatDuration(ms: Long): String {
        if (ms <= 0) return "0秒"
        val minutes = ms / 60000
        val seconds = (ms % 60000) / 1000
        val millis = ms % 1000
        return buildString {
            if (minutes > 0) append("${minutes}分")
            if (seconds > 0 || minutes > 0) append("${seconds}秒")
            append("${millis}毫秒")
        }
    }

    /**
     * v3.1.46: 从音频URL解析节目时长（毫秒）。
     * 解析URL中的时间范围（如 0700_0900），计算时长。
     * 用于durationMs无效时的兜底。
     * v3.1.270-fix: 改为public，供RadioPlaybackService统一时长解析使用。
     */
    fun getDurationFromAudioUrl(audioUrl: String?): Long {
        if (audioUrl.isNullOrBlank()) return 0L
        try {
            val path = audioUrl.substringAfterLast("/").substringBefore("?")
            val regex = Regex("(\\d{2})(\\d{2})_(\\d{2})(\\d{2})")
            var bestMatch = 0L
            var bestPos = -1
            var searchPos = 0
            while (searchPos < path.length) {
                val match = regex.find(path, searchPos) ?: break
                searchPos = match.range.first + 1
                val (_, sh, sm, eh, em) = match.groupValues
                try {
                    val startH = sh.toInt(); val startM = sm.toInt()
                    val endH = eh.toInt(); val endM = em.toInt()
                    if (startH in 0..23 && startM in 0..59 && endH in 0..23 && endM in 0..59) {
                        var start = startH * 3600000L + startM * 60000L
                        var end = endH * 3600000L + endM * 60000L
                        if (end < start) end += 24 * 3600000L
                        val duration = end - start
                        if (duration in 600_000L..43_200_000L) {
                            if (match.range.first > bestPos) {
                                bestPos = match.range.first
                                bestMatch = duration
                            }
                        }
                    }
                } catch (_: Exception) {}
            }
            return bestMatch
        } catch (_: Exception) { return 0L }
    }

    /**
     * Generate fixed 15-minute segments for an episode.
     * Used before subtitles are available as placeholder segments.
     * All segments default to 干货 (hasVoice = true).
     */
    fun generateFixedSegments(durationMs: Long, segmentDurationMs: Long = 15 * 60 * 1000L): List<VoiceSegment> {
        if (durationMs <= 0) return emptyList()
        val segments = mutableListOf<VoiceSegment>()
        var start = 0L
        while (start < durationMs) {
            val end = minOf(start + segmentDurationMs, durationMs)
            val seg = VoiceSegment().apply {
                this.start = start
                this.end = end
                this.hasVoice = true
                this.label = "干货"
                this.isSimulated = true
            }
            segments.add(seg)
            start = end
        }
        Log.i(TAG, "generateFixedSegments: ${segments.size} segments for duration=${durationMs}ms")
        return segments
    }

    /**
     * Generate keyword-based segments from transcripts (就AI听 scheme).
     * Groups transcripts into 3-minute segments, classifies each, then merges adjacent same-type.
     */
    fun generateKeywordSegments(
        context: Context,
        episodeId: String,
        durationMs: Long
    ): List<VoiceSegment> {
        try {
            val dbHelper = RadioDatabaseHelper.getInstance(context)
            val transcripts = dbHelper.getTranscripts(episodeId)
            if (transcripts.size < 3) return emptyList()

            val settings = AppSettings.getInstance(context)
            val dryKeywords = (DEFAULT_DRY_KEYWORDS + settings.getDryKeywords()).distinct()
            val waterKeywords = (DEFAULT_WATER_KEYWORDS + settings.getWaterKeywords()).distinct()

            val segmentDurationMs = 3 * 60 * 1000L
            val segments = mutableListOf<VoiceSegment>()
            var currentSegStart = 0L
            var currentSegEnd = segmentDurationMs
            var currentTexts = mutableListOf<String>()

            for (t in transcripts) {
                while (t.segmentStart >= currentSegEnd && currentTexts.isNotEmpty()) {
                    val combinedText = currentTexts.joinToString("")
                    val isDry = classifySegment(combinedText, dryKeywords, waterKeywords, segmentDurationMs, settings)
                    segments.add(VoiceSegment().apply {
                        this.start = currentSegStart
                        this.end = currentSegEnd
                        this.hasVoice = isDry
                        this.label = if (isDry) "干货" else "水货"
                        this.isSimulated = false
                    })
                    currentSegStart = currentSegEnd
                    currentSegEnd = currentSegStart + segmentDurationMs
                    currentTexts = mutableListOf()
                }
                currentTexts.add(t.text ?: "")
            }
            if (currentTexts.isNotEmpty()) {
                val combinedText = currentTexts.joinToString("")
                val isDry = classifySegment(combinedText, dryKeywords, waterKeywords, segmentDurationMs, settings)
                segments.add(VoiceSegment().apply {
                    this.start = currentSegStart
                    this.end = durationMs
                    this.hasVoice = isDry
                    this.label = if (isDry) "干货" else "水货"
                    this.isSimulated = false
                })
            }

            // Merge consecutive segments of the same type
            var merged = mergeAdjacentSegments(segments)

            // v3.0.2: 就AI听方案升级为基于音频指纹的二次判定。
            // 对 keyword 初判后的干货片段，提取音频指纹并与已保存的水分指纹比对；
            // 若匹配则改为水货，最后再次合并相邻水货。
            val waterFingerprints = try { dbHelper.getAllAudioFingerprints() } catch (_: Exception) { emptyList() }
            if (waterFingerprints.isNotEmpty() && ChromaprintExtractor.ensureLibraryLoaded(context)) {
                val fingerprintChecked = applyAudioFingerprintSecondaryCheck(
                    context, episodeId, merged, waterFingerprints
                )
                merged = mergeAdjacentSegments(fingerprintChecked)
                val flippedCount = merged.count { !it.hasVoice } - segments.count { !it.hasVoice }
                if (flippedCount > 0) {
                    val fpMsg = "关键词方案指纹审核: 在${merged.size}个片段中，发现${flippedCount}个干货片段匹配水分指纹，已转为水货"
                    Log.i(TAG, fpMsg)
                    writeFingerprintLog(context, fpMsg)
                } else {
                    val fpMsg = "关键词方案指纹审核: 所有干货片段均未匹配水分指纹，保持原分类"
                    Log.i(TAG, fpMsg)
                    writeFingerprintLog(context, fpMsg)
                }
            } else {
                val fpMsg = "关键词方案指纹审核: 跳过（水分指纹库为空或指纹引擎未就绪）"
                Log.i(TAG, fpMsg)
                writeFingerprintLog(context, fpMsg)
            }

            Log.i(TAG, "generateKeywordSegments: ${merged.size} segments (merged from ${segments.size}) for episode=$episodeId")
            return merged
        } catch (e: Exception) {
            Log.e(TAG, "generateKeywordSegments failed: ${e.message}")
            return emptyList()
        }
    }

    private fun classifySegment(
        text: String,
        dryKeywords: List<String>,
        waterKeywords: List<String>,
        segmentDurationMs: Long,
        settings: AppSettings
    ): Boolean {
        // Check water combinations first
        try {
            val combinations = settings.getWaterCombinations()
            val trimmedText = text.trim()
            for ((start, end) in combinations) {
                if (start.isNotBlank() && end.isNotBlank() &&
                    trimmedText.startsWith(start) && trimmedText.endsWith(end)) {
                    return false
                }
            }
        } catch (_: Exception) {}

        val textLower = text.lowercase()
        var dryScore = 0
        var waterScore = 0
        for (kw in dryKeywords) {
            if (textLower.contains(kw.lowercase())) dryScore++
        }
        for (kw in waterKeywords) {
            if (textLower.contains(kw.lowercase())) waterScore++
        }

        val segmentMinutes = segmentDurationMs / 60000.0
        val charsPerMin = if (segmentMinutes > 0) text.length / segmentMinutes else 0.0

        if (text.length < 30) return false
        if (charsPerMin < 20) return false
        if (waterScore > 0 && dryScore <= waterScore) return false
        if (dryScore == 0 && waterScore == 0) {
            return charsPerMin > 50
        }
        return dryScore > waterScore
    }

    /**
     * v3.0.2: 合并相邻同类型分段。
     * v3.1.27: 分段合并条件改为 isWaterLabel 分类 + hasVoice 双层判断。
     * "待处理"与"指纹水货"/"水货"不合并，即使 hasVoice 相同。
     */
    /**
     * v3.1.44: 验证完整PCM时长是否与节目时长匹配（5%容差）。
     * 读取 .info 文件，检查 pcmDurationMs 是否与 expectedDurationMs 相差不超过5%。
     * @return true 如果时长匹配，false 如果缺少5%以上需要重新生成
     */
    // v3.2.6-fix: 增大PCM时长容差，大文件（>30MB）容差提高到15%
    // 根因："旅行大玩家"等长节目（164MB）的info文件中记录的pcmDurationMs与expectedDurationMs
    // 可能因生成过程中采样率波动、帧对齐误差等出现>5%偏差，导致每次都被判定为"时长不足"而重新PCM生成，
    // 重新生成后又重新执行三层分段，结果仍然是1个分段。
    // 大文件使用更宽松的容差，小文件用10%容差（原5%对边缘情况过于严格）。
    // v3.2.6-fix2: info文件不存在时根据文件大小估算时长，大于expectedDurationMs的85%即视为有效。
    private fun validatePcmDuration(pcmFile: File, infoFile: File, expectedDurationMs: Long): Boolean {
        if (!pcmFile.exists() || pcmFile.length() <= 16000) return false
        // v3.2.6-fix2: info文件不存在时，根据文件大小估算时长（16kHz单声道16bitPCM）
        if (!infoFile.exists()) {
            val estimatedMs = pcmFile.length() * 1000L / (16000L * 2L)
            val ratio = estimatedMs.toDouble() / expectedDurationMs.toDouble()
            if (ratio >= 0.85) {
                Log.i(TAG, "validatePcmDuration: ${infoFile.name} 不存在，根据文件大小估算PCM时长=$estimatedMs, 期望=$expectedDurationMs (ratio=${"%.3f".format(ratio)})，在85%容差内，视为有效")
                return true
            }
            Log.w(TAG, "validatePcmDuration: ${infoFile.name} 不存在，估算时长=$estimatedMs, 期望=$expectedDurationMs (ratio=${"%.3f".format(ratio)}) < 85%，需要重新生成")
            return false
        }
        try {
            val text = infoFile.readText()
            fun longOf(name: String): Long = Regex("$name=(\\d+)").find(text)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            fun intOf(name: String): Int = Regex("$name=(\\d+)").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val version = intOf("version")
            val pcmDurationMs = longOf("pcmDurationMs")

            if (version <= 0 || pcmDurationMs <= 0) {
                Log.w(TAG, "validatePcmDuration: info文件无效 version=$version pcmDurationMs=$pcmDurationMs")
                return false
            }

            // 大文件（>30MB）使用15%容差，小文件使用10%容差
            val isLargeFile = pcmFile.length() > 30L * 1024 * 1024
            val tolerance = if (isLargeFile) 0.15 else 0.10
            val missingRatio = 1.0 - pcmDurationMs.toDouble() / expectedDurationMs
            if (missingRatio > tolerance) {
                Log.w(TAG, "validatePcmDuration: PCM时长不足 - pcm=${pcmDurationMs}ms, expected=${expectedDurationMs}ms, 缺少${String.format(java.util.Locale.US, "%.1f", missingRatio * 100)}% > ${"%.0f".format(tolerance * 100)}%（${if (isLargeFile) "大文件" else "小文件"}容差），需要重新生成")
                return false
            }
            if (missingRatio > 0) {
                Log.i(TAG, "validatePcmDuration: PCM时长略短 - pcm=${pcmDurationMs}ms, expected=${expectedDurationMs}ms, 缺少${String.format(java.util.Locale.US, "%.1f", missingRatio * 100)}%（在${"%.0f".format(tolerance * 100)}%容差内）${if (isLargeFile) "[大文件]" else "[小文件]"}")
            }
            return true
        } catch (e: Exception) {
            Log.w(TAG, "validatePcmDuration: 读取info文件异常: ${e.message}")
            return false
        }
    }

    private fun isWaterLabel(label: String?): Boolean {
        return label == "指纹水货" || label == "水货" || label == "水货(漏判召回)"
    }

    /**
     * v3.1.116: 填充段间间隙为静音段，确保时间轴连续。
     * VAD活动段只覆盖了约89.3%的时间轴，剩余10.7%的静音间隙未被任何段覆盖。
     * 对段列表按start排序，在相邻段间填充"静音"段，最后补全首段前和末段后到总时长。
     * @return 填充的静音段数量
     */
    /**
     * v3.1.135: 大间隙阈值（3分钟），超过此阈值的间隙标记为"干货"而非"静音"。
     * 根因：YAMNet可能因VAD间隔或分类偏差跳过主持人讲话区域，
     * 导致fillSilenceGaps将大段讲话区域填充为静音。
     * 广播节目中间不会有连续3分钟以上的纯静音，所以大间隙应视为疑似的干货。
     */
    private val LARGE_GAP_THRESHOLD_MS = 180000L // 3分钟

    // v3.2.41: 有内容的短洞（非静音）直接并入前一段的时长上限。
    // 根因（用户反馈：静音标记算法存在很大误差，很多被标"静音"的段实际有内容，
    // 如带背景音乐的主持人讲话）：fillSilenceGaps 此前把一切段间隙无脑标为"静音"。
    private const val CONTENT_GAP_MERGE_MAX_MS = 60_000L // 60秒

    /**
     * v3.2.41: 检测 PCM 区间是否为真实静音（低能量）。
     * 根因（用户反馈：静音标记算法存在很大误差）：fillSilenceGaps 把段间隙一律标"静音"，
     * 但大量间隙实际有内容（讲话/背景音乐）。补洞前读取 PCM 计算 RMS，
     * 能量低于阈值才判为真静音；无 PCM 或读取失败时保守返回 true（按静音处理，不改变行为）。
     * PCM 为 16kHz mono int16，满幅 32767；RMS≈300（约 -40dBFS）以下视为静音。
     */
    private fun isPcmRangeSilent(pcmFile: File?, startMs: Long, endMs: Long): Boolean {
        if (pcmFile == null || !pcmFile.exists() || endMs <= startMs) return true
        try {
            val bytesPerMs = 32L // 16kHz * 2字节 / 1000ms
            val startByte = startMs * bytesPerMs
            val totalLen = (endMs - startMs) * bytesPerMs
            val buffer = ByteArray(65536)
            var sumSq = 0.0
            var count = 0L
            java.io.RandomAccessFile(pcmFile, "r").use { raf ->
                raf.seek(startByte)
                var remaining = totalLen
                while (remaining > 0) {
                    val readLen = minOf(buffer.size.toLong(), remaining).toInt()
                    val n = raf.read(buffer, 0, readLen)
                    if (n < 0) break
                    var j = 0
                    while (j < n - 1) {
                        val sample = ((buffer[j + 1].toInt() shl 8) or (buffer[j].toInt() and 0xFF)).toShort().toInt()
                        sumSq += sample.toDouble() * sample
                        count++
                        j += 2
                    }
                    remaining -= n
                }
            }
            if (count == 0L) return true
            val rms = Math.sqrt(sumSq / count)
            return rms < 300.0
        } catch (_: Exception) {
            return true
        }
    }

    private fun fillSilenceGaps(
        segments: MutableList<VoiceSegment>,
        totalDurationMs: Long,
        context: Context? = null,
        pcmFile: File? = null
    ): Int {
        if (segments.isEmpty()) return 0
        segments.sortBy { it.start }
        var fillCount = 0

        // v3.1.137: 大间隙填充时，拆分为60秒一个的小段，避免单个大段覆盖多分钟
        // 防止12-16分钟（720~960s）与相邻时间段被合并为一个不可分割的段
        // 拆分后每个小段在后续mergeSilenceToAdjacentWater中会被相邻水段分别吸收
        // 但不会被合并为一个超长段，从而保护讲话区域不被水段吞没
        // v3.1.138: 大间隙拆分的小段始终标记为"静音"，不再标记为"干货"。
        // 根因：标记为"干货"后，mergeSilenceToAdjacentWater只处理"静音"标签的段，
        // 这些大间隙干货段不会被合并到相邻水段，导致干货比例过高。
        // 改为"静音"后，mergeSilenceToAdjacentWater会将它们合并到相邻水段，
        // 既保留了YAMNet缺失区域的覆盖，又不会增加干货比例。
        fun splitGapIntoChunks(start: Long, end: Long): List<VoiceSegment> {
            val chunks = mutableListOf<VoiceSegment>()
            val CHUNK_SIZE_MS = 60000L // 60秒一个块
            var chunkStart = start
            while (chunkStart < end) {
                val chunkEnd = minOf(chunkStart + CHUNK_SIZE_MS, end)
                // v3.2.41: 逐块能量检测——静音块标"静音"，有内容块标"音乐"（不再一律"静音"）
                val isSilent = isPcmRangeSilent(pcmFile, chunkStart, chunkEnd)
                chunks.add(VoiceSegment().apply {
                    this.start = chunkStart
                    this.end = chunkEnd
                    hasVoice = false
                    label = if (isSilent) "静音" else "音乐"
                    isSimulated = false
                })
                chunkStart = chunkEnd
            }
            return chunks
        }

        // 1. 填充首段之前的间隙（从0到第一段start）
        val firstSeg = segments.first()
        if (firstSeg.start > 50) {
            val gapMs = firstSeg.start
            val isLargeGap = gapMs >= LARGE_GAP_THRESHOLD_MS
            if (isLargeGap) {
                // v3.1.137: 大间隙拆分为小段
                val chunks = splitGapIntoChunks(0, firstSeg.start)
                segments.addAll(0, chunks)
                fillCount += chunks.size
            } else {
                // v3.2.41: 能量检测——有内容小洞标"音乐"而非"静音"
                val isSilent = isPcmRangeSilent(pcmFile, 0, firstSeg.start)
                segments.add(0, VoiceSegment().apply {
                    start = 0L
                    end = firstSeg.start
                    hasVoice = false
                    label = if (isSilent) "静音" else "音乐"
                    isSimulated = false
                })
                fillCount++
            }
        }

        // 2. 填充相邻段之间的间隙
        var i = 0
        while (i < segments.size - 1) {
            val curr = segments[i]
            val next = segments[i + 1]
            val gapMs = next.start - curr.end
            if (gapMs > 50) {
                val isLargeGap = gapMs >= LARGE_GAP_THRESHOLD_MS
                if (isLargeGap) {
                    // v3.1.137: 大间隙拆分为小段
                    val chunks = splitGapIntoChunks(curr.end, next.start)
                    segments.addAll(i + 1, chunks)
                    fillCount += chunks.size
                    i += chunks.size + 1
                } else {
                    // v3.2.41: 能量检测——有内容的短洞（≤60秒）直接并入前一段，
                    // 不再创建假"静音"段（如带背景音乐的主持人讲话被误标为静音/歌曲）
                    val isSilent = isPcmRangeSilent(pcmFile, curr.end, next.start)
                    if (!isSilent && gapMs <= CONTENT_GAP_MERGE_MAX_MS) {
                        curr.end = next.start
                        i++
                        continue
                    }
                    segments.add(i + 1, VoiceSegment().apply {
                        start = curr.end
                        end = next.start
                        hasVoice = false
                        label = if (isSilent) "静音" else "音乐"
                        isSimulated = false
                    })
                    fillCount++
                    i += 2
                }
            } else {
                i++
            }
        }

        // 3. 填充末段之后的间隙（从最后一段end到totalDurationMs）
        val lastSeg = segments.last()
        if (totalDurationMs > 0 && lastSeg.end < totalDurationMs - 50) {
            val gapMs = totalDurationMs - lastSeg.end
            val isLargeGap = gapMs >= LARGE_GAP_THRESHOLD_MS
            if (isLargeGap) {
                // v3.1.137: 大间隙拆分为小段
                val chunks = splitGapIntoChunks(lastSeg.end, totalDurationMs)
                segments.addAll(chunks)
                fillCount += chunks.size
            } else {
                // v3.2.41: 能量检测——有内容小洞标"音乐"而非"静音"
                val isSilent = isPcmRangeSilent(pcmFile, lastSeg.end, totalDurationMs)
                segments.add(VoiceSegment().apply {
                    start = lastSeg.end
                    end = totalDurationMs
                    hasVoice = false
                    label = if (isSilent) "静音" else "音乐"
                    isSimulated = false
                })
                fillCount++
            }
        }

        if (fillCount > 0 && context != null) {
            writeFingerprintLog(context, "三层架构: 大间隙填充: ${fillCount}个静音段填充完成，总段数: ${segments.size}段(干${segments.count { it.hasVoice }}/水${segments.count { !it.hasVoice }})")
        }

        return fillCount
    }

    /**
     * v3.1.125: 将静音段合并到相邻水分段。
     * v3.1.126: 同时将相邻静音段合并到干货段，消除"静音+干货+静音"、"静音+干货"、"干货+静音"
     * 三种碎片化模式，让干货保持连续大段而非被静音分割。
     * v3.2.39: 撤销 v3.1.126 的"静音并入干货"，干段间静音保留为独立水分·静音段。
     * v3.2.40: 恢复 v3.1.126。用户反馈：v3.2.39 导致干段内部自然静音不再并入干货，
     * 干段被静音拆碎（如干段1 被拆为三个、整集段数 74→108）。干段内部静音必须继续并入干货，
     * 保持干段完整；干段之间的短水分段改标"静音"改由 relabelWaterBetweenDryAsSilence 在
     * 最终阶段统一处理（不再通过合并/保留机制区分）。
     * fillSilenceGaps填充的静音段位于两个段之间，或紧邻段时，
     * 只要相邻有非静音段（无论水/干），都应合并而非保留孤立静音段。
     * 具体规则：
     * - 静音段前面是非静音 → 静音段合并到前一个非静音段（延长end）
     * - 静音段后面是非静音且前面不是 → 静音段合并到后一个非静音段（前移start）
     * - 静音段前后都是非静音 → 静音段合并到前一个非静音段，后一个非静音段延后吸收
     * v3.2.42: 处理范围扩展——fillSilenceGaps 能量检测把有内容的长洞标为"音乐"
     * （v3.2.41 起，不再一律标"静音"）。"音乐"补洞段同样属于段间隙产物，
     * 必须像"静音"一样并入相邻段，否则独立保留会把分段数抬高
     * （实测：08-15 节目 v3.2.41 补洞标"音乐"后不再被吸入，总段数 100；
     * v3.2.37 时这些洞标"静音"被吸入，段数约 70+）。YAMNet 分类的"歌曲"段
     * 不受影响（真实内容段，保持独立）。
     * @return 合并的静音/音乐段数量
     */
    private fun mergeSilenceToAdjacentWater(segments: MutableList<VoiceSegment>): Int {
        if (segments.size <= 1) return 0
        segments.sortBy { it.start }
        // v3.1.135: 最大水段长度限制，与mergeAdjacentSegments一致
        // v3.2.50: 5分钟→10分钟，与类常量对齐（修复连续水分段合并拒绝）
        val MAX_WATER_SEGMENT_LENGTH_MS = 600_000L // 10分钟
        var mergeCount = 0
        var i = 0
        while (i < segments.size) {
            val seg = segments[i]
            // v3.2.42: 处理"静音"与"音乐"两类补洞段（fillSilenceGaps 产物）
            if (seg.label != "静音" && seg.label != "音乐") {
                i++
                continue
            }
            val hasPrev = i > 0
            val hasNext = i < segments.size - 1
            val prevIsNonSilence = hasPrev && segments[i-1].label != "静音" && segments[i-1].label != "音乐"
            val nextIsNonSilence = hasNext && segments[i+1].label != "静音" && segments[i+1].label != "音乐"

            if (prevIsNonSilence) {
                // v3.1.135: 如果合并后水段长度超过最大长度，不合并
                if (isWaterLabel(segments[i-1].label) && seg.end - segments[i-1].start >= MAX_WATER_SEGMENT_LENGTH_MS) {
                    i++
                    continue
                }
                // v3.2.4-fix: 如果合并后干货段长度超过最大长度，不合并
                // v3.1.255: 干段上限 DRY_MERGE_CAP_MS（v3.2.47 放宽为10分钟），避免静音延伸出十几分钟巨干段
                if (segments[i-1].hasVoice && seg.end - segments[i-1].start >= DRY_MERGE_CAP_MS) {
                    i++
                    continue
                }
                // 合并到前一个非静音段（无论水/干）
                segments[i-1].end = seg.end
                segments.removeAt(i)
                mergeCount++
                // 不移i，因为removeAt后当前元素后移
            } else if (nextIsNonSilence) {
                // v3.1.135: 如果合并后水段长度超过最大长度，不合并
                if (isWaterLabel(segments[i+1].label) && segments[i+1].end - seg.start >= MAX_WATER_SEGMENT_LENGTH_MS) {
                    i++
                    continue
                }
                // v3.2.4-fix: 如果合并后干货段长度超过最大长度，不合并
                // v3.1.255: 干段上限 DRY_MERGE_CAP_MS（v3.2.47 放宽为10分钟）
                if (segments[i+1].hasVoice && segments[i+1].end - seg.start >= DRY_MERGE_CAP_MS) {
                    i++
                    continue
                }
                // 合并到后一个非静音段（无论水/干）
                segments[i+1].start = seg.start
                segments.removeAt(i)
                mergeCount++
                // 不移i
            } else {
                i++
            }
        }
        return mergeCount
    }

    // v3.1.222: 取消"超长水段细分"。用户明确不允许按时间一刀切——把一段连续内容
    // 硬拆成2分钟小块会切断歌曲/完整曲目，也会破坏后续短人声抢救的锚点对齐。
    // 大水段不应被工整均分，而应由其内部真实的静音/转场/讲话边界自然切分。

    // v3.1.221-fix: 水段内嵌短人声抢救上限。用户规则：短主持人讲话(数秒、无背景音乐)
    // 必须独立成干货，绝不能并入歌曲/指纹水段末尾。
    // v3.2.12-fix: 内嵌短讲话救援上限 8s -> 15s。
    // 根因（用户反馈：大指纹水货段内 10 秒主持人讲话仍被并入较小的指纹水货段）：
    // 原 8s 上限使 >8s 的讲话在 rescueShortSpeechInWater / rescueSpeechByVadAndPcmInWater
    // 两条锚点线上都不被抢救，仍留在指纹水段内。放宽到 15s 覆盖此场景；
    // 歌曲/强谐波仍由调用处的 isMusicLikePcm 频谱确认拦下，护住整段歌不被切碎。
    // v3.2.65-fix: 15秒→30秒。根因（用户反馈 20250918 下班路上 1:58:00 起17秒路况播报讲话
    // 留在指纹水货段末尾）：层1命中区间按 v3.2.34 不再进第2层YAMNet（锚点线无锚点可用），
    // 剩余 VAD 抢救线对重叠>15秒的讲话一律拒救——17秒>15秒被确定性拦死。
    // 提到30秒：覆盖真实播报/串场讲话（17~30秒）；超30秒的重叠仍拒，护歌保留。
    private val MAX_SPEECH_RESCUE_MS = 30000L // 30秒

    // v3.1.224-fix: VAD抢救锚点最小持续（秒级以下视为杂音/音乐碎片，不抢救）
    // v3.2.16-fix: 1s -> 2s，跳过 1~2s 的 VAD 微碎窗口（口癖/换气/音乐碎片），降低分段总数；
    // 目标 10 秒主持人讲话远大于该值，不受影响。
    private val VAD_RESCUE_MIN_MS = 2000L
    // v3.1.224-fix: 每个水段最多抢救的短语音窗口数，防止把一段歌曲内的多个口播碎片过度切开
    private const val VAD_RESCUE_PER_WATER_MAX = 8
    // v3.1.224-fix: PCM谐波比判定帧长/步进（16kHz采样）
    private const val MUSIC_PROBE_FFT_N = 2048
    private const val MUSIC_PROBE_HOP = 1024

    // v3.1.226-fix: 直接PCM短讲话扫描判据。
    // 与v3.1.225差异：PCMS_PER_WATER_MAX由10提高到200，根治"靠后短讲话被丢弃"。
    // 根因：v3.1.225的 take(10) 只保留每个水段"最早的10个"短讲话；当目标讲话
    // （如101:38~41）被并入一个跨度大、含多个短讲话的水段时，前10个先被抢救，
    // 位于段靠后位置的目标被 take 丢掉，残留水段(5992~6101)完整保留→仍被合并。
    private const val PCMS_SR = 16000
    private const val PCMS_FFT_N = 2048
    private const val PCMS_HOP = 1024
    private const val PCMS_ZCR_MAX = 0.09f            // 讲话过零率上限
    private const val PCMS_FLAT_MAX = 0.45f           // 讲话频谱平直度上限（更"尖"）
    private const val PCMS_HARM_MIN = 0.15f           // 讲话谐波比下限（更有声调）
    private const val PCMS_RMS_MIN = 800.0            // 排除静音/极弱（int16尺度）
    private const val PCMS_WIN_S = 1.0                // 中值窗口（秒）
    private const val PCMS_WIN_HOP_S = 0.25           // 窗口步进（秒）
    // v3.2.16-fix: 短讲话最少时长 1.5s -> 3s。根因（用户反馈：分段数158偏多）：
    // v3.2.15 响度化判据后 PCM 扫描把大量 1.5~3s 微碎讲话挖出独立成段，把整集切成 468 段中途态，
    // 即使后续 reabsorb/归并也只压回 158 段。收紧到 3s 后 10 秒主持人讲话(目标段)不受影响，
    // 但几秒内的杂音/口癖/停顿不再被挖出，从源头降低分段总数。
    private const val PCMS_RUN_MIN_MS = 3000L         // 短讲话最少时长

    // v3.2.44: 水段碎段并入阈值（15秒）。低于此值的水段（歌曲/水货/片头等）并入前一段，
    // 不再独立成段——把切歌/指纹切出等产生的碎水段收回干货，显著降低分段数。
    // v3.2.43 为 9 秒（用户 9 秒段保持独立）；用户确认"取消 9 秒段独立，可并入前段"，
    // 阈值放宽到 15 秒（含用户 9 秒段），≥15 秒的歌曲/广告切出仍保留独立。
    // 干段碎段阈值仍为 PCMS_RUN_MIN_MS。
    private const val WATER_FRAGMENT_MERGE_MS = 15000L
    private const val PCMS_RUN_MAX_MS = 20000L        // 短讲话最多时长（防止误切长段音乐）
    private const val PCMS_MERGE_GAP_MS = 2500L       // v3.2.4-fix: 相邻讲话run间隔<=此值合并为一段（一句连贯讲话的停顿/换气间隙，避免同一句话被切碎）
    private const val PCMS_PER_WATER_MAX = 200        // 每个水段最多抢救数（v3.1.226提高以不丢尾部讲话）
    private const val PCMS_MAX_SCAN_MS = 360000L      // 单段最多扫描6分钟，防内存/耗时

    // v3.1.230-fix: 压制"抢救"过度切碎，同时护住歌曲、合并同句/相邻讲话。
    // 根因：v3.1.226 把 PCMS_PER_WATER_MAX 提到 200 后，rescueSpeechByPcmScanInWater 把大量几秒
    // "讲话"从水段内逐帧挖出，且每个短段独立成段，导致整集 400+ 段、歌曲被切成十几个、
    // 一句讲话被句内停顿切成两半、并与后文大段讲话之间残留短水段（用户反馈"分段太碎+歌曲被切"）。
    private const val PCMS_MERGE_GAP_MS_V3 = 4000L    // 同句停顿合并间隙(2.5->4s)：呼吸/换气多在此范围
    private const val PCMS_RUN_MAX_MS_V3 = 45000L     // 单段讲话上限(20->45s)：长段主持人讲解不应被20s截断
    private const val PCMS_FRAG_GAP_MS = 4000L        // 干-水-干归并时中间水段容许长度：<=4s 视为讲话停顿/呼吸
    private const val PCMS_HARM_MAX = 0.42f           // 讲话谐波比上限：谐波比>0.42 多为带和声/乐音的歌曲片段，不判为讲话，护住歌曲
    private const val PCMS_HOLE_MAX_WIN = 6           // 洞填充最大窗口数(0.25s/窗=1.5s)：句内呼吸/换气停顿填充为语音
    private const val PCMS_TINY_DRY_MS = 60000L        // 孤立抢救微段还原阈值 v3.1.237：时长<=60s 且两侧都是水段的干段(isSimulated=true歌曲人声)，还原为水，护住歌曲。
    // 根因：20s 上限吞不下 25s+ 的较长歌曲人声块，导致"两分钟歌曲被切三干三水"、整集段数偏多（v3.1.236实测0还原、166段）；
    // 放宽到60s后，PCM扫描抢救的in-歌人声块都能被吸收，而真正的YAMNet/VAD主持讲话锚点(isSimulated=false)仍因来源门控不被还原。
    private const val PCMS_MAX_ISOLATED_RESCUE_GAP_MS = 0L // (保留占位，不再使用8s门槛，见 reabsorbTinyIsolatedSpeech v3.1.232)

    // v3.1.243-fix: 高RMS+低谐波 歌曲/片花判据（取代 v3.1.242 的错误反向zcr判据）。
    // 根因回顾(用户反馈+实测真值 henan-03-07-3)：
    //  v3.1.242 假设"音乐zcr低、讲话zcr高"在此档节目完全反向——主持人漫谈讲话 zcr=0.122(偏高)，
    //  唱歌/片花 zcr=0.082(偏低)，导致大量干净讲话被误判为歌曲、真正唱歌/片花漏判(用户反馈2)。
    //  且旧 isCleanSpeechSegment 用 zcr<0.09 判"讲话"，此档讲话 zcr=0.122>0.09 判不过，
    //  歌末那几句讲话被误当"非干净讲话"吞进水段(用户反馈1:主持人讲话被歌曲末尾合并)。
    //  结论：在此类轻BGM漫谈/唱歌节目中，过零率无判别力甚至反向；响度与谐波比才可分。
    // 实测真值(用户标注)：
    //   讲话(38:00-40:08,应干): rms=3614 harm=0.547 -> 判水仅2%
    //   唱歌(40:08-41:33,应水): rms=4696 harm=0.445 -> 判水65%
    //   轻BGM片花(41:33-42:30,应水): rms=4798 harm=0.422 -> 判水79%
    //   整集扫描 R>4200&harm<0.48: 36段共33min，真值点全对上。
    // 采用用户确认的方向："尽量保干净讲话"→ 高RMS+低harm(音乐/片花响度偏高、无人声周期的语音弱)
    private const val LOUD_WIN_S = 1.0                // 歌曲检测窗（秒）
    private const val LOUD_HOP_S = 0.25               // 检测步进（秒）
    private const val SONG_HARM_MAX = 0.48f           // 歌曲/片花谐波上限：music/片花 harm<0.48（讲话harm≈0.55更高）
    private const val SONG_RMS_MIN = 4200.0           // 歌曲/片花响度下限(int16): 唱歌/片花rms≈4700, 讲话≈3600 → 高响度=音乐听感
    private const val SONG_MERGE_GAP_MS = 30000L      // 相邻音乐窗间隔<=30s视为同一段(补歌内软段/歌唱间歇,原15s过碎)
    private const val LOUD_MIN_RUN_MS = 25000L        // 单块至少25s才算歌曲（跳过讲话中短促片花，降低碎段）
    private const val SONG_DENSITY_MIN = 0.30f        // 合并后run的"音乐窗占比">=30%才算歌(滤掉讲话低频缀乐幻影run)
    private const val LOUD_SCAN_MIN_SEG_MS = 60000L   // 仅对>=60s的长段做检测

    // v3.2.16-fix: 长干段"段首/段尾片头/片尾"切分参数。
    // 根因（用户反馈：大段主持人讲话由一个带音乐的片头开始，未能切分出片头）：
    // 电台片头/片尾通常只有几秒~二十几秒，findSongRunsByZcr 的 LOUD_MIN_RUN_MS(25s) 门槛
    // 会把短片头滤掉；且片头常带人声/强节拍，谐波比可能越过 SONG_HARM_MAX，导致长干段
    // 内部的音乐被吞入讲话。此处对"贴边"音乐块单独放行：仅响度超限(rms>SONG_RMS_MIN)、
    // 连续时长>=INTRO_MIN_RUN_MS 且贴近段首/段尾即切出为歌曲段，段内中部仍走严格判据。
    private const val INTRO_MIN_RUN_MS = 8000L        // 边界音乐块至少8s才切（短片头/片尾）
    private const val INTRO_SCAN_EDGE_MS = 45000L     // 只扫段首/段尾各45s内的边界音乐
    private const val INTRO_TOUCH_SLACK_MS = 10000L   // 音乐块距段边界10s内视为贴边（容纳片头话音过渡）

    // v3.2.22-fix: 抢救线"指纹水区深埋抑制"参数。
    // 根因（用户反馈：带音乐的片头未切出+分段数151偏多）：v3.2.21-fix 移除 v3.2.18 的指纹水区
    // 抑制后，抢救线把片头/歌曲内的口播逐段挖成干段，再被归并线并入大干段，片头被吞、整集碎段激增。
    // 此处以"深埋"判据恢复抑制：仅当抢救run完全落在指纹区间内、且两端距区间边界均>=3s、且区间
    // 本身>=15s（真实台标/片头/歌曲，非短促边缘匹配）时才视为"音乐内容"抑制抢救；
    // "贴在片头边缘/邻近的唯一人声"（距边界<3s）与区间外真讲话不受影响，照常救回。
    private const val INTRO_FP_SUPPRESS_MIN_MS = 15000L // 指纹区间>=15s才抑制（真实重复台标/片头/歌曲）
    private const val INTRO_FP_EDGE_SLACK_MS = 3000L    // run距区间两端均>=3s才算深埋（贴边人声照常救）

    /**
     * v3.2.22-fix: 判断一个抢救run是否"深埋"于第一层指纹水区（真实台标/片头/歌曲的金标准证据）。
     * 判据（保守，只抑制确凿的重复音乐内容）：
     *  - 存在一个指纹水区间 [a,b]，且区间长度 >= INTRO_FP_SUPPRESS_MIN_MS(15s)——真实重复台标/片头/歌曲；
     *  - run 完全落在该区间内（runStart >= a 且 runEnd <= b）；
     *  - run 距区间左端、右端均 >= INTRO_FP_EDGE_SLACK_MS(3s)——贴边人声（距边界<3s）不算深埋，照常救回，
     *    避免误伤"压在片头边缘/邻近的唯一人声"。
     * 区间外真讲话、短促边缘匹配（区间<15s）一律不抑制。
     */
    private fun isDeepInFingerprintWater(runStart: Long, runEnd: Long): Boolean {
        val ranges = lastLayer1WaterRanges
        if (ranges.isEmpty()) return false
        for ((a, b) in ranges) {
            if (b - a < INTRO_FP_SUPPRESS_MIN_MS) continue
            if (runStart >= a && runEnd <= b &&
                (runStart - a) >= INTRO_FP_EDGE_SLACK_MS &&
                (b - runEnd) >= INTRO_FP_EDGE_SLACK_MS
            ) {
                return true
            }
        }
        return false
    }

    /**
     * v3.2.64-fix: 判断抢救块是否贴水段边缘（距段首或段尾 <= INTRO_FP_EDGE_SLACK_MS(3s)）。
     * 与 isDeepInFingerprintWater 的"距区间两端均>=3s才算深埋"完全互补：深埋抑制拦中部、
     * 本判据豁免边缘，落实 v3.2.22 "贴边人声照常救回"的设计。
     * 用途：贴边块豁免 isMusicLikePcm 非音乐确认——带BGM的主持人讲话响度常超 SONG_RMS_MIN(4200)，
     * 被误判音乐而拒救，表现为"指纹水货分段末尾是几秒/十几秒主持人讲话"
     * （用户反馈 20250918 下班路上全城娱乐 1:58:00~1:58:14，v3.2.63 前多版未彻底解决）。
     */
    private fun atSegEdge(startMs: Long, endMs: Long, seg: VoiceSegment): Boolean =
        (startMs - seg.start) <= INTRO_FP_EDGE_SLACK_MS || (seg.end - endMs) <= INTRO_FP_EDGE_SLACK_MS

    /** v3.1.230-fix: 填充 isSpeech 里长度<=maxHole 的非语音洞（消除句内停顿导致的同句切分）。 */
    private fun fillSpeechHoles(isSpeech: MutableList<Boolean>, maxHole: Int) {
        if (isSpeech.size <= 2) return
        var i = 1
        while (i < isSpeech.size - 1) {
            // 找一段连续的 false（洞）
            if (isSpeech[i]) { i++; continue }
            val holeStart = i
            var j = i
            while (j < isSpeech.size && !isSpeech[j]) j++
            val holeLen = j - holeStart
            // 洞左右任一侧是 true 且足够短则填充；整段全是 false 的头部/尾部洞不填（那是真正的静音段）
            if (holeLen <= maxHole && (isSpeech[holeStart - 1] || (j < isSpeech.size && isSpeech[j]))) {
                for (k in holeStart until j) isSpeech[k] = true
            }
            i = j
        }
    }

    /** v3.1.225-fix: 单独计算一帧<flat, harm>（复用fftRadix2）。 */
    private fun computeFrameSpectral(samples: ShortArray, off: Int, n: Int, sr: Int): FloatArray {
        val re = FloatArray(n)
        val im = FloatArray(n)
        for (k in 0 until n) {
            val w = (0.5f - 0.5f * kotlin.math.cos(2.0 * kotlin.math.PI * k / (n - 1))).toFloat()
            re[k] = samples[off + k] * w
        }
        fftRadix2(re, im)
        val mag = FloatArray(n / 2 + 1)
        var total = 0f
        var logSum = 0.0
        for (b in 1 until n / 2 + 1) {
            val m = kotlin.math.sqrt(re[b] * re[b] + im[b] * im[b]) + 1e-6f
            mag[b] = m
            total += m
            logSum += kotlin.math.ln(m.toDouble())
        }
        val flat = if (total > 0f) {
            kotlin.math.exp(logSum / (n / 2)).toFloat() / (total / (n / 2))
        } else 0f
        var best = 0f
        if (total > 0f) {
            val binHz = sr.toFloat() / n
            var f0 = 80f
            while (f0 <= 500f) {
                var hs = 0f
                for (k in 1..5) {
                    val b = (k * f0 / binHz).toInt()
                    if (b in 1 until mag.size) {
                        var acc = mag[b]
                        if (b - 1 >= 1) acc += mag[b - 1]
                        if (b + 1 < mag.size) acc += mag[b + 1]
                        hs += acc
                    }
                }
                if (hs > best) best = hs
                f0 += 5f
            }
            best /= total
        }
        return floatArrayOf(flat, best)
    }

    /** v3.1.225-fix: 在PCM区间内逐帧提取特征并做1秒窗口分类，返回检测出的短讲话绝对毫秒区间。 */
    private fun findSpeechRunsInPcm(pcmFile: File, startMs: Long, endMs: Long): List<Pair<Long, Long>> {
        val sr = PCMS_SR
        val startSample = (startMs * sr / 1000).coerceAtLeast(0)
        val endSample = endMs * sr / 1000
        if (endSample - startSample < PCMS_FFT_N) return emptyList()
        val byteLen = ((endSample - startSample) * 2).toInt()
        return try {
            val bytes = ByteArray(byteLen)
            var read = 0
            java.io.RandomAccessFile(pcmFile, "r").use { raf ->
                raf.seek(startSample * 2)
                while (read < bytes.size) {
                    val n = raf.read(bytes, read, bytes.size - read)
                    if (n < 0) break
                    read += n
                }
            }
            if (read < PCMS_FFT_N * 2) return emptyList()
            val nSamples = read / 2
            val samples = ShortArray(nSamples)
            for (k in 0 until nSamples) {
                val low = bytes[k * 2].toInt() and 0xFF
                val high = bytes[k * 2 + 1].toInt() and 0xFF
                samples[k] = (low or (high shl 8)).toShort()
            }
            val relSec = java.util.ArrayList<Double>()
            val rmsVals = java.util.ArrayList<Double>()
            val harms = java.util.ArrayList<Double>()
            var pos = 0
            while (pos + PCMS_FFT_N <= nSamples) {
                val rel = pos.toDouble() / sr
                var sumSq = 0.0
                for (j in 0 until PCMS_FFT_N) {
                    val s = samples[pos + j].toInt()
                    sumSq += (s * s).toDouble()
                }
                relSec.add(rel)
                // v3.2.15-fix: 讲话判据改为"响度"（见下方1秒窗分类）：逐帧记录RMS，供窗口内
                // 中值响度区分"安静讲话"与"响唱歌/片花"（v3.1.243真值：讲话rms≈3614，唱歌/片花rms≈4700）。
                val rr = kotlin.math.sqrt(sumSq / PCMS_FFT_N)
                rmsVals.add(rr)
                // 静音帧无需计算频谱（用0代替，由1秒窗"活动帧占比"过滤）
                if (rr < PCMS_RMS_MIN) {
                    harms.add(0.0)
                } else {
                    val spec = computeFrameSpectral(samples, pos, PCMS_FFT_N, sr)
                    harms.add(spec[1].toDouble())
                }
                pos += PCMS_HOP
            }
            // 1秒窗口（步进0.25s）中值分类
            var winStart = 0.0
            val maxRel = if (relSec.isEmpty()) 0.0 else relSec[relSec.size - 1]
            val isSpeech = java.util.ArrayList<Boolean>()
            while (winStart < maxRel) {
                // 收集[winStart, winStart+WIN_S)的帧
                val hlist = java.util.ArrayList<Double>()
                val rlist = java.util.ArrayList<Double>()
                for (idx in relSec.indices) {
                    val r = relSec[idx]
                    if (r >= winStart && r < winStart + PCMS_WIN_S) {
                        hlist.add(harms[idx]); rlist.add(rmsVals[idx])
                    }
                }
                val nf = hlist.size
                var speech = false
                if (nf >= 8) {
                    val activeRatio = rlist.count { it > PCMS_RMS_MIN }.toFloat() / nf
                    val mr = medianOf(rlist); val mh = medianOf(hlist)
                    // v3.2.15-fix: 讲话判据由 zcr/flat/harm 改为"响度+音调"，对齐 v3.1.243 真值：
                    // 此类节目中过零率完全反向（讲话zcr≈0.122 > 唱歌0.082）、flat几乎无区分（0.484 vs 0.458）、
                    // 谐波比也反向（讲话harm≈0.547 > 唱歌0.445/片花0.422），旧判据 mz<0.09&mf<0.45&
                    // 0.15<=mh<=0.42 把真实主持讲话一律拒之门外（用户反馈：10秒讲话仍并入指纹水段）。
                    // 真正可分的是响度：电台响度归一化后音乐/唱歌/片花偏响(rms≈4700)、清声讲话偏轻(rms≈3600)。
                    // 新判据：多数帧活动(rms>800) 且 中值响度<=SONG_RMS_MIN(4200)→"安静讲话"；mh>=PCMS_HARM_MIN
                    // 仅作"有音调、非噪声/非纯静音"门槛（静音帧harm=0）。歌曲/唱歌因响度超限自然落选，护歌不切。
                    if (activeRatio >= 0.5f && mr <= SONG_RMS_MIN && mh >= PCMS_HARM_MIN) {
                        speech = true
                    }
                }
                isSpeech.add(speech)
                winStart += PCMS_WIN_HOP_S
            }
            // v3.1.230-fix: 洞填充——把 isSpeech 中长度<=PCMS_HOLE_MAX_WIN 的非语音窗口段填充为语音。
            // 根因：一句连贯讲话内部的呼吸/换气(几百ms~1.5s)会被 1 秒窗判为"非语音"，从而把同一句
            // 讲话切成两个 run（用户反馈"几秒短讲话被分成两个分段"）。填充后这些短停顿被吸收进讲话段。
            fillSpeechHoles(isSpeech, PCMS_HOLE_MAX_WIN)
            // 将真值窗口连成区间（窗口i对应 [winStart0+i*hop, ...+WIN_S)）
            val runs = mutableListOf<Pair<Long, Long>>()
            var runStartWin = -1
            for (i in isSpeech.indices) {
                if (isSpeech[i]) {
                    if (runStartWin < 0) runStartWin = i
                } else {
                    if (runStartWin >= 0) {
                        val aMs = startMs + ((runStartWin * PCMS_WIN_HOP_S) * 1000).toLong()
                        val bMs = startMs + (((i - 1) * PCMS_WIN_HOP_S + PCMS_WIN_S) * 1000).toLong()
                        runs.add(aMs to bMs)
                        runStartWin = -1
                    }
                }
            }
            if (runStartWin >= 0) {
                val aMs = startMs + ((runStartWin * PCMS_WIN_HOP_S) * 1000).toLong()
                val bMs = startMs + (((isSpeech.size - 1) * PCMS_WIN_HOP_S + PCMS_WIN_S) * 1000).toLong()
                runs.add(aMs to bMs)
            }
            runs
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** v3.1.225-fix: 中位数（避免分配大量排序）。 */
    private fun medianOf(list: java.util.ArrayList<Double>): Double {
        val c = java.util.ArrayList<Double>(list)
        c.sort()
        val n = c.size
        return if (n % 2 == 1) c[n / 2] else (c[n / 2 - 1] + c[n / 2]) / 2.0
    }

    /**
     * v3.1.243-fix: 判断某段PCM是否为"干净清声讲话"（无背景音乐/噪声）。
     * 用于还原环节的内容门控。v3.1.243 起改用"响度不高"判据，取代 v3.1.238 的 zcr+flat。
     * 根因(实测真值 henan-03-07-3，Android FFT谐波同算法)：
     *  主持人无BGM讲话 rms_med≈3614 → 应判"干净讲话"(保留独立)
     *  主持人唱歌     rms_med≈4696 → 应判"非讲话"(并入歌曲，护歌)
     *  轻BGM片花      rms_med≈4798 → 应判"非讲话"(并入歌曲，护歌)
     *  过零率在此档完全反向(讲话zcr≈0.122 > 唱歌0.082)，旧 zcr<0.09 判"讲话"全误判，
     *  导致真实主持讲话被吞进歌末(用户反馈)；flat 也几乎无区分(0.484 vs 0.458)，一并弃用。
     *  真正可分的是响度：电台成品响度归一化后，音乐/唱歌/片花偏响(rms≈4700)而清声讲话偏轻(rms≈3600)。
     * 判据：活动帧(>PCMS_RMS_MIN)中 rms<=SONG_RMS_MIN 的"讲话帧"占比≥60% → 判干净讲话 → 不还原(护住主持讲话)。
     * PCM缺失或异常统一返回 false（不判讲话，允许还原→护歌优先）。
     */
    private fun isCleanSpeechSegment(pcmFile: File?, startMs: Long, endMs: Long): Boolean {
        if (pcmFile == null || !pcmFile.exists()) return false
        val sr = PCMS_SR
        val startSample = (startMs * sr / 1000).coerceAtLeast(0)
        val endSample = endMs * sr / 1000
        if (endSample - startSample < PCMS_FFT_N) return false
        val byteLen = ((endSample - startSample) * 2).toInt()
        return try {
            val bytes = ByteArray(byteLen)
            var read = 0
            java.io.RandomAccessFile(pcmFile, "r").use { raf ->
                raf.seek(startSample * 2)
                while (read < bytes.size) {
                    val n = raf.read(bytes, read, bytes.size - read)
                    if (n < 0) break
                    read += n
                }
            }
            if (read < PCMS_FFT_N * 2) return false
            val nSamples = read / 2
            val samples = ShortArray(nSamples)
            for (k in 0 until nSamples) {
                val low = bytes[k * 2].toInt() and 0xFF
                val high = bytes[k * 2 + 1].toInt() and 0xFF
                samples[k] = (low or (high shl 8)).toShort()
            }
            var activeFrames = 0
            var speechFrames = 0
            var pos = 0
            while (pos + PCMS_FFT_N <= nSamples) {
                var sumSq = 0.0
                for (j in 0 until PCMS_FFT_N) {
                    val s = samples[pos + j].toInt()
                    sumSq += (s * s).toDouble()
                }
                val rr = kotlin.math.sqrt(sumSq / PCMS_FFT_N)
                if (rr < PCMS_RMS_MIN) { pos += PCMS_HOP; continue }
                activeFrames++
                // v3.1.243-fix: 以响度区分清声讲话(轻)与音乐/唱歌/片花(响)。音乐经响度归一化后
                // 明显偏高(rms≈4700)，清声讲话偏低(rms≈3600)，SONG_RMS_MIN(4200)恰在其间。
                if (rr <= SONG_RMS_MIN) speechFrames++
                pos += PCMS_HOP
            }
            activeFrames > 0 && (speechFrames.toFloat() / activeFrames) >= 0.6f
        } catch (_: Exception) {
            false
        }
    }

    /**
     * v3.1.225-fix: 对每个最终水段直接扫描PCM，将满足"无BGM短讲话"特征的短段切为干货。
     * 不依赖YAMNet干段锚点，也不依赖VAD锚点，直接解决 101:38~41 仍并入97~101水段的问题。
     */
    private fun rescueSpeechByPcmScanInWater(segments: MutableList<VoiceSegment>, pcmFile: File?): Int {
        if (segments.size <= 1 || pcmFile == null || !pcmFile.exists()) return 0
        segments.sortBy { it.start }
        var rescueCount = 0
        var i = segments.size - 1
        while (i >= 0) {
            val seg = segments[i]
            if (seg.hasVoice || !isWaterLabel(seg.label)) { i--; continue }
            val dur = seg.end - seg.start
            if (dur <= 2500L) { i--; continue }
            // v3.1.252-fix: 从"只扫段头6分钟"改为"分块全段覆盖"。
            // 根因（用户反馈：35:04~42:34 大水段末端10秒独特讲话被吞）：PCMS_MAX_SCAN_MS=360s
            // 使 findSpeechRunsInPcm 只读 [seg.start, seg.start+360s)，段尾讲话(尤其长水段)完全
            // 不在扫描范围，rescueSpeechByPcmScanInWater 无从抢救。改为按块遍历整个水段，
            // 每块≤PCMS_MAX_SCAN_MS防一次性读入超大PCM，把所有块run汇总后统一合并再选取。
            val allRuns = mutableListOf<Pair<Long, Long>>()
            var chunkStart = seg.start
            while (chunkStart < seg.end) {
                val chunkEnd = minOf(seg.end, chunkStart + PCMS_MAX_SCAN_MS)
                if (chunkEnd > chunkStart) {
                    allRuns.addAll(findSpeechRunsInPcm(pcmFile, chunkStart, chunkEnd))
                }
                chunkStart = chunkEnd
            }
            // v3.2.22-fix: 恢复 v3.2.18 的"指纹水区抑制"，但改为保守的"深埋"判据。
            // 根因（用户反馈：带音乐的片头未切出+分段数151偏多）：v3.2.21-fix 完全移除抑制后，
            // 抢救线把片头/歌曲内的口播逐段挖成干段，再被归并线(干-短水-干→干)并入大干段，
            // 片头被吞、整集碎段激增。此处仅抑制"深埋"于指纹水区的run（run完全落在>=15s的
            // 指纹区间内、且距两端均>=3s，见 isDeepInFingerprintWater）；贴边人声与区间外真讲话
            // 照常救回，14s音乐片头的正确拆分由 cutByFingerprintWaterRanges 兜底。
            val rescued = allRuns
                .map { r -> maxOf(r.first, seg.start) to minOf(r.second, seg.end) }
                // v3.2.65-fix: 贴水段边缘的run豁免深埋抑制——深埋判据只看指纹区间（区间可远长于
                // 当前水段），run可能"距区间两端>=3s"却贴着水段末尾（如17秒路况播报在段尾），
                // 被错误拦下。贴段边(<=3s)即救，与片头口播的深埋保护（段中部）不冲突。
                .filter { (a, b) -> atSegEdge(a, b, seg) || !isDeepInFingerprintWater(a, b) }
                .filter { (a, b) -> (b - a) in PCMS_RUN_MIN_MS..PCMS_RUN_MAX_MS_V3 }
                // v3.1.230-fix: 谐波比上界已让 findSpeechRunsInPcm 不判乐音；再以 isMusicLikePcm
                // 做二次确认，凡整段偏"音乐/歌唱"(强谐波占比高)一律不抢救，护住完整歌曲不被切成十几段。
                // v3.2.64-fix: 贴边块豁免该确认——水段首/尾(<=3s)的带BGM主持人讲话响度超标被误判音乐拒救，
                // 表现为"指纹水货分段末尾是几秒/十几秒讲话"；中部仍需非音乐确认护歌。
                .filter { (a, b) -> atSegEdge(a, b, seg) || !isMusicLikePcm(pcmFile, a, b) }
                .sortedBy { it.first }
                // v3.2.4-fix: 合并间隔<=PCMS_MERGE_GAP_MS的相邻讲话run，
                // 把"同一句话因短暂停顿/呼吸被切成多段"重新连成一段，消除碎片；
                // 仅在合并后仍未超过PCMS_RUN_MAX_MS时合并，避免误吞噬长歌曲。
                // v3.1.230-fix: 合并间隙提升到4s(PCMS_MERGE_GAP_MS_V3)、单段上限45s。
                // 跨块run在汇总后统一合并，块间的连贯讲话也能连成一段。
                .let { mergeNearbySpeechRunsV3(it) }
                // v3.1.230-fix: 抢救出的短段若超长仍不救（护歌）；最终按每个水段上限取值。
                .take(PCMS_PER_WATER_MAX)
            if (rescued.isEmpty()) { i--; continue }
            val pieces = mutableListOf<VoiceSegment>()
            var cur = seg.start
            var rescuedCount = 0
            for ((a, b) in rescued) {
                if (a > cur) pieces.add(seg.copy(start = cur, end = a, hasVoice = false, label = seg.label))
                if (b > a) {
                    pieces.add(VoiceSegment(start = a, end = b, hasVoice = true, label = "干货", isSimulated = false))
                    rescuedCount++
                }
                cur = maxOf(cur, b)
            }
            if (cur < seg.end) pieces.add(seg.copy(start = cur, end = seg.end, hasVoice = false, label = seg.label))
            if (pieces.size > 1 && rescuedCount > 0) {
                segments.removeAt(i)
                segments.addAll(i, pieces)
                rescueCount += rescuedCount
                i += pieces.size - 1
            }
            i--
        }
        return rescueCount
    }

    /**
     * v3.1.242-fix: 用"低过零率+谐波"歌曲边界把长干段拆开（取代 v3.1.241 的响度跳变）。
     * v3.1.243-fix: 判据改为"高响度+低谐波"（findSongRunsByZcr 内部实现），见其注释。
     * v3.2.16-fix: 增加"段首/段尾片头/片尾"检测——带音乐的短片头(8~25s)由边界宽松判据
     * （仅响度超限、忽略谐波）独立切出，不再被吞入大段主持人讲话（用户反馈）。
     * 仅对 hasVoice=true 的长干段操作——这样"广告+预录制节目+歌曲前半"被合并的长干段就能被
     * 歌曲边界拆开，歌曲独立成段，不再并入前后内容。
     * @return 切出的歌曲段数量
     */
    private fun cutSongByLoudnessJump(segments: MutableList<VoiceSegment>, pcmFile: File?): Int {
        if (pcmFile == null || !pcmFile.exists() || segments.size <= 1) return 0
        segments.sortBy { it.start }
        var cutCount = 0
        var i = segments.size - 1
        while (i >= 0) {
            val seg = segments[i]
            // 只处理长干段：歌曲被并入的主讲干段
            if (!seg.hasVoice || !isCleanLabel(seg.label)) { i--; continue }
            val dur = seg.end - seg.start
            if (dur < LOUD_SCAN_MIN_SEG_MS) { i--; continue }
            // 段内歌曲区间（严格判据，需>=LOUD_MIN_RUN_MS）+ 段首/段尾片头/片尾（宽松判据，需>=INTRO_MIN_RUN_MS）
            val interiorRuns = findSongRunsByZcr(pcmFile, seg.start, seg.end)
                .map { Triple(it.first, it.second, LOUD_MIN_RUN_MS) }
            val boundaryRuns = findBoundaryMusicRuns(pcmFile, seg.start, seg.end)
                .map { Triple(it.first, it.second, INTRO_MIN_RUN_MS) }
            val runs = (interiorRuns + boundaryRuns)
                .sortedBy { it.first }
                .fold(mutableListOf<Triple<Long, Long, Long>>()) { acc, r ->
                    if (acc.isEmpty() || r.first > acc.last().second) acc.add(r)
                    else acc[acc.size - 1] = Triple(acc.last().first, maxOf(acc.last().second, r.second), minOf(acc.last().third, r.third))
                    acc
                }
            if (runs.isEmpty()) { i--; continue }
            // 逐个歌曲区间把 seg 拆开
            var pieces = mutableListOf(seg)
            var added = false
            for ((a, b, minLen) in runs) {
                val newPieces = mutableListOf<VoiceSegment>()
                for (p in pieces) {
                    if (p.hasVoice && a >= p.start && b <= p.end && (b - a) >= minLen) {
                        if (a > p.start) newPieces.add(p.copy(start = p.start, end = a, hasVoice = true, label = p.label))
                        newPieces.add(VoiceSegment(start = a, end = b, hasVoice = false, label = "歌曲", isSimulated = false))
                        if (b < p.end) newPieces.add(p.copy(start = b, end = p.end, hasVoice = true, label = p.label))
                        added = true
                    } else {
                        newPieces.add(p)
                    }
                }
                pieces = newPieces
            }
            if (added) {
                segments.removeAt(i)
                segments.addAll(i, pieces)
                cutCount += pieces.count { !it.hasVoice }
                i += pieces.size - 1
            }
            i--
        }
        return cutCount
    }

    /**
     * v3.2.16-fix: 检测长干段"段首/段尾"的片头/片尾音乐块（宽松判据：仅响度超限，忽略谐波）。
     * 根因（用户反馈：大段主持人讲话由带音乐的片头开始，未能切分出片头）：
     * 电台片头/片尾通常只有几秒~二十几秒，且常带人声/强节拍，谐波比可能越过 SONG_HARM_MAX；
     * findSongRunsByZcr 的 LOUD_MIN_RUN_MS(25s) 门槛也会把短片头滤掉。此处只扫段首/段尾各
     * INTRO_SCAN_EDGE_MS 范围，音乐窗(rms>SONG_RMS_MIN)连续时长>=INTRO_MIN_RUN_MS 且贴边
     * （距段首或段尾<=INTRO_TOUCH_SLACK_MS）即返回；段内中部不在此函数范围，仍走严格判据，
     * 避免把讲话中短促音乐垫底误切、不增加中部碎段。
     * @return 贴边歌曲区间(start, end)毫秒列表（均已在[startMs,endMs]内裁剪）
     */
    private fun findBoundaryMusicRuns(pcmFile: File, startMs: Long, endMs: Long): List<Pair<Long, Long>> {
        val sr = PCMS_SR
        val winN = (LOUD_WIN_S * sr).toInt()     // 1s
        val hopN = (LOUD_HOP_S * sr).toInt()     // 0.25s
        val out = mutableListOf<Pair<Long, Long>>()
        // 段首/段尾各扫 INTRO_SCAN_EDGE_MS；段短于两倍边缘+最短音乐块则整段扫（调用方已保证>=60s）
        val edges = mutableListOf<Pair<Long, Long>>()
        if (endMs - startMs >= INTRO_SCAN_EDGE_MS * 2 + INTRO_MIN_RUN_MS) {
            edges.add(startMs to (startMs + INTRO_SCAN_EDGE_MS))
            edges.add((endMs - INTRO_SCAN_EDGE_MS) to endMs)
        } else {
            edges.add(startMs to endMs)
        }
        for ((eStart, eEnd) in edges) {
            if (eEnd - eStart < INTRO_MIN_RUN_MS) continue
            val startSample = (eStart * sr / 1000).coerceAtLeast(0)
            val endSample = eEnd * sr / 1000
            if (endSample - startSample < winN) continue
            val byteLen = ((endSample - startSample) * 2).toInt()
            try {
                val bytes = ByteArray(byteLen)
                var read = 0
                java.io.RandomAccessFile(pcmFile, "r").use { raf ->
                    raf.seek(startSample * 2)
                    while (read < bytes.size) {
                        val n = raf.read(bytes, read, bytes.size - read)
                        if (n < 0) break
                        read += n
                    }
                }
                if (read < winN * 2) continue
                val nSamples = read / 2
                val samples = ShortArray(nSamples)
                for (k in 0 until nSamples) {
                    val low = bytes[k * 2].toInt() and 0xFF
                    val high = bytes[k * 2 + 1].toInt() and 0xFF
                    samples[k] = (low or (high shl 8)).toShort()
                }
                val isSongWin = java.util.ArrayList<Boolean>()
                var pos = 0
                while (pos + winN <= nSamples) {
                    var sumSq = 0.0
                    for (j in 0 until winN) {
                        val s = samples[pos + j].toInt()
                        sumSq += (s * s).toDouble()
                    }
                    val rms = kotlin.math.sqrt(sumSq / winN)
                    // 边界宽松判据：仅响度超限（片头常带人声/强节拍，谐波比不设上限）
                    isSongWin.add(rms > SONG_RMS_MIN)
                    pos += hopN
                }
                if (isSongWin.size < 4) continue
                // 连续/近邻(洞<=2s=8窗)音乐窗成 run
                val idxRuns = mutableListOf<IntArray>()
                var rs = -1
                var re = -1
                for (k in isSongWin.indices) {
                    if (isSongWin[k]) {
                        if (rs < 0) rs = k
                        re = k
                    } else {
                        if (rs >= 0) {
                            if (idxRuns.isNotEmpty() && rs - idxRuns.last()[1] <= 8) {
                                idxRuns[idxRuns.size - 1] = intArrayOf(idxRuns.last()[0], re)
                            } else {
                                idxRuns.add(intArrayOf(rs, re))
                            }
                            rs = -1; re = -1
                        }
                    }
                }
                if (rs >= 0) {
                    if (idxRuns.isNotEmpty() && rs - idxRuns.last()[1] <= 8) {
                        idxRuns[idxRuns.size - 1] = intArrayOf(idxRuns.last()[0], re)
                    } else {
                        idxRuns.add(intArrayOf(rs, re))
                    }
                }
                for (r in idxRuns) {
                    val span = (r[1] - r[0] + 1).coerceAtLeast(1)
                    val dense = isSongWin.subList(r[0], r[1] + 1).count { it }.toFloat() / span
                    if (dense < SONG_DENSITY_MIN) continue
                    val aMs = maxOf(winToMs(eStart, r[0]), startMs)
                    val bMs = minOf(winToMs(eStart, r[1], LOUD_WIN_S), endMs)
                    if (bMs - aMs < INTRO_MIN_RUN_MS) continue
                    // 必须贴边：run 距段首或段尾 <= INTRO_TOUCH_SLACK_MS（容纳片头话音过渡）
                    val touchStart = aMs - startMs <= INTRO_TOUCH_SLACK_MS
                    val touchEnd = endMs - bMs <= INTRO_TOUCH_SLACK_MS
                    if (touchStart || touchEnd) out.add(aMs to bMs)
                }
            } catch (_: Exception) {
                // 单边读取失败不影响其他边
            }
        }
        return out
    }

    /** 判定某标签是否为"干净可操作的干货/水标签"（非"分类失败"、非"歌曲"、非null）。 */
    private fun isCleanLabel(label: String?): Boolean {
        return label != null && label != "分类失败" && label != "歌曲"
    }

    /**
     * v3.2.18-fix: 用第一层指纹匹配区间对长干段做最终强制切分。
     * 根因（用户反馈：42:10~42:24带音乐的片头仍被吞入大段主持人讲话）：
     * cutSongByLoudnessJump 的边界宽松判据只扫段首/段尾各 INTRO_SCAN_EDGE_MS(45s)，
     * 段内中部歌曲需 >= LOUD_MIN_RUN_MS(25s)；而指纹匹配确认的片头区（如 2493~2534s、
     * 长度14s）位于大干段内部时两者都漏检。第一层指纹是金标准库匹配的强证据，
     * 这里用其精确区间（合并重叠后，按 INTRO_MIN_RUN_MS 过滤）把长干段内部的水货区
     * 强制切出为"歌曲/片头"段，不依赖响度/谐波猜测，不会误切讲话。
     * v3.2.22-fix: 不再限制段长>=LOUD_SCAN_MIN_SEG_MS(60s)——带音乐的片头被抢救/归并线
     * 吞成干段后，其所在干段未必有60s（如片头前、后讲话各只几十秒时），此前漏切导致
     * 片头仍埋在大段讲话中（用户反馈）。指纹区间本身就是金标准水证据，任何完整包含
     * 该区间的干段都应当被切开，与段长无关；切出的碎片由 enforceHardRules 兜底。
     * @return 切出的歌曲/片头段数量
     */
    private fun cutByFingerprintWaterRanges(segments: MutableList<VoiceSegment>): Int {
        val waterRanges = lastLayer1WaterRanges
        if (waterRanges.isEmpty() || segments.size <= 1) return 0
        // 只保留达到片头/歌曲最短长度的指纹区间（过滤掉过短碎匹配）
        val usableRanges = waterRanges
            .filter { it.second - it.first >= INTRO_MIN_RUN_MS }
        if (usableRanges.isEmpty()) return 0
        segments.sortBy { it.start }
        var cutCount = 0
        var i = segments.size - 1
        while (i >= 0) {
            val seg = segments[i]
            // 只处理干段：片头/歌曲被并入的主讲干段（不限制段长，见 v3.2.22-fix 注释）
            if (!seg.hasVoice || !isCleanLabel(seg.label)) { i--; continue }
            val hits = usableRanges.filter { (a, b) -> a >= seg.start && b <= seg.end && (b - a) >= INTRO_MIN_RUN_MS }
            if (hits.isEmpty()) { i--; continue }
            var pieces = mutableListOf(seg)
            var added = false
            for ((a, b) in hits) {
                val newPieces = mutableListOf<VoiceSegment>()
                for (p in pieces) {
                    if (p.hasVoice && a >= p.start && b <= p.end) {
                        if (a > p.start) newPieces.add(p.copy(start = p.start, end = a, hasVoice = true, label = p.label))
                        newPieces.add(VoiceSegment(start = a, end = b, hasVoice = false, label = "歌曲", isSimulated = false))
                        if (b < p.end) newPieces.add(p.copy(start = b, end = p.end, hasVoice = true, label = p.label))
                        added = true
                    } else {
                        newPieces.add(p)
                    }
                }
                pieces = newPieces
            }
            if (added) {
                segments.removeAt(i)
                segments.addAll(i, pieces)
                cutCount += pieces.count { !it.hasVoice }
                i += pieces.size - 1
            }
            i--
        }
        return cutCount
    }

    /**
     * v3.2.111: 小节目边界精修——把离线验证过的起点/终点判据落到最终分段上。
     *
     * 只处理"水↔干"类型切换的接缝（真正的段落边界），逐个接缝判定：
     * 1. 同一偏移 + 前窗↔后窗交叉互测 ≥0.85 → 同一素材连续，不切（禁止用指纹切换当边界）；
     * 2. 水→干走起点判定（三尺度过渡 + 谷/落差/硬起音/数字静音孔 + Q95 定位，容差 ±3s）；
     *    干→水走终点判定（能量单调衰减到最低点 + 0.25s 内回升，或近静音段最低点，容差 ±1s）；
     * 3. 低置信或判不出 → 保持原接缝不动，输出 boundary=none 与原因（绝不"猜一个切点"）；
     * 4. 切点只取 t 或声学事件点：多拷贝素材端点双向不可信，不得作为锚点（此处仅记录，不改判）。
     *
     * @return 实际移动的接缝数量
     */
    private fun refineProgramBoundaries(
        context: Context,
        episodeId: String,
        segments: MutableList<VoiceSegment>,
        pcmFile: File?,
        headMs: Long,
        durationMs: Long
    ): Int {
        if (pcmFile == null || !pcmFile.exists() || segments.size < 2) {
            // v3.2.112: 分开写清两种跳过原因，避免"分段不足2段"掩盖真正的 PCM 缺失
            val why = when {
                pcmFile == null || !pcmFile.exists() -> "确实无可用PCM(入口PCM与本次再生PCM均不存在)"
                else -> "分段不足2段(${segments.size}段)"
            }
            ProgramBoundaryDetector.log(context, "精修: 跳过（$why） for episode=$episodeId")
            return 0
        }
        val head = ProgramBoundaryDetector.HeadMeasurement(
            headMs,
            pcmFile.length() / 32L,
            durationMs,
            "沿用第一层实测HEAD"
        )
        var applied = 0
        var skipped = 0
        for (i in 0 until segments.size - 1) {
            val left = segments[i]
            val right = segments[i + 1]
            if (left.end != right.start) continue
            val junction = left.end
            val leftWater = !left.hasVoice && isWaterLabel(left.label)
            val rightWater = !right.hasVoice && isWaterLabel(right.label)
            if (leftWater == rightWater) continue
            // 碎段交给硬校验（R2），边界精修只针对成规模的段
            if (left.end - left.start < 3_000L || right.end - right.start < 3_000L) continue

            // 素材端点双向不可信：接缝若正好落在第一层水区端点，只记录、不作为锚点依据
            val atMaterialEndpoint = lastLayer1WaterRanges.any {
                kotlin.math.abs(it.first - junction) < 60L || kotlin.math.abs(it.second - junction) < 60L
            }
            if (atMaterialEndpoint) {
                ProgramBoundaryDetector.log(
                    context,
                    "精修: junction=${junction}ms 与指纹水区端点重合——素材端点双向不可信(左端可差50~57s/右端可溢出17~155s)，" +
                        "切点仅由声学接缝决定 for episode=$episodeId"
                )
            }

            // v3.2.112: 双尺度候选摘要（孔/近静音/阈值各一条），便于事后复盘判据是否走在合理区间
            ProgramBoundaryDetector.logCandidateSummary(
                context, pcmFile, junction, headMs, episodeId,
                kind = if (leftWater) "start" else "end"
            )

            // 同一偏移交叉互测：≥0.85 判连续，不切；测不出来单独记账，不当成"有过渡"
            val cross = ProgramBoundaryDetector.crossTestSameOffset(pcmFile, junction, 10_000L, headMs)
            if (!cross.available) {
                ProgramBoundaryDetector.log(
                    context,
                    "精修: junction=${junction}ms 交叉互测不可用(${cross.failReason})，本次不作连续判定，继续走声学判定 for episode=$episodeId"
                )
            } else if (cross.silenceArtifact) {
                // v3.2.117: sim=1.000 但区域是静音/常量段自比 → 假相似，不得据此判"连续不切"
                ProgramBoundaryDetector.log(
                    context,
                    "精修: junction=${junction}ms 同偏移交叉互测sim=${"%.3f".format(cross.sim)} 但区域含静音(${cross.artifactNote})，" +
                        "判为静音假相似，不作连续判定，继续走声学判定 for episode=$episodeId"
                )
            } else if (cross.sim >= ProgramBoundaryDetector.CONTINUOUS_CROSS_SIM) {
                ProgramBoundaryDetector.log(
                    context,
                    "精修: junction=${junction}ms 同偏移交叉互测sim=${"%.3f".format(cross.sim)}≥${ProgramBoundaryDetector.CONTINUOUS_CROSS_SIM}" +
                        " → 判同一素材连续，boundary=none（不切） for episode=$episodeId"
                )
                skipped++
                continue
            } else {
                // v3.2.117: 补上 sim<0.85 分支的实值日志（原实现静默，819 个样本无法复原分布）。
                // 窗口口径与 crossTestSameOffset 一致：at±(scale+CROSS_TEST_MARGIN_MS)=at±12500ms，
                // 前窗 [at-scale, at) 与后窗 [at, at+scale) 逐帧比位一致率。
                ProgramBoundaryDetector.log(
                    context,
                    "精修: junction=${junction}ms 同偏移交叉互测sim=${"%.3f".format(cross.sim)}<${ProgramBoundaryDetector.CONTINUOUS_CROSS_SIM}" +
                        "(窗口=${junction - 12500}~${junction + 12500}ms, scale=10000ms) 判为真实过渡，继续走声学判定 for episode=$episodeId"
                )
            }

            val decision = if (leftWater && !rightWater) {
                // 水→干：小节目起点
                ProgramBoundaryDetector.decideStart(pcmFile, junction, head, context, episodeId)
            } else {
                // 干→水：小节目终点
                ProgramBoundaryDetector.decideEnd(pcmFile, junction, head, context, episodeId)
            }
            val b = decision.boundaryMs
            if (!decision.isUsable || b == null) {
                ProgramBoundaryDetector.log(
                    context,
                    "精修: junction=${junction}ms boundary=none 置信度=${decision.confidence.cn} 原因=${decision.noneReason ?: decision.reason} for episode=$episodeId"
                )
                skipped++
                continue
            }
            // 保持时间轴连续：只移动这一段接缝，且两侧各留 ≥1.5s（满足硬校验 R2 最短段）
            val newBoundary = b.coerceIn(left.start + 1_500L, right.end - 1_500L)
            if (newBoundary == junction) {
                skipped++
                continue
            }
            left.end = newBoundary
            right.start = newBoundary
            applied++
            ProgramBoundaryDetector.log(
                context,
                "精修: junction=${junction}ms → ${newBoundary}ms（移动${newBoundary - junction}ms）置信度=${decision.confidence.cn} " +
                    "原因=${decision.reason} 特征=${decision.features} for episode=$episodeId"
            )
        }
        ProgramBoundaryDetector.log(
            context,
            "精修完成: 移动接缝${applied}处，保持不动${skipped}处（含boundary=none），总段数${segments.size} for episode=$episodeId"
        )
        return applied
    }

    /**
     * v3.1.243-fix: 扫描PCM窗响度+谐波比，返回段内"歌曲/片花"区间。
     * 取代 v3.1.242 的反向zcr判据：
     * - 音乐/片花响度偏高且无人声周期性语音 → rms>SONG_RMS_MIN 且 harm<SONG_HARM_MAX；
     * - 相邻音乐窗间隔 <= SONG_MERGE_GAP_MS 合并为同一段（片花内有间断）；
     * - 单块长度 >= LOUD_MIN_RUN_MS 才算水段，避免切碎。
     * 全窗只读一次PCM，逐窗累计 rms/harm（复用短帧自相关近似谐波比）。
     * @return 区间列表(start, end)毫秒，均已在[startMs,endMs]内裁剪
     */
    private fun findSongRunsByZcr(pcmFile: File, startMs: Long, endMs: Long): List<Pair<Long, Long>> {
        val sr = PCMS_SR
        val startSample = (startMs * sr / 1000).coerceAtLeast(0)
        val endSample = endMs * sr / 1000
        if (endSample - startSample < PCMS_FFT_N) return emptyList()
        val byteLen = ((endSample - startSample) * 2).toInt()
        return try {
            val bytes = ByteArray(byteLen)
            var read = 0
            java.io.RandomAccessFile(pcmFile, "r").use { raf ->
                raf.seek(startSample * 2)
                while (read < bytes.size) {
                    val n = raf.read(bytes, read, bytes.size - read)
                    if (n < 0) break
                    read += n
                }
            }
            if (read < PCMS_FFT_N * 2) return emptyList()
            val nSamples = read / 2
            val samples = ShortArray(nSamples)
            for (k in 0 until nSamples) {
                val low = bytes[k * 2].toInt() and 0xFF
                val high = bytes[k * 2 + 1].toInt() and 0xFF
                samples[k] = (low or (high shl 8)).toShort()
            }
            val winN = (LOUD_WIN_S * sr).toInt()     // 16000
            val hopN = (LOUD_HOP_S * sr).toInt()     // 4000
            // 每窗: 响度RMS、谐波比(短帧自相关峰/DC)
            val isSongWindow = java.util.ArrayList<Boolean>()
            var pos = 0
            while (pos + winN <= nSamples) {
                var sumSq = 0.0
                for (j in 0 until winN) {
                    val s = samples[pos + j].toInt()
                    sumSq += (s * s).toDouble()
                }
                val rms = kotlin.math.sqrt(sumSq / winN)
                // 谐波比：用若干子帧自相关峰值(基频可能在 60~400Hz → 滞后 40~266 样)近似
                val harm = if (rms > 1.0) {
                    val frameN = 480     // 30ms子帧
                    var harmSum = 0.0; var nFrame = 0
                    var fPos = 0
                    while (fPos + frameN <= winN) {
                        var dc = 0.0
                        for (j in 0 until frameN) {
                            val v = samples[pos + fPos + j].toInt()
                            dc += (v * v).toDouble()
                        }
                        if (dc > 1e-6) {
                            var best = 0.0
                            for (lag in 40..266) {   // 约60~400Hz
                                var c = 0.0
                                for (j in 0 until frameN - lag) {
                                    c += samples[pos + fPos + j].toInt() * samples[pos + fPos + j + lag].toInt()
                                }
                                if (c > best) best = c
                            }
                            harmSum += best / dc
                            nFrame++
                        }
                        fPos += frameN
                    }
                    if (nFrame > 0) harmSum / nFrame else 0.0
                } else 0.0
                val isSong = rms > SONG_RMS_MIN && harm < SONG_HARM_MAX
                isSongWindow.add(isSong)
                pos += hopN
            }
            if (isSongWindow.size < 4) return emptyList()
            // 合并连续/近邻歌曲窗为 run（间隔<=SONG_MERGE_GAP_MS视为同一首），以窗口下标记录便于算密度。
            val idxRuns = mutableListOf<IntArray>()   // each [rs, re] inclusive window index
            var rs = -1
            var re = -1
            for (k in isSongWindow.indices) {
                if (isSongWindow[k]) {
                    if (rs < 0) rs = k
                    re = k
                } else {
                    if (rs >= 0) {
                        if (idxRuns.isNotEmpty()) {
                            val last = idxRuns.last()
                            val gapStart = winToMs(startMs, rs)
                            // 当前洞（last.end -> rs）不超过 SONG_MERGE_GAP_MS 则扩张连通
                            if (gapStart - winToMs(startMs, last[1], LOUD_WIN_S) <= SONG_MERGE_GAP_MS) {
                                idxRuns[idxRuns.size - 1] = intArrayOf(last[0], re)
                                rs = -1; re = -1
                                continue
                            }
                        }
                        idxRuns.add(intArrayOf(rs, re))
                        rs = -1; re = -1
                    }
                }
            }
            if (rs >= 0) {
                if (idxRuns.isNotEmpty()) {
                    val last = idxRuns.last()
                    val gapStart = winToMs(startMs, rs)
                    if (gapStart - winToMs(startMs, last[1], LOUD_WIN_S) <= SONG_MERGE_GAP_MS) {
                        idxRuns[idxRuns.size - 1] = intArrayOf(last[0], re)
                    } else {
                        idxRuns.add(intArrayOf(rs, re))
                    }
                } else {
                    idxRuns.add(intArrayOf(rs, re))
                }
            }
            // v3.1.244-fix: 密度门控 + 最短时长 + clip 段界。
            // v3.1.243 的"rms>SR & harm<SH"窗级判据会把长干段切出大量歌曲段(03-07-3 22段/03-07-9 39段)，
            // 并打散歌曲为干-song交替(用户反馈:歌曲被分4段+总分段偏多)。改为：
            //  - 合并间隔放宽到30s，把歌内软段/歌唱间歇连成一整条歌（治碎段）；
            //  - 仅当合并后 run 的"音乐窗占比">=SONG_DENSITY_MIN 才切为歌（滤掉讲话中低频缀乐合成的幻影run）；
            //  - 长度>=LOUD_MIN_RUN_MS 才切（跳过讲话里短促片花）。
            idxRuns
                .asSequence()
                .map { r ->
                    val span = (r[1] - r[0] + 1).coerceAtLeast(1)
                    val dense = isSongWindow.subList(r[0], r[1] + 1).count { it }.toFloat() / span
                    Triple(r[0], r[1], dense)
                }
                .filter { it.third >= SONG_DENSITY_MIN }
                .map { winToMs(startMs, it.first) to winToMs(startMs, it.second, LOUD_WIN_S) }
                .map { maxOf(it.first, startMs) to minOf(it.second, endMs) }
                .filter { (it.second - it.first) >= LOUD_MIN_RUN_MS }
                .toList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** 把窗索引换算成毫秒。startMs为段起点；end窗额外加上一个窗长以覆盖整窗。 */
    private fun winToMs(startMs: Long, winIdx: Int, winLenS: Double = 0.0): Long {
        return startMs + ((winIdx * LOUD_HOP_S + winLenS) * 1000).toLong()
    }

    /** v3.2.4-fix: 合并间隔<=PCMS_MERGE_GAP_MS的相邻讲话run；合并结果超过PCMS_RUN_MAX_MS则不再扩张。 */
    private fun mergeNearbySpeechRuns(runs: List<Pair<Long, Long>>): List<Pair<Long, Long>> {
        if (runs.size <= 1) return runs
        val out = mutableListOf<Pair<Long, Long>>()
        var (cs, ce) = runs[0]
        for (k in 1 until runs.size) {
            val (ns, ne) = runs[k]
            if (ns - ce <= PCMS_MERGE_GAP_MS && (ne - cs) <= PCMS_RUN_MAX_MS) {
                ce = ne
            } else {
                out.add(cs to ce)
                cs = ns
                ce = ne
            }
        }
        out.add(cs to ce)
        return out
    }

    /**
     * v3.1.230-fix: 同句/相邻讲话合并（V3 加大间隙与上限）。
     * 相对 mergeNearbySpeechRuns：
     * - 合并间隙 2.5s->4s(PCMS_MERGE_GAP_MS_V3)：覆盖更长的呼吸/换气停顿，避免同一句话被切成多段；
     * - 单段上限 20s->45s(PCMS_RUN_MAX_MS_V3)：长段主持人讲解/朗诵不被 20s 上限截断成多个碎片。
     */
    private fun mergeNearbySpeechRunsV3(runs: List<Pair<Long, Long>>): List<Pair<Long, Long>> {
        if (runs.size <= 1) return runs
        val out = mutableListOf<Pair<Long, Long>>()
        var (cs, ce) = runs[0]
        for (k in 1 until runs.size) {
            val (ns, ne) = runs[k]
            if (ns - ce <= PCMS_MERGE_GAP_MS_V3 && (ne - cs) <= PCMS_RUN_MAX_MS_V3) {
                ce = ne
            } else {
                out.add(cs to ce)
                cs = ns
                ce = ne
            }
        }
        out.add(cs to ce)
        return out
    }

    /**
     * v3.1.230-fix: 把相邻的"干 + 短水 + 干"归并成一个完整讲话段。
     * 用途：rescueSpeechByPcmScanInWater 抢救出的短讲话彼此独立成段，且与相邻大段讲话之间
     * 残留短水段(呼吸/停顿，通常<=4s)，造成过多碎片(用户反馈"一句话被切开""不与后文合并")。
     * 归并规则：
     * - 扫描排序后的分段，若存在 干段-W段-干段，且中间 W 段为水(label 为 isWaterLabel 或"水"、
     *   "静音")、时长<=PCMS_FRAG_GAP_MS，则把三段合并为一个 干 段(取左侧 label，hasVoice=true)；
     * - 结果段以左侧干的 label 为主、覆盖到右侧干 end，中间水被吸收；
     * - 真实长水段(歌曲)因超窗不被吸收，护住歌曲完整性。
     * @return 归并次数
     */
    private fun mergeAdjacentSpeechFragments(segments: MutableList<VoiceSegment>): Int {
        if (segments.size <= 2) return 0
        segments.sortBy { it.start }
        var merged = 0
        var i = 1
        while (i < segments.size - 1) {
            val left = segments[i - 1]
            val mid = segments[i]
            val right = segments[i + 1]
            val isDry = { s: VoiceSegment -> s.hasVoice }
            val midDur = mid.end - mid.start
            val midIsWater = !mid.hasVoice && midDur <= PCMS_FRAG_GAP_MS
            if (isDry(left) && midIsWater && isDry(right)) {
                // 合并 left+mid+right -> left(extend to right.end)
                val mergedSeg = left.copy(end = right.end)
                segments.removeAt(i)      // remove mid
                segments.removeAt(i)      // remove right (was i+1)
                segments[i - 1] = mergedSeg
                merged++
            } else {
                i++
            }
        }
        return merged
    }

    /**
     * v3.1.230-fix: 把"孤立于长水段中的极短抢救干段"还原为水段，护住歌曲完整性。
     * 场景：歌曲内带人声演唱/和声片段会被 findSpeechRunsInPcm 误判为短讲话抢救成干段，
     * 且这些小段（1.5~4s）被两侧歌曲水段包裹，mergeAdjacentSpeechFragments(干-短水-干)
     * 因中间是长水段无法归并，导致歌曲被切成多段、整集段数偏多（用户反馈"歌曲仍被截为六段"）。
     * 规则（v3.1.232 收紧误判面，护歌优先；v3.1.233 不再依赖 isSimulated）：
     * - 段 must be 干 && 时长<=PCMS_TINY_DRY_MS
     * - 左、右相邻段都必须是"水"（hasVoice=false）——表明该干段深埋于歌曲中间。
     *   去除 v3.1.231 过严的"两侧均>8s"门槛：歌唱演唱微段往往一侧水段较短，但两侧都是水
     *   这一本质特征已足够判别"非连续讲话"，故仅要求相邻两侧均为水段即可还原。
     * - 真正要保留的无BGM主持讲话(如101:38~41，约7.8s)通常>PCMS_TINY_DRY_MS(4s)，不受影响。
     * - 满足则把该干段并回左侧水段（还原为歌曲的一部分）
     * @return 还原次数
     */
    private fun reabsorbTinyIsolatedSpeech(
        segments: MutableList<VoiceSegment>,
        layer2SpeechRuns: List<VoiceSegment>,
        pcmFile: File?
    ): Int {
        if (segments.size <= 2) return 0
        segments.sortBy { it.start }
        var reabsorbed = 0
        var i = 1
        while (i < segments.size - 1) {
            val left = segments[i - 1]
            val cur = segments[i]
            val right = segments[i + 1]
            val curDur = cur.end - cur.start
            // v3.2.64-fix: 模型锚点豁免——抢救出的干段若与第二层YAMNet语音锚点重叠>=2秒，
            // 视为真实主持讲话（含带BGM讲话：isCleanSpeechSegment 因响度超标判 false 会误吞），
            // 不还原回水。根因（用户反馈 20250918 1:58:00~1:58:14 讲话被吞入指纹水货段末尾）：
            // 抢救线切出14s讲话(isSimulated=true、<=60s、两侧皆水)后，带BGM讲话响度>SONG_RMS_MIN
            // → isCleanSpeechSegment 判"非清声讲话" → !false=true → 被当歌曲人声块吞回水段。
            // 歌曲人声块 YAMNet 通常判 Music、锚点不覆盖，仍照常还原护歌。
            val modelSpeechOverlap = layer2SpeechRuns.any { d ->
                d.hasVoice && d.start < cur.end && d.end > cur.start &&
                    (minOf(d.end, cur.end) - maxOf(d.start, cur.start)) >= 2000L
            }
            val isolated =
                // v3.1.238-fix: 在"来源门控"之上新增"内容门控"，避免误吞真实主持讲话。
                // 根因回顾：
                //  v3.1.236 曾改用 isMusicLikePcm(谐波比≥0.5) 做声学判据——本音频谐波比普遍只有~0.13，
                //  从未达到0.5，导致夹在水段间的干段一律判"非音乐"而 0 还原 → 歌曲被切成"三干三水"。
                //  v3.1.237 改回 isSimulated 来源门控并放宽到60s，还原太激进(实测还原103个)，
                //  把 PCM 扫描抢救出的"干净主持讲话"(也是 isSimulated=true、也夹在水段间)
                //  一并还原回水段 → 用户反馈"前一小节目末尾+歌曲+那几秒主持人讲话又并成一段"(回归)。
                //  结论：靠 isSimulated 无法区分"歌曲里被误切的人声块"与"真实清声主持讲话"——
                //  后者经 PCM 扫描抢救时本就满足 低过零率+低平坦度(干净讲话) 特征；
                //  因此还原前用 PCM 内容复核：仅当该干段"不是干净清声讲话"(带音乐/噪声)时才还原进歌。
                //  这样：真讲话(低zcr/flat)→保留独立成段；歌曲人声块(高zcr/flat)→还原，护住歌曲并降段数。
                //  v3.2.64-fix: 响度复核对"带BGM主持人讲话"失效(BGM抬高rms→判非清声→误吞)，
                //  叠加 YAMNet 锚点豁免兜底（见上方 modelSpeechOverlap）。
                cur.hasVoice &&
                    cur.isSimulated &&
                    curDur in 1..PCMS_TINY_DRY_MS &&
                    !isCleanSpeechSegment(pcmFile, cur.start, cur.end) &&
                    !modelSpeechOverlap &&
                    !left.hasVoice && !right.hasVoice
            if (isolated) {
                // v3.1.233-fix: 把左侧水段扩展到右侧水段的末尾，一次性把
                // 水-干-水（以及嵌套的水-干-水-干-水…）全并回一个连续水段。
                // 修复 v3.1.231/232 只扩到 dry.end 导致"两个连续水分段未合并"的问题。
                val mergedWater = left.copy(end = maxOf(cur.end, right.end))
                segments.removeAt(i)   // remove cur
                segments.removeAt(i)   // now i points to right (was i+1)
                segments[i - 1] = mergedWater
                reabsorbed++
                // 不递增：新的 mergedWater 可能与下一个干段再次构成 水-干-水 链式结构，
                // 使整首被误切的歌一次全部还原为一个连续水段。
            } else {
                i++
            }
        }
        // 最后再合并一次相邻水段（把还残留的相邻水段连起来，消除"连续水分段"）
        mergeAdjacentWaterSegments(segments)
        return reabsorbed
    }

    /** v3.1.233-fix: 合并相邻的连续水段为一段（消除"两个连续水分段未合并"）。 */
    private fun mergeAdjacentWaterSegments(segments: MutableList<VoiceSegment>) {
        if (segments.size <= 1) return
        var i = 0
        while (i < segments.size - 1) {
            val a = segments[i]
            val b = segments[i + 1]
            if (!a.hasVoice && !b.hasVoice) {
                segments.removeAt(i + 1)
                segments[i] = a.copy(end = b.end)
                // 不递增，继续与下一个水段合并
            } else {
                i++
            }
        }
    }

    /**
     * v3.1.239-fix: 最终合并"无缝相邻的同类型段"。
     * 根因与作用见调用处注释。本函数作为整条后处理链路最后一环，把相邻且首尾相接
     * （时间上无缝，gap<=10ms容差）的同类型段合并为一段：
     *  - 同属"干"：both.hasVoice == true，合并为一个连续干货段（主持人或歌曲人声的连续讲话）。
     *  - 同属"水"：两个非干段（hasVoice=false，含水货/指纹水货/歌曲/音乐/静音等一切应跳过内容）。
     * 绝不在干/水之间合并（不推翻既有分类）。合并受最大长度上限约束：
     *  - 干段：不超 MAX_DRY_SEGMENT_LENGTH_MS（30分钟，v3.2.63 由 DRY_MERGE_CAP_MS 10分钟
     *    对齐到 R3 硬规则上限，修复连续干货不合并——与"水段合并上限==R3水段上限"的对称模式一致）
     *  - 水段：不超 MAX_WATER_SEGMENT_LENGTH_MS（10分钟，v3.2.50 由5分钟放宽，修复连续水分段不合并）
     * @return 合并次数
     */
    private fun mergeConsecutiveSameTypeSegments(segments: MutableList<VoiceSegment>): Int {
        if (segments.size <= 1) return 0
        segments.sortBy { it.start }
        var merged = 0
        var i = 0
        while (i < segments.size - 1) {
            val a = segments[i]
            val b = segments[i + 1]
            // v3.2.77-fix: 同型相邻缝容忍 10ms→1.5秒（R2 碎段同级阈值）。
            // 用户实测仍见"连续干货/连续水分不合并"：第2层分批产出、填充静音、
            // 切割重排等环节会在两个同型段之间留下几十~几百毫秒的时间缝，
            // 10ms 的严格无缝条件拒绝合并，段间缝成为"连续但不合并"的残留。
            // 缝内无内容（时间轴洞），并入合并段后 R1 覆盖不受影响。
            val contiguous = b.start <= a.end + 1500
            val sameDry = a.hasVoice && b.hasVoice
            // v3.2.63-fix 根因2: 水侧合并不再要求两侧都是 isWaterLabel。
            // 此前 "歌曲/音乐" 标签不在 isWaterLabel 内（仅水货/指纹水货/水货(漏判召回)），
            // 导致 "歌曲+水货"、"指纹水货+歌曲" 等两个非干段（都应跳过）因标签不同被判为
            // 不同类型而永不合并。日志实证（最终结果中并排残留，合并后均<10分钟上限）：
            //  09-19-3 指纹水货173.8s+歌曲82.9s、09-19-10 歌曲28.9s+指纹水货323.1s、
            //  09-26-3 歌曲241.3s+水货188.2s。
            // 现统一按 hasVoice 分型：两个非干段即同类型，可合并（仍受水段上限约束）。
            val sameWater = !a.hasVoice && !b.hasVoice
            val sameType = sameDry || sameWater
            if (contiguous && sameType) {
                val newEnd = maxOf(a.end, b.end)
                // 长度上限检查，避免合并成超长巨段
                val newLen = newEnd - a.start
                val tooLong = if (sameDry) {
                    // v3.2.63-fix 根因1: 干段合并上限由 DRY_MERGE_CAP_MS(10分钟) 对齐到
                    // R3 硬规则上限 MAX_DRY_SEGMENT_LENGTH_MS(30分钟)——与水段合并上限
                    // == R3 水段上限 的既有对称模式一致。此前 10 分钟上限使两个各自合法
                    // 的相邻干货段合计超 10 分钟即被拒、并排残留：
                    //  日志实证 09-22-1 5255104~5832960(9.6分钟)+5832960~5894784(61.8秒)
                    //  =10.66分钟被拒；09-17-1 871744~920960(49秒)+920960~1572948(10.9分钟)
                    //  =11.7分钟被拒。
                    // 超 30 分钟的合并仍被拒绝（由 R3 如实上报）；片花/歌曲边界由其后的
                    // cutSongByLoudnessJump / cutByFingerprintWaterRanges 切出为"歌曲"段
                    // （类型变化）保留，而不是保留无意义的干货内部分界。
                    newLen >= MAX_DRY_SEGMENT_LENGTH_MS
                } else {
                    newLen >= MAX_WATER_SEGMENT_LENGTH_MS
                }
                if (tooLong) {
                    i++
                    continue
                }
                segments.removeAt(i + 1)
                // v3.2.63: 跨标签合并（歌曲+水货、静音+水货等）时保留较长一侧的标签，
                // 由占时更长的内容决定显示名，避免短片段标签覆盖主体内容。
                val keepLabel = if (b.end - b.start > a.end - a.start) b.label else a.label
                segments[i] = a.copy(end = newEnd, label = keepLabel)
                merged++
                // 不递增：新的合并段可能与下一个同类型段再次构成连续段
            } else {
                i++
            }
        }
        return merged
    }

    /**
     * v3.1.221-fix: 水段内嵌短人声抢救。
     * 根因：指纹层(层1/层3)可把整段(如97~101分钟)标记为"指纹水货"，期间若穿插主持人
     * 数秒讲话(无背景音乐)，第二层YAMNet已将其识别为干货段，但会被指纹水段与后续合并吸收。
     * 方法：以第二层识别出的短干段(≤MAX_SPEECH_RESCUE_MS、与水段重叠部分≤上限)为锚点，
     * 把该段从水段内部重新切出为干货段，保证"短讲话不被合并到歌曲/水段末尾"。
     * 适用于所有水段(含未超长的歌曲块)，因用户将其视为最基本要求。
     * @param layer2SpeechRuns 第二层YAMNet产出的干段(含主持人讲话)
     * @return 抢救出的短讲话段数量
     */
    private fun rescueShortSpeechInWater(
        segments: MutableList<VoiceSegment>,
        layer2SpeechRuns: List<VoiceSegment>,
        pcmFile: File?
    ): Int {
        if (segments.size <= 1 || layer2SpeechRuns.isEmpty()) return 0
        segments.sortBy { it.start }
        var rescueCount = 0
        var i = segments.size - 1
        while (i >= 0) {
            val seg = segments[i]
            if (seg.hasVoice || !isWaterLabel(seg.label)) { i--; continue }
            // 与当前水段重叠、且在水段内部分时长≤MAX_SPEECH_RESCUE_MS(15s)的第二层干段（短主持人讲话）
            val embedded = layer2SpeechRuns
                .filter { dry ->
                    dry.hasVoice &&
                        dry.start < seg.end && dry.end > seg.start &&
                        (minOf(dry.end, seg.end) - maxOf(dry.start, seg.start)) <= MAX_SPEECH_RESCUE_MS
                }
                .map { dry ->
                    VoiceSegment(
                        start = maxOf(dry.start, seg.start),
                        end = minOf(dry.end, seg.end),
                        hasVoice = true,
                        label = dry.label ?: "干货",
                        isSimulated = dry.isSimulated
                    )
                }
                .sortedBy { it.start }
            // v3.2.12-fix: 对候选做频谱"非音乐"确认（与 VAD 抢救线对齐）。
            // MAX_SPEECH_RESCUE_MS 放宽到 15s 后，用 isMusicLikePcm 过滤掉被 YAMNet 误判为干段
            // 的歌曲人声/乐音片段，护住完整歌曲不被切成上百块口播碎段。
            // v3.2.64-fix: 贴边块豁免该确认——带BGM主持人讲话响度超标被误判音乐而拒救，
            // 是"指纹水货分段末尾几秒/十几秒讲话未被抢救"的主根因之一（三处同修）。
            val confirmed = if (pcmFile != null && pcmFile.exists()) {
                embedded.filter { atSegEdge(it.start, it.end, seg) || !isMusicLikePcm(pcmFile, it.start, it.end) }
            } else {
                embedded
            }
            if (confirmed.isEmpty()) { i--; continue }
            // 用内嵌干段边界把水段切成 水/干/水/干/水...
            val pieces = mutableListOf<VoiceSegment>()
            var cur = seg.start
            for (dry in confirmed) {
                if (dry.start > cur) {
                    pieces.add(seg.copy(start = cur, end = dry.start, hasVoice = false, label = seg.label))
                }
                pieces.add(dry)
                cur = dry.end
            }
            if (cur < seg.end) {
                pieces.add(seg.copy(start = cur, end = seg.end, hasVoice = false, label = seg.label))
            }
            if (pieces.size > 1) {
                // 会话保护：保证后处理才调用，避免影响正在使用的段
                segments.removeAt(i)
                segments.addAll(i, pieces)
                rescueCount += confirmed.size
                i += pieces.size - 1
            }
            i--
        }
        return rescueCount
    }

    /**
     * v3.1.224-fix: 水段内嵌短人声抢救（第二层-A VAD + PCM频谱确认回退）。
     * 根因：第二层-B YAMNet只对VAD区间做分类，可能把"无BGM主持人讲话"判作MUS(音乐)，
     * 导致 [layer2SpeechRuns] 干段锚点缺失，101:38~101:41 这类短讲话仍被指纹水段合并吸收。
     * 方法：以 Silero VAD 检测到的"短语音窗口"(纯语音活动，不依赖YAMNet类别裁决) 为补充锚点，
     * 并对每个候选窗口做轻量 PCM 频谱谐波比分析，仅抢救"非音乐/非歌唱"的真讲话；
     * 强谐波(歌曲/乐音)窗口一律不切，护住完整歌曲。在 [rescueShortSpeechInWater] 之后调用。
     * @return 抢救出的短讲话段数量
     */
    private fun rescueSpeechByVadAndPcmInWater(
        segments: MutableList<VoiceSegment>,
        vadRanges: List<Pair<Long, Long>>,
        pcmFile: File?
    ): Int {
        if (segments.size <= 1 || vadRanges.isEmpty() || pcmFile == null || !pcmFile.exists()) return 0
        segments.sortBy { it.start }
        var rescueCount = 0
        var i = segments.size - 1
        while (i >= 0) {
            val seg = segments[i]
            if (seg.hasVoice || !isWaterLabel(seg.label)) { i--; continue }
            // 以VAD短语音窗口为锚点：与水段重叠且在[MIN,MAX]秒窗口内
            val embedded = vadRanges
                .mapNotNull { vr ->
                    val oStart = maxOf(vr.first, seg.start)
                    val oEnd = minOf(vr.second, seg.end)
                    val overlap = oEnd - oStart
                    if (overlap in VAD_RESCUE_MIN_MS..MAX_SPEECH_RESCUE_MS) {
                        VoiceSegment(start = oStart, end = oEnd, hasVoice = true, label = "干货", isSimulated = false)
                    } else null
                }
                .distinctBy { it.start to it.end }
                .sortedBy { it.start }
            if (embedded.isEmpty()) { i--; continue }
            // v3.2.22-fix: 恢复 v3.2.18 的指纹水区抑制（深埋判据，见 isDeepInFingerprintWater）。
            // 仅过滤"完全落在>=15s指纹区间内、且距两端均>=3s"的VAD锚点（真实台标/片头/歌曲），
            // 防止抢救线把片头内部口播挖成干段后被归并线吞入大干段；贴边人声照常救回。
            // v3.2.65-fix: 贴水段边缘(<=3s)的锚点豁免深埋——深埋判据看指纹区间而非水段，
            // 段尾的17秒路况播报可能距区间两端>=3s被错误拦下（区间可远长于水段）。
            val outsideFpEmbedded = embedded.filter { atSegEdge(it.start, it.end, seg) || !isDeepInFingerprintWater(it.start, it.end) }
            if (outsideFpEmbedded.isEmpty()) { i--; continue }
            // 频谱"非音乐"确认：过滤掉强谐波(音乐/歌唱)的VAD窗口，只抢救真正的无BGM短讲话
            // v3.2.64-fix: 贴边块豁免——带BGM讲话响度超标被误判音乐拒救（三处同修之一）。
            val confirmed = outsideFpEmbedded.filter { atSegEdge(it.start, it.end, seg) || !isMusicLikePcm(pcmFile, it.start, it.end) }
            if (confirmed.isEmpty()) { i--; continue }
            // 每个水段最多抢救N个，防止过度切开整段歌曲的口播
            val rescuedDry = confirmed.take(VAD_RESCUE_PER_WATER_MAX)
            val pieces = mutableListOf<VoiceSegment>()
            var cur = seg.start
            var rescued = 0
            for (dry in rescuedDry) {
                if (dry.start > cur) {
                    pieces.add(seg.copy(start = cur, end = dry.start, hasVoice = false, label = seg.label))
                }
                pieces.add(dry)
                rescued++
                cur = dry.end
            }
            if (cur < seg.end) {
                pieces.add(seg.copy(start = cur, end = seg.end, hasVoice = false, label = seg.label))
            }
            if (pieces.size > 1) {
                segments.removeAt(i)
                segments.addAll(i, pieces)
                rescueCount += rescued
                i += pieces.size - 1
            }
            i--
        }
        return rescueCount
    }

    /**
     * v3.1.224-fix: 判定一段PCM是否"音乐/歌唱"。用于抢救前的非音乐确认。
     * v3.2.15-fix: 判据由"谐波比>=0.50"改为"响度超限"。原因：v3.1.243真值显示此类节目中
     * 谐波比反向——清声主持讲话harm≈0.547反而高于唱歌(0.445)/片花(0.422)，旧判据把真实讲话
     * 一律当音乐拒救（用户反馈：10秒主持人讲话仍并入指纹水段）。电台成品响度归一化后，
     * 音乐/唱歌/片花偏响(rms≈4700)、清声讲话偏轻(rms≈3600)，SONG_RMS_MIN(4200)恰在其间。
     * 新判据：活动帧(rms>=PCMS_RMS_MIN)中"响帧"(rms>SONG_RMS_MIN)占比>=50%→音乐，不抢救；
     * 无活动帧或读取出错时按"音乐"处理（保守不抢救）。
     */
    private fun isMusicLikePcm(pcmFile: File, startMs: Long, endMs: Long): Boolean {
        val sr = 16000
        try {
            val startSample = (startMs * sr / 1000).coerceAtLeast(0)
            val endSample = endMs * sr / 1000
            if ((endSample - startSample) < MUSIC_PROBE_FFT_N) return true
            val byteLen = ((endSample - startSample) * 2).toInt()
            java.io.RandomAccessFile(pcmFile, "r").use { raf ->
                raf.seek(startSample * 2)
                val bytes = ByteArray(byteLen)
                val nRead = raf.read(bytes)
                if (nRead < MUSIC_PROBE_FFT_N * 2) return true
                val sampleCount = nRead / 2
                val samples = ShortArray(sampleCount)
                for (k in 0 until sampleCount) {
                    val low = bytes[k * 2].toInt() and 0xFF
                    val high = bytes[k * 2 + 1].toInt() and 0xFF
                    samples[k] = (low or (high shl 8)).toShort()
                }
                var activeFrames = 0
                var loudFrames = 0
                var pos = 0
                while (pos + MUSIC_PROBE_FFT_N <= sampleCount) {
                    var sumSq = 0.0
                    for (j in 0 until MUSIC_PROBE_FFT_N) {
                        val s = samples[pos + j].toInt()
                        sumSq += (s * s).toDouble()
                    }
                    val rms = kotlin.math.sqrt(sumSq / MUSIC_PROBE_FFT_N)
                    if (rms >= PCMS_RMS_MIN) {
                        activeFrames++
                        if (rms > SONG_RMS_MIN) loudFrames++
                    }
                    pos += MUSIC_PROBE_HOP
                }
                if (activeFrames == 0) return true // 无活动帧→保守视作音乐，不抢救
                return (loudFrames.toFloat() / activeFrames) >= 0.5f
            }
        } catch (_: Exception) {
            return true // 出错保守处理：不抢救
        }
    }

    /** v3.1.224-fix: 原地迭代基-2 FFT（n为2的幂，实部re, 虚部im）。 */
    private fun fftRadix2(re: FloatArray, im: FloatArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j or bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = 2.0 * kotlin.math.PI / len
            val wRe = kotlin.math.cos(ang).toFloat()
            val wIm = kotlin.math.sin(ang).toFloat()
            var i = 0
            while (i < n) {
                var curRe = 1f
                var curIm = 0f
                for (m in 0 until len / 2) {
                    val tRe = curRe * re[i + m + len / 2] - curIm * im[i + m + len / 2]
                    val tIm = curRe * im[i + m + len / 2] + curIm * re[i + m + len / 2]
                    re[i + m + len / 2] = re[i + m] - tRe
                    im[i + m + len / 2] = im[i + m] - tIm
                    re[i + m] += tRe
                    im[i + m] += tIm
                    val nRe = curRe * wRe - curIm * wIm
                    curIm = curRe * wIm + curIm * wRe
                    curRe = nRe
                }
                i += len
            }
            len = len shl 1
        }
    }
    private fun mergeAdjacentSegments(segments: List<VoiceSegment>): MutableList<VoiceSegment> {
        if (segments.isEmpty()) return mutableListOf()
        val sorted = segments.sortedBy { it.start }.map { it.copy() }.toMutableList()

        // v3.1.98: 合并间隔从10s放宽到20s，减少总分段数
        val MAX_WATER_MERGE_GAP_MS = 20000L // 20秒
        // v3.1.135: 最大水段长度限制，防止主持人讲话区域被误合并到水段。
        // 根因：YAMNet可能将12-16分钟的主持人讲话误分类为水，或YAMNet层被跳过，
        // 导致mergeAdjacentSegments Pass 2将相邻水段无限合并，吞没讲话区域。
        // 5分钟（300秒）是一个合理的上限——正常水段（纯音乐/广告）不会超过5分钟。
        // v3.2.50: 5分钟→10分钟，与类常量对齐（修复相邻水段合并拒绝残留）。
        val MAX_WATER_SEGMENT_LENGTH_MS = 600_000L // 10分钟

        // Pass 1: 合并相邻同类型片段（原有合并逻辑）
        // v3.1.135: 对水段增加MAX_WATER_SEGMENT_LENGTH_MS限制，防止YAMNet水段与指纹水段相邻合并导致超长
        var changed = true
        while (changed) {
            changed = false
            for (i in 0 until sorted.size - 1) {
                val curr = sorted[i]
                val next = sorted[i + 1]
                if (curr.hasVoice == next.hasVoice
                        && isWaterLabel(curr.label) == isWaterLabel(next.label)
                        && next.start <= curr.end + 10) {
                    // v3.1.135: 水段合并检查长度限制
                    if (isWaterLabel(curr.label) && (next.end - curr.start) >= MAX_WATER_SEGMENT_LENGTH_MS) continue
                    // v3.2.4-fix: 干货段合并检查长度限制，防止VAD回退连续干段合并为1个巨段
                    // v3.1.255: 干段合并上限 DRY_MERGE_CAP_MS（v3.2.47 放宽为10分钟），防止片花/讲话被连成十几分钟巨段
                    if (curr.hasVoice && (next.end - curr.start) >= DRY_MERGE_CAP_MS) continue
                    curr.end = maxOf(curr.end, next.end)
                    sorted.removeAt(i + 1)
                    changed = true
                    break
                }
            }
        }

        // Pass 2: 合并被短中间片段分隔的连续水分片段
        // 场景：指纹水货 → 短静音/待处理 → 指纹水货，应合并为一个大水分段
        // v3.1.87: 不合并通过干货（hasVoice=true且非水分）片段，保护YAMNet产出的干货不被吞没
        // v3.1.90: 静音段（label="静音", hasVoice=false）作为合并屏障，防止对所有水货段无限合并
        // v3.1.135: 增加MAX_WATER_SEGMENT_LENGTH_MS限制，防止水段无限合并吞没讲话区域
        changed = true
        while (changed) {
            changed = false
            for (i in 0 until sorted.size - 1) {
                val curr = sorted[i]
                if (!isWaterLabel(curr.label)) continue
                // v3.1.135: 如果当前水段已经超过最大长度，不再合并
                if (curr.end - curr.start >= MAX_WATER_SEGMENT_LENGTH_MS) continue
                var gapMs = 0L
                var j = i + 1
                var hasDryInGap = false
                var hasSilenceInGap = false
                while (j < sorted.size) {
                    val mid = sorted[j]
                    if (isWaterLabel(mid.label)) {
                        if (!hasDryInGap && !hasSilenceInGap) {
                            // v3.1.135: 检查合并后的水段长度是否超过最大长度
                            val mergedEnd = maxOf(curr.end, mid.end)
                            if (mergedEnd - curr.start < MAX_WATER_SEGMENT_LENGTH_MS) {
                                // 找到下一个水分片段，且中间没有干货也没有静音，合并（跳过中间的非水分片段）
                                curr.end = mergedEnd
                                repeat(j - i) { sorted.removeAt(i + 1) }
                                changed = true
                            }
                        }
                        break
                    }
                    // 标记中间有干货段（hasVoice=true且非水分），不合并
                    if (mid.hasVoice && !isWaterLabel(mid.label)) {
                        hasDryInGap = true
                    }
                    // 标记中间有静音段（label="静音", hasVoice=false），作为合并屏障
                    if (!mid.hasVoice && !isWaterLabel(mid.label)) {
                        hasSilenceInGap = true
                    }
                    // 非水分：累积间隔
                    gapMs += mid.end - mid.start
                    if (gapMs > MAX_WATER_MERGE_GAP_MS) break
                    j++
                }
                if (changed) break
            }
        }

        return sorted
    }

    /**
     * v3.0.2: 对干货分段进行音频指纹二次判定。
     * 若某干货片段的指纹与已保存的水分指纹匹配，则将其改为水货。
     * 返回新的分段列表（原始列表不会被修改）。
     */
    private fun applyAudioFingerprintSecondaryCheck(
        context: Context,
        episodeId: String,
        segments: List<VoiceSegment>,
        waterFingerprints: List<AudioFingerprint>
    ): List<VoiceSegment> {
        if (segments.isEmpty() || waterFingerprints.isEmpty()) return segments

        val appContext = context.applicationContext
        var libraryChecked = false
        var libraryOk = false
        val result = segments.map { it.copy() }.toMutableList()

        // v3.1.4: 预解析所有水分指纹并构建分组，同组指纹共享匹配结果
        val parsedWaterFps = waterFingerprints.map { ChromaprintExtractor.parseFingerprint(it.fingerprint) }
        val groups = ChromaprintExtractor.buildFingerprintGroups(parsedWaterFps)
        // 指纹索引 → 组ID 的快速查找
        val fpIndexToGroupId = mutableMapOf<Int, Int>()
        groups.forEach { group -> group.memberIndices.forEach { idx -> fpIndexToGroupId[idx] = group.groupId } }
        // 组ID → 组信息 的快速查找
        val groupIdToGroup = groups.associateBy { it.groupId }
        val fpMsg0 = "指纹二次审核: 水分指纹库共${waterFingerprints.size}条，已分组为${groups.size}组"
        Log.i(TAG, fpMsg0)
        writeFingerprintLog(context, fpMsg0)

        for (i in result.indices) {
            val seg = result[i]
            if (!seg.hasVoice) continue
            if (seg.end - seg.start < MIN_SEGMENT_MS_FOR_FINGERPRINT) continue

            if (!libraryChecked) {
                libraryOk = try { ChromaprintExtractor.ensureLibraryLoaded(appContext) } catch (_: Exception) { false }
                libraryChecked = true
            }
            if (!libraryOk) break

            var tempPcmFile: File? = null
            try {
                tempPcmFile = PcmSegmentExtractor.extractSegmentPcm(appContext, episodeId, seg.start, seg.end)
                if (tempPcmFile == null || !tempPcmFile.exists() || tempPcmFile.length() <= 0) {
                    val fpMsg1 = "指纹二次审核: 片段${seg.start/1000}秒-${seg.end/1000}秒无PCM数据，跳过"
                    Log.w(TAG, fpMsg1)
                    writeFingerprintLog(context, fpMsg1)
                    continue
                }

                val fingerprint = ChromaprintExtractor.extractFingerprintFromFile(tempPcmFile)
                if (fingerprint.isNullOrBlank()) {
                    val fpMsg2 = "指纹二次审核: 片段${seg.start/1000}秒-${seg.end/1000}秒无法提取指纹，跳过"
                    Log.w(TAG, fpMsg2)
                    writeFingerprintLog(context, fpMsg2)
                    continue
                }

                // v3.1.4: 分组匹配逻辑
                var matched = false
                var matchedGroupId: Int? = null
                for (j in waterFingerprints.indices) {
                    val waterFp = waterFingerprints[j]
                    val durationRatio = minOf(seg.end - seg.start, waterFp.durationMs).toFloat() /
                            maxOf(seg.end - seg.start, waterFp.durationMs).toFloat()
                    if (durationRatio < 0.4f) continue  // 时长差异过大，跳过

                    // 先用标准匹配
                    val detail = ChromaprintExtractor.isMatch(fingerprint, waterFp.fingerprint, FINGERPRINT_MATCH_THRESHOLD)
                    if (detail) {
                        matched = true
                        matchedGroupId = fpIndexToGroupId[j]
                        val fpMsg3 = "指纹二次审核: 片段${seg.start/1000}秒-${seg.end/1000}秒直接匹配指纹 #${j}（来源: ${waterFp.episodeId}）"
                        Log.i(TAG, fpMsg3)
                        writeFingerprintLog(context, fpMsg3)
                        break
                    }

                    // 接近阈值时，尝试用伸缩容错比较
                    val stretchDetail = ChromaprintExtractor.compareFingerprintsWithStretch(fingerprint, waterFp.fingerprint)
                    if (stretchDetail.similarity >= FINGERPRINT_MATCH_THRESHOLD) {
                        matched = true
                        matchedGroupId = fpIndexToGroupId[j]
                        val fpMsg4 = "指纹二次审核: 片段${seg.start/1000}秒-${seg.end/1000}秒伸缩匹配指纹 #${j}（来源: ${waterFp.episodeId}，相似度: ${"%.0f".format(stretchDetail.similarity * 100)}%）"
                        Log.i(TAG, fpMsg4)
                        writeFingerprintLog(context, fpMsg4)
                        break
                    }

                    // 如果接近阈值（≥50%），尝试同组其他指纹
                    val groupId = fpIndexToGroupId[j]
                    if (stretchDetail.similarity >= 0.50f && groupId != null) {
                        val group = groupIdToGroup[groupId] ?: continue
                        for (memberIdx in group.memberIndices) {
                            if (memberIdx == j) continue
                            val memberFp = waterFingerprints[memberIdx]
                            val memberDurationRatio = minOf(seg.end - seg.start, memberFp.durationMs).toFloat() /
                                    maxOf(seg.end - seg.start, memberFp.durationMs).toFloat()
                            if (memberDurationRatio < 0.4f) continue
                            // 对组内成员先用伸缩容错比较
                            val memberDetail = ChromaprintExtractor.compareFingerprintsWithStretch(fingerprint, memberFp.fingerprint)
                            if (memberDetail.similarity >= FINGERPRINT_MATCH_THRESHOLD) {
                                matched = true
                                matchedGroupId = groupId
                                val fpMsg5 = "指纹二次审核: 片段${seg.start/1000}秒-${seg.end/1000}秒同组匹配指纹 #${memberIdx}（来源: ${memberFp.episodeId}，相似度: ${"%.0f".format(memberDetail.similarity * 100)}%）"
                                Log.i(TAG, fpMsg5)
                                writeFingerprintLog(context, fpMsg5)
                                break
                            }
                        }
                        if (matched) break
                    }
                }

                if (matched) {
                    seg.hasVoice = false
                    seg.label = "水货"
                    val fpMsg6 = "指纹二次审核: 片段${seg.start/1000}秒-${seg.end/1000}秒被判定为水货（匹配指纹组 #${matchedGroupId}）"
                    Log.i(TAG, fpMsg6)
                    writeFingerprintLog(context, fpMsg6)
                }
            } catch (e: Exception) {
                val fpMsg7 = "指纹二次审核: 片段${seg.start/1000}秒-${seg.end/1000}秒处理异常: ${e.message}"
                Log.e(TAG, fpMsg7)
                writeFingerprintLog(context, fpMsg7)
            } finally {
                try { tempPcmFile?.delete() } catch (_: Exception) {}
            }
        }

        return result
    }

    /**
     * Pre-segment an episode: generate fixed 15-min segments and save to DB.
     * Called before subtitle generation starts.
     */
    fun preSegmentFixed(context: Context, episodeId: String, durationMs: Long) {
        // v3.1.36: 使用PRIORITY_MANUAL确保预分段进度通知始终可见，不被后台会话拦截
        val episodeTitle = try {
            val info = RadioDatabaseHelper.getInstance(context).getEpisodeInfo(episodeId)
            buildSegmentNotificationTitle(context, episodeId, info?.title)
        } catch (_: Exception) { episodeId }
        // v3.1.36: 使用PRIORITY_MANUAL，与手动分段同样的优先级，确保通知始终显示
        SegmentNotificationHelper.startSession(context, episodeId, episodeTitle, SegmentNotificationHelper.PRIORITY_MANUAL)
        SegmentNotificationHelper.update(context, episodeId, episodeTitle, 0, "预分段(15分钟固定)")
        try {
            val dbHelper = RadioDatabaseHelper.getInstance(context)
            // Check if any non-simulated (real AI) segments already exist
            val existing = dbHelper.getVoiceSegments(episodeId)
            val hasAnyRealSegments = existing.isNotEmpty() && existing.any { !it.isSimulated }
            if (hasAnyRealSegments) {
                Log.i(TAG, "preSegmentFixed: episode=$episodeId already has ${existing.count { !it.isSimulated }} real segments (total ${existing.size}), skipping")
                // v2.4.124: Write to precache log for visibility
                val logFile = java.io.File(com.radio.app.RadioApplication.getLogDir(context), "precache/precache.log")
                logFile.parentFile?.mkdirs()
                com.radio.app.utils.FileLogUtils.rotateIfTooLarge(logFile)
                logFile.appendText("[${java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())}] preSegmentFixed: episode=$episodeId already has ${existing.count { !it.isSimulated }} real segments (total ${existing.size}), skipping (durationMs=$durationMs)\n")
                SegmentNotificationHelper.update(context, episodeId, episodeTitle, 1000, "预分段(已存在真实分段)")
                SegmentNotificationHelper.endSession(context, episodeId)
                return
            }
            SegmentNotificationHelper.update(context, episodeId, episodeTitle, 500, "预分段(生成固定分段)")
            val segments = generateFixedSegments(durationMs)
            if (segments.isNotEmpty()) {
                dbHelper.saveVoiceSegments(episodeId, segments)
                dbHelper.updateEpisodeSegmentCount(episodeId, segments.size)
                Log.i(TAG, "preSegmentFixed: saved ${segments.size} fixed segments for episode=$episodeId")
                // v2.4.124: Write to precache log for visibility
                val logFile = java.io.File(com.radio.app.RadioApplication.getLogDir(context), "precache/precache.log")
                logFile.parentFile?.mkdirs()
                com.radio.app.utils.FileLogUtils.rotateIfTooLarge(logFile)
                val segInfo = segments.mapIndexed { i, s -> "seg[$i]: ${s.start}-${s.end}ms (${(s.end - s.start) / 1000}s) ${s.label}" }.joinToString(", ")
                logFile.appendText("[${java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())}] preSegmentFixed: SAVED ${segments.size} fixed 15-min segments for episode=$episodeId (durationMs=$durationMs): $segInfo\n")
            }
            SegmentNotificationHelper.update(context, episodeId, episodeTitle, 1000, "预分段完成")
        } catch (e: Exception) {
            Log.e(TAG, "preSegmentFixed failed: ${e.message}")
        }
        SegmentNotificationHelper.endSession(context, episodeId)
    }

    /**
     * Post-segment an episode: generate segments and save to DB.
     * Called after subtitle generation completes.
     * v2.4.95: Routes based on aiModel setting:
     *   - AI_MODEL_AUDIO_VAD: audio-based (Silero VAD + YAMNet dual model)
     *   - Other models: keyword-based
     * Replaces any existing simulated segments with real classified ones.
     */
    fun postSegmentKeyword(context: Context, episodeId: String, durationMs: Long) {
        try {
            val dbHelper = RadioDatabaseHelper.getInstance(context)
            // Check if real (non-simulated) segments already exist
            val existing = dbHelper.getVoiceSegments(episodeId)
            val hasRealSegments = existing.any { !it.isSimulated }
            if (hasRealSegments) {
                Log.i(TAG, "postSegmentKeyword: episode=$episodeId already has real segments, skipping")
                return
            }

            // v2.4.151: Track timing so we can persist engine + elapsed time for all segment paths.
            val segStartTime = System.currentTimeMillis()
            val settings = com.radio.app.models.AppSettings.getInstance(context)
            var segments: List<VoiceSegment>
            val engineName: String
            val processingTimeMs: Long
            val audioDurationMs: Long

            if (settings.aiModel == com.radio.app.models.AppSettings.AI_MODEL_AUDIO_VAD) {
                // v2.4.95: Audio-based segmentation (Silero VAD + YAMNet)
                // v3.1.265-fix: 双模型音频分段（AI_MODEL_AUDIO_VAD 独立模式）采用
                // v3.1.99 的独立算法（AudioSegmentAnalyzerV399），与三层架构解耦。
                Log.i(TAG, "postSegmentKeyword: using audio-vad mode(v3.1.99独立算法) for episode=$episodeId")
                // v2.4.99: Look up audio URL from database for PCM file finding
                val audioUrl = try {
                    RadioDatabaseHelper.getInstance(context).getEpisodeInfo(episodeId)?.audioUrl
                } catch (_: Exception) { null }
                val result = tryGenerateAudioSegmentsV399(context, episodeId, durationMs, audioUrl)
                segments = result?.segments ?: emptyList()
                engineName = result?.engineName ?: "VAD+YAMNet"
                processingTimeMs = result?.processingTimeMs ?: (System.currentTimeMillis() - segStartTime)
                audioDurationMs = result?.audioDurationMs ?: durationMs
            } else if (settings.aiModel == com.radio.app.models.AppSettings.AI_MODEL_JIU_AI_TING) {
                // v3.2.2: 就AI听方案三层架构
                // 第一层：指纹快筛 → 第二层：双模型判定(VAD+YAMNet) → 第三层：指纹漏判召回
                val fpMsgScheme = "postSegmentKeyword: 就AI听三层架构方案 for episode=$episodeId"
                Log.i(TAG, fpMsgScheme)
                writeFingerprintLog(context, fpMsgScheme)

                val audioUrl = try {
                    RadioDatabaseHelper.getInstance(context).getEpisodeInfo(episodeId)?.audioUrl
                } catch (_: Exception) { null }

                val jiuAiTingResult = generateJiuAiTingSegments(context, episodeId, durationMs, audioUrl)
                if (jiuAiTingResult != null && jiuAiTingResult.segments.isNotEmpty()) {
                    segments = jiuAiTingResult.segments
                    engineName = jiuAiTingResult.engineName
                    processingTimeMs = jiuAiTingResult.processingTimeMs
                    audioDurationMs = durationMs

                    val fpMsgDone = "就AI听三层架构方案完成: ${segments.size}个片段（原干货${jiuAiTingResult.totalDrySegments}段，第一层快筛${jiuAiTingResult.layer1MatchCount}段，第三层召回${jiuAiTingResult.layer3RecallCount}段）"
                    Log.i(TAG, fpMsgDone)
                    writeFingerprintLog(context, fpMsgDone)

                    // v3.2.3-fix: 验证结果异常时不保存，让巡逻下次重试
                    // 如果结果异常（全部干货/全部水分/分段数过少），清空segments让巡逻重试
                    val validationResult = validateThreeLayerResult(segments, durationMs)
                    if (validationResult != null) {
                        val fpMsgAbnormal = "postSegmentKeyword: 三层架构结果验证失败($validationResult)，不保存结果，让巡逻下次重试"
                        Log.w(TAG, fpMsgAbnormal)
                        writeFingerprintLog(context, fpMsgAbnormal)
                        segments = emptyList()
                    }
                } else {
                    segments = emptyList()
                    engineName = "就AI听"
                    processingTimeMs = System.currentTimeMillis() - segStartTime
                    audioDurationMs = durationMs
                    Log.w(TAG, "postSegmentKeyword: 就AI听三层架构方案无结果 for episode=$episodeId")
                }
            } else {
                // Keyword-based segments
                Log.i(TAG, "postSegmentKeyword: using keyword-based for episode=$episodeId")
                engineName = when (settings.aiModel) {
                    com.radio.app.models.AppSettings.AI_MODEL_JIU_AI_TING -> "就AI听"
                    else -> "关键词"
                }
                segments = generateKeywordSegments(context, episodeId, durationMs)
                processingTimeMs = System.currentTimeMillis() - segStartTime
                audioDurationMs = durationMs
            }

            if (segments.isNotEmpty()) {
                dbHelper.saveVoiceSegments(episodeId, segments)
                dbHelper.updateEpisodeSegmentCount(episodeId, segments.size)
                // v2.4.151: Persist engine and timing for permanent display.
                try {
                    val dryCount = segments.count { it.hasVoice }
                    // v3.1.xxx-fix: 记录分段时的版本号，确保UI显示准确的版本号而非最新版本
                    dbHelper.saveSegmentAnalysisInfo(
                        com.radio.app.database.SegmentAnalysisInfo(
                            episodeId = episodeId,
                            engineName = engineName,
                            versionName = BuildConfig.VERSION_NAME,
                            generatedAt = System.currentTimeMillis(),
                            processingTimeMs = processingTimeMs,
                            audioDurationMs = audioDurationMs,
                            segmentCount = segments.size,
                            dryCount = dryCount,
                            waterCount = segments.size - dryCount
                        )
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "postSegmentKeyword: failed to save segment analysis info: ${e.message}")
                }
                Log.i(TAG, "postSegmentKeyword: saved ${segments.size} segments for episode=$episodeId")

                // v3.1.177-fix: 分段完成后广播通知
                try {
                    val intent = Intent("com.radio.app.SEGMENTS_UPDATED")
                    intent.putExtra("episode_id", episodeId)
                    LocalBroadcastManager.getInstance(context).sendBroadcast(intent)
                    Log.i(TAG, "postSegmentKeyword: 已发送SEGMENTS_UPDATED广播 for episode=$episodeId")
                } catch (e: Exception) {
                    Log.w(TAG, "postSegmentKeyword: 发送SEGMENTS_UPDATED广播失败: ${e.message}")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "postSegmentKeyword failed: ${e.message}")
        }
    }

    /**
     * v2.4.176: Pre-segment an episode using the audio segmentation model (Silero VAD + YAMNet).
     * Called by preprocessing patrol when a full PCM file already exists and no real segments
     * have been generated yet. Saves segments, engine info and timing to the database and
     * updates the episode segment count for the episode list.
     *
     * @return true if segments were generated and saved, false otherwise.
     */
    fun preSegmentAudio(
        context: Context,
        episodeId: String,
        durationMs: Long,
        audioUrl: String? = null
    ): Boolean {
        // v3.1.53: 检查全局分段标志，防止并发分段导致通知栏循环。
        // 根因：patrolSubtitleGeneration 每秒扫描节目并调用 preSegmentAudio，如果多个节目
        // 连续触发，通知栏会快速出现消失（startSession/endSession 循环），造成闪烁。
        // patrolSubtitleGeneration 外层已检查此标志，但 patrolSubtitleGeneration 检查后
        // 到 preSegmentAudio 执行之间仍有竞态窗口，所以 preSegmentAudio 自身也要检查。
        if (SegmentNotificationHelper.isSegmenting || isThreeLayerSegmenting) {
            Log.w(TAG, "preSegmentAudio: global segmentation in progress (isSegmenting=true), rejecting request for episode=$episodeId")
            return false
        }

        // v2.4.185: Prevent concurrent analyses for the same episode. The shared segment
        // notification flips between two progress values when two tasks run at once.
        if (!segmentingEpisodes.add(episodeId)) {
            Log.i(TAG, "preSegmentAudio: episode=$episodeId already being segmented, skipping")
            return false
        }

        val dbHelper = RadioDatabaseHelper.getInstance(context)

        try {
            val existing = dbHelper.getVoiceSegments(episodeId)
            if (existing.any { !it.isSimulated }) {
                Log.i(TAG, "preSegmentAudio: episode=$episodeId already has real segments, skipping")
                return false
            }

            val modelDir = AudioSegmentAnalyzer.getModelDir(context)
            if (!AudioSegmentAnalyzer.isModelInstalled(modelDir)) {
                Log.i(TAG, "preSegmentAudio: audio segmentation models not installed, skipping")
                return false
            }

            val episodeInfo = dbHelper.getEpisodeInfo(episodeId)
            val episodeTitle = buildSegmentNotificationTitle(context, episodeId, episodeInfo?.title)

            // v2.4.186: Start a notification session for this episode only when we are actually
            // going to run analysis. Because the helper uses a single notification ID, a later
            // manual segment request will take over the session, and stale pre-segment progress
            // callbacks will be dropped. Background sessions use the lower priority.
            val sessionStarted = SegmentNotificationHelper.startSession(
                context, episodeId, episodeTitle, SegmentNotificationHelper.PRIORITY_BACKGROUND
            )
            if (!sessionStarted) {
                Log.i(TAG, "preSegmentAudio: notification session not started (another session is active), running silently for episode=$episodeId")
            }

            // v2.4.178: Large PCM files are now handled by memory-mapped sample access in
            // AudioSegmentAnalyzer, so the artificial 120MB limit is removed. Pre-segmentation
            // can run on any episode whose full PCM has already been decoded.
            // v3.1.97: 使用用户选择的方案
            Log.i(TAG, "preSegmentAudio: running audio segmentation for episode=$episodeId")

            val settings = AppSettings.getInstance(context)
            val segStartTime = System.currentTimeMillis()
            val segments: List<VoiceSegment>
            val engineName: String
            val processingTimeMs: Long
            val audioDurationMs: Long

            // v2.4.186: Use non-blocking mode so background pre-segmentation skips when
            // another audio analysis (manual or another pre-segment task) is already running.
            if (settings.aiModel == AppSettings.AI_MODEL_JIU_AI_TING) {
                Log.i(TAG, "preSegmentAudio: 使用就AI听三层架构方案 for episode=$episodeId")
                val jiuAiTingResult = generateJiuAiTingSegments(
                    context, episodeId, durationMs, audioUrl,
                    { permille, _, _ ->
                        SegmentNotificationHelper.update(context, episodeId, episodeTitle, permille)
                    }
                )
                if (jiuAiTingResult != null && jiuAiTingResult.segments.isNotEmpty()) {
                    segments = jiuAiTingResult.segments
                    engineName = jiuAiTingResult.engineName
                    processingTimeMs = jiuAiTingResult.processingTimeMs
                    audioDurationMs = durationMs
                } else {
                    Log.w(TAG, "preSegmentAudio: 就AI听三层架构无结果，回退VAD+YAMNet for episode=$episodeId")
                    val result = tryGenerateAudioSegments(
                        context, episodeId, durationMs, audioUrl,
                        progressCallback = { permille, _, _ ->
                            SegmentNotificationHelper.update(context, episodeId, episodeTitle, permille)
                        },
                        blocking = false
                    )
                    segments = result?.segments ?: emptyList()
                    engineName = result?.engineName ?: "VAD+YAMNet"
                    processingTimeMs = result?.processingTimeMs ?: (System.currentTimeMillis() - segStartTime)
                    audioDurationMs = result?.audioDurationMs ?: durationMs
                }
            } else {
                // v3.1.265-fix: 双模型音频分段独立模式（非三层）采用 v3.1.99 独立算法，
                // 与三层架构解耦。三层架构内部的回退仍走 AudioSegmentAnalyzer。
                val result = tryGenerateAudioSegmentsV399(
                    context, episodeId, durationMs, audioUrl,
                    progressCallback = { permille, _, _ ->
                        SegmentNotificationHelper.update(context, episodeId, episodeTitle, permille)
                    },
                    blocking = false
                )
                segments = result?.segments ?: emptyList()
                engineName = result?.engineName ?: "VAD+YAMNet"
                processingTimeMs = result?.processingTimeMs ?: (System.currentTimeMillis() - segStartTime)
                audioDurationMs = result?.audioDurationMs ?: durationMs
            }

            if (segments.isEmpty()) {
                Log.w(TAG, "preSegmentAudio: no segments generated for episode=$episodeId")
                return false
            }

            dbHelper.saveVoiceSegments(episodeId, segments)
            dbHelper.updateEpisodeSegmentCount(episodeId, segments.size)

            val dryCount = segments.count { it.hasVoice }
            // v3.1.xxx-fix: 记录分段时的版本号，确保UI显示准确的版本号而非最新版本
            try {
                dbHelper.saveSegmentAnalysisInfo(
                    com.radio.app.database.SegmentAnalysisInfo(
                        episodeId = episodeId,
                        engineName = engineName,
                        versionName = BuildConfig.VERSION_NAME,
                        generatedAt = System.currentTimeMillis(),
                        processingTimeMs = processingTimeMs,
                        audioDurationMs = audioDurationMs,
                        segmentCount = segments.size,
                        dryCount = dryCount,
                        waterCount = segments.size - dryCount
                    )
                )
            } catch (e: Exception) {
                Log.e(TAG, "preSegmentAudio: failed to save segment analysis info: ${e.message}")
            }

            Log.i(TAG, "preSegmentAudio: saved ${segments.size} segments for episode=$episodeId (engine=${engineName}, time=${processingTimeMs}ms)")

            // v3.1.177-fix: 分段完成后广播通知，RadioPlaybackService 收到后更新内存中的 voiceSegments
            // 根因：分段保存到DB后，RadioPlaybackService 的 getSegmentList() 虽然会查DB，
            // 但某些场景下（如分段导航按钮）需要立即刷新内存中的分段，否则可能使用旧的模拟分段
            try {
                val intent = Intent("com.radio.app.SEGMENTS_UPDATED")
                intent.putExtra("episode_id", episodeId)
                LocalBroadcastManager.getInstance(context).sendBroadcast(intent)
                Log.i(TAG, "preSegmentAudio: 已发送SEGMENTS_UPDATED广播 for episode=$episodeId")
            } catch (e: Exception) {
                Log.w(TAG, "preSegmentAudio: 发送SEGMENTS_UPDATED广播失败: ${e.message}")
            }

            return true
        } catch (e: Exception) {
            Log.e(TAG, "preSegmentAudio failed: ${e.message}")
            return false
        } finally {
            // v2.4.186: Always end the notification session for this episode, but only
            // dismiss the notification if this episode still owns the active session.
            // v3.1.4: 只有当分析实际开始时才结束会话，避免通知被过早取消
            if (segmentingEpisodes.contains(episodeId)) {
                SegmentNotificationHelper.endSession(context, episodeId)
            }
            segmentingEpisodes.remove(episodeId)
        }
    }

    /**
     * v2.4.180: Build a segment-notification title that includes the broadcast date, matching
     * the style used in PlayerActivity for manual segmentation.
     * v3.1.279-fix: 标题为空/占位时，从DB反查同station同日期的真实标题。
     * 根因：构造版节目（URL生成）ID序号与API版错位（0/1/2 vs 1/3/9）时，
     * 按episodeId查到的可能是占位标题"节目"，导致分段通知标题显示错误。
     */
    private fun buildSegmentNotificationTitle(context: Context, episodeId: String?, title: String?): String {
        val dateMatch = Regex("(\\d{4}-\\d{2}-\\d{2})").find(episodeId ?: "")
        val dateStr = dateMatch?.value ?: ""
        var baseTitle = title ?: episodeId ?: "未知节目"
        if (!isEffectiveTitle(baseTitle)) {
            val realTitle = queryRealTitleFromDb(context, episodeId, dateStr)
            if (!realTitle.isNullOrBlank()) {
                baseTitle = realTitle
            }
        }
        return if (dateStr.isNotEmpty()) "$dateStr $baseTitle" else baseTitle
    }

    /**
     * v3.1.279: 从DB反查真实标题。episodeId格式 stationId-date-idx
     * （如 henan-private-car-2026-10-07-9），查询同station同日期的记录中，
     * ID序号一致且标题有效的版本。
     */
    private fun queryRealTitleFromDb(context: Context, episodeId: String?, dateStr: String): String? {
        if (episodeId.isNullOrBlank() || dateStr.isEmpty()) return null
        val m = Regex("^(.+?)-\\d{4}-\\d{2}-\\d{2}-(\\d+)$").find(episodeId) ?: return null
        val stationId = m.groupValues[1]
        val idx = m.groupValues[2]
        try {
            val db = RadioDatabaseHelper.getInstance(context)
            val episodes = db.getEpisodesByDateAndStation(stationId, dateStr)
            return episodes.firstOrNull { ep ->
                ep.id?.endsWith("-$idx") == true && isEffectiveTitle(ep.title)
            }?.title
        } catch (_: Exception) { return null }
    }

    private fun isEffectiveTitle(title: String?): Boolean {
        if (title.isNullOrBlank()) return false
        if (title == "节目" || title == "未知节目") return false
        if (title.startsWith("广播节目录音")) return false
        return true
    }

    /**
     * v2.4.96: Try to generate segments using audio analysis (Silero VAD + YAMNet).
     * v2.4.151: Returns the full SegmentAnalysisResult so callers can persist engine & timing.
     * v2.4.179: Accepts an optional progress callback so background pre-segmentation can
     * post the same progress notification as manual segmentation.
     * v2.4.186: Background callers set [blocking] to false so they skip when another audio
     * analysis is already running, instead of piling up behind the lock.
     */
    private fun tryGenerateAudioSegments(
        context: Context,
        episodeId: String,
        durationMs: Long,
        audioUrl: String? = null,
        progressCallback: ((Int, Long, Long) -> Unit)? = null,
        blocking: Boolean = true
    ): AudioSegmentAnalyzer.SegmentAnalysisResult? {
        try {
            val result = AudioSegmentAnalyzer.analyzeEpisode(
                context, episodeId, durationMs, audioUrl,
                progressCallback = progressCallback, blocking = blocking
            )
            Log.i(TAG, "tryGenerateAudioSegments: got ${result.segments.size} segments from audio analysis (engine=${result.engineName}, time=${result.processingTimeMs}ms)")
            return result
        } catch (e: Exception) {
            Log.e(TAG, "tryGenerateAudioSegments failed: ${e.message}")
            return null
        }
    }

    /**
     * v3.1.265-fix: 双模型音频分段独立算法入口（采用 v3.1.99）。
     * 依据用户要求：双模型音频分段与三层分段不再共用双模型算法。
     * 三层分段算法不变；双模型音频分段（AI_MODEL_AUDIO_VAD 独立模式）改用
     * version 3.1.99 的 AudioSegmentAnalyzerV399 独立实现，与三层架构解耦。
     * 注意：三层架构内部的回退（generateJiuAiTingSegments 的 fallback）仍走
     * AudioSegmentAnalyzer（当前版本），保持三层算法不受影响。
     */
    private fun tryGenerateAudioSegmentsV399(
        context: Context,
        episodeId: String,
        durationMs: Long,
        audioUrl: String? = null,
        progressCallback: ((Int, Long, Long) -> Unit)? = null,
        blocking: Boolean = true
    ): AudioSegmentAnalyzerV399.SegmentAnalysisResult? {
        try {
            val result = AudioSegmentAnalyzerV399.analyzeEpisode(
                context, episodeId, durationMs, audioUrl,
                progressCallback = progressCallback, blocking = blocking
            )
            Log.i(TAG, "tryGenerateAudioSegmentsV399: got ${result.segments.size} segments from v3.1.99 independent dual-model analysis (engine=${result.engineName}, time=${result.processingTimeMs}ms)")
            return result
        } catch (e: Exception) {
            Log.e(TAG, "tryGenerateAudioSegmentsV399 failed: ${e.message}")
            return null
        }
    }

    // v3.1.15: 就AI听方案结果（含指纹匹配统计）
    // v3.2.2: 增加三层架构各层统计
    data class JiuAiTingResult(
        val segments: List<VoiceSegment>,
        val engineName: String,
        val processingTimeMs: Long,
        val matchedCount: Int,
        val totalDrySegments: Int,
        val layer1MatchCount: Int = 0,
        val layer3RecallCount: Int = 0,
        val observationPoolNewCount: Int = 0,
        val observationPoolHitCount: Int = 0
    )

    /**
     * v3.2.3: 就AI听方案 - 三层架构（修正层顺序）
     * 第一层：指纹快筛 → 第二层：双模型判定(VAD+YAMNet，仅处理第一层剩余部分) → 第三层：指纹漏判召回
     *
     * 整体流程：
     * 1. 第一层指纹快筛：使用正式指纹库对分段做快速指纹匹配，命中则直接标记为水货
     * 2. 第二层双模型判定：仅对第一层未命中的干货片段，提取各片段PCM送入VAD+YAMNet做干湿细分
     * 3. 合并相邻同类型片段
     * 4. 第三层指纹漏判召回：仅对干货片段，仅用金标准指纹查询，匹配则改为水货并合并相邻水分
     * 5. 候选指纹观察池处理：第三层合并得到的大水分片段进入观察池
     */
    fun generateJiuAiTingSegments(
        context: Context,
        episodeId: String,
        durationMs: Long,
        audioUrl: String? = null,
        progressCallback: ((Int, Long, Long) -> Unit)? = null
    ): JiuAiTingResult? {
        // v3.1.108: 必须在try块外声明，确保finally块能访问
        var savedAnalysisThread: Thread? = null
        try {
            // v3.1.214-fix: 检查冷却期。如果最近30分钟内已触发过分段且未正常完成，跳过
            if (isProcessingAttemptWithinCooldown(episodeId)) {
                Log.w(TAG, "generateJiuAiTingSegments: 节目=$episodeId 在冷却期内，跳过重复分段请求")
                return null
            }
            // v3.1.214-fix: 记录处理尝试开始时间戳（finally块中清理）
            recordProcessingAttempt(episodeId)

            // v3.1.50: 检查全局三层分段标志，防止并发分段导致通知栏循环
            // v3.1.219-fix: 使用 AtomicBoolean 原子获取锁，消除 check-then-set 竞态
            if (!acquireThreeLayerSegmentLock()) {
                return null
            }
            // v3.1.52: 修复关键bug——isSegmenting 必须在 startSession 成功之后设置。
            // 根因：v3.1.51 在 startSession 之前设置 isSegmenting=true，导致自身的
            // startSession 被 isSegmenting 检查拒绝（永远返回 false），通知栏永远不会启动。
            // 现在先执行 startSession，成功后再设置 isSegmenting，阻止外部并发请求。
        val segStartTime = System.currentTimeMillis()
        // v3.1.108: 设置当前分析线程引用，使 cancelCurrentAnalysis() 能正确中断线程
        // 原来 generateJiuAiTingSegments 未设置 currentAnalysisThread，导致：
        // 1. cancelCurrentAnalysis() 只能设 analysisCancelled 标志，不能中断线程
        // 2. 线程中断标志不清，后续层检查 Thread.interrupted() 时误判为"用户取消"
        savedAnalysisThread = AudioSegmentAnalyzer.getCurrentAnalysisThread()
        AudioSegmentAnalyzer.setCurrentAnalysisThread(Thread.currentThread())
        // v3.1.46: 校验durationMs，如果为0或<=60000则使用默认值2小时
        // 避免因durationMs无效导致shouldRunLayer2=false（仅运行第1层）或瞬间完成
        // v3.1.47: 增加最小时长限制（900秒=15分钟），确保即使durationMs>60000但过小时，
        // 也能生成足够的分段，避免"整个节目一个分段"的问题
        val rawDuration = if (durationMs > 60000) durationMs else {
            Log.w(TAG, "generateJiuAiTingSegments: durationMs=$durationMs 无效，使用默认值7200000ms(2小时) for episode=$episodeId")
            // 尝试从URL解析实际时长
            val urlDuration = getDurationFromAudioUrl(audioUrl)
            if (urlDuration > 60000) urlDuration else 7200_000L
        }
        val effectiveDurationMs = maxOf(rawDuration, 900_000L) // 最少15分钟
        val fpMsgStart = "generateJiuAiTingSegments: 就AI听三层架构方案 for episode=$episodeId, durationMs=$effectiveDurationMs(原=$durationMs)"
        Log.i(TAG, fpMsgStart)
        writeFingerprintLog(context, fpMsgStart)

        // v3.1.32: 清除历史取消标志，避免VAD因上次取消信号而立即失败
        AudioSegmentAnalyzer.resetCancellation()
        // v3.1.95: 同时清除线程中断标志。cancelCurrentAnalysis() 设置了 analysisCancelled
        // 并调用了 thread.interrupt()。resetCancellation 只清除了标志，但线程的中断状态
        // 仍保留，导致后续层或下一次运行的第一层检查 Thread.interrupted() 时立即退出。
        // Thread.interrupted() 会检查并清除中断状态，确保后续操作不受影响。
        Thread.interrupted() // clear interrupt flag
        SegmentNotificationHelper.reset()

        val dbHelper = RadioDatabaseHelper.getInstance(context)

        // v3.1.28: 启动通知会话，显示三层分段进度
        // v3.1.52: 先启动通知会话，成功后再设置 isSegmenting 标志。
        // 顺序不可颠倒——先设 isSegmenting 会导致自身的 startSession 被拒绝。
        val episodeInfo = try { dbHelper.getEpisodeInfo(episodeId) } catch (_: Exception) { null }
        val episodeTitle = buildSegmentNotificationTitle(context, episodeId, episodeInfo?.title)
        val sessionStarted = SegmentNotificationHelper.startSession(
            context, episodeId, episodeTitle, SegmentNotificationHelper.PRIORITY_MANUAL
        )
        // v3.1.52: startSession 成功后设置全局标志，阻止外部并发请求（如 patrolSubtitleGeneration）
        // 此时 startSession 已通过，不会再被自身拦截
        if (sessionStarted) {
            SegmentNotificationHelper.isSegmenting = true
        }
        if (!sessionStarted) {
            Log.w(TAG, "generateJiuAiTingSegments: 通知会话未启动（已有更高优先级会话）")
        }

        // ========== 获取指纹库 ==========
        // 正式指纹库（金标准+自动晋升）→ 第一层使用
        val formalLibrary = try { dbHelper.getFormalLibraryFingerprints() } catch (_: Exception) { emptyList() }
        // v3.1.129: 获取指纹分组，用于第一层缩减对比量
        val fingerprintGroups = try { dbHelper.getAllFingerprintGroups() } catch (_: Exception) { emptyList() }
        val groupMembers = try { dbHelper.getAllGroupMembers() } catch (_: Exception) { emptyList() }
        // 金标准指纹（仅人工录入）→ 第三层使用
        val goldStandardFingerprints = try { dbHelper.getGoldStandardFingerprints() } catch (_: Exception) { emptyList() }

        val fpMsgLib = "三层架构: 正式指纹库${formalLibrary.size}条（金标准${goldStandardFingerprints.size}条，自动晋升${formalLibrary.size - goldStandardFingerprints.size}条）"
        Log.i(TAG, fpMsgLib)
        writeFingerprintLog(context, fpMsgLib)

        // ========== 第一层：对完整PCM滑动窗口指纹匹配 ==========
        // 不管之前有没有分段，都从头开始，对节目完整PCM滑动窗口匹配
        // 匹配到的部分标记为水货，匹配剩余部分交给第2层
        var audioEngineName = "就AI听"
        val pcmCacheDir = com.radio.app.RadioApplication.getPcmCacheDir(context)
        val fullPcmFile = File(pcmCacheDir, "${episodeId}_full.pcm")
        val fullInfoFile = File(pcmCacheDir, "${episodeId}_full.info")
        // v3.2.112: 本次运行"再生"出来的完整 PCM。入口缺失 PCM 时走再生分支，
        // 后续边界精修必须拿到它，否则新功能会被"入口 PCM 为 null"整体短路。
        var regeneratedPcmFile: File? = null

        // v3.1.44: 检查完整PCM时长是否与节目时长匹配，缺少5%以上重新生成
        val pcmSourceFile = if (fullPcmFile.exists() && fullPcmFile.length() > 16000) {
            if (validatePcmDuration(fullPcmFile, fullInfoFile, effectiveDurationMs)) {
                // v3.1.86: 输出PCM信息到日志，验证采样率是否16kHz
                try {
                    val infoLines = if (fullInfoFile.exists()) fullInfoFile.readLines() else emptyList()
                    val sampleRateLine = infoLines.find { it.startsWith("sampleRate=") }
                    val pcmDurationLine = infoLines.find { it.startsWith("pcmDurationMs=") }
                    if (sampleRateLine != null) {
                        Log.i(TAG, "三层架构: PCM信息: $sampleRateLine for episode=$episodeId")
                        val sampleRate = sampleRateLine.substringAfter("sampleRate=").toIntOrNull()
                        if (sampleRate != null && sampleRate != 16000) {
                            Log.w(TAG, "三层架构: PCM采样率异常! 期望16000Hz, 实际${sampleRate}Hz for episode=$episodeId")
                        }
                    } else {
                        Log.w(TAG, "三层架构: PCM信息文件缺少sampleRate字段 for episode=$episodeId, content=${infoLines.joinToString(";")}")
                    }
                    // 验证PCM文件大小与实际时长是否匹配16kHz
                    val pcmBytes = fullPcmFile.length()
                    val pcmDurationMsAt16kHz = pcmBytes * 1000L / (16000L * 2L)
                    if (pcmDurationLine != null) {
                        val infoDurationMs = pcmDurationLine.substringAfter("pcmDurationMs=").toLongOrNull()
                        if (infoDurationMs != null && infoDurationMs > 0) {
                            val durationRatio = pcmDurationMsAt16kHz.toDouble() / infoDurationMs.toDouble()
                            if (durationRatio < 0.9 || durationRatio > 1.1) {
                                Log.w(TAG, "三层架构: PCM时长异常! 文件大小推算=${pcmDurationMsAt16kHz}ms, info文件=${infoDurationMs}ms, ratio=$durationRatio for episode=$episodeId")
                            } else {
                                Log.i(TAG, "三层架构: PCM时长验证通过: 文件推算=${pcmDurationMsAt16kHz}ms, info=${infoDurationMs}ms for episode=$episodeId")
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "三层架构: 读取PCM信息文件失败: ${e.message}")
                }
                fullPcmFile
            } else {
                val fpMsgPcmDuration = "三层架构: 完整PCM时长不匹配，重新生成 for episode=$episodeId"
                Log.w(TAG, fpMsgPcmDuration)
                writeFingerprintLog(context, fpMsgPcmDuration)
                null
            }
        } else {
            null
        }

        var mergedAfterLayer1: List<VoiceSegment>
        var layer1MatchCount = 0
        var layer2DrySegments = 0
        // v3.1.222-fix: 抢救锚点——记录第二层原始YAMNet干段(含主持人讲话)。
        // 必须在 mergeAdjacentSegments 之前捕获，否则短讲话段会被合并吸收，
        // 导致最终阶段无法把它从指纹水段中切回干货。
        var layer2SpeechRuns: List<VoiceSegment> = emptyList()
        // v3.1.224-fix: 第二层-A Silero VAD 活动段(语音)。YAMNet只对VAD区间做分类，可把无BGM
        // 短讲话重判为MUS(音乐)，导致第二层YAMNet干段锚点缺失、短讲话被指纹水段合并吸收。
        // VAD是纯语音活动检测，不依赖YAMNet的类别裁决；把VAD检测到的"短语音窗口"也作为抢救锚点，
        // 并用频谱谐波比做"非音乐"确认，能把 101:38~101:41 这类无BGM主持人讲话从水段切回干货。
        var layer2VadRanges: List<Pair<Long, Long>> = emptyList()
        var layer2WaterSegments = 0
        var layer3RecallCount = 0
        var observationPoolNewCount = 0
        var observationPoolHitCount = 0
        // v3.1.97: 各层耗时统计
        val layer1StartTime = System.currentTimeMillis()
        var layer1TimeMs = 0L
        var layer2TimeMs = 0L
        var layer3TimeMs = 0L

        // v3.2.76: 统一全局进度上报（0-1000单调链：第1层0-400、第2层-A 400-550、
        // 第2层-B 550-900、第3层900-950、完成1000），通知与UI进度条同源。
        // 根除"三层分段进度反复循环"——旧号段每层从头爬（第1层推到1000后第2层
        // 又从200/150起），通知进度条在层级切换处反复回跳循环。
        fun reportProgress(globalPermille: Int) {
            val p = globalPermille.coerceIn(0, 1000)
            val elapsed = System.currentTimeMillis() - layer1StartTime
            val eta = if (p in 1..999) (elapsed * (1000L - p) / p).coerceAtLeast(0L) else 0L
            progressCallback?.invoke(p, elapsed, eta)
        }

        if (pcmSourceFile != null && formalLibrary.isNotEmpty() && ChromaprintExtractor.ensureLibraryLoaded(context)) {
            // 滑动窗口指纹匹配，传递进度回调以更新通知
            // v3.1.46: 修复第1层进度值错误——permille本身就是0-1000的千分比，不需要除以10
            // 原代码 permille/10 导致进度始终限制在0-100（即0%-10%），用户看到的进度条永远走不完
            // v3.2.76: 第1层号段0-400（全局单调链第一段），同时上报UI进度
            val slidingProgressCallback: ((Int, Long, Long) -> Unit)? = { permille, _, _ ->
                val g = (permille * 400 / 1000).coerceIn(0, 400)
                SegmentNotificationHelper.update(context, episodeId, episodeTitle, g, "第1层指纹快筛")
                reportProgress(g)
            }
            val slidingResult = applyLayer1SlidingWindow(context, episodeId, pcmSourceFile, effectiveDurationMs, formalLibrary, slidingProgressCallback, fingerprintGroups, groupMembers, dbHelper)
            mergedAfterLayer1 = slidingResult
            layer1MatchCount = slidingResult.count { it.label == "指纹水货" }
            audioEngineName = "滑动窗口指纹"
            layer1TimeMs = System.currentTimeMillis() - layer1StartTime
            Log.i(TAG, "三层架构: 第一层滑动窗口完成，匹配${layer1MatchCount}个水货段，共${mergedAfterLayer1.size}个片段，耗时${formatDuration(layer1TimeMs)} for episode=$episodeId")
            writeFingerprintLog(context, "三层架构: 第1层耗时${formatDuration(layer1TimeMs)}，匹配${layer1MatchCount}个水货段，共${mergedAfterLayer1.size}个片段")
        } else {
            // 无PCM或无指纹库，运行全量VAD+YAMNet获取真实分段
            val fallbackReason = when {
                pcmSourceFile == null -> "PCM文件不存在"
                formalLibrary.isEmpty() -> "正式指纹库为空"
                !ChromaprintExtractor.ensureLibraryLoaded(context) -> "指纹引擎未就绪"
                else -> "未知原因"
            }
            Log.w(TAG, "三层架构: 第一层滑动窗口跳过（$fallbackReason），运行全量VAD+YAMNet")

            val fullVadResult = try {
                // v3.2.76: 第1层全量进度映射到全局号段0-400（原先0-1000占满，第2层只能回跳）
                AudioSegmentAnalyzer.analyzeEpisode(context, episodeId, effectiveDurationMs, audioUrl, progressCallback = { permille, elapsedMs, etaMs ->
                    progressCallback?.invoke((permille * 400 / 1000).coerceIn(0, 400), elapsedMs, etaMs)
                })
            } catch (e: Exception) {
                Log.w(TAG, "三层架构: 全量VAD+YAMNet失败: ${e.message}")
                null
            }
            if (fullVadResult != null && fullVadResult.segments.size >= 2) {
                mergedAfterLayer1 = mergeAdjacentSegments(fullVadResult.segments.map { it.copy() })
                audioEngineName = fullVadResult.engineName
                layer1TimeMs = System.currentTimeMillis() - layer1StartTime
                Log.i(TAG, "三层架构: 全量VAD+YAMNet生成${mergedAfterLayer1.size}个真实分段，耗时${formatDuration(layer1TimeMs)} for episode=$episodeId")
                writeFingerprintLog(context, "三层架构: 第1层全量VAD+YAMNet耗时${formatDuration(layer1TimeMs)}，${mergedAfterLayer1.size}个分段")
            } else {
                // VAD也无结果，使用固定分段兜底
                val fixedSegs = generateFixedSegments(effectiveDurationMs)
                mergedAfterLayer1 = fixedSegs
                layer1TimeMs = System.currentTimeMillis() - layer1StartTime
                Log.w(TAG, "三层架构: 无有效分段，生成固定分段(${fixedSegs.size}个)兜底，耗时${formatDuration(layer1TimeMs)} for episode=$episodeId")
                writeFingerprintLog(context, "三层架构: 第1层固定分段兜底耗时${formatDuration(layer1TimeMs)}，${fixedSegs.size}个分段")
            }
        }

        // v3.1.50: 如果第1层处理期间用户取消了通知，不清除取消标志，也不重建会话。
        // 根因分析：原代码 resetCancellation + restartSession 导致通知栏出现消失循环。
        // 用户取消通知意味着不想看到进度，后续第2/3层静默运行即可，无需恢复通知。
        // 取消标志保持为true，后续层级的进度更新会被 SegmentNotificationHelper.update 中的 cancelled 检查拦截。
        // v3.1.108: 区分取消来源，记录详细原因
        if (AudioSegmentAnalyzer.isAnalysisCancelled()) {
            val cancelSource = if (Thread.currentThread().isInterrupted) "thread.interrupt" else "analysisCancelled flag"
            val fpMsgCancel = "三层架构: 第1层期间收到取消信号(cancelSource=$cancelSource)，后续层静默运行 for episode=$episodeId"
            Log.i(TAG, fpMsgCancel)
            writeFingerprintLog(context, fpMsgCancel)
        }

        // v3.1.129: 第一层取消后，重置取消标志让VAD正常运行
        // 第一层取消是因为超时，但VAD和YAMNet应该继续运行产生有效分段
        // v3.1.194-fix: 滑动窗口被thread.interrupt中断时analysisCancelled可能未设置，
        // 因为滑动窗口内用Thread.interrupted()清除了中断标志但未设置analysisCancelled。
        // 检查第1层结果是否为1个待处理段（帧位置0中断的特征），也触发重试。
        val onlyOnePending = mergedAfterLayer1.size == 1 && mergedAfterLayer1[0].label == "待处理"
        val wasLayer1Cancelled = AudioSegmentAnalyzer.isAnalysisCancelled() || onlyOnePending
        if (wasLayer1Cancelled) {
            AudioSegmentAnalyzer.resetCancellation()
            Thread.interrupted() // 清除中断标志

            if (onlyOnePending && pcmSourceFile != null && formalLibrary.isNotEmpty() && ChromaprintExtractor.ensureLibraryLoaded(context)) {
                Log.i(TAG, "三层架构: 第1层被取消且仅1个待处理段，重新运行第1层滑动窗口 for episode=$episodeId")
                writeFingerprintLog(context, "三层架构: 第1层被取消且仅1个待处理段，重新运行第1层滑动窗口")
                val retryProgressCallback: ((Int, Long, Long) -> Unit)? = { permille, _, _ ->
                    // v3.2.76: 第1层重试同样使用全局号段0-400
                    val g = (permille * 400 / 1000).coerceIn(0, 400)
                    SegmentNotificationHelper.update(context, episodeId, episodeTitle, g, "第1层重试-指纹快筛")
                    reportProgress(g)
                }
                val retryResult = applyLayer1SlidingWindow(
                    context, episodeId, pcmSourceFile, effectiveDurationMs,
                    formalLibrary, retryProgressCallback, fingerprintGroups, groupMembers, dbHelper
                )
                // 重试结果有效（多于1个片段或有水货段）才使用，否则保留原始结果
                if (retryResult.size > 1 || retryResult.any { it.label != "待处理" }) {
                    mergedAfterLayer1 = retryResult
                    layer1MatchCount = retryResult.count { it.label == "指纹水货" }
                    Log.i(TAG, "三层架构: 第1层重试成功，匹配${layer1MatchCount}个水货段，共${mergedAfterLayer1.size}个片段 for episode=$episodeId")
                    writeFingerprintLog(context, "三层架构: 第1层重试成功，匹配${layer1MatchCount}个水货段，共${mergedAfterLayer1.size}个片段")
                } else {
                    Log.w(TAG, "三层架构: 第1层重试仍然只有1个待处理段，使用原始结果 for episode=$episodeId")
                    writeFingerprintLog(context, "三层架构: 第1层重试仍然只有1个待处理段，使用原始结果")
                }
            } else {
                Log.i(TAG, "三层架构: 第1层取消后重置取消标志，第2层继续运行 for episode=$episodeId")
            }
        }

        // v3.1.110: 记录第1层完成时的取消状态到指纹日志，用于排查中断来源
        // 不清除取消标志，让第2层VAD自然处理——如果analysisCancelled为true，VAD会返回空结果，
        // 第2层会退化为仅使用pending段+YAMNet，结果仍合理，不会出现1个片段
        val isCancelledBeforeLayer2 = AudioSegmentAnalyzer.isAnalysisCancelled()
        val isInterruptedBeforeLayer2 = Thread.currentThread().isInterrupted
        if (isCancelledBeforeLayer2 || isInterruptedBeforeLayer2) {
            writeFingerprintLog(context, "三层架构: 第2层前取消状态: analysisCancelled=$isCancelledBeforeLayer2, isInterrupted=$isInterruptedBeforeLayer2")
        }

        if (mergedAfterLayer1.isEmpty()) {
            val fpMsgEmpty = "generateJiuAiTingSegments: 无分段结果"
            Log.w(TAG, fpMsgEmpty)
            writeFingerprintLog(context, fpMsgEmpty)
            SegmentNotificationHelper.endSession(context, episodeId)
            return null
        }

        val totalPendingSegments = mergedAfterLayer1.count { it.label == "待处理" }
        // v3.1.40: 允许跳过第2/3层的唯一条件是节目时长不足（<60秒）
        // 只要有足够的节目时长，始终运行全量VAD+YAMNet和第三层指纹召回
        // 如果PCM文件不存在，会在第2层运行时自动重新生成（见第二层VAD跳过逻辑）
        val shouldRunLayer2 = effectiveDurationMs > 60000

        if (shouldRunLayer2) {
        val layer2StartTime = System.currentTimeMillis()
        var mergedAfterLayer2: List<VoiceSegment>
        // ========== 第二层：优化三层架构（VAD-only + 区间YAMNet） ==========
        // v3.1.83: 优化流程：
        // 1. 第一层指纹匹配 → 指纹水货段 + 待处理段（指纹未覆盖区间）
        // 2. 第二层-A VAD：对完整PCM运行VAD-only，获取全时间轴活动段
        // 3. 计算交集：指纹未覆盖区间 ∩ VAD活动段 → YAMNet待处理区间
        // 4. 过滤 < 1.5s 的区间
        // 5. 第二层-B YAMNet：对每个区间独立做子段提取推理（零拷贝+padding）
        // 6. 拼图式合并：指纹段 + YAMNet段，边界冲突时指纹优先
        val waterSegmentsAfterLayer1 = mergedAfterLayer1.filter { it.label == "指纹水货" }
        val pendingSegments = mergedAfterLayer1.filter { it.label == "待处理" }

        val vadModelDir = AudioSegmentAnalyzer.getModelDir(context)
        val vadModelsReady = AudioSegmentAnalyzer.isModelInstalled(vadModelDir)

        if (vadModelsReady && pcmSourceFile != null) {
            val pcmFileSize = if (pcmSourceFile.exists()) pcmSourceFile.length() else 0L
            val pcmDurationMs = (pcmFileSize * 1000L / (AudioSegmentAnalyzer.YAMNET_SAMPLE_RATE * 2)).toLong() // 16bit mono
            val dualModelInfo = "三层架构: 双模型音频详情 — PCM文件=${pcmSourceFile.name}, 大小=${pcmFileSize / 1024}KB, 音频时长=${pcmDurationMs / 1000}秒, 有效分段时长=${effectiveDurationMs / 1000}秒, VAD模型=Silero, YAMNet模型=TFLite(${AudioSegmentAnalyzer.YAMNET_SAMPLE_RATE}Hz/${AudioSegmentAnalyzer.YAMNET_WINDOW_SAMPLES}样本/帧)"
            Log.i(TAG, dualModelInfo)
            writeFingerprintLog(context, dualModelInfo)
            Log.i(TAG, "三层架构: 第二层-A VAD + 第二层-B YAMNet（区间推理） for episode=$episodeId")
            try {
                // ===== 第二层-A：VAD-only，获取全时间轴活动段 =====
                // v3.2.76: 全局号段400-550
                SegmentNotificationHelper.update(context, episodeId, episodeTitle, 400, "第2层-A VAD活动检测")
                reportProgress(400)
                val vadStartTime = System.currentTimeMillis()
                var speechRanges = AudioSegmentAnalyzer.runVadOnly(
                    context, pcmSourceFile, effectiveDurationMs
                ) { permille ->
                    val mapped = 400 + (permille * 150 / 1000).coerceIn(0, 150)
                    SegmentNotificationHelper.update(context, episodeId, episodeTitle, mapped, "第2层-A VAD活动检测")
                    reportProgress(mapped)
                }
                // v3.1.193-fix: VAD返回0活动段时重试一次
                // 根因：预生成时第1层被取消后，VAD可能因模型状态异常返回0个活动段，
                // 即使取消标志已清除。重试VAD使用新的模型实例，解决偶发VAD识别失败。
                if (speechRanges.isEmpty()) {
                    Log.w(TAG, "三层架构: VAD首次返回0活动段，重置取消标志后重试VAD for episode=$episodeId")
                    AudioSegmentAnalyzer.resetCancellation()
                    Thread.interrupted()
                    val retryVadStart = System.currentTimeMillis()
                    speechRanges = AudioSegmentAnalyzer.runVadOnly(
                        context, pcmSourceFile, effectiveDurationMs
                    ) { permille ->
                        // v3.2.76: 全局号段400-550
                        val mapped = 400 + (permille * 150 / 1000).coerceIn(0, 150)
                        SegmentNotificationHelper.update(context, episodeId, episodeTitle, mapped, "第2层-A VAD重试")
                        reportProgress(mapped)
                    }
                    val retryVadTime = System.currentTimeMillis() - retryVadStart
                    Log.i(TAG, "三层架构: VAD重试完成: ${speechRanges.size}个活动段，耗时${formatDuration(retryVadTime)} for episode=$episodeId")
                    writeFingerprintLog(context, "三层架构: VAD重试完成: ${speechRanges.size}个活动段，耗时${formatDuration(retryVadTime)}")
                }
                val vadDurationMs = System.currentTimeMillis() - vadStartTime
                val vadTotalActivityMs = speechRanges.sumOf { it.durationMs }
                val vadActivityRatio = if (effectiveDurationMs > 0) "%.1f".format(vadTotalActivityMs * 100.0 / effectiveDurationMs) else "0"
                writeFingerprintLog(context, "三层架构: 第2层-A VAD完成: ${speechRanges.size}个活动段（总${vadTotalActivityMs}ms, 占比${vadActivityRatio}%）, 耗时${formatDuration(vadDurationMs)}")
                // v3.1.224-fix: 暴露VAD活动段供最终抢救使用（避免YAMNet把无BGM短讲话判作音乐后无锚点）
                layer2VadRanges = speechRanges.map { it.startMs to it.endMs }

                // ===== VAD结果（可能为空，但不允许降级） =====
                // v3.1.85: 移除所有降级路径，VAD无活动时直接用pending段，YAMNet始终运行
                val rawIntervals = mutableListOf<Pair<Long, Long>>()
                if (speechRanges.isEmpty()) {
                    Log.w(TAG, "三层架构: VAD无活动段，直接使用pending段作为YAMNet区间 for episode=$episodeId")
                    for (pending in pendingSegments) {
                        rawIntervals.add(pending.start to pending.end)
                    }
                    // v3.1.139: VAD无活动段且pending也为空时，使用全音频范围作为YAMNet区间。
                    // 根因：第一层被取消后pending段可能为空（第一层未完成指纹扫描），
                    // 导致YAMNet区间为空，YAMNet不运行，最终结果退化为第一层少量结果（0干货）。
                    // 使用全音频范围确保YAMNet始终运行，依靠YAMNet自身的分类能力产生分段。
                    if (pendingSegments.isEmpty()) {
                        Log.w(TAG, "三层架构: VAD无活动段且pending为空，使用全音频范围(${effectiveDurationMs}ms)作为YAMNet区间 for episode=$episodeId")
                        writeFingerprintLog(context, "三层架构: VAD无活动段且pending为空，使用全音频范围作为YAMNet区间")
                        rawIntervals.add(0L to effectiveDurationMs)
                    }
                } else {
                    for (pending in pendingSegments) {
                        for (speech in speechRanges) {
                            val interStart = maxOf(pending.start, speech.startMs)
                            val interEnd = minOf(pending.end, speech.endMs)
                            if (interEnd > interStart) {
                                rawIntervals.add(interStart to interEnd)
                            }
                        }
                    }
                }

                // 过滤<1.5s，但保留至少1个区间（不允许降级跳过）
                var yamnetIntervals = rawIntervals.filter { it.second - it.first >= 1500 }
                if (yamnetIntervals.isEmpty() && rawIntervals.isNotEmpty()) {
                    Log.w(TAG, "三层架构: 所有区间<1.5s，保留最长1个区间 for episode=$episodeId")
                    yamnetIntervals = listOf(rawIntervals.maxByOrNull { it.second - it.first }!!)
                }

                // v3.1.86: 详细日志，输出VAD活动段和YAMNet区间的详细信息
                val vadDetail = if (speechRanges.size <= 10) {
                    speechRanges.joinToString("; ") { "${it.startMs}~${it.endMs}ms(${it.durationMs}ms)" }
                } else {
                    "首段[${speechRanges.first().startMs}~${speechRanges.first().endMs}ms], 末段[${speechRanges.last().startMs}~${speechRanges.last().endMs}ms]"
                }
                Log.i(TAG, "三层架构: VAD产出${speechRanges.size}个活动段: $vadDetail for episode=$episodeId")
                // v3.1.90: 写指纹日志
                writeFingerprintLog(context, "三层架构: 第2层-A VAD产出${speechRanges.size}个活动段（总${speechRanges.sumOf { it.durationMs }}ms）")
                Log.i(TAG, "三层架构: YAMNet待处理${yamnetIntervals.size}个区间(原始${rawIntervals.size}个) for episode=$episodeId")
                if (yamnetIntervals.isNotEmpty()) {
                    val intervalDetail = if (yamnetIntervals.size <= 10) {
                        yamnetIntervals.joinToString("; ") { "${it.first}~${it.second}ms(${it.second - it.first}ms)" }
                    } else {
                        "首区间[${yamnetIntervals.first().first}~${yamnetIntervals.first().second}ms], 末区间[${yamnetIntervals.last().first}~${yamnetIntervals.last().second}ms]"
                    }
                    Log.i(TAG, "三层架构: YAMNet区间详情: $intervalDetail for episode=$episodeId")
                    // v3.1.90: 写指纹日志
                    writeFingerprintLog(context, "三层架构: 第2层-B YAMNet待处理${yamnetIntervals.size}个区间: $intervalDetail")
                }

                if (yamnetIntervals.isEmpty()) {
                    Log.w(TAG, "三层架构: 无YAMNet待处理区间(pending为空)，使用第1层结果 for episode=$episodeId")
                    mergedAfterLayer2 = mergedAfterLayer1
                    audioEngineName = "VAD+YAMNet+三层(优化-无pending段)"
                } else {
                    // ===== v3.1.154: 使用独立进程YamnetService进行YAMNet推理 =====
                    // 根因：TFLite原生SIGSEGV崩溃会杀死主进程，try-catch无法捕获。
                    // 修复：通过独立进程(:yamnet)隔离TFLite推理，崩溃只影响子进程。
                    // v3.1.xxx: 进入YAMNet处理前更新通知，避免通知栏长时间卡在"2层-A"
                    // v3.2.76: 全局号段550-900
                    SegmentNotificationHelper.update(context, episodeId, episodeTitle, 550, "第2层-B YAMNet分类中")
                    reportProgress(550)
                    val yamnetAllSegments = mutableListOf<VoiceSegment>()
                    val totalIntervals = yamnetIntervals.size
                    var yamnetServiceSuccess = false
                    var yamnetErrorMsg: String? = null

                    try {
                        // v3.1.155: 使用辅助函数调用YamnetService
                        val intervalStarts = yamnetIntervals.map { it.first }.toLongArray()
                        val intervalEnds = yamnetIntervals.map { it.second }.toLongArray()

                        // v3.1.164: 使用分批处理，避免单个YamnetService崩溃导致全部区间丢失
                        val serviceResult = runYamnetServiceWithBatches(
                            context, pcmSourceFile.absolutePath,
                            intervalStarts, intervalEnds,
                            batchProgressCallback = { batchIdx, totalBatches ->
                                // v3.2.76: 每批完成后更新进度，全局号段550~900
                                val batchProgress = 550 + ((batchIdx + 1) * 350 / totalBatches).coerceIn(0, 350)
                                SegmentNotificationHelper.update(context, episodeId, episodeTitle, batchProgress, "第2层-B YAMNet分类中")
                                reportProgress(batchProgress)
                            }
                        )
                        if (serviceResult != null) {
                            yamnetAllSegments.addAll(serviceResult)
                            yamnetServiceSuccess = true
                            Log.i(TAG, "三层架构: YamnetService完成，${totalIntervals}个区间产出${serviceResult.size}段 for episode=$episodeId")
                        } else {
                            yamnetErrorMsg = "YamnetService失败"
                            Log.w(TAG, "三层架构: $yamnetErrorMsg for episode=$episodeId")
                        }
                    } catch (e: Throwable) {
                        yamnetErrorMsg = "YamnetService调用异常: ${e.javaClass.name}: ${e.message}"
                        Log.e(TAG, "三层架构: YamnetService调用异常: ${e.javaClass.name}: ${e.message} for episode=$episodeId")
                    }

                    if (yamnetServiceSuccess) {
                        // ===== VAD回退：YAMNet未覆盖的VAD区间保留为干货 =====
                        // v3.1.139: 当YAMNet对某个VAD区间完全无产出时，该区间的VAD活动段应保留为干货。
                        val vadFallbackSegments = mutableListOf<VoiceSegment>()
                        for (interval in yamnetIntervals) {
                            val hasYamnetCoverage = yamnetAllSegments.any { seg ->
                                seg.start < interval.second && seg.end > interval.first
                            }
                            if (!hasYamnetCoverage) {
                                val intervalDuration = interval.second - interval.first
                                if (intervalDuration >= 1500) {
                                    // v3.2.4-fix: YAMNet完全失败的场景，VAD回退段可能连续且超长，
                                    // 将其拆分为10分钟一个的小段，避免合并时全部连成1个巨段
                                    val CHUNK_MS = 600_000L // 10分钟
                                    if (intervalDuration > CHUNK_MS) {
                                        var chunkStart = interval.first
                                        while (chunkStart < interval.second) {
                                            val chunkEnd = minOf(chunkStart + CHUNK_MS, interval.second)
                                            vadFallbackSegments.add(VoiceSegment().apply {
                                                start = chunkStart
                                                end = chunkEnd
                                                hasVoice = true
                                                label = "水货"
                                                isSimulated = false
                                            })
                                            chunkStart = chunkEnd
                                        }
                                        Log.i(TAG, "三层架构: VAD回退: 区间${interval.first/1000}~${interval.second/1000}秒(${intervalDuration/1000}s) YAMNet无产出，拆分为${(intervalDuration + CHUNK_MS - 1) / CHUNK_MS}个10分钟小段保留为水货 for episode=$episodeId")
                                    } else {
                                        vadFallbackSegments.add(VoiceSegment().apply {
                                            start = interval.first
                                            end = interval.second
                                            hasVoice = true
                                            label = "水货"
                                            isSimulated = false
                                        })
                                        Log.i(TAG, "三层架构: VAD回退: 区间${interval.first/1000}~${interval.second/1000}秒(${intervalDuration/1000}s) YAMNet无产出，保留为水货 for episode=$episodeId")
                                    }
                                }
                            }
                        }
                        if (vadFallbackSegments.isNotEmpty()) {
                            writeFingerprintLog(context, "三层架构: VAD回退: ${vadFallbackSegments.size}个VAD区间无YAMNet产出，保留为干货（总${vadFallbackSegments.sumOf { it.end - it.start } / 1000}秒）")
                        }

                        // ===== 拼图式合并：指纹段 + YAMNet段 + VAD回退段 =====
                        val jigsawSegments = mutableListOf<VoiceSegment>()
                        // 1. YAMNet子段（全部保留）
                        jigsawSegments.addAll(yamnetAllSegments.map { it.copy() })
                        // 2. VAD回退段
                        jigsawSegments.addAll(vadFallbackSegments.map { it.copy() })
                        // 3. 指纹水货段，做保护性边界裁剪（避开所有YAMNet段）
                        for (waterSeg in waterSegmentsAfterLayer1) {
                            var clipStart = waterSeg.start
                            var clipEnd = waterSeg.end
                            val extraSplits = mutableListOf<Pair<Long, Long>>()
                            for (yamnetSeg in yamnetAllSegments) {
                                if (clipStart < yamnetSeg.end && clipEnd > yamnetSeg.start) {
                                    if (clipStart < yamnetSeg.start && clipEnd > yamnetSeg.end) {
                                        extraSplits.add(yamnetSeg.end to clipEnd)
                                        clipEnd = yamnetSeg.start
                                    } else {
                                        if (clipStart >= yamnetSeg.start && clipStart < yamnetSeg.end) clipStart = yamnetSeg.end
                                        if (clipEnd > yamnetSeg.start && clipEnd <= yamnetSeg.end) clipEnd = yamnetSeg.start
                                    }
                                }
                            }
                            if (clipEnd - clipStart >= 500) {
                                jigsawSegments.add(VoiceSegment().apply {
                                    start = clipStart; end = clipEnd
                                    hasVoice = false; label = "指纹水货"; isSimulated = false
                                })
                            }
                            for ((extraStart, extraEnd) in extraSplits) {
                                if (extraEnd - extraStart >= 500) {
                                    jigsawSegments.add(VoiceSegment().apply {
                                        start = extraStart; end = extraEnd
                                        hasVoice = false; label = "指纹水货"; isSimulated = false
                                    })
                                }
                            }
                        }
                        // v3.1.222-fix: 在合并前保留原始YAMNet干段作为抢救锚点（避免短讲话被merge吸收）
                        layer2SpeechRuns = yamnetAllSegments.filter { it.hasVoice && it.label != "静音" }.map { it.copy() }
                        // 4. 排序合并同类型相邻段
                        jigsawSegments.sortBy { it.start }
                        mergedAfterLayer2 = mergeAdjacentSegments(jigsawSegments)
                        audioEngineName = "VAD+YAMNet+三层(优化)"

                        // 日志统计
                        val yamnetDryCount = yamnetAllSegments.count { it.hasVoice }
                        val yamnetWaterCount = yamnetAllSegments.count { !it.hasVoice }
                        val yamnetSilenceCount = yamnetAllSegments.count { it.label == "静音" }
                        val yamnetDetail = if (yamnetAllSegments.size <= 15) {
                            yamnetAllSegments.joinToString("; ") { "${it.start}~${it.end}ms[${it.label}]" }
                        } else {
                            "首段[${yamnetAllSegments.first().start}~${yamnetAllSegments.first().end}ms/${yamnetAllSegments.first().label}], 末段[${yamnetAllSegments.last().start}~${yamnetAllSegments.last().end}ms/${yamnetAllSegments.last().label}]"
                        }
                        val yamnetTargetRange = yamnetAllSegments.filter { it.start in 600000..1100000 || it.end in 600000..1100000 || (it.start < 600000 && it.end > 1100000) }
                        val yamnetTargetDetail = if (yamnetTargetRange.isNotEmpty()) {
                            "目标区域(600~1100s): " + yamnetTargetRange.joinToString("; ") { "${it.start}~${it.end}ms[${it.label}]" }
                        } else {
                            "目标区域(600~1100s): 无段覆盖（异常）"
                        }
                        Log.i(TAG, "三层架构: 第二层-B YAMNet完成，${yamnetIntervals.size}个区间产出${yamnetAllSegments.size}段(干${yamnetDryCount}/水${yamnetWaterCount}/静音${yamnetSilenceCount})，合并后${mergedAfterLayer2.size}段 for episode=$episodeId")
                        Log.i(TAG, "三层架构: YAMNet子段详情: $yamnetDetail for episode=$episodeId")
                        Log.i(TAG, "三层架构: YAMNet子段目标区域详情: $yamnetTargetDetail for episode=$episodeId")
                        writeFingerprintLog(context, "三层架构: 第2层-B YAMNet完成: ${yamnetIntervals.size}个区间→${yamnetAllSegments.size}段(干${yamnetDryCount}/水${yamnetWaterCount}/静音${yamnetSilenceCount})，合并后${mergedAfterLayer2.size}段")
                        writeFingerprintLog(context, "三层架构: YAMNet子段目标区域(600~1100s): $yamnetTargetDetail")
                    } else {
                        Log.w(TAG, "三层架构: $yamnetErrorMsg，使用第1层结果 for episode=$episodeId")
                        writeFingerprintLog(context, "三层架构: $yamnetErrorMsg，使用第1层结果（已将pending段标记为分类失败，失败原因已记录到fingerprint日志）")
                        // v3.1.157: YamnetService失败时，不再默认转为干货。
                        // 将pending段标记为"分类失败"，保持hasVoice=false。
                        // 失败原因已由runYamnetService记录到fingerprint日志。
                        mergedAfterLayer2 = markYamnetFailedSegments(mergedAfterLayer1)
                        audioEngineName = "VAD+YAMNet+三层(YamnetService失败-不默认分类)"
                    }
                }
            } catch (e: Throwable) {
                val fpMsgVadError = "三层架构: 第二层优化方案异常: ${e.javaClass.name}: ${e.message}"
                Log.e(TAG, fpMsgVadError)
                writeFingerprintLog(context, fpMsgVadError)
                // v3.1.112: 记录完整调用栈到指纹日志，并向上抛出异常（不允许回退第1层）
                val sw = java.io.StringWriter()
                val pw = java.io.PrintWriter(sw)
                e.printStackTrace(pw)
                writeFingerprintLog(context, "三层架构: 第二层优化方案异常详情:\n${sw.toString().take(1000)}")
                // v3.1.112: 不允许回退第1层分段结果，向上抛出异常
                // 外层catch会捕获该异常并返回null，由调用方决定降级策略
                throw e
            }
        } else if (vadModelsReady && pcmSourceFile == null) {
            // v3.1.40: PCM文件不存在时，先重新生成完整版PCM（带进度通知），再运行优化VAD+YAMNet
            val fpMsgPcmMissing = "三层架构: 完整PCM文件不存在，重新生成PCM for episode=$episodeId"
            Log.i(TAG, fpMsgPcmMissing)
            writeFingerprintLog(context, fpMsgPcmMissing)
            // v3.2.76: 全局号段400（第1层结束点）
            SegmentNotificationHelper.update(context, episodeId, episodeTitle, 400, "重新生成PCM")
            reportProgress(400)

            val audioFile = AudioSegmentAnalyzer.getCachedAudioFile(context, episodeId, audioUrl)
            if (audioFile != null && audioFile.exists() && audioFile.length() > 1024 * 100) {
                val regenResult = AudioSegmentAnalyzer.preGeneratePcmFiles(
                    context, episodeId, audioUrl, effectiveDurationMs,
                    progressCallback = { pct ->
                        // v3.2.76: 全局号段400-500
                        SegmentNotificationHelper.update(context, episodeId, episodeTitle, 400 + pct / 10, "重新生成PCM ${pct}%")
                        reportProgress(400 + pct / 10)
                    }
                )
                if (regenResult) {
                    val pcmCacheDir = com.radio.app.RadioApplication.getPcmCacheDir(context)
                    val newFullPcm = File(pcmCacheDir, "${episodeId}_full.pcm")
                    if (newFullPcm.exists() && newFullPcm.length() > 0) {
                        regeneratedPcmFile = newFullPcm
                        Log.i(TAG, "三层架构: PCM重新生成成功，运行优化VAD+YAMNet for episode=$episodeId")
                        // v3.2.76: 全局号段500（第2层-A起点）
            SegmentNotificationHelper.update(context, episodeId, episodeTitle, 500, "PCM生成完成，开始VAD分析")
            reportProgress(500)

                        // v3.2.5-fix: PCM再生后重新执行第一层滑动窗口指纹匹配
                        // 根因：PCM再生路径完全跳过了第一层，导致219条金标准指纹从未参与匹配。
                        // 场景：PCM时长不匹配/不存在→固定分段→PCM再生→VAD+YAMNet(无指纹匹配)
                        // 结果：固定分段只有"待处理"段而无"指纹水货"段，全部依赖VAD+YAMNet→1个分段
                        var regenWaterSegments = waterSegmentsAfterLayer1
                        var regenPendingSegments = pendingSegments
                        var regenMergedAfterLayer1 = mergedAfterLayer1
                        if (formalLibrary.isNotEmpty() && ChromaprintExtractor.ensureLibraryLoaded(context)) {
                            try {
                                val regenSlidingStart = System.currentTimeMillis()
                                val regenSlidingResult = applyLayer1SlidingWindow(
                                    context, episodeId, newFullPcm, effectiveDurationMs,
                                    formalLibrary, null, fingerprintGroups, groupMembers, dbHelper
                                )
                                val regenWaterSegs = regenSlidingResult.filter { it.label == "指纹水货" }
                                val regenSlidingTime = System.currentTimeMillis() - regenSlidingStart
                                if (regenWaterSegs.isNotEmpty()) {
                                    Log.i(TAG, "三层架构: PCM再生后第一层滑动窗口匹配成功，${regenWaterSegs.size}个水货段，耗时${formatDuration(regenSlidingTime)} for episode=$episodeId")
                                    writeFingerprintLog(context, "三层架构: PCM再生后第一层滑动窗口匹配成功，${regenWaterSegs.size}个水货段，耗时${formatDuration(regenSlidingTime)}")
                                    regenMergedAfterLayer1 = regenSlidingResult
                                    regenWaterSegments = regenWaterSegs
                                    regenPendingSegments = regenSlidingResult.filter { it.label == "待处理" }
                                } else {
                                    Log.w(TAG, "三层架构: PCM再生后第一层滑动窗口无匹配，保持固定分段 for episode=$episodeId")
                                    writeFingerprintLog(context, "三层架构: PCM再生后第一层滑动窗口无匹配（0个水货段），保持固定分段")
                                }
                            } catch (e: Exception) {
                                Log.w(TAG, "三层架构: PCM再生后第一层滑动窗口异常: ${e.message} for episode=$episodeId")
                                writeFingerprintLog(context, "三层架构: PCM再生后第一层滑动窗口异常: ${e.javaClass.name}: ${e.message}")
                            }
                        }
                        try {
                            // ===== 第二层-A：VAD-only =====
                            val vadStartTime2 = System.currentTimeMillis()
                            var speechRanges = AudioSegmentAnalyzer.runVadOnly(
                                context, newFullPcm, effectiveDurationMs
                            ) { permille ->
                                // v3.2.76: 全局号段500-650
                                val mapped = 500 + (permille * 150 / 1000).coerceIn(0, 150)
                                SegmentNotificationHelper.update(context, episodeId, episodeTitle, mapped, "第2层-A VAD活动检测")
                                reportProgress(mapped)
                            }
                            // v3.1.194-fix: PCM再生路径VAD返回0活动段时重试一次
                            if (speechRanges.isEmpty()) {
                                Log.w(TAG, "三层架构: PCM再生后VAD首次返回0活动段，重置取消标志后重试VAD for episode=$episodeId")
                                AudioSegmentAnalyzer.resetCancellation()
                                Thread.interrupted()
                                speechRanges = AudioSegmentAnalyzer.runVadOnly(
                                    context, newFullPcm, effectiveDurationMs
                                ) { permille ->
                                    // v3.2.76: 全局号段500-650
                                    val mapped = 500 + (permille * 150 / 1000).coerceIn(0, 150)
                                    SegmentNotificationHelper.update(context, episodeId, episodeTitle, mapped, "第2层-A VAD重试")
                                    reportProgress(mapped)
                                }
                            }
                            val vadDurationMs2 = System.currentTimeMillis() - vadStartTime2
                            val vadTotalActivityMs2 = speechRanges.sumOf { it.durationMs }
                            val vadActivityRatio2 = if (effectiveDurationMs > 0) "%.1f".format(vadTotalActivityMs2 * 100.0 / effectiveDurationMs) else "0"
                            writeFingerprintLog(context, "三层架构: PCM再生后第2层-A VAD完成: ${speechRanges.size}个活动段（总${vadTotalActivityMs2}ms, 占比${vadActivityRatio2}%）, 耗时${formatDuration(vadDurationMs2)}")

                            // ===== VAD结果（可能为空，但不允许降级） =====
                            // v3.1.85: 移除所有降级路径，VAD无活动时直接用pending段，YAMNet始终运行
                            val rawIntervals = mutableListOf<Pair<Long, Long>>()
                            if (speechRanges.isEmpty()) {
                                Log.w(TAG, "三层架构: VAD无活动段，直接使用pending段作为YAMNet区间 for episode=$episodeId")
                                for (pending in regenPendingSegments) {
                                    rawIntervals.add(pending.start to pending.end)
                                }
                            } else {
                                for (pending in regenPendingSegments) {
                                    for (speech in speechRanges) {
                                        val interStart = maxOf(pending.start, speech.startMs)
                                        val interEnd = minOf(pending.end, speech.endMs)
                                        if (interEnd > interStart) {
                                            rawIntervals.add(interStart to interEnd)
                                        }
                                    }
                                }
                            }

                            // 过滤<1.5s，但保留至少1个区间（不允许降级跳过）
                            var yamnetIntervals = rawIntervals.filter { it.second - it.first >= 1500 }
                            if (yamnetIntervals.isEmpty() && rawIntervals.isNotEmpty()) {
                                Log.w(TAG, "三层架构: 所有区间<1.5s，保留最长1个区间 for episode=$episodeId")
                                yamnetIntervals = listOf(rawIntervals.maxByOrNull { it.second - it.first }!!)
                            }

                            // v3.1.86: 详细日志
                            val vadDetail2 = if (speechRanges.size <= 10) {
                                speechRanges.joinToString("; ") { "${it.startMs}~${it.endMs}ms(${it.durationMs}ms)" }
                            } else {
                                "首段[${speechRanges.first().startMs}~${speechRanges.first().endMs}ms], 末段[${speechRanges.last().startMs}~${speechRanges.last().endMs}ms]"
                            }
                            Log.i(TAG, "三层架构: VAD产出${speechRanges.size}个活动段: $vadDetail2 for episode=$episodeId")
                            // v3.1.90: 写指纹日志
                            writeFingerprintLog(context, "三层架构: 第2层-A VAD产出${speechRanges.size}个活动段（总${speechRanges.sumOf { it.durationMs }}ms）")
                            Log.i(TAG, "三层架构: YAMNet待处理${yamnetIntervals.size}个区间(原始${rawIntervals.size}个) for episode=$episodeId")
                            if (yamnetIntervals.isNotEmpty()) {
                                val intervalDetail2 = if (yamnetIntervals.size <= 10) {
                                    yamnetIntervals.joinToString("; ") { "${it.first}~${it.second}ms(${it.second - it.first}ms)" }
                                } else {
                                    "首区间[${yamnetIntervals.first().first}~${yamnetIntervals.first().second}ms], 末区间[${yamnetIntervals.last().first}~${yamnetIntervals.last().second}ms]"
                                }
                                Log.i(TAG, "三层架构: YAMNet区间详情: $intervalDetail2 for episode=$episodeId")
                                // v3.1.90: 写指纹日志
                                writeFingerprintLog(context, "三层架构: 第2层-B YAMNet待处理${yamnetIntervals.size}个区间: $intervalDetail2")
                            }

                            if (yamnetIntervals.isEmpty()) {
                                Log.w(TAG, "三层架构: 无YAMNet待处理区间(pending为空)，使用第1层结果 for episode=$episodeId")
                                mergedAfterLayer2 = regenMergedAfterLayer1
                                audioEngineName = "VAD+YAMNet+三层(优化-无pending段)"
                            } else {
                                // v3.1.155: PCM再生后也使用YamnetService进行YAMNet推理
                                // v3.1.xxx: 进入YAMNet处理前更新通知，避免通知栏长时间卡在"2层-A"
                                // v3.2.76: 全局号段650（第2层-B起点）
                                SegmentNotificationHelper.update(context, episodeId, episodeTitle, 650, "第2层-B YAMNet分类中")
                                reportProgress(650)
                                val yamnetAllSegments = mutableListOf<VoiceSegment>()
                                var yamnetRegenSuccess = false
                                var yamnetRegenError: String? = null

                                try {
                                    val intervalStarts = yamnetIntervals.map { it.first }.toLongArray()
                                    val intervalEnds = yamnetIntervals.map { it.second }.toLongArray()

                                    // v3.1.164: 使用分批处理，避免单个YamnetService崩溃导致全部区间丢失
                                    val serviceResult = runYamnetServiceWithBatches(
                                        context, newFullPcm.absolutePath,
                                        intervalStarts, intervalEnds,
                                        batchProgressCallback = { batchIdx, totalBatches ->
                                            // v3.2.76: 每批完成后更新进度通知，全局号段650~900
                                            val batchProgress = 650 + ((batchIdx + 1) * 250 / totalBatches).coerceIn(0, 250)
                                            SegmentNotificationHelper.update(context, episodeId, episodeTitle, batchProgress, "第2层-B YAMNet分类中")
                                            reportProgress(batchProgress)
                                        }
                                    )
                                    if (serviceResult != null) {
                                        yamnetAllSegments.addAll(serviceResult)
                                        yamnetRegenSuccess = true
                                        Log.i(TAG, "三层架构: YamnetService(PCM再生后)完成，${yamnetIntervals.size}个区间产出${serviceResult.size}段 for episode=$episodeId")
                                    } else {
                                        yamnetRegenError = "YamnetService(PCM再生后)失败"
                                        Log.w(TAG, "三层架构: $yamnetRegenError for episode=$episodeId")
                                    }
                                } catch (e: Throwable) {
                                    yamnetRegenError = "YamnetService(PCM再生后)异常: ${e.javaClass.name}: ${e.message}"
                                    Log.e(TAG, "三层架构: $yamnetRegenError for episode=$episodeId")
                                }

                                if (yamnetRegenSuccess) {
                                    // v3.1.106: 拼图合并：指纹段 + YAMNet子段（移除gap-filling）
                                    // v3.1.125: YAMNet干段优先于指纹水货段，裁剪指纹水货段避开YAMNet干段
                                    // v3.1.126: 裁剪指纹水货段避开所有YAMNet段（干段和水段），
                                    // YAMNet逐帧分类比指纹15秒窗口匹配更精确，分类结果应完全替代指纹覆盖。
                                    val jigsawSegments = mutableListOf<VoiceSegment>()
                                    // 1. YAMNet子段（全部保留，干段优先）
                                    jigsawSegments.addAll(yamnetAllSegments.map { it.copy() })
                                    // 2. 指纹水货段，做保护性边界裁剪（避开所有YAMNet段）
                                    for (waterSeg in regenWaterSegments) {
                                        var clipStart = waterSeg.start; var clipEnd = waterSeg.end
                                        val extraSplits = mutableListOf<Pair<Long, Long>>()
                                        for (yamnetSeg in yamnetAllSegments) {
                                            if (clipStart < yamnetSeg.end && clipEnd > yamnetSeg.start) {
                                                if (clipStart < yamnetSeg.start && clipEnd > yamnetSeg.end) {
                                                    extraSplits.add(yamnetSeg.end to clipEnd)
                                                    clipEnd = yamnetSeg.start
                                                } else {
                                                    if (clipStart >= yamnetSeg.start && clipStart < yamnetSeg.end) clipStart = yamnetSeg.end
                                                    if (clipEnd > yamnetSeg.start && clipEnd <= yamnetSeg.end) clipEnd = yamnetSeg.start
                                                }
                                            }
                                        }
                                        if (clipEnd - clipStart >= 500) {
                                            jigsawSegments.add(VoiceSegment().apply {
                                                start = clipStart; end = clipEnd; hasVoice = false; label = "指纹水货"; isSimulated = false
                                            })
                                        }
                                        for ((extraStart, extraEnd) in extraSplits) {
                                            if (extraEnd - extraStart >= 500) {
                                                jigsawSegments.add(VoiceSegment().apply {
                                                    start = extraStart; end = extraEnd; hasVoice = false; label = "指纹水货"; isSimulated = false
                                                })
                                            }
                                        }
                                    }
                                    // v3.1.222-fix: 合并前保留原始YAMNet干段作为抢救锚点
                                    layer2SpeechRuns = yamnetAllSegments.filter { it.hasVoice && it.label != "静音" }.map { it.copy() }
                                    jigsawSegments.sortBy { it.start }
                                    mergedAfterLayer2 = mergeAdjacentSegments(jigsawSegments)
                                    audioEngineName = "VAD+YAMNet+三层(优化-PCM重新生成)"

                                    val yamnetDryCount2 = yamnetAllSegments.count { it.hasVoice }
                                    val yamnetWaterCount2 = yamnetAllSegments.count { !it.hasVoice }
                                    val yamnetSilenceCount2 = yamnetAllSegments.count { it.label == "静音" }
                                    val yamnetDetail2 = if (yamnetAllSegments.size <= 15) {
                                        yamnetAllSegments.joinToString("; ") { "${it.start}~${it.end}ms[${it.label}]" }
                                    } else {
                                        "首段[${yamnetAllSegments.first().start}~${yamnetAllSegments.first().end}ms/${yamnetAllSegments.first().label}], 末段[${yamnetAllSegments.last().start}~${yamnetAllSegments.last().end}ms/${yamnetAllSegments.last().label}]"
                                    }
                                    Log.i(TAG, "三层架构: 第二层优化完成（PCM重新生成后），${yamnetIntervals.size}个区间产出${yamnetAllSegments.size}段(干${yamnetDryCount2}/水${yamnetWaterCount2}/静音${yamnetSilenceCount2})，合并后${mergedAfterLayer2.size}段 for episode=$episodeId")
                                    Log.i(TAG, "三层架构: YAMNet子段详情: $yamnetDetail2 for episode=$episodeId")
                                    writeFingerprintLog(context, "三层架构: 第2层-B YAMNet完成: ${yamnetIntervals.size}个区间→${yamnetAllSegments.size}段(干${yamnetDryCount2}/水${yamnetWaterCount2}/静音${yamnetSilenceCount2})，合并后${mergedAfterLayer2.size}段")
                                } else {
                                    Log.w(TAG, "三层架构: PCM再生后YamnetService失败($yamnetRegenError)，使用第1层结果 for episode=$episodeId")
                                    writeFingerprintLog(context, "三层架构: PCM再生后$yamnetRegenError，使用第1层结果（已将pending段标记为分类失败，失败原因已记录到fingerprint日志）")
                                    // v3.1.157: 同样不再默认转为干货，标记为"分类失败"
                                    mergedAfterLayer2 = markYamnetFailedSegments(regenMergedAfterLayer1)
                                    audioEngineName = "VAD+YAMNet+三层(YamnetService失败-不默认分类)"
                                }
                            }
                        } catch (e: Throwable) {
                            val fpMsgVadError = "三层架构: 重新生成PCM后优化方案异常: ${e.javaClass.name}: ${e.message}"
                            Log.e(TAG, fpMsgVadError)
                            writeFingerprintLog(context, fpMsgVadError)
                            val sw = java.io.StringWriter()
                            val pw = java.io.PrintWriter(sw)
                            e.printStackTrace(pw)
                            writeFingerprintLog(context, "三层架构: 重新生成PCM后优化方案异常详情:\n${sw.toString().take(1000)}")
                            // v3.1.112: 不允许回退第1层，向上抛出
                            throw e
                        }
                    } else {
                        mergedAfterLayer2 = mergedAfterLayer1
                        audioEngineName = "三层架构(仅第一层)"
                    }
                } else {
                    val fpMsgPcmFail = "三层架构: PCM重新生成失败，使用第1层结果 (audioFile=${audioFile?.name}, size=${audioFile?.length()}B)"
                    Log.w(TAG, fpMsgPcmFail)
                    writeFingerprintLog(context, fpMsgPcmFail)
                    mergedAfterLayer2 = mergedAfterLayer1
                    audioEngineName = "三层架构(仅第一层)"
                }
            } else {
                val fpMsgNoAudio = "三层架构: 音频文件不存在或过小(${audioFile?.name}, size=${audioFile?.length()}B)，无法重新生成PCM for episode=$episodeId"
                Log.w(TAG, fpMsgNoAudio)
                writeFingerprintLog(context, fpMsgNoAudio)
                mergedAfterLayer2 = mergedAfterLayer1
                audioEngineName = "三层架构(仅第一层)"
            }
        } else {
            // VAD不可用（模型未安装），使用第1层结果
            val reason = when {
                !vadModelsReady -> "VAD/YAMNet模型未安装"
                else -> "未知原因"
            }
            val fpMsgVadUnavailable = "三层架构: 第二层跳过($reason)"
            Log.w(TAG, fpMsgVadUnavailable)
            writeFingerprintLog(context, fpMsgVadUnavailable)
            mergedAfterLayer2 = mergedAfterLayer1
            audioEngineName = "VAD+YAMNet+三层(优化跳过)"
        } // 关闭if (vadModelsReady && pcmSourceFile != null)

        // 统计第2层VAD产出
        layer2DrySegments = mergedAfterLayer2.count { it.hasVoice }
        layer2WaterSegments = mergedAfterLayer2.count { !it.hasVoice }
        layer2TimeMs = System.currentTimeMillis() - layer2StartTime

        Log.i(TAG, "三层架构: 第二层完成，共${mergedAfterLayer2.size}个片段（干货${layer2DrySegments}段，水货${layer2WaterSegments}段），耗时${formatDuration(layer2TimeMs)}")
        // v3.1.90: 写指纹日志
        writeFingerprintLog(context, "三层架构: 第2层完成: ${mergedAfterLayer2.size}个片段（干${layer2DrySegments}段/水${layer2WaterSegments}段），耗时${formatDuration(layer2TimeMs)}")

        // ========== 第三层：指纹漏判召回（仅干货 + 仅金标准） ==========
        // v3.1.46: 添加第三层进度通知栏更新，确保三层分段全程都有进度显示
        // v3.2.76: 全局号段900-950（三层收尾），同时上报UI进度
        val layer3StartTime = System.currentTimeMillis()
        SegmentNotificationHelper.update(context, episodeId, episodeTitle, 900, "第3层指纹漏判召回")
        reportProgress(900)
        val layer3Result = if (goldStandardFingerprints.isNotEmpty() && ChromaprintExtractor.ensureLibraryLoaded(context)) {
            // v3.1.95: 使用带计数的召回函数，recallCount 是实际翻转的片段数
            // 原公式 recalled.waterCount - mergedAfterLayer2.waterCount 在合并后可能为负
            val (recalled, recallCount) = applyFingerprintRecallLayer3WithCount(context, episodeId, mergedAfterLayer2, goldStandardFingerprints)
            layer3RecallCount = recallCount
            layer3TimeMs = System.currentTimeMillis() - layer3StartTime
            Log.i(TAG, "三层架构: 第三层指纹漏判召回完成，召回${layer3RecallCount}个漏判片段，耗时${formatDuration(layer3TimeMs)}")
            writeFingerprintLog(context, "三层架构: 第3层指纹漏判召回完成，召回${layer3RecallCount}个漏判片段，耗时${formatDuration(layer3TimeMs)}")
            SegmentNotificationHelper.update(context, episodeId, episodeTitle, 950, "第3层召回完成，合并结果")
            reportProgress(950)
            recalled
        } else {
            val fpMsg = "三层架构: 第三层指纹漏判召回跳过（金标准库为空或指纹引擎未就绪）"
            Log.i(TAG, fpMsg)
            writeFingerprintLog(context, fpMsg)
            mergedAfterLayer2
        }

        // 最终合并
        // v3.1.95: 应用完整的后处理合并逻辑（碎片合并、干货合并、水分合并）
        // 解决三层架构连续水分分段未合并、总分段数过多的问题
        val merged = mergeAdjacentSegments(layer3Result)
        // v3.1.112: 记录合并前后的分段数，用于排查干货间丢失
        val dryBeforePost = merged.count { it.hasVoice }
        val waterBeforePost = merged.count { !it.hasVoice && isWaterLabel(it.label) }
        val failedBeforePost = merged.count { it.label == "分类失败" }
        val finalSegments = AudioSegmentAnalyzer.postProcessSegments(merged).toMutableList().apply {
            for (seg in this) {
                if (!seg.hasVoice && seg.label == null) {
                    seg.label = "指纹水货"
                }
            }
        }
        val dryAfterPost = finalSegments.count { it.hasVoice }
        // v3.1.158: 分类失败段不应计入水段统计，独立统计
        val waterAfterPost = finalSegments.count { !it.hasVoice && isWaterLabel(it.label) }
        val failedAfterPost = finalSegments.count { it.label == "分类失败" }
        val silenceAfterPost = finalSegments.count { it.label == "静音" }
        // v3.1.112: 详细记录后处理变化
        // v3.1.158: 分类失败段独立统计
        val beforeDetail = buildString {
            append("干${dryBeforePost}")
            if (waterBeforePost > 0) append("/水${waterBeforePost}")
            if (failedBeforePost > 0) append("/分类失败${failedBeforePost}")
        }
        val afterDetail = buildString {
            append("干${dryAfterPost}")
            if (waterAfterPost > 0) append("/水${waterAfterPost}")
            if (failedAfterPost > 0) append("/分类失败${failedAfterPost}")
            if (silenceAfterPost > 0) append("/静音${silenceAfterPost}")
        }
        writeFingerprintLog(context, "三层架构: 后处理结果: ${merged.size}段($beforeDetail) → ${finalSegments.size}段($afterDetail), 合并前${layer3Result.size}段")

        // v3.1.116: 填充段间间隙为静音段，确保时间轴100%连续
        // 根因：VAD活动段只覆盖了约89.3%的时间轴（见日志第2层-A VAD占比），
        // 剩余10.7%的静音间隙未被任何段覆盖，导致播放器显示时间不连续。
        // 拼图合并仅覆盖pending∩VAD区域，VAD非活动区域完全缺失。
        // 方法：对最终段按start排序，在相邻段间填充"静音"段。
        val gapFillCount = fillSilenceGaps(finalSegments, effectiveDurationMs, context, pcmSourceFile)
        if (gapFillCount > 0) {
            writeFingerprintLog(context, "三层架构: 填充${gapFillCount}个静音间隙，总段数: ${finalSegments.size}段(干${finalSegments.count { it.hasVoice }}/水${finalSegments.count { !it.hasVoice }})")
        }

        // v3.1.221-fix: 水段内嵌短人声抢救（在静音合并之前），把第二层识别出的短主持人讲话
        // (数秒、无背景音乐)从水段内部切出为干货，杜绝"短讲话被并入歌曲/指纹水段末尾"。
        val speechRescueCount = rescueShortSpeechInWater(finalSegments, layer2SpeechRuns, pcmSourceFile)
        if (speechRescueCount > 0) {
            writeFingerprintLog(context, "三层架构: 抢救${speechRescueCount}个内嵌短讲话为干货，总段数: ${finalSegments.size}段(干${finalSegments.count { it.hasVoice }}/水${finalSegments.count { !it.hasVoice && isWaterLabel(it.label) }})")
        }

        // v3.2.15-fix: 补接 VAD 锚点抢救线。此前 rescueSpeechByVadAndPcmInWater 已定义却从未被主链路调用，
        // 导致"YAMNet 把无BGM短讲话判作MUS → 不在YAMNet干段锚点中 → 上一行抢救不到"时无兜底。
        // 此处以 Silero VAD 活动段为补充锚点（纯语音活动检测，不依赖YAMNet类别裁决），
        // 配合 v3.2.15 响度化"非音乐"确认，把 10 秒主持人讲话这类被指纹水段合并的内容切回干货。
        val vadRescueCount = rescueSpeechByVadAndPcmInWater(finalSegments, layer2VadRanges, pcmSourceFile)
        if (vadRescueCount > 0) {
            writeFingerprintLog(context, "三层架构: VAD锚点抢救${vadRescueCount}个内嵌短讲话为干货，总段数: ${finalSegments.size}段(干${finalSegments.count { it.hasVoice }}/水${finalSegments.count { !it.hasVoice && isWaterLabel(it.label) }})")
            Log.i(TAG, "三层架构: VAD锚点抢救${vadRescueCount}个内嵌短讲话为干货 for episode=$episodeId")
        }

        // v3.1.224-fix: VAD+PCM频谱确认的短人声抢救（第二层-B YAMNet把无BGM短讲话判作MUS时，
        // 该讲话不在YAMNet干段锚点中，上一行抢救不到；此处以Silero VAD活动段为补充锚点，
        // 并用频谱谐波比确认"非音乐"后切出为干货，解决101:38~101:41仍并入97~101水段的问题）。
        // v3.1.225-fix: 直接PCM扫描的短人声抢救（不再依赖VAD锚点）。
        // v3.1.224 的VAD锚点法实测仍漏掉 101:38~41：无BGM主持人讲话通常安静(rms低)、
        // 有声调(zcr低)、频谱尖(flat低)、谐波强(harm高)，与周围水印(rms高/zcr高/flat高/harm低)
        // 明显可分。此处直接对每个最终水段做1秒窗中值分类，把满足发言人特征的短讲话段独立切为干货。
        val pcmRescueCount = rescueSpeechByPcmScanInWater(finalSegments, pcmSourceFile)
        if (pcmRescueCount > 0) {
            writeFingerprintLog(context, "三层架构: PCM短讲话扫描抢救${pcmRescueCount}个无BGM短讲话为干货，总段数: ${finalSegments.size}段(干${finalSegments.count { it.hasVoice }}/水${finalSegments.count { !it.hasVoice && isWaterLabel(it.label) }})")
            Log.i(TAG, "三层架构: PCM短讲话扫描抢救${pcmRescueCount}个无BGM短讲话为干货 for episode=$episodeId")
        } else {
            Log.i(TAG, "三层架构: PCM短讲话扫描抢救0个（无命中或无PCM） for episode=$episodeId")
        }

        // v3.1.230-fix: 先还原孤立于长水段中的极短干段为水，护住歌曲完整性。
        // 场景：歌曲内带人声片段被误判为短讲话抢救成 1.5~4s 干段，深埋两段长歌曲之间，
        // 或被相邻归并(干-短水-干)吞成长干段。此处优先将其并回水段，避免被归并逻辑固化。
        // v3.1.233: 先于 mergeAdjacentSpeechFragments 执行，防止歌内干段被归并吸收成难还原的长干段。
        val reabsorbCount = reabsorbTinyIsolatedSpeech(finalSegments, layer2SpeechRuns, pcmSourceFile)
        if (reabsorbCount > 0) {
            writeFingerprintLog(context, "三层架构: 还原${reabsorbCount}个孤立微段为水(歌曲人声还原)，总段数: ${finalSegments.size}段(干${finalSegments.count { it.hasVoice }}/水${finalSegments.count { !it.hasVoice }})")
            Log.i(TAG, "三层架构: 还原${reabsorbCount}个孤立微段为水 for episode=$episodeId")
        }

        // v3.1.230-fix: 相邻讲话归并——解决"短讲话不与后文大段讲话合并"及"干-短水-干碎片"。
        // 前置 rescueSpeechByPcmScanInWater 把每个短讲话独立成段，会与相邻大段讲话之间残留
        // 短水段(呼吸/停顿)。此处把"干 + 短水(<=PCMS_FRAG_GAP_MS) + 干"归并成一个完整讲话段，
        // 使连贯语音自然连成一段；真正的长水段(歌曲)因超过合并窗不会被吞噬。
        val fragMergeCount = mergeAdjacentSpeechFragments(finalSegments)
        if (fragMergeCount > 0) {
            writeFingerprintLog(context, "三层架构: 相邻讲话归并${fragMergeCount}处(干-短水-干→干)，总段数: ${finalSegments.size}段(干${finalSegments.count { it.hasVoice }}/水${finalSegments.count { !it.hasVoice }})")
            Log.i(TAG, "三层架构: 相邻讲话归并${fragMergeCount}处 for episode=$episodeId")
        }

        // v3.1.125: 合并静音段到相邻非静音段。
        // v3.1.126: 同时合并静音段到干货段，消除"静音+干货+静音"、"静音+干货"、"干货+静音"碎片化模式。
        val silenceMergedCount = mergeSilenceToAdjacentWater(finalSegments)
        if (silenceMergedCount > 0) {
            writeFingerprintLog(context, "三层架构: 合并${silenceMergedCount}个静音段到相邻非静音段，总段数: ${finalSegments.size}段(干${finalSegments.count { it.hasVoice }}/水${finalSegments.count { !it.hasVoice }})")
        }

        // v3.1.239-fix: 合并相邻同类型连续分段——消除"很多连续干货段"和"2秒碎段"。
        // 根因：reabsorb / rescueShortSpeech / rescueSpeechByPcmScan / mergeAdjacentSpeechFragments
        // 等各步会增删改段，可能把原本连续的同一内容切成多个首尾相接的同类型小段
        // （尤其连续的干货讲话段、以及被细分的2秒水段/干段）。它们时间上无缝，本质是同一段，
        // 只是被不同处理环节拆开。此处做最终归并：把相邻且同属"干"(hasVoice)或同属"水"(水标签)的
        // 连续段合并为一段，并受各自最大长度上限约束，防止合并成超长巨段。
        // 注意：仅合并"无缝相邻 + 同类型"，绝不跨类型（干-水边界被推翻）。
        val consecutiveMergeCount = mergeConsecutiveSameTypeSegments(finalSegments)
        if (consecutiveMergeCount > 0) {
            writeFingerprintLog(context, "三层架构: 最终合并${consecutiveMergeCount}处相邻同类型连续段，总段数: ${finalSegments.size}段(干${finalSegments.count { it.hasVoice }}/水${finalSegments.count { !it.hasVoice && isWaterLabel(it.label) }})")
            Log.i(TAG, "三层架构: 最终合并${consecutiveMergeCount}处相邻同类型连续段 for episode=$episodeId")
        }

        // v3.2.17-fix: 把"歌曲/片头/片尾切出"移到最终合并之后、硬校验之前执行。
        // 根因（用户实测 v3.2.16 仍失败：带音乐的片头被吞入大段主持人讲话，未切出）：
        // v3.2.16 把 cutSongByLoudnessJump 放在 fillSilenceGaps 之后、抢救线之前执行时，
        // 目标区域(720~960s)还是几十个 <60s 的 YAMNet 小干段，被 LOUD_SCAN_MIN_SEG_MS(60s)
        // 全部跳过；等后续抢救/归并线把它们连成 549472~1031866ms 巨干段时，切歌早已执行完毕，
        // 片头被吞。移到此处（mergeConsecutiveSameTypeSegments 之后）后：
        //  1) 巨干段已形成（dur>=60s），findBoundaryMusicRuns 能扫段首/段尾各45s范围，
        //     把带音乐的片头(>=INTRO_MIN_RUN_MS=8s、仅响度超限)从大段主持人讲话开头切出；
        //  2) 切出的"歌曲"标签段不在 isWaterLabel 内，enforceHardRules 的 mergeConsecutive
        //     只合并同类型相邻段，干-歌曲-干不会重新归并，片头保持独立；
        //  3) 段内中部的歌曲仍需 >= LOUD_MIN_RUN_MS(25s)，段首/段尾短片头走 findBoundaryMusicRuns
        //     的宽松边界判据(>=INTRO_MIN_RUN_MS=8s)，见 cutSongByLoudnessJump 注释。
        val songCutCount = cutSongByLoudnessJump(finalSegments, pcmSourceFile)
        if (songCutCount > 0) {
            writeFingerprintLog(context, "三层架构: 歌曲/片头切出${songCutCount}个歌曲段，总段数: ${finalSegments.size}段(干${finalSegments.count { it.hasVoice }}/水${finalSegments.count { !it.hasVoice && isWaterLabel(it.label) }})")
            Log.i(TAG, "三层架构: 歌曲/片头切出${songCutCount}个歌曲段 for episode=$episodeId")
        }

        // v3.2.18-fix: 指纹区间强制切出片头/歌曲——最终兜底。
        // 根因（用户反馈：42:10~42:24带音乐的片头仍未被拆分，被吞入大段主持人讲话）：
        // cutSongByLoudnessJump 边界宽松判据只扫段首/段尾各45s、中部歌曲需>=25s，短片头(14s)
        // 位于大干段中部时两者均漏检。此处用第一层指纹匹配确认的水货区间（金标准库强证据）
        // 把干段内部的水货区强制切出为"歌曲/片头"段，不依赖响度/谐波猜测。
        // v3.2.22-fix: 内部不再限制段长>=60s，短干段内完整包含的指纹水区同样切出；
        // 与抢救线"深埋抑制"配合，从源头阻止片头被抢救/归并线吞入大干段。
        val fpSongCutCount = cutByFingerprintWaterRanges(finalSegments)
        if (fpSongCutCount > 0) {
            writeFingerprintLog(context, "三层架构: 指纹区间强制切出${fpSongCutCount}个歌曲/片头段，总段数: ${finalSegments.size}段(干${finalSegments.count { it.hasVoice }}/水${finalSegments.count { !it.hasVoice && isWaterLabel(it.label) }})")
            Log.i(TAG, "三层架构: 指纹区间强制切出${fpSongCutCount}个歌曲/片头段 for episode=$episodeId")
        }

        // v3.2.111: 小节目边界精修——起点/终点判据落地（三尺度指纹过渡 + 双尺度声学事件 + 交叉互测）。
        // 低置信/判不出时保持原接缝不动（boundary=none），绝不按固定偏移或素材端点猜切点。
        // v3.2.112: PCM 入参取"入口 PCM 或本次再生后的完整 PCM"二者可用者——再生路径不得妨碍精修。
        val refinePcmFile = if (pcmSourceFile != null && pcmSourceFile.exists() && pcmSourceFile.length() > 0) {
            pcmSourceFile
        } else {
            regeneratedPcmFile
        }
        val refinedBoundaryCount = try {
            refineProgramBoundaries(context, episodeId, finalSegments, refinePcmFile, lastHeadOffsetMs, effectiveDurationMs)
        } catch (e: Throwable) {
            writeFingerprintLog(context, "边界精修异常: ${e.javaClass.name}: ${e.message} for episode=$episodeId")
            0
        }
        if (refinedBoundaryCount > 0) {
            writeFingerprintLog(context, "三层架构: 边界精修移动${refinedBoundaryCount}处接缝，总段数: ${finalSegments.size}段")
            Log.i(TAG, "三层架构: 边界精修移动${refinedBoundaryCount}处接缝 for episode=$episodeId")
        }

        // v3.1.240-hard: 【运行时硬校验·铁律固化】在任何后续逻辑与返回前，对最终结果强制执行
        // 不可变规则（R1时间轴连续/R2无同类型碎段/R3长度上限/R4标签合法），并对可自动修正项就地修复。
        // 这是"永久规则不依赖记忆"的兜底：只要本函数在 generateJiuAiTingSegments 中被调用，
        // 每次运行到这里必然执行一遍，任何新处理步骤加入也不会绕过。无法自动修复的违规统一上报一次。
        val hardIssue = enforceHardRules(finalSegments, effectiveDurationMs, context, pcmSourceFile)
        if (hardIssue != null) {
            writeFingerprintLog(context, "硬校验: 存在无法自动修复的违规—— $hardIssue for episode=$episodeId")
            Log.w(TAG, "硬校验: 无法自动修复—— $hardIssue for episode=$episodeId")
        }

        // v3.2.74: 超上限巨段兜底切分——硬校验后仍存在超过30分钟上限的分段时
        // （典型场景：PCM缺失/再生失败 → 固定分段兜底全标干货 → 相邻同类型合并成
        // 覆盖整节目的单个巨段，硬校验报"无法自动修复"），按上限等分切开，
        // 保证界面不会显示"整节目一个分段"。
        if (finalSegments.any { (it.end - it.start) > 1_800_000L }) {
            val repaired = ArrayList<VoiceSegment>()
            var oversizedCount = 0
            finalSegments.forEach { seg ->
                val len = seg.end - seg.start
                if (len <= 1_800_000L) {
                    repaired.add(seg)
                } else {
                    oversizedCount++
                    val parts = ((len + 1_799_999L) / 1_800_000L).toInt()
                    val partLen = len / parts
                    var s = seg.start
                    for (i in 0 until parts) {
                        val e = if (i == parts - 1) seg.end else s + partLen
                        // v3.2.75: 标记为兜底切分段——片段列表中特殊标注"未做音频分析"
                        repaired.add(seg.copy(start = s, end = e, isFallbackSplit = true))
                        s = e
                    }
                }
            }
            finalSegments.clear()
            finalSegments.addAll(repaired)
            writeFingerprintLog(context, "兜底保护: 切分${oversizedCount}个超30分钟上限巨段，切后共${repaired.size}段 for episode=$episodeId")
            Log.w(TAG, "兜底保护: 切分${oversizedCount}个超上限巨段 for episode=$episodeId")
        }

        // v3.1.135: 额外输出12~16分钟（720~960秒）区域的最终分段结果，便于调试主持人讲话被合并问题
        val finalTargetSegments = finalSegments.filter { it.start in 720000..960000 || it.end in 720000..960000 || (it.start < 720000 && it.end > 960000) }
        val finalTargetDetail = if (finalTargetSegments.isNotEmpty()) {
            val sb = StringBuilder()
            finalTargetSegments.forEach { seg ->
                sb.append("${seg.start}~${seg.end}ms[${seg.label} hasVoice=${seg.hasVoice}]; ")
            }
            sb.toString()
        } else {
            "无段覆盖（异常）"
        }
        writeFingerprintLog(context, "三层架构: 目标区域(720~960s=12~16分钟)最终分段详情: $finalTargetDetail for episode=$episodeId")
        Log.i(TAG, "三层架构: 目标区域(720~960s)最终分段详情: $finalTargetDetail for episode=$episodeId")

        // v3.1.221-fix: 额外输出95~102分钟（5700~6120秒）区域的最终分段结果，便于验证
        // 97~101分钟"超长指纹水段"是否被细分、以及101:38~101:41无BGM短讲话是否被切为干货。
        val finalTailSegments = finalSegments.filter { it.start in 5700000..6120000 || it.end in 5700000..6120000 || (it.start < 5700000 && it.end > 6120000) }
        val finalTailDetail = if (finalTailSegments.isNotEmpty()) {
            val sb = StringBuilder()
            finalTailSegments.forEach { seg ->
                sb.append("${seg.start}~${seg.end}ms[${seg.label} hasVoice=${seg.hasVoice}]; ")
            }
            sb.toString()
        } else {
            "无段覆盖（异常）"
        }
        writeFingerprintLog(context, "三层架构: 尾部区域(5700~6120s=95~102分钟)最终分段详情: $finalTailDetail for episode=$episodeId")
        Log.i(TAG, "三层架构: 尾部区域(5700~6120s)最终分段详情: $finalTailDetail for episode=$episodeId")

        // v3.1.222-fix: 输出95~102分钟内"第二层抢救锚点(原始YAMNet干段)"，用于定位
        // 101:38~101:41无BGM讲话是"锚点缺失(YAMNet判水)"还是"被合并吸收(已修复)"。
        val rescueAnchorDetail = layer2SpeechRuns
            .filter { it.start in 5700000..6120000 || it.end in 5700000..6120000 || (it.start < 5700000 && it.end > 6120000) }
            .joinToString("; ") { "${it.start}~${it.end}ms[干]" }
            .ifEmpty { "无（第二层在95~102分钟无任何干段锚点）" }
        writeFingerprintLog(context, "三层架构: 抢救锚点(95~102分钟原始YAMNet干段): $rescueAnchorDetail for episode=$episodeId")
        Log.i(TAG, "三层架构: 抢救锚点(95~102分钟原始YAMNet干段): $rescueAnchorDetail for episode=$episodeId")

        // 日志统计（含各层耗时和干货占比）
        val totalTimeMs = System.currentTimeMillis() - segStartTime
        val finalDryCount = finalSegments.count { it.hasVoice }
        val finalWaterCount = finalSegments.count { !it.hasVoice && isWaterLabel(it.label) }
        val finalFailedCount = finalSegments.count { it.label == "分类失败" }
        val dryRatio = if (finalSegments.isNotEmpty()) "%.1f".format(finalDryCount * 100.0 / finalSegments.size) else "0.0"
        // v3.1.158: 详细统计各分类段数
        val statsDetail = buildString {
            append("干货${finalDryCount}")
            if (finalWaterCount > 0) append("/水${finalWaterCount}")
            if (finalFailedCount > 0) append("/分类失败${finalFailedCount}")
        }
        val fpMsgStats = "三层架构完成: ${finalSegments.size}个片段（${statsDetail}，干货占比${dryRatio}%），总耗时${formatDuration(totalTimeMs)}（第1层${formatDuration(layer1TimeMs)}，第2层${formatDuration(layer2TimeMs)}，第3层${formatDuration(layer3TimeMs)}）"
        Log.i(TAG, fpMsgStats)
        writeFingerprintLog(context, fpMsgStats)

        // v3.1.30: 验证结果异常时仅记录日志，不允许回退其他方案
        val validationResult = validateThreeLayerResult(finalSegments, effectiveDurationMs)
        if (validationResult != null) {
            val fpMsgAbnormal = "三层架构结果异常: $validationResult（已记录，使用当前结果，不执行回退）"
            Log.w(TAG, fpMsgAbnormal)
            writeFingerprintLog(context, fpMsgAbnormal)
        }

        // ========== 观察池处理（v3.1.59: 整体try-catch防止DB异常导致崩溃） ==========
        try {
            if (goldStandardFingerprints.isNotEmpty() && ChromaprintExtractor.ensureLibraryLoaded(context)) {
                processObservationPoolForSegment(context, episodeId, finalSegments, mergedAfterLayer2, goldStandardFingerprints)
                val promoted = try {
                    dbHelper.getPromotableCandidates(POOL_PROMOTION_THRESHOLD_DEFAULT)
                } catch (e: Exception) {
                    Log.w(TAG, "观察池: getPromotableCandidates异常: ${e.message}")
                    emptyList()
                }
                for (candidate in promoted) {
                    try {
                        dbHelper.incrementObservationPoolHit(candidate.id, episodeId, POOL_PROMOTION_THRESHOLD_DEFAULT)
                    } catch (_: Exception) {}
                }
                try { dbHelper.cleanupExpiredObservationPool() } catch (_: Exception) {}

                val fpMsgPool = "观察池: 当前共${try { dbHelper.getObservationPoolCount() } catch (_: Exception) { 0 }}个候选"
                Log.i(TAG, fpMsgPool)
                writeFingerprintLog(context, fpMsgPool)
            } else {
                val fpMsg = "观察池处理: 跳过（金标准库为空或指纹引擎未就绪）"
                Log.i(TAG, fpMsg)
                writeFingerprintLog(context, fpMsg)
            }
        } catch (e: Throwable) {
            val fpMsgPoolError = "观察池处理异常: ${e.javaClass.name}: ${e.message}"
            Log.w(TAG, fpMsgPoolError)
            writeFingerprintLog(context, fpMsgPoolError)
        }

        // v3.1.28: 更新通知为100%完成
        SegmentNotificationHelper.update(context, episodeId, episodeTitle, 1000, "三层分段完成")

        val fpMsgDone = "就AI听三层架构完成: ${finalSegments.size}个片段（${statsDetail}，干货占比${dryRatio}%），总耗时${formatDuration(totalTimeMs)}（第1层${formatDuration(layer1TimeMs)}，第2层${formatDuration(layer2TimeMs)}，第3层${formatDuration(layer3TimeMs)}）"
        Log.i(TAG, fpMsgDone)
        writeFingerprintLog(context, fpMsgDone)

        // v3.1.xxx: 短暂停留让用户看到"三层分段完成"通知，再结束会话
        try { Thread.sleep(500) } catch (_: InterruptedException) {}
        SegmentNotificationHelper.endSession(context, episodeId)
        return JiuAiTingResult(
            segments = finalSegments,
            engineName = audioEngineName,
            processingTimeMs = System.currentTimeMillis() - segStartTime,
            matchedCount = layer1MatchCount + layer3RecallCount,
            totalDrySegments = 0,
            layer1MatchCount = layer1MatchCount,
            layer3RecallCount = layer3RecallCount,
            observationPoolNewCount = observationPoolNewCount,
            observationPoolHitCount = observationPoolHitCount
        )
        } else {
            // 没有待处理片段且无PCM文件，直接使用第一层结果
            val fpMsg = "三层架构: 无待处理片段且无PCM文件，跳过第二、三层，直接使用第一层结果"
            Log.i(TAG, fpMsg)
            writeFingerprintLog(context, fpMsg)
            SegmentNotificationHelper.endSession(context, episodeId)
            return JiuAiTingResult(
                segments = mergedAfterLayer1,
                engineName = "三层架构(仅第一层)",
                processingTimeMs = System.currentTimeMillis() - segStartTime,
                matchedCount = layer1MatchCount,
                totalDrySegments = mergedAfterLayer1.size,
                layer1MatchCount = layer1MatchCount,
                layer3RecallCount = 0,
                observationPoolNewCount = 0,
                observationPoolHitCount = 0
            )
        }
        } catch (e: Throwable) {
            val fpMsgCrash = "generateJiuAiTingSegments 崩溃: ${e.javaClass.name}: ${e.message}"
            Log.e(TAG, fpMsgCrash)
            writeFingerprintLog(context, fpMsgCrash)
            // v3.1.111: 记录崩溃的完整调用栈到指纹日志
            val sw = java.io.StringWriter()
            val pw = java.io.PrintWriter(sw)
            e.printStackTrace(pw)
            writeFingerprintLog(context, "generateJiuAiTingSegments 崩溃详情:\n${sw.toString().take(1000)}")
            // v3.1.59: 崩溃时确保通知会话结束，防止残留状态
            try { SegmentNotificationHelper.endSession(context, episodeId) } catch (_: Exception) {}
            return null
        } finally {
            // v3.1.108: 恢复之前的分析线程引用
            AudioSegmentAnalyzer.setCurrentAnalysisThread(savedAnalysisThread)
            // v3.1.214-fix: 清除本次处理尝试标记（无论成功/崩溃都清除），
            // 允许巡逻在同一会话中重试（但受冷却期保护，30分钟内不重复触发）
            removeProcessingAttempt(episodeId)
            // v3.1.219-fix: 原子释放三层分段锁
            releaseThreeLayerSegmentLock()
            // v3.1.51: 同时清除全局标志，允许后续分段请求
            SegmentNotificationHelper.isSegmenting = false
            // v3.1.59: 崩溃后清除segmentingEpisodes条目，防止后续请求被永久拒绝
            segmentingEpisodes.remove(episodeId)
        }
    }

    /**
     * v3.1.157: 当YamnetService失败时，将第一层结果中的"待处理"段标记为"分类失败"。
     * 不再默认转为干货——用户要求：不允许因为处理失败而默认为干货或水分。
     * 失败原因已由runYamnetService记录到指纹日志，此处仅标记分类状态。
     */
    private fun markYamnetFailedSegments(layer1: List<VoiceSegment>): List<VoiceSegment> {
        val fixed = layer1.map { seg ->
            if (!seg.hasVoice && !isWaterLabel(seg.label)) {
                seg.copy().apply {
                    // 保持hasVoice=false（YAMNet未确认是人声）
                    // 修改label为"分类失败"以明确标识YAMNet未完成分类
                    label = "分类失败"
                }
            } else {
                seg
            }
        }
        return mergeAdjacentSegments(fixed)
    }

    /**
     * v3.1.164: 分批调用YamnetService，每批最多BATCH_SIZE个区间。
     * 根因：YamnetService在TFLite推理时可能发生SIGSEGV原生崩溃。
     * 如果一次发送全部291个区间，崩溃在第21个区间，则损失全部291个区间的结果。
     * 分批后，如果崩溃在第3批的第1个区间（即区间21），只损失本批的10个区间，
     * 前两批（区间1~20）的结果已成功返回。
     *
     * @param context Android上下文
     * @param pcmPath PCM文件绝对路径
     * @param intervalStarts 区间起始时间数组(ms)
     * @param intervalEnds 区间结束时间数组(ms)
     * @param batchSize 每批区间数，默认10
     * @param batchTimeoutMs 每批超时时间(ms)，默认60秒（XNNPACK加速后每批仅需8-20秒，60秒足够）
     * @return 成功时返回所有批次的合并segments列表，全部失败时返回null
     */
    private fun runYamnetServiceWithBatches(
        context: Context,
        pcmPath: String,
        intervalStarts: LongArray,
        intervalEnds: LongArray,
        // v3.2.4-fix: batchSize从10降到5，减少每批推理量降低SIGSEGV崩溃概率
        // 根因：TFLite XNNPACK在连续推理大量区间时更容易触发SIGSEGV，
        // 每批5个区间崩溃时只损失5个区间的结果，提高YAMNet整体成功率
        batchSize: Int = 5,
        batchTimeoutMs: Long = 60_000L,
        batchProgressCallback: ((batchIndex: Int, totalBatches: Int) -> Unit)? = null
    ): List<VoiceSegment>? {
        val totalIntervals = intervalStarts.size
        if (totalIntervals == 0) return emptyList()

        // 如果区间数少于batchSize，直接调用原始runYamnetService
        if (totalIntervals <= batchSize) {
            return runYamnetService(context, pcmPath, intervalStarts, intervalEnds)
        }

        val allResults = mutableListOf<VoiceSegment>()
        var anySuccess = false
        // v3.2.76: 连续零产出批熔断计数——保证"始终无法完成"的死循环有出口
        var failedBatchStreak = 0
        val totalBatches = (totalIntervals + batchSize - 1) / batchSize

        Log.i(TAG, "runYamnetServiceWithBatches: ${totalIntervals}个区间，分${totalBatches}批，每批${batchSize}个 for pcm=$pcmPath")
        writeFingerprintLog(context, "runYamnetServiceWithBatches: ${totalIntervals}个区间，分${totalBatches}批，每批${batchSize}个")

        for (batchIndex in 0 until totalBatches) {
            val startIdx = batchIndex * batchSize
            val endIdx = minOf(startIdx + batchSize, totalIntervals)
            val batchCount = endIdx - startIdx

            val batchStarts = LongArray(batchCount) { intervalStarts[startIdx + it] }
            val batchEnds = LongArray(batchCount) { intervalEnds[startIdx + it] }

            Log.i(TAG, "runYamnetServiceWithBatches: 第${batchIndex+1}/${totalBatches}批 (区间${startIdx+1}~${endIdx}, ${batchCount}个)")
            writeFingerprintLog(context, "runYamnetServiceWithBatches: 第${batchIndex+1}/${totalBatches}批 区间${startIdx+1}~${endIdx}")

            // v3.1.xxx: 每批处理前更新进度通知
            batchProgressCallback?.invoke(batchIndex, totalBatches)

            // 每批启动独立的YamnetService，崩溃只影响本批
            val batchResult = runYamnetService(
                context, pcmPath, batchStarts, batchEnds, batchTimeoutMs
            )

            if (batchResult != null) {
                allResults.addAll(batchResult)
                anySuccess = true
                Log.i(TAG, "runYamnetServiceWithBatches: 第${batchIndex+1}/${totalBatches}批完成，产出${batchResult.size}段，累计${allResults.size}段")
                writeFingerprintLog(context, "runYamnetServiceWithBatches: 第${batchIndex+1}/${totalBatches}批完成，产出${batchResult.size}段")
            } else {
                // v3.1.216-fix: 整批失败时，逐区间单独重试，最大化YAMNet覆盖率
                // 根因：整批5个区间中只要一个触发SIGSEGV/超时，runYamnetService就返回null，
                // 该批所有区间都无YAMNet产出→VAD回退一刀切标为干货→歌曲后半段与主持人讲话合并。
                // 改为逐区间重试：单区间推理比5区间更稳定，能救回大量本会回退为干货的歌曲区间。
                Log.w(TAG, "runYamnetServiceWithBatches: 第${batchIndex+1}/${totalBatches}批失败，改为逐区间重试(${batchCount}个)")
                writeFingerprintLog(context, "runYamnetServiceWithBatches: 第${batchIndex+1}/${totalBatches}批失败，逐区间重试")
                if (!isYamnetProcessAlive(context)) {
                    Log.w(TAG, "runYamnetServiceWithBatches: YamnetService进程已死，等待进程重启后再逐区间重试")
                    writeFingerprintLog(context, "runYamnetServiceWithBatches: 等待YamnetService进程重启")
                    waitForYamnetProcessAlive(context, 2_000L)
                }
                var retryRecoverCount = 0
                for (k in 0 until batchCount) {
                    // 逐个区间单独推理（单区间，缩短超时避免长时间阻塞）
                    val singleStarts = LongArray(1) { batchStarts[k] }
                    val singleEnds = LongArray(1) { batchEnds[k] }
                    val singleResult = try {
                        runYamnetService(context, pcmPath, singleStarts, singleEnds, 45_000L)
                    } catch (e: Throwable) {
                        Log.w(TAG, "runYamnetServiceWithBatches: 逐区间重试异常 interval=${startIdx+k}: ${e.javaClass.name}: ${e.message}")
                        null
                    }
                    if (singleResult != null && singleResult.isNotEmpty()) {
                        allResults.addAll(singleResult)
                        anySuccess = true
                        retryRecoverCount++
                        Log.i(TAG, "runYamnetServiceWithBatches: 逐区间重试成功 interval=${startIdx+k}, 产出${singleResult.size}段，累计${allResults.size}段")
                        writeFingerprintLog(context, "runYamnetServiceWithBatches: 逐区间重试成功 interval=${startIdx+k}")
                    }
                    // 每次重试后确保进程存活再处理下一个区间
                    if (k + 1 < batchCount && !isYamnetProcessAlive(context)) {
                        waitForYamnetProcessAlive(context, 1_500L)
                    }
                }
                if (retryRecoverCount > 0) {
                    // v3.2.76: 部分救回说明推理仍在推进，熔断计数归零
                    failedBatchStreak = 0
                    Log.i(TAG, "runYamnetServiceWithBatches: 第${batchIndex+1}/${totalBatches}批逐区间重试救回${retryRecoverCount}/${batchCount}个区间")
                    writeFingerprintLog(context, "runYamnetServiceWithBatches: 逐区间重试救回${retryRecoverCount}/${batchCount}个区间")
                } else {
                    // v3.2.76: 连续零产出批熔断——TFLite反复卡死（自杀重启）仍无推进
                    // （如系统持续过载）时，连续5批零产出即提前结束：已有结果照常返回
                    // 走完第2/3层，全零则走既有降级（固定分段），
                    // 保证分段任务永远"能完成"，不再无限循环耗尽用户耐心。
                    failedBatchStreak++
                    if (failedBatchStreak >= 5) {
                        Log.w(TAG, "runYamnetServiceWithBatches: 连续${failedBatchStreak}批零产出，熔断提前结束(已成功${allResults.size}段)")
                        writeFingerprintLog(context, "runYamnetServiceWithBatches: 连续${failedBatchStreak}批零产出，熔断提前结束(已成功${allResults.size}段)，放弃剩余${totalBatches - batchIndex - 1}批")
                        break
                    }
                    Log.w(TAG, "runYamnetServiceWithBatches: 第${batchIndex+1}/${totalBatches}批逐区间重试零救回(连续第${failedBatchStreak}批)")
                    writeFingerprintLog(context, "runYamnetServiceWithBatches: 第${batchIndex+1}/${totalBatches}批零救回(连续第${failedBatchStreak}批)")
                }
            }
        }

        if (!anySuccess) {
            Log.w(TAG, "runYamnetServiceWithBatches: 全部${totalBatches}批均失败，返回null")
            writeFingerprintLog(context, "runYamnetServiceWithBatches: 全部${totalBatches}批均失败，返回null")
            return null
        }

        Log.i(TAG, "runYamnetServiceWithBatches: 完成，${totalBatches}批中部分成功，共${allResults.size}段")
        writeFingerprintLog(context, "runYamnetServiceWithBatches: 完成，共${allResults.size}段")
        return allResults
    }

    /**
     * v3.1.155: 使用YamnetService进行YAMNet推理的辅助函数。
     * 在独立进程(:yamnet)中运行TFLite推理，即使原生SIGSEGV崩溃也不会影响主进程。
     *
     * @param context Android上下文
     * @param pcmPath PCM文件绝对路径
     * @param intervalStarts 区间起始时间数组(ms)
     * @param intervalEnds 区间结束时间数组(ms)
     * @param timeoutMs 整体超时时间(ms)，默认600秒
     * v3.1.160: 改为轮询检测服务进程崩溃，避免等满600秒才知道进程已死
     * @return 成功时返回segments列表，失败时返回null（错误信息通过日志输出）
     */
    private fun runYamnetService(
        context: Context,
        pcmPath: String,
        intervalStarts: LongArray,
        intervalEnds: LongArray,
        timeoutMs: Long = 600_000L
    ): List<VoiceSegment>? {
        val cancelFileName = "yamnet_cancel_${System.currentTimeMillis()}_${Thread.currentThread().id}.tmp"
        val cancelFile = File(context.cacheDir, cancelFileName)
        try { cancelFile.delete() } catch (_: Exception) {}

        try {
            val latch = CountDownLatch(1)
            // 不需要@Volatile：CountDownLatch的await()提供happens-before保证
            var serviceSegments = ArrayList<VoiceSegment>()
            var serviceError: String? = null
            var serviceErrorDetail: String? = null

            val intent = Intent(context, YamnetService::class.java).apply {
                putExtra(YamnetService.EXTRA_PCM_PATH, pcmPath)
                putExtra(YamnetService.EXTRA_INTERVAL_STARTS, intervalStarts)
                putExtra(YamnetService.EXTRA_INTERVAL_ENDS, intervalEnds)
                putExtra(YamnetService.EXTRA_CANCEL_FILE, cancelFile.absolutePath)
                // 使用null Handler使回调在Binder线程执行，避免主线程latch.await()死锁
                putExtra(YamnetService.EXTRA_RECEIVER, object : ResultReceiver(null) {
                    override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                        when (resultCode) {
                            YamnetService.CODE_SUCCESS -> {
                                // v3.1.166: 跨进程Bundle反序列化前设置正确的ClassLoader
                                // 根因：Bundle通过Binder传输后，Parcel使用BootClassLoader查找VoiceSegment，
                                // 导致ClassNotFoundException → BadParcelableException → latch.countDown()永不执行
                                resultData?.setClassLoader(VoiceSegment::class.java.classLoader)
                                val segments = resultData?.getParcelableArrayList<VoiceSegment>(YamnetService.RESULT_SEGMENTS)
                                if (segments != null) {
                                    serviceSegments = segments
                                }
                                latch.countDown()
                            }
                            YamnetService.CODE_ERROR -> {
                                serviceError = resultData?.getString(YamnetService.RESULT_ERROR)
                                serviceErrorDetail = resultData?.getString(YamnetService.RESULT_ERROR_DETAIL)
                                latch.countDown()
                            }
                            YamnetService.CODE_PROGRESS -> {
                                // 进度回调在Binder线程，不需要更新UI，只用于日志
                            }
                        }
                    }
                })
            }
            context.startService(intent)

            // v3.1.160: 使用轮询等待，每10秒检查服务进程是否存活
            // 根因：YamnetService进程在TFLite调用时SIGSEGV崩溃，latch.await()永远等不到回调
            // v3.1.175-fix: 从30秒缩短到5秒，减少崩溃后等待时间
            // v3.1.214-fix: 从5秒延长到10秒，减少ActivityManager轮询对系统资源的消耗
            val startTime = System.currentTimeMillis()
            var waited = false
            while (System.currentTimeMillis() - startTime < timeoutMs) {
                waited = latch.await(10, TimeUnit.SECONDS)
                if (waited) break
                // 每10秒检查一次服务进程是否还活着
                try {
                    val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                    val processes = am.runningAppProcesses
                    var yamnetAlive = false
                    if (processes != null) {
                        for (p in processes) {
                            if (p.processName == "com.radio.app:yamnet") {
                                yamnetAlive = true
                                break
                            }
                        }
                    }
                    if (!yamnetAlive) {
                        val crashMsg = "YamnetService进程崩溃(TFLite SIGSEGV)，已等待${(System.currentTimeMillis()-startTime)/1000}秒"
                        Log.w(TAG, "runYamnetService: $crashMsg")
                        writeFingerprintLog(context, "runYamnetService: $crashMsg")
                        // v3.1.214-fix: 读取崩溃检查点文件以确定崩溃位置
                        try {
                            val checkpointDir = File(context.cacheDir, "yamnet_crash_checkpoints")
                            if (checkpointDir.exists()) {
                                val checkpoints = checkpointDir.listFiles()
                                if (checkpoints != null && checkpoints.isNotEmpty()) {
                                    // 读取最新的检查点文件（按修改时间排序）
                                    val latestCheckpoint = checkpoints.maxByOrNull { it.lastModified() }
                                    if (latestCheckpoint != null && latestCheckpoint.exists()) {
                                        val checkpointContent = latestCheckpoint.readText().take(500)
                                        Log.w(TAG, "runYamnetService: 崩溃检查点: ${latestCheckpoint.name}\n$checkpointContent")
                                        writeFingerprintLog(context, "runYamnetService崩溃检查点: ${latestCheckpoint.name} | $checkpointContent")
                                    }
                                }
                            }
                        } catch (_: Exception) {}
                        // 进程已死，无需继续等待，提前返回
                        serviceError = "YamnetService进程崩溃"
                        return null
                    }
                } catch (_: Exception) {}
            }

            if (!waited) {
                try { cancelFile.createNewFile() } catch (_: Exception) {}
                val timeoutMsg = "YamnetService超时(${timeoutMs/1000}秒): pcm=$pcmPath, 区间数=${intervalStarts.size}"
                Log.w(TAG, "runYamnetService: $timeoutMsg")
                writeFingerprintLog(context, "runYamnetService: $timeoutMsg")
                return null
            }
            if (serviceError != null) {
                val errMsg = "YamnetService异常: $serviceError"
                Log.w(TAG, "runYamnetService: $errMsg")
                if (serviceErrorDetail != null) {
                    Log.w(TAG, "runYamnetService: 异常详情:\n${serviceErrorDetail!!.take(500)}")
                }
                writeFingerprintLog(context, "runYamnetService: $errMsg")
                if (serviceErrorDetail != null) {
                    writeFingerprintLog(context, "runYamnetService异常详情: ${serviceErrorDetail!!.take(500)}")
                }
                return null
            }
            return serviceSegments
        } catch (e: Throwable) {
            val errMsg = "runYamnetService: 调用异常: ${e.javaClass.name}: ${e.message}"
            Log.e(TAG, errMsg)
            writeFingerprintLog(context, errMsg)
            val sw = StringWriter()
            val pw = PrintWriter(sw)
            e.printStackTrace(pw)
            writeFingerprintLog(context, "runYamnetService调用异常堆栈: ${sw.toString().take(500)}")
            return null
        } finally {
            try { cancelFile.delete() } catch (_: Exception) {}
        }
    }

    // v3.1.169: 检查YamnetService进程(:yamnet)是否存活
    private fun isYamnetProcessAlive(context: Context): Boolean {
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val processes = am.runningAppProcesses
            if (processes != null) {
                for (p in processes) {
                    if (p.processName == "com.radio.app:yamnet") {
                        return true
                    }
                }
            }
        } catch (_: Exception) {}
        return false
    }

    // v3.1.214-fix: 检查指定节目是否在冷却期内（最近30分钟内已触发过分段但未完成）
    private fun isProcessingAttemptWithinCooldown(episodeId: String): Boolean {
        val lastAttempt = processingAttemptTimestamps[episodeId]
        if (lastAttempt != null) {
            val elapsed = System.currentTimeMillis() - lastAttempt
            if (elapsed < PROCESSING_ATTEMPT_COOLDOWN_MS) {
                Log.w(TAG, "isProcessingAttemptWithinCooldown: episode=$episodeId 在冷却期内(已过${elapsed/1000}秒/<${PROCESSING_ATTEMPT_COOLDOWN_MS/1000}秒)，跳过重复请求 for episode=$episodeId")
                return true
            } else {
                // 冷却期已过，清除旧标记，允许重新处理
                processingAttemptTimestamps.remove(episodeId)
                Log.i(TAG, "isProcessingAttemptWithinCooldown: episode=$episodeId 冷却期已过(已过${elapsed/1000}秒)，清除旧标记")
            }
        }
        return false
    }

    // v3.1.214-fix: 记录处理尝试开始时间戳
    private fun recordProcessingAttempt(episodeId: String) {
        processingAttemptTimestamps[episodeId] = System.currentTimeMillis()
        Log.i(TAG, "recordProcessingAttempt: episode=$episodeId 记录处理尝试开始 for episode=$episodeId")
    }

    // v3.1.214-fix: 清除处理尝试标记（分段正常完成时调用）
    private fun removeProcessingAttempt(episodeId: String) {
        processingAttemptTimestamps.remove(episodeId)
        Log.i(TAG, "removeProcessingAttempt: episode=$episodeId 清除处理尝试标记 for episode=$episodeId")
    }

    // v3.1.169: 等待YamnetService进程重新启动（SIGSEGV崩溃后等待系统重启进程）
    // v3.1.175-fix: 检测到进程不存活时，立即force-stop杀死僵尸进程，确保下一次startService触发全新进程
    private fun waitForYamnetProcessAlive(context: Context, maxWaitMs: Long): Boolean {
        val startTime = System.currentTimeMillis()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager

        // v3.1.175-fix: 检测到进程已死，先强制杀死僵尸进程
        // 根因：Android有时会保留僵尸进程，新的startService仍然发送到同一个进程，导致继续超时
        if (!isYamnetProcessAlive(context)) {
            try {
                val killed = am.killBackgroundProcesses("com.radio.app:yamnet")
                Log.i(TAG, "waitForYamnetProcessAlive: 强制杀死:yamnet僵尸进程，killBackgroundProcesses返回=$killed")
                writeFingerprintLog(context, "waitForYamnetProcessAlive: 强制杀死:yamnet僵尸进程")
            } catch (_: Exception) {
                Log.w(TAG, "waitForYamnetProcessAlive: 强制杀死:yamnet进程失败")
            }
        }

        while (System.currentTimeMillis() - startTime < maxWaitMs) {
            if (isYamnetProcessAlive(context)) {
                val elapsed = System.currentTimeMillis() - startTime
                Log.i(TAG, "waitForYamnetProcessAlive: 服务进程已重启，等待${elapsed}ms")
                writeFingerprintLog(context, "waitForYamnetProcessAlive: 服务进程已重启，等待${elapsed}ms")
                return true
            }
            try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
        }
        Log.w(TAG, "waitForYamnetProcessAlive: 服务进程在${maxWaitMs}ms内未重启")
        writeFingerprintLog(context, "waitForYamnetProcessAlive: 服务进程在${maxWaitMs}ms内未重启")
        return false
    }

    /**
     * v3.1.23: 第一层滑动窗口指纹匹配。
     * 对完整PCM以固定窗口大小滑动，提取每个窗口的指纹并与正式指纹库比对。
     * 匹配到的窗口合并为水货段，未匹配的窗口标记为干货。
     * 不再依赖任何已有分段结果，完全从头开始。
     *
     * v3.1.128: 三重加速优化：
     * 1. PCM能量静音跳过：计算窗口RMS能量，低于阈值跳过（静音窗口无需匹配）
     * 2. 指纹哈希前缀索引：预建指纹库哈希前缀→指纹列表映射，仅对比哈希前缀匹配的指纹
     * 3. 指纹分组去重：同一分组只保留代表指纹，避免近似指纹重复对比
     */
    private fun applyLayer1SlidingWindow(
        context: Context,
        episodeId: String,
        pcmFile: File,
        durationMs: Long,
        formalLibrary: List<AudioFingerprint>,
        progressCallback: ((Int, Long, Long) -> Unit)? = null,
        // v3.1.129: 指纹分组信息，用于缩减对比量
        fingerprintGroups: List<FingerprintGroupInfo> = emptyList(),
        groupMembers: List<FingerprintGroupMember> = emptyList(),
        dbHelper: RadioDatabaseHelper? = null
    ): List<VoiceSegment> {
        if (!ChromaprintExtractor.ensureLibraryLoaded(context)) {
            val fpMsg = "第一层滑动窗口: 跳过（指纹引擎未就绪）"
            Log.w(TAG, fpMsg)
            writeFingerprintLog(context, fpMsg)
            return listOf(VoiceSegment().apply {
                this.start = 0; this.end = durationMs; this.hasVoice = true; this.label = "干货"; this.isSimulated = true
            })
        }

        // 窗口参数：15秒窗口，5秒步长
        val WINDOW_MS = 15000L
        val STEP_MS = 5000L

        // v3.1.131: 预解析正式库指纹，去重后直接使用（移除哈希前缀索引——哈希前缀因指纹字符串
        // 格式差异频繁不命中，导致回退到全量库，实际效果等同于直接全量对比，且增加复杂度）。
        // v3.1.129: 增加指纹ID字段，用于分组映射和last_matched_at更新
        // v3.1.132: parsed改为IntArray——原始int[]直接内存访问，消除List<Int>装箱开销
        // v3.2.24-fix: ParsedFpEntry增加isAuto/note，匹配日志可区分自动晋升指纹与金标准指纹，
        // 用于诊断"晋升后从不匹配"是否仍存在。
        data class ParsedFpEntry(
            val id: Long,
            val parsed: IntArray,
            val originalFp: String,
            val isAuto: Boolean = false,
            val note: String = ""
        )
        val parsedLibrary = formalLibrary.map { fp ->
            val parsed = ChromaprintExtractor.parseFingerprint(fp.fingerprint)
            // v3.1.132: List<Int> → IntArray，消除装箱开销
            val parsedArray = if (parsed is ArrayList<Int>) {
                IntArray(parsed.size) { parsed[it] }
            } else {
                parsed.toIntArray()
            }
            ParsedFpEntry(fp.id, parsedArray, fp.fingerprint, isAuto = !fp.isGoldStandard, note = fp.note)
        }
        // 指纹去重：取指纹的前5个整数作为快速去重标识
        // v3.2.3-fix: 建立去重key→所有指纹ID的映射，匹配时更新所有同key指纹的last_matched_at
        val dedupedLibrary = mutableListOf<ParsedFpEntry>()
        val seenFpKeys = mutableSetOf<String>()
        val dedupKeyToIds = mutableMapOf<String, MutableList<Long>>() // v3.2.3-fix: 去重key→所有指纹ID列表
        for (entry in parsedLibrary) {
            if (entry.parsed.isEmpty()) continue
            // v3.1.251-fix(项1)：去重key由"指纹前5整数"改为"整个指纹字符串"，仅淘汰内容完全一致的真重复。
            // 原方案：同一电台的台标/片头往往前5帧相同，导致自动晋升指纹被误判为重复而整条剔除、
            // 从不参与匹配（用户反馈：晋升前3次命中、晋升后长期无匹配）。
            val dedupKey = entry.originalFp
            // 记录所有指纹ID（无论是否被去重淘汰）
            dedupKeyToIds.getOrPut(dedupKey) { mutableListOf() }.add(entry.id)
            if (dedupKey in seenFpKeys) continue
            seenFpKeys.add(dedupKey)
            dedupedLibrary.add(entry)
        }
        val dedupCount = parsedLibrary.size - dedupedLibrary.size

        // v3.1.129: 构建指纹ID到分组的映射，同一分组只保留代表指纹参与对比
        // 从groupMembers构建fingerprintId → isRepresentative的映射
        val fpGroupMap = mutableMapOf<Long, Boolean>() // fingerprintId → isRepresentative
        if (fingerprintGroups.isNotEmpty() && groupMembers.isNotEmpty()) {
            for (member in groupMembers) {
                fpGroupMap[member.fingerprintId] = member.isRepresentative
            }
        }
        // v3.1.140-fix: 记录指纹分组统计信息，用于诊断分组是否起作用
        val totalFpInGroups = fpGroupMap.size
        val representativeCount = fpGroupMap.count { it.value }
        val nonRepresentativeCount = totalFpInGroups - representativeCount
        val fpGroupMsg = "指纹分组: ${fingerprintGroups.size}个分组, ${totalFpInGroups}条指纹映射(代表${representativeCount}条/非代表${nonRepresentativeCount}条), 正式库${dedupedLibrary.size}条"
        Log.i(TAG, fpGroupMsg)
        writeFingerprintLog(context, fpGroupMsg)

        // v3.2.71: 第一层指纹命中记录——生成水段时把命中素材去重key挂到对应分段，
        // 片段列表显示"去重key=xxx 点击复制"，拿key到指纹管理搜索试听
        data class Layer1Hit(val key: String, val sim: Int, val start: Long, val end: Long)
        val hitRecords = mutableListOf<Layer1Hit>()
        val matchedRanges = mutableListOf<Pair<Long, Long>>()
        val hitDetails = mutableListOf<String>()
        var totalWindows = 0
        var matchedWindows = 0
        // v3.2.24-fix: 统计窗口循环中自动晋升指纹命中数，汇总验证"晋升后是否匹配"
        var windowAutoMatchedCount = 0
        var lastReportedPct = -1

        // v3.1.131: 改用全量指纹一次提取+指纹级滑动窗口替代每窗口PCM提取+JNI调用。
        // 原方案(v3.1.128~v3.1.130): 每5秒提取一次15秒窗口的指纹（1080次JNI调用），
        // 每次JNI处理15秒PCM=480KB，1080次×50ms=54秒JNI耗时，加上copyOfRange内存分配GC压力。
        // 新方案: 一次提取完整PCM指纹（1次JNI调用），然后对指纹数组做滑动窗口切片。
        // 指纹数组是List<Int>，subList是O(1)视图操作，无内存分配，无GC压力。
        // 90分钟节目约54000帧指纹，1080个窗口，对比逻辑不变，JNI从1080次降至1次。
        // v3.1.132: 完整指纹和窗口都转为IntArray，使用compareFingerprintArraysFast消除装箱开销。
        // 原版List<Int>比较: 137,856次比较×22,500次迭代=31亿次装箱访问→49分钟。
        // IntArray版: 直接int[]内存访问，每次比较5~10微秒，总计约1~2秒。
        // v3.1.133: 增加关键节点计时日志，用于诊断速度瓶颈。
        val t0 = System.currentTimeMillis()
        val fullFingerprint = ChromaprintExtractor.extractFingerprintFromFile(pcmFile)
        if (fullFingerprint.isNullOrBlank()) {
            val fpMsg = "第一层滑动窗口: 提取完整PCM指纹失败，跳过"
            Log.w(TAG, fpMsg)
            writeFingerprintLog(context, fpMsg)
            return listOf(VoiceSegment().apply {
                this.start = 0; this.end = durationMs; this.hasVoice = true; this.label = "干货"; this.isSimulated = true
            })
        }
        val parsedFull = ChromaprintExtractor.parseFingerprint(fullFingerprint)
        if (parsedFull.size < 50) {
            val fpMsg = "第一层滑动窗口: 完整指纹帧数过少(${parsedFull.size})，跳过"
            Log.w(TAG, fpMsg)
            writeFingerprintLog(context, fpMsg)
            return listOf(VoiceSegment().apply {
                this.start = 0; this.end = durationMs; this.hasVoice = true; this.label = "干货"; this.isSimulated = true
            })
        }
        // v3.1.132: 转IntArray，消除装箱开销
        val fullArray = if (parsedFull is ArrayList<Int>) {
            IntArray(parsedFull.size) { parsedFull[it] }
        } else {
            parsedFull.toIntArray()
        }
        val t1 = System.currentTimeMillis()
        val extractTime = t1 - t0
        val fpMsgTime = "第一层滑动窗口: PCM指纹提取耗时${formatDuration(extractTime)}，帧数=${fullArray.size}，正式库=${parsedLibrary.size}条，去重后=${dedupedLibrary.size}条"
        Log.i(TAG, fpMsgTime)
        writeFingerprintLog(context, fpMsgTime)

        // v3.2.111: 时间基准——固定帧周期 123.82ms + 逐文件实测 HEAD 校正。
        // 旧实现 msPerFrame=durationMs/frames 把"文件时长误差/尾部缺失"摊进帧周期，帧位置越漂越远；
        // HEAD（文件时间 − 播放器时间）是逐文件量（实测过 +0.05s、+0.0794s），必须每个文件实测，
        // 禁止沿用任何固定常数（历史上错用过固定 2.66 秒）。
        val msPerFrame = ProgramBoundaryDetector.CHROMAPRINT_FRAME_MS
        // v3.2.112: HEAD 改用"容器音轨跨度对比"口径（v3.2.111 的时长差口径测不出文件头提前量），
        // 并把日志传 context 落盘，不再只进 logcat。
        val headInfo = ProgramBoundaryDetector.measureHead(
            context,
            pcmFile,
            durationMs,
            File(pcmFile.parentFile, pcmFile.nameWithoutExtension + ".info"),
            AudioSegmentAnalyzer.getCachedAudioFile(context, episodeId, null)
        )
        lastHeadOffsetMs = headInfo.headMs
        fun framesToPlayerMs(frames: Int): Long =
            ProgramBoundaryDetector.frameToPlayerMs(frames, headInfo).coerceIn(0L, durationMs)
        // 窗口帧数：15秒窗口
        val windowFrames = (WINDOW_MS / msPerFrame).toInt().coerceAtLeast(50)
        // 步进帧数：5秒步长
        val stepFrames = (STEP_MS / msPerFrame).toInt().coerceAtLeast(10)
        val maxOffset = fullArray.size - windowFrames
        writeFingerprintLog(
            context,
            "第一层滑动窗口: 时间基准 固定帧周期=${msPerFrame}ms, 实测HEAD=${headInfo.headMs}ms(${headInfo.method}), " +
                "帧数=${fullArray.size}, 文件时长=${headInfo.pcmDurationMs}ms, 播放器时长=${headInfo.playerDurationMs}ms, " +
                "窗口=${windowFrames}帧(${WINDOW_MS}ms), 步长=${stepFrames}帧(${STEP_MS}ms) for episode=$episodeId"
        )

        // ========== 长指纹全局对齐预扫（v3.2.10-fix） ==========
        // 根因：自动晋升指纹多为长指纹（观察池最低15秒）。晋升前观察池用"整段vs整段+1帧粒度全滑动"(
        // compareFingerprints, 阈值0.82)命中85%后晋升；晋升后原"宽松预筛+整段复核"的复核步长为
        // stepFrames(≈5秒/40~50帧)粗采样，而音频对齐位置是任意的，粗采样无法帧级对齐，
        // rawSimilarity被帧偏移拉到0.82以下 → 自动晋升指纹晋升后长时间从不匹配。
        // 修复：窗口循环外对每个长指纹候选在整段上做一次"粗扫(step=4帧)→精扫(±4帧,1帧粒度)"对齐，
        // 命中 AUTO_FP_RECONFIRM_THRESHOLD(0.82)（与观察池判定口径一致）即把指纹覆盖区间直接标记为匹配。
        // 窗口循环不再处理长指纹（预扫已1帧粒度完整覆盖），避免逐窗口重复整段复核的性能爆炸。
        var longFpMatchedCount = 0
        val longFpCandidates = dedupedLibrary.filter { it.parsed.size > windowFrames }
        // v3.2.24-fix: 统计自动晋升指纹在预扫中的命中数，每期节目汇总输出，直接验证"晋升后是否匹配"
        val longFpAutoCandidateCount = longFpCandidates.count { it.isAuto }
        var longFpAutoMatchedCount = 0
        if (longFpCandidates.isNotEmpty()) {
            val tLongStart = System.currentTimeMillis()
            val longFpDetail = StringBuilder()
            try {
                for (entry in longFpCandidates) {
                    val tl = entry.parsed.size
                    if (tl <= 0 || tl > fullArray.size) continue
                    val maxStart = fullArray.size - tl
                    var bestRawSim = 0f
                    var bestP = -1
                    // v3.2.23-fix: 粗扫阶段记录"全局最高raw位置"（无论是否达到0.58门槛）。
                    // 根因：自动晋升指纹晋升时直接复制观察池整段指纹，含大量边界污染帧（片头/片尾台呼、
                    // 音效、静音，占比可达r≈0.6~0.7）。全长等长raw被稀释后可能低于粗扫门槛0.58，
                    // 粗扫永不达标 → bestP恒为-1 → 多尺度中段裁剪探测（v3.2.11，唯一为污染指纹设计的
                    // 恢复手段）因"bestP>=0"前置条件永不触发 → 晋升后长时间从不匹配（用户反馈）。
                    // 修复：粗扫未达标时，用全局最高raw位置兜底作为裁剪探测中心，恢复中段核心命中。
                    var bestAnySim = 0f
                    var bestAnyP = -1
                    var p = 0
                    // 粗扫：step=4帧，无分配等长raw比较
                    while (p <= maxStart) {
                        val cs = ChromaprintExtractor.compareSliceRaw(fullArray, p, tl, entry.parsed)
                        if (cs > bestAnySim) { bestAnySim = cs; bestAnyP = p }
                        if (cs >= LONG_FP_ALIGN_COARSE_THRESHOLD) {
                            // 精扫：±4帧内1帧粒度，取最大raw
                            val fineLo = if (p - LONG_FP_ALIGN_FINE_RADIUS > 0) p - LONG_FP_ALIGN_FINE_RADIUS else 0
                            val fineHi = if (p + LONG_FP_ALIGN_FINE_RADIUS < maxStart) p + LONG_FP_ALIGN_FINE_RADIUS else maxStart
                            for (fp in fineLo..fineHi) {
                                val s = ChromaprintExtractor.compareSliceRaw(fullArray, fp, tl, entry.parsed)
                                if (s > bestRawSim) { bestRawSim = s; bestP = fp }
                            }
                        }
                        p += LONG_FP_ALIGN_COARSE_STEP
                    }
                    // v3.2.23-fix: 全长等长从未达标（污染指纹）时，用粗扫全局最高位置兜底，
                    // 使下方的中段裁剪探测能够执行（裁剪后仅对比核心中段，可恢复0.82+命中）。
                    if (bestP < 0 && bestAnyP >= 0) {
                        bestP = bestAnyP
                        bestRawSim = bestAnySim
                    }

                    // v3.2.11-fix: 多尺度中段裁剪探测。
                    // 全长等长对比未达阈值时，晋升指纹首尾的边界污染帧（片头/片尾台呼、音效、静音，
                    // 占比可达 r≈0.6~0.7）把整段 raw 稀释到 0.82 以下；裁剪掉首尾后仅对比中段核心，
                    // 在"全长最佳对齐位置 + 裁剪起始偏移"附近精扫即可恢复命中（决定性实验实测可恢复
                    // 0.88~0.93，与观察池命中口径 0.82~0.86 区间一致）。正常路径零额外分配。
                    var hitStartP = -1
                    var matched = false
                    // v3.2.24-fix: 记录命中方式（全长对齐/中段裁剪探测），用于诊断自动晋升指纹恢复情况
                    var hitVia = ""
                    if (bestP >= 0 && bestRawSim >= AUTO_FP_RECONFIRM_THRESHOLD) {
                        matched = true
                        hitStartP = bestP
                        hitVia = "全长对齐"
                    } else if (bestP >= 0 && tl > 16) {
                        for (scale in CROP_PROBE_SCALES) {
                            val cropLen = (tl * scale).toInt()
                            if (cropLen < 8) continue
                            val cropStart = (tl - cropLen) / 2
                            val cropTarget = IntArray(cropLen)
                            System.arraycopy(entry.parsed, cropStart, cropTarget, 0, cropLen)
                            // 中段在流中的对齐位置 ≈ 全长最佳位置 + 裁剪起始帧偏移（同一全局对齐）
                            val probeCenter = bestP + cropStart
                            val probeLo = maxOf(0, probeCenter - CROP_PROBE_FINE_RADIUS)
                            val probeHi = minOf(fullArray.size - cropLen, probeCenter + CROP_PROBE_FINE_RADIUS)
                            var cropBestSim = 0f
                            var cropBestPos = -1
                            for (fp in probeLo..probeHi) {
                                val s = ChromaprintExtractor.compareSliceRaw(fullArray, fp, cropLen, cropTarget)
                                if (s > cropBestSim) { cropBestSim = s; cropBestPos = fp }
                            }
                            if (cropBestSim >= AUTO_FP_RECONFIRM_THRESHOLD) {
                                bestRawSim = cropBestSim
                                // 由中段对齐位置反推整条指纹在流中的起点（覆盖区间仍按整条指纹计时）
                                hitStartP = (cropBestPos - cropStart).coerceAtLeast(0)
                                matched = true
                                hitVia = "中段裁剪(${"%.0f".format(scale*100)}%)"
                                break
                            }
                        }
                    }
                    if (matched) {
                        // v3.2.111: 帧位置 → 播放器时间（固定帧周期 + 实测 HEAD 校正）
                        val startMs = framesToPlayerMs(hitStartP)
                        val endMs = framesToPlayerMs(hitStartP + tl)
                        matchedRanges.add(startMs to endMs)
                        // v3.2.71: 记录命中素材去重key+相似度，生成水段时挂载
                        hitRecords.add(Layer1Hit(entry.originalFp, (bestRawSim * 100).toInt(), startMs, endMs))
                        longFpMatchedCount++
                        if (entry.isAuto) longFpAutoMatchedCount++
                        // v3.2.24-fix: ID级命中日志——区分自动晋升/金标准指纹与命中方式，
                        // 直接回答"晋升后是否匹配"（此前仅打印区间+相似度，无法定位到指纹）。
                        // v3.2.70: 补写去重key(整指纹字符串)+mm:ss时间轴——拿到去重key后可到
                        // 指纹管理按去重key搜索定位该素材试听；搜日志中"1:58"即可看到命中。
                        val fpHitMsg = "长指纹预扫命中: 指纹#${entry.id}(${if (entry.isAuto) "自动晋升" else "金标准"}${if (entry.note.isNotEmpty()) "/${entry.note}" else ""}), 去重key=${entry.originalFp}, 方式=${hitVia}, 长度=${tl}帧, 相似度=${"%.2f".format(bestRawSim)}, 区间=${fmtLogMmSs(startMs)}-${fmtLogMmSs(endMs)}(${startMs/1000}-${endMs/1000}s) for episode=$episodeId"
                        Log.i(TAG, fpHitMsg)
                        writeFingerprintLog(context, fpHitMsg)
                        // 更新该指纹（及同去重key指纹）的last_matched_at，与窗口循环批量更新口径一致
                        // v3.2.34: 传入命中区间时长作为节约时间（该区间不再走第二层YAMNet/第三层召回）
                        if (dbHelper != null) {
                            try {
                                val allIds = dedupKeyToIds[entry.originalFp]
                                if (allIds != null && allIds.isNotEmpty()) {
                                    val savedMs = endMs - startMs
                                    if (allIds.size == 1) dbHelper.updateFingerprintLastMatched(allIds[0], savedMs)
                                    else dbHelper.batchUpdateFingerprintLastMatched(allIds, savedMs)
                                }
                            } catch (_: Exception) {}
                        }
                        if (longFpMatchedCount <= 5 || longFpMatchedCount % 5 == 0) {
                            longFpDetail.append("${startMs/1000}-${endMs/1000}s(${"%.0f".format(bestRawSim*100)}%) ")
                        }
                    }
                }
                val fpMsgLong = "第一层滑动窗口: 长指纹全局对齐预扫完成，长指纹候选${longFpCandidates.size}条，匹配${longFpMatchedCount}条（其中自动晋升${longFpAutoMatchedCount}/${longFpAutoCandidateCount}条），耗时${System.currentTimeMillis() - tLongStart}ms [${longFpDetail}]"
                Log.i(TAG, fpMsgLong)
                writeFingerprintLog(context, fpMsgLong)
            } catch (e: Throwable) {
                val fpMsgLongErr = "第一层滑动窗口: 长指纹全局对齐预扫异常: ${e.javaClass.name}: ${e.message}"
                Log.w(TAG, fpMsgLongErr)
                writeFingerprintLog(context, fpMsgLongErr)
            }
        }

        var framePos = 0
        // v3.1.59: 外层循环用try-catch捕获Throwable，防止单次窗口异常导致整个分段崩溃
        try {
        while (framePos <= maxOffset) {
            totalWindows++

            // v3.1.32: 响应取消信号，及时停止滑动窗口处理
            val threadInterrupted = Thread.interrupted()
            val flagCancelled = AudioSegmentAnalyzer.isAnalysisCancelled()
            if (threadInterrupted || flagCancelled) {
                val cancelSource = when {
                    threadInterrupted && flagCancelled -> "thread.interrupt+analysisCancelled"
                    threadInterrupted -> "thread.interrupt"
                    else -> "analysisCancelled flag"
                }
                val fpMsgCancel = "第一层滑动窗口: 取消处理(cancelSource=$cancelSource)，帧位置$framePos for episode=$episodeId"
                Log.i(TAG, fpMsgCancel)
                writeFingerprintLog(context, fpMsgCancel)
                break
            }

            // 进度回调
            val pct = ((framePos * 1000L) / (maxOffset + 1)).toInt().coerceIn(0, 1000)
            if (pct / 50 != lastReportedPct / 50) {
                lastReportedPct = pct
                progressCallback?.invoke(pct, System.currentTimeMillis() - 0, 0)
            }

            try {
                // v3.1.132: 从IntArray切片（copyOfRange分配int[150]=600字节，可忽略）
                val windowArray = fullArray.copyOfRange(framePos, framePos + windowFrames)

                // v3.1.131: 移除哈希前缀索引——哈希前缀因指纹字符串格式差异频繁不命中，
                // 导致回退到全量库，实际效果等同于直接全量对比。直接使用去重库。
                val candidates = dedupedLibrary

                var matched = false
                var bestSim = 0f
                var matchedFpId: Long? = null
                var matchedDedupKey: String? = null // v3.1.251: 匹配到的去重key(整指纹)，用于批量更新last_matched_at
                for (entry in candidates) {
                    if (entry.parsed.isEmpty()) continue
                    // v3.2.10-fix: 长指纹已在窗口循环外的"长指纹全局对齐预扫"中做1帧粒度整段对齐并标记区间，
                    // 这里直接跳过（原"宽松预筛+整段复核"用 stepFrames(≈5秒)粗采样无法帧级对齐，
                    // 是自动晋升指纹晋升后从不匹配的根因）。
                    if (entry.parsed.size > windowFrames) continue
                    // v3.1.129: 如果该指纹有分组且不是代表指纹，跳过对比
                    val isRepresentative = fpGroupMap[entry.id] ?: true // 默认true（无分组时参与对比）
                    if (!isRepresentative) continue
                    // v3.1.132: 使用IntArray版快速比较，消除装箱开销
                    val sim = ChromaprintExtractor.compareFingerprintArraysFast(windowArray, entry.parsed)
                    if (sim > bestSim) { bestSim = sim; matchedFpId = entry.id }
                    if (sim >= LAYER1_FAST_SCREEN_THRESHOLD) {
                        matched = true
                        matchedFpId = entry.id
                        matchedDedupKey = entry.originalFp
                        break
                    }
                }

                if (matched) {
                    // v3.1.252-fix: 窗口命中后，对命中指纹做窗口内帧级精确对齐，把水货区间
                    // 从"整个15秒窗口"收敛到"指纹实际覆盖的精确区间"。
                    // 根因（用户反馈：35:04~42:34 指纹水段吞掉边缘10秒独特讲话）：
                    // 窗口命中即把整个窗口标为"指纹水货"，窗口末端常越过指纹实际边界，
                    // 把窗口内的独特讲话一并连坐为水货；且第2层对"指纹水货"段不再回切。
                    // 修复：命中后在该窗口内以1帧粒度对命中指纹做滑动对齐，取最高相似度的
                    // 起点，把水货区间收敛到该指纹真实覆盖范围（最多扩展HIT_ALIGN_SLACK_MS
                    // 吸收对齐抖动），使边缘独特讲话落入"待处理"区，交由第2层VAD正确回切。
                    var hitStartMs = framesToPlayerMs(framePos)
                    var hitEndMs = framesToPlayerMs(framePos + windowFrames)
                    val hitFp = candidates.firstOrNull { it.id == matchedFpId }
                    if (hitFp != null && hitFp.parsed.size in 8..windowFrames) {
                        val tl = hitFp.parsed.size
                        val windowLo = framePos
                        val windowHi = (framePos + windowFrames) - tl
                        var bestAlignedSim = bestSim
                        var bestAlignedPos = windowLo
                        if (windowHi >= windowLo) {
                            for (p in windowLo..windowHi) {
                                val s = ChromaprintExtractor.compareSliceRaw(fullArray, p, tl, hitFp.parsed)
                                if (s > bestAlignedSim) { bestAlignedSim = s; bestAlignedPos = p }
                            }
                        }
                        val slackFrames = (HIT_ALIGN_SLACK_MS / msPerFrame).toInt().coerceAtLeast(0)
                        val trimStart = (bestAlignedPos - slackFrames).coerceAtLeast(framePos)
                        val trimEnd = (bestAlignedPos + tl + slackFrames).coerceAtMost(framePos + windowFrames)
                        hitStartMs = framesToPlayerMs(trimStart)
                        hitEndMs = framesToPlayerMs(trimEnd)
                    }
                    val startMs = hitStartMs
                    val endMs = hitEndMs
                    matchedRanges.add(startMs to endMs)
                    // v3.2.71: 记录命中素材去重key+相似度，生成水段时挂载
                    hitRecords.add(Layer1Hit(matchedDedupKey ?: "", (bestSim * 100).toInt(), startMs, endMs))
                    matchedWindows++
                    if (matchedWindows <= 20 || matchedWindows % 10 == 0) {
                        hitDetails.add("${startMs/1000}秒(相似度:${"%.0f".format(bestSim*100)}%)")
                    }
                    // v3.2.24-fix: ID级命中日志——窗口循环命中时区分自动晋升/金标准指纹，
                    // 与长指纹预扫日志共同覆盖所有匹配路径。
                    // v3.2.70: 补写去重key+mm:ss时间轴——日志搜"1:58"可见命中素材的去重key，
                    // 拿去重key到指纹管理搜索定位试听。
                    val winHitFp = candidates.firstOrNull { it.id == matchedFpId }
                    if (winHitFp != null) {
                        if (winHitFp.isAuto) windowAutoMatchedCount++
                        val fpHitMsg = "窗口匹配: 指纹#${winHitFp.id}(${if (winHitFp.isAuto) "自动晋升" else "金标准"}${if (winHitFp.note.isNotEmpty()) "/${winHitFp.note}" else ""}), 去重key=${winHitFp.originalFp}, 长度=${winHitFp.parsed.size}帧, 相似度=${"%.2f".format(bestSim)}, 区间=${fmtLogMmSs(startMs)}-${fmtLogMmSs(endMs)}(${startMs/1000}-${endMs/1000}s) for episode=$episodeId"
                        Log.i(TAG, fpHitMsg)
                        writeFingerprintLog(context, fpHitMsg)
                    }
                    // v3.2.3-fix: 批量更新所有同去重key指纹的last_matched_at（包括被去重淘汰的自动指纹）
                    // v3.2.7: 添加日志跟踪自动指纹的last_matched_at更新情况
                    if (dbHelper != null) {
                        try {
                            val allMatchedIds = if (matchedDedupKey != null) {
                                dedupKeyToIds[matchedDedupKey] // 所有同key指纹ID
                            } else if (matchedFpId != null && matchedFpId!! > 0) {
                                listOf(matchedFpId!!) // 兜底：只更新单个指纹
                            } else {
                                null
                            }
                            if (allMatchedIds != null && allMatchedIds.isNotEmpty()) {
                                // v3.2.34: 节约时间 = 命中窗口区间时长（不再走第二层YAMNet/第三层召回）
                                val savedMs = endMs - startMs
                                if (allMatchedIds.size == 1) {
                                    dbHelper.updateFingerprintLastMatched(allMatchedIds[0], savedMs)
                                } else {
                                    dbHelper.batchUpdateFingerprintLastMatched(allMatchedIds, savedMs)
                                    // v3.2.7: 日志跟踪同去重key的多条指纹（含自动指纹）匹配更新
                                    if (allMatchedIds.size > 1) {
                                        Log.d(TAG, "第一层滑动窗口: 1次命中更新${allMatchedIds.size}条指纹的last_matched_at（含被去重淘汰的自动指纹）, 窗口区间=${startMs/1000}s-${endMs/1000}s")
                                    }
                                }
                            }
                        } catch (_: Exception) {}
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "第一层滑动窗口: 帧位置${framePos}异常: ${e.message}")
            }
            framePos += stepFrames
        }
        } catch (e: Throwable) {
            val fpMsg = "第一层滑动窗口: 循环异常中止: ${e.javaClass.name}: ${e.message}"
            Log.w(TAG, fpMsg)
            writeFingerprintLog(context, fpMsg)
        }

        val t2 = System.currentTimeMillis()
        val loopTime = t2 - t0
        val fpMsgLoop = "第一层滑动窗口: 循环完成，总耗时${formatDuration(loopTime)}，窗口数=${totalWindows}，匹配=${matchedWindows}/${totalWindows}（另长指纹预扫匹配${longFpMatchedCount}段），正式库=${dedupedLibrary.size}条"
        Log.i(TAG, fpMsgLoop)
        writeFingerprintLog(context, fpMsgLoop)
        // v3.2.24-fix: 自动指纹匹配汇总（窗口循环+长指纹预扫），验证晋升后自动指纹是否恢复匹配
        // v3.2.32-fix: 文案说明"窗口循环命中 0 条"是设计使然——自动晋升指纹均为长指纹
        // （观察池最低15秒>15秒窗口），窗口循环按设计跳过（v3.2.10-fix），由预扫1帧粒度全覆盖。
        // 避免用户误读为"晋升后从不匹配"。
        val fpMsgAuto = "自动指纹匹配汇总: 长指纹预扫 ${longFpAutoMatchedCount}/${longFpAutoCandidateCount} 条命中，窗口循环命中 ${windowAutoMatchedCount} 条（长指纹均由预扫覆盖，0为正常），合计命中 ${longFpAutoMatchedCount + windowAutoMatchedCount} 条自动晋升指纹 for episode=$episodeId"
        Log.i(TAG, fpMsgAuto)
        writeFingerprintLog(context, fpMsgAuto)

        // 合并重叠/相邻的匹配范围
        matchedRanges.sortBy { it.first }
        val mergedRanges = mutableListOf<Pair<Long, Long>>()
        for (range in matchedRanges) {
            val last = mergedRanges.lastOrNull()
            if (last != null && range.first <= last.second + STEP_MS) {
                mergedRanges[mergedRanges.size - 1] = last.first to maxOf(last.second, range.second)
            } else {
                mergedRanges.add(range)
            }
        }

        // v3.2.111: 禁用"最佳指纹切换"当边界——两段水区之间的小间隙若在同一偏移上前窗↔后窗
        // 交叉互测仍 ≥0.85，说明是同一素材仍在延续（fid 变化只代表哪份拷贝略好），必须判为连续、合并，
        // 不得在间隙处切出新边界。间隙过大（>FP_SWITCH_MAX_GAP_MS）不做互测，仍保留为待处理区。
        val FP_SWITCH_MAX_GAP_MS = 15_000L
        val mergedByContinuity = mutableListOf<Pair<Long, Long>>()
        for (range in mergedRanges) {
            val last = mergedByContinuity.lastOrNull()
            if (last != null && range.first - last.second in 0L..FP_SWITCH_MAX_GAP_MS) {
                val junction = (last.second + range.first) / 2
                val cross = ProgramBoundaryDetector.crossTestSameOffset(pcmFile, junction, 10_000L, headInfo.headMs)
                if (!cross.available) {
                    // v3.2.112: 测不出来 ≠ 相似度低。绝不再把失败写成"sim=0 保留为真实过渡"。
                    writeFingerprintLog(
                        context,
                        "指纹切换守卫: 间隙${last.second}~${range.first}ms 交叉互测不可用(${cross.failReason})，" +
                            "本次不作连续判定，保留为待处理区 for episode=$episodeId"
                    )
                } else if (cross.silenceArtifact) {
                    // v3.2.117: sim=1.000 但区域含静音/常量 → 静音假相似，不得据此合并两段
                    writeFingerprintLog(
                        context,
                        "指纹切换守卫: 间隙${last.second}~${range.first}ms 同偏移交叉互测sim=${"%.3f".format(cross.sim)} " +
                            "但区域含静音(${cross.artifactNote})，判为静音假相似，不作连续判定，保留为待处理区 for episode=$episodeId"
                    )
                } else if (cross.sim >= ProgramBoundaryDetector.CONTINUOUS_CROSS_SIM) {
                    mergedByContinuity[mergedByContinuity.size - 1] = last.first to maxOf(last.second, range.second)
                    writeFingerprintLog(
                        context,
                        "指纹切换守卫: 间隙${last.second}~${range.first}ms 同偏移交叉互测sim=${"%.3f".format(cross.sim)}≥${ProgramBoundaryDetector.CONTINUOUS_CROSS_SIM}，" +
                            "判为同一素材连续，合并两段（不以指纹切换当边界） for episode=$episodeId"
                    )
                    continue
                } else {
                    writeFingerprintLog(
                        context,
                        "指纹切换守卫: 间隙${last.second}~${range.first}ms 同偏移交叉互测sim=${"%.3f".format(cross.sim)}<${ProgramBoundaryDetector.CONTINUOUS_CROSS_SIM}，保留为真实过渡 for episode=$episodeId"
                    )
                }
            }
            mergedByContinuity.add(range)
        }
        mergedRanges.clear()
        mergedRanges.addAll(mergedByContinuity)

        // v3.2.18-fix: 保存第一层指纹水货区间供抢救线抑制与最终片头强制切出使用
        lastLayer1WaterRanges = mergedRanges.map { it.first to it.second }

        // 生成全量分段列表（待处理+指纹水货交替）
        // v3.1.30: 第1层只负责指纹匹配，不管理hasVoice标签。
        // 待处理片段不需要默认属性（hasVoice保持默认false），由第2层VAD+YAMNet决定干湿。
        // 匹配部分标记为"指纹水货"(hasVoice=false)，第2层直接认可为水分。
        val segments = mutableListOf<VoiceSegment>()
        var currentPos = 0L
        for (waterRange in mergedRanges) {
            if (waterRange.first > currentPos) {
                segments.add(VoiceSegment().apply {
                    start = currentPos
                    end = waterRange.first
                    label = "待处理"
                    isSimulated = false
                })
            }
            // v3.2.71: 把第一层命中素材去重key挂到重叠的水段——取重叠命中中相似度最高的
            val bestHit = hitRecords.filter { it.key.isNotEmpty() && it.end > waterRange.first && it.start < waterRange.second }.maxByOrNull { it.sim }
            segments.add(VoiceSegment().apply {
                start = waterRange.first
                end = waterRange.second
                hasVoice = false
                label = "指纹水货"
                isSimulated = false
                if (bestHit != null) {
                    hitKey = bestHit.key
                    hitSim = bestHit.sim
                }
            })
            currentPos = waterRange.second
        }
        if (currentPos < durationMs) {
            segments.add(VoiceSegment().apply {
                start = currentPos
                end = durationMs
                label = "待处理"
                isSimulated = false
            })
        }

        val fpMsg = "第一层滑动窗口: 共${totalWindows}个窗口，匹配${matchedWindows}个（含长指纹预扫${longFpMatchedCount}段），${mergedRanges.size}个水货段，${segments.size}个片段，去重${dedupCount}个近似指纹 [${hitDetails.joinToString("; ")}]"
        Log.i(TAG, fpMsg)
        writeFingerprintLog(context, fpMsg)

        return segments
    }

    /**
     * v3.1.128: 计算PCM 16位样本的RMS能量值。
     * 16kHz单声道16bit小端PCM，每个样本2字节。
     * RMS越高表示窗口音量越大，越低表示越接近静音。
     */
    private fun computePcmRms(pcmBytes: ByteArray): Float {
        if (pcmBytes.size < 4) return 0f
        // v3.1.128: 采样——对完整15秒窗口(480000字节)计算RMS很耗时，
        // 只取前10%的样本估算能量，足够判断是否为静音
        val sampleStep = 10
        val sampleCount = pcmBytes.size / (2 * sampleStep)
        if (sampleCount <= 0) return 0f
        var sumSq = 0.0
        var samples = 0
        var byteIdx = 0
        while (byteIdx + 1 < pcmBytes.size) {
            val low = pcmBytes[byteIdx].toInt() and 0xFF
            val high = pcmBytes[byteIdx + 1].toInt() and 0xFF
            val sample = (low or (high shl 8)).toShort().toInt()
            sumSq += (sample * sample).toDouble()
            samples++
            byteIdx += 2 * sampleStep
        }
        return if (samples > 0) kotlin.math.sqrt(sumSq / samples).toFloat() else 0f
    }

    /**
     * v3.2.2: 第三层指纹漏判召回。
     * 仅处理第二层输出的干货片段，仅使用金标准指纹（人工录入）做查询。
     * 如果指纹命中：说明模型发生漏判，该片段实际是水分。
     * 将该片段与前后相邻的水分片段合并，生成一整块大的水分片段。
     */
    private fun applyFingerprintRecallLayer3(
        context: Context,
        episodeId: String,
        segments: List<VoiceSegment>,
        goldStandardFingerprints: List<AudioFingerprint>
    ): List<VoiceSegment> {
        if (segments.isEmpty() || goldStandardFingerprints.isEmpty()) return segments
        if (!ChromaprintExtractor.ensureLibraryLoaded(context)) {
            val fpMsg = "第三层指纹漏判召回: 跳过（指纹引擎未就绪）"
            Log.w(TAG, fpMsg)
            writeFingerprintLog(context, fpMsg)
            return segments
        }

        val appContext = context.applicationContext
        val result = segments.map { it.copy() }.toMutableList()
        var recallCount = 0
        val recallDetails = mutableListOf<String>()

        val fpMsgStart = "第三层指纹漏判召回: 金标准指纹库${goldStandardFingerprints.size}条，待审核干货${result.count { it.hasVoice }}段"
        Log.i(TAG, fpMsgStart)
        writeFingerprintLog(context, fpMsgStart)

        for (i in result.indices) {
            val seg = result[i]
            if (!seg.hasVoice) continue
            if (seg.end - seg.start < MIN_SEGMENT_MS_FOR_FINGERPRINT) continue

            var tempPcmFile: File? = null
            try {
                tempPcmFile = try {
                    PcmSegmentExtractor.extractSegmentPcm(appContext, episodeId, seg.start, seg.end)
                } catch (e: Throwable) {
                    Log.w(TAG, "第三层指纹漏判召回: 提取片段${seg.start/1000}秒PCM异常: ${e.message}")
                    null
                }
                if (tempPcmFile == null || !tempPcmFile.exists() || tempPcmFile.length() <= 0) continue

                val fingerprint = try {
                    ChromaprintExtractor.extractFingerprintFromFile(tempPcmFile)
                } catch (e: Throwable) {
                    Log.w(TAG, "第三层指纹漏判召回: 提取片段${seg.start/1000}秒指纹异常: ${e.message}")
                    null
                }
                if (fingerprint.isNullOrBlank()) continue

                var matched = false
                var matchedSimilarity = 0f
                var matchedGoldKey: String? = null // v3.2.70: 命中金标准素材的去重key(指纹字符串)
                for (goldFp in goldStandardFingerprints) {
                    val durationRatio = minOf(seg.end - seg.start, goldFp.durationMs).toFloat() /
                            maxOf(seg.end - seg.start, goldFp.durationMs).toFloat()
                    if (durationRatio < 0.4f) continue

                    val sim = ChromaprintExtractor.compareFingerprints(fingerprint, goldFp.fingerprint)
                    if (sim >= LAYER3_RECALL_THRESHOLD) {
                        matched = true
                        matchedSimilarity = sim
                        matchedGoldKey = goldFp.fingerprint // v3.2.70: 记录命中素材去重key供日志
                        break
                    }
                }

                if (matched) {
                    seg.hasVoice = false
                    seg.label = "水货(漏判召回)"
                    // v3.2.71: 召回段挂命中素材去重key与相似度（片段列表显示+复制）
                    seg.hitKey = matchedGoldKey
                    seg.hitSim = (matchedSimilarity * 100).toInt()
                    recallCount++
                    // v3.2.70: 召回记录带mm:ss时间轴(日志搜"1:58"直接定位)+命中素材去重key(指纹管理按此搜索试听)
                    recallDetails.add("${fmtLogMmSs(seg.start)}-${fmtLogMmSs(seg.end)}(${seg.start/1000}-${seg.end/1000}s,相似度:${"%.0f".format(matchedSimilarity*100)}%,去重key=${matchedGoldKey ?: "unknown"})")
                }
            } catch (e: Exception) {
                Log.w(TAG, "第三层指纹漏判召回: 片段${seg.start/1000}秒异常: ${e.message}")
            } finally {
                try { tempPcmFile?.delete() } catch (_: Exception) {}
            }
        }

        // 将被召回的片段与前后相邻的水分片段合并
        val merged = mergeAdjacentSegments(result)

        if (recallCount > 0) {
            val fpMsg = "第三层指纹漏判召回: 召回${recallCount}个漏判片段 [${recallDetails.joinToString("; ")}]，合并后共${merged.count{!it.hasVoice}}段水货"
            Log.i(TAG, fpMsg)
            writeFingerprintLog(context, fpMsg)
        } else {
            val fpMsg = "第三层指纹漏判召回: 无漏判，所有干货保持原分类"
            Log.i(TAG, fpMsg)
            writeFingerprintLog(context, fpMsg)
        }

        return merged
    }

    /**
     * v3.1.95: 第三层指纹漏判召回，带召回计数返回。
     * 与 applyFingerprintRecallLayer3 逻辑相同，但返回 Pair 包含实际召回数。
     * 解决原 recallCount 在函数内部无法传递到外层的问题。
     */
    private fun applyFingerprintRecallLayer3WithCount(
        context: Context,
        episodeId: String,
        segments: List<VoiceSegment>,
        goldStandardFingerprints: List<AudioFingerprint>
    ): Pair<List<VoiceSegment>, Int> {
        if (segments.isEmpty() || goldStandardFingerprints.isEmpty()) return Pair(segments, 0)
        if (!ChromaprintExtractor.ensureLibraryLoaded(context)) {
            val fpMsg = "第三层指纹漏判召回: 跳过（指纹引擎未就绪）"
            Log.w(TAG, fpMsg)
            writeFingerprintLog(context, fpMsg)
            return Pair(segments, 0)
        }

        val appContext = context.applicationContext
        val result = segments.map { it.copy() }.toMutableList()
        var recallCount = 0
        val recallDetails = mutableListOf<String>()

        val fpMsgStart = "第三层指纹漏判召回: 金标准指纹库${goldStandardFingerprints.size}条，待审核干货${result.count { it.hasVoice }}段"
        Log.i(TAG, fpMsgStart)
        writeFingerprintLog(context, fpMsgStart)

        for (i in result.indices) {
            val seg = result[i]
            if (!seg.hasVoice) continue
            if (seg.end - seg.start < MIN_SEGMENT_MS_FOR_FINGERPRINT) continue

            var tempPcmFile: File? = null
            try {
                tempPcmFile = try {
                    PcmSegmentExtractor.extractSegmentPcm(appContext, episodeId, seg.start, seg.end)
                } catch (e: Throwable) {
                    Log.w(TAG, "第三层指纹漏判召回: 提取片段${seg.start/1000}秒PCM异常: ${e.message}")
                    null
                }
                if (tempPcmFile == null || !tempPcmFile.exists() || tempPcmFile.length() <= 0) continue

                val fingerprint = try {
                    ChromaprintExtractor.extractFingerprintFromFile(tempPcmFile)
                } catch (e: Throwable) {
                    Log.w(TAG, "第三层指纹漏判召回: 提取片段${seg.start/1000}秒指纹异常: ${e.message}")
                    null
                }
                if (fingerprint.isNullOrBlank()) continue

                var matched = false
                var matchedSimilarity = 0f
                var matchedGoldKey: String? = null // v3.2.70: 命中金标准素材的去重key(指纹字符串)
                for (goldFp in goldStandardFingerprints) {
                    val durationRatio = minOf(seg.end - seg.start, goldFp.durationMs).toFloat() /
                            maxOf(seg.end - seg.start, goldFp.durationMs).toFloat()
                    if (durationRatio < 0.4f) continue

                    val sim = ChromaprintExtractor.compareFingerprints(fingerprint, goldFp.fingerprint)
                    if (sim >= LAYER3_RECALL_THRESHOLD) {
                        matched = true
                        matchedSimilarity = sim
                        matchedGoldKey = goldFp.fingerprint // v3.2.70: 记录命中素材去重key供日志
                        break
                    }
                }

                if (matched) {
                    seg.hasVoice = false
                    seg.label = "水货(漏判召回)"
                    // v3.2.71: 召回段挂命中素材去重key与相似度（片段列表显示+复制）
                    seg.hitKey = matchedGoldKey
                    seg.hitSim = (matchedSimilarity * 100).toInt()
                    recallCount++
                    // v3.2.70: 召回记录带mm:ss时间轴(日志搜"1:58"直接定位)+命中素材去重key(指纹管理按此搜索试听)
                    recallDetails.add("${fmtLogMmSs(seg.start)}-${fmtLogMmSs(seg.end)}(${seg.start/1000}-${seg.end/1000}s,相似度:${"%.0f".format(matchedSimilarity*100)}%,去重key=${matchedGoldKey ?: "unknown"})")
                }
            } catch (e: Exception) {
                Log.w(TAG, "第三层指纹漏判召回: 片段${seg.start/1000}秒异常: ${e.message}")
            } finally {
                try { tempPcmFile?.delete() } catch (_: Exception) {}
            }
        }

        val merged = mergeAdjacentSegments(result)

        if (recallCount > 0) {
            val fpMsg = "第三层指纹漏判召回: 召回${recallCount}个漏判片段 [${recallDetails.joinToString("; ")}]，合并后共${merged.count{!it.hasVoice}}段水货"
            Log.i(TAG, fpMsg)
            writeFingerprintLog(context, fpMsg)
        } else {
            val fpMsg = "第三层指纹漏判召回: 无漏判，所有干货保持原分类"
            Log.i(TAG, fpMsg)
            writeFingerprintLog(context, fpMsg)
        }

        return Pair(merged, recallCount)
    }

    /**
     * v3.2.2: 处理观察池候选入库。
     * 第三层合并得到的大水分片段，不直接加入正式指纹库，先进入观察池做重复出现验证。
     *
     * 前置过滤条件：
     * 1. 合并后片段时长：15秒～600秒
     * 2. 第三层指纹匹配相似度 ≥0.82
     * 3. 和正式库、观察池内已有指纹相似度大于0.82视为重复，不重复新增候选（v3.1.265-fix 原0.92）
     */
    private fun processObservationPoolForSegment(
        context: Context,
        episodeId: String,
        layer3MergedSegments: List<VoiceSegment>,
        layer2Segments: List<VoiceSegment>,
        goldStandardFingerprints: List<AudioFingerprint>
    ) {
        try {
            val dbHelper = RadioDatabaseHelper.getInstance(context)

            // 找出第三层新召回的片段（在layer2中是干货，在layer3中变成水货的片段）
            val recalledSegments = layer3MergedSegments.filter { !it.hasVoice }

            for (waterSeg in recalledSegments) {
                val durationMs = waterSeg.end - waterSeg.start

                // 前置过滤1: 时长 15秒～600秒
                if (durationMs < POOL_MIN_DURATION_MS || durationMs > POOL_MAX_DURATION_MS) {
                    Log.d(TAG, "观察池过滤: 片段${waterSeg.start/1000}s-${waterSeg.end/1000}s时长${durationMs/1000}s不在15~600s范围，丢弃")
                    continue
                }

                if (!ChromaprintExtractor.ensureLibraryLoaded(context)) continue
                var tempPcmFile: File? = null
                try {
                    tempPcmFile = PcmSegmentExtractor.extractSegmentPcm(
                        context.applicationContext, episodeId, waterSeg.start, waterSeg.end
                    )
                    if (tempPcmFile == null || !tempPcmFile.exists() || tempPcmFile.length() <= 0) continue

                    val fingerprint = ChromaprintExtractor.extractFingerprintFromFile(tempPcmFile)
                    if (fingerprint.isNullOrBlank()) continue

                    // 前置过滤2: 计算与金标准指纹的最大相似度
                    var maxSimilarity = 0f
                    for (goldFp in goldStandardFingerprints) {
                        val sim = ChromaprintExtractor.compareFingerprints(fingerprint, goldFp.fingerprint)
                        if (sim > maxSimilarity) maxSimilarity = sim
                    }
                    if (maxSimilarity < LAYER3_RECALL_THRESHOLD) {
                        Log.d(TAG, "观察池过滤: 片段${waterSeg.start/1000}s-${waterSeg.end/1000}s相似度${"%.2f".format(maxSimilarity)}<0.82，丢弃")
                        continue
                    }

                    // 前置过滤3: 重复判定与命中+1。
                    // v3.1.265-fix: 命中+1 阈值 0.82（跨节目重复 82~91% 也命中已有候选，不再各自新建候选）。
                    // v3.2.37-fix: 观察池判重(0.82)与正式库判重(0.92)拆开——
                    // 原 v3.1.265 把正式库判重也降到 0.82，与进池门禁(0.82)重合：任何达到进池门槛的
                    // 片段必然与金标准>0.82 被判重，观察池永不新增候选（用户反馈：很久没有新候选，
                    // 日志恒定 7 个候选、只有"重复但hash未匹配且无fallback匹配，跳过"）。
                    // 现在：与观察池候选>0.82 → 命中+1；与正式库>0.92（几乎相同）→ 已被覆盖跳过；其余入库。
                    val hash = fingerprintHash(fingerprint)
                    val existing = dbHelper.findObservationPoolCandidateByHash(hash)
                    var matchedCandidate: RadioDatabaseHelper.ObservationPoolCandidate? = existing
                    var poolSim = 0f
                    if (existing == null) {
                        // v3.1.134: hash不匹配时fallback到全量对比，因为指纹字符串前64字符可能不稳定
                        // 同一段音频在不同节目中的指纹提取可能有微小差异，导致hash不同。
                        try {
                            val allCandidates = dbHelper.getAllObservationPoolCandidates()
                            for (cand in allCandidates) {
                                val sim = ChromaprintExtractor.compareFingerprints(fingerprint, cand.fingerprint)
                                if (sim > POOL_HIT_THRESHOLD && sim > poolSim) {
                                    poolSim = sim
                                    matchedCandidate = cand
                                }
                            }
                        } catch (_: Exception) {}
                    }
                    if (matchedCandidate != null) {
                        dbHelper.incrementObservationPoolHit(
                            matchedCandidate.id, episodeId, POOL_PROMOTION_THRESHOLD_DEFAULT
                        )
                        val hitWay = if (existing != null) "" else "（hash fallback，相似度${"%.0f".format(poolSim*100)}%）"
                        val fpMsg = "观察池: 候选指纹#${matchedCandidate.id}跨节目命中$hitWay（节目ID=$episodeId），hit_count=${matchedCandidate.hitCount + 1}"
                        Log.i(TAG, fpMsg)
                        writeFingerprintLog(context, fpMsg)
                        continue
                    }
                    // 与正式库（金标准/自动晋升）几乎完全相同(>0.92)才视为已被覆盖，跳过
                    if (dbHelper.isDuplicateFingerprint(fingerprint, POOL_DUPLICATE_THRESHOLD)) {
                        val fpMsg = "观察池: 与正式库几乎相同(>0.92)，已被覆盖跳过（节目ID=$episodeId）"
                        Log.d(TAG, fpMsg)
                        writeFingerprintLog(context, fpMsg)
                        continue
                    }

                    // 全部条件满足，进入观察池
                    val now = System.currentTimeMillis()
                    val candidate = RadioDatabaseHelper.ObservationPoolCandidate(
                        fingerprintHash = hash,
                        fingerprint = fingerprint,
                        episodeId = episodeId,
                        durationMs = durationMs,
                        // v3.2.36: 保存原始起止时间，供候选列表展示、晋升时写入正式库
                        startMs = waterSeg.start,
                        endMs = waterSeg.end,
                        similarity = maxSimilarity,
                        hitCount = 1,
                        lastHitTime = now,
                        expiredAt = now + 30L * 24 * 60 * 60 * 1000,
                        createdAt = now,
                        updatedAt = now
                    )
                    val poolId = dbHelper.saveObservationPoolCandidate(candidate)
                    if (poolId > 0) {
                        dbHelper.cleanupExpiredObservationPool()
                        val fpMsg = "观察池: 新候选#${poolId}入库（${waterSeg.start/1000}s-${waterSeg.end/1000}s，相似度${"%.2f".format(maxSimilarity)}，节目ID=$episodeId）"
                        Log.i(TAG, fpMsg)
                        writeFingerprintLog(context, fpMsg)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "观察池处理异常: ${e.message}")
                } finally {
                    try { tempPcmFile?.delete() } catch (_: Exception) {}
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "processObservationPoolForSegment failed: ${e.message}")
        }
    }

    /**
     * v3.2.2: 生成指纹hash（取指纹字符串前N字符）。
     */
    private fun fingerprintHash(fingerprint: String): String {
        return fingerprint.take(FINGERPRINT_HASH_PREFIX_LEN)
    }

    /**
     * v3.1.30: 叠加第1层指纹水货段到VAD结果上。
     * VAD结果中与第1层"指纹水货"段重叠的片段，改为"指纹水货"分类。
     * 不重叠的片段保留VAD的原始分类。
     */
    /**
     * v3.1.30: 验证三层分段结果是否正常。
     * - 全部水分或全部干货均为异常
     * - 分段数过少（两小时节目应>20段）为异常
     * 仅记录异常日志，不允许回退其他方案。
     * @return 验证结果描述，null表示正常
     */
    private fun validateThreeLayerResult(
        segments: List<VoiceSegment>,
        durationMs: Long
    ): String? {
        if (segments.isEmpty()) {
            return "分段结果为空"
        }

        val waterCount = segments.count { !it.hasVoice && isWaterLabel(it.label) }
        val dryCount = segments.count { it.hasVoice }
        val failedCount = segments.count { it.label == "分类失败" }

        if (waterCount == 0 && dryCount == 0 && failedCount > 0) {
            return "全部${segments.size}个分段均为分类失败（0个干货，0个水分，${failedCount}个分类失败）"
        }
        if (waterCount == segments.size) {
            return "全部${segments.size}个分段均为水分（0个干货）"
        }
        if (dryCount == segments.size) {
            return "全部${segments.size}个分段均为干货（0个水分）"
        }
        // v3.1.158: 如果只有分类失败+水分，没有干货，也算异常
        if (dryCount == 0 && failedCount > 0) {
            return "全部${segments.size}个分段无干货（水${waterCount}/分类失败${failedCount}）"
        }

        // 两小时节目应有60~100个分段，小于20个为异常
        val durationMinutes = durationMs / 60000
        if (durationMinutes >= 60 && segments.size < 20) {
            return "分段数过少: ${segments.size}个分段（节目时长${durationMinutes}分钟，预期60~100段）"
        }

        return null
    }

    /**
     * v3.1.240-hard: 【运行时硬校验·铁律固化】在每次分段流程返回结果前强制执行。
     * 目的：让"用户反复强调的分段规则"成为编译进程序、每次运行必然执行的不变量，
     * 而不是依赖任何推理环节"记得"去遵守。任何新处理步骤加入后，只要跑了
     * generateJiuAiTingSegments，本校验都必然对最终结果逐条核对，除非不变量成立，
     * 否则会对 segments 就地自动修正；无法自动修正的违规才返回描述供上层记录。
     *
     * 固化铁律（不变量）：
     *  R1. 时间轴连续性：相邻段不得存在"未覆盖"的时间洞（首段start=0、末段end=duration、
     *      中间任意两段 start<=前段end+容差）。—— 消除"某段时间无分段"。
     *  R2. 无同类型碎段：不得存在"无缝相邻且同属干/同属水"的两个段（否则应合并成一段），
     *      且任何段不得短于最小碎段阈值(PCMS_RUN_MIN_MS≈1.5s)。—— 消除"连续干货段/2秒碎段"。
     *  R3. 长度上限：任一干段<=MAX_DRY_SEGMENT_LENGTH_MS、任一水段<=MAX_WATER_SEGMENT_LENGTH_MS，
     *      避免被意外合并成超长巨段。—— 与 merge 各环节的上限保持一致。
     *  R4. 标签合法：不得出现 label==null 或 label=="分类失败" 段（历史"分类失败"须被替换/归并）。
     *
     * 可自动修正项：R1 的洞用"静音"补段；R2 的相邻同类型段直接首尾合并、过碎段并入相邻同类型段。
     * 不可自动修正项（如实记录返回）：覆盖不了的R1起始/终止边界、超长段 R3。
     *
     * @return 无法自动修复的违规描述；全部满足并对结果完成了就地修正时返回 null
     */
    private fun enforceHardRules(
        segments: MutableList<VoiceSegment>,
        durationMs: Long,
        context: Context,
        pcmFile: File? = null
    ): String? {
        if (segments.isEmpty()) {
            return "硬校验: 分段结果为空"
        }
        segments.sortBy { it.start }
        val blockingIssues = mutableListOf<String>()
        var fixLog = StringBuilder()

        // ---------- R2: 消除同类型碎段（相邻同类型且首尾相接 → 合并；过短碎段 → 并入相邻同类型） ----------
        var mergeCount = mergeConsecutiveSameTypeSegments(segments)
        if (mergeCount > 0) {
            fixLog.append("R2合并${mergeCount}处相邻同类型连续段; ")
        }
        // 再消除"过短碎段"：时长 < PCMS_RUN_MIN_MS 的段，并入左右相邻的同类型段（优先）或任一相邻段
        val tinyWeedCount = weedTinyFragments(segments)
        if (tinyWeedCount > 0) {
            fixLog.append("R2剔除${tinyWeedCount}个过短碎段; ")
        }

        // ---------- R4: label 合法 ----------
        var relabelCount = 0
        for (seg in segments) {
            when {
                seg.label == "分类失败" -> {
                    maybeMergeFailedIntoNeighbor(segments, seg); relabelCount++
                }
                seg.label == null -> {
                    seg.label = if (seg.hasVoice) "干货" else "指纹水货"; relabelCount++
                }
            }
        }
        if (relabelCount > 0) {
            fixLog.append("R4修正${relabelCount}个非法标签; ")
        }

        // ---------- R5: 模拟标记归一（v3.2.91-fix，铁律0 R1 的显示层保障） ----------
        // 根因：UI/DB 读取统一执行 filter { !it.isSimulated }（EpisodesFragment/PlayerActivity 等 8 处），
        // 而三层分段的抢救线（水段内抢救讲话、VAD锚点抢救）与切歌线曾误用 isSimulated=true
        // 标记真实分析产出的段——这些段被显示层过滤后，前后段之间留下空洞，
        // 表现为"分段时间不连续"。最终结果里的段都是分析产出（含兜底段），一律归一为 false，
        // 否则铁律0 R1（时间轴连续）在显示层被破坏。
        var simNormalizeCount = 0
        for (seg in segments) {
            if (seg.isSimulated) {
                seg.isSimulated = false
                simNormalizeCount++
            }
        }
        if (simNormalizeCount > 0) {
            fixLog.append("R5归一${simNormalizeCount}个模拟标记段; ")
        }

        // ---------- R1: 时间轴连续性（塞入静音补洞；仅记录无法覆盖首尾边界） ----------
        val gapFillHard = fillSilenceGaps(segments, durationMs, context, pcmFile)
        if (gapFillHard > 0) {
            fixLog.append("R1补${gapFillHard}个时间洞; ")
        }

        // v3.2.47-fix 根因2: 补洞后再执行一轮 R2 合并。
        // 根因：fillSilenceGaps（v3.2.41 起）把"有内容的短洞"直接并入前段（curr.end=next.start），
        // 两个同类型段在上面第一次 R2 合并时还隔着小洞、不满足"无缝"条件被跳过；
        // 补洞后它们变成首尾相接，但第一次 R2 已执行完毕 → 产生"连续水货/歌曲不合并"残留
        // （日志实证：08-26-9 歌曲+歌曲 299990ms<5分钟本应合并、08-27-3 水货+水货 159456ms，
        //   当次硬校验 R2合并计数为 0 或远少于实际相邻数）。
        // 此处补洞后再归并一次，确保补洞产生的相邻同类型段不漏网。
        val mergeCountAfterGap = mergeConsecutiveSameTypeSegments(segments)
        if (mergeCountAfterGap > 0) {
            fixLog.append("R1后R2合并${mergeCountAfterGap}处相邻同类型连续段; ")
        }

        // ---------- R3: 长度上限校验（此条无法自动修复，如实上报） ----------
        for (seg in segments) {
            val len = seg.end - seg.start
            val dry = seg.hasVoice
            val cap = if (dry) MAX_DRY_SEGMENT_LENGTH_MS else MAX_WATER_SEGMENT_LENGTH_MS
            if (len > cap) {
                blockingIssues.add("段[${seg.start}~${seg.end}](${if (dry) "干" else "水"}${len}ms) 超过上限${cap}ms")
            }
        }

        // 首末边界未覆盖（首段start≠0 或 末段end≠duration）——填充算法无法自行扩展，上报
        if (segments.first().start > 0L) {
            blockingIssues.add("首段从${segments.first().start}ms开始，未从0ms覆盖")
        }
        if (segments.last().end < durationMs) {
            blockingIssues.add("末段到${segments.last().end}ms结束，未覆盖到${durationMs}ms")
        }

        if (fixLog.isNotEmpty()) {
            writeFingerprintLog(context, "硬校验: 自动修正——$fixLog")
            Log.i(TAG, "硬校验: 自动修正——$fixLog")
        }
        return blockingIssues.takeIf { it.isNotEmpty() }?.joinToString("; ")
    }

    /** v3.1.240-hard: 剔除时长 < PCMS_RUN_MIN_MS 的过短碎段，并入相邻段（优先并入同类型相邻段）。 */
    private fun weedTinyFragments(segments: MutableList<VoiceSegment>): Int {
        if (segments.size < 2) return 0
        var weeded = 0
        var i = 0
        while (i < segments.size) {
            val cur = segments[i]
            // v3.2.77-fix: 碎异型段夹在两个同类型段之间（干|碎水/静音|干、水|碎干|水）时，
            // 直接删除碎段并把左右同型两侧合并为一段——用户实测的"连续干货/连续水分
            // 分段不合并"多为这种形态。此前该场景走下方"吞并任一相邻"路径：碎段保留
            // 自身类型、吞掉一侧段时间，留下左右同型段被异型段隔开的并排残留。
            // 受各自长度上限约束（超限维持原状，由 R3 如实上报）。
            val minMs = if (cur.hasVoice) PCMS_RUN_MIN_MS else WATER_FRAGMENT_MERGE_MS
            if (cur.end - cur.start >= minMs) { i++; continue }
            // 找左右相邻段
            val left = if (i > 0) segments[i - 1] else null
            val right = if (i < segments.size - 1) segments[i + 1] else null
            if (left != null && right != null &&
                left.hasVoice == right.hasVoice && cur.hasVoice != left.hasVoice) {
                val newLen = right.end - left.start
                val cap = if (left.hasVoice) MAX_DRY_SEGMENT_LENGTH_MS else MAX_WATER_SEGMENT_LENGTH_MS
                if (newLen < cap) {
                    // 合并后保留占时更长一侧的标签（与 mergeConsecutiveSameTypeSegments 一致）
                    val keepLabel = if (right.end - right.start > left.end - left.start) right.label else left.label
                    segments[i - 1] = left.copy(end = right.end, label = keepLabel)
                    segments.removeAt(i + 1) // 删 right
                    segments.removeAt(i)     // 删 cur
                    weeded++
                    // i 不递增：重新检查合并段与后继的关系
                    continue
                }
            }
            // 优先并入同类型相邻段：取两侧同类型中更近/更长的其一
            val preferLeft = when {
                left != null && right != null && left.hasVoice == cur.hasVoice && right.hasVoice == cur.hasVoice ->
                    (cur.start - left.end) <= (right.start - cur.end)
                left != null && left.hasVoice == cur.hasVoice -> true
                else -> false
            }
            // v3.2.44: 碎水段合并目标恢复"同类型相邻段优先"（用户取消"并入前段优先"），
            // 干段碎段保持原逻辑
            val mergeTarget = if (preferLeft) left else (right?.takeIf { it.hasVoice == cur.hasVoice } ?: right)
            if (mergeTarget != null) {
                // 并入：把 cur 的时间并入目标段，然后删掉 cur
                if (mergeTarget === left) {
                    segments[i - 1] = mergeTarget.copy(end = maxOf(left.end, cur.end))
                    segments.removeAt(i)
                } else {
                    // right 目标：把 right 并入 cur（cur 保留类型，吞并 right 的时间），删掉 right
                    segments[i] = cur.copy(end = mergeTarget.end)
                    segments[i].hasVoice = cur.hasVoice
                    segments[i].label = cur.label
                    segments.removeAt(i + 1)
                }
                weeded++
                // 不递增，i 指向合并后的段，继续检查
            } else {
                i++
            }
        }
        return weeded
    }

    /** v3.1.240-hard: 把"分类失败"段合并进左右相邻段（优先相邻水段非失败段），消除非法标签。 */
    private fun maybeMergeFailedIntoNeighbor(segments: MutableList<VoiceSegment>, failed: VoiceSegment) {
        val idx = segments.indexOf(failed)
        if (idx < 0) return
        val left = if (idx > 0) segments[idx - 1] else null
        val right = if (idx < segments.size - 1) segments[idx + 1] else null
        val target = left ?: right ?: return
        target.end = maxOf(target.end, failed.end)
        target.start = minOf(target.start, failed.start)
        // 目标段吸收失败段的时间范围，删除失败段
        segments.remove(failed)
    }
}
