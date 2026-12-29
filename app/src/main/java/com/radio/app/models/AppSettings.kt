package com.radio.app.models

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import org.json.JSONArray

class AppSettings private constructor() {

    companion object {
        private const val PREFS_NAME = "radio_app_settings"

        const val AI_MODEL_WENXIN = "wenxin"
        const val AI_MODEL_DEEPSEEK = "deepseek"
        const val AI_MODEL_QWEN = "qwen"
        const val AI_MODEL_FUNASR = "funasr"
        const val AI_MODEL_WHISPER = "whisper"
        const val AI_MODEL_JIU_AI_TING = "jiu-ai-ting"
        const val AI_MODEL_MNN_LLM = "mnn-llm"
        const val AI_MODEL_AUDIO_VAD = "audio-vad"  // v2.4.95: Silero VAD + YAMNet 双模型音频分段

        const val ASR_BAIDU = "baidu"
        const val ASR_FUNASR = "funasr"
        const val ASR_WHISPER = "whisper"
        const val ASR_VOSK = "vosk"

        const val THEME_DARK = "dark"
        const val THEME_FRESH = "fresh"
        const val THEME_CLASSIC = "classic"
        const val THEME_MINIMAL = "minimal"
        const val THEME_CUSTOM = "custom"

        const val SUBTITLE_SMALL = "small"
        const val SUBTITLE_MEDIUM = "medium"
        const val SUBTITLE_LARGE = "large"
        const val LANG_CN = "zh-CN"
        const val LANG_EN = "en-US"

        const val SPLIT_MODE_NONE = "none"
        const val SPLIT_MODE_HORIZONTAL = "horizontal"
        const val SPLIT_MODE_VERTICAL = "vertical"

        // [就AI听] 关键词管理：独立存储于 keyword_prefs，逗号分隔
        const val KEYWORD_PREFS_NAME = "keyword_prefs"
        const val KEY_DRY_KEYWORDS = "dry_keywords"
        const val KEY_WATER_KEYWORDS = "water_keywords"
        // [就AI听] 水货分段开头/结尾组合：JSON 数组，元素为 {"start":"...","end":"..."}
        const val KEY_WATER_COMBINATIONS = "water_combinations"
        val DEFAULT_DRY_KEYWORDS = listOf(
            "新闻", "天气", "交通", "提醒", "朋友", "大家", "我们", "现在", "今天", "时间", "时候"
        )
        val DEFAULT_WATER_KEYWORDS = listOf(
            "广告", "赞助", "音乐", "歌曲", "休息", "稍后", "回来"
        )

        @Volatile
        private var instance: AppSettings? = null

        fun getInstance(context: Context): AppSettings {
            return instance ?: synchronized(this) {
                instance ?: AppSettings().also {
                    it.load(context)
                    instance = it
                }
            }
        }
    }

    var aiModel: String = AI_MODEL_JIU_AI_TING
    // v3.0.1: 默认字幕生成方案改为本地 Whisper Tiny
    var asrProvider: String = "whisper-local"
    var voskModelDir: String = ""  // [v2.0.61] Issue 6 Fix: Save selected Vosk model directory name
    var whisperModelDir: String = "whisper-tiny"  // [v2.2.9] 默认 Whisper Tiny
    // [v2.0.50] Issue 3 Fix: Track Whisper crash count to permanently disable after 2 crashes
    var whisperCrashCount: Int = 0
    var forceVoskUntil: Long = 0  // [v2.2.8] Force Vosk after Whisper crashes (timestamp until which to skip Whisper)
    var uiTheme: String = THEME_DARK
    var subtitleSize: String = SUBTITLE_MEDIUM
    var subtitleLanguage: String = LANG_CN
    var voiceLanguage: String = LANG_CN
    var splitMode: String = SPLIT_MODE_NONE
    var customColors: CustomColors = CustomColors()
    var keywordConfig: KeywordConfig = KeywordConfig()
    // [就AI听] 关键词管理：存储于 keyword_prefs（逗号分隔），与 KeywordConfig 相互独立
    private var dryKeywordList: MutableList<String> = DEFAULT_DRY_KEYWORDS.toMutableList()
    private var waterKeywordList: MutableList<String> = DEFAULT_WATER_KEYWORDS.toMutableList()
    // [就AI听] 水货分段开头/结尾组合：存储于 keyword_prefs（JSON 数组），默认为空
    private var waterCombinationList: MutableList<WaterCombination> = mutableListOf()
    var preloadCache: Boolean = false
    var preloadCacheCount: Int = 10
    var enablePreprocessing: Boolean = false  // v2.4.95: Default off, controls PCM pre-decode
    var enablePreGenerateSubtitles: Boolean = false  // v2.4.96: Independent toggle for pre-generating subtitles (default off)
    // v2.4.149: Whether patrol should generate full PCM files (default true to preserve existing behavior).
    var patrolGenerateFullPcm: Boolean = true
    // v2.4.176: Whether patrol should pre-segment episodes that already have full PCM (default true).
    var enablePreSegment: Boolean = true
    // v2.4.149: Max total PCM cache size in GB before automatic cleanup (default 5GB).
    var pcmCacheMaxSizeGb: Float = 5.0f
    // v2.4.175: Max total pre-cache audio cache size in GB before automatic cleanup (default 10GB).
    var precacheCacheMaxSizeGb: Float = 10.0f
    var preprocessingCount: Int = 1
    var audioFocus: Boolean = true
    var continuousPlay: Boolean = true

    // v3.2.93: 延播 5 分钟——节目播完后取时间上紧邻的下一档节目，若它是"不喜欢"，
    // 自动接它的前 5 分钟；到点后按播放计划接下一个喜欢的节目。
    var delayPlayNext5Min: Boolean = true
    // v3.2.97: 延播缓存下载方式 partial=A 部分下载（默认，省流量）, full=D 整档下载
    var delayPlayDownloadMode: String = "partial"
    var autoSkipWater: Boolean = true
    var autoDownload: Boolean = false
    var autoCache: Boolean = false
    var savePlaybackPosition: Boolean = true
    var rememberLastEpisode: Boolean = true
    var wifiOnlyPreCache: Boolean = true
    var notificationStyle: String = "compact"
    var skipSeconds: Int = 15
    var dislikedEpisodes: MutableList<String> = mutableListOf()
    var stationPlayCount: MutableMap<String, Int> = mutableMapOf()
    var lastSelectedDate: String = ""
    var lastSelectedStationId: String = ""
    var pinduoduoDetectionInterval: Int = 5  // [v2.1.2] seconds, default 5
    var subtitleScrollPauseSeconds: Int = 10  // [v2.4.9] seconds, default 10
    // [v2.4.14] Episodes marked as "no preprocessing needed" (skip subtitle pre-generation)
    var noPreprocessEpisodes: MutableSet<String> = mutableSetOf()
    // v3.1.2: 用户手动取消"无需预处理"的节目集合，自动标记时跳过这些节目
    var manuallyUnmarkedNoPreprocess: MutableSet<String> = mutableSetOf()
    // v3.2.124: 自动标记来源单独记账（按 WorkdayCalendar 判定写入），规则切换时只重判这一部分，
    // 手动标记/手动取消一律不动。noPreprocessEpisodes 仍是 26 处读取方的唯一入口，保持兼容。
    var autoMarkedNoPreprocess: MutableSet<String> = mutableSetOf()
    // v3.2.124: 用户手动标记（长按菜单）的节目集合，自动规则永远不覆盖、不删除
    var manuallyMarkedNoPreprocess: MutableSet<String> = mutableSetOf()

    /** Gson 安全访问：确保字段不为 null */
    fun safeSubtitleSize(): String = subtitleSize ?: SUBTITLE_MEDIUM
    fun safeSubtitleLanguage(): String = subtitleLanguage ?: LANG_CN
    fun safeVoiceLanguage(): String = voiceLanguage ?: LANG_CN
    fun safeUiTheme(): String = uiTheme ?: THEME_DARK
    fun safeAiModel(): String = aiModel ?: AI_MODEL_JIU_AI_TING
    fun safeAsrProvider(): String = asrProvider ?: "whisper-local"
    fun safeSplitMode(): String = splitMode ?: SPLIT_MODE_NONE

    /**
     * v2.0.97 - Reload ASR provider and Vosk model dir from SharedPreferences.
     * SubtitleGeneratorService runs in a separate process (:subtitle), whose AppSettings
     * singleton is loaded once at process start and never refreshed. When user changes ASR
     * engine in UI process, the subtitle process's singleton is stale. This method re-reads
     * the latest values from SharedPreferences.
     */
    fun reloadAsrSettings(context: Context) {
        // [v2.4.0] Force reload from disk — SharedPreferences doesn't sync across processes
        // (UI process writes, :subtitle process has stale cache). The broadcast handler writes
        // to this process's prefs, but if the broadcast wasn't received, we need to force-read.
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_MULTI_PROCESS)
        prefs.all  // Force access to trigger reload
        asrProvider = prefs.getString("asr_provider", "whisper-local") ?: "whisper-local"
        voskModelDir = prefs.getString("vosk_model_dir", "") ?: ""
        whisperModelDir = prefs.getString("whisper_model_dir", "whisper-tiny") ?: "whisper-tiny"  // [v2.2.9]
        // [v2.1.2] Also reload pinduoduo detection interval for RadioPlaybackService
        pinduoduoDetectionInterval = prefs.getInt("pinduoduo_detection_interval", 5)
    }

    private fun load(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_MULTI_PROCESS)
        aiModel = prefs.getString("ai_model", AI_MODEL_JIU_AI_TING) ?: AI_MODEL_JIU_AI_TING
        asrProvider = prefs.getString("asr_provider", "whisper-local") ?: "whisper-local"
        voskModelDir = prefs.getString("vosk_model_dir", "") ?: ""  // [v2.0.61] Issue 6
        whisperModelDir = prefs.getString("whisper_model_dir", "whisper-tiny") ?: "whisper-tiny"  // [v2.2.9]
        whisperCrashCount = prefs.getInt("whisper_crash_count", 0)  // [v2.0.50]
        forceVoskUntil = prefs.getLong("force_vosk_until", 0)  // [v2.2.8]
        uiTheme = prefs.getString("ui_theme", THEME_DARK) ?: THEME_DARK
        preloadCache = prefs.getBoolean("preload_cache", false)
        preloadCacheCount = prefs.getInt("preload_cache_count", 10)
        autoCache = prefs.getBoolean("auto_cache", false)
        enablePreprocessing = prefs.getBoolean("enable_preprocessing", false)  // v2.4.96: Default off
        enablePreGenerateSubtitles = prefs.getBoolean("enable_pre_generate_subtitles", false)  // v2.4.96: Default off
        patrolGenerateFullPcm = prefs.getBoolean("patrol_generate_full_pcm", true)  // v2.4.149
        enablePreSegment = prefs.getBoolean("enable_pre_segment", true)  // v2.4.176
        pcmCacheMaxSizeGb = prefs.getFloat("pcm_cache_max_size_gb", 5.0f)  // v2.4.149
        precacheCacheMaxSizeGb = prefs.getFloat("precache_cache_max_size_gb", 10.0f)  // v2.4.175
        preprocessingCount = prefs.getInt("preprocessing_count", 1)
        audioFocus = prefs.getBoolean("audio_focus", true)
        continuousPlay = prefs.getBoolean("continuous_play", true)
        delayPlayNext5Min = prefs.getBoolean("delay_play_next_5min", true)
        delayPlayDownloadMode = prefs.getString("delay_play_download_mode", "partial") ?: "partial"
        savePlaybackPosition = prefs.getBoolean("save_playback_position", true)
        rememberLastEpisode = prefs.getBoolean("remember_last_episode", true)
        wifiOnlyPreCache = prefs.getBoolean("wifi_only_precache", true)
        notificationStyle = prefs.getString("notification_style", "compact") ?: "compact"
        skipSeconds = prefs.getInt("skip_seconds", 15)
        splitMode = prefs.getString("split_mode", SPLIT_MODE_NONE) ?: SPLIT_MODE_NONE

        val dislikedJson = prefs.getString("disliked_episodes", "[]") ?: "[]"
        try {
            val arr = JSONArray(dislikedJson)
            dislikedEpisodes.clear()
            for (i in 0 until arr.length()) {
                dislikedEpisodes.add(arr.getString(i))
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // 加载上次选择的日期和电台
        lastSelectedDate = prefs.getString("last_selected_date", "") ?: ""
        lastSelectedStationId = prefs.getString("last_selected_station_id", "") ?: ""
        pinduoduoDetectionInterval = prefs.getInt("pinduoduo_detection_interval", 5)  // [v2.1.2]
        subtitleScrollPauseSeconds = prefs.getInt("subtitle_scroll_pause_seconds", 10)  // [v2.4.9]
        // [v2.4.14] Load no-preprocess episodes
        try {
            val npJson = prefs.getString("no_preprocess_episodes", "[]") ?: "[]"
            val npArr = JSONArray(npJson)
            noPreprocessEpisodes.clear()
            for (i in 0 until npArr.length()) {
                noPreprocessEpisodes.add(npArr.getString(i))
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        // v3.1.2: Load manually unmarked no-preprocess episodes
        try {
            val muJson = prefs.getString("manually_unmarked_no_preprocess", "[]") ?: "[]"
            val muArr = JSONArray(muJson)
            manuallyUnmarkedNoPreprocess.clear()
            for (i in 0 until muArr.length()) {
                manuallyUnmarkedNoPreprocess.add(muArr.getString(i))
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        // v3.2.124: Load auto-marked / manually-marked provenance sets
        try {
            val autoArr = JSONArray(prefs.getString("auto_marked_no_preprocess", "[]") ?: "[]")
            autoMarkedNoPreprocess.clear()
            for (i in 0 until autoArr.length()) autoMarkedNoPreprocess.add(autoArr.getString(i))
            val manualArr = JSONArray(prefs.getString("manually_marked_no_preprocess", "[]") ?: "[]")
            manuallyMarkedNoPreprocess.clear()
            for (i in 0 until manualArr.length()) manuallyMarkedNoPreprocess.add(manualArr.getString(i))
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // 加载播放次数
        val playCountJson = prefs.getString("station_play_count", "{}") ?: "{}"
        try {
            val obj = org.json.JSONObject(playCountJson)
            stationPlayCount.clear()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                stationPlayCount[key] = obj.getInt(key)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // [就AI听] 加载关键词管理（独立文件 keyword_prefs，逗号分隔）
        loadKeywordPrefs(context)
    }

    /**
     * [就AI听] 从 keyword_prefs 读取干货/水货关键词（逗号分隔）。
     * 首次使用（无值）时使用默认关键词。
     */
    private fun loadKeywordPrefs(context: Context) {
        val prefs = context.getSharedPreferences(KEYWORD_PREFS_NAME, Context.MODE_PRIVATE)
        dryKeywordList = parseCsvKeywords(prefs.getString(KEY_DRY_KEYWORDS, null))
            ?: DEFAULT_DRY_KEYWORDS.toMutableList()
        waterKeywordList = parseCsvKeywords(prefs.getString(KEY_WATER_KEYWORDS, null))
            ?: DEFAULT_WATER_KEYWORDS.toMutableList()
        // [就AI听] 加载水货分段开头/结尾组合（JSON 数组，Gson 反序列化）
        loadWaterCombinations(context)
    }

    /** [就AI听] 从 keyword_prefs 读取水货分段组合（JSON 数组） */
    private fun loadWaterCombinations(context: Context) {
        val prefs = context.getSharedPreferences(KEYWORD_PREFS_NAME, Context.MODE_PRIVATE)
        val json = prefs.getString(KEY_WATER_COMBINATIONS, "[]") ?: "[]"
        waterCombinationList = try {
            val type = object : com.google.gson.reflect.TypeToken<List<WaterCombination>>() {}.type
            val list: List<WaterCombination>? = com.google.gson.Gson().fromJson(json, type)
            list?.toMutableList() ?: mutableListOf()
        } catch (e: Exception) {
            e.printStackTrace()
            mutableListOf()
        }
    }

    private fun parseCsvKeywords(csv: String?): MutableList<String>? {
        if (csv == null) return null  // 未设置过，交由调用方使用默认值
        val list = mutableListOf<String>()
        if (csv.isBlank()) return list
        val parts = csv.split("[,，]".toRegex())
        for (part in parts) {
            val trimmed = part.trim()
            if (trimmed.isNotEmpty()) list.add(trimmed)
        }
        return list
    }

    /** [就AI听] 获取干货关键词列表 */
    fun getDryKeywords(): List<String> = dryKeywordList.toList()

    /** [就AI听] 获取水货关键词列表 */
    fun getWaterKeywords(): List<String> = waterKeywordList.toList()

    /**
     * [就AI听] 设置干货关键词并持久化到 keyword_prefs。
     */
    fun setDryKeywords(context: Context, keywords: List<String>) {
        dryKeywordList = keywords.toMutableList()
        saveKeywordPrefs(context)
    }

    /** [就AI听] 设置水货关键词并持久化到 keyword_prefs */
    fun setWaterKeywords(context: Context, keywords: List<String>) {
        waterKeywordList = keywords.toMutableList()
        saveKeywordPrefs(context)
    }

    /** [就AI听] 获取水货分段开头/结尾组合列表 */
    fun getWaterCombinations(): List<Pair<String, String>> {
        return waterCombinationList.map { it.start to it.end }
    }

    /** [就AI听] 设置水货分段开头/结尾组合并持久化到 keyword_prefs（JSON 数组） */
    fun setWaterCombinations(context: Context, combinations: List<Pair<String, String>>) {
        waterCombinationList = combinations.map { WaterCombination(it.first, it.second) }.toMutableList()
        val json = com.google.gson.Gson().toJson(waterCombinationList)
        val prefs = context.getSharedPreferences(KEYWORD_PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_WATER_COMBINATIONS, json).apply()
    }

    private fun saveKeywordPrefs(context: Context) {
        val prefs = context.getSharedPreferences(KEYWORD_PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY_DRY_KEYWORDS, dryKeywordList.joinToString(","))
            .putString(KEY_WATER_KEYWORDS, waterKeywordList.joinToString(","))
            .apply()
    }

    fun save(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_MULTI_PROCESS)
        prefs.edit().apply {
            putString("ai_model", aiModel)
            putString("asr_provider", asrProvider)
            putString("vosk_model_dir", voskModelDir)  // [v2.0.61] Issue 6
            putString("whisper_model_dir", whisperModelDir)  // [v2.2.9]
            putInt("whisper_crash_count", whisperCrashCount)  // [v2.0.50]
            putLong("force_vosk_until", forceVoskUntil)  // [v2.2.8]
            putString("ui_theme", uiTheme)
            putBoolean("preload_cache", preloadCache)
            putInt("preload_cache_count", preloadCacheCount)
            putBoolean("auto_cache", autoCache)
            putBoolean("enable_preprocessing", enablePreprocessing)
            putBoolean("enable_pre_generate_subtitles", enablePreGenerateSubtitles)  // v2.4.96
            putBoolean("patrol_generate_full_pcm", patrolGenerateFullPcm)  // v2.4.149
            putBoolean("enable_pre_segment", enablePreSegment)  // v2.4.176
            putFloat("pcm_cache_max_size_gb", pcmCacheMaxSizeGb)  // v2.4.149
            putFloat("precache_cache_max_size_gb", precacheCacheMaxSizeGb)  // v2.4.175
            putInt("preprocessing_count", preprocessingCount)
            putBoolean("audio_focus", audioFocus)
            putBoolean("continuous_play", continuousPlay)
            putBoolean("delay_play_next_5min", delayPlayNext5Min)
            putString("delay_play_download_mode", delayPlayDownloadMode)
            putBoolean("save_playback_position", savePlaybackPosition)
            putBoolean("remember_last_episode", rememberLastEpisode)
            putBoolean("wifi_only_precache", wifiOnlyPreCache)
            putString("notification_style", notificationStyle)
            putInt("skip_seconds", skipSeconds)
            putString("split_mode", splitMode)
            val arr = JSONArray()
            dislikedEpisodes.forEach { arr.put(it) }
            putString("disliked_episodes", arr.toString())
            val playCountObj = org.json.JSONObject()
            stationPlayCount.forEach { (k, v) -> playCountObj.put(k, v) }
            putString("station_play_count", playCountObj.toString())
            putString("last_selected_date", lastSelectedDate)
            putString("last_selected_station_id", lastSelectedStationId)
            putInt("pinduoduo_detection_interval", pinduoduoDetectionInterval)  // [v2.1.2]
            putInt("subtitle_scroll_pause_seconds", subtitleScrollPauseSeconds)  // [v2.4.9]
            // [v2.4.14] Save no-preprocess episodes
            val npArr = JSONArray()
            for (ep in noPreprocessEpisodes) npArr.put(ep)
            putString("no_preprocess_episodes", npArr.toString())
            // v3.1.2: Save manually unmarked no-preprocess episodes
            val muArr = JSONArray()
            for (ep in manuallyUnmarkedNoPreprocess) muArr.put(ep)
            putString("manually_unmarked_no_preprocess", muArr.toString())
            // v3.2.124: Save provenance sets
            val autoArr = JSONArray()
            for (ep in autoMarkedNoPreprocess) autoArr.put(ep)
            putString("auto_marked_no_preprocess", autoArr.toString())
            val manualArr = JSONArray()
            for (ep in manuallyMarkedNoPreprocess) manualArr.put(ep)
            putString("manually_marked_no_preprocess", manualArr.toString())
            apply()
        }
    }

    // [v2.4.14] Toggle "no preprocessing needed" for an episode. Returns true if now marked.
    fun toggleNoPreprocess(context: Context, episodeId: String): Boolean {
        val nowMarked = if (noPreprocessEpisodes.contains(episodeId)) {
            noPreprocessEpisodes.remove(episodeId)
            // v3.1.2: 用户手动取消"无需预处理"，记录到手动取消集合，防止自动重新标记
            manuallyUnmarkedNoPreprocess.add(episodeId)
            // v3.2.124: 手动取消优先——从自动/手动来源集合中都移除，规则重判不得再打回
            autoMarkedNoPreprocess.remove(episodeId)
            manuallyMarkedNoPreprocess.remove(episodeId)
            false
        } else {
            noPreprocessEpisodes.add(episodeId)
            // v3.1.2: 用户手动标记"无需预处理"，从手动取消集合中移除
            manuallyUnmarkedNoPreprocess.remove(episodeId)
            // v3.2.124: 记为手动标记，规则切换时一律不动
            manuallyMarkedNoPreprocess.add(episodeId)
            autoMarkedNoPreprocess.remove(episodeId)
            true
        }
        persistNoPreprocess(context)
        return nowMarked
    }

    fun isNoPreprocess(episodeId: String): Boolean = noPreprocessEpisodes.contains(episodeId)

    /**
     * v3.1.2: 检查节目是否被用户手动取消了"无需预处理"标记。
     * 自动标记（如周末节目）应跳过这些节目。
     */
    fun isManuallyUnmarkedNoPreprocess(episodeId: String): Boolean =
        manuallyUnmarkedNoPreprocess.contains(episodeId)

    /**
     * v2.4.138: Mark an episode as "no preprocessing needed" without toggling.
     * v3.2.124: 改为按"手动标记"处理（保留给需要显式人工标记的调用方）；
     * 自动规则改用 [markAutoNoPreprocessBatch]，两者来源分开记账。
     */
    fun markNoPreprocess(context: Context, episodeId: String) {
        if (manuallyUnmarkedNoPreprocess.contains(episodeId)) {
            Log.d("AppSettings", "markNoPreprocess: SKIP $episodeId — user manually unmarked")
            return
        }
        noPreprocessEpisodes.add(episodeId)
        manuallyMarkedNoPreprocess.add(episodeId)
        autoMarkedNoPreprocess.remove(episodeId)
        persistNoPreprocess(context)
    }

    /**
     * v3.2.124: 按 WorkdayCalendar 规则自动标记「无需预处理」。
     * 只写 auto 来源集合 + 主集合；用户手动取消/手动标记的节目一律跳过。
     * @return 本次新增标记的数量
     */
    @Synchronized
    fun markAutoNoPreprocessBatch(context: Context, episodeIds: Collection<String>): Int {
        var added = 0
        for (id in episodeIds) {
            if (id.isBlank()) continue
            if (manuallyUnmarkedNoPreprocess.contains(id)) {
                Log.d("AppSettings", "markAutoNoPreprocessBatch: SKIP $id — user manually unmarked")
                continue
            }
            if (manuallyMarkedNoPreprocess.contains(id)) continue
            if (!autoMarkedNoPreprocess.contains(id)) {
                autoMarkedNoPreprocess.add(id)
                added++
            }
            noPreprocessEpisodes.add(id)
        }
        if (added > 0) persistNoPreprocess(context)
        return added
    }

    /** v3.2.125: 同 [reconcileAutoNoPreprocess]，但只重判给定这批节目。 */
    @Synchronized
    fun reconcileAutoNoPreprocessForIds(context: Context, episodeIds: Collection<String>): Int {
        var removed = 0
        for (id in episodeIds) {
            if (id.isBlank() || !autoMarkedNoPreprocess.contains(id)) continue
            val date = dateOfEpisodeId(id) ?: continue
            if (!com.radio.app.utils.WorkdayCalendar.isNonWorkday(date)) {
                autoMarkedNoPreprocess.remove(id)
                if (!manuallyMarkedNoPreprocess.contains(id) &&
                    !manuallyUnmarkedNoPreprocess.contains(id)
                ) {
                    noPreprocessEpisodes.remove(id)
                }
                removed++
            }
        }
        if (removed > 0) persistNoPreprocess(context)
        return removed
    }

    /** v3.2.125: 全量重判的汇总（用于一行日志，不逐条刷）。 */
    data class AutoReconcileStats(val scanned: Int, val added: Int, val removed: Int)

    /**
     * v3.2.125: 节假日表扩展到 2016–2027 后，对存量节目做一次全量重判。
     * 只处理表内年份、非虚拟条目；手动标记/手动取消一律跳过。
     *  - 非工作日且未标记 → 新增自动标记；
     *  - 工作日且带自动标记 → 取消自动标记；
     *  - 工作日但带"旧版周六周日自动标记"（无来源登记）→ 一并取消（存量纠正）。
     * 返回汇总供调用方打一行日志。
     */
    @Synchronized
    fun reconcileAllAutoNoPreprocess(
        context: Context,
        candidates: List<Pair<String, String>>
    ): AutoReconcileStats {
        var scanned = 0
        var added = 0
        var removed = 0
        var changed = false
        for ((id, date) in candidates) {
            if (id.isBlank() || date.length < 10) continue
            val year = date.substring(0, 4).toIntOrNull() ?: continue
            if (!com.radio.app.utils.WorkdayCalendar.hasYear(year)) continue
            if (com.radio.app.utils.VirtualSchedule.isVirtualId(id)) continue
            scanned++
            if (manuallyMarkedNoPreprocess.contains(id) || manuallyUnmarkedNoPreprocess.contains(id)) continue
            val nonWorkday = com.radio.app.utils.WorkdayCalendar.isNonWorkday(date)
            val inAuto = autoMarkedNoPreprocess.contains(id)
            val marked = noPreprocessEpisodes.contains(id)
            if (nonWorkday) {
                if (!marked) {
                    noPreprocessEpisodes.add(id)
                    autoMarkedNoPreprocess.add(id)
                    added++
                    changed = true
                } else if (!inAuto) {
                    // 存量里已存在的标记补登记为自动来源（不改变当前可见状态）
                    autoMarkedNoPreprocess.add(id)
                    changed = true
                }
            } else if (inAuto) {
                autoMarkedNoPreprocess.remove(id)
                changed = true
                if (marked) {
                    noPreprocessEpisodes.remove(id)
                    removed++
                }
            } else if (marked && isWeekendDate(date)) {
                // 旧版只按周六周日自动打标记且无来源登记：调休上班日必须纠正
                noPreprocessEpisodes.remove(id)
                removed++
                changed = true
            }
        }
        if (changed) persistNoPreprocess(context)
        return AutoReconcileStats(scanned, added, removed)
    }

    private fun isWeekendDate(date: String): Boolean {
        return try {
            val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
            fmt.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
            fmt.isLenient = false
            val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("Asia/Shanghai"))
            cal.time = fmt.parse(date) ?: return false
            val dow = cal.get(java.util.Calendar.DAY_OF_WEEK)
            dow == java.util.Calendar.SATURDAY || dow == java.util.Calendar.SUNDAY
        } catch (_: Exception) {
            false
        }
    }

    private fun dateOfEpisodeId(id: String): String? {
        return Regex("(\\d{4}-\\d{2}-\\d{2})").find(id)?.groupValues?.getOrNull(1)
    }

    private fun persistNoPreprocess(context: Context) {
        val npArr = JSONArray()
        for (ep in noPreprocessEpisodes) npArr.put(ep)
        val muArr = JSONArray()
        for (ep in manuallyUnmarkedNoPreprocess) muArr.put(ep)
        val autoArr = JSONArray()
        for (ep in autoMarkedNoPreprocess) autoArr.put(ep)
        val manualArr = JSONArray()
        for (ep in manuallyMarkedNoPreprocess) manualArr.put(ep)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString("no_preprocess_episodes", npArr.toString())
            .putString("manually_unmarked_no_preprocess", muArr.toString())
            .putString("auto_marked_no_preprocess", autoArr.toString())
            .putString("manually_marked_no_preprocess", manualArr.toString())
            .apply()
    }

    fun addDislikedEpisode(context: Context, episodeId: String, stationId: String? = null, title: String? = null) {
        var changed = false
        if (!dislikedEpisodes.contains(episodeId)) {
            dislikedEpisodes.add(episodeId)
            changed = true
        }
        // 同时存储基于 title 的 key，使 dislike 过滤能跨天匹配同一节目
        if (!stationId.isNullOrBlank() && !title.isNullOrBlank()) {
            val titleKey = "$stationId::$title"
            if (!dislikedEpisodes.contains(titleKey)) {
                dislikedEpisodes.add(titleKey)
                changed = true
            }
        }
        if (changed) save(context)
    }

    fun removeDislikedEpisode(context: Context, episodeId: String) {
        dislikedEpisodes.remove(episodeId)
        save(context)
    }

    fun isDisliked(episodeId: String): Boolean = dislikedEpisodes.contains(episodeId)

    /**
     * 按节目名称判断是否不喜欢（每天这个节目都不喜欢）
     * 兼容《》括号： disliked列表可能有《标题》，但实际标题可能没有《》
     */
    fun isDislikedByTitle(stationId: String?, title: String?): Boolean {
        if (stationId.isNullOrBlank() || title.isNullOrBlank()) return false
        val key = "$stationId::$title"
        if (dislikedEpisodes.contains(key)) return true
        // 尝试去除《》括号后匹配
        val strippedTitle = title.replace(Regex("^《|》$"), "")
        if (strippedTitle != title) {
            val strippedKey = "$stationId::$strippedTitle"
            if (dislikedEpisodes.contains(strippedKey)) return true
        }
        // 尝试添加《》括号后匹配
        val wrappedTitle = "《$title》"
        val wrappedKey = "$stationId::$wrappedTitle"
        if (dislikedEpisodes.contains(wrappedKey)) return true
        // 归一化标题：去除所有标点符号后比较（兼容 ·、-、（）等标点差异）
        // 说明：v2.0.39 的子串模糊匹配过于激进，会把用户喜欢的节目误判为不喜欢。
        // 现改为精确的标点归一化匹配——仅当去掉所有标点后标题完全相同（或仅差「重播」后缀）时才命中。
        val normalizeTitle = { s: String -> s.replace(Regex("[《》·\\-—（）()\\[】【]"), "") }
        val normTitle = normalizeTitle(title)
        val normStrippedTitle = normalizeTitle(strippedTitle)
        for (dislikedKey in dislikedEpisodes) {
            if (!dislikedKey.startsWith("$stationId::")) continue
            val dislikedTitle = dislikedKey.removePrefix("$stationId::")
            val strippedDisliked = dislikedTitle.replace(Regex("^《|》$"), "")
            val normDisliked = normalizeTitle(strippedDisliked)
            if (normDisliked == normTitle || normDisliked == normStrippedTitle) return true
            // 兼容（重播）后缀：disliked 标题去除标点后加上"重播"与当前标题匹配
            if (normDisliked + "重播" == normTitle || normDisliked + "重播" == normStrippedTitle) return true
        }
        return false
    }

    fun toggleDislikedEpisode(context: Context, episode: com.radio.app.models.Episode): Boolean {
        val stationId = episode.stationId ?: return false
        val title = episode.title ?: return false
        val key = "$stationId::$title"
        val epId = episode.id
        // 判断是否已 dislike：title-based key 或 episode ID 任一存在即视为已 dislike
        val isCurrentlyDisliked = dislikedEpisodes.contains(key) || dislikedEpisodes.contains(epId)
        return if (isCurrentlyDisliked) {
            // --- 取消 dislike：移除所有相关 key ---
            // 移除 title-based key 及其变体（有/无《》括号）
            dislikedEpisodes.remove(key)
            val strippedTitle = title.replace(Regex("^《|》$"), "")
            if (strippedTitle != title) {
                val strippedKey = "$stationId::$strippedTitle"
                dislikedEpisodes.remove(strippedKey)
            }
            val wrappedTitle = "《$title》"
            val wrappedKey = "$stationId::$wrappedTitle"
            dislikedEpisodes.remove(wrappedKey)
            // 移除所有模糊匹配的 title-based key
            val toRemove = mutableListOf<String>()
            for (dislikedKey in dislikedEpisodes) {
                if (!dislikedKey.startsWith("$stationId::")) continue
                val dislikedTitle = dislikedKey.removePrefix("$stationId::")
                val strippedDisliked = dislikedTitle.replace(Regex("^《|》$"), "")
                if (strippedDisliked == title || strippedDisliked == strippedTitle) {
                    toRemove.add(dislikedKey)
                }
            }
            dislikedEpisodes.removeAll(toRemove)
            // 同时移除 episode ID（精确匹配）
            dislikedEpisodes.remove(epId)
            save(context)
            false
        } else {
            // --- 设置 dislike：同时存储 title-based key 和 episode ID ---
            dislikedEpisodes.add(key)       // title-based key，跨天匹配同一节目
            dislikedEpisodes.add(epId)      // episode ID，精确匹配当天那一集
            save(context)
            // 同时保存到 all_episodes 持久化存储，确保 dislike 筛选能跨天找到该节目
            if (!episode.audioUrl.isNullOrBlank()) {
                try {
                    val prefs = context.getSharedPreferences("all_episodes", android.content.Context.MODE_PRIVATE)
                    prefs.edit().putString(episode.audioUrl, com.google.gson.Gson().toJson(episode)).apply()
                } catch (e: Exception) { /* ignore */ }
            }
            true
        }
    }

    fun incrementStationPlayCount(context: Context, stationId: String) {
        val count = stationPlayCount.getOrDefault(stationId, 0) + 1
        stationPlayCount[stationId] = count
        save(context)
    }

    fun getStationPlayCount(stationId: String): Int {
        return stationPlayCount.getOrDefault(stationId, 0)
    }

    data class CustomColors(
        var primary: String = "#0f3460",
        var accent: String = "#e94560",
        var background: String = "#1a1a2e",
        var text: String = "#eaeaea",
        var card: String = "#16213e",
        var border: String = "#0f3460",
        var success: String = "#4ecca3",
        var warning: String = "#f4d03f"
    )

    data class KeywordConfig(
        var dryKeywords: MutableList<String> = mutableListOf("新闻", "资讯", "报道", "访谈", "评论"),
        var waterKeywords: MutableList<String> = mutableListOf("广告", "音乐", "歌曲", "休息"),
        var contentDryKeywords: MutableList<String> = mutableListOf(),
        var contentWaterKeywords: MutableList<String> = mutableListOf(),
        var dryLogic: String = "or",
        var waterLogic: String = "or",
        var contentDryLogic: String = "or",
        var contentWaterLogic: String = "or"
    )

    /** [就AI听] 水货分段开头/结尾组合（Gson 序列化为 {"start":"...","end":"..."}） */
    data class WaterCombination(
        var start: String = "",
        var end: String = ""
    )
}
