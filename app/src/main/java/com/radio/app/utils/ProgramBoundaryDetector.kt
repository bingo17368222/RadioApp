package com.radio.app.utils

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import com.radio.app.BuildConfig
import com.radio.app.RadioApplication
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * v3.2.111: 小节目边界判定器——把已离线验证过的判据落进运行时。
 *
 * 五组判据（与离线验证一一对应）：
 * 1. 时间基准：chromaprint 帧周期固定 123.82ms；HEAD（文件时间 − 播放器时间）逐文件实测，
 *    禁止沿用任何固定常数，帧位置换算成播放器时间时统一减去该文件的实测 HEAD。
 * 2. 候选筛查双尺度并行：0.5 秒帧（谱通量/MFCC/F0/RMS）看语言/音乐变化；
 *    10ms 窗（步长 10ms）看数字静音孔（≤-50dBFS 连续≥0.05s）与近静音（1.0s 滑动均值 ≤-28dBFS）。
 *    孔长必须按 (窗数−1)×步长+窗长 计算，否则临界 0.200s 的孔会被漏掉。
 * 3. 素材归属：禁止用"最佳指纹切换"当边界；同一偏移 + 前窗↔后窗交叉互测 ≥0.85 判连续。
 *    素材端点（任一份拷贝的左端/右端）双向不可信，绝不作为切点锚点。
 * 4. 起点：10/30/60 秒三尺度指纹过渡至少 2 个一致定 t，t±3s 内需有谷/落差/硬起音/数字静音孔，
 *    定位点要求谱通量或 RMS ≥Q95；切点取 t 或声学事件点，不取谷底、不取多拷贝端点。
 *    终点：能量单调衰减（净降 ≥6dB）到 ±3s 内最低点、随后 0.25s 内 ≥10dB 回升；
 *    若存在近静音段则切在该段电平最低点；定位要求谱通量/MFCC/RMS ≥Q97。
 * 5. 置信度分高/中/低；低置信或判不出时不得切分，输出 boundary=none 与原因。
 */
object ProgramBoundaryDetector {

    private const val TAG = "BoundaryJudge"

    /** 统一日志前缀：阈值、置信度、boundary=none 决策全部带此前缀，可在现有日志体系里检索 */
    const val LOG_PREFIX = "[BoundaryJudge]"

    /** 一、时间基准：chromaprint 固定帧周期（ms），禁止再用 durationMs/frames 动态换算 */
    const val CHROMAPRINT_FRAME_MS = 123.82

    private const val SAMPLE_RATE = 16000
    private const val BYTES_PER_MS = 32L // 16kHz × 2 字节 / 1000ms

    // 二、细尺度（10ms 窗 / 10ms 步长）
    const val FINE_WIN_MS = 10
    const val FINE_STEP_MS = 10
    /** 数字静音孔门限（dBFS） */
    const val DIGITAL_SILENCE_DBFS = -50f
    /** 数字静音孔最短长度（ms）：连续 ≥0.05s */
    const val MIN_HOLE_MS = 50
    /** 近静音门限（dBFS）：1.0 秒滑动均值 */
    const val NEAR_SILENCE_DBFS = -28f
    const val NEAR_SILENCE_WINDOW_MS = 1000

    // 三、素材归属
    /** 同一偏移 + 前窗↔后窗交叉互测阈值：≥0.85 判为同一素材连续 */
    const val CONTINUOUS_CROSS_SIM = 0.85f
    /**
     * v3.2.112: 交叉互测的区域余量（每侧）。
     * chromaprint 每次提取都会吞掉约 16 帧起始上下文，若按 2×scale 严丝合缝取区域，
     * 有效帧数永远凑不满 2×half，互测拿不到数据（历史日志里表现为 sim=0.000，
     * 被误读成"相似度低→保留为真实过渡"）。这里每侧多取 2.5 秒，保证 half 帧对齐有余量。
     */
    private const val CROSS_TEST_MARGIN_MS = 2_500L

    // 四、起点
    /** 三尺度指纹过渡（10/30/60 秒） */
    val START_SCALES_MS = longArrayOf(10_000L, 30_000L, 60_000L)
    /** 起点容差 ±3 秒 */
    const val START_TOLERANCE_MS = 3000L
    /** 起点三尺度过渡检测搜索半径 */
    private const val START_SEARCH_RADIUS_MS = 6000L
    /** 起点谷深/落差门限（dB） */
    const val START_DROP_DB = 10f
    /** 起点定位要求：谱通量或 RMS ≥Q95 */
    const val START_LOCATE_PERCENTILE = 95f

    // 四、终点
    /** 终点容差 ±1 秒 */
    const val END_TOLERANCE_MS = 1000L
    /** 终点能量单调衰减净降门限（dB） */
    const val END_NET_DECAY_DB = 6f
    /** 终点回升门限（dB）与回升观察窗（ms） */
    const val END_REBOUND_DB = 10f
    const val END_REBOUND_WINDOW_MS = 250
    /** 终点搜索半径（±3 秒内的最低点） */
    private const val END_SEARCH_RADIUS_MS = 3000L
    /** 终点定位要求：谱通量/MFCC/RMS ≥Q97 */
    const val END_LOCATE_PERCENTILE = 97f

    // 五、v3.2.117：HEAD 容器口径校验
    /**
     * 容器音轨跨度必须与播放器时长相差不超过该值，才认为"拿对了容器"。
     * 根因（v3.2.116 实测 25 次）：11 次拿到的是 1 小时缓存容器，与 2 小时 PCM 比差值恒 ≈3600s，
     * 被 coerceAtMost(1000) 伪装成 1000ms；另有 12 次容器跨度 4.95 小时，明显是取错文件。
     */
    private const val HEAD_CONTAINER_MATCH_TOL_MS = 5_000L
    /** HEAD 采用值上限：超过说明不是"文件头提前量"，标超上限截断，不再当作实测值直接采用 */
    private const val HEAD_MAX_MS = 1_000L

    // 六、v3.2.117：数字静音孔事件的独立置信通道（不再走"够响"门槛）
    /**
     * 阈值依据（v3.2.116 真机日志 37 个孔事件实测分布）：
     * 孔长 min=50ms / p50=160ms / max=1680ms；最低电平 max=-51.9dBFS / p50=-79.9dBFS / min=-120dBFS。
     * 分档：长≥200ms 或 深≤-90dBFS → 高；长≥100ms 或 深≤-70dBFS → 中；其余（短浅孔）→ 低。
     * 按此档位，37 个历史孔事件中 19 个判高、13 个判中、5 个判低（原先 35 个被判低吞掉）。
     */
    const val HOLE_HIGH_MS = 200
    const val HOLE_HIGH_DBFS = -90f
    const val HOLE_MEDIUM_MS = 100
    const val HOLE_MEDIUM_DBFS = -70f

    /** v3.2.117：sim 达到该值视为"位级完全一致"，需进一步甄别是否为静音/常量段的假相似 */
    private const val SILENCE_SIM_SUSPECT = 0.999f

    /** 置信度（高/中/低）；低置信一律不切分 */
    enum class Confidence(val cn: String) {
        HIGH("高"), MEDIUM("中"), LOW("低")
    }

    /** 一、HEAD 实测结果（逐文件） */
    data class HeadMeasurement(
        val headMs: Long,
        val pcmDurationMs: Long,
        val playerDurationMs: Long,
        val method: String
    )

    /** 10ms 电平序列（dBFS） */
    data class LevelSeries(val startMs: Long, val stepMs: Int, val dbfs: FloatArray)

    /** 数字静音孔 */
    data class SilenceHole(val startMs: Long, val endMs: Long, val winCount: Int, val minDbfs: Float) {
        val durationMs: Long get() = endMs - startMs
    }

    /** 近静音段（1.0s 滑动均值 ≤ -28dBFS） */
    data class NearSilenceSpan(
        val startMs: Long,
        val endMs: Long,
        val minDbfs: Float,
        val minAtMs: Long
    ) {
        val durationMs: Long get() = endMs - startMs
    }

    /** 0.5 秒帧特征（语言/音乐变化筛查） */
    data class AcousticFrame(
        val atMs: Long,
        val rmsDb: Float,
        val flux: Float,
        val mfccDist: Float,
        val f0: Float
    )

    /** 边界判定结果；boundaryMs=null 表示 boundary=none（不得切分） */
    data class BoundaryDecision(
        val boundaryMs: Long?,
        val confidence: Confidence,
        val reason: String,
        val features: Map<String, String> = emptyMap(),
        val noneReason: String? = null
    ) {
        val isUsable: Boolean get() = boundaryMs != null && confidence != Confidence.LOW
    }

    /**
     * 交叉互测结果；available=false 表示"测不出来"，绝不等于"相似度低"。
     * v3.2.117: silenceArtifact=true 表示"sim 很高但区域是静音/常量段自比"（假相似），
     * 调用方不得据此判"同一素材连续"，应继续走声学判定。
     */
    data class CrossTest(
        val atMs: Long,
        val scaleMs: Long,
        val sim: Float,
        val available: Boolean = true,
        val failReason: String? = null,
        val silenceArtifact: Boolean = false,
        val artifactNote: String = ""
    )

    // =====================================================================
    // 五、日志（统一前缀 + 与其他行一致的 [[vX.Y.Z]] 版本号格式）
    // =====================================================================

    fun log(context: Context?, message: String) {
        val line = "$LOG_PREFIX $message"
        Log.i(TAG, line)
        if (context == null) return
        try {
            val dir = File(RadioApplication.getLogDir(context), "fingerprint")
            if (!dir.exists()) dir.mkdirs()
            val f = File(dir, "fingerprint_segment.log")
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            // v3.2.112: 与 writeFingerprintLog 保持一致的双括号版本号，便于按行过滤
            FileLogUtils.rotateIfTooLarge(f)
            f.appendText("$ts [[v${BuildConfig.VERSION_NAME}]] $line\n")
        } catch (_: Exception) {
        }
    }

    // =====================================================================
    // 一、时间基准
    // =====================================================================

    /**
     * 逐文件实测 HEAD（文件时间 − 播放器时间）。
     *
     * v3.2.112 改正测量口径（v3.2.111 的"文件时长−播放器时长"测不出文件头提前量，
     * 在"PCM 尾部缺失"时只能恒返回 0）：
     * 1) .info 里若已有 headMs/playerHeadMs 字段，优先采用（解码器写入的真实起点偏移）；
     * 2) 探测源容器音轨：首样本 PTS + 音轨跨度，与 PCM 实长比较——
     *    PCM 比容器音轨跨度多出来的那部分只能是解码预滚（priming），即文件头提前量；
     * 3) 容器不可读时退化用 .info 的 mp4DurationMs 对比 PCM 实长；
     * 4) 全都测不出时明确记 "HEAD不可测" 并按 0 处理，不再伪装成某个具体依据。
     * 绝不会返回任何固定常数。
     *
     * v3.2.117：第 2/3 步先校验"容器（或 info.mp4）时长 ≈ 播放器时长（±5s）"，
     * 不符则记 "HEAD口径失配" 并回退下一级；原始值超上限时标"超上限截断"，不再当实测值采用。
     */
    fun measureHead(
        context: Context?,
        pcmFile: File?,
        playerDurationMs: Long,
        infoFile: File? = null,
        containerFile: File? = null
    ): HeadMeasurement {
        if (pcmFile == null || !pcmFile.exists() || pcmFile.length() <= 0 || playerDurationMs <= 0) {
            log(
                context,
                "HEAD实测: 缺失PCM或播放器时长(pcm=${pcmFile?.absolutePath}, playerDurationMs=$playerDurationMs)，HEAD按0处理"
            )
            return HeadMeasurement(0L, 0L, playerDurationMs, "缺失数据")
        }
        val pcmDurationMs = pcmFile.length() / BYTES_PER_MS
        val fromInfo = infoFile?.let { readHeadFromInfo(it) }
        val containerSpan = probeContainerAudioSpanMs(containerFile)
        val mp4DurationMs = infoFile?.let { readMp4DurationFromInfo(it) } ?: 0L

        // v3.2.117: 容器口径校验——只有"容器音轨跨度 ≈ 播放器时长"才说明拿对了容器。
        // 旧实现直接拿 1 小时缓存容器去比 2 小时 PCM（差值恒 ≈3600s），再被上限钳成 1000ms，
        // 把"取错文件"伪装成实测值；另有一批容器跨度 4.95 小时（PCM 短 4.95h），同样无意义。
        val containerOk = containerSpan != null &&
            abs(containerSpan.second - playerDurationMs) <= HEAD_CONTAINER_MATCH_TOL_MS
        val containerMismatch = containerSpan != null && !containerOk
        if (containerMismatch) {
            val span = containerSpan!!.second
            log(
                context,
                "HEAD口径失配: 容器跨度=${span}ms 与播放器时长=${playerDurationMs}ms 差=${span - playerDurationMs}ms" +
                    "(容差±${HEAD_CONTAINER_MATCH_TOL_MS}ms)，弃用该容器" +
                    "(file=${containerFile?.name}, size=${(containerFile?.length() ?: 0L) / 1024}KB)，回退下一级"
            )
        }
        // v3.2.117: info.mp4DurationMs 同样校验，避免"整秒取整/取错文件"被当成口径
        val mp4Ok = mp4DurationMs > 0 && abs(mp4DurationMs - playerDurationMs) <= HEAD_CONTAINER_MATCH_TOL_MS
        if (mp4DurationMs > 0 && !mp4Ok) {
            log(
                context,
                "HEAD口径失配: info.mp4DurationMs=${mp4DurationMs}ms 与播放器时长=${playerDurationMs}ms " +
                    "差=${mp4DurationMs - playerDurationMs}ms(容差±${HEAD_CONTAINER_MATCH_TOL_MS}ms)，弃用该字段"
            )
        }

        val raw: Long
        val method: String
        when {
            fromInfo != null -> {
                raw = fromInfo
                method = "info文件字段"
            }
            containerOk -> {
                val delta = pcmDurationMs - containerSpan!!.second
                raw = delta
                method = "容器音轨对比(首样本PTS=${containerSpan.first}ms, 音轨跨度=${containerSpan.second}ms)"
            }
            mp4Ok -> {
                raw = pcmDurationMs - mp4DurationMs
                method = "info.mp4DurationMs对比(mp4=${mp4DurationMs}ms)"
            }
            else -> {
                raw = 0L
                method = if (containerMismatch || mp4DurationMs > 0) {
                    "HEAD口径失配(容器/info 时长与播放器时长不符)，HEAD=0"
                } else {
                    "HEAD不可测(无源容器且info无时长/偏移字段)，HEAD=0"
                }
            }
        }
        // 为负说明 PCM 比参考音轨短（尾部缺失），不构成文件头提前量，按 0 处理；
        // 超过上限说明测到的不是"文件头提前量"（多半还是容器口径错），标"超上限截断"，
        // 不再让钳位值冒充实测值（v3.2.117）。
        val overCap = raw > HEAD_MAX_MS
        val headMs = when {
            method.startsWith("HEAD不可测") || method.startsWith("HEAD口径失配") -> 0L
            raw < 0 -> 0L
            overCap -> HEAD_MAX_MS
            else -> raw
        }
        val resolvedMethod = when {
            method.startsWith("HEAD不可测") || method.startsWith("HEAD口径失配") -> method
            raw < 0 -> "$method，PCM短于参考音轨(尾部缺失)，HEAD=0"
            overCap -> "$method，超上限(原始=${raw}ms>${HEAD_MAX_MS}ms)截断为${HEAD_MAX_MS}ms"
            else -> method
        }
        log(
            context,
            "HEAD实测: 文件=${pcmFile.name}, pcm=${pcmDurationMs}ms, player=${playerDurationMs}ms, " +
                "原始=${raw}ms, 采用=${headMs}ms, 依据=$resolvedMethod"
        )
        return HeadMeasurement(headMs, pcmDurationMs, playerDurationMs, resolvedMethod)
    }

    /**
     * 探测源容器音轨：返回 (首样本PTS ms, 音轨跨度 ms)，不可用时返回 null。
     * 只取首样本时间与音轨 duration 字段，不遍历全部样本（两小时文件也不慢）。
     */
    private fun probeContainerAudioSpanMs(container: File?): Pair<Long, Long>? {
        if (container == null || !container.exists() || container.length() <= 0) return null
        var extractor: MediaExtractor? = null
        return try {
            extractor = MediaExtractor()
            extractor.setDataSource(container.absolutePath)
            var audioTrack = -1
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrack = i
                    break
                }
            }
            if (audioTrack < 0) return null
            extractor.selectTrack(audioTrack)
            val firstUs = extractor.sampleTime
            if (firstUs < 0) return null
            val fmt = extractor.getTrackFormat(audioTrack)
            val spanUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else -1L
            if (spanUs <= 0) return null
            Pair(firstUs / 1000L, spanUs / 1000L)
        } catch (_: Throwable) {
            null
        } finally {
            try {
                extractor?.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun readMp4DurationFromInfo(infoFile: File): Long? {
        if (!infoFile.exists()) return null
        return try {
            Regex("mp4DurationMs=(\\d+)").find(infoFile.readText())?.groupValues?.get(1)?.toLongOrNull()
        } catch (_: Exception) {
            null
        }
    }


    private fun readHeadFromInfo(infoFile: File): Long? {
        if (!infoFile.exists()) return null
        return try {
            val text = infoFile.readText()
            val keys = arrayOf("headMs", "playerHeadMs")
            for (k in keys) {
                val v = Regex("$k=(-?\\d+)").find(text)?.groupValues?.get(1)?.toLongOrNull()
                if (v != null) return v
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    /** 帧序号 → 播放器时间（固定帧周期 + 实测 HEAD 校正） */
    fun frameToPlayerMs(frameIndex: Int, head: HeadMeasurement): Long =
        (frameIndex * CHROMAPRINT_FRAME_MS).roundToLong() - head.headMs

    /** 帧序号 → 文件时间（固定帧周期，不做 HEAD 校正） */
    fun frameToFileMs(frameIndex: Int): Long = (frameIndex * CHROMAPRINT_FRAME_MS).roundToLong()

    /** 播放器时间 → 文件时间（读取 PCM 时用） */
    private fun playerToFileMs(playerMs: Long, headMs: Long): Long = playerMs + headMs

    // =====================================================================
    // PCM 读取与电平
    // =====================================================================

    private fun readSamples(pcmFile: File, fromMs: Long, toMs: Long): ShortArray? {
        if (toMs <= fromMs) return null
        val fileLen = pcmFile.length()
        val startByte = (fromMs.coerceAtLeast(0L)) * BYTES_PER_MS
        if (startByte >= fileLen) return null
        val byteLen = min((toMs - fromMs.coerceAtLeast(0L)) * BYTES_PER_MS, fileLen - startByte)
        if (byteLen < 2L) return null
        val bytes = ByteArray(byteLen.toInt())
        var read = 0
        try {
            RandomAccessFile(pcmFile, "r").use { raf ->
                raf.seek(startByte)
                while (read < bytes.size) {
                    val n = raf.read(bytes, read, bytes.size - read)
                    if (n < 0) break
                    read += n
                }
            }
        } catch (_: Exception) {
            return null
        }
        if (read < 2) return null
        val n = read / 2
        val out = ShortArray(n)
        for (i in 0 until n) {
            val low = bytes[i * 2].toInt() and 0xFF
            val high = bytes[i * 2 + 1].toInt() and 0xFF
            out[i] = (low or (high shl 8)).toShort()
        }
        return out
    }

    /** 10ms 窗 / 10ms 步长的 dBFS 电平序列（文件时间轴） */
    fun readLevels(pcmFile: File, fromMs: Long, toMs: Long): LevelSeries {
        val samples = readSamples(pcmFile, fromMs, toMs)
            ?: return LevelSeries(fromMs, FINE_STEP_MS, FloatArray(0))
        val win = SAMPLE_RATE * FINE_WIN_MS / 1000
        val hop = SAMPLE_RATE * FINE_STEP_MS / 1000
        if (samples.size < win) return LevelSeries(fromMs, FINE_STEP_MS, FloatArray(0))
        val count = (samples.size - win) / hop + 1
        val arr = FloatArray(count)
        for (i in 0 until count) {
            val off = i * hop
            var sumSq = 0.0
            for (j in 0 until win) {
                val s = samples[off + j].toInt()
                sumSq += (s * s).toDouble()
            }
            val rms = sqrt(sumSq / win)
            arr[i] = if (rms <= 1e-6) -120f else (20.0 * log10(rms / 32768.0)).toFloat()
        }
        return LevelSeries(fromMs, FINE_STEP_MS, arr)
    }

    /**
     * 数字静音孔：10ms 窗 ≤ -50dBFS 且连续 ≥0.05s。
     * 孔长按 (窗数−1)×步长+窗长 计算——临界 0.200s 的孔必须按 ≥0.05s 命中，不能少算一个窗长。
     */
    fun detectDigitalSilenceHoles(levels: LevelSeries): List<SilenceHole> {
        if (levels.dbfs.isEmpty()) return emptyList()
        val holes = mutableListOf<SilenceHole>()
        var i = 0
        while (i < levels.dbfs.size) {
            if (levels.dbfs[i] > DIGITAL_SILENCE_DBFS) {
                i++
                continue
            }
            val start = i
            var minDb = levels.dbfs[i]
            while (i < levels.dbfs.size && levels.dbfs[i] <= DIGITAL_SILENCE_DBFS) {
                minDb = min(minDb, levels.dbfs[i])
                i++
            }
            val winCount = i - start
            val lengthMs = (winCount - 1) * levels.stepMs + FINE_WIN_MS
            if (lengthMs >= MIN_HOLE_MS) {
                val startMs = levels.startMs + start.toLong() * levels.stepMs
                holes.add(SilenceHole(startMs, startMs + lengthMs, winCount, minDb))
            }
        }
        return holes
    }

    /**
     * 近静音段：1.0 秒滑动均值 ≤ -28dBFS。
     * 段长同样按 (窗数−1)×步长+窗长 计算（用被判定窗口的原始覆盖区间）。
     */
    fun detectNearSilenceSpans(levels: LevelSeries): List<NearSilenceSpan> {
        if (levels.dbfs.isEmpty()) return emptyList()
        val winFrames = max(1, NEAR_SILENCE_WINDOW_MS / levels.stepMs)
        if (levels.dbfs.size < winFrames) return emptyList()
        val flags = BooleanArray(levels.dbfs.size)
        val means = FloatArray(levels.dbfs.size) { Float.NaN }
        var sum = 0f
        for (i in 0 until winFrames) sum += levels.dbfs[i]
        for (i in 0..(levels.dbfs.size - winFrames)) {
            if (i > 0) sum = sum - levels.dbfs[i - 1] + levels.dbfs[i + winFrames - 1]
            val mean = sum / winFrames
            means[i] = mean
            if (mean <= NEAR_SILENCE_DBFS) flags[i] = true
        }
        val out = mutableListOf<NearSilenceSpan>()
        var i = 0
        while (i < flags.size) {
            if (!flags[i]) {
                i++
                continue
            }
            val start = i
            var minDb = Float.MAX_VALUE
            var minIdx = start
            while (i < flags.size && flags[i]) {
                if (means[i] < minDb) {
                    minDb = means[i]
                    minIdx = i
                }
                i++
            }
            val winCount = i - start
            val startMs = levels.startMs + start.toLong() * levels.stepMs
            val lengthMs = (winCount - 1) * levels.stepMs + NEAR_SILENCE_WINDOW_MS
            out.add(
                NearSilenceSpan(
                    startMs = startMs,
                    endMs = startMs + lengthMs,
                    minDbfs = minDb,
                    minAtMs = levels.startMs + minIdx.toLong() * levels.stepMs + NEAR_SILENCE_WINDOW_MS / 2
                )
            )
        }
        return out
    }

    // =====================================================================
    // 2. 0.5 秒帧特征（谱通量 / MFCC 距离 / F0 / RMS）
    // =====================================================================

    fun scanHalfSecondFrames(pcmFile: File, fromMs: Long, toMs: Long): List<AcousticFrame> {
        val samples = readSamples(pcmFile, fromMs, toMs) ?: return emptyList()
        val frameLen = 8000               // 0.5 秒
        val hop = 8000                    // 0.5 秒帧、0.5 秒步长
        if (samples.size < frameLen) return emptyList()
        val out = mutableListOf<AcousticFrame>()
        var prevMag: FloatArray? = null
        var prevMfcc: FloatArray? = null
        var off = 0
        while (off + frameLen <= samples.size) {
            var sumSq = 0.0
            for (j in 0 until frameLen) {
                val s = samples[off + j].toInt()
                sumSq += (s * s).toDouble()
            }
            val rms = sqrt(sumSq / frameLen)
            val rmsDb = if (rms <= 1e-6) -120f else (20.0 * log10(rms / 32768.0)).toFloat()

            // 帧内按 2048/hop1024 求平均谱
            val fftN = 2048
            val subHop = 1024
            val magAcc = FloatArray(fftN / 2 + 1)
            val mfccAcc = FloatArray(13)
            var subCount = 0
            var p = off
            while (p + fftN <= off + frameLen) {
                val mag = magnitudeSpectrum(samples, p, fftN)
                for (b in mag.indices) magAcc[b] += mag[b]
                val mfcc = mfccFromMagnitude(mag, SAMPLE_RATE, fftN)
                for (c in mfcc.indices) mfccAcc[c] += mfcc[c]
                subCount++
                p += subHop
            }
            if (subCount == 0) break
            for (b in magAcc.indices) magAcc[b] = magAcc[b] / subCount
            for (c in mfccAcc.indices) mfccAcc[c] = mfccAcc[c] / subCount

            var flux = 0f
            val prev = prevMag
            if (prev != null) {
                var acc = 0f
                for (b in 1 until magAcc.size) {
                    val d = magAcc[b] - prev[b]
                    if (d > 0f) acc += d
                }
                flux = acc
            }
            // 归一化谱通量（0~1），便于跨节目比较
            var total = 0f
            for (b in 1 until magAcc.size) total += magAcc[b]
            if (total > 0f) flux /= total

            var mfccDist = 0f
            val pm = prevMfcc
            if (pm != null) mfccDist = cosineDistance(pm, mfccAcc)

            val f0 = estimateF0(samples, off, frameLen)
            out.add(AcousticFrame(fromMs + off.toLong() * 1000 / SAMPLE_RATE, rmsDb, flux, mfccDist, f0))
            prevMag = magAcc.copyOf()
            prevMfcc = mfccAcc.copyOf()
            off += hop
        }
        return out
    }

    private fun magnitudeSpectrum(samples: ShortArray, off: Int, n: Int): FloatArray {
        val re = FloatArray(n)
        val im = FloatArray(n)
        for (k in 0 until n) {
            val w = (0.5 - 0.5 * cos(2.0 * Math.PI * k / (n - 1))).toFloat()
            re[k] = samples[off + k] * w
        }
        fft(re, im)
        val mag = FloatArray(n / 2 + 1)
        for (b in 0 until n / 2 + 1) {
            mag[b] = sqrt(re[b] * re[b] + im[b] * im[b]) + 1e-9f
        }
        return mag
    }

    private fun fft(re: FloatArray, im: FloatArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * Math.PI / len
            val wr = cos(ang).toFloat()
            val wi = sin(ang).toFloat()
            var i = 0
            while (i < n) {
                var curR = 1f
                var curI = 0f
                for (k in 0 until len / 2) {
                    val ur = re[i + k]
                    val ui = im[i + k]
                    val vr = re[i + k + len / 2] * curR - im[i + k + len / 2] * curI
                    val vi = re[i + k + len / 2] * curI + im[i + k + len / 2] * curR
                    re[i + k] = ur + vr
                    im[i + k] = ui + vi
                    re[i + k + len / 2] = ur - vr
                    im[i + k + len / 2] = ui - vi
                    val ntr = curR * wr - curI * wi
                    curI = curR * wi + curI * wr
                    curR = ntr
                    if (curR > 1e6f || curR < -1e6f) {
                        curR = 1f; curI = 0f
                    }
                }
                i += len
            }
            len = len shl 1
        }
    }

    /** 简化 MFCC：24 个 mel 滤波器 + DCT-II，取前 13 维 */
    private fun mfccFromMagnitude(mag: FloatArray, sr: Int, n: Int): FloatArray {
        val filtCount = 24
        val coefCount = 13
        val binHz = sr.toFloat() / n
        fun mel(f: Float) = 2595.0 * log10(1.0 + f / 700.0)
        fun hz(m: Double) = 700.0 * (Math.pow(10.0, m / 2595.0) - 1.0)
        val melLo = mel(100f)
        val melHi = mel(7000f)
        val points = DoubleArray(filtCount + 2) { hz(melLo + (melHi - melLo) * it / (filtCount + 1)) }
        val logE = FloatArray(filtCount)
        for (m in 0 until filtCount) {
            val lo = points[m]
            val ce = points[m + 1]
            val hi = points[m + 2]
            var acc = 0f
            var count = 0
            for (b in 1 until mag.size) {
                val f = b * binHz
                if (f < lo) continue
                if (f > hi) break
                val w = if (f <= ce) ((f - lo) / max(1e-6, ce - lo)).toFloat()
                else ((hi - f) / max(1e-6, hi - ce)).toFloat()
                acc += mag[b] * w
                count++
            }
            logE[m] = ln((acc / max(1, count)).toDouble() + 1e-9).toFloat()
        }
        val out = FloatArray(coefCount)
        for (c in 0 until coefCount) {
            var acc = 0.0
            for (m in 0 until filtCount) {
                acc += logE[m] * cos(Math.PI * c * (m + 0.5) / filtCount)
            }
            out[c] = (acc / filtCount).toFloat()
        }
        return out
    }

    private fun cosineDistance(a: FloatArray, b: FloatArray): Float {
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        val n = min(a.size, b.size)
        for (i in 0 until n) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        if (na <= 0.0 || nb <= 0.0) return 0f
        return (1.0 - dot / (sqrt(na) * sqrt(nb))).toFloat().coerceIn(0f, 1f)
    }

    /** 自相关基频估计（80~500Hz），置信不足返回 0 */
    private fun estimateF0(samples: ShortArray, off: Int, len: Int): Float {
        val minLag = (SAMPLE_RATE / 500).coerceAtLeast(8)
        val maxLag = min(SAMPLE_RATE / 80, len / 2)
        if (maxLag <= minLag) return 0f
        var energy = 0.0
        for (i in 0 until len) {
            val s = samples[off + i].toDouble()
            energy += s * s
        }
        if (energy <= 0.0) return 0f
        var bestLag = 0
        var bestVal = 0.0
        for (lag in minLag..maxLag) {
            var acc = 0.0
            var i = 0
            while (i + lag < len) {
                acc += samples[off + i] * samples[off + i + lag]
                i += 2
            }
            if (acc > bestVal) {
                bestVal = acc
                bestLag = lag
            }
        }
        if (bestLag <= 0) return 0f
        return SAMPLE_RATE.toFloat() / bestLag
    }

    // =====================================================================
    // 三、素材归属：同一偏移 + 前窗↔后窗交叉互测
    // =====================================================================

    /**
     * 同一偏移 + 前窗↔后窗交叉互测。
     * 取 [at−(scale+余量), at+(scale+余量)] 区域一次提取指纹，前窗与后窗在同一帧网格上等长比对，
     * 返回 raw 相似度。≥0.85 判为同一素材仍在延续（不是边界）。
     *
     * v3.2.112：区域每侧多留 CROSS_TEST_MARGIN_MS 上下文；并把"测不出来"（无PCM/越界/提取失败/
     * 有效帧不足）与"实测相似度低"彻底分开——前者 available=false + 原因，调用方不得当成"有过渡"。
     *
     * 注意：这里只用"声学连续性"做判断，绝不拿任一份素材拷贝的左端/右端当锚点
     * （实测多拷贝左端可差 50~57 秒、右端溢出 17~155 秒）。
     */
    fun crossTestSameOffset(pcmFile: File?, atMs: Long, scaleMs: Long, headMs: Long = 0L): CrossTest {
        if (pcmFile == null || !pcmFile.exists() || pcmFile.length() <= 0) {
            return CrossTest(atMs, scaleMs, 0f, false, "无PCM文件")
        }
        val centerFileMs = playerToFileMs(atMs, headMs)
        val half = (scaleMs / CHROMAPRINT_FRAME_MS).toInt()
        if (half < 8) return CrossTest(atMs, scaleMs, 0f, false, "尺度过小(half=${half}帧)")
        val margin = scaleMs + CROSS_TEST_MARGIN_MS
        val fromMs = centerFileMs - margin
        val toMs = centerFileMs + margin
        val samples = readSamples(pcmFile, fromMs, toMs)
            ?: return CrossTest(atMs, scaleMs, 0f, false, "PCM读取越界(${fromMs}~${toMs}ms)")
        val fp = ChromaprintExtractor.extractFingerprint(shortsToBytes(samples))
            ?: return CrossTest(atMs, scaleMs, 0f, false, "指纹提取失败")
        val parsed = ChromaprintExtractor.parseFingerprint(fp)
        if (parsed.size < half * 2 + 1) {
            return CrossTest(atMs, scaleMs, 0f, false, "有效帧不足(${parsed.size}<${half * 2})")
        }
        val arr = parsed.toIntArray()
        // 帧网格以区域起点起算；chromaprint 起始上下文会吃掉十几帧，中心帧夹到可切范围内
        val centerIdx = ((centerFileMs - fromMs) / CHROMAPRINT_FRAME_MS).roundToInt()
            .coerceIn(half, parsed.size - half)
        val before = arr.copyOfRange(centerIdx - half, centerIdx)
        val sim = ChromaprintExtractor.compareSliceRaw(arr, centerIdx, half, before)
        // v3.2.117: 位级完全一致（1.000）先甄别是不是"静音/常量段自比"。
        // 静音段 chromaprint 输出恒定值，前后窗逐位相同 → sim=1.000，会被误判为"同一素材连续"，
        // 从而阻止一次真实切分；同时也会让该尺度在起点三尺度投票里被当成"无过渡"丢掉。
        var artifact = false
        var note = ""
        if (sim >= SILENCE_SIM_SUSPECT) {
            val levels = readLevels(pcmFile, fromMs, toMs)
            if (levels.dbfs.isNotEmpty()) {
                val hole = detectDigitalSilenceHoles(levels).maxByOrNull { it.durationMs }
                val near = detectNearSilenceSpans(levels).maxByOrNull { it.durationMs }
                if (hole != null || near != null) {
                    artifact = true
                    note = "最长数字静音孔=${hole?.durationMs ?: 0}ms/最长近静音=${near?.durationMs ?: 0}ms"
                }
            }
        }
        return CrossTest(atMs, scaleMs, sim, true, null, artifact, note)
    }

    /** 同偏移交叉互测 ≥0.85 → 判为连续（禁止把"最佳指纹切换"当边界）；测不出来时记明原因 */
    fun isContinuous(
        context: Context?,
        pcmFile: File?,
        atMs: Long,
        scaleMs: Long = 10_000L,
        headMs: Long = 0L
    ): Boolean {
        val t = crossTestSameOffset(pcmFile, atMs, scaleMs, headMs)
        if (!t.available) {
            log(context, "交叉互测不可用: at=${atMs}ms scale=${scaleMs}ms 原因=${t.failReason}，本次不作连续判定")
            return false
        }
        if (t.silenceArtifact) {
            log(
                context,
                "交叉互测: at=${atMs}ms scale=${scaleMs}ms sim=${"%.3f".format(t.sim)} 但区域含静音(${t.artifactNote})，" +
                    "判为静音假相似，不作连续判定"
            )
            return false
        }
        val continuous = t.sim >= CONTINUOUS_CROSS_SIM
        log(context, "交叉互测: at=${atMs}ms scale=${scaleMs}ms sim=${"%.3f".format(t.sim)} 阈值=$CONTINUOUS_CROSS_SIM → ${if (continuous) "连续(不切)" else "有过渡"}")
        return continuous
    }

    /** 区域指纹一次提取（固定帧周期），供多候选位置切片比对 */
    private fun extractFrames(pcmFile: File, fromMs: Long, toMs: Long): IntArray? {
        val samples = readSamples(pcmFile, fromMs, toMs) ?: return null
        if (samples.size < SAMPLE_RATE * 2) return null
        val fp = ChromaprintExtractor.extractFingerprint(shortsToBytes(samples)) ?: return null
        val parsed = ChromaprintExtractor.parseFingerprint(fp)
        if (parsed.size < 8) return null
        return parsed.toIntArray()
    }

    /**
     * v3.2.112: 双尺度候选摘要（每个待判定接缝打三条，便于事后复盘阈值是否合理）。
     * 1) 数字静音孔：数量 + 最长孔（孔长按 (窗数−1)×步长+窗长 计算）；
     * 2) 近静音段：段数 + 最长时长；
     * 3) 阈值：起点定位用的谱通量 Q95、终点定位用的谱通量 Q97、RMS Q95。
     */
    fun logCandidateSummary(
        context: Context?,
        pcmFile: File?,
        atMs: Long,
        headMs: Long,
        episodeId: String,
        kind: String = "junction"
    ) {
        if (pcmFile == null || !pcmFile.exists() || pcmFile.length() <= 0) {
            log(context, "候选摘要: 跳过（无PCM） kind=$kind at=${atMs}ms for episode=$episodeId")
            return
        }
        val half = 6_000L
        val fromFile = playerToFileMs(atMs - half, headMs).coerceAtLeast(0L)
        val toFile = playerToFileMs(atMs + half, headMs)
        val levels = readLevels(pcmFile, fromFile, toFile)
        if (levels.dbfs.isEmpty()) {
            log(context, "候选摘要: 跳过（电平序列为空，区域=${fromFile}~${toFile}ms） kind=$kind at=${atMs}ms for episode=$episodeId")
            return
        }
        val holes = detectDigitalSilenceHoles(levels)
        val near = detectNearSilenceSpans(levels)
        val longestHole = holes.maxByOrNull { it.durationMs }
        val longestNear = near.maxByOrNull { it.durationMs }
        log(
            context,
            "候选摘要(孔): 数字静音孔=${holes.size}个, 最长孔=${longestHole?.durationMs ?: 0L}ms@${longestHole?.startMs ?: -1L}ms, " +
                "阈值≤${DIGITAL_SILENCE_DBFS}dBFS且孔长≥${MIN_HOLE_MS}ms(${FINE_WIN_MS}ms窗/${FINE_STEP_MS}ms步), " +
                "孔定级依据: 长≥${HOLE_HIGH_MS}ms或最低≤${HOLE_HIGH_DBFS.toInt()}dBFS=高, 长≥${HOLE_MEDIUM_MS}ms或最低≤${HOLE_MEDIUM_DBFS.toInt()}dBFS=中(v3.2.117), " +
                "区域=${fromFile}~${toFile}ms kind=$kind for episode=$episodeId"
        )
        log(
            context,
            "候选摘要(近静音): 近静音段=${near.size}段, 最长=${longestNear?.durationMs ?: 0L}ms@${longestNear?.startMs ?: -1L}ms, " +
                "阈值=${NEAR_SILENCE_WINDOW_MS}ms滑均≤${NEAR_SILENCE_DBFS}dBFS kind=$kind for episode=$episodeId"
        )
        val flux = fluxSeries(pcmFile, fromFile, toFile, levels)
        val q95Flux = percentile(flux, START_LOCATE_PERCENTILE)
        val q97Flux = percentile(flux, END_LOCATE_PERCENTILE)
        val q95Rms = percentile(levels.dbfs, START_LOCATE_PERCENTILE)
        val q97Rms = percentile(levels.dbfs, END_LOCATE_PERCENTILE)
        log(
            context,
            "候选摘要(阈值): 起点谱通量Q${START_LOCATE_PERCENTILE.toInt()}=${"%.4f".format(q95Flux)}, " +
                "终点谱通量Q${END_LOCATE_PERCENTILE.toInt()}=${"%.4f".format(q97Flux)}, " +
                "RMS Q${START_LOCATE_PERCENTILE.toInt()}=${"%.1f".format(q95Rms)}dBFS(判定线), " +
                "RMS Q${END_LOCATE_PERCENTILE.toInt()}=${"%.1f".format(q97Rms)}dBFS, 点数=${levels.dbfs.size} kind=$kind for episode=$episodeId"
        )
    }

    /** 在已提取的帧数组上做"同一偏移 + 前窗↔后窗"交叉互测（centerFileMs 为文件时间轴） */
    private fun crossSimFromFrames(frames: IntArray, regionStartFileMs: Long, centerFileMs: Long, scaleMs: Long): Float {
        val half = (scaleMs / CHROMAPRINT_FRAME_MS).toInt()
        if (half < 8) return 0f
        val centerIdx = ((centerFileMs - regionStartFileMs) / CHROMAPRINT_FRAME_MS).roundToInt()
        if (centerIdx - half < 0 || centerIdx + half > frames.size) return 0f
        val len = half
        val before = frames.copyOfRange(centerIdx - len, centerIdx)
        return ChromaprintExtractor.compareSliceRaw(frames, centerIdx, len, before)
    }

    private fun shortsToBytes(samples: ShortArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val v = samples[i].toInt()
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    // =====================================================================
    // 四、起点判定
    // =====================================================================

    /**
     * 起点判定。
     * 1) 三尺度（10/30/60 秒）指纹过渡各自定 t，至少 2 个一致才算有过渡；
     * 2) t±3 秒内必须存在 谷/落差 ≥10dB、硬起音 或 数字静音孔；
     * 3) 定位点要求谱通量或 RMS ≥Q95；
     * 4) 切点取 t 或声学事件点，绝不取谷底、绝不取多拷贝端点（本函数不读任何素材端点）。
     * 容差 ±3 秒，超出即 boundary=none。
     */
    fun decideStart(
        pcmFile: File?,
        approxMs: Long,
        head: HeadMeasurement,
        context: Context? = null,
        episodeId: String = ""
    ): BoundaryDecision {
        if (pcmFile == null || !pcmFile.exists()) {
            return none("无PCM文件", context, "start", approxMs, episodeId)
        }
        val headMs = head.headMs
        try {
            // 三尺度指纹过渡：每个尺度只提取一次区域指纹，候选位置在帧网格上切片比对（避免重复 JNI）
            val scaleT = mutableListOf<Pair<Long, Float>>()
            for (scale in START_SCALES_MS) {
                val lo = approxMs - START_SEARCH_RADIUS_MS
                val hi = approxMs + START_SEARCH_RADIUS_MS
                val regionStartFile = playerToFileMs(lo - scale - 1000, headMs)
                val regionEndFile = playerToFileMs(hi + scale + 1000, headMs)
                val frames = extractFrames(pcmFile, regionStartFile, regionEndFile)
                if (frames == null) {
                    log(context, "起点: 尺度${scale / 1000}s 指纹提取失败，跳过")
                    continue
                }
                var bestT = approxMs
                var bestSim = 1f
                var validCount = 0
                var probeCount = 0
                var t = lo
                while (t <= hi) {
                    val sim = crossSimFromFrames(frames, regionStartFile, t + headMs, scale)
                    probeCount++
                    if (sim > 0f) {
                        validCount++
                        if (sim < bestSim) {
                            bestSim = sim
                            bestT = t
                        }
                    }
                    t += 500L
                }
                // v3.2.117: 不再让"全程 1.000"伪装成"过渡 t / sim=1.000"。
                // sim=1.000 有两种来路：① 该尺度整段都取不到有效样本（crossSimFromFrames 越界返回 0f，
                // bestSim 保持初值 1f）；② 静音/常量段前后窗逐位相同。两者都必须与"有过渡"区分开。
                when {
                    validCount == 0 -> log(
                        context,
                        "起点: 尺度${scale / 1000}s 无有效互测样本(0/${probeCount}次探测越界)，本尺度不参与三尺度投票"
                    )
                    bestSim >= SILENCE_SIM_SUSPECT -> log(
                        context,
                        "起点: 尺度${scale / 1000}s 互测全程1.000(有效样本=${validCount})，" +
                            "判为静音/常量段自比(假相似)，本尺度不计入过渡投票"
                    )
                    else -> log(
                        context,
                        "起点: 尺度${scale / 1000}s 过渡 t=${bestT}ms sim=${"%.3f".format(bestSim)} (有效样本=${validCount})"
                    )
                }
                if (bestSim < CONTINUOUS_CROSS_SIM) scaleT.add(bestT to bestSim)
            }
            if (scaleT.size < 2) {
                return none(
                    "三尺度指纹过渡仅${scaleT.size}个一致（需≥2）",
                    context, "start", approxMs, episodeId
                )
            }
            // 取一致尺度的中位数定 t（至少 2 个一致）
            val times = scaleT.map { it.first }.sorted()
            val tVote = times[times.size / 2]

            // t±3s 声学事件 + Q95 定位
            val regionFrom = playerToFileMs(tVote - START_TOLERANCE_MS - 500, headMs)
            val regionTo = playerToFileMs(tVote + START_TOLERANCE_MS + 500, headMs)
            val levels = readLevels(pcmFile, regionFrom, regionTo)
            if (levels.dbfs.isEmpty()) {
                return none("电平序列为空", context, "start", approxMs, episodeId)
            }
            val holes = detectDigitalSilenceHoles(levels)
            val fluxSeries = fluxSeries(pcmFile, regionFrom, regionTo, levels)
            val fluxThreshold = percentile(fluxSeries, START_LOCATE_PERCENTILE)
            val levelThreshold = percentile(levels.dbfs, START_LOCATE_PERCENTILE)

            var eventMs: Long? = null
            var eventKind = ""
            var eventDrop = 0f
            var isHoleEvent = false
            var holeDurMs = 0
            var holeMinDbfs = 0f
            // 事件优先级：数字静音孔 → 硬起音/谷（落差≥10dB）
            val holeNear = holes.filter {
                abs(it.startMs - playerToFileMs(tVote, headMs)) <= START_TOLERANCE_MS + 500
            }.minByOrNull { abs(it.startMs - playerToFileMs(tVote, headMs)) }
            if (holeNear != null) {
                eventMs = holeNear.startMs
                isHoleEvent = true
                holeDurMs = holeNear.durationMs.toInt()
                holeMinDbfs = holeNear.minDbfs
                eventKind = "数字静音孔(${holeNear.durationMs}ms, 最低${"%.1f".format(holeNear.minDbfs)}dBFS)"
            } else {
                // 硬起音 / 谷：10ms 帧上找 前后 300ms 电平差
                val n = levels.dbfs.size
                val window = 30 // 300ms / 10ms
                var bestScore = -1f
                var bestIdx = -1
                for (i in window until n) {
                    val before = levels.dbfs[i - window]
                    val cur = levels.dbfs[i]
                    val drop = before - cur
                    if (drop >= START_DROP_DB) {
                        val fluxIdx = fluxSeriesIndex(fluxSeries, levels, i)
                        val fluxVal = if (fluxIdx >= 0) fluxSeries[fluxIdx] else 0f
                        val score = drop + fluxVal * 10f
                        if (score > bestScore) {
                            bestScore = score
                            bestIdx = i
                        }
                    }
                }
                if (bestIdx >= 0) {
                    val atMs = levels.startMs + bestIdx.toLong() * levels.stepMs
                    val before = levels.dbfs[bestIdx - window]
                    eventDrop = before - levels.dbfs[bestIdx]
                    eventMs = atMs
                    eventKind = "谷/落差${"%.1f".format(eventDrop)}dB"
                }
            }
            if (eventMs == null) {
                return none("t±3s内无谷/落差≥${START_DROP_DB}dB、无硬起音、无数字静音孔",
                    context, "start", approxMs, episodeId)
            }
            val evMs: Long = eventMs

            // 定位：谱通量或 RMS ≥Q95（否则只到 t，但仍需事件已成立）
            val idx = ((evMs - levels.startMs) / levels.stepMs).toInt().coerceIn(0, levels.dbfs.size - 1)
            val fluxIdx = fluxSeriesIndex(fluxSeries, levels, idx)
            val fluxVal = if (fluxIdx >= 0 && fluxIdx < fluxSeries.size) fluxSeries[fluxIdx] else 0f
            val levelVal = levels.dbfs[idx]
            val locateOk = fluxVal >= fluxThreshold || levelVal >= levelThreshold
            var chosenPlayerMs = evMs - headMs

            val agreeing = scaleT.size
            // v3.2.117: 数字静音孔走独立置信通道——孔是"静"，不能再用"电平/通量≥Q95(够响)"门槛，
            // 否则 37 个孔事件里 35 个被判低置信吞掉。改按孔长 + 最低 dBFS 定级（阈值见常量注释）。
            val holeConfBasis: String
            val confidence = if (isHoleEvent) {
                holeConfBasis = buildString {
                    append("孔长${holeDurMs}ms/最低${"%.1f".format(holeMinDbfs)}dBFS")
                    append("(≥${HOLE_HIGH_MS}ms或≤${HOLE_HIGH_DBFS.toInt()}dBFS=高, ≥${HOLE_MEDIUM_MS}ms或≤${HOLE_MEDIUM_DBFS.toInt()}dBFS=中)")
                }
                when {
                    holeDurMs >= HOLE_HIGH_MS || holeMinDbfs <= HOLE_HIGH_DBFS -> Confidence.HIGH
                    holeDurMs >= HOLE_MEDIUM_MS || holeMinDbfs <= HOLE_MEDIUM_DBFS -> Confidence.MEDIUM
                    else -> Confidence.LOW
                }
            } else {
                holeConfBasis = "谷/落差${"%.1f".format(eventDrop)}dB + Q${START_LOCATE_PERCENTILE.toInt()}定位"
                when {
                    agreeing >= 3 && locateOk -> Confidence.HIGH
                    agreeing >= 2 && (locateOk || eventDrop >= START_DROP_DB) -> Confidence.MEDIUM
                    else -> Confidence.LOW
                }
            }

            // 容差 ±3 秒
            // v3.2.117: 超容差时先分清两件事——是"事件点被别的声学事件带偏"，还是"过渡点本身就离得远"。
            // 前者改取三尺度过渡点 t（同为实测点，不猜、不放宽容差）；后者照旧 boundary=none 并把两个偏差写进日志。
            val eventDevFromT = chosenPlayerMs - tVote
            val tVoteDevFromApprox = tVote - approxMs
            if (abs(chosenPlayerMs - approxMs) > START_TOLERANCE_MS) {
                if (abs(tVote - approxMs) <= START_TOLERANCE_MS) {
                    log(
                        context,
                        "起点: 事件点${chosenPlayerMs}ms 超±${START_TOLERANCE_MS}ms容差(与三尺度过渡点偏差=${eventDevFromT}ms)，" +
                            "改取过渡点${tVote}ms(偏离端点=${tVoteDevFromApprox}ms，仍在容差内，仍为实测点) for episode=$episodeId"
                    )
                    chosenPlayerMs = tVote
                } else {
                    return none(
                        "切点${chosenPlayerMs}ms 超出±${START_TOLERANCE_MS}ms容差" +
                            "(三尺度过渡点=${tVote}ms 偏离=${tVoteDevFromApprox}ms，事件点与过渡点偏差=${eventDevFromT}ms，" +
                            "两者都不在容差内)",
                        context, "start", approxMs, episodeId
                    )
                }
            }

            val features = linkedMapOf(
                "scalesAgree" to agreeing.toString(),
                "tVote" to tVote.toString(),
                "eventKind" to eventKind,
                "eventMs" to evMs.toString(),
                "eventDevFromT" to eventDevFromT.toString(),
                "locateFlux" to "%.3f".format(fluxVal),
                "locateFluxQ95" to "%.3f".format(fluxThreshold),
                "locateLevelDb" to "%.1f".format(levelVal),
                "locateLevelQ95" to "%.1f".format(levelThreshold),
                "locateOk" to locateOk.toString(),
                "dropDb" to "%.1f".format(eventDrop),
                "confBasis" to holeConfBasis,
                "toleranceMs" to START_TOLERANCE_MS.toString()
            )
            if (isHoleEvent) {
                features["holeMs"] = holeDurMs.toString()
                features["holeMinDbfs"] = "%.1f".format(holeMinDbfs)
            }
            val decision = BoundaryDecision(
                boundaryMs = if (confidence == Confidence.LOW) null else chosenPlayerMs,
                confidence = confidence,
                reason = "三尺度${agreeing}个一致 + $eventKind" +
                    (if (isHoleEvent) " + 孔定级" else if (locateOk) " + Q${START_LOCATE_PERCENTILE.toInt()}定位" else ""),
                features = features,
                noneReason = if (confidence == Confidence.LOW) "置信度低，不切分($holeConfBasis)" else null
            )
            log(context, "起点判定: approx=${approxMs}ms → ${if (decision.boundaryMs == null) "boundary=none(${decision.noneReason})" else "boundary=${decision.boundaryMs}ms"} 置信度=${confidence.cn} 原因=${decision.reason} 特征=$features for episode=$episodeId")
            return decision
        } catch (e: Throwable) {
            return none("异常: ${e.javaClass.simpleName}: ${e.message}", context, "start", approxMs, episodeId)
        }
    }

    // =====================================================================
    // 四、终点判定
    // =====================================================================

    /**
     * 终点判定。
     * 1) 优先"能量单调衰减（首尾净降 ≥6dB）到 ±3 秒内最低点、随后 0.25 秒内 ≥10dB 回升"；
     * 2) 若存在近静音段，切在该段内电平最低点（不压下一句人声）；
     * 3) 定位要求谱通量/MFCC/RMS ≥Q97；
     * 容差 ±1 秒，超出即 boundary=none。
     */
    fun decideEnd(
        pcmFile: File?,
        approxMs: Long,
        head: HeadMeasurement,
        context: Context? = null,
        episodeId: String = ""
    ): BoundaryDecision {
        if (pcmFile == null || !pcmFile.exists()) {
            return none("无PCM文件", context, "end", approxMs, episodeId)
        }
        val headMs = head.headMs
        try {
            val regionFromMs = playerToFileMs(approxMs - END_SEARCH_RADIUS_MS - 1000, headMs)
            val regionToMs = playerToFileMs(approxMs + END_SEARCH_RADIUS_MS + 1000, headMs)
            val levels = readLevels(pcmFile, regionFromMs, regionToMs)
            if (levels.dbfs.isEmpty()) return none("电平序列为空", context, "end", approxMs, episodeId)
            val approxFileMs = playerToFileMs(approxMs, headMs)

            // ±3 秒内最低点
            val loIdx = ((approxFileMs - END_SEARCH_RADIUS_MS - levels.startMs) / levels.stepMs).toInt().coerceAtLeast(0)
            val hiIdx = ((approxFileMs + END_SEARCH_RADIUS_MS - levels.startMs) / levels.stepMs).toInt().coerceAtMost(levels.dbfs.size - 1)
            if (hiIdx <= loIdx) return none("±${END_SEARCH_RADIUS_MS}ms 内无有效电平", context, "end", approxMs, episodeId)
            var minIdx = loIdx
            for (i in loIdx..hiIdx) if (levels.dbfs[i] < levels.dbfs[minIdx]) minIdx = i
            val minMs = levels.startMs + minIdx.toLong() * levels.stepMs

            // 首尾净降：区间起点 300ms 均值 − 最低点
            val headWindow = (300 / levels.stepMs).coerceAtLeast(1)
            var headSum = 0f
            var headCount = 0
            for (i in loIdx until min(loIdx + headWindow, levels.dbfs.size)) {
                headSum += levels.dbfs[i]; headCount++
            }
            val headMean = if (headCount > 0) headSum / headCount else levels.dbfs[loIdx]
            val netDecay = headMean - levels.dbfs[minIdx]
            // 单调性：最低点之前 100ms 步进的非上升占比
            val step = (100 / levels.stepMs).coerceAtLeast(1)
            var nonIncreasing = 0
            var compared = 0
            var i = loIdx
            while (i + step <= minIdx) {
                compared++
                if (levels.dbfs[i] >= levels.dbfs[i + step]) nonIncreasing++
                i += step
            }
            val monotonicRatio = if (compared > 0) nonIncreasing.toFloat() / compared else 1f

            // 回升：最低点后 250ms 内最大电平
            val reboundFrames = (END_REBOUND_WINDOW_MS / levels.stepMs).coerceAtLeast(1)
            var reboundMax = levels.dbfs[minIdx]
            var reboundAt = minMs
            for (k in 1..reboundFrames) {
                val j = minIdx + k
                if (j >= levels.dbfs.size) break
                if (levels.dbfs[j] > reboundMax) {
                    reboundMax = levels.dbfs[j]
                    reboundAt = levels.startMs + j.toLong() * levels.stepMs
                }
            }
            val rebound = reboundMax - levels.dbfs[minIdx]

            // 近静音段
            val nearSpans = detectNearSilenceSpans(levels).filter {
                approxFileMs in (it.startMs - END_SEARCH_RADIUS_MS)..(it.endMs + END_SEARCH_RADIUS_MS)
            }
            val nearestSpan = nearSpans.minByOrNull { abs(it.minAtMs - approxFileMs) }

            // MFCC/谱通量分位（Q97）
            val acoustic = scanHalfSecondFrames(pcmFile, regionFromMs, regionToMs)
            val fluxThreshold = percentile(acoustic.map { it.flux }.toFloatArray(), END_LOCATE_PERCENTILE)
            val mfccThreshold = percentile(acoustic.map { it.mfccDist }.toFloatArray(), END_LOCATE_PERCENTILE)
            val rmsThreshold = percentile(acoustic.map { it.rmsDb }.toFloatArray(), END_LOCATE_PERCENTILE)
            val nearestAcoustic = acoustic.minByOrNull { abs(it.atMs - minMs) }
            val locateOk = nearestAcoustic != null &&
                (nearestAcoustic.flux >= fluxThreshold ||
                    nearestAcoustic.mfccDist >= mfccThreshold ||
                    nearestAcoustic.rmsDb >= rmsThreshold)

            val decayOk = netDecay >= END_NET_DECAY_DB && monotonicRatio >= 0.6f && rebound >= END_REBOUND_DB

            val chosenFileMs: Long
            val confidence: Confidence
            val reason: String
            val features = linkedMapOf<String, String>()
            features["netDecayDb"] = "%.1f".format(netDecay)
            features["monotonicRatio"] = "%.2f".format(monotonicRatio)
            features["reboundDb"] = "%.1f".format(rebound)
            features["reboundAtMs"] = reboundAt.toString()
            features["minAtMs"] = minMs.toString()
            features["locateOk"] = locateOk.toString()
            features["fluxQ97"] = "%.3f".format(fluxThreshold)
            features["mfccQ97"] = "%.3f".format(mfccThreshold)
            features["rmsQ97"] = "%.1f".format(rmsThreshold)
            features["toleranceMs"] = END_TOLERANCE_MS.toString()

            if (decayOk) {
                chosenFileMs = minMs
                confidence = if (locateOk) Confidence.HIGH else Confidence.MEDIUM
                reason = "能量单调衰减 净降${"%.1f".format(netDecay)}dB(非升${"%.0f".format(monotonicRatio * 100)}%) + 0.25s内回升${"%.1f".format(rebound)}dB"
                features["mode"] = "decay+rebound"
            } else if (nearestSpan != null) {
                chosenFileMs = nearestSpan.minAtMs
                confidence = if (locateOk) Confidence.HIGH else Confidence.MEDIUM
                reason = "近静音段(${nearestSpan.durationMs}ms, 最低${"%.1f".format(nearestSpan.minDbfs)}dBFS)内电平最低点"
                features["mode"] = "near-silence"
                features["nearSilenceMs"] = nearestSpan.durationMs.toString()
                features["nearSilenceMinDbfs"] = "%.1f".format(nearestSpan.minDbfs)
            } else {
                return none(
                    "无单调衰减(净降${"%.1f".format(netDecay)}dB<${END_NET_DECAY_DB}dB 或 无≥${END_REBOUND_DB}dB回升)，且无近静音段",
                    context, "end", approxMs, episodeId
                )
            }

            val chosenPlayerMs = chosenFileMs - headMs
            if (abs(chosenPlayerMs - approxMs) > END_TOLERANCE_MS) {
                // v3.2.117: 把"最低点/近静音点 vs 端点"的偏差写进日志，便于复盘容差与定位口径
                val nearDev = nearestSpan?.let { it.minAtMs - headMs - approxMs }
                return none(
                    "切点${chosenPlayerMs}ms 超出±${END_TOLERANCE_MS}ms容差(模式=${features["mode"]}，" +
                        "最低点偏离=${chosenPlayerMs - approxMs}ms" +
                        (if (nearDev != null) "，近静音最低点偏离=${nearDev}ms" else "") + ")",
                    context, "end", approxMs, episodeId
                )
            }
            val decision = BoundaryDecision(
                boundaryMs = chosenPlayerMs,
                confidence = confidence,
                reason = reason + if (locateOk) " + Q${END_LOCATE_PERCENTILE.toInt()}定位" else "",
                features = features,
                noneReason = null
            )
            log(context, "终点判定: approx=${approxMs}ms → boundary=${chosenPlayerMs}ms 置信度=${confidence.cn} 原因=${decision.reason} 特征=$features for episode=$episodeId")
            return decision
        } catch (e: Throwable) {
            return none("异常: ${e.javaClass.simpleName}: ${e.message}", context, "end", approxMs, episodeId)
        }
    }

    // =====================================================================
    // 标注即时特征（供长按菜单写 feat_json）
    // =====================================================================

    /** 单点特征（谷深/落差/通量与 MFCC 分位/数字静音孔/近静音），用于 feat_json */
    fun pointFeatures(pcmFile: File?, atMs: Long, head: HeadMeasurement): Map<String, String> {
        val out = linkedMapOf<String, String>()
        if (pcmFile == null || !pcmFile.exists()) {
            out["available"] = "false"
            out["reason"] = "无PCM"
            return out
        }
        try {
            val atFileMs = playerToFileMs(atMs, head.headMs)
            val levels = readLevels(pcmFile, atFileMs - 3000, atFileMs + 3000)
            if (levels.dbfs.isEmpty()) {
                out["available"] = "false"
                out["reason"] = "电平序列为空"
                return out
            }
            out["available"] = "true"
            val idx = (((atFileMs - levels.startMs) / levels.stepMs).toInt()).coerceIn(0, levels.dbfs.size - 1)
            out["rmsDb"] = "%.1f".format(levels.dbfs[idx])
            val holes = detectDigitalSilenceHoles(levels)
            val hole = holes.minByOrNull { abs(it.startMs - atFileMs) }
            out["digitalHole"] = if (hole != null) "true" else "false"
            if (hole != null) {
                out["holeMs"] = hole.durationMs.toString()
                out["holeMinDbfs"] = "%.1f".format(hole.minDbfs)
            }
            val near = detectNearSilenceSpans(levels).minByOrNull { abs(it.minAtMs - atFileMs) }
            out["nearSilence"] = if (near != null) "true" else "false"
            if (near != null) {
                out["nearSilenceMs"] = near.durationMs.toString()
                out["nearSilenceMinDbfs"] = "%.1f".format(near.minDbfs)
            }
            // 谷深/落差：点前 300ms 与点的电平差
            val back = (idx - 30).coerceAtLeast(0)
            out["valleyDepthDb"] = "%.1f".format(levels.dbfs[back] - levels.dbfs[idx])
            // 0.5 秒帧的谱通量/MFCC/RMS 分位
            val acoustic = scanHalfSecondFrames(pcmFile, atFileMs - 3000, atFileMs + 3000)
            if (acoustic.isNotEmpty()) {
                val flux = acoustic.map { it.flux }.toFloatArray()
                val mfcc = acoustic.map { it.mfccDist }.toFloatArray()
                val rms = acoustic.map { it.rmsDb }.toFloatArray()
                val nearest = acoustic.minByOrNull { abs(it.atMs - atFileMs) }
                out["flux"] = "%.3f".format(nearest?.flux ?: 0f)
                out["fluxQ95"] = "%.3f".format(percentile(flux, START_LOCATE_PERCENTILE))
                out["fluxQ97"] = "%.3f".format(percentile(flux, END_LOCATE_PERCENTILE))
                out["mfccDist"] = "%.3f".format(nearest?.mfccDist ?: 0f)
                out["mfccQ97"] = "%.3f".format(percentile(mfcc, END_LOCATE_PERCENTILE))
                out["rmsQ95"] = "%.1f".format(percentile(rms, START_LOCATE_PERCENTILE))
                out["f0"] = "%.0f".format(nearest?.f0 ?: 0f)
            }
            // 是否有声学接缝（谷/落差≥10dB 或 数字静音孔）
            val drop = (out["valleyDepthDb"]?.toFloatOrNull() ?: 0f)
            out["hasSeam"] = ((drop >= START_DROP_DB) || hole != null).toString()
            return out
        } catch (e: Throwable) {
            out["available"] = "false"
            out["reason"] = "计算异常: ${e.javaClass.simpleName}"
            return out
        }
    }

    /** map → JSON 字符串（feat_json 落库用） */
    fun toJson(map: Map<String, String>): String {
        val sb = StringBuilder("{")
        var first = true
        for ((k, v) in map) {
            if (!first) sb.append(",")
            first = false
            sb.append("\"").append(k.replace("\"", "\\\"")).append("\":\"")
                .append(v.replace("\"", "\\\"")).append("\"")
        }
        sb.append("}")
        return sb.toString()
    }

    // =====================================================================
    // 工具
    // =====================================================================

    private fun none(
        reason: String,
        context: Context?,
        kind: String,
        approxMs: Long,
        episodeId: String
    ): BoundaryDecision {
        log(context, "判定: boundary=none kind=$kind approx=${approxMs}ms 原因=$reason for episode=$episodeId")
        return BoundaryDecision(null, Confidence.LOW, "boundary=none", emptyMap(), reason)
    }

    /** 10ms 帧序列上的谱通量序列（与 levels 对齐，短窗 FFT 1024/步长 10ms） */
    private fun fluxSeries(pcmFile: File, fromMs: Long, toMs: Long, levels: LevelSeries): FloatArray {
        val samples = readSamples(pcmFile, fromMs, toMs) ?: return FloatArray(levels.dbfs.size)
        val n = 1024
        val hop = SAMPLE_RATE * FINE_STEP_MS / 1000
        if (samples.size < n) return FloatArray(levels.dbfs.size)
        val count = min(levels.dbfs.size, (samples.size - n) / hop + 1)
        val out = FloatArray(count)
        var prev: FloatArray? = null
        for (i in 0 until count) {
            val mag = magnitudeSpectrum(samples, i * hop, n)
            val p = prev
            if (p != null) {
                var acc = 0f
                var total = 0f
                for (b in 1 until min(mag.size, p.size)) {
                    val d = mag[b] - p[b]
                    if (d > 0f) acc += d
                    total += mag[b]
                }
                out[i] = if (total > 0f) acc / total else 0f
            }
            prev = mag
        }
        return out
    }

    private fun fluxSeriesIndex(flux: FloatArray, levels: LevelSeries, levelIdx: Int): Int {
        if (flux.isEmpty()) return -1
        return levelIdx.coerceIn(0, flux.size - 1)
    }

    /** 分位值（0~100），空数组返回 0 */
    fun percentile(values: FloatArray, p: Float): Float {
        if (values.isEmpty()) return 0f
        val sorted = values.sortedArray()
        val idx = ((p / 100f) * (sorted.size - 1)).roundToInt().coerceIn(0, sorted.size - 1)
        return sorted[idx]
    }
}
