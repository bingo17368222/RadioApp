package com.radio.app.network

import android.util.Log
import com.radio.app.models.Episode
import com.radio.app.models.SearchResult
import com.radio.app.models.Transcript
import com.radio.app.models.VoiceSegment
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class EpisodeApiService private constructor() {

    companion object {
        private const val TAG = "EpisodeApiService"
        private const val API_BASE = "https://pubmod.hntv.tv/program"
        private const val SIGN_KEY = "6ca114a836ac7d73"

        @Volatile
        private var instance: EpisodeApiService? = null

        fun getInstance(): EpisodeApiService {
            return instance ?: synchronized(this) {
                instance ?: EpisodeApiService().also { instance = it }
            }
        }

        val CID_TO_STATION = mapOf(
            1 to "henan-news", 2 to "henan-economy", 3 to "henan-traffic",
            4 to "henan-opera", 5 to "henan-music", 6 to "henan-rural",
            7 to "henan-myradio", 8 to "henan-private-car", 9 to "henan-edu",
            10 to "henan-info", 11 to "henan-bigradio"
        )

        val STATION_TO_CID = CID_TO_STATION.entries.associate { (k, v) -> v to k }

        val STATION_STREAM_URLS = mapOf(
            "henan-news" to "https://stream.hndt.com/live/xinwen/playlist.m3u8",
            "henan-economy" to "https://stream.hndt.com/live/jingji/playlist.m3u8",
            "henan-traffic" to "https://stream.hndt.com/live/jiaotong/playlist.m3u8",
            "henan-opera" to "https://stream.hndt.com/live/yule/playlist.m3u8",
            "henan-music" to "https://stream.hndt.com/live/yinyue/playlist.m3u8",
            "henan-rural" to "https://stream.hndt.com/live/nongcun/playlist.m3u8",
            "henan-myradio" to "https://stream.hndt.com/live/yingshi/playlist.m3u8",
            "henan-private-car" to "https://stream.hndt.com/live/sijiache/playlist.m3u8",
            "henan-edu" to "https://stream.hndt.com/live/jiaoyu/playlist.m3u8",
            "henan-info" to "https://stream.hndt.com/live/leling/playlist.m3u8",
            "henan-bigradio" to "https://stream.hndt.com/live/gudian/playlist.m3u8"
        )

        fun getStationName(stationId: String): String {
            return when (stationId) {
                "henan-news" -> "河南新闻广播"
                "henan-economy" -> "河南经济广播"
                "henan-traffic" -> "河南交通广播"
                "henan-opera" -> "河南戏曲广播"
                "henan-music" -> "河南音乐广播"
                "henan-rural" -> "大象资讯台"
                "henan-myradio" -> "My Radio"
                "henan-private-car" -> "旅游广播·私家车999"
                "henan-edu" -> "河南教育广播"
                "henan-info" -> "信息广播"
                "henan-bigradio" -> "Big Radio"
                else -> "未知电台"
            }
        }

        private fun generateAuthHeaders(): Map<String, String> {
            val timestamp = (System.currentTimeMillis() / 1000).toString()
            val sign = sha256(SIGN_KEY + timestamp)
            return mapOf("timestamp" to timestamp, "sign" to sign)
        }

        private fun sha256(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val hash = digest.digest(input.toByteArray(Charsets.UTF_8))
            return hash.joinToString("") { "%02x".format(it) }
        }
    }

    interface ApiCallback<T> {
        fun onSuccess(result: T)
        fun onError(error: String)
    }

    private val executor: ExecutorService = Executors.newSingleThreadExecutor()

    // v3.1.259-fix: 当前播放节目当天日期（yyyy-MM-dd）。用于把接口内"今天/未来"判定基准
    // 从系统当前时间改为节目播放当天日期（回放历史节目时仍以节目当天为基准拉取后续节目）。
    @Volatile
    var currentPlayStationDate: String? = null

    private fun httpGet(urlStr: String): String? {
        var conn: HttpURLConnection? = null
        try {
            val url = URL(urlStr)
            conn = url.openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = 10000
            conn.readTimeout = 10000
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36")
            val auth = generateAuthHeaders()
            for ((key, value) in auth) conn.setRequestProperty(key, value)
            val code = conn.responseCode
            Log.d(TAG, "HTTP $urlStr -> $code")
            if (code == 200) {
                val reader = BufferedReader(InputStreamReader(conn.inputStream, "UTF-8"))
                val sb = StringBuilder()
                var line: String?
                while (reader.readLine().also { line = it } != null) sb.append(line)
                reader.close()
                val body = sb.toString()
                Log.d(TAG, "HTTP response: ${body.take(200)}...")
                return body
            } else {
                val errorBody = try {
                    conn.errorStream?.bufferedReader()?.readText() ?: "(no body)"
                } catch (_: Exception) { "(read error)" }
                Log.e(TAG, "HTTP $urlStr -> $code, body=$errorBody")
                return null
            }
        } catch (e: Exception) {
            Log.e(TAG, "HTTP error: $urlStr, ${e.message}")
            return null
        } finally {
            conn?.disconnect()
        }
    }

    fun getEpisodesByDate(stationId: String, dateStr: String, callback: ApiCallback<List<Episode>>) {
        executor.execute {
            try {
                val episodes = fetchEpisodesByDateSync(stationId, dateStr)
                if (episodes != null) {
                    // v3.2.131: 历史日期下限彻底放开后，1900/1970 这类极早日期远端通常没有排期
                    //（HTTP 非 200 → 空列表）。「没有数据」不再走错误通道，直接回空列表让页面
                    // 按空态展示，避免弹出「该日期暂无节目数据」这类请求错误提示。
                    callback.onSuccess(episodes)
                } else {
                    callback.onError("获取节目失败")
                }
            } catch (e: Exception) {
                Log.e(TAG, "getEpisodesByDate failed", e)
                callback.onError(e.message ?: "Unknown error")
            }
        }
    }

    /**
     * 同步获取指定日期的节目列表（在后台线程中调用）
     */
    fun fetchEpisodesByDateSync(stationId: String, dateStr: String): List<Episode>? {
        try {
            val cid = STATION_TO_CID[stationId] ?: return null

            val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
            dateFormat.timeZone = TimeZone.getTimeZone("Asia/Shanghai")
            val targetDate = dateFormat.parse(dateStr) ?: return null

            val targetCal = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"))
            targetCal.time = targetDate
            targetCal.set(Calendar.HOUR_OF_DAY, 0); targetCal.set(Calendar.MINUTE, 0)
            targetCal.set(Calendar.SECOND, 0); targetCal.set(Calendar.MILLISECOND, 0)

            // v3.1.261-fix: "今天/未来"判定基准必须用"真实系统今天"（内容可用性边界），
            // 不能用当前播放节目的广播日期。
            // 根因（schedule.log v3.1.260 佐证）：回放历史节目时，buildPlaybackSchedule 会把
            // currentPlayStationDate 设为节目日期(如 2025-04-01)，随后跨天补满请求 2025-04-02、
            // 2025-04-03……此时若以"节目当天"为基准，次日及以后一律被判为 isFuture 而返回空，
            // 播放计划永远补不满 5 个（显示 0/3/4），且多次切换节目也无法解决。
            // 修正：isFuture 只应表示"该日期尚未播出/远端无内容"，它只与真实系统今天有关——
            // 回放 2025 年初的历史节目时，其前后所有 2025 日期都已是"过去已播出"，均可正常拉取。
            // 因此此处固定以真实系统今天为基准；节目当天基准仅保留在预缓存裁剪(prunePreCacheList)
            // 等本地排序/裁剪逻辑中，不影响"远端是否已播出"的可用性判定。
            val baseToday = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"))
            baseToday.set(Calendar.HOUR_OF_DAY, 0); baseToday.set(Calendar.MINUTE, 0)
            baseToday.set(Calendar.SECOND, 0); baseToday.set(Calendar.MILLISECOND, 0)

            val isToday = targetCal.timeInMillis == baseToday.timeInMillis

            // v3.2.21-fix: 移除"晚于真实系统今天即回空"的未来日期守卫。
            // 该守卫是实时态逻辑，不应作用于历史回放的跨天补满：回放2025-06时 buildPlaybackSchedule
            // 会逐日请求 2025-06-12…下周一，这些是该电台"待播/可播"的排期，属于回放的时间推进，
            // 不应被"真实系统今天"这个实时基准挡住。远端对确实未播出的日期本身会返回空/错误，
            // 30天前向循环(PLAN_FILL_MAX_FUTURE_DAYS)会 day++ 自然空转，无需在此提前拦截。
            // 去掉后回放与实时都只按"远端实际有无内容"取数，实时态取未来期同样安全(空→继续下一天)。

            val now = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"))
            val nowTimestamp = now.timeInMillis / 1000

            val episodes = if (isToday) {
                fetchTodayWithVod(cid, stationId, dateStr, nowTimestamp)
            } else {
                val timestamp = targetCal.timeInMillis / 1000
                fetchVodPrograms(cid, stationId, dateStr, timestamp)
            }

            // v3.2.124: 节假日/调休统一判定（WorkdayCalendar 单一入口），替换原来的固定周几判定。
            // 非工作日（周末 / 法定节假日 / 调休放假）→ 自动打「无需预处理」；
            // 工作日（含被调休成上班的周六周日）→ 撤销该批节目里旧的自动标记，手动标记不动。
            val appContext = com.radio.app.RadioApplication.instance
            if (!episodes.isNullOrEmpty()) {
                try {
                    val settings = com.radio.app.models.AppSettings.getInstance(appContext)
                    val ids = episodes.mapNotNull { it.id?.takeIf { id -> id.isNotBlank() } }
                    val nonWorkday = com.radio.app.utils.WorkdayCalendar.isNonWorkday(dateStr)
                    if (nonWorkday) {
                        val marked = settings.markAutoNoPreprocessBatch(appContext, ids)
                        if (marked > 0) {
                            Log.d(TAG, "[WorkdayCalendar] $dateStr 非工作日：自动标记无需预处理 $marked 条（等同周末口径）")
                        }
                    } else {
                        val cleared = settings.reconcileAutoNoPreprocessForIds(appContext, ids)
                        if (cleared > 0) {
                            Log.d(TAG, "[WorkdayCalendar] $dateStr 工作日：撤销旧的周末自动标记 $cleared 条")
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "fetchEpisodesByDateSync: WorkdayCalendar 标记失败", e)
                }
            }

            // v3.2.124: 工作日 + 源站给的是周末式大时段打包 → 生成「调休虚拟节目单」。
            // 不满足条件（非工作日 / 结构匹配 / 无模板）时原样返回。
            return try {
                if (episodes.isNullOrEmpty()) {
                    episodes
                } else {
                    com.radio.app.utils.VirtualSchedule.augment(appContext, stationId, dateStr, episodes)
                }
            } catch (e: Exception) {
                Log.w(TAG, "fetchEpisodesByDateSync: VirtualSchedule.augment 失败", e)
                episodes
            }
        } catch (e: Exception) {
            Log.e(TAG, "fetchEpisodesByDateSync failed for $stationId $dateStr", e)
            return null
        }
    }

    /**
     * 今天：获取节目列表，已过时间的节目尝试用VOD API获取回放URL
     */
    private fun fetchTodayWithVod(cid: Int, stationId: String, dateStr: String, nowTimestamp: Long): List<Episode> {
        val json = httpGet("$API_BASE/getAuth/live/channel/program/$cid") ?: return emptyList()
        try {
            val obj = JSONObject(json)
            val programs = obj.optJSONArray("programs") ?: return emptyList()
            val stationName = getStationName(stationId)
            val streamUrl = STATION_STREAM_URLS[stationId] ?: ""
            val episodes = mutableListOf<Episode>()

            // 计算当天0点时间戳
            val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
            dateFormat.timeZone = TimeZone.getTimeZone("Asia/Shanghai")
            val dayMidnight = dateFormat.parse(dateStr)?.time?.div(1000) ?: (nowTimestamp / 86400 * 86400)

            for (i in 0 until programs.length()) {
                val prog = programs.getJSONObject(i)
                val beginTime = prog.optLong("beginTime", 0) * 1000
                val endTime = prog.optLong("endTime", 0) * 1000
                val title = prog.optString("title", "未知节目")
                val duration = if (endTime > beginTime) (endTime - beginTime) / 1000 else 3600

                val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
                timeFormat.timeZone = TimeZone.getTimeZone("Asia/Shanghai")
                val timeStr = timeFormat.format(java.util.Date(beginTime))

                // 判断该节目是否已结束：endTime < now (加60秒缓冲)
                // 如果已结束，尝试从VOD API获取回放URL
                // 使用 beginTimeSec（节目开始时间）作为VOD时间戳，因为VOD CDN按开始时间索引
                var replayUrl: String? = null
                val beginTimeSec = beginTime / 1000
                if (endTime / 1000 < nowTimestamp + 60) {
                    // 先按开始时间+标题匹配
                    replayUrl = tryFetchVodUrl(cid, beginTimeSec, title)
                    // 失败则用当天0点时间戳+标题匹配
                    if (replayUrl == null) {
                        replayUrl = tryFetchVodUrl(cid, dayMidnight, title)
                    }
                    // 仍失败则不带标题匹配（取第一个结果）
                    if (replayUrl == null) {
                        replayUrl = tryFetchVodUrl(cid, beginTimeSec, null)
                    }
                    if (replayUrl == null) {
                        replayUrl = tryFetchVodUrl(cid, dayMidnight, null)
                    }
                    if (replayUrl == null) {
                        Log.w(TAG, "No VOD url for: $title (beginTimeSec=$beginTimeSec, now=$nowTimestamp)")
                    }
                }

                val ep = Episode().apply {
                    id = "$stationId-$dateStr-$i"
                    this.title = title
                    broadcastAt = "${dateStr}T${timeStr}:00"
                    this.duration = duration
                    // v2.4.147: Persist start/end timestamps for offline display.
                    this.startTime = beginTime
                    this.endTime = endTime
                    // v3.1.207-fix: 统一startTime格式。当API返回的beginTime=0时，
                    // 从broadcastAt解析时间戳，确保所有节目都有有效的startTime。
                    // 避免后续排序时startTime=0的节目被排到最前面。
                    if (this.startTime <= 0 && this.broadcastAt.isNotBlank()) {
                        try {
                            val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.getDefault())
                            sdf.timeZone = TimeZone.getTimeZone("Asia/Shanghai")
                            this.startTime = sdf.parse(this.broadcastAt)?.time ?: 0L
                        } catch (_: Exception) {}
                    }
                    description = "${timeStr} - ${getStationName(stationId)}"
                    this.stationId = stationId
                    this.stationName = stationName
                    // 已过节目：只有获取到VOD URL才可回放，不回退到直播流
                    audioUrl = replayUrl ?: ""
                    isLive = false
                    voiceSegments = generateSimpleSegments(duration * 1000)
                }
                episodes.add(ep)
            }
            return episodes
        } catch (e: Exception) {
            Log.e(TAG, "fetchTodayWithVod failed", e)
            return emptyList()
        }
    }

    /**
     * 尝试获取单个节目的VOD回放URL，按标题匹配确保正确节目
     */
    private fun tryFetchVodUrl(cid: Int, timestamp: Long, matchTitle: String? = null): String? {
        try {
            val url = "$API_BASE/getAuth/vod/program/$cid/$timestamp"
            Log.d(TAG, "tryFetchVodUrl: $url")
            val json = httpGet(url) ?: return null
            val obj = JSONObject(json)
            val programs = obj.optJSONArray("programs") ?: return null
            if (programs.length() == 0) return null
            for (i in 0 until programs.length()) {
                val prog = programs.getJSONObject(i)
                val title = prog.optString("title", "")
                // 如果指定了标题，匹配标题
                if (matchTitle != null && matchTitle.isNotEmpty() && title != matchTitle) continue
                val playUrl = prog.optJSONArray("playUrl")
                val downloadUrl = prog.optJSONArray("downloadUrl")
                val url = when {
                    playUrl != null && playUrl.length() > 0 -> playUrl.getString(0)
                    downloadUrl != null && downloadUrl.length() > 0 -> downloadUrl.getString(0)
                    else -> null
                }
                if (url != null) {
                    Log.d(TAG, "Found VOD url: $url for title=$title")
                    return url
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "tryFetchVodUrl failed for cid=$cid ts=$timestamp", e)
        }
        return null
    }

    private fun fetchVodPrograms(cid: Int, stationId: String, dateStr: String, timestamp: Long): List<Episode> {
        val url = "$API_BASE/getAuth/vod/program/$cid/$timestamp"
        Log.d(TAG, "fetchVodPrograms: $url (dateStr=$dateStr, timestamp=$timestamp)")
        val json = httpGet(url)
        if (json == null) {
            Log.e(TAG, "fetchVodPrograms: HTTP request failed for $url")
            return emptyList()
        }
        Log.d(TAG, "fetchVodPrograms: response length=${json.length}")
        try {
            val obj = JSONObject(json)
            val programs = obj.optJSONArray("programs") ?: return emptyList()
            val stationName = getStationName(stationId)
            val episodes = mutableListOf<Episode>()
            for (i in 0 until programs.length()) {
                val prog = programs.getJSONObject(i)
                val beginTime = prog.optLong("beginTime", 0) * 1000
                val endTime = prog.optLong("endTime", 0) * 1000
                val title = prog.optString("title", "未知节目")
                val duration = if (endTime > beginTime) (endTime - beginTime) / 1000 else 3600
                val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
                timeFormat.timeZone = TimeZone.getTimeZone("Asia/Shanghai")
                val timeStr = timeFormat.format(java.util.Date(beginTime))
                val playUrl = prog.optJSONArray("playUrl")
                val downloadUrl = prog.optJSONArray("downloadUrl")
                val replayUrl = when {
                    playUrl != null && playUrl.length() > 0 -> playUrl.getString(0)
                    downloadUrl != null && downloadUrl.length() > 0 -> downloadUrl.getString(0)
                    else -> null
                }
                val ep = Episode().apply {
                    id = "$stationId-$dateStr-$i"
                    this.title = title
                    broadcastAt = "${dateStr}T${timeStr}:00"
                    this.duration = duration
                    this.startTime = beginTime
                    this.endTime = endTime
                    // v3.1.207-fix: 统一startTime格式，同fetchTodayWithVod处理
                    if (this.startTime <= 0 && this.broadcastAt.isNotBlank()) {
                        try {
                            val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.getDefault())
                            sdf.timeZone = TimeZone.getTimeZone("Asia/Shanghai")
                            this.startTime = sdf.parse(this.broadcastAt)?.time ?: 0L
                        } catch (_: Exception) {}
                    }
                    description = "${timeStr} - ${getStationName(stationId)}"
                    this.stationId = stationId
                    this.stationName = stationName
                    audioUrl = replayUrl ?: ""
                    isLive = false
                    voiceSegments = generateSimpleSegments(duration * 1000)
                }
                episodes.add(ep)
            }
            return episodes
        } catch (e: Exception) {
            Log.e(TAG, "Parse VOD programs failed", e)
            return emptyList()
        }
    }

    private fun generateSimpleSegments(totalDurationMs: Long): List<VoiceSegment> {
        val segments = mutableListOf<VoiceSegment>()
        val segCount = 8
        val segDuration = totalDurationMs / segCount
        for (j in 0 until segCount) {
            val seg = VoiceSegment().apply {
                start = j * segDuration
                end = (j + 1) * segDuration
                hasVoice = true
                label = "节目内容"
                isManuallyMarked = false
                // v3.1.87: 标记为模拟分段，防止getSegmentList()跳过DB查询返回旧分段
                isSimulated = true
            }
            segments.add(seg)
        }
        return segments
    }

    fun search(query: String, callback: ApiCallback<List<SearchResult>>) {
        executor.execute {
            try {
                val results = mutableListOf<SearchResult>()
                for (i in 0 until 5) {
                    val r = SearchResult().apply {
                        id = "search-$i"
                        title = "搜索结果: $query - 节目${i + 1}"
                        type = "episode"
                        stationName = "河南新闻广播"
                        matchedText = "这是包含'$query'的匹配文本内容..."
                    }
                    results.add(r)
                }
                callback.onSuccess(results)
            } catch (e: Exception) {
                callback.onError(e.message ?: "Unknown error")
            }
        }
    }
}