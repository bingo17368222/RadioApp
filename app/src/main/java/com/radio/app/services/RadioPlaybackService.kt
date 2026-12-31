package com.radio.app.services

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.support.v4.media.MediaMetadataCompat
import android.view.Choreographer
import android.view.KeyEvent
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.radio.app.R
import com.radio.app.RadioApplication
import com.radio.app.activities.PlayerActivity
import com.radio.app.database.RadioDatabaseHelper
import com.radio.app.models.AppSettings
import com.radio.app.models.Episode
import com.radio.app.models.RadioStation
import com.radio.app.models.VoiceSegment
import com.radio.app.utils.NetworkUtils
import com.radio.app.utils.PlayHistoryUtils
import com.radio.app.utils.PreferenceManager
import com.radio.app.utils.ThemeManager
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import com.google.android.exoplayer2.ExoPlayer
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.Player
import com.google.android.exoplayer2.source.DefaultMediaSourceFactory
import com.google.android.exoplayer2.upstream.DefaultDataSource
import com.google.android.exoplayer2.upstream.DefaultHttpDataSource
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FileWriter
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Objects
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class RadioPlaybackService : Service(), AudioManager.OnAudioFocusChangeListener {

    companion object {
        private const val TAG = "RadioPlaybackService"
        private const val MAX_ERROR_RETRY = 1  // [v2.3.6] Reduced from 3 to 1: faster recovery (2s instead of 18s)
        private const val NOTIFICATION_ID = 1
        private const val POSITION_SAVE_INTERVAL = 5000L
        // [v2.4.13] Subtitle patrol interval: 3 minutes
        private const val SUBTITLE_PATROL_INTERVAL_MS = 3L * 60 * 1000

        const val ACTION_PLAY = "com.radio.app.PLAY"
        const val ACTION_PAUSE = "com.radio.app.PAUSE"
        const val ACTION_STOP = "com.radio.app.STOP"
        const val ACTION_PREV_SEGMENT = "com.radio.app.PREV_SEGMENT"
        const val ACTION_NEXT_SEGMENT = "com.radio.app.NEXT_SEGMENT"
        const val ACTION_REWIND = "com.radio.app.REWIND"
        const val ACTION_FORWARD = "com.radio.app.FORWARD"
        const val ACTION_PREV_EPISODE = "com.radio.app.PREV_EPISODE"
        const val ACTION_NEXT_EPISODE = "com.radio.app.NEXT_EPISODE"
        const val ACTION_SEEK_PCT = "com.radio.app.SEEK_PCT"
        const val ACTION_SEEK_SEC = "com.radio.app.SEEK_SEC"
        // v2.4.176: Notify UI that episode segments have been updated.
        const val ACTION_SEGMENTS_UPDATED = "com.radio.app.SEGMENTS_UPDATED"

        const val ACTION_CANCEL_PCM_PREGEN = "com.radio.app.CANCEL_PCM_PREGEN"

        // v3.2.101: 设置页「立即测试延播」入口（动作 + 状态回传广播）
        const val ACTION_DELAY_TEST = "com.radio.app.DELAY_TEST"
        const val ACTION_DELAY_TEST_STOP = "com.radio.app.DELAY_TEST_STOP"
        const val BROADCAST_DELAY_TEST_STATUS = "com.radio.app.DELAY_TEST_STATUS"
        const val EXTRA_DELAY_TEST_STAGE = "delay_test_stage"
        const val EXTRA_DELAY_TEST_MESSAGE = "delay_test_message"
        // v3.2.102: 测试按钮长按 = 强制删除目标缓存并重新走一次 A 下载
        const val EXTRA_DELAY_TEST_FORCE = "delay_test_force_redownload"

        // v3.2.120: 节目列表长按菜单「立即缓存此节目」——用户主动操作，走既有整档下载路径
        const val ACTION_CACHE_EPISODE_NOW = "com.radio.app.CACHE_EPISODE_NOW"
        const val EXTRA_EPISODE_JSON = "episode_json"
        // v3.2.121: 长按菜单「缓存 5 分钟」——只下前 5 分钟半档（A 部分下载，失败不回退整档）
        const val ACTION_CACHE_EPISODE_PARTIAL_NOW = "com.radio.app.CACHE_EPISODE_PARTIAL_NOW"

        val pcmPregenCancelFlags: MutableMap<String, Boolean> = ConcurrentHashMap()

        // v3.1.262: PCM生成失败时间戳缓存（key=episodeId → 最近一次PCM生成失败时间）。
        // 巡逻"补全PCM"机制依据它把失败的节目优先排到下一轮扫描最前，尽快再次重试生成PCM，
        // 避免失败节目被后续大量新节目挤占批次、长期补不上PCM（从而也无法进入三分段/预分段）。
        private val pcmGenFailTimestamps: MutableMap<String, Long> = ConcurrentHashMap()
        // v3.1.262: 失败节目在窗口期内保持"优先重试"身份的超时（1小时）。超过后降级，
        // 防止某个永久失败（如URL彻底失效）的节目每轮都霸占批次、饿死队列里其余正常节目。
        private val PCM_FAIL_RETRY_WINDOW_MS = 60L * 60 * 1000

        const val BROADCAST_BUFFER_UPDATE = "com.radio.app.BUFFER_UPDATE"
        const val BROADCAST_STATE_CHANGED = "com.radio.app.STATE_CHANGED"
        const val BROADCAST_CACHE_UPDATE = "com.radio.app.CACHE_UPDATE"
        // v3.2.106: 延播缓存（部分/整档）新增或删除后通知节目单刷新缓存徽标
        const val ACTION_CACHE_STATE_CHANGED = "com.radio.app.CACHE_STATE_CHANGED"
        const val BROADCAST_EPISODE_CHANGED = "com.radio.app.EPISODE_CHANGED"
        const val EXTRA_BUFFER_PERCENT = "buffer_percent"
        const val EXTRA_IS_PLAYING = "is_playing"
        const val EXTRA_CACHE_PERCENT = "cache_percent"
        const val EXTRA_CACHE_PATH = "cache_path"
        const val EXTRA_SEEK_PCT = "seek_pct"
        const val EXTRA_SEEK_SEC = "seek_sec"

        /** v3.2.106: 节目单展示用——该缓存文件是否为"只下载前 5 分钟"的延播专用缓存。 */
        fun isDelayPlayPartialCacheFile(context: Context, fileName: String?): Boolean {
            if (fileName.isNullOrBlank()) return false
            return try {
                val prefs = context.getSharedPreferences("delay_play_cache", Context.MODE_PRIVATE)
                val delay = prefs.getStringSet("files", emptySet()) ?: emptySet<String>()
                val full = prefs.getStringSet("full_files", emptySet()) ?: emptySet<String>()
                delay.contains(fileName) && !full.contains(fileName)
            } catch (_: Exception) {
                false
            }
        }

        /** v3.2.106: 手动删除缓存时同步清掉延播缓存标记，避免标记残留影响展示与名额统计。 */
        fun forgetDelayPlayCacheMarks(context: Context, fileName: String?) {
            if (fileName.isNullOrBlank()) return
            try {
                val prefs = context.getSharedPreferences("delay_play_cache", Context.MODE_PRIVATE)
                val cleared = mutableListOf<String>()
                for (key in listOf("files", "full_files")) {
                    val set = prefs.getStringSet(key, emptySet())?.toMutableSet() ?: continue
                    if (set.remove(fileName)) {
                        prefs.edit().putStringSet(key, set).apply()
                        cleared.add(key)
                    }
                }
                // v3.2.118: 补日志（静态方法拿不到 writePreCacheLog），事后能分清标记是谁清的
                android.util.Log.i("RadioPlaybackService",
                    "DELAY-PLAY: forget marks name=$fileName cleared=${cleared.ifEmpty { listOf("无") }.joinToString("+")} 原因=手动删除缓存")
            } catch (_: Exception) {}
        }

        // v3.2.118: 坏文件标记——下载写盘后校验 MP4 结构失败（如源文件缺 moov）即记一条，
        // 名称 → "首次判定时间戳|原因"。有效期内预缓存/延播准备不再反复重下同一个坏文件，
        // 节目单显示「缓存异常」；到期自动清除并允许重新尝试一次。
        const val BAD_CACHE_PREFS = "bad_cache_files"
        // 有效期 48 小时：实测源站坏档（sijiache_*_1900_2359.mp4 尾 8MB 内无 moov）是整批打包异常，
        // 通常在数小时内被重新上传修好；30 分钟的预缓存黑名单太短会把 140MB 整档反复重下，
        // 7 天又太久会一直挡住已修好的档，故取 2 天、留一次自然重试。
        const val BAD_CACHE_TTL_MS = 48L * 60 * 60 * 1000

        private fun badRaw(context: Context, fileName: String): String? = try {
            context.getSharedPreferences(BAD_CACHE_PREFS, Context.MODE_PRIVATE).getString(fileName, null)
        } catch (_: Exception) { null }

        /** v3.2.118: 该缓存文件当前是否处于「坏文件」有效期内（节目单徽标与预缓存/延播准备共用同一口径）。 */
        fun isBadCacheFile(context: Context, fileName: String?): Boolean {
            if (fileName.isNullOrBlank()) return false
            val raw = badRaw(context, fileName) ?: return false
            val ts = raw.substringBefore('|').toLongOrNull() ?: return false
            if (System.currentTimeMillis() - ts > BAD_CACHE_TTL_MS) {
                // 到期自动清除，允许重新尝试一次
                try {
                    context.getSharedPreferences(BAD_CACHE_PREFS, Context.MODE_PRIVATE)
                        .edit().remove(fileName).apply()
                } catch (_: Exception) {}
                return false
            }
            return true
        }

        /** v3.2.119: 坏文件标记的首次判定时间戳（毫秒），未标记/已到期返回 null（只读，不清标记）。 */
        fun badCacheFileMarkedAt(context: Context, fileName: String?): Long? {
            if (fileName.isNullOrBlank()) return null
            val ts = (badRaw(context, fileName) ?: return null).substringBefore('|').toLongOrNull() ?: return null
            if (System.currentTimeMillis() - ts > BAD_CACHE_TTL_MS) return null
            return ts
        }

        /** v3.2.118: 坏文件判定原因（长按菜单/日志提示用）。 */
        fun badCacheFileReason(context: Context, fileName: String?): String? {
            if (fileName.isNullOrBlank()) return null
            val raw = badRaw(context, fileName) ?: return null
            return raw.substringAfter('|', "").ifBlank { null }
        }

        /** v3.2.118: 手动清除坏文件标记（长按「删除缓存」后立刻允许重试）。 */
        fun clearBadCacheFileMark(context: Context, fileName: String?): Boolean {
            if (fileName.isNullOrBlank()) return false
            return try {
                val prefs = context.getSharedPreferences(BAD_CACHE_PREFS, Context.MODE_PRIVATE)
                val had = prefs.contains(fileName)
                if (had) prefs.edit().remove(fileName).apply()
                had
            } catch (_: Exception) { false }
        }

        fun getLastEpisode(context: Context): Episode? {
            val prefs = context.getSharedPreferences("last_episode", Context.MODE_PRIVATE)
            val id = prefs.getString("episode_id", null) ?: return null
            val title = prefs.getString("title", null) ?: return null
            val audioUrl = prefs.getString("audio_url", null) ?: return null
            return Episode().apply {
                this.id = id
                this.title = title
                this.audioUrl = audioUrl
                this.stationName = prefs.getString("station_name", "") ?: ""
                this.stationId = prefs.getString("station_id", "") ?: ""
                this.duration = prefs.getLong("duration", 0)
                this.broadcastAt = prefs.getString("broadcast_at", null) ?: ""
                this.programName = prefs.getString("program_name", null)
            }
        }
    }

    interface Callback {
        fun onStateChanged(playing: Boolean)
        fun onPositionChanged(position: Long, duration: Long)
        fun onBufferUpdate(percent: Int)
        fun onError(errorMessage: String)
        fun onEpisodeChanged(episode: Episode) {}
    }

    inner class LocalBinder : Binder() {
        fun getService(): RadioPlaybackService = this@RadioPlaybackService
    }

    // [v2.0.91] Called by PlayerActivity.onResume() to activate post-resume skip protection.
    // v2.0.91 fixes:
    // - Don't clear an already-active circuit breaker (prevents protection reset race)
    // - Add consecutive backward skip tracking to prevent "frog-boiling" step-down to 0
    // - Strengthen zeroStorm to use maxKnownPosition (monotonic) instead of authoritativePosition
    fun notifyActivityResumed() {
        val now = System.currentTimeMillis()
        lastClientBindTime = now
        skipRequestCount = 0
        skipRequestWindowStart = now
        breakerWasTripped = false  // [v2.2.7] Reset on new resume
        // [v2.0.91] Don't reset breaker if it's still active — preserve protection
        if (now >= skipCircuitBreakerUntil) {
            skipCircuitBreakerUntil = 0L
        }
        inPostResumeProtection = true
        // [v2.0.91] Reset consecutive backward skip counter
        consecutiveBackwardSkips = 0
        firstBackwardSkipWindowStart = now
        writeServiceLog("playback", " notifyActivityResumed: set blackout for ${POST_RESUME_BLACKOUT_MS}ms")
        // After blackout+breaker window, exit protection mode
        audioFocusHandler.postDelayed({
            inPostResumeProtection = false
            skipRequestCount = 0
        }, POST_RESUME_BLACKOUT_MS + SKIP_CIRCUIT_BREAKER_MS + 1000L)
    }

    /** Issue 9: app version tag included in every log line */
    private val appVersion: String by lazy {
        try {
            @Suppress("DEPRECATION")
            val pInfo = packageManager.getPackageInfo(packageName, 0)
            "v${pInfo.versionName}"
        } catch (e: Exception) {
            "v?"
        }
    }

    private fun writeServiceLog(category: String, msg: String) {
        try {
            // v2.4.182: Queue log writes on a background thread. Synchronous file I/O here was
            // blocking the main thread when segment buttons or notification updates fired rapidly.
            logExecutor.execute {
                try {
                    val logDir = java.io.File(com.radio.app.RadioApplication.getLogDir(this), category)
                    if (!logDir.exists()) logDir.mkdirs()
                    val logFile = java.io.File(logDir, "${category}.log")
                    // Add version header on first write
                    if (!logFile.exists()) {
                        logFile.appendText("=== RadioApp $appVersion ===\n")
                    }
                    val ts = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
                    java.io.FileWriter(logFile, true).use { it.append("[$ts][$appVersion] $msg\n") }
                    // Limit file size to 500KB
                    // v3.2.122: 超限改为改名备份（与 precache.log 一致），不再截断丢弃历史
                    com.radio.app.utils.FileLogUtils.rotateIfTooLarge(logFile)
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    // Issue 3 & 4: Dedicated notification detail logging for diagnosing notification date/update issues
    private fun writeNotifDetailLog(message: String) {
        try {
            // v2.4.182: Queue log writes on a background thread to avoid blocking the main thread.
            logExecutor.execute {
                try {
                    // v2.4.37: Use unified log directory
                    val logDir = java.io.File(com.radio.app.RadioApplication.getLogDir(this), "notif_detail")
                    if (!logDir.exists()) logDir.mkdirs()
                    val logFile = java.io.File(logDir, "notif_detail.log")
                    val timestamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.getDefault()).format(java.util.Date())
                    logFile.appendText("[$timestamp][$appVersion] $message\n")
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    // v3.2.83: ExoPlayer 整体搬到专用 HandlerThread（Builder.setLooper）。
    // 所有 Player 方法（seekTo/play/pause/currentPosition/duration/isPlaying/buffered/release）
    // 必须在该线程执行，否则 ExoPlayer 抛 "Player is accessed on the wrong thread"
    // （v3.2.82 日志实测 5 处 seek 全部 no-op）。主线程只读下面的 cached* 快照。
    @Volatile
    private var player: ExoPlayer? = null
    private var playerThread: HandlerThread? = null
    private var playerHandler: Handler? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var playerInitializing = false
    @Volatile private var cachedPosition: Long = 0L
    @Volatile private var cachedDuration: Long = 0L
    @Volatile private var cachedBufferedPosition: Long = 0L
    @Volatile private var cachedBufferedPercentage: Int = 0
    @Volatile private var cachedIsPlaying: Boolean = false
    @Volatile private var cachedPlaybackState: Int = Player.STATE_IDLE
    // v3.2.83: seek 代际与超时。isSeekingToPosition 必须有出口，不能永久卡住进度保存链路。
    private var seekGeneration: Int = 0
    private var seekTimeoutRunnable: Runnable? = null
    private var pendingSeekSavePos: Long = -1L
    private val PLAYER_SNAPSHOT_MS = 100L
    private val SEEK_TIMEOUT_MS = 8000L
    private val playerSnapshotRunnable = object : Runnable {
        override fun run() {
            snapshotPlayer()
            playerHandler?.postDelayed(this, PLAYER_SNAPSHOT_MS)
        }
    }
    private val binder = LocalBinder()
    private var currentEpisode: Episode? = null
    // [v2.1.8] getCurrentEpisode() already exists at line ~3703
    private var currentStation: RadioStation? = null
    private var isLive = false
    private var callback: Callback? = null
    private var audioManager: AudioManager? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var autoSkipHandler: Handler? = null
    private var autoSkipRunnable: Runnable? = null
    private var continuousPlay = true

    // v3.2.93: 延播 5 分钟——当前节目播完后取"时间上紧邻的下一档节目"，若它是"不喜欢"，
    // 自动接它的前 5 分钟；延播节目不进入播放计划，也不推动播放计划（不取队列）。
    @Volatile private var delayPlayActive = false
    // v3.2.93: 正在延播的节目 ID——延播期间禁止把该节目的播放进度写回 playback_positions
    @Volatile private var delayPlayEpisodeId: String? = null
    // v3.2.93: 延播专用缓存文件名——预缓存提前下载，5 分钟播完即删除
    @Volatile private var delayPlayCacheFileName: String? = null
    private val delayPlayHandler = Handler(Looper.getMainLooper())
    private var delayPlayRunnable: Runnable? = null
    // v3.2.101: 延播 5 分钟测试入口状态（设置页「立即测试延播」）
    @Volatile private var delayTestActive = false
    private var delayTestTargetId: String? = null
    private var delayTestTargetTitle: String? = null
    private var delayTestBeforeEpisode: Episode? = null
    private var delayTestBeforePosition = 0L
    private var delayTestBeforeWasPlaying = false
    private var delayTestFile: File? = null
    private var delayTestStartAtMs = 0L
    private var delayTestPartialOk = false
    private var delayTestPartialFailed = false
    private var delayTestLastPosMs = -1L
    private var delayTestLastPosChangeAt = 0L
    private var delayTestLastLoggedSec = -1
    // v3.2.102: 测试期间用户 seek（快进/快退）追踪——SEEK 日志与判定排除 seek 跳变
    private var delayTestPrevPosMs = -1L
    private var delayTestCumSeekMs = 0L
    private var delayTestSeekCount = 0
    // v3.2.102: 缓存来源与结论
    private var delayTestDownloadedBytes = 0L
    private var delayTestReusedPartial = false
    private var delayTestReusedBytes = 0L
    private var delayTestTickRunnable: Runnable? = null
    private val delayTestHandler = Handler(Looper.getMainLooper())
    private var bufferPercent = 0
    private var prepared = false
    // [v2.0.94] Flag to prevent getSafeDuration() from using stale player.duration during episode switch.
    // Set to true in playEpisode() when switching to a different episode, cleared in STATE_READY.
    private var episodeSwitching = false
    private var currentStreamUrl = ""
    // v2.4.144: Actual URI passed to ExoPlayer. May point to a local cache file even when
    // currentStreamUrl/currentPlayingUrl still hold the original network URL.
    @Volatile
    private var currentPlaybackUri = ""
    private var progressHandler: Handler? = null
    private var progressRunnable: Runnable? = null
    private var notificationHandler: Handler? = null
    private var notificationRunnable: Runnable? = null
    private var lastNotifiedPosition = -1L
    // v2.4.139: Track last notified playing state so that play/pause state changes
    // (e.g. pauseConfirmedUntil expiring) are reflected even when position is unchanged.
    private var lastNotifiedPlayingState = false
    // v3.1.205: Track last notified segment index so segment changes trigger notification rebuild.
    // MediaStyle notification does NOT visually update its subtitle when MediaSession metadata
    // changes — the system only re-reads metadata when the notification is rebuilt. Without this,
    // the segment display in the notification stays frozen on the first segment forever.
    private var lastNotifiedSegmentIndex = -1
    // v2.4.112: Track last RESET-triggered full rebuild to prevent notification burst.
    // When episode switch sets lastNotifiedPosition=-1, the progress poll detects RESET
    // and forces a full rebuild. Without this guard, multiple polls within a few seconds
    // each trigger a separate rebuild (2-5 manager.notify calls in 1.5-3 seconds).
    private var lastResetRebuildTime = 0L
    // [v2.4.6] Track when playback gets stuck near the end of an episode.
    // ExoPlayer sometimes doesn't fire STATE_ENDED when audio reaches the end,
    // leaving the player in STATE_READY with isPlaying=true but position frozen
    // near dur. This causes the notification progress bar to stay at 100% forever.
    private var stuckAtEndSince = 0L
    private var stuckAtEndPos = 0L
    private var positionSaveHandler: Handler? = null
    private var positionSaveRunnable: Runnable? = null
    // v2.4.182: Offload log writes to a background thread so notification/segment buttons
    // don't block the main thread with synchronous file I/O.
    private val logExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    // v3.2.84: 通知构建/刷新专用后台线程。MIUI 上 RemoteViews 构建 + notify 实测约 2 秒，
    // 在 seekTo 同步路径里会直接卡住主线程（v3.2.83 jitter 日志 30.343→32.407）。
    private val notifyExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()

    // v3.2.82-fix: 最近一次 seek 时间戳，seek 后 5 秒内暂停预缓存下载（磁盘 IO 让路）。
    @Volatile
    private var lastSeekAtMs = 0L
    private var skipSeconds = 15
    private var errorRetryCount = 0
    private var isRetrying = false
    // [v2.3.0-fix] Cancel pending retry when switching episodes to prevent old retry from interrupting new playback
    private var retryHandler: Handler? = null
    private var retryRunnable: Runnable? = null
    private var savePlaybackPosition = true
    private var notificationPlaying = false
    private var userPaused = false // Track whether USER paused (vs buffering pause)
    // [v2.0.71] Issue 8 Fix: Track whether playback was paused by audio focus loss (transient).
    // When AUDIOFOCUS_GAIN returns, we resume ONLY if pausedByAudioFocus is true,
    // regardless of userPaused. This fixes the issue where user pauses, then opens
    // Pinduoduo video, then Pinduoduo ends - playback should NOT auto-resume because
    // user had already paused. But if user was playing and Pinduoduo interrupted,
    // playback SHOULD auto-resume after Pinduoduo ends.
    private var pausedByAudioFocus = false
    // [v2.0.74] Issue 6/7 Fix: Track the TYPE of audio focus loss separately.
    // - FOCUS_LOSS_NONE: no loss
    // - FOCUS_LOSS_TRANSIENT: temporary loss (navigation, phone call) -> auto-resume on GAIN
    // - FOCUS_LOSS_PERMANENT: permanent loss (Pinduoduo/Douyin video) -> do NOT auto-resume
    // - FOCUS_LOSS_DUCK: can duck (short navigation chime) -> just lower volume, no pause
    private val FOCUS_LOSS_NONE = 0
    private val FOCUS_LOSS_TRANSIENT = 1
    private val FOCUS_LOSS_PERMANENT = 2
    private val FOCUS_LOSS_DUCK = 3
    private var audioFocusLossType = FOCUS_LOSS_NONE
    // [v2.0.77] Issue 5 Fix: Active polling recovery for permanent audio focus loss.
    // Many Chinese apps (Pinduoduo, some video players) NEVER call abandonAudioFocus() after
    // they finish playing video, so we NEVER receive AUDIOFOCUS_GAIN. The 60-second passive
    // wait is insufficient. Solution: after a permanent loss, actively poll every 5 seconds
    // by trying to re-request audio focus. If request is GRANTED, it means the other app
    // has released focus (or been killed by LMKD), so we can resume.
    // [v2.0.78] Issue 5 Fix: Shorter passive wait + faster probing.
    // v2.0.77 waited 60s passively which was too long; Pinduoduo videos are usually 15-30s.
    // Start probing after 10s passive wait, probe every 3s (was 5s), for up to 3 minutes.
    // Also add a pause-confirmed flag to prevent notification flicker after pause().
    private var focusRecoveryAttempts = 0
    private var pauseConfirmedUntil = 0L  // [v2.0.78] force notification to show PAUSED until this time
    // [v2.0.83] DISABLED focusProbe active probing. requestAudioFocus() always returns GRANTED
    // because AudioFocus is a soft resource - the system grants it to whoever asks. This caused
    // "不管是否退出拼多多，几秒后都会自动恢复播放" - app would steal focus from Pinduoduo and
    // resume playback even while user was still watching Pinduoduo videos.
    // Now: PERMANENT loss → pause and wait for passive GAIN callback (user returns to app).
    private val focusProbeRunnable = object : Runnable {
        override fun run() {
            // [v2.0.83] Disabled - do not actively request audio focus
            writeServiceLog("audiofocus", " focusProbe: DISABLED, not actively requesting focus")
            return
        }
    }
    // [v2.0.83] Disabled permanent loss recovery - no active probing
    private val permanentLossRecoveryRunnable = Runnable {
        // [v2.0.83] Disabled - do not start focus probing after PERMANENT loss
        // Only passive AUDIOFOCUS_GAIN callback will resume playback
        writeServiceLog("audiofocus", " permanentLossRecovery: DISABLED, waiting for passive GAIN only")
        return@Runnable
    }
    // [v2.0.88] Issue 3 Fix: Smart resume after PERMANENT audio focus loss.
    // When Pinduoduo/Douyin video takes permanent focus, start polling.
    // Check if any other app has an active PLAYING MediaSession. If none found,
    // try to re-request audio focus. If granted, resume playback.
    // [v2.1.2] Changed from hardcoded 15s to configurable setting (default 5s).
    private var smartResumePollMs: Long = 5_000L  // Updated from settings when focus loss occurs
    private var smartResumeRunning = false
    private val smartResumeRunnable = Runnable { smartResumePoll() }
    // [v2.0.89] Issue 3 Fix: Smart resume after PERMANENT audio focus loss.
    // v2.0.88 used MediaSessionManager.getActiveSessions() which requires
    // MEDIA_CONTENT_CONTROL permission (not available to regular apps).
    // v2.0.89 uses AudioManager.isMusicActive() instead — no special permission needed.
    private fun smartResumePoll() {
        if (!smartResumeRunning) return
        if (!playbackStarted || userPaused) {
            writeServiceLog("audiofocus", " smartResume: stopping (playbackStarted=$playbackStarted, userPaused=$userPaused)")
            smartResumeRunning = false
            return
        }
        try {
            // [v2.0.89] Use AudioManager.isMusicActive() instead of MediaSessionManager.
            // isMusicActive() returns true if any app is actively playing music/audio.
            // No special permission required.
            val am = audioManager ?: getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val musicActive = am?.isMusicActive ?: false
            if (musicActive) {
                writeServiceLog("audiofocus", " smartResume: other app still playing music (isMusicActive=true), waiting...")
            } else {
                writeServiceLog("audiofocus", " smartResume: no other app playing (isMusicActive=false), attempting to re-request focus")
                val granted = requestAudioFocus()
                if (granted) {
                    writeServiceLog("audiofocus", " smartResume: FOCUS GRANTED! Resuming playback")
                    audioFocusLossType = FOCUS_LOSS_NONE
                    pausedByAudioFocus = false
                    smartResumeRunning = false
                    // [v2.3.5] Only resume if player exists; if null, let play() handle recovery
                    if (player != null) {
                        runOnPlayerThread { player?.play() }
                        prepared = true
                    } else {
                        writeServiceLog("audiofocus", " smartResume: player is null, calling play() for recovery")
                        audioFocusHandler.post { play() }
                    }
                    forceNotificationUpdate = true
                    // v2.4.117: Don't reset lastNotificationContentHash — force flag is sufficient
                    // v2.4.157: Actually post the notification so the play/pause button updates.
                    notifyNotification()
                    return
                } else {
                    writeServiceLog("audiofocus", " smartResume: focus request FAILED, will retry in ${smartResumePollMs/1000}s")
                }
            }
        } catch (e: Exception) {
            writeServiceLog("audiofocus", " smartResume: exception: ${e.message}")
        }
        // Schedule next poll
        audioFocusHandler.postDelayed(smartResumeRunnable, smartResumePollMs)
    }
    private val audioFocusPermanentLossTimeoutMs = 10_000L
    // [v2.0.73] Issue 5 Fix: Cache last valid duration to avoid Long.MIN_VALUE from ExoPlayer
    // during episode switches (player.getDuration() returns C.TIME_UNSET = -9223372036854775807
    // when player is reset, causing notification progress bar to disappear)
    private var lastValidDurationMs = 7200000L  // Default 2 hours for radio episodes
    private var notificationTitle = "Radio App"
    private var notificationSubText = ""
    private var notificationDate = ""
    private var notificationTimeRange = ""
    private var downloadingJob: kotlinx.coroutines.Job? = null
    private var positionRestoreRequested = false
    private var pendingStartPosition: Long = -1L
    private var isSeekingToPosition = false
    // [v2.0.62] Issue 1 Fix (PowerAmp approach): Authoritative position tracking
    // The service is the SINGLE SOURCE OF TRUTH for playback position.
    // During preparation/seeking/buffering, ExoPlayer reports 0 or intermediate positions.
    // We maintain authoritativePosition which:
    //   - Is set to seekTargetPosition when restoring to a saved position
    //   - Only moves FORWARD from actual player position updates
    //   - Never reports 0 when we know the player should be at a saved position
    private var authoritativePosition = 0L
    private var seekTargetPosition = 0L
    // [v2.0.48] Issue 1 Fix: Track max known position to prevent backward position reporting/saving
    // ExoPlayer reports backward positions during re-buffering; this ensures we never go backward
    private var maxKnownPosition = 0L
    private var lastPositionRestoreTime = 0L
    // v2.4.116: Track the start position for the current episode. Used to validate rawPos
    // from ExoPlayer. Unlike the 10s switch window, this check is ALWAYS active because
    // ExoPlayer can report stale old-episode positions even 12+ seconds after setMediaItem.
    @Volatile
    private var episodeStartPos = 0L
    // v2.4.129: Track when the current episode started playing. Used to detect leaked
    // positions from the previous episode during force-save in playEpisode.
    // If oldPos is way ahead of episodeStartPos but the episode just started (e.g., < 30s),
    // the position is likely leaked from the previous episode.
    @Volatile
    private var episodeStartTimeMs = 0L
    // v2.4.116: Counter for stale position rejections (reset on episode switch)
    @Volatile
    private var stalePosRejectCount = 0

    // v2.4.117: Centralized position update with stale-value rejection.
    // ALL code paths that update authoritativePosition from player position must use this.
    // Prevents old episode's position from leaking into the new episode.
    private fun safeUpdatePosition(rawPos: Long): Boolean {
        if (rawPos <= authoritativePosition) return false
        val delta = rawPos - authoritativePosition
        if (delta > 60000 && episodeStartPos > 0) {
            // Position jumped >60s in a single update — definitely stale from old episode.
            if (stalePosRejectCount < 5) {
                stalePosRejectCount++
                writeServiceLog("playback", " safeUpdatePosition: REJECTING stale rawPos=$rawPos (authPos=$authoritativePosition, episodeStartPos=$episodeStartPos, delta=${delta}ms, count=$stalePosRejectCount)")
            }
            return false
        }
        authoritativePosition = rawPos
        if (rawPos > maxKnownPosition) maxKnownPosition = rawPos
        return true
    }
    // [v2.0.77] Issue 1 Fix: seekTo debounce/duplicate protection to prevent seekTo(0) storms.
    // Logs show repeated skipBackward/seekTo(0) calls at ~300ms intervals (likely misfiring
    // notification PendingIntents or headset button repeats). Rate-limit seeks and ignore
    // repeated seeks to the same position within a short window.
    private var lastSeekCallTime = 0L
    private var lastSeekTargetPos = -1L
    private var lastSkipDirectionTime = 0L  // for skipForward/skipBackward debounce
    // v2.4.179: Segment-navigation chaining state. Rapid clicks on 上一片段/下一片段 use the
    // last navigation target as the reference position so they chain reliably instead of reading
    // getCurrentPosition() while ExoPlayer is still settling from the previous seek.
    private var lastSegmentNavTime = 0L
    private var lastSegmentNavTarget = -1L
    // v3.1.135: 记录用户最近一次seek的时间，用于防止seek后立即触发autoPlayNextEpisode
    private var lastUserSeekWallTime = 0L
    // v3.1.136: 用户seek到节目末尾附近时，记录seek位置，防止autoPlayNextEpisode
    // 根因：用户点击最后一个水分段，seek到末尾附近，10秒保护窗口过期后isPastEnd触发auto-play
    private var lastUserSeekNearEnd = false
    // v3.1.138: 用户在当前节目手动seek过（无论是否末尾），防止autoPlayNextEpisode自动跳转。
    // 根因：用户点击最后一个水分段后，seek位置可能离末尾>10分钟，lastUserSeekNearEnd为false，
    // 10秒保护窗口过期后isPastEnd触发auto-play，用户无法听完当前节目。
    // 此标志在整个节目播放期间保持true，切换到新节目时重置。
    private var userSeekOnCurrentEpisode = false
    private val SEGMENT_NAV_CHAIN_WINDOW_MS = 1200L
    private val SEGMENT_NAV_DEBOUNCE_MS = 250L
    // [v2.0.86] Skip storm protection redesigned per user feedback:
    // - Post-resume blackout: blocks ALL skips for 3s after app resumes
    // - During blackout: count ALL requests (including blocked ones). If >=5 requests in blackout,
    //   trip circuit breaker. This is the v2.0.81 approach that prevented flicker because
    //   0 skips actually executed seekTo during the storm.
    // - [v2.0.88] Circuit breaker is SELF-EXTENDING: each new request during breaker extends it
    //   by SKIP_CIRCUIT_BREAKER_MS. This prevents the "breaker expires → storm resumes" bug.
    // - [v2.0.88] After breaker expires: POST_BREAKER_COOLDOWN (30s) enforces min 2s between
    //   skip executions. This catches skip storms that continue past the breaker window.
    // - After cooldown: NO LIMITS on user clicks (per user requirement #3).
    // [v2.2.6] Relaxed skip protection parameters to prevent false-positive blocking of legitimate skips.
    // Previous values were too aggressive: 3s blackout + 5 requests + 30s cooldown blocked normal usage.
    private val POST_RESUME_BLACKOUT_MS = 5000L        // [v2.3.3] Extended to 5s: headsets/bluetooth can replay MEDIA_PREVIOUS key events at ~220ms intervals for many seconds after resume
    private val SKIP_CIRCUIT_BREAKER_MS = 5_000L       // [v2.3.3] Extended breaker to 5s to stop sustained key-repeat storms
    private val SKIP_DEBOUNCE_MS = 200L                 // [v2.2.8] 200ms debounce (was 300ms)
    private val EPISODE_CHANGE_SKIP_COOLDOWN_MS = 2_000L // [v2.2.6] 2s (was 3s)
    private val LOW_POSITION_SKIP_DEDUP_MS = 3_000L
    private val STORM_REQUEST_THRESHOLD = 10            // [v2.2.6] 10 requests to trip (was 5)
    private val POST_BREAKER_COOLDOWN_MS = 10_000L      // [v2.2.6] 10s cooldown (was 30s)
    private val POST_BREAKER_MIN_INTERVAL_MS = 1_000L   // [v2.2.6] 1s min interval (was 2s)
    // [v2.0.91] Consecutive backward skip protection: prevent "frog-boiling" step-down to 0
    private val MAX_CONSECUTIVE_BACKWARD_SKIPS = 10     // [v2.2.6] 10 (was 6)
    private val CONSECUTIVE_BACKWARD_WINDOW_MS = 10_000L
    private var consecutiveBackwardSkips = 0
    private var firstBackwardSkipWindowStart = 0L
    private var skipRequestCount = 0
    private var skipRequestWindowStart = 0L
    private var skipCircuitBreakerUntil = 0L
    private var inPostResumeProtection = false  // true during blackout+breaker window
    private var breakerWasTripped = false  // [v2.2.7] true only when breaker actually triggered (not on every resume)
    private var lastBackwardSkipTime = 0L
    private var lastClientBindTime = 0L
    private var lastEpisodeStartTime = 0L  // set when playEpisode starts new episode
    private var lastSeekToZeroTime = 0L  // dedup seekTo(0) when position is low
    private var notificationStyle = "compact"
    private var lastNotificationTime = 0L
    private var pendingNotificationRunnable: Runnable? = null
    // SharedPreferences监听器，用于热切换通知栏样式
    private var prefChangeListener: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null

    // 后台下载进度（供 UI 读取）
    @Volatile
    private var downloadProgressPct = 0
    @Volatile
    private var downloadTotalBytes = 0L
    @Volatile
    private var downloadDoneBytes = 0L
    private val downloadActive = AtomicBoolean(false)

    // 防抖标记：playback 正在初始化中，避免 Activity 重复启动播放
    @Volatile
    var playbackInitializing = false
    // [v2.0.73] Issue 1 Fix: Track last playEpisode call to debounce rapid episode switches.
    // When user quickly switches episodes (cross-day), multiple playEpisode calls cause player
    // reset/prepare cycles that produce position=0 and seekTo oscillation between different positions.
    @Volatile
    private var lastPlayEpisodeEpisodeId: String? = null
    @Volatile
    private var lastPlayEpisodeTime = 0L

    // 预缓存标记：预缓存下载期间跳过通知栏更新，避免频繁刷新通知
    @Volatile
    private var isPrecaching = false
    // 预缓存完成计数：记录本轮预缓存下载完成的数量，在结束时统一通知用户
    @Volatile
    private var precacheCompletedCount = 0
    // 预缓存完成的文件名列表：用于在通知中展示具体下载了哪些文件
    private val precacheCompletedFileNames = mutableListOf<String>()
    // 预缓存完成通知是否已展示：确保每轮预缓存只弹一次汇总通知
    private var precacheNotificationShown = false
    // 预缓存时间节流：记录上次预缓存检查的时间戳，无节目可下载时 30 秒内不重复触发，避免无限循环
    private var lastPreCacheCheckTime: Long = 0
    // 通知内容去重哈希：内容未变化时跳过 manager.notify()，避免 ExoPlayer 缓冲态频繁刷新导致的通知闪烁
    private var lastNotificationContentHash: Int = 0
    // Issue 3: 切换节目后强制更新通知的标志位，绕过 contentHash 去重检查
    @Volatile
    private var forceNotificationUpdate: Boolean = false
    // v3.2.27-fix: 预缓存下载失败黑名单（按文件名记录）——连续失败的目标跳过，
    // 避免 continueChain 死循环反复重试同一个不可下载的节目（precache.log 佐证：
    // 同一 NEXT 目标 sijiache_20250718_2100_2400.mp4 被扫描 2934 次、每 150ms 一轮、
    // 无任何下载推进，预缓存卡死且日志爆炸）。播放日期变化时清空，给旧目标重试机会。
    // v3.2.68-fix: 值改为拉黑时间戳（fileName -> 拉黑时刻），30 分钟 TTL 自动过期重试——
    // 此前黑名单在播放日期不变时永不失效，配合巡逻"顺序优先等待"形成互等死锁
    // （precache.log 佐证：09-24-9 拉黑后 141 轮巡逻原地打转 9 小时+，后续节目
    // PCM 预生成整条队列停摆）。
    private val failedPreCacheTargets = mutableMapOf<String, Long>()
    private val PRECACHE_FAIL_TTL_MS = 30 * 60_000L  // 拉黑30分钟后自动给重试机会

    // v3.2.68-fix: 判断文件当前是否处于有效失败黑名单（超时自动过期并移除）
    private fun isPreCacheFailedNow(fileName: String): Boolean {
        if (fileName.isBlank()) return false
        val t = failedPreCacheTargets[fileName] ?: return false
        if (System.currentTimeMillis() - t > PRECACHE_FAIL_TTL_MS) {
            failedPreCacheTargets.remove(fileName)
            writePreCacheLog("isPreCacheFailedNow: blacklist entry expired after ${PRECACHE_FAIL_TTL_MS/60_000}min, removed $fileName")
            return false
        }
        return true
    }

    // v3.1.133: 后续计划播放列表（当前节目之后的5个节目），每次切换节目后更新
    private val futurePlannedEpisodes = mutableListOf<Episode>()
    private val FUTURE_PLAN_COUNT = 5  // 提前计划后续5个节目
    // v3.1.257: 预缓存/播放计划的"未来跨天上限"（天）。
     // 根治"计划任务耗尽"：此前预缓存与计划保满都无界向后扩展到未来30天×每天12档，
     // 配合大量 disliked/周末 no-preprocess，preCacheList 曾积累到 369 条且被
     // savePreCacheList 的防截断防护锁死，导致未来节目把预缓存/播放计划任务占满耗尽。
     // 统一限制预取/计划最多覆盖未来这些天，距今更远的节目一律视为"过远"清理出队列。
     // 注：class 成员不可用 const，故用普通 val（实例级）；
     //     与 FUTURE_PLAN_COUNT（同为实例可读）保持一致，方便统一调整。
     // v3.1.258: 上界由6天放宽到15天。原因：国庆等长假可能连续十几天没有有效节目，
     // 预缓存过窄会导致长假期间"无后续可播节目"。15天可覆盖春节/国庆等"双周级"长假。
     // v3.2.26: 上界由15天放宽到30天（与播放计划保满 PLAN_FILL_MAX_FUTURE_DAYS 对齐），
     // 覆盖"月级"长假/停播；同时 fetchMoreDaysForPreCache 不再以 days_fetched 达上限
     // 提前返回卡死（days_fetched 仅作断点位置），上限只作为"远端持续无节目"时的
     // 防无界扫描保护，杜绝预缓存"到达上限后彻底停止"。
     private val MAX_PRELOAD_FUTURE_DAYS = 30
     // v3.2.31-fix: 预缓存日志单文件轮转上限（5MB）。防止任何循环 bug 无界刷爆磁盘
     //（用户实测死循环一小时内 precache.log 膨胀到 70 多 MB）。
     private val PRECACHE_LOG_MAX_BYTES = 5L * 1024 * 1024
     // v3.1.257: 播放计划"保满"的最大跨天补拉天数（天）。
     // 与 MAX_PRELOAD_FUTURE_DAYS 是两码事：预缓存队列收窄到15天是为了防止未来节目堆积成数百条、
     // 拖垮预缓存/属巡逻任务；而播放计划保满的目的恰恰是"始终能re-roll出后续可播节目"，
     // 避免用户看到"暂无后续播放计划"。因此计划保满保留宽的跨天覆盖（30天）：
     // 只要远端未来30天内存在 ≥1 个未被 disliked/no-preprocess 的真实可播节目，计划就不会空。
     private val PLAN_FILL_MAX_FUTURE_DAYS = 30
     // v3.1.282-note: 用户明确「允许标题重复、允许多日跨天」，故不收紧跳天/去重；只须保证
     // 后台"播放计划补足/预取"任务持续运行、不被系统停掉即可。

    // MediaSession for Bluetooth/media button support
    private var mediaSession: MediaSessionCompat? = null
    // Issue 1: Cache the contentIntent PendingIntent - creating it on every notification update may cause Activity recreation
    private var cachedContentIntent: PendingIntent? = null
    // 防止切回app时重复启动播放
    @Volatile
    private var playbackStarted = false
    private var currentPlayingUrl = ""
    // v3.2.124: 虚拟节目本地切片缺失时回退为源档流式播放，记录"源档内偏移"，
    // 播放进度仍按虚拟条目自身（0 起）记账，避免与源站整档进度互相污染。
    private var virtualStreamOffsetMs = 0L
    // [v2.0.77] Issue 6 Fix: Track whether we've already called startForeground() to avoid
    // repeated startForeground() calls which cause notification flicker/disappear on many OEM devices.
    private var isForegroundService = false

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(Dispatchers.IO + serviceJob)
    // v3.2.51-fix: 播放计划缺当前日时的异步补拉防重入标志（主线程切歌路径触发）
    private val scheduleDayTopUpInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    // v3.2.123: 方案A——延播半档 A 部分下载连续失败计数（fileName → 连续失败次数）。
    // 失败 <3 次不回退整档、下轮巡逻重试；满 3 次才回退整档（防止一次 Connection reset 就下 29MB 整档）。
    private val delayPlayPartialAttempts = java.util.concurrent.ConcurrentHashMap<String, Int>()

    // ==================== v3.2.86 性能埋点 ====================
    // 目的：定位"3H/6H 加载后间歇性卡顿"是周期性任务、GC、IO 还是分段索引构建。
    // 日志写入 category=perf（logs/perf/perf.log），随现有日志导出一起回传即可。
    @Volatile private var uiVisible = false
    private var lastFrameNanos = 0L
    private var lastMemLogMs = 0L
    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (lastFrameNanos > 0) {
                val gapMs = (frameTimeNanos - lastFrameNanos) / 1_000_000L
                if (uiVisible && cachedIsPlaying && gapMs in 150..3000) {
                    writeServiceLog("perf", "FRAME_GAP ${gapMs}ms ep=${currentEpisode?.id} segs=${currentEpisode?.voiceSegments?.size ?: 0} state=$cachedPlaybackState")
                }
            }
            lastFrameNanos = frameTimeNanos
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    /** PlayerActivity 前台/后台切换时调用，避免后台播放时把无帧间隔误判为卡顿。 */
    fun setUiVisible(visible: Boolean) {
        uiVisible = visible
        lastFrameNanos = 0L
    }

    private fun logPerfIfSlow(name: String, startMs: Long, thresholdMs: Long = 15L) {
        val dt = SystemClock.elapsedRealtime() - startMs
        if (dt >= thresholdMs) {
            writeServiceLog("perf", "STAGE $name ${dt}ms thread=${Thread.currentThread().name} ep=${currentEpisode?.id} segs=${currentEpisode?.voiceSegments?.size ?: 0}")
        }
    }

    private fun maybeLogMemory(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastMemLogMs < 30_000L) return
        lastMemLogMs = now
        try {
            val rt = Runtime.getRuntime()
            val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
            val totalMb = rt.totalMemory() / (1024 * 1024)
            val maxMb = rt.maxMemory() / (1024 * 1024)
            writeServiceLog("perf", "MEM used=${usedMb}MB total=${totalMb}MB max=${maxMb}MB ep=${currentEpisode?.id} segs=${currentEpisode?.voiceSegments?.size ?: 0} uiVisible=$uiVisible")
        } catch (_: Exception) {}
    }

    override fun onCreate() {
        super.onCreate()
        // v3.1.136: 注册播放服务实例到Application
        (application as? com.radio.app.RadioApplication)?.playbackService = this
        audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        autoSkipHandler = Handler(Looper.getMainLooper())
        progressHandler = Handler(Looper.getMainLooper())
        notificationHandler = Handler(Looper.getMainLooper())
        positionSaveHandler = Handler(Looper.getMainLooper())
        loadSettings()
        initMediaSession()
        startProgressPolling()
        startNotificationProgressUpdater()
        startPositionSaver()
        // v3.2.86: 主线程帧监控（仅在界面可见时记录）
        Choreographer.getInstance().postFrameCallback(frameCallback)
        // 提升为前台服务，防止后台被杀
        // [v2.0.77] Issue 6 Fix: Mark foreground started so subsequent updates use notify() not startForeground()
        isForegroundService = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(RadioApplication.NOTIFICATION_ID, buildNotification(), android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(RadioApplication.NOTIFICATION_ID, buildNotification())
        }
        
        // 注册SharedPreferences监听器，实现通知栏样式热切换
        val prefs = getSharedPreferences("radio_app_settings", Context.MODE_PRIVATE)
        prefChangeListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            Log.d(TAG, "Pref changed: key=$key")
            when (key) {
                "notification_style" -> {
                    reloadNotificationStyle()
                    Log.d(TAG, "Hot-switch notification style to: $notificationStyle")
                    val handler = Handler(Looper.getMainLooper())
                    handler.post { notifyNotification() }
                }
                "skip_seconds" -> {
                    skipSeconds = prefs.getInt("skip_seconds", 15)
                    Log.d(TAG, "Hot-switch skipSeconds to: $skipSeconds, rebuilding notification")
                    val handler = Handler(Looper.getMainLooper())
                    handler.post { notifyNotification() }
                }
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(prefChangeListener)

        // [v2.4.61] 不再自动生成5分钟PCM文件，禁用PCM巡逻修复
        // Handler(Looper.getMainLooper()).postDelayed({
        //     writePreCacheLog("patrolPcm: triggering startup PCM patrol")
        //     patrolAndRepairPcmFiles()
        // }, 10_000)

        // [v2.4.13] Subtitle patrol: check every 3 minutes for cached episodes without subtitles
        // Only generates when subtitle service is idle (checked inside patrolSubtitleGeneration)
        subtitlePatrolHandler = Handler(Looper.getMainLooper())
        subtitlePatrolRunnable = object : Runnable {
            override fun run() {
                patrolSubtitleGeneration()
                subtitlePatrolHandler.postDelayed(this, SUBTITLE_PATROL_INTERVAL_MS)
            }
        }
        subtitlePatrolHandler.postDelayed(subtitlePatrolRunnable, 30_000)  // First check after 30s
    }

    // [v2.4.13] Subtitle patrol handler and runnable
    private lateinit var subtitlePatrolHandler: Handler
    private lateinit var subtitlePatrolRunnable: Runnable

    private fun initMediaSession() {
        val componentName = ComponentName(this, "RadioPlaybackService")
        mediaSession = MediaSessionCompat(this, "RadioApp", componentName, null)
        mediaSession?.setCallback(object : MediaSessionCompat.Callback() {
            override fun onPlay() {
                play()
            }
            override fun onPause() {
                pause()
            }
            override fun onSkipToNext() {
                jumpToNextSegment()
            }
            override fun onSkipToPrevious() {
                jumpToPrevSegment()
            }
            override fun onStop() {
                pause()
            }
            override fun onSeekTo(pos: Long) {
                // v2.4.179: External seek breaks the segment-button chain.
                lastSegmentNavTarget = -1L
                seekTo(pos)
            }
            override fun onMediaButtonEvent(mediaButtonEvent: Intent?): Boolean {
                val keyEvent = mediaButtonEvent?.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                if (keyEvent != null && keyEvent.action == KeyEvent.ACTION_DOWN) {
                    when (keyEvent.keyCode) {
                        KeyEvent.KEYCODE_MEDIA_PLAY -> play()
                        KeyEvent.KEYCODE_MEDIA_PAUSE -> pause()
                        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                            if (isPlaying()) pause() else play()
                        }
                        KeyEvent.KEYCODE_MEDIA_NEXT -> jumpToNextSegment()
                        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> jumpToPrevSegment()
                        KeyEvent.KEYCODE_MEDIA_STOP -> pause()
                    }
                }
                return super.onMediaButtonEvent(mediaButtonEvent)
            }
        })
        mediaSession?.isActive = true
        updateMediaSessionState()
    }

    private fun updateMediaSessionState() {
        // [v2.0.76] Issue 6 Fix: NEVER trust player.isPlaying alone after pause/stop intent.
        // ExoPlayer has a race condition where isPlaying briefly returns true ~400ms-1.5s after pause(),
        // which would overwrite STATE_PAUSED with STATE_PLAYING, causing notification button to show wrong state.
        // If userPaused or pausedByAudioFocus is true, state MUST be PAUSED regardless of player.isPlaying.
        val playerIsPlaying = cachedIsPlaying
        val state = when {
            userPaused -> PlaybackStateCompat.STATE_PAUSED
            pausedByAudioFocus -> PlaybackStateCompat.STATE_PAUSED
            playerIsPlaying -> PlaybackStateCompat.STATE_PLAYING
            else -> PlaybackStateCompat.STATE_PAUSED
        }
        val effectivePlaying = (state == PlaybackStateCompat.STATE_PLAYING)
        // [v2.0.62] Issue 5 Fix: Use authoritative getCurrentPosition() instead of raw player position
        val pos = getCurrentPosition()
        val builder = PlaybackStateCompat.Builder()
            .setState(state, pos, 1.0f)
            .setActions(
                PlaybackStateCompat.ACTION_PLAY or
                PlaybackStateCompat.ACTION_PAUSE or
                PlaybackStateCompat.ACTION_PLAY_PAUSE or
                PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
                PlaybackStateCompat.ACTION_SEEK_TO or
                PlaybackStateCompat.ACTION_STOP
            )
        mediaSession?.setPlaybackState(builder.build())
        writeServiceLog("notification", " updateMediaSessionState: state=${if (effectivePlaying) "PLAYING" else "PAUSED"}, playerIsPlaying=$playerIsPlaying, userPaused=$userPaused, pausedByAF=$pausedByAudioFocus, pos=$pos")

        // [v2.0.44] Issue 5 Fix: 同步 MediaSession 元数据
        updateMediaSessionMetadata()
    }

    /**
     * [Issue 5 Fix] 更新 MediaSession 元数据（节目标题/日期/时间段/时长）。
     * MediaStyle 通知栏直接读取 MediaSession 的当前元数据进行渲染，因此必须在构建/刷新
     * 通知栏之前调用。切换节目后即使播放器尚未准备好（duration 未知），也用节目元数据
     * 时长回退，确保覆盖上一集的陈旧元数据，避免通知栏显示旧节目信息。
     */
    private fun updateMediaSessionMetadata() {
        val episode = currentEpisode ?: return  // 直播时 currentEpisode 为 null，直接返回
        // 优先使用播放器实际时长，未准备好时回退到节目元数据时长（毫秒）
        val dur = cachedDuration
        val effectiveDur = if (dur > 0) dur else (episode.duration.times(1000))
        // v2.4.102: Include date+time in title for MIUI MediaStyle notification
        val dateStr = if (notificationDate.length >= 10) notificationDate.substring(5, 10) else ""
        // v2.4.107: Title = title + time range (no date). Date stays in subtitle only.
        val displayTitle = buildString {
            append(episode.title)
            if (notificationTimeRange.isNotBlank()) append(" $notificationTimeRange")
        }
        // v3.1.17: 通知栏日期后添加周几
        val artistDate = if (notificationDate.length >= 10) {
            val weekDay = getDayOfWeekText(notificationDate)
            val datePart = if (weekDay.isNotBlank()) "${notificationDate.substring(0, 10)} $weekDay" else notificationDate.substring(0, 10)
            // v3.1.205: MediaSession元数据的ARTIST字段也显示分段数（系统MediaStyle通知栏的副标题来源）
            val segmentDisplay = getCurrentSegmentDisplay()
            if (segmentDisplay.isNotBlank()) "$datePart $segmentDisplay" else datePart
        } else notificationDate
        val metadata = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, displayTitle)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, artistDate)
            .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, notificationTimeRange)
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, effectiveDur)
            .build()
        mediaSession?.setMetadata(metadata)
    }

    private fun ensurePlayerInitialized() {
        if (player != null || playerInitializing) return
        playerInitializing = true
        try {
            // v3.2.83: 专用 HandlerThread。ExoPlayer.Builder.setLooper 决定 Player 的
            // 应用线程：所有 Player 方法与回调都固定在该线程，主线程只读缓存快照。
            if (playerHandler == null) {
                val thread = HandlerThread("RadioExoPlayer", Process.THREAD_PRIORITY_AUDIO)
                thread.start()
                playerThread = thread
                playerHandler = Handler(thread.looper)
            }
            val handler = playerHandler ?: return
            if (player != null) return
            val latch = CountDownLatch(1)
            // 创建 Player + addListener 都必须在 Player 线程执行，否则 addListener 自身
            // 也会触发 "Player is accessed on the wrong thread"。
            handler.post {
                try {
                    if (player == null) {
                        val httpDataSourceFactory = DefaultHttpDataSource.Factory()
                            .setUserAgent("Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36")
                            .setDefaultRequestProperties(mapOf(
                                "Referer" to "https://www.hndt.com/"
                            ))

                        // v2.4.119: Custom LoadControl for faster episode switching.
                        val loadControl = com.google.android.exoplayer2.DefaultLoadControl.Builder()
                            .setBufferDurationsMs(
                                15000,  // minBufferMs
                                30000,  // maxBufferMs
                                1000,   // bufferForPlaybackMs
                                1000    // bufferForPlaybackAfterRebufferMs
                            )
                            .build()

                        // v2.4.145: DefaultDataSource also supports local file:// cache.
                        val dataSourceFactory = DefaultDataSource.Factory(this, httpDataSourceFactory)
                        val newPlayer = ExoPlayer.Builder(this)
                            .setLooper(handler.looper)
                            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
                            .setLoadControl(loadControl)
                            .build()
                        // v3.2.84: 本地 87MB 长音频用默认 EXACT seek 时，p.seekTo 在 Player 线程
                        // 内部耗时 3.5 秒（v3.2.83 日志：cachedPosition 30.55~34.06 冻结）。
                        // 改为就近关键帧定位，避免 seek 后长距离重解码；音频误差通常小于 1 秒。
                        newPlayer.setSeekParameters(com.google.android.exoplayer2.SeekParameters.CLOSEST_SYNC)
                        newPlayer.addListener(object : Player.Listener {
                        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                            super.onPositionDiscontinuity(oldPosition, newPosition, reason)
                            // v3.2.83: 回调运行在 Player 线程，先取快照，再把状态更新投递回主线程。
                            val actualPos = try { player?.currentPosition ?: -1L } catch (_: Exception) { -1L }
                            snapshotPlayer()
                            mainHandler.post {
                                Log.d(TAG, "[${com.radio.app.RadioApplication.appVersionTag()}] onPositionDiscontinuity: reason=$reason, actualPos=$actualPos, authPos=$authoritativePosition, isSeeking=$isSeekingToPosition, target=$seekTargetPosition")
                                if (isSeekingToPosition) {
                                    // [v2.0.91] Only clear seeking state when position is near target.
                                    if (actualPos >= seekTargetPosition - 2000) {
                                        isSeekingToPosition = false
                                        cancelSeekTimeout()
                                        commitSeekPositionIfNeeded(actualPos)
                                        safeUpdatePosition(actualPos)
                                    } else {
                                        Log.d(TAG, "[${com.radio.app.RadioApplication.appVersionTag()}] onPositionDiscontinuity: still seeking, actualPos=$actualPos < target-2000=${seekTargetPosition-2000}, keeping isSeekingToPosition=true")
                                    }
                                    runOnPlayerThread { player?.playWhenReady = true }
                                    notifyAsync()
                                    startPositionSaver()
                                } else {
                                    safeUpdatePosition(actualPos)
                                }
                            }
                        }
                        override fun onPlaybackStateChanged(state: Int) {
                            // v3.2.83: 回调运行在 Player 线程；先取快照，再把状态机迁移到主线程。
                            val curPosSnapshot = try { player?.currentPosition ?: 0L } catch (_: Exception) { 0L }
                            snapshotPlayer()
                            mainHandler.post {
                            when (state) {
                                Player.STATE_READY -> {
                                    prepared = true
                                    // [v2.0.94] Clear episode switching flag — player is now ready with new media
                                    // v2.4.136: Only clear if the reported position is reasonable for the
                                    // current episode. If curPos is far from episodeStartPos/seekTarget,
                                    // this STATE_READY likely belongs to the previous media item during
                                    // rapid episode switching, so keep episodeSwitching=true.
                                    val curPos = curPosSnapshot
                                    val expectedPos = if (seekTargetPosition > 0) seekTargetPosition else episodeStartPos
                                    val posDelta = kotlin.math.abs(curPos - expectedPos)
                                    if (episodeSwitching && expectedPos > 0 && posDelta > 120000 && stalePosRejectCount < 5) {
                                        stalePosRejectCount++
                                        writeServiceLog("playback", " STATE_READY: ignoring premature READY (curPos=$curPos, expected=$expectedPos, delta=$posDelta), keeping episodeSwitching=true")
                                    } else {
                                        episodeSwitching = false
                                    }
                                    if (isSeekingToPosition && seekTargetPosition > 0) {
                                        // [v2.0.65] Issue 1 Fix: Only clear seeking state if position is NEAR target.
                                        // Previously, curPos <= 0 cleared seeking state, causing position to drop to 0.
                                        if (curPos >= seekTargetPosition - 2000) {
                                            Log.d(TAG, "[${com.radio.app.RadioApplication.appVersionTag()}] STATE_READY: pos=$curPos near target=$seekTargetPosition, clearing seeking state")
                                            isSeekingToPosition = false
                                            cancelSeekTimeout()
                                            commitSeekPositionIfNeeded(curPos)
                                            safeUpdatePosition(curPos)
                                        } else {
                                            Log.d(TAG, "[${com.radio.app.RadioApplication.appVersionTag()}] STATE_READY: pos=$curPos NOT near target=$seekTargetPosition, keeping seeking state, authPos=$authoritativePosition")
                                        }
                                    }
                                    // [v2.0.53] Issue 1 Fix: Seek BEFORE first STATE_READY using ExoPlayer's setSeekParameters
                                    // Previous approach: seek in STATE_READY → STATE_BUFFERING → STATE_READY again
                                    // Problem: during STATE_BUFFERING, positions 0→savedPos are all "backward" = UI frozen
                                    // Fix: seek immediately after prepare() using player.setMediaItem+seekTo
                                    // The position restore is handled in playEpisode() directly
                                    if (positionRestoreRequested && pendingStartPosition > 0) {
                                        writeServiceLog("playback", " STATE_READY: positionRestoreRequested still true (seek before prepare failed), seeking now")
                                        isSeekingToPosition = true
                                        seekTargetPosition = pendingStartPosition
                                        authoritativePosition = pendingStartPosition
                                        maxKnownPosition = pendingStartPosition
                                        // v3.2.82-fix: 与手动 seek 同理，恢复位置的 seekTo 也移出主线程，
                                        // 大文件 STATE_READY 后的首次 seek 同样会等 playerLock 卡 UI。
                                        val restorePos = pendingStartPosition
                                        val restoreGen = ++seekGeneration
                                        scheduleSeekTimeout(restoreGen)
                                        playerSeekTo(restorePos) { ok ->
                                            if (!ok) writeServiceLog("playback", " STATE_READY: restore seek failed")
                                        }
                                        positionRestoreRequested = false
                                        // v2.4.43: CRITICAL FIX - Clear pendingStartPosition!
                                        // Without this, saveCurrentPosition() was BLOCKED forever
                                        // because it checks `pendingStartPosition >= 0`.
                                        // This was the root cause of issue 5: position never saved.
                                        writeServiceLog("playback", " STATE_READY: clearing pendingStartPosition (was $pendingStartPosition)")
                                        pendingStartPosition = -1L
                                    }
                                    runOnPlayerThread { player?.playWhenReady = true }
                                    playbackInitializing = false
                                    isRetrying = false
                                    errorRetryCount = 0
                                    Log.d(TAG, "[${com.radio.app.RadioApplication.appVersionTag()}] STATE_READY: isSeekingToPosition=$isSeekingToPosition, pos=$curPos, seekTarget=$seekTargetPosition, authPos=$authoritativePosition")
                                    callback?.onStateChanged(true)
                                    // 后台下载音频文件
                                    startBackgroundDownload()
                                    // [v2.4.61] 不再自动生成5分钟PCM文件，手动生成字幕时再生成
                                    // startPcmPreDecodeIfNeeded()
                                }
                                Player.STATE_ENDED -> {
                                    callback?.onStateChanged(false)
                                    clearSavedPosition()
                                    stopAutoSkipCheck()
                                    // [v2.0.71] Issue 8 Fix: Don't set userPaused=true here.
                                    // This flag is for USER-initiated pause. Setting it here
                                    // prevents audio focus from resuming playback after Pinduoduo
                                    // video ends. Instead, use a separate flag for playback ended state.
                                    prepared = false   // No longer prepared for progress updates
                                    // [v2.0.87] Fix: Reset authoritativePosition so notification doesn't
                                    // stay stuck at 100% (pos=dur) after playback ends. Without this,
                                    // getCurrentPosition() returns the old end position forever, causing
                                    // the notification and main UI to show "full progress" that never updates.
                                    authoritativePosition = 0L
                                    maxKnownPosition = 0L
                                    lastNotifiedPosition = -1L
                                    lastNotifiedSegmentIndex = -1
                                    writeServiceLog("notification", " STATE_ENDED: prepared=false, reset authoritativePosition=0 (userPaused NOT set)")
                                    // [v2.0.92] Fix: For continuous play, skip updateNotification() here.
                                    // Calling updateNotification() before autoPlayNextEpisode() causes
                                    // the notification to show progress=100% (old pos=dur / old dur).
                                    // autoPlayNextEpisode() will call playEpisode() which resets position
                                    // and calls updateNotification() with the correct new episode state.
                                    if (continuousPlay && !isLive) {
                                        Log.d(TAG, "Playback ended, auto-playing next episode")
                                        autoPlayNextEpisode()
                                    } else {
                        forceNotificationUpdate = true
                        // v2.4.117: Don't reset lastNotificationContentHash — force flag is sufficient
                        // v2.4.157: Post the notification so the final paused state is shown.
                        notifyNotification()
                    }
                }
            }
                            }
        }
        override fun onPlayerError(error: PlaybackException) {
                            // v3.2.83: 回调在 Player 线程，先快照再回主线程处理重试/释放。
                            snapshotPlayer()
                            mainHandler.post {
                            try {
                                val errMsg = try { error.message ?: "unknown error" } catch (_: Exception) { "unknown error" }
                                Log.e(TAG, "ExoPlayer error: $errMsg")
                                writeServiceLog("playback", "onPlayerError: $errMsg, retryCount=$errorRetryCount")
                                // v3.2.101: 延播测试期间不重试、不回退在线 URL——直接判定 A 方案是否可用
                                if (delayTestActive) {
                                    val codeName = try { error.errorCodeName } catch (_: Exception) { "?" }
                                    prepared = false
                                    writeDelayTestLog("FAIL: 播放异常 code=$codeName, message=$errMsg, " + delayTestAVerdict(false))
                                    try {
                                        val broken = player
                                        player = null
                                        runOnPlayerThread {
                                            try { broken?.stop(); broken?.clearMediaItems() } catch (_: Exception) {}
                                            try { broken?.release() } catch (_: Exception) {}
                                        }
                                    } catch (_: Exception) {}
                                    finishDelayPlayTest("播放异常", "code=$codeName: $errMsg", true)
                                    return@post
                                }
                                prepared = false
                                // v2.4.111: Clear episodeSwitching on player error so that
                                // saveCurrentPosition() resumes working during error recovery.
                                // Previously, episodeSwitching stayed true for 28+ seconds during
                                // Source error retries, blocking 54 consecutive position saves.
                                if (episodeSwitching) {
                                    episodeSwitching = false
                                    writeServiceLog("playback", " onPlayerError: cleared episodeSwitching (was true, blocking saves)")
                                }
                                errorRetryCount++

                                // Cancel any previous pending retry (fully null-safe)
                                try {
                                    retryRunnable?.let { r ->
                                        retryHandler?.removeCallbacks(r)
                                    }
                                } catch (_: Exception) {}
                                retryRunnable = null

                                if (errorRetryCount <= MAX_ERROR_RETRY && currentStreamUrl.isNotEmpty()) {
                                    isRetrying = true
                                    // v2.4.144: If the first retry fails while playing from a local cache,
                                    // fall back to the network URL for subsequent retries.
                                    if (errorRetryCount == 1 && currentPlaybackUri != currentStreamUrl) {
                                        writeServiceLog("playback", " onPlayerError: local cache playback failed, falling back to network URL")
                                        currentPlaybackUri = currentStreamUrl
                                    }
                                    val retryDelay = errorRetryCount * 2000L  // [v2.3.6] Reduced from 3s to 2s
                                    writeServiceLog("playback", "onPlayerError: scheduling retry #$errorRetryCount in ${retryDelay}ms")
                                    try {
                                        retryHandler = Handler(Looper.getMainLooper())
                                    } catch (_: Exception) {}
                                    val runnable = Runnable {
                                        retryRunnable = null
                                        if (isRetrying) {
                                            try {
                                                runOnPlayerThread {
                                                    player?.let {
                                                        it.stop()
                                                        it.clearMediaItems()
                                                        it.setMediaItem(MediaItem.fromUri(currentPlaybackUri))
                                                        it.playWhenReady = true
                                                        it.prepare()
                                                        it.play()
                                                    }
                                                }
                                                writeServiceLog("playback", "onPlayerError: retry #${errorRetryCount} executed")
                                            } catch (e: Exception) {
                                                Log.e(TAG, "Retry failed", e)
                                                writeServiceLog("playback", "onPlayerError: retry exception: ${e.message}")
                                                isRetrying = false
                                                playbackInitializing = false
                                                episodeSwitching = false
                                                prepared = false  // [v2.3.4] Reset prepared flag
                                                // [v2.3.3] Release broken player on retry exception too, so next playEpisode recreates it
                                                val brokenPlayer2 = player
                                                player = null
                                                runOnPlayerThread {
                                                    try { brokenPlayer2?.stop(); brokenPlayer2?.clearMediaItems() } catch (_: Exception) {}
                                                    try { brokenPlayer2?.release() } catch (_: Exception) {}
                                                }
                                                try { callback?.onError("播放重试失败: ${e.message ?: "未知错误"}") } catch (_: Exception) {}
                                            }
                                        }
                                    }
                                    retryRunnable = runnable
                                    try {
                                        retryHandler?.postDelayed(runnable, retryDelay)
                                    } catch (_: Exception) {}
                                } else {
                                    writeServiceLog("playback", "onPlayerError: max retries reached, releasing player for clean recovery")
                                    isRetrying = false
                                    playbackInitializing = false
                                    episodeSwitching = false
                                    prepared = false  // [v2.3.4] Reset prepared flag when player is released
                                    // Release player safely - post to avoid doing dangerous ops inside error callback
                                    val brokenPlayer = player
                                    player = null
                                    runOnPlayerThread {
                                        try {
                                            brokenPlayer?.stop()
                                            brokenPlayer?.clearMediaItems()
                                        } catch (_: Exception) {}
                                        try {
                                            brokenPlayer?.release()
                                        } catch (_: Exception) {}
                                    }
                                    try { callback?.onError("播放失败: $errMsg") } catch (_: Exception) {}
                                }
                            } catch (e: Exception) {
                                // Ultimate safety: never let onPlayerError crash the app
                                Log.e(TAG, "onPlayerError internal error", e)
                                try { player = null } catch (_: Exception) {}
                            }
                            }
                        }
                        override fun onIsPlayingChanged(isPlaying: Boolean) {
                            snapshotPlayer()
                            mainHandler.post {
                            // seek 到记忆位置期间不通知 UI，避免播放/暂停循环抖动
                            if (isSeekingToPosition) return@post
                            // [v2.0.76] Issue 6 Fix: Ignore spurious isPlaying=true after pause intent.
                            // ExoPlayer briefly reports isPlaying=true ~400ms-1.5s after pause(), which would
                            // overwrite our authoritative PAUSED state. If userPaused or pausedByAudioFocus,
                            // ignore isPlaying=true and keep state as PAUSED.
                            val effectivePlaying = isPlaying && !userPaused && !pausedByAudioFocus
                            callback?.onStateChanged(effectivePlaying)
                            notificationPlaying = effectivePlaying
                            updateMediaSessionState()
                            // [v2.0.76] If effective playing state changed, force notification update to sync button state.
                            // v2.4.157: Compare against the last notified state so we catch every real transition.
                            if (effectivePlaying != lastNotifiedPlayingState) {
                                forceNotificationUpdate = true
                                // v2.4.117: Don't reset lastNotificationContentHash — force flag is sufficient
                                notifyNotification()
                            }
                            }
                        }
                            })
                        player = newPlayer
                        snapshotPlayer()
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "ExoPlayer init failed on player thread", e)
                } finally {
                    latch.countDown()
                }
            }
            latch.await(3, TimeUnit.SECONDS)
            handler.removeCallbacks(playerSnapshotRunnable)
            handler.post(playerSnapshotRunnable)
        } catch (e: Exception) { Log.e(TAG, "ExoPlayer init failed", e) }
        finally { playerInitializing = false }
    }

    // ==================== v3.2.83: Player 线程 / 快照 / seek 收敛 ====================

    /** 只能在 Player 线程调用：把 Player 的真实状态复制到 cached* 快照供主线程读取。 */
    private fun snapshotPlayer() {
        val p = player ?: return
        try {
            cachedPosition = p.currentPosition
            cachedDuration = p.duration
            cachedBufferedPosition = p.bufferedPosition
            cachedBufferedPercentage = p.bufferedPercentage
            cachedIsPlaying = p.isPlaying
            cachedPlaybackState = p.playbackState
        } catch (e: Exception) {
            Log.w(TAG, "snapshotPlayer failed: ${e.message}")
        }
    }

    /** 所有 Player 写操作统一投递到 Player 线程；已在 Player 线程则直接执行。 */
    private fun runOnPlayerThread(block: () -> Unit) {
        val h = playerHandler
        if (h == null) {
            try { block() } catch (e: Exception) { Log.w(TAG, "player op failed: ${e.message}") }
            return
        }
        if (Looper.myLooper() == h.looper) {
            try { block() } catch (e: Exception) { Log.w(TAG, "player op failed: ${e.message}") }
        } else {
            h.post {
                try { block() } catch (e: Exception) { Log.w(TAG, "player op failed: ${e.message}") }
            }
        }
    }

    private fun cancelSeekTimeout() {
        seekTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        seekTimeoutRunnable = null
    }

    /** v3.2.83: isSeekingToPosition 必须有超时出口，否则保存链路会被永久 BLOCKED。 */
    private fun scheduleSeekTimeout(gen: Int) {
        cancelSeekTimeout()
        val r = Runnable {
            if (gen == seekGeneration && isSeekingToPosition) {
                writeServiceLog("playback", " seek timeout: reset isSeekingToPosition after ${SEEK_TIMEOUT_MS}ms (gen=$gen, target=$seekTargetPosition, cachedPos=$cachedPosition)")
                isSeekingToPosition = false
                seekTargetPosition = 0L
                pendingSeekSavePos = -1L
                forceNotificationUpdate = true
                notifyNotification()
            }
        }
        seekTimeoutRunnable = r
        mainHandler.postDelayed(r, SEEK_TIMEOUT_MS)
    }

    private fun resetSeekingState(reason: String) {
        cancelSeekTimeout()
        if (isSeekingToPosition) {
            writeServiceLog("playback", " seek reset: $reason (target=$seekTargetPosition, cachedPos=$cachedPosition)")
        }
        isSeekingToPosition = false
        seekTargetPosition = 0L
        pendingSeekSavePos = -1L
    }

    /**
     * v3.2.83: 只有 Player 真实位置靠近 seek 目标（±5s）才写 SharedPreferences。
     * 先写目标值会在 seek 实际失败/被中断时把错误进度持久化。
     */
    private fun commitSeekPositionIfNeeded(actualPos: Long) {
        val target = pendingSeekSavePos
        if (target <= 0) return
        pendingSeekSavePos = -1L
        if (actualPos < 0 || kotlin.math.abs(actualPos - target) > 5000) {
            writeServiceLog("playback", " seek verify FAILED: actualPos=$actualPos target=$target, not saving")
            return
        }
        val ep = currentEpisode ?: return
        val episodeKey = ep.id ?: ""
        if (episodeKey.isBlank() || isLive) return
        // v3.2.93: 延播节目不写播放进度（历史保留）
        if (!delayPlayEpisodeId.isNullOrBlank() && episodeKey == delayPlayEpisodeId) {
            writeServiceLog("playback", " seekTo: SKIP position save (delay-play episode $episodeKey)")
            return
        }
        getSharedPreferences("playback_positions", MODE_PRIVATE)
            .edit().putLong(episodeKey, target).apply()
        writeServiceLog("playback", " seekTo: verified actualPos=$actualPos, saved position=$target for episodeId=$episodeKey")
    }

    /**
     * v3.2.83: 在 Player 线程执行 seekTo；失败不空吞：记录日志并回退为
     * setMediaItem(uri, pos)+prepare。onResult 回到主线程报告是否成功。
     */
    private fun playerSeekTo(pos: Long, onResult: ((Boolean) -> Unit)? = null) {
        runOnPlayerThread {
            var ok = false
            val p = player
            if (p != null) {
                try {
                    p.seekTo(pos)
                    ok = true
                } catch (e: Exception) {
                    writeServiceLog("playback", " seekTo: player.seekTo($pos) failed: ${e.message}")
                    if (currentPlaybackUri.isNotBlank()) {
                        try {
                            p.setMediaItem(MediaItem.fromUri(currentPlaybackUri), pos)
                            p.prepare()
                            p.playWhenReady = true
                            ok = true
                            writeServiceLog("playback", " seekTo: fallback setMediaItem+prepare($pos) ok")
                        } catch (e2: Exception) {
                            writeServiceLog("playback", " seekTo: fallback failed: ${e2.message}")
                        }
                    }
                }
                snapshotPlayer()
            }
            val result = ok
            mainHandler.post { onResult?.invoke(result) }
        }
    }

    /** v3.2.84: 通知刷新放到后台串行线程，避免 seek 同步路径阻塞主线程。 */
    private fun notifyAsync() {
        try {
            notifyExecutor.execute {
                try {
                    notifyNotification()
                } catch (e: Exception) {
                    Log.w(TAG, "notifyAsync failed: ${e.message}")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "notifyAsync submit failed: ${e.message}")
        }
    }

    private fun startBackgroundDownload() {
        if (isLive) return
        val url = currentStreamUrl
        // v3.2.93: 延播节目照常下载缓存，并标记为延播专用（5 分钟播完即删）
        // v3.2.107: 只有半档才算延播专用；已有普通整档缓存不标记、播完不删除
        if (delayPlayActive && url.isNotBlank()) {
            val delayName = extractCacheFileName(url)
            if (isDelayPlayPartialCacheForEpisode(currentEpisode, delayName)) {
                delayPlayCacheFileName = delayName
                markDelayPlayCacheFile(delayName)
            } else {
                writeNotifDetailLog("delayPlay: $delayName 已是普通整档缓存，不标记延播缓存、播完不删除")
            }
        }
        if (url.isBlank() || !url.startsWith("http")) return
        if (downloadActive.get()) return  // 已有下载任务进行中
        val fileName = extractCacheFileName(url)
        // [v2.1.0] Use centralized cache dir
        val episodesDir = com.radio.app.RadioApplication.getEpisodesCacheDir(this@RadioPlaybackService)
        if (!episodesDir.exists()) episodesDir.mkdirs()
        val targetFile = File(episodesDir, fileName)
        // 已存在则直接标记完成
        if (targetFile.exists() && targetFile.length() > 0) {
            downloadProgressPct = 100
            downloadDoneBytes = targetFile.length()
            downloadTotalBytes = targetFile.length()
            sendCacheUpdateBroadcast(targetFile.length(), targetFile.absolutePath)
            if (!isPrecaching) {
                Handler(Looper.getMainLooper()).post { triggerPreCache(continueChain = true) }
            }
            // [v2.4.61] 不再自动生成5分钟PCM文件
            // startPcmPreDecodeIfNeeded()
            return
        }
        downloadActive.set(true)
        downloadProgressPct = 0
        downloadDoneBytes = 0
        downloadTotalBytes = 0
        downloadingJob?.cancel()
        downloadingJob = serviceScope.launch {
            try {
                Log.d(TAG, "Downloading audio to: ${targetFile.absolutePath}")
                val connection = URL(url).openConnection() as HttpURLConnection
                connection.connectTimeout = 30000
                // v2.4.142: Increase read timeout for large/slow downloads to reduce spurious truncation.
                connection.readTimeout = 180000
                connection.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36")
                connection.setRequestProperty("Referer", "https://www.hndt.com/")
                connection.connect()

                if (connection.responseCode != 200) {
                    Log.e(TAG, "Download failed: HTTP ${connection.responseCode}")
                    downloadActive.set(false)
                    return@launch
                }

                downloadTotalBytes = connection.contentLengthLong
                val input = connection.inputStream
                val output = FileOutputStream(targetFile)
                val buffer = ByteArray(8192)
                var totalRead = 0L
                var bytesRead: Int
                var lastProgress = 0

                while (input.read(buffer).also { bytesRead = it } != -1) {
                    output.write(buffer, 0, bytesRead)
                    totalRead += bytesRead
                    downloadDoneBytes = totalRead
                    if (downloadTotalBytes > 0) {
                        val pct = ((totalRead * 100) / downloadTotalBytes).toInt()
                        if (pct - lastProgress >= 5) {
                            lastProgress = pct
                            downloadProgressPct = pct
                            sendCacheUpdateBroadcast(totalRead, targetFile.absolutePath)
                        }
                    }
                }
                output.close()
                input.close()
                connection.disconnect()

                // v2.4.142: Treat short reads as failures. Some servers/connections close the
                // stream early, leaving a truncated file that then decodes to a truncated PCM.
                if (downloadTotalBytes > 0 && totalRead < downloadTotalBytes * 0.99) {
                    throw java.io.IOException("Download incomplete: $totalRead / $downloadTotalBytes bytes")
                }

                // v3.2.118: 后台（边下边播）整档下载同样先验证 MP4 结构；坏文件删除并记坏文件标记，
                // 不写 files/full_files 缓存标记，节目单不再显示「已缓存」。
                val mp4 = com.radio.app.utils.Mp4StructureValidator.validate(targetFile)
                if (!mp4.ok) {
                    writeServiceLog("notification", "cache: MP4 校验失败(后台下载) file=$fileName, 原因=${mp4.reason}, 已删除坏文件、不写缓存标记")
                    writePreCacheLog("BAD-CACHE: 后台下载校验失败 file=$fileName, 原因=${mp4.reason}, size=${targetFile.length()}")
                    try { targetFile.delete() } catch (_: Exception) {}
                    recordBadCacheFile(fileName, mp4.reason)
                    sendCacheStateChangedBroadcast()
                    return@launch
                }

                downloadProgressPct = 100
                downloadDoneBytes = downloadTotalBytes.coerceAtLeast(totalRead)
                sendCacheUpdateBroadcast(totalRead, targetFile.absolutePath)
                Log.d(TAG, "Download complete: ${targetFile.absolutePath} (${totalRead} bytes)")
                // v3.2.107: 边下边播写出的是完整文件，同名 5 分钟半档标记应改判为整档
                clearPartialMarkAfterFullDownload(fileName, "background-download")
                // Save cache file -> episode mapping for dislike filtering
                try {
                    val ep = currentEpisode
                    if (ep != null) {
                        val cacheMappingPrefs = getSharedPreferences("cache_episode_mapping", MODE_PRIVATE)
                        cacheMappingPrefs.edit()
                            .putString(fileName, com.google.gson.Gson().toJson(ep))
                            .apply()
                        Log.d(TAG, "Download: saved cache_episode_mapping for $fileName")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Download: failed to save cache_episode_mapping: ${e.message}")
                }
                // 预缓存下一节目
                if (!isPrecaching) {
                    Handler(Looper.getMainLooper()).post { triggerPreCache(continueChain = true) }
                }
                // [v2.4.61] 不再自动生成5分钟PCM文件
                // startPcmPreDecodeIfNeeded()
            } catch (e: Exception) {
                Log.e(TAG, "Download error: ${e.message}")
                writeServiceLog("notification", "DELETING file: ${targetFile.absolutePath}, size=${targetFile.length()} (download error)")
                try { targetFile.delete() } catch (_: Exception) {}
            } finally {
                downloadActive.set(false)
            }
        }
    }

    private fun extractCacheFileName(url: String): String {
        return try {
            val path = URL(url).path
            val name = path.substringAfterLast("/")
            if (name.isBlank()) "unknown.mp4" else name
        } catch (e: Exception) {
            val name = url.substringAfterLast("/")
            if (name.isBlank()) "unknown.mp4" else name
        }
    }

    // v2.4.144: If we have a locally cached audio file for this URL, prefer it over streaming.
    private fun getLocalCacheFile(url: String?): File? {
        if (url.isNullOrBlank()) return null
        return try {
            val episodesDir = com.radio.app.RadioApplication.getEpisodesCacheDir(this)
            val fileName = extractCacheFileName(url)
            val f = File(episodesDir, fileName)
            if (f.exists() && f.length() > 1024) f else null
        } catch (e: Exception) {
            null
        }
    }

    /** v3.2.106: 缓存文件新增/删除后通知节目单刷新（"已缓存" / "缓存 5 分钟" 互转）。 */
    private fun sendCacheStateChangedBroadcast() {
        try {
            LocalBroadcastManager.getInstance(this)
                .sendBroadcast(Intent(ACTION_CACHE_STATE_CHANGED))
        } catch (_: Exception) {}
    }

    private fun sendCacheUpdateBroadcast(size: Long, path: String) {
        val intent = Intent(BROADCAST_CACHE_UPDATE).apply {
            putExtra(EXTRA_CACHE_PATH, path)
            putExtra("cache_size", size)
        }
        LocalBroadcastManager.getInstance(this).sendBroadcast(intent)
    }

    /**
     * 写入预缓存日志到外部存储，方便调试
     * v2.4.80: Fixed to use getLogDir() so logs are included in the log zip
     */
    private fun writePreCacheLog(msg: String) {
        try {
            // v2.4.182: Queue log writes on a background thread to avoid blocking the caller.
            logExecutor.execute {
                try {
                    // v2.4.80: Use getLogDir() instead of getExternalFilesDir("logs")
                    // so precache logs are included in the collected log zip
                    val logDir = java.io.File(com.radio.app.RadioApplication.getLogDir(this), "precache")
                    if (!logDir.exists()) logDir.mkdirs()
                    val logFile = File(logDir, "precache.log")
                    // v3.2.31-fix: 日志轮转——单文件超过上限（5MB）时重命名为 precache.old.log 并新建，
                    // 防止任何循环 bug 无界刷爆磁盘（用户实测死循环一小时内膨胀到 70 多 MB）。
                    if (logFile.exists() && logFile.length() > PRECACHE_LOG_MAX_BYTES) {
                        try {
                            val oldFile = File(logDir, "precache.old.log")
                            if (oldFile.exists()) oldFile.delete()
                            logFile.renameTo(oldFile)
                        } catch (_: Exception) {}
                    }
                    val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
                    FileWriter(logFile, true).use { it.append("[$ts][${com.radio.app.RadioApplication.appVersionTag()}] $msg\n") }
                    Log.d(TAG, "[PreCache] $msg")
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    /**
     * v3.1.67: 记录PCM生成失败原因到 pcm_failure.log，方便后续排查。
     * 记录时间、版本、节目ID、URL、文件大小、期望时长、实际时长、失败原因等详细信息。
     */
    // v3.1.73: 下载音频文件到缓存目录，用于PCM生成前确保音频文件存在
    private fun downloadAudioFile(url: String, targetFile: File): Boolean {
        val downloadStartTime = System.currentTimeMillis()
        try {
            Log.i(TAG, "downloadAudioFile: downloading $url to ${targetFile.absolutePath}")
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout = 30000
            connection.readTimeout = 180000
            connection.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36")
            connection.setRequestProperty("Referer", "https://www.hndt.com/")
            connection.connect()
            if (connection.responseCode != 200) {
                Log.e(TAG, "downloadAudioFile: HTTP ${connection.responseCode} for $url")
                connection.disconnect()
                return false
            }
            val expectedSize = connection.contentLengthLong
            val input = connection.inputStream
            val output = FileOutputStream(targetFile)
            val buffer = ByteArray(8192)
            var bytesRead: Int
            var totalRead = 0L
            while (input.read(buffer).also { bytesRead = it } != -1) {
                output.write(buffer, 0, bytesRead)
                totalRead += bytesRead
            }
            output.close()
            input.close()
            connection.disconnect()

            if (expectedSize > 0 && totalRead < expectedSize * 0.99) {
                Log.e(TAG, "downloadAudioFile: incomplete download: $totalRead / $expectedSize bytes")
                targetFile.delete()
                return false
            }

            // v3.2.118: 整档写盘后验证 MP4 结构；坏文件删除并记坏文件标记，避免被当成「已缓存」整档
            val mp4 = com.radio.app.utils.Mp4StructureValidator.validate(targetFile)
            if (!mp4.ok) {
                Log.e(TAG, "downloadAudioFile: MP4 校验失败 file=${targetFile.name}, 原因=${mp4.reason}")
                writePreCacheLog("BAD-CACHE: downloadAudioFile 校验失败 file=${targetFile.name}, 原因=${mp4.reason}")
                writeServiceLog("notification", "cache: MP4 校验失败(downloadAudioFile) file=${targetFile.name}, 原因=${mp4.reason}, 已删除坏文件")
                try { targetFile.delete() } catch (_: Exception) {}
                recordBadCacheFile(targetFile.name, mp4.reason)
                sendCacheStateChangedBroadcast()
                return false
            }

            val elapsedMs = System.currentTimeMillis() - downloadStartTime
            Log.i(TAG, "downloadAudioFile: downloaded ${targetFile.length()} bytes to ${targetFile.name} in ${elapsedMs}ms")
            writePreCacheLog("downloadAudioFile: success, file=${targetFile.name}, size=${targetFile.length()}, elapsed=${elapsedMs}ms")
            // v3.2.107: 完整文件写入成功，同名 5 分钟半档标记改判为整档
            clearPartialMarkAfterFullDownload(targetFile.name, "downloadAudioFile")
            return true
        } catch (e: Exception) {
            val elapsedMs = System.currentTimeMillis() - downloadStartTime
            Log.e(TAG, "downloadAudioFile: failed after ${elapsedMs}ms: ${e.message}")
            if (targetFile.exists()) {
                try { targetFile.delete() } catch (_: Exception) {}
            }
            return false
        }
    }

    private fun writePcmFailureLog(
        episodeId: String,
        episodeTitle: String?,
        audioUrl: String?,
        failureReason: String,
        extraInfo: String? = null
    ) {
        try {
            logExecutor.execute {
                try {
                    val logDir = java.io.File(com.radio.app.RadioApplication.getLogDir(this), "pcm_failure")
                    if (!logDir.exists()) logDir.mkdirs()
                    val logFile = File(logDir, "pcm_failure.log")
                    val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
                    val title = episodeTitle ?: "unknown"
                    val url = audioUrl ?: "null"
                    val extra = extraInfo ?: ""
                    FileWriter(logFile, true).use { it.append("[$ts][${com.radio.app.RadioApplication.appVersionTag()}] ep=$episodeId title=$title url=$url reason=$failureReason $extra\n") }
                    Log.w(TAG, "[PcmFailure] ep=$episodeId reason=$failureReason")
                    // Limit file size to 500KB
                    // v3.2.122: 超限改为改名备份（与 precache.log 一致），不再截断丢弃历史
                    com.radio.app.utils.FileLogUtils.rotateIfTooLarge(logFile)
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    // v3.1.73: 写入PCM生成日志到独立文件 /sdcard/RadioApp/logs/pcm_gen/pcm_gen.log
    private fun writePcmGenLog(episodeId: String, audioUrl: String?, totalTimeMs: Long, pcmSizeBytes: Long, success: Boolean, detail: String? = null) {
        try {
            logExecutor.execute {
                try {
                    val logDir = java.io.File(com.radio.app.RadioApplication.getLogDir(this@RadioPlaybackService), "pcm_gen")
                    if (!logDir.exists()) logDir.mkdirs()
                    val logFile = java.io.File(logDir, "pcm_gen.log")
                    val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
                    val url = audioUrl?.substringAfterLast("/") ?: "null"
                    val detailStr = if (detail != null) " detail=$detail" else ""
                    val result = if (success) "SUCCESS" else "FAILED"
                    logFile.appendText("[$ts][${com.radio.app.RadioApplication.appVersionTag()}] ep=$episodeId url=$url result=$result totalTimeMs=$totalTimeMs pcmSizeBytes=$pcmSizeBytes${detailStr}\n")
                    Log.i(TAG, "[PcmGen] ep=$episodeId result=$result totalTimeMs=${totalTimeMs}ms pcmSizeBytes=$pcmSizeBytes")
                    // v3.2.122: 超限改为改名备份（与 precache.log 一致），不再截断丢弃历史
                    com.radio.app.utils.FileLogUtils.rotateIfTooLarge(logFile)
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    /**
     * v2.4.175: 按总容量自动清理预缓存音频文件（类似 PCM 缓存清理）。
     * 当 episodes 缓存目录总大小超过设置上限时，删除最旧的文件，直到容量达标。
     * 始终保留当前正在播放的节目文件，以及 10 分钟内刚写入的文件。
     */
    private fun cleanupPrecacheAudioCache() {
        try {
            // v3.2.110: 顺带清理"已过期"的延播 5 分钟半档缓存（与容量清理同一次执行；
            // 放在早退判断之前，容量未超限时同样会清理，且不改动容量上限逻辑）。
            cleanupExpiredDelayPlayCaches()
            // v3.2.118: 顺带清掉过期的坏文件标记（到期即允许重新尝试一次），并刷新节目单徽标
            if (purgeExpiredBadCacheFiles() > 0) sendCacheStateChangedBroadcast()
            val settings = AppSettings.getInstance(this)
            val maxBytes = (settings.precacheCacheMaxSizeGb * 1024L * 1024L * 1024L).toLong()
            if (maxBytes <= 0) return
            val episodesDir = com.radio.app.RadioApplication.getEpisodesCacheDir(this@RadioPlaybackService)
            val files = episodesDir.listFiles()?.filter { it.isFile && it.length() > 1024 } ?: return
            if (files.isEmpty()) return
            val totalBytes = files.sumOf { it.length() }
            if (totalBytes <= maxBytes) return
            val now = System.currentTimeMillis()
            val currentFileName = currentEpisode?.audioUrl?.let { extractCacheFileName(it) }
            val sorted = files.sortedBy { it.lastModified() }
            var deleted = 0L
            var deletedCount = 0
            // v3.2.118: 记录被删文件名，用于同步清延播标记与日志取证
            val deletedNames = mutableListOf<String>()
            for (f in sorted) {
                if (totalBytes - deleted <= maxBytes) break
                if (f.name == currentFileName) continue
                if (now - f.lastModified() < 10 * 60 * 1000) continue
                val len = f.length()
                if (f.delete()) {
                    deleted += len
                    deletedCount++
                    deletedNames.add(f.name)
                    // v3.2.118: 删文件必须同步清 delay_play_cache 的 files/full_files，
                    // 否则 full_files 只增不减，会遮蔽后续同名半档，把「缓存 5 分钟」误判成「已缓存」
                    forgetDelayPlayCacheMarks(this, f.name)
                }
            }
            if (deletedCount > 0) {
                writeServiceLog("notification", "cleanupPrecacheAudioCache: deleted $deletedCount files, freed ${deleted / 1024 / 1024}MB (remaining ${(totalBytes - deleted) / 1024 / 1024}MB, limit ${maxBytes / 1024 / 1024}MB), names=${deletedNames.joinToString(",")}")
                writePreCacheLog("cleanupPrecacheAudioCache: 容量清理删除 $deletedCount 个文件并同步清除延播标记, names=${deletedNames.joinToString(",")}")
                sendCacheStateChangedBroadcast()
                Log.d(TAG, "Pre-cache: cleanupPrecacheAudioCache deleted $deletedCount files")
            }
        } catch (_: Exception) {}
    }

    /**
     * v3.2.110: 清理"已过期"的延播 5 分钟半档缓存。
     * v3.2.123: 过期基准改为"播放日期"（用户 2026-12-29 口径）——以当前正在播放节目的播出时刻为锚：
     *   文件播出时刻 > 锚 = 节目单还没轮到播放 = 尚未使用到的预缓存，绝不提前清理；
     *   只有已播过（文件播出时刻 <= 锚）才视为过期删除。
     *   旧逻辑用日历日期与今天比较，而本节目单按列表顺序播放、日期全为过去日期，
     *   导致未播放到的预缓存被整批误删（用户实测 12-28 21:09 一次误删 10 个/33MB）。
     * 规则：清理登记在 delay_play_cache.files 的延播缓存——半档与整档（full_files）一并纳入，
     *   v3.2.124 起整档不再无条件跳过：已播过即删（旧版整档永不按日期清理，成为残留缺口）。
     * 跳过：当前正在播放的文件、正在延播的文件、下一档延播目标文件、
     * 10 分钟内刚写入的文件、文件名无播出时刻（解析失败）、
     * 无播放锚点（currentEpisode 为空/无 startTime，保守保留）。
     * 不涉及容量上限逻辑、不改播放释放逻辑。
     */
    private fun cleanupExpiredDelayPlayCaches() {
        try {
            val prefs = delayPlayCachePrefs()
            val marked = prefs.getStringSet("files", emptySet())?.toMutableSet() ?: return
            if (marked.isEmpty()) return
            val markedCount = marked.size
            val fullFiles = prefs.getStringSet("full_files", emptySet())?.toMutableSet() ?: mutableSetOf()
            val dir = com.radio.app.RadioApplication.getEpisodesCacheDir(this@RadioPlaybackService)
            // v3.2.123: 播放日期锚 = 当前正在播放节目的播出时刻（毫秒时间戳）
            val anchorTs = currentEpisode?.startTime?.takeIf { it > 0L }
            val anchorDesc = if (anchorTs != null) {
                SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(java.util.Date(anchorTs)) +
                        "《${currentEpisode?.title}》"
            } else "无(保守全部保留)"
            val currentFile = currentEpisode?.audioUrl?.let { extractCacheFileName(it) }
            val activeDelayFile = delayPlayCacheFileName
            // 下一档延播目标：只在确实需要判断时才解析（避免每轮都做一次节目单定位）
            val nextDelayFile: String? by lazy {
                try {
                    val next = findNextAdjacentEpisode()
                    val settings = AppSettings.getInstance(this@RadioPlaybackService)
                    if (next != null && isDelayPlayCandidate(next, settings)) extractCacheFileName(next.audioUrl) else null
                } catch (_: Exception) { null }
            }
            val now = System.currentTimeMillis()
            var scanned = 0
            var deleted = 0
            var deletedFull = 0
            var deletedBytes = 0L
            var skipCurrent = 0
            var skipNextTarget = 0
            var skipFresh = 0
            var skipNoDate = 0
            var skipNotExpired = 0
            var skipMissing = 0
            val deletedDesc = mutableListOf<String>()
            val noDateDesc = mutableListOf<String>()
            for (name in marked.toList()) {
                val f = File(dir, name)
                if (!f.exists()) { skipMissing++; continue }
                scanned++
                if (name == currentFile || name == activeDelayFile) { skipCurrent++; continue }
                if (name == nextDelayFile) { skipNextTarget++; continue }
                if (now - f.lastModified() < 10 * 60 * 1000L) { skipFresh++; continue }
                val filePlayTs = parseCacheFileNamePlayTime(name)
                if (filePlayTs == null) {
                    skipNoDate++
                    if (noDateDesc.size < 10) noDateDesc.add(name)
                    continue
                }
                // v3.2.123: 播放日期基准——未轮到播放的预缓存绝不清理；无锚点时保守全部保留
                if (anchorTs == null || filePlayTs > anchorTs) { skipNotExpired++; continue }
                val size = f.length()
                if (f.delete()) {
                    deleted++
                    deletedBytes += size
                    if (deletedDesc.size < 20) deletedDesc.add("$name[播出=${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(java.util.Date(filePlayTs))}${if (fullFiles.contains(name)) ",整档延播" else ""}]")
                    marked.remove(name)
                    // v3.2.124: 整档延播删除必须同步清 full_files，否则集合只增不减、名额统计失真
                    if (fullFiles.remove(name)) deletedFull++
                }
            }
            writePreCacheLog("DELAY-CLEAN: 过期基准=播放日期(文件名播出时刻 vs 当前播放锚点 $anchorDesc); " +
                    "登记延播文件=$markedCount 个(其中整档=${fullFiles.size}), 实际扫描=$scanned, " +
                    "删除已播过缓存=$deleted 个(含整档延播=$deletedFull, 释放 ${deletedBytes / 1024 / 1024}MB), " +
                    "跳过明细(当前播放/延播=$skipCurrent, 下一延播目标=$skipNextTarget, 10分钟内=$skipFresh, " +
                    "解析失败=$skipNoDate, 未播到/无锚点=$skipNotExpired, 文件不存在=$skipMissing)")
            if (deletedDesc.isNotEmpty()) {
                writePreCacheLog("DELAY-CLEAN: 已删除已播过延播缓存 ${deletedDesc.joinToString(" | ")}")
            }
            if (noDateDesc.isNotEmpty()) {
                writePreCacheLog("DELAY-CLEAN: 播出时刻解析失败(保留不删) ${noDateDesc.joinToString(" | ")}")
            }
            if (deleted > 0) {
                prefs.edit().putStringSet("files", marked).putStringSet("full_files", fullFiles).apply()
                writeServiceLog("notification", "DELAY-CLEAN: 已清理 $deleted 个已播过的延播缓存(含整档延播=$deletedFull)，释放 ${deletedBytes / 1024 / 1024}MB（锚点=$anchorDesc）")
                // 缓存已删除，通知节目单把"缓存 5 分钟"恢复为未缓存
                sendCacheStateChangedBroadcast()
            }
        } catch (_: Exception) {}
    }

    /** v3.2.123: 从缓存文件名解析播出时刻（sijiache_20260416_0900_1000.mp4 → 2026-04-16 09:00 的毫秒时间戳，Asia/Shanghai）；解析失败返回 null（调用方保留文件不删）。 */
    private fun parseCacheFileNamePlayTime(fileName: String): Long? {
        return try {
            val m = Regex("(\\d{8})_(\\d{2})(\\d{2})").find(fileName) ?: return null
            val sdf = SimpleDateFormat("yyyyMMddHHmm", Locale.US)
            sdf.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
            sdf.isLenient = false
            sdf.parse(m.groupValues[1] + m.groupValues[2] + m.groupValues[3])?.time
        } catch (_: Exception) { null }
    }

    /**
     * v3.0.5-fix: 在预缓存列表中，按顺序查找当前节目之后第一个需要下载的目标。
     * 只检查前 targetCount 个“有效”未来节目（非不喜欢、非无需预处理、URL 有效），
     * 避免因为更后面已有足够缓存而过早停止，导致中间的周四/周五等节目被跳过。
     * 返回：下一个待下载节目，以及前 targetCount 个有效节目中已缓存的数量。
     */
    /**
     * v3.1.59: 获取近期日期范围（最后播放节目日期 ~ 最后播放节目日期+3天）。
     * 与当前系统日期无关，基准点为最后播放的节目日期。
     * @return Pair<startDate, endDate> 或 null（无最后播放记录时）
     */
    private fun getRecentDateRange(): Pair<String, String>? {
        val prefs = getSharedPreferences("last_episode", MODE_PRIVATE)
        val lastPlayedDate = prefs.getString("broadcast_at", null)?.take(10) ?: return null
        if (lastPlayedDate.isBlank()) return null
        try {
            val sdf = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault())
            val cal = java.util.Calendar.getInstance()
            cal.time = sdf.parse(lastPlayedDate) ?: return null
            // v3.2.50-fix: 近期窗口起点由"最后播放日期"前移1天。
            // 根因（用户报"20250917下班路上被跳过、优先分段第2天早间节目"）：
            // 最后播放的是 09-18 节目时窗口为 [09-18..09-21]，用户回听前一天的 09-17-9，
            // 该节目被判为"非近期"排到第二遍扫描，分段顺序倒置为 09-18-1 优先。
            // 前移1天后 [09-17..09-21] 两者都在近期窗口内，保持列表（日期升序）顺序，
            // 09-17-9 恒排在 09-18-1 之前。
            cal.add(java.util.Calendar.DAY_OF_YEAR, -1)
            val startDate = sdf.format(cal.time) // 最后播放日期-1天（覆盖回听前一天节目）
            cal.add(java.util.Calendar.DAY_OF_YEAR, 4)
            val endDate = sdf.format(cal.time) // 最后播放日期+3天
            return startDate to endDate
        } catch (_: Exception) {
            return null
        }
    }

    // v3.2.99: 延播专用缓存的下载方式（NONE=本轮不是延播目标）
    private enum class DelayCacheKind { NONE, PARTIAL, FULL }

    // v3.2.99: 预缓存目标结果。delayKind 非 NONE 表示本轮目标是延播专用缓存，
    // PARTIAL=A 只下前 5 分钟（不计普通名额），FULL=D 整档（按普通名额放行）。
    private data class PreCacheTargetResult(
        val episode: Episode?,
        val futureCachedCount: Int,
        val delayKind: DelayCacheKind = DelayCacheKind.NONE
    )

    private fun findPreCacheTarget(
        preCacheList: List<Episode>,
        currentIdx: Int,
        targetCount: Int,
        cachedNames: Set<String>
    ): PreCacheTargetResult {
        val settings = AppSettings.getInstance(this)
        // v3.2.100: 延播专用缓存候选口径再收窄——只准备"播放顺序上 喜欢→不喜欢 切换点"上的那一档 disliked，
        // 即某档喜欢节目之后紧接的第一个不喜欢节目（典型：早间节目之后那一档、晚间节目之后那一档）。
        // 连续多个 disliked 只有第一个算切换点，后面即使 disliked 也不准备；
        // 当天首档 disliked（前面没有节目）不备。判定落在预缓存流程内（不是在播放时才下载）。
        // v3.2.108: 节奏收紧——每轮最多准备一个延播缓存，只取"当前播放位置之后第一个切换点"；
        // 且要求该切换点的前档（喜欢节目）已缓存，否则本轮跳过，不往后跳着备、不因免名额无限提前下。
        val delayPlayEnabled = settings.delayPlayNext5Min && !delayPlayActive
        val delayPartialMode = settings.delayPlayDownloadMode != "full"
        var delayTarget: Episode? = null
        var delayTargetFile: String? = null
        var delayTargetOrdinal = 0
        var delayScanDisliked = 0
        var delaySwitchCount = 0
        var delayFirstOfDaySkipped = 0
        var delayAlreadyCached = 0
        var delayFailedSkipped = 0
        var delayBadSkipped = 0  // v3.2.118: 切换点因坏文件标记跳过数
        var delayPrevNotCached = 0
        val delaySwitchDesc = mutableListOf<String>()
        val delayRemaining = mutableListOf<String>()
        if (delayPlayEnabled) {
            // 每个日期在列表中的首档位置，用于判断"当天首档 disliked 不备"
            val dayFirstIndex = HashMap<String, Int>()
            for (i in 0 until preCacheList.size) {
                val d = preCacheList[i].broadcastAt?.take(10) ?: ""
                if (d.isNotBlank() && !dayFirstIndex.containsKey(d)) dayFirstIndex[d] = i
            }
            for (i in (currentIdx + 1) until preCacheList.size) {
                val ep = preCacheList[i]
                val disliked = settings.isDisliked(ep.id) || settings.isDislikedByTitle(ep.stationId, ep.title)
                if (!disliked) continue
                delayScanDisliked++
                if (!isDelayPlayCandidate(ep, settings)) continue
                val day = ep.broadcastAt?.take(10) ?: ""
                if (day.isNotBlank() && dayFirstIndex[day] == i) {
                    delayFirstOfDaySkipped++
                    continue
                }
                val prev = if (i > 0) preCacheList[i - 1] else null
                val prevDisliked = prev != null &&
                    (settings.isDisliked(prev.id) || settings.isDislikedByTitle(prev.stationId, prev.title))
                // 连续 disliked 的后一个不是切换点，不准备
                if (prevDisliked) continue
                // v3.2.104: 一次遍历出全部"喜欢→不喜欢"切换点，按时间顺序逐个准备：
                // 已缓存/已打标的跳过，失败的记黑名单后继续下一个，本轮取第一个未备切换点。
                delaySwitchCount++
                if (delaySwitchDesc.size < 15) {
                    delaySwitchDesc.add("${ep.title}(${ep.id})←前档${prev?.title ?: "无"}(${prev?.id ?: "-"})")
                }
                val f = extractCacheFileName(ep.audioUrl)
                if (f.isBlank()) {
                    delayRemaining.add("${ep.title}(${ep.id})[文件名无效]")
                    continue
                }
                if (f in cachedNames) {
                    delayAlreadyCached++
                    continue
                }
                // v3.2.118: 坏文件标记有效期内不准备延播缓存（源文件结构损坏，下了也放不出来）
                if (isBadCacheFile(this, f)) {
                    delayBadSkipped++
                    delayRemaining.add("${ep.title}(${ep.id})[坏文件标记有效期内]")
                    continue
                }
                if (isPreCacheFailedNow(f)) {
                    delayFailedSkipped++
                    delayRemaining.add("${ep.title}(${ep.id})[下载失败黑名单]")
                    continue
                }
                // v3.2.108: 本轮最多准备一个延播缓存；其余切换点只记录、不提前备（等播放位置推进后再算）。
                // v3.2.113-fix: 截断条件由"切换点序号>1"改为"本轮已选中目标"——原写法在第1个切换点
                // 已缓存(continue跳过)后，第2~N个因序号>1全部被拦，delayTarget 恒为 null，
                // 延播预缓存永久停滞（precache.log 每轮"本轮准备第0个...首个切换点已缓存或不可用"）。
                // 已缓存/黑名单跳过不占目标名额，本轮取第一个真正未备的切换点（仍每轮只备一个，不发散）。
                if (delayTarget != null) {
                    delayRemaining.add("${ep.title}(${ep.id})[本轮已有目标, 等到点再备]")
                    continue
                }
                // 前置条件：前档（喜欢节目）已缓存，才给这一档 disliked 准备 5 分钟缓存
                val prevFile = if (prev != null) extractCacheFileName(prev.audioUrl) else ""
                val prevCached = try {
                    prevFile.isNotBlank() && java.io.File(
                        com.radio.app.RadioApplication.getEpisodesCacheDir(this), prevFile
                    ).let { it.exists() && it.length() > 1024 }
                } catch (_: Exception) { false }
                if (!prevCached) {
                    delayPrevNotCached++
                    delayRemaining.add("${ep.title}(${ep.id})[前档未缓存, 本轮跳过]")
                    writePreCacheLog("DELAY-PLAY: 本轮跳过——首个未备切换点前档未缓存: " +
                            "前档=${prev?.title ?: "无"}(${prev?.id ?: "-"}), 前档file=${prevFile.ifBlank { "无" }}, " +
                            "目标=${ep.title}(${ep.id}); 不提前备、不往后跳着备")
                    // v3.2.108 原意：前档未缓存则本轮整个跳过，不往后跳着备（保持 v3.2.108 语义）
                    break
                }
                delayTarget = ep
                delayTargetFile = f
                delayTargetOrdinal = delaySwitchCount
            }
        }
        // v3.1.59: 优先处理近期节目，非近期节目也会被扫描（两遍扫描策略）
        val recentDateRange = getRecentDateRange()
        var futureCachedCount = 0
        var neededCount = 0
        var nextToDownload: Episode? = null
        // v3.2.25-fix: SKIP 原因改计数汇总输出（原逐个写日志，preCacheList 数十条时每轮刷屏几十行）
        var skipDisliked = 0
        var skipNoPreprocess = 0
        var skipInvalidUrl = 0
        // v3.2.27-fix: 下载失败黑名单——连续失败的目标跳过，避免 continueChain 死循环
        // 反复重试同一个不可下载的节目（precache.log 佐证：同一 NEXT 目标 2934 次、
        // 每 150ms 一轮、无任何下载推进，预缓存卡死且日志爆炸）。
        var skipFailed = 0
        var skipBad = 0  // v3.2.118: 坏文件标记有效期内跳过数

        // 构建扫描顺序：近期节目在前，非近期节目在后
        val scanIndices = if (recentDateRange != null) {
            val recent = mutableListOf<Int>()
            val nonRecent = mutableListOf<Int>()
            for (i in (currentIdx + 1) until preCacheList.size) {
                val ep = preCacheList[i]
                val epDate = ep.broadcastAt?.take(10) ?: ""
                if (epDate.isNotBlank() && (epDate < recentDateRange.first || epDate > recentDateRange.second)) {
                    nonRecent.add(i)
                } else {
                    recent.add(i)
                }
            }
            recent + nonRecent  // 近期优先
        } else {
            ((currentIdx + 1) until preCacheList.size).toList()
        }

        for (i in scanIndices) {
            val ep = preCacheList[i]
            val fileName = extractCacheFileName(ep.audioUrl)
            val isDisliked = settings.isDisliked(ep.id) || settings.isDislikedByTitle(ep.stationId, ep.title)
            val isNoPreprocess = settings.isNoPreprocess(ep.id ?: "")
            if (isDisliked) {
                skipDisliked++
                continue
            }
            if (isNoPreprocess) {
                skipNoPreprocess++
                continue
            }
            if (ep.audioUrl.isBlank() || !ep.audioUrl.startsWith("http")) {
                skipInvalidUrl++
                continue
            }
            // v3.2.27-fix: 下载失败黑名单——失败过的目标直接跳过，让预缓存推进到下一个可下载节目
            // v3.2.68-fix: 改用带 TTL 的有效性判断（超时过期自动重试）
            // v3.2.118: 坏文件标记（MP4 结构校验失败）有效期内同样跳过，避免反复重下 140MB 坏整档
            if (isBadCacheFile(this, fileName)) {
                skipBad++
                continue
            }
            if (isPreCacheFailedNow(fileName)) {
                skipFailed++
                continue
            }
            neededCount++
            if (fileName in cachedNames) {
                futureCachedCount++
            } else if (nextToDownload == null) {
                nextToDownload = ep
                writePreCacheLog("findPreCacheTarget: NEXT ep=${ep.id}, file=$fileName (index=$i)")
            }
            if (neededCount >= targetCount) break
        }
        writePreCacheLog("findPreCacheTarget: neededCount=$neededCount, futureCachedCount=$futureCachedCount, targetCount=$targetCount, skipped(disliked=$skipDisliked, noPreprocess=$skipNoPreprocess, invalidUrl=$skipInvalidUrl, failed=$skipFailed, badFile=$skipBad)")
        // v3.2.99: 延播专用缓存决策。A 部分下载不占普通名额（单独统计、日志分开记）；
        // D 整档下载（以及 A 失败回退整档产生的那一档）仍按普通缓存计入名额，
        // 用"窗口内已缓存 + 现存整档延播缓存 < targetCount"限制，避免免名额导致无限下整档。
        val fullDelayCached = if (delayPlayEnabled) fullDelayCachedFileCount() else 0
        if (!delayPlayEnabled) {
            if (!settings.delayPlayNext5Min) {
                writePreCacheLog("DELAY-PLAY: 开关关闭，跳过延播专用缓存预下载")
            } else {
                writePreCacheLog("DELAY-PLAY: 延播进行中，跳过预下载")
            }
        } else {
            writePreCacheLog("DELAY-PLAY: 巡逻 disliked=$delayScanDisliked, 喜欢→不喜欢切换点=$delaySwitchCount, " +
                    "当天首档跳过=$delayFirstOfDaySkipped, 切换点已缓存=$delayAlreadyCached, 切换点黑名单跳过=$delayFailedSkipped, 切换点坏文件跳过=$delayBadSkipped")
            if (delaySwitchCount > 0) {
                writePreCacheLog("DELAY-PLAY: 切换点明细(列出${delaySwitchDesc.size}个/共${delaySwitchCount}个): ${delaySwitchDesc.joinToString(" | ")}")
            } else {
                writePreCacheLog("DELAY-PLAY: 本轮未识别到 喜欢→不喜欢 切换点（没有 liked→disliked 的相邻档）")
            }
            val remainingDesc = if (delayRemaining.isEmpty()) "无" else
                delayRemaining.take(10).joinToString(" | ") + (if (delayRemaining.size > 10) " 等共${delayRemaining.size}个" else "")
            writePreCacheLog("DELAY-PLAY: 切换点总数=$delaySwitchCount, 已备(已缓存/已打标)=$delayAlreadyCached, " +
                    "本轮选中=${if (delayTarget != null) "第${delayTargetOrdinal}个未备切换点" else "无"}, 前档未缓存跳过=$delayPrevNotCached, " +
                    "其余切换点仅记录、不提前备(不计入待下)=${delayRemaining.size}个: $remainingDesc")
            writePreCacheLog("DELAY-PLAY: 名额口径——普通名额 futureCachedCount=$futureCachedCount/$targetCount, 整档延播计入名额=$fullDelayCached/$targetCount")
            val dt = delayTarget
            val df = delayTargetFile ?: ""
            if (dt == null || df.isBlank()) {
                if (delayPrevNotCached > 0) {
                    writePreCacheLog("DELAY-PLAY: 本轮因首个切换点前档未缓存而跳过（前档未缓存=$delayPrevNotCached），不提前备")
                } else {
                    writePreCacheLog("DELAY-PLAY: 本轮无需准备延播缓存——未备切换点=0(全部已缓存/黑名单/文件名无效)")
                }
            } else if (delayPartialMode) {
                writePreCacheLog("DELAY-PLAY: 方式=A 部分下载(延播缓存不计名额), ep=${dt.id}, file=$df, " +
                        "切换点序号=${delayTargetOrdinal}/$delaySwitchCount, 只下前5分钟, 播完即删")
                return PreCacheTargetResult(dt, futureCachedCount, DelayCacheKind.PARTIAL)
            } else if (futureCachedCount + fullDelayCached < targetCount) {
                writePreCacheLog("DELAY-PLAY: 方式=D 整档下载(延播缓存计入普通名额 ${futureCachedCount + fullDelayCached + 1}/$targetCount), ep=${dt.id}, file=$df, " +
                        "切换点序号=${delayTargetOrdinal}/$delaySwitchCount")
                return PreCacheTargetResult(dt, futureCachedCount, DelayCacheKind.FULL)
            } else {
                writePreCacheLog("DELAY-PLAY: 方式=D 整档下载但名额已满(futureCachedCount=$futureCachedCount + 整档延播=$fullDelayCached >= targetCount=$targetCount)，本轮跳过延播预下载")
            }
        }
        return PreCacheTargetResult(nextToDownload, futureCachedCount)
    }

    // v3.2.29-fix: 播放时 ANR 修复。triggerPreCache 内含同步网络请求
    //（ensureScheduleComplete / fetchMoreDaysForPreCache 多天扫描循环，httpGet 超时 10s）
    // 与 DB 查询，若在主线程执行会长时间阻塞 UI（用户实测：进入播放状态后无响应、
    // 崩溃日志无记录——典型 ANR）。统一切换到 IO 协程执行；下载完成后的链式继续
    //（Handler.post 回主线程再触发）也会再次切换回 IO，主线程不再承担网络/DB 阻塞。
    private fun triggerPreCache(continueChain: Boolean = false) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            serviceScope.launch { triggerPreCacheInternal(continueChain) }
            return
        }
        triggerPreCacheInternal(continueChain)
    }

    /**
     * v3.0.5: 触发预缓存。
     * @param continueChain 为 true 时表示是下载完成后的链式继续，跳过节流限制。
     */
    private fun triggerPreCacheInternal(continueChain: Boolean = false) {
        val now = System.currentTimeMillis()
        // v3.2.82-fix: seek 后 5 秒内不启动预缓存下载，让路磁盘 IO。
        // 根因：seek 期间预缓存仍在下载（日志实测同刻下载 20 个节目），与大文件 seek 读取
        // 争抢磁盘导致 playback 线程持 playerLock 更久，主线程 seekTo 等锁时间成倍放大。
        if (now - lastSeekAtMs < 5_000) {
            writePreCacheLog("triggerPreCache: paused (seek within ${now - lastSeekAtMs}ms)")
            return
        }
        // v3.2.93: 延播期间的预缓存（下载）照常运行——延播目标节目由下方"延播专用缓存"分支优先下载
        if (!continueChain && now - lastPreCacheCheckTime < 120_000) {
            // [v2.2.6] Throttle: don't re-check within 2 minutes (was 30s, too frequent)
            return
        }
        if (!continueChain) {
            lastPreCacheCheckTime = now
        }
        val settings = AppSettings.getInstance(this)
        val targetCount = settings.preloadCacheCount
        writeServiceLog("notification", "triggerPreCache: START, isPrecaching=$isPrecaching, targetCount=$targetCount, currentCount=$precacheCompletedCount, continueChain=$continueChain")
        if (!settings.autoCache) {
            Log.d(TAG, "Pre-cache: disabled")
            return
        }
        if (settings.wifiOnlyPreCache && !NetworkUtils.isWifiConnected(this)) {
            Log.d(TAG, "Pre-cache: skipped (WiFi only)")
            // v3.2.109: 延播专用缓存同样受"只在 WiFi 下载"限制（本函数是唯一预缓存入口），
            // 非 WiFi 时整轮跳过（含部分下载与整档），网络变化后下一轮再试。
            writePreCacheLog("PRECACHE: 非 WiFi 且已开启「只在 WiFi 下载」，本轮跳过（含延播专用缓存：部分下载/整档均不下），等网络变化后重试")
            return
        }

        val currentEp = currentEpisode ?: run {
            Log.d(TAG, "Pre-cache: no current episode, skipping")
            return
        }

        // [v2.2.6] Re-entrancy guard: prevent infinite recursion / concurrent pre-cache chains
        // Also prevent resetting precacheCompletedCount when already running
        if (isPrecaching) {
            Log.d(TAG, "Pre-cache: already running, skipping duplicate trigger")
            writeServiceLog("notification", "triggerPreCache: SKIP (already running, currentCount=$precacheCompletedCount)")
            return
        }

        // v3.0.3: 预缓存前检测当前电台日期的节目单是否完整。
        // 若本地数据库节目数量不足，则同步刷新节目单；刷新失败时跳过本轮预缓存，等待下次触发重试。
        val currentStationId = currentEp.stationId
        val currentDateStr = currentEp.broadcastAt?.take(10) ?: ""
        if (currentStationId.isNotBlank() && currentDateStr.isNotBlank()) {
            val scheduleOk = try {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    runBlocking(Dispatchers.IO) { ensureScheduleComplete(currentStationId, currentDateStr) }
                } else {
                    ensureScheduleComplete(currentStationId, currentDateStr)
                }
            } catch (e: Exception) {
                writePreCacheLog("triggerPreCache: schedule check failed: ${e.message}")
                false
            }
            if (!scheduleOk) {
                writeServiceLog("notification", "triggerPreCache: schedule incomplete/refresh failed for $currentStationId $currentDateStr, will retry later")
                return
            }
        }

        // 标记预缓存开始，通知栏进度轮询将跳过更新
        precacheCompletedCount = 0
        isPrecaching = true
        // v3.1.274-fix: 预缓存推进修复——days_fetched 跨 triggerPreCache 保留，
        // 仅在播放日期变化时才重置。此前每次触发都无条件清零，导致
        // fetchMoreDaysForPreCache 永远从 offset=+1 重试同一天（日志中
        // "fetching ... on 2025-05-13 (offset=+1)" 出现 116 次），
        // 推进不到更远日期、找不到未缓存节目，表现为预缓存"两天不启动"。
        val pcPrefs = getSharedPreferences("precache_list", MODE_PRIVATE)
        // v3.2.25-fix: base date 强制校准为当前播放节目日期，不再信任 prefs 的 current_date。
        // 根因（precache.log 佐证）：current_date 由 setPreCacheEpisodeList 用"列表首元素日期"写入，
        // 可能陈旧（日志中 base=2025-07-09 而当前播放 2025-07-16），陈旧 base 使 days_fetched 卡死在
        // MAX_PRELOAD_FUTURE_DAYS 上限 → fetchMoreDaysForPreCache 永远 limit reached → 预缓存无法拉取
        // 当前播放日期之后的更多节目，表现为"预缓存长时间不工作"。
        val baseDate = currentEp.broadcastAt?.take(10) ?: pcPrefs.getString("current_date", null) ?: ""
        val lastBaseDate = pcPrefs.getString("last_precache_date", null) ?: ""
        if (lastBaseDate != baseDate) {
            // v3.2.27-fix: 播放日期变化时清空失败黑名单，给旧失败目标重新尝试的机会
            failedPreCacheTargets.clear()
            pcPrefs.edit()
                .putInt("days_fetched", 0)
                .putString("last_precache_date", baseDate)
                .putString("current_date", baseDate) // 同步校准陈旧 current_date，fetchMoreDaysForPreCache 依赖它作扫描基准
                .apply()
            writePreCacheLog("triggerPreCache: reset days_fetched=0 (base date changed $lastBaseDate -> $baseDate)")
        } else {
            writePreCacheLog("triggerPreCache: keep days_fetched=${pcPrefs.getInt("days_fetched", 0)} (base date $baseDate)")
        }
        writeServiceLog("notification", "triggerPreCache: starting pre-cache loop, isPrecaching=true")

        // [v2.1.0] Use centralized cache dir
        val episodesDir = com.radio.app.RadioApplication.getEpisodesCacheDir(this@RadioPlaybackService)
        if (!episodesDir.exists()) episodesDir.mkdirs()

        var preCacheList = prunePreCacheList()
        // v3.2.28-fix: 存量净化——清除被同日期真实节目完全覆盖的占位《节目》构造条目
        //（如 21:00-24:00《节目》被《听朗读》19:00-24:00 覆盖，该录制文件不存在），
        // 让"多次手动刷新后仍存在"的虚假节目从预缓存/播放计划中消失。
        preCacheList = purgeCoveredFakeEpisodes(preCacheList)
        // v3.0.3: 对预缓存列表中的周末节目补标记为无需预处理
        markWeekendEpisodesNoPreprocess(preCacheList)
        Log.d(TAG, "Pre-cache: list has ${preCacheList.size} episodes, current=${currentEp.title}")

        // Find current episode index in the list
        // v3.1.204: 增加文件名匹配
        var currentIdx = preCacheList.indexOfFirst { it.id == currentEp.id }
        if (currentIdx < 0) {
            currentIdx = preCacheList.indexOfFirst { it.audioUrl == currentEp.audioUrl }
        }
        if (currentIdx < 0) {
            // v3.1.204: 文件名匹配回退
            val epFilename = currentEp.audioUrl?.substringAfterLast("/")?.substringBefore(".") ?: ""
            if (epFilename.isNotBlank()) {
                currentIdx = preCacheList.indexOfFirst { it.audioUrl?.substringAfterLast("/")?.substringBefore(".") == epFilename }
            }
        }
        if (currentIdx < 0) {
            // v3.1.212-fix: 当前节目不在preCacheList时，不仅追加当前节目，还要从savedList获取同天后续节目
            // 根因：preCacheList之前可能只包含跨天节目，仅追加currentEp导致同天后续节目（如旅行大玩家）
            // 从未进入preCacheList，autoPlayNextEpisode阶段1找不到同天节目→fallback阶段2若savedList为空
            // 也找不到→最终取了preCacheList中的跨天节目（跳过同天节目）。
            var savedEpisodes = loadEpisodeList()
            // v3.1.212-fix: 当savedList也为空时，尝试从API获取当前日期节目列表
            // 根因：savedList可能被fetchCrossDayEpisode（saveEpisodeList覆盖）清空，
            // 此时savedEpisodes.isEmpty()==true→sameDayAfterEpisodes为空→preCacheList仍缺少同天后续节目，
            // autoPlayNextEpisode阶段1找不到同天节目→跨天回退。
            if (savedEpisodes.isEmpty()) {
                val curStation = currentEp.stationId
                val curDate = currentEp.broadcastAt?.take(10)
                if (curStation.isNotBlank() && !curDate.isNullOrBlank()) {
                    try {
                        val apiService = com.radio.app.network.EpisodeApiService.getInstance()
                        val freshEpisodes = apiService.fetchEpisodesByDateSync(curStation, curDate)
                        if (!freshEpisodes.isNullOrEmpty()) {
                            saveEpisodeList(freshEpisodes)
                            savedEpisodes = freshEpisodes
                            writePreCacheLog("triggerPreCache: savedList为空，从API获取了${freshEpisodes.size}个节目 for $curStation $curDate")
                        }
                    } catch (_: Exception) {}
                }
            }
            val sameDayAfterEpisodes = if (savedEpisodes.isNotEmpty()) {
                val savedIdx = savedEpisodes.indexOfFirst { it.id == currentEp.id || it.audioUrl == currentEp.audioUrl }
                if (savedIdx >= 0 && savedIdx + 1 < savedEpisodes.size) {
                    val curDate = currentEp.broadcastAt?.take(10)
                    savedEpisodes.subList(savedIdx + 1, savedEpisodes.size).filter { ep ->
                        !preCacheList.any { it.id == ep.id || it.audioUrl == ep.audioUrl } &&
                        (curDate == null || ep.broadcastAt?.take(10) == null || ep.broadcastAt?.take(10) == curDate)
                    }
                } else emptyList()
            } else emptyList()
            if (sameDayAfterEpisodes.isNotEmpty()) {
                Log.d(TAG, "Pre-cache: ${sameDayAfterEpisodes.size} same-day episodes after current found in savedList, prepending to preCacheList")
                writePreCacheLog("triggerPreCache: prepending ${sameDayAfterEpisodes.size} same-day episodes from savedList: ${sameDayAfterEpisodes.map { "${it.id}:${it.title}" }}")
            }
            preCacheList = listOf(currentEp) + sameDayAfterEpisodes + preCacheList
            currentIdx = 0
            savePreCacheList(preCacheList)
        }

        // v2.4.175: 不再按个数删除预缓存文件；改由 cleanupPrecacheAudioCache() 按总容量清理。
        // 数量设置 targetCount 仍决定本次要下载多少个未来节目。
        cleanupPrecacheAudioCache()

        val cachedFiles = episodesDir.listFiles()?.filter { it.isFile && it.length() > 1024 } ?: emptyList()
        val cachedNames = cachedFiles.map { it.name }.toSet()

        writeServiceLog("notification", "triggerPreCache: preCacheList.size=${preCacheList.size}, currentIdx=$currentIdx, cachedFiles.size=${cachedFiles.size}")
        writeServiceLog("notification", "triggerPreCache: preCacheList episodes: ${preCacheList.map { "${it.id}:${it.title}[${it.broadcastAt?.take(10) ?: "?"}]" }}")
        writeServiceLog("notification", "triggerPreCache: currentEp id=${currentEp.id}, title=${currentEp.title}, date=${currentEp.broadcastAt?.take(10) ?: "?"}")

        // v3.0.5-fix: 按顺序填充当前节目之后前 targetCount 个有效节目中的空缺，
        // 避免因为更后面已有足够缓存而过早停止，导致中间的节目（如周四/周五）被跳过。
        var targetResult = findPreCacheTarget(preCacheList, currentIdx, targetCount, cachedNames)
        var nextToDownload = targetResult.episode
        var futureCachedCount = targetResult.futureCachedCount

        writeServiceLog("notification", "triggerPreCache: START isPrecaching=$isPrecaching targetCount=$targetCount, futureCachedCount=$futureCachedCount, nextToDownload=${nextToDownload?.id}")
        Log.d(TAG, "Pre-cache: futureCached=$futureCachedCount, target=$targetCount")

        // v3.2.99: 延播专用缓存目标由 findPreCacheTarget 直接给出方式（A 部分下载 / D 整档下载），
        // A 不受普通名额限制、D 已按名额放行。本轮只下载这一档，完成后链式推进下一档 disliked。
        if (nextToDownload != null && targetResult.delayKind != DelayCacheKind.NONE) {
            writePreCacheLog("DELAY-PLAY: 开始下载 ep=${nextToDownload!!.id}, file=${extractCacheFileName(nextToDownload!!.audioUrl)}, 方式=${if (targetResult.delayKind == DelayCacheKind.PARTIAL) "A 部分下载(不计名额)" else "D 整档(计入名额)"}")
            downloadPreCacheEpisode(nextToDownload!!, targetResult.delayKind)
            return
        }

        if (futureCachedCount >= targetCount) {
            Log.d(TAG, "Pre-cache: target reached ($futureCachedCount >= $targetCount)")
            isPrecaching = false
            showPrecacheCompleteNotification()
            return
        }

        // Issue 14: If no next episode to download in current list, keep fetching more days
        // until a downloadable episode is found or the max days limit is reached.
        if (nextToDownload == null) {
            Log.d(TAG, "Pre-cache: no more future episodes in list, fetching more days (forward)")
            var fetchAttempts = 0
            val maxFetchAttempts = 30  // v3.1.59: 增加取数尝试次数，优先处理近期但不限于近期
            while (nextToDownload == null && fetchAttempts < maxFetchAttempts) {
                val listSizeBefore = preCacheList.size
                val expandedList = fetchMoreDaysForPreCache(preCacheList, cachedFiles)
                if (expandedList.size <= listSizeBefore) {
                    // fetchMoreDaysForPreCache returned no new episodes (max days reached or no episodes available)
                    Log.d(TAG, "Pre-cache: fetchMoreDaysForPreCache returned no new episodes, stopping fetch loop")
                    break
                }
                savePreCacheList(expandedList)
                preCacheList = expandedList
                // Update cachedNames to include any newly cached files
                val updatedCachedFiles = episodesDir.listFiles()?.filter { it.isFile && it.length() > 1024 } ?: emptyList()
                val updatedCachedNames = updatedCachedFiles.map { it.name }.toSet()
                // Re-find current index and next target within the first targetCount valid slots
                currentIdx = preCacheList.indexOfFirst { it.id == currentEp.id || it.audioUrl == currentEp.audioUrl }
                targetResult = findPreCacheTarget(preCacheList, currentIdx, targetCount, updatedCachedNames)
                nextToDownload = targetResult.episode
                futureCachedCount = targetResult.futureCachedCount
                fetchAttempts++
                if (nextToDownload != null && targetResult.delayKind != DelayCacheKind.NONE) break
            }
            // v3.2.99: 扩展节目单后命中的延播专用缓存目标，同样立即下载并结束本轮
            if (nextToDownload != null && targetResult.delayKind != DelayCacheKind.NONE) {
                writePreCacheLog("DELAY-PLAY: 扩展节目单后开始下载 ep=${nextToDownload!!.id}, 方式=${if (targetResult.delayKind == DelayCacheKind.PARTIAL) "A 部分下载(不计名额)" else "D 整档(计入名额)"}")
                downloadPreCacheEpisode(nextToDownload!!, targetResult.delayKind)
                return
            }
            if (nextToDownload == null) {
                if (futureCachedCount >= targetCount) {
                    Log.d(TAG, "Pre-cache: target reached after fetching more days ($futureCachedCount >= $targetCount)")
                    writeServiceLog("notification", "triggerPreCache: target reached after expanding list, futureCached=$futureCachedCount, target=$targetCount")
                    isPrecaching = false
                    showPrecacheCompleteNotification()
                    return
                }
                // Issue 8 Fix: Not enough episodes AND can't find more to download.
                // Don't mark as complete and DON'T bother the user - just reset isPrecaching
                // and return silently. The pre-cache will retry on the next episode change.
                writeServiceLog("notification", "triggerPreCache: INSUFFICIENT episodes, futureCached=$futureCachedCount < target=$targetCount, will retry silently on next episode change")
                isPrecaching = false
                // Do NOT call showPrecacheCompleteNotification() - this is NOT complete!
                return
            }
        }

        // 此时 nextToDownload 一定不为 null；前面的分支已经处理了目标已达成或列表不足的情况。
        Log.d(TAG, "Pre-cache: downloading: ${nextToDownload.title}")
        downloadPreCacheEpisode(nextToDownload)
        // isPrecaching stays true during the async download;
        // downloadPreCacheEpisode will set isPrecaching=false and post triggerPreCache()
        // on the main looper when done (success/failure/skip), which continues the chain
    }

    /**
     * v3.0.3: 预缓存前检测指定电台日期的节目单是否完整。
     * 若本地数据库中该日期节目数量不足，则同步调用 API 刷新并保存到数据库。
     * fetchEpisodesByDateSync 内部会自动将周末节目标记为无需预处理。
     * 返回 true 表示节目单已可用（本来完整或刷新成功）。
     */
    private fun ensureScheduleComplete(stationId: String, dateStr: String): Boolean {
        if (stationId.isBlank() || dateStr.isBlank()) return false
        return try {
            val dbHelper = RadioDatabaseHelper.getInstance(this)
            val cached = dbHelper.getEpisodesByDateAndStation(stationId, dateStr)
            // v3.1.119: 正常节目单每天至少有5个节目，以此为标准
            if (cached.size >= 5) {
                // v3.1.112: 验证最早节目时间是否在当日合理范围内
                val sorted = cached.sortedBy { it.startTime }
                val firstStart = sorted.firstOrNull()?.startTime ?: 0L
                val lastStart = sorted.lastOrNull()?.startTime ?: 0L
                // 计算当天0点时间戳（北京时间），使用 >= 以兼容零点零分开始的节目
                val sdf = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
                sdf.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
                val dayStart = (sdf.parse(dateStr)?.time ?: 0L)
                val dayEnd = dayStart + 86400000L
                if (firstStart >= dayStart && firstStart < dayEnd && lastStart > firstStart) {
                    Log.d(TAG, "ensureScheduleComplete: schedule already complete for $stationId $dateStr (${cached.size} episodes)")
                    return true
                }
                writePreCacheLog("ensureScheduleComplete: cached ${cached.size} but timestamps invalid (first=$firstStart, dayStart=$dayStart), refreshing...")
            } else {
                writePreCacheLog("ensureScheduleComplete: schedule incomplete for $stationId $dateStr (cached=${cached.size}), refreshing...")
            }
            val apiService = com.radio.app.network.EpisodeApiService.getInstance()
            val freshEpisodes = apiService.fetchEpisodesByDateSync(stationId, dateStr)
            if (!freshEpisodes.isNullOrEmpty()) {
                // v3.1.119: 节目都应该有开始时间但可能为0（零点零分），不再过滤duration>0
                val validEpisodes = freshEpisodes
                    .filter { !it.broadcastAt.isNullOrBlank() }
                    .sortedWith(
                        compareBy<Episode> { it.broadcastAt?.take(10) ?: "" }
                            .thenBy { it.startTime }
                    )
                if (validEpisodes.isNotEmpty()) {
                    dbHelper.saveEpisodeInfos(validEpisodes)
                    writePreCacheLog("ensureScheduleComplete: refreshed ${validEpisodes.size}/${freshEpisodes.size} episodes for $stationId $dateStr, " +
                            "sorted by startTime, first: ${validEpisodes.first().title}@${validEpisodes.first().startTime}")
                    // v3.1.119: 正常节目单每天至少5个节目
                    if (validEpisodes.size >= 5) {
                        writePreCacheLog("ensureScheduleComplete: schedule refreshed with ${validEpisodes.size} episodes, " +
                                "first: ${validEpisodes.first().title}@${validEpisodes.first().startTime}, " +
                                "last: ${validEpisodes.last().title}@${validEpisodes.last().startTime}")
                        return true
                    }
                }
                writePreCacheLog("ensureScheduleComplete: refresh returned only ${validEpisodes.size} episodes for $stationId $dateStr")
                false
            } else {
                writePreCacheLog("ensureScheduleComplete: refresh returned null/empty for $stationId $dateStr")
                false
            }
        } catch (e: Exception) {
            writePreCacheLog("ensureScheduleComplete: error: ${e.message}")
            false
        }
    }

    /**
     * v3.0.3: 对预缓存列表中的休息日节目自动标记为无需预处理。
     * v3.2.124: 判定改走 WorkdayCalendar 单一入口（周末 / 法定节假日 / 调休放假都算休息日；
     * 被调休成上班的周六周日算工作日并撤销旧自动标记）。只动自动标记，手动标记/手动取消不碰。
     */
    private fun markWeekendEpisodesNoPreprocess(episodes: List<Episode>) {
        try {
            val settings = AppSettings.getInstance(this)
            val nonWorkdayIds = mutableListOf<String>()
            val workdayIds = mutableListOf<String>()
            for (ep in episodes) {
                val dateStr = ep.broadcastAt?.take(10) ?: continue
                val id = ep.id ?: continue
                if (id.isBlank()) continue
                if (com.radio.app.utils.WorkdayCalendar.isNonWorkday(dateStr)) {
                    nonWorkdayIds.add(id)
                } else {
                    workdayIds.add(id)
                }
            }
            val markedCount = settings.markAutoNoPreprocessBatch(this, nonWorkdayIds)
            val clearedCount = settings.reconcileAutoNoPreprocessForIds(this, workdayIds)
            if (markedCount > 0 || clearedCount > 0) {
                writePreCacheLog(
                    "markNonWorkdayEpisodesNoPreprocess: 自动标记 $markedCount 条（休息日，含法定节假日/调休放假），" +
                        "撤销旧周末自动标记 $clearedCount 条（调休上班日），手动标记未动"
                )
            }
        } catch (e: Exception) {
            writePreCacheLog("markNonWorkdayEpisodesNoPreprocess: error: ${e.message}")
        }
    }

    /**
     * 预缓存完成后显示一次汇总通知（仅当有下载时）
     */
    private fun showPrecacheCompleteNotification() {
        val settings = AppSettings.getInstance(this)
        val targetCount = settings.preloadCacheCount
        // Issue 8 Fix: count only FUTURE cached episodes (after the current one), not ALL
        // files. Counting all files is wrong because it includes old episodes and the
        // currently playing one, so the guard passed even when no future episodes were
        // actually cached (causing this function to be reached with precacheCompletedCount=0).
        // [v2.1.0] Use centralized cache dir
        val episodesDir = com.radio.app.RadioApplication.getEpisodesCacheDir(this@RadioPlaybackService)
        val cachedFiles = episodesDir.listFiles()?.filter { it.isFile && it.length() > 1024 } ?: emptyList()
        val cachedNames = cachedFiles.map { it.name }.toSet()
        val preCacheList = prunePreCacheList()  // v3.1.257: 先裁剪过期/过远节目，读取有界净化后的队列
        val currentEp = currentEpisode
        val currentIdx = if (currentEp != null)
            preCacheList.indexOfFirst { it.id == currentEp.id || it.audioUrl == currentEp.audioUrl } else -1
        val cachedCount = if (currentIdx >= 0) {
            var count = 0
            for (i in (currentIdx + 1) until preCacheList.size) {
                val ep = preCacheList[i]
                val fileName = extractCacheFileName(ep.audioUrl)
                if (fileName in cachedNames) count++
            }
            count
        } else {
            // Fallback: current episode not in list, count all files
            cachedFiles.size
        }
        writeServiceLog("notification", "showPrecacheCompleteNotification: called, futureCachedCount=$cachedCount, targetCount=$targetCount, precacheNotificationShown=$precacheNotificationShown")
        if (cachedCount < targetCount) {
            writeServiceLog("notification", "showPrecacheCompleteNotification: SKIPPED - futureCachedCount=$cachedCount < targetCount=$targetCount, NOT showing complete notification")
            return
        }
        if (precacheNotificationShown) {
            writeServiceLog("notification", "showPrecacheCompleteNotification: already shown for this session, skipping. count=$precacheCompletedCount, files=${synchronized(precacheCompletedFileNames) { precacheCompletedFileNames.toList() }}")
            return
        }
        if (precacheCompletedCount <= 0) {
            isPrecaching = false
            precacheNotificationShown = true  // Prevent repeated calls with count=0
            writeServiceLog("notification", "showPrecacheCompleteNotification: no new files pre-cached (count=0), setting precacheNotificationShown=true to prevent repeats")
            return
        }
        val count = precacheCompletedCount
        val fileNames = synchronized(precacheCompletedFileNames) {
            precacheCompletedFileNames.toList()
        }
        precacheCompletedCount = 0
        synchronized(precacheCompletedFileNames) {
            precacheCompletedFileNames.clear()
        }
        isPrecaching = false

        val msg = "预缓存完成：${count}个文件"
        writeServiceLog("notification", "showPrecacheCompleteNotification: count=$count, files=$fileNames, isPrecaching was=$isPrecaching, msg=$msg")

        val namesText = if (fileNames.isNotEmpty()) {
            fileNames.joinToString("、")
        } else {
            ""
        }
        val contentText = if (namesText.isNotBlank()) {
            "预缓存完成：${count}个文件（${namesText}）"
        } else {
            "预缓存完成：${count}个文件"
        }
        val notification = NotificationCompat.Builder(this, RadioApplication.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("预缓存完成")
            .setContentText(msg)
            .setAutoCancel(true)
            .setOngoing(false)
            .setStyle(NotificationCompat.BigTextStyle().bigText("$msg\n${fileNames.take(5).joinToString("、")}${if (fileNames.size > 5) "..." else ""}"))
            .build()
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        precacheNotificationShown = true
        writeServiceLog("notification", "showPrecacheCompleteNotification: SHOWING notification, count=$count, content='$contentText', files=$fileNames, notificationId=1001")
        writeServiceLog("notification", "showPrecacheCompleteNotification: about to show notification with ID=1001, title='预缓存完成', text='$msg', files=$fileNames")
        writeServiceLog("notification", "showPrecacheCompleteNotification: manager.notify(1001) precache complete, count=$count")
        manager.notify(1001, notification)
    }

    /**
     * 跨天获取更多节目用于预缓存
     * 仅向未来方向获取（当前播放节目向未来数10个）
     * 最多获取20天
     */
    private fun fetchMoreDaysForPreCache(existingList: List<Episode>, cachedFiles: List<File>): List<Episode> {
        val prefs = getSharedPreferences("precache_list", MODE_PRIVATE)
        val stationId = prefs.getString("station_id", null) ?: currentEpisode?.stationId
        // v3.2.25-fix: startDate 优先当前播放节目日期。prefs current_date 可能陈旧
        //（由 setPreCacheEpisodeList 用列表首元素日期写入），陈旧基准会把扫描推进到
        // 当前播放日期之前/卡死上限，导致预缓存拉不到当前日期之后的节目。
        val startDate = currentEpisode?.broadcastAt?.take(10) ?: prefs.getString("current_date", null)
        val daysFetched = prefs.getInt("days_fetched", 0)

        if (stationId.isNullOrBlank() || startDate.isNullOrBlank()) {
            writePreCacheLog("fetchMoreDaysForPreCache: missing stationId or startDate")
            return existingList
        }

        // v3.1.59: 增加取数范围，优先处理近期但不限于近期
        // v3.1.257-fix: 上限由 30 收紧到 MAX_PRELOAD_FUTURE_DAYS，避免为凑够 targetCount 个
        // "有效(非disliked/no-preprocess)可下载节目"而把未来30天×每天12档全拉进 preCacheList，
        // 造成 preCacheList 累积到数百条、预缓存/播放计划任务被未来节目占满(耗尽)。
        // v3.2.26-fix: 删除"days_fetched 达上限即提前返回卡死"。days_fetched 仅作为扫描断点
        // 位置（offset 起始），不再是停止开关；否则预缓存到达上限后彻底停止（日志表现为
        // 一直 "limit reached"，预缓存不再推进）。上限只在 while 循环兜底：远端持续无节目时
        // 最多往后扫 MAX_PRELOAD_FUTURE_DAYS 天即静默停下，防止无界扫描刷日志/刷请求。
        val maxDays = MAX_PRELOAD_FUTURE_DAYS

        val dateFormat = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault())
        dateFormat.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")

        val resultList = existingList.toMutableList()
        val cachedNames = cachedFiles.map { it.name }.toSet()

        // v3.1.275-fix: 多天循环推进——单日无新增（API 空 / 构造 URL 全部已覆盖 / 全部被过滤）时
        // 继续尝试后续日期，直到找到新增节目或达到 maxDays。
        // 根因：此前只尝试一天（offset=daysFetched+1），失败后调用方因 size 不变直接 break；
        // 而 days_fetched 在 base 日期变化/列表刷新时会被重置为 0，导致永远从 offset=+1 重复
        // 构造已覆盖日期（如一年前的 2025-05-13：API 返回空，构造 URL 又与 preCacheList 中
        // 已存在的完全相同 → 全部去重失败 → "returning 105 (was 105)"，永远取不到更远日期）。
        var lastAttemptedOffset = daysFetched
        var attemptOffset = daysFetched + 1
        var addedAny = false
        val baseCal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("Asia/Shanghai"))
        baseCal.time = dateFormat.parse(startDate) ?: return existingList
        baseCal.set(java.util.Calendar.HOUR_OF_DAY, 0)
        baseCal.set(java.util.Calendar.MINUTE, 0)
        baseCal.set(java.util.Calendar.SECOND, 0)
        baseCal.set(java.util.Calendar.MILLISECOND, 0)

        while (attemptOffset <= maxDays && !addedAny) {
            try {
                val cal = (baseCal.clone() as java.util.Calendar)
                cal.add(java.util.Calendar.DAY_OF_YEAR, attemptOffset)
                val targetDate = dateFormat.format(cal.time)

                // v3.2.21-fix: 周末数据被过滤时顺延到下周一，勿直接跳过周末（结构性解释见
                // buildPlaybackSchedule 同一v3.2.21注释）。预缓存循环按 attemptOffset 逐日推进，
                // 周末拉到的节目会被下方 disliked/no-preprocess 过滤而 addedAny 保持 false，
                // 循环自然走到下周一取到有效节目，无需在此 continue 跳过（曾用continue，被用户否定）。
                writePreCacheLog("fetchMoreDaysForPreCache: fetching $stationId on $targetDate (offset=+$attemptOffset)")

                val apiService = com.radio.app.network.EpisodeApiService.getInstance()
                val newEpisodes = apiService.fetchEpisodesByDateSync(stationId, targetDate)

                if (newEpisodes != null && newEpisodes.isNotEmpty()) {
                val settings = AppSettings.getInstance(this)
                // v3.1.275-fix: 每次循环内重新计算 existingUrls，resultList 会随循环增长
                //（此前构造的节目也参与去重），不能在函数开头一次性固定。
                val existingUrls = resultList.map { it.audioUrl }.toSet()
                // v2.4.92: Do NOT exclude episodes whose audio is already cached.
                // Previously, `extractCacheFileName(ep.audioUrl) !in cachedNames` filtered them out,
                // which meant cached episodes were never added to the preCacheList, so the subtitle
                // patrol could never find them for subtitle generation. Now we only filter by URL
                // duplicates, disliked status and no-preprocess status — the download logic already skips cached files.
                // v3.0.5-fix: 恢复“无需预处理”节目的预缓存跳过设置。
                // v3.2.28-fix: 预筛被同列表更早开始长节目完全覆盖的占位条目（如《听朗读》
                // 19:00-24:00 覆盖 21:00-24:00《节目》——该录制文件实际不存在，只存在于
                // API/构造的普通档位猜测中）。被完全覆盖说明该时段已被更早开始的节目占用。
                val coveredPlaceholderIds = newEpisodes.filter { ep ->
                    val es = ep.startTime
                    val ee = ep.endTime
                    val isPlaceholder = ep.title.isNullOrBlank() || ep.title == "节目" || ep.title == "未知节目"
                    isPlaceholder && es > 0 && ee > es && newEpisodes.any { other ->
                        other !== ep && other.audioUrl != ep.audioUrl &&
                            other.startTime > 0 && other.endTime > other.startTime &&
                            other.startTime <= es && other.endTime >= ee
                    }
                }.mapNotNull { it.id }.toSet()
                val validNewEpisodes = newEpisodes.filter { ep ->
                    if (ep.audioUrl.isBlank()) {
                        writePreCacheLog("fetchMoreDaysForPreCache: SKIP ${ep.id} (${ep.title}) - blank audioUrl")
                        false
                    } else if (ep.audioUrl in existingUrls) {
                        writePreCacheLog("fetchMoreDaysForPreCache: SKIP ${ep.id} (${ep.title}) - already in existingUrls")
                        false
                    } else if (!ep.audioUrl.startsWith("http")) {
                        writePreCacheLog("fetchMoreDaysForPreCache: SKIP ${ep.id} (${ep.title}) - non-http url: ${ep.audioUrl}")
                        false
                    } else if (ep.id in coveredPlaceholderIds) {
                        writePreCacheLog("fetchMoreDaysForPreCache: SKIP ${ep.id} (${ep.title}) - covered by earlier longer episode (fake slot)")
                        false
                    } else if (settings.isDisliked(ep.id) || settings.isDislikedByTitle(ep.stationId, ep.title)) {
                        // v3.2.95: 不喜欢节目照常入库（仍不自动播放、不自动预处理），
                        // 保证每天节目单完整，延播判定不必依赖 preCacheList 是否恰好保留 disliked
                        writePreCacheLog("fetchMoreDaysForPreCache: KEEP ${ep.id} (${ep.title}) - disliked, saved to DB")
                        true
                    } else if (settings.isNoPreprocess(ep.id ?: "")) {
                        writePreCacheLog("fetchMoreDaysForPreCache: SKIP ${ep.id} (${ep.title}) - no-preprocess")
                        false
                    } else {
                        true
                    }
                }
                writePreCacheLog("fetchMoreDaysForPreCache: got ${newEpisodes.size} episodes for $targetDate, ${validNewEpisodes.size} valid new")
                // v3.1.118: 将API返回的节目信息（duration、startTime、endTime、title等）持久化到数据库，
                // 避免节目单列表显示未知时长，确保预缓存完整性检查能查到完整节目单
                if (validNewEpisodes.isNotEmpty()) {
                    // v3.2.87: 记录 API 路径最终写入数据库的 date 与 title，覆盖问题二盲区。
                    validNewEpisodes.take(20).forEach { ep ->
                        val d = (ep.broadcastAt ?: "").take(10)
                        writePreCacheLog("TITLE_DB_WRITE targetDate=$targetDate source=api date=$d dow=${dayOfWeekOfDate(d)} title=${ep.title} id=${ep.id}")
                    }
                    try {
                        RadioDatabaseHelper.getInstance(this@RadioPlaybackService).saveEpisodeInfos(validNewEpisodes)
                        writePreCacheLog("fetchMoreDaysForPreCache: saved ${validNewEpisodes.size} episodes to DB for $targetDate")
                    } catch (e: Exception) {
                        writePreCacheLog("fetchMoreDaysForPreCache: DB save error: ${e.message}")
                    }
                    // v3.1.200-fix: 验证该日期节目单完整性——手动刷新（forceRefresh=true）始终从API获取
                    // 全部节目，但ensureScheduleComplete只在triggerPreCache开头对当前日期执行一次。
                    // 当preCache获取新日期（targetDate）后，该日期的节目单可能不完整（API返回部分数据
                    // 或未来日期返回空列表后靠URL构造的节目列表），需要用ensureScheduleComplete再验证一次。
                    try {
                        val scheduleComplete = ensureScheduleComplete(stationId, targetDate)
                        writePreCacheLog("fetchMoreDaysForPreCache: ensureScheduleComplete for $targetDate = $scheduleComplete")
                    } catch (e: Exception) {
                        writePreCacheLog("fetchMoreDaysForPreCache: ensureScheduleComplete error for $targetDate: ${e.message}")
                    }
                }
                if (validNewEpisodes.isEmpty()) {
                    // v3.1.275-fix: 该日期 API 有数据但全部已被覆盖/过滤（重复、disliked 等），
                    // 视为已覆盖，跳过并尝试下一天
                    writePreCacheLog("fetchMoreDaysForPreCache: all ${newEpisodes.size} episodes for $targetDate already covered/filtered, trying next day")
                } else {
                    resultList.addAll(validNewEpisodes)
                    addedAny = true
                }
            } else {
                writePreCacheLog("fetchMoreDaysForPreCache: no episodes for $targetDate, trying URL construction")
                // v3.2.28-fix: 构造前先查 DB——手动刷新/之前 API 成功时该日期可能已有真实节目入库。
                // 直接用真实节目兜底，避免按普通档位模板/历史槽位猜测出不存在的录制文件
                //（如《听朗读》19:00-24:00 整段长节目被拆出 21:00-24:00《节目》，文件并不存在）。
                var dbRealForDate: List<Episode> = emptyList()
                try {
                    dbRealForDate = RadioDatabaseHelper.getInstance(this@RadioPlaybackService)
                        .getEpisodesByDateAndStation(stationId, targetDate)
                } catch (_: Exception) {}
                val dbValid = dbRealForDate.filter {
                    it.audioUrl?.startsWith("http") == true && it.startTime > 0 && it.endTime > it.startTime
                }
                if (dbValid.size >= 2) {
                    val existingUrlsNow = resultList.map { it.audioUrl }.toSet()
                    val fresh = dbValid.filter { it.audioUrl !in existingUrlsNow }
                    if (fresh.isNotEmpty()) {
                        resultList.addAll(fresh)
                        addedAny = true
                        writePreCacheLog("fetchMoreDaysForPreCache: DB fallback ${fresh.size} real episodes for $targetDate (skip URL construction)")
                    } else {
                        writePreCacheLog("fetchMoreDaysForPreCache: DB has ${dbValid.size} real episodes for $targetDate but all already covered, skip construction")
                    }
                    // 无论 fresh 是否为空，该日期都以 DB 真实数据为准，不再走 URL 构造。
                    // v3.2.31-fix: 必须先递增 attemptOffset 再 continue——continue 会跳过循环体
                    // 末尾的 "if (!addedAny) attemptOffset++"，此前导致同一日期（如 2025-07-19）
                    // 无限循环：fetching(offset=+1)→no episodes→DB已覆盖→continue→重复，
                    // 每 ~10ms 一轮刷出几十万行日志（用户实测一小时 70 多 MB，58 万行占 99.7%）。
                    attemptOffset++
                    continue
                }
                // Issue 7 Fix: 网络抓取失败时，根据已保存节目的时间段和 URL 模式构造节目，
                // 让 preCacheList 能持续增长，避免永远停留在 6 个节目。
                val savedList = loadEpisodeList()
                // 已知真实节目（savedList 同日期 + resultList 同日期 + DB 该日期），
                // 供下方构造时隙覆盖检测：slot 被真实长节目完全覆盖时跳过构造
                val knownRealForDate = (savedList.filter { it.broadcastAt?.take(10) == targetDate } +
                        resultList.filter { it.broadcastAt?.take(10) == targetDate } + dbRealForDate)
                    .filter { it.startTime > 0 && it.endTime > it.startTime }
                // v3.1.275-fix: 每次循环内重新计算 existingUrls（resultList 随循环增长）
                val existingUrls = resultList.map { it.audioUrl }.toSet()
                // 从已保存节目中提取时间段（如 0700_0900），按时间段起始时间排序，
                // 确保slotIdx映射到正确的节目播出顺序（v3.1.212-fix）
                var timeSlots = savedList.mapNotNull { ep ->
                    val url = ep.audioUrl ?: ""
                    val parts = url.substringAfterLast("/").substringBefore(".").split("_")
                    if (parts.size >= 4) "${parts[2]}_${parts[3]}" else null
                }.distinct().sortedBy { slot ->
                    slot.substringBefore("_").toIntOrNull() ?: 0
                }
                // v3.1.275-fix: savedList 为空或无法解析时间段时，用默认8档模板兜底，
                // 避免一年前历史日期（API 返回空 + savedList 空/跨天数据）完全无法构造 → "返回空"
                if (timeSlots.isEmpty()) {
                    timeSlots = listOf("0000_0700", "0700_0900", "0900_1200", "1200_1400", "1400_1700", "1700_1900", "1900_2100", "2100_2400")
                    writePreCacheLog("fetchMoreDaysForPreCache: savedList 无法提取时间段(${savedList.size}条)，使用默认8档模板")
                }
                // v3.1.279-fix: 槽号确定性映射——学习并持久化「开始时间HH:mm → 节目表序号」。
                // 学习源：savedList（API节目）+ DB历史记录。老用户DB中已有API版（1/3/9）记录，
                // 学习后构造版ID与API版一致，PCM文件名与通知标题恢复正常。
                learnSlotIndexMap(stationId, savedList)
                try {
                    val dbHistory = RadioDatabaseHelper.getInstance(this@RadioPlaybackService)
                        .getEpisodeInfosByStation(stationId, 300)
                    if (dbHistory.isNotEmpty()) {
                        learnSlotIndexMap(stationId, dbHistory)
                        writePreCacheLog("fetchMoreDaysForPreCache: learned slot index map from DB (${dbHistory.size}条历史记录)")
                    }
                } catch (_: Exception) {}
                val slotIndexMap = loadSlotIndexMap(stationId)
                if (slotIndexMap.isNotEmpty()) {
                    writePreCacheLog("fetchMoreDaysForPreCache: slot index map (${slotIndexMap.size}项): ${slotIndexMap.entries.sortedBy { it.key }.joinToString { "${it.key}=${it.value}" }}")
                }
                val newDateStr = targetDate.replace("-", "")
                // 与 fetchCrossDayEpisode 保持一致：从 URL 推导 pathPrefix，避免硬编码 base 路径
                val sampleUrl = savedList.firstOrNull { !it.audioUrl.isNullOrBlank() }?.audioUrl
                    ?: currentEpisode?.audioUrl ?: ""
                val pathPrefix = if (sampleUrl.isNotBlank()) sampleUrl.substringBeforeLast("/").substringBeforeLast("/") else "https://new-file.hntv.tv/bdmz/data/new_record"
                var stationPart = if (sampleUrl.isNotBlank()) sampleUrl.substringAfterLast("/").substringBefore("_") else stationId
                if (stationPart.isBlank()) stationPart = stationId
                var constructedCount = 0
                var dupCount = 0
                var coveredSlotCount = 0
                var placeholderSkipCount = 0
                var unMappedCounter = 0
                for ((_, slot) in timeSlots.withIndex()) {
                    // v3.2.28-fix: 构造时隙覆盖检测——slot 时间段被同日期已知真实节目完全覆盖时
                    // 跳过构造（如《听朗读》19:00-24:00 覆盖 21:00-24:00：该录制文件不存在，
                    // 构造出来只会污染节目单并导致预缓存死循环下载失败）。
                    var slotStartMs = 0L
                    var slotEndMs = 0L
                    val slotParts = slot.split("_")
                    if (slotParts.size == 2 && slotParts[0].length >= 4 && slotParts[1].length >= 4) {
                        try {
                            val dfT = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
                            dfT.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
                            slotStartMs = dfT.parse("$targetDate ${slotParts[0].substring(0, 2)}:${slotParts[0].substring(2, 4)}")?.time ?: 0L
                            slotEndMs = dfT.parse("$targetDate ${slotParts[1].substring(0, 2)}:${slotParts[1].substring(2, 4)}")?.time ?: 0L
                        } catch (_: Exception) {}
                    }
                    if (slotStartMs > 0 && slotEndMs > slotStartMs) {
                        // v3.2.29-fix: 覆盖判定兜底——真实长节目 endTime 无效（API 仅返回 beginTime）
                        // 时，若该真实节目是"当天最后一个节目"（startTime 最大）且 slot 开始时间不早于它，
                        // 同样视为覆盖（如《听朗读》19:00-24:00 整段长节目，其后无真实节目）。
                        val coveringEp = knownRealForDate.firstOrNull { it.startTime <= slotStartMs && it.endTime >= slotEndMs }
                            ?: knownRealForDate.filter { it.startTime > 0 }.maxByOrNull { it.startTime }?.takeIf { last ->
                                last.startTime <= slotStartMs && (last.endTime <= 0 || last.endTime > slotStartMs)
                            }
                        if (coveringEp != null) {
                            coveredSlotCount++
                            writePreCacheLog("fetchMoreDaysForPreCache: SKIP construct $slot on $targetDate - covered by real episode '${coveringEp.title}' ${coveringEp.startTime}~${coveringEp.endTime}")
                            continue
                        }
                    }
                    val constructedUrl = "$pathPrefix/jmd_$newDateStr/${stationPart}_${newDateStr}_$slot.mp4"
                    if (constructedUrl in existingUrls) {
                        // v3.1.275-fix: 该时段 URL 已存在（此前已构造过/API 已有）→ 视为已覆盖，跳过
                        dupCount++
                        writePreCacheLog("fetchMoreDaysForPreCache: constructed URL already covered for $slot: $constructedUrl")
                        continue
                    }
                    // v3.1.279-fix: 槽号确定性映射。优先查「开始时间→节目表序号」映射，
                    // 保证构造版ID与API版ID（stationId-date-i，如1/3/9）一致；
                    // 未命中时从timeSlots.size起递增兜底，避免与映射值冲突导致ID重复。
                    val slotStart = slot.substringBefore("_")
                    val slotStartTime = if (slotStart.length >= 4) "${slotStart.substring(0, 2)}:${slotStart.substring(2, 4)}" else null
                    val mappedIdx = slotStartTime?.let { slotIndexMap[it] }
                    val slotIdx = mappedIdx ?: (timeSlots.size + unMappedCounter++)
                    val constructedId = "$stationId-$targetDate-$slotIdx"
                    // 防同ID冲突：同一日期内ID必须唯一（映射命中与兜底值可能碰撞）
                    if (resultList.any { it.id == constructedId }) {
                        dupCount++
                        writePreCacheLog("fetchMoreDaysForPreCache: SKIP $constructedId - duplicate id for slot=$slot (mappedIdx=$mappedIdx)")
                        continue
                    }
                    if (mappedIdx != null) {
                        writePreCacheLog("fetchMoreDaysForPreCache: slot=$slot mapped to idx=$mappedIdx (from slot index map)")
                    }
                    // [v2.1.6] Use stationId (not stationPart) in episode.id to match API format
                    // This prevents duplicate PCM files (e.g., sijiache-20240712-0700 vs henan-private-car-2024-07-12-0)
                    // v3.2.87: 标题选择路径埋点，记录来源、日期与星期，便于下次直接判定是否复现。
                    val targetDowLog = dayOfWeekOfDate(targetDate)
                    var titleSource = ""
                    // v3.1.212-fix: 标题匹配。先按时间槽匹配，失败后按slotIdx取对应位置标题
                    var constructedTitle = savedList.firstOrNull {
                        val parts = it.audioUrl?.substringAfterLast("/")?.substringBefore(".")?.split("_") ?: emptyList()
                        // v3.2.81-fix: 时段匹配必须同时限定"该条目属于目标日期"，
                        // 否则跨天 savedList 会把别天同时间段节目标题安到本日期（污染根因之一）
                        (it.broadcastAt ?: "").take(10) == targetDate &&
                            parts.size >= 4 && "${parts[2]}_${parts[3]}" == slot &&
                            // v3.2.88: 构造行标题本身就是错的，禁止作为标题来源
                            !isConstructedEpisodeRow(it) && isEffectiveTitle(it.title)
                    }?.title
                    if (!constructedTitle.isNullOrBlank()) titleSource = "savedList-sameDate"
                    if (constructedTitle.isNullOrBlank() && slotIdx < savedList.size &&
                        savedList.all { (it.broadcastAt ?: "").take(10) == targetDate && !isConstructedEpisodeRow(it) } &&
                        isEffectiveTitle(savedList[slotIdx].title)) {
                        // v3.2.81-fix: 序号回退仅允许 savedList 全部属于目标日期时使用。
                        // savedList 是跨天数据时按 slotIdx 取标题会把别天节目安到本日期（污染根因之一）。
                        constructedTitle = savedList[slotIdx].title
                        titleSource = "savedList-slotIdx"
                    }
                    // v3.1.279-fix: savedList无匹配（为空/跨天数据）时，从DB历史节目按时段反查真实标题，
                    // 避免构造版使用占位标题"节目"导致分段通知标题错误。
                    // v3.2.81-fix: 反查必须带目标日期约束（同月同日 > 同星期几 > 放弃），
                    // 否则周日会拿到工作日的《下班路上-全城娱乐》（只按时段匹配的污染根因）。
                    if (constructedTitle.isNullOrBlank()) {
                        constructedTitle = queryTitleFromDbHistory(stationId, slot, targetDate)
                        if (constructedTitle.isNullOrBlank()) {
                            titleSource = "placeholder"
                            writePreCacheLog("fetchMoreDaysForPreCache: no effective title for slot=$slot, using placeholder")
                        } else {
                            titleSource = "dbHistory"
                            writePreCacheLog("fetchMoreDaysForPreCache: title for slot=$slot from DB history: $constructedTitle")
                        }
                    }
                    // v3.2.29-fix: 占位标题构造跳过——constructedTitle 仍为占位（空白/"节目"/"未知节目"）
                    // 时，该 slot 在该日期没有真实节目依据，构造的 URL 纯属猜测（文件多半不存在），
                    // 落库只会污染节目单（《节目》21:00-24:00 刷新不掉的根因）。直接跳过构造，
                    // 不加入 resultList、不落库；后续日期/真实数据到来时自然补上。
                    if (constructedTitle.isNullOrBlank() || constructedTitle == "节目" || constructedTitle == "未知节目") {
                        placeholderSkipCount++
                        writePreCacheLog("fetchMoreDaysForPreCache: SKIP construct $slot on $targetDate - placeholder title, no real program basis (fake slot)")
                        continue
                    }
                    // v3.1.207-fix: 从timeSlot解析startTime，确保构造节目有正确的开始时间戳
                    var derivedStartTime = 0L
                    var derivedEndTime = 0L
                    var derivedDuration = 0L
                    // v3.1.276-fix: 提取slot起始时间，构造完整broadcastAt（"yyyy-MM-ddTHH:mm:ss"）。
                    // 根因：此前broadcastAt只存日期（如"2025-05-22"），EpisodeAdapter按完整时间格式
                    // 解析失败→回退显示纯日期字符串（无开始时间）；且DB按broadcast_at ASC排序时
                    // 纯日期串排在带时间戳的API节目之前，导致预缓存节目排最前。
                    var slotStartHour = ""
                    var slotStartMin = ""
                    if (slot.length >= 5 && slot.contains("_")) {
                        val parts = slot.split("_")
                        if (parts.size == 2 && parts[0].length >= 4 && parts[1].length >= 4) {
                            try {
                                val dateFormatForTime = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
                                dateFormatForTime.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
                                val startHour = parts[0].substring(0, 2).toIntOrNull() ?: 0
                                val startMin = parts[0].substring(2, 4).toIntOrNull() ?: 0
                                val endHour = parts[1].substring(0, 2).toIntOrNull() ?: 0
                                val endMin = parts[1].substring(2, 4).toIntOrNull() ?: 0
                                slotStartHour = parts[0].substring(0, 2)
                                slotStartMin = parts[0].substring(2, 4)
                                derivedStartTime = dateFormatForTime.parse("$targetDate $startHour:$startMin")?.time ?: 0L
                                derivedEndTime = dateFormatForTime.parse("$targetDate $endHour:$endMin")?.time ?: 0L
                                derivedDuration = if (derivedEndTime > derivedStartTime) (derivedEndTime - derivedStartTime) / 1000 else 7200L
                            } catch (_: Exception) {}
                        }
                    }
                    val constructedBroadcastAt = if (slotStartHour.length == 2 && slotStartMin.length == 2) {
                        "$targetDate" + "T" + slotStartHour + ":" + slotStartMin + ":00"
                    } else {
                        targetDate
                    }
                    val constructedEp = Episode(
                        id = "$stationId-$targetDate-$slotIdx",
                        title = constructedTitle ?: "节目",
                        audioUrl = constructedUrl,
                        stationId = stationId,
                        broadcastAt = constructedBroadcastAt,
                        startTime = derivedStartTime,
                        endTime = derivedEndTime,
                        duration = derivedDuration
                    )
                    resultList.add(constructedEp)
                    // v3.1.207-fix: 持久化构造节目到DB，便于enrichEpisodeFromDbIfNeeded后续查找
                    try {
                        RadioDatabaseHelper.getInstance(this@RadioPlaybackService).saveEpisodeInfos(listOf(constructedEp))
                    } catch (_: Exception) {}
                    constructedCount++
                    writePreCacheLog("fetchMoreDaysForPreCache: constructed episode: ${constructedEp.id}, title=${constructedTitle ?: "节目"}, url=$constructedUrl")
                    // v3.2.87: 记录最终写入数据库的 date 与 title（问题二错配判定依据）
                    writePreCacheLog("TITLE_DECISION targetDate=$targetDate targetDow=$targetDowLog slot=$slot source=$titleSource title=${constructedEp.title} dbDate=${constructedEp.broadcastAt} urlDate=${newDateStr} id=${constructedEp.id}")
                }
                if (constructedCount > 0) {
                    addedAny = true
                    writePreCacheLog("fetchMoreDaysForPreCache: constructed $constructedCount new episodes for $targetDate ($dupCount slots already covered, $coveredSlotCount slots covered by real episodes, $placeholderSkipCount slots skipped as placeholder)")
                } else {
                    writePreCacheLog("fetchMoreDaysForPreCache: URL construction produced no new episodes for $targetDate ($dupCount slots already covered, $coveredSlotCount slots covered by real episodes, $placeholderSkipCount slots skipped as placeholder), trying next day")
                }
            }
                lastAttemptedOffset = attemptOffset
            } catch (e: Exception) {
                writePreCacheLog("fetchMoreDaysForPreCache: error: ${e.message}")
            }
            if (!addedAny) attemptOffset++
        }

        prefs.edit().putInt("days_fetched", lastAttemptedOffset).apply()
        // v3.1.207-fix: 与buildPlaybackSchedule保持一致，使用节目ID序号排序
        // v3.1.212-fix: 同步改用startTime为主排序，与buildPlaybackSchedule一致。
        // 先推导startTime（构造节目的startTime已在构造时设置，API节目需要从broadcastAt推导）
        // 注意：resultList是MutableList，不能直接reassign，用sortWith原地排序。
        val resultListCopy = resultList.map { ep ->
            if (ep.startTime <= 0 && !ep.broadcastAt.isNullOrBlank() && ep.broadcastAt!!.length >= 16) {
                try {
                    val sdf = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.getDefault())
                    sdf.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
                    val parsedTime = sdf.parse(ep.broadcastAt!!)?.time ?: 0L
                    if (parsedTime > 0) ep.copy(startTime = parsedTime) else ep
                } catch (_: Exception) { ep }
            } else ep
        }.sortedWith(
            compareBy<Episode> { it.broadcastAt?.take(10) ?: "" }
                .thenBy { extractEpisodeIndex(it) }
                .thenBy { it.startTime }
        )
        resultList.clear()
        resultList.addAll(resultListCopy)
        writePreCacheLog("fetchMoreDaysForPreCache: returning ${resultList.size} episodes (was ${existingList.size}), sorted by episode index")
        return resultList
    }

    // ===== v3.1.279-fix: 槽号确定性映射 =====
    // 根因：构造版节目ID的slotIdx来自timeSlots枚举下标（0/1/2），而API版ID序号是
    // 当天完整节目表序号（1/3/9），两者错位导致PCM文件名与通知标题错误。
    // 方案：学习并持久化「开始时间HH:mm → 节目表序号」映射，构造时优先查映射生成slotIdx，
    // 保证构造版ID与API版ID一致。学习源：savedList（API节目）、本次循环API返回、DB历史记录。

    private fun loadSlotIndexMap(stationId: String): HashMap<String, Int> {
        try {
            val prefs = getSharedPreferences("slot_index_map", Context.MODE_PRIVATE)
            val json = prefs.getString("map_$stationId", "") ?: ""
            if (json.isNotBlank()) {
                val type = object : TypeToken<HashMap<String, Int>>() {}.type
                return Gson().fromJson<HashMap<String, Int>>(json, type) ?: HashMap()
            }
        } catch (_: Exception) {}
        return HashMap()
    }

    private fun saveSlotIndexMap(stationId: String, map: Map<String, Int>) {
        try {
            val prefs = getSharedPreferences("slot_index_map", Context.MODE_PRIVATE)
            prefs.edit().putString("map_$stationId", Gson().toJson(map)).apply()
        } catch (_: Exception) {}
    }

    /** 从一组节目中提取「开始时间HH:mm → 节目表序号」，合并进持久化映射。 */
    private fun learnSlotIndexMap(stationId: String, episodes: List<Episode>) {
        if (episodes.isEmpty()) return
        val merged = loadSlotIndexMap(stationId)
        val apiIdRegex = Regex("^.+\\d{4}-\\d{2}-\\d{2}-\\d+$")
        var changed = false
        for (ep in episodes) {
            val id = ep.id ?: continue
            if (!apiIdRegex.matches(id)) continue
            val idx = id.substringAfterLast("-").toIntOrNull() ?: continue
            if (idx < 0) continue
            val start = parseBroadcastStartHm(ep.broadcastAt) ?: continue
            if (merged[start] == null) {
                merged[start] = idx
                changed = true
            }
        }
        if (changed) saveSlotIndexMap(stationId, merged)
    }

    private fun parseBroadcastStartHm(broadcastAt: String?): String? {
        if (broadcastAt.isNullOrBlank()) return null
        val m = Regex("T(\\d{2}):(\\d{2})").find(broadcastAt) ?: return null
        return m.groupValues[1] + ":" + m.groupValues[2]
    }

    /**
     * 从DB历史节目中按时段反查有效标题（savedList无匹配时的兜底）。
     * v3.2.81-fix: 必须带目标日期约束，禁止跨星期类型取标题。
     * 根因：旧实现只按时段匹配（firstOrNull），周日补拉 1700_1900 槽时命中工作日的
     * 《下班路上-全城娱乐》并以 date=周日 落库，污染周日节目单。
     * 匹配顺序：同月同日 > 同星期几 > 返回 null（放弃构造，宁缺毋滥）。
     */
    private fun queryTitleFromDbHistory(stationId: String, slot: String, targetDate: String): String? {
        try {
            val dbHistory = RadioDatabaseHelper.getInstance(this@RadioPlaybackService)
                .getEpisodeInfosByStation(stationId, 300)
            val candidates = dbHistory.filter { ep ->
                val url = ep.audioUrl ?: ""
                val parts = url.substringAfterLast("/").substringBefore(".").split("_")
                parts.size >= 4 && "${parts[2]}_${parts[3]}" == slot && isEffectiveTitle(ep.title) &&
                    // v3.2.88: 候选池排除构造行，避免用被污染的标题再次污染新日期
                    !isConstructedEpisodeRow(ep)
            }
            if (candidates.isEmpty()) {
                writePreCacheLog("TITLE_DB targetDate=${targetDate.take(10)} dow=${dayOfWeekOfDate(targetDate.take(10))} slot=$slot candidates=0 result=giveUp(noCandidate)")
                return null
            }
            val targetDay = targetDate.take(10)
            val targetDow = dayOfWeekOfDate(targetDay)
            // v3.2.87: 记录候选来源（来自哪天、星期几、标题），便于直接判断是否跨星期错配。
            val sample = candidates.take(3).joinToString(" | ") {
                "date=${(it.broadcastAt ?: "").take(10)} dow=${dayOfWeekOfDate((it.broadcastAt ?: "").take(10))} title=${it.title}"
            }
            writePreCacheLog("TITLE_DB targetDate=$targetDay dow=$targetDow slot=$slot candidates=${candidates.size} sample=[$sample]")
            // 1) 同月同日（往年同一天）优先
            // v3.2.88: 旧实现比较 take(5) 等于只比较年份前缀，等于没有日期约束；
            // 改为真正比较 MM-dd（月日相同）。
            candidates.firstOrNull { dayOfWeekOfDate((it.broadcastAt ?: "").take(10)) > 0 &&
                (it.broadcastAt ?: "").take(10).takeLast(5) == targetDay.takeLast(5) }
                ?.let {
                    writePreCacheLog("TITLE_DB hit=sameMonthDay srcDate=${(it.broadcastAt ?: "").take(10)} title=${it.title} targetDow=$targetDow")
                    return it.title
                }
            // 2) 同星期几（周日只允许取周日历史）
            if (targetDow > 0) {
                candidates.firstOrNull { dayOfWeekOfDate((it.broadcastAt ?: "").take(10)) == targetDow }
                    ?.let {
                        writePreCacheLog("TITLE_DB hit=sameDow srcDate=${(it.broadcastAt ?: "").take(10)} title=${it.title} targetDow=$targetDow")
                        return it.title
                    }
            }
            // 3) 无同星期历史 → 放弃构造，防止把工作日排班标题安到周末
            writePreCacheLog("TITLE_DB result=giveUp(noSameWeekday) targetDate=$targetDay dow=$targetDow slot=$slot")
            writePreCacheLog("queryTitleFromDbHistory: no same-weekday history for slot=$slot on $targetDay, skip construct")
            return null
        } catch (_: Exception) { return null }
    }

    /** 解析 yyyy-MM-dd 得到 Calendar.DAY_OF_WEEK（时区北京时间）；解析失败返回 -1。 */
    private fun dayOfWeekOfDate(dateStr: String): Int {
        if (dateStr.length < 10) return -1
        return try {
            val sdf = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
            sdf.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
            val d = sdf.parse(dateStr.take(10)) ?: return -1
            val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("Asia/Shanghai"))
            cal.time = d
            cal.get(java.util.Calendar.DAY_OF_WEEK)
        } catch (_: Exception) { -1 }
    }

    /**
     * v3.2.88: 判定一行是否为"构造行"（预缓存拼接出来的节目）。
     * 仅靠 audio_url 含 /jmd_ 会误伤 API 真实节目（真实节目也用同样的 jmd 路径），
     * 因此再叠加：断面 id、占位标题、或 date 与 URL 内嵌日期不一致。
     */
    private fun isConstructedEpisodeRow(ep: Episode): Boolean {
        val url = ep.audioUrl ?: return false
        if (!url.contains("/jmd_")) return false
        if ((ep.id ?: "").contains("-cross")) return true
        if (!isEffectiveTitle(ep.title)) return true
        val m = Regex("/jmd_(\\d{8})/").find(url)?.groupValues?.getOrNull(1) ?: return false
        val urlDate = "${m.substring(0, 4)}-${m.substring(4, 6)}-${m.substring(6, 8)}"
        val d = (ep.broadcastAt ?: "").take(10)
        return d.isNotBlank() && d != urlDate
    }

    private fun isEffectiveTitle(title: String?): Boolean {
        if (title.isNullOrBlank()) return false
        if (title == "节目" || title == "未知节目") return false
        if (title.startsWith("广播节目录音")) return false
        return true
    }

    private fun savePreCacheList(episodes: List<Episode>) {
        // v3.1.207-fix: 强化防护——防止preCacheList被渐进式截断。
        // 旧防护（size<40 && oldSize>100）在oldSize从363被渐进式消耗到10~12后失效。
        // 新防护1：当新列表不足旧列表的一半时直接拦截，保护大列表不被意外截断。
        val oldSize = loadPreCacheList().size
        if (oldSize > 20 && episodes.size < oldSize * 0.5f) {
            writePreCacheLog("savePreCacheList: BLOCKED - size ${episodes.size} < half of existing $oldSize episodes, preserving old list")
            Log.w(TAG, "Pre-cache: BLOCKED saving small list ($episodes.size) when old list has $oldSize episodes")
            return
        }
        // 新防护2：绝对值兜底——当旧列表很大（>100）时，新列表必须至少20个节目
        if (oldSize > 100 && episodes.size < 20) {
            writePreCacheLog("savePreCacheList: BLOCKED (abs) - size ${episodes.size} is far smaller than existing $oldSize episodes, preserving old list")
            Log.w(TAG, "Pre-cache: BLOCKED (abs) saving small list ($episodes.size) when old list has $oldSize episodes")
            return
        }
        val arr = org.json.JSONArray()
        for (ep in episodes) {
            val obj = org.json.JSONObject()
            obj.put("id", ep.id ?: "")
            obj.put("title", ep.title ?: "")
            obj.put("audio_url", ep.audioUrl ?: "")
            obj.put("station_name", ep.stationName ?: "")
            obj.put("station_id", ep.stationId ?: "")
            obj.put("duration", ep.duration)
            obj.put("broadcast_at", ep.broadcastAt ?: "")
            // v3.1.118: 保存startTime/endTime，确保预缓存列表加载后节目信息完整
            obj.put("start_time", ep.startTime)
            obj.put("end_time", ep.endTime)
            arr.put(obj)
        }
        getSharedPreferences("precache_list", MODE_PRIVATE)
            .edit().putString("episodes", arr.toString()).apply()
        writePreCacheLog("savePreCacheList: saved ${episodes.size} episodes")
        Log.d(TAG, "Pre-cache list saved: ${episodes.size} episodes")
    }

    private fun loadPreCacheList(): List<Episode> {
        val prefs = getSharedPreferences("precache_list", MODE_PRIVATE)
        val json = prefs.getString("episodes", "[]") ?: "[]"
        return try {
            val arr = org.json.JSONArray(json)
            val list = mutableListOf<Episode>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val ep = Episode().apply {
                    id = obj.optString("id", "")
                    title = obj.optString("title", "")
                    audioUrl = obj.optString("audio_url", "")
                    stationName = obj.optString("station_name", "")
                    stationId = obj.optString("station_id", "")
                    duration = obj.optLong("duration", 0)
                    broadcastAt = obj.optString("broadcast_at", "")
                    // v3.1.118: 恢复startTime/endTime
                    startTime = obj.optLong("start_time", 0)
                    endTime = obj.optLong("end_time", 0)
                }
                if (ep.audioUrl.isNotBlank()) list.add(ep)
            }
            list
        } catch (e: Exception) {
            emptyList()
        }
    }

    // v3.1.257: 主动裁剪预缓存队列中的"过期/过远"节目，根治"计划任务耗尽"。
    // 根因：v3.1.207 在 savePreCacheList 加的防截断防护（新列表<旧的一半/大列表<20 即拦截）
    // 会把无界跨天扩展产生的已污染大列表（曾达369条，覆盖未来30天×每天12档）锁死，
    // 使其永远无法收敛，未来节目占满预缓存/播放计划任务 = 耗尽。
    // 这里"绕过该防护"针对性地做有界清理：仅移除广播日期能精确解析、
    // 且"距今 > MAX_PRELOAD_FUTURE_DAYS 天（过远）或距今 >= 30 天前（过期）"的节目；
    // 今天/近几天/日期未知的节目一律保留，不误伤有效内容。
    // 返回裁剪后的列表，供 triggerPreCache / buildPlaybackSchedule 直接使用。
    private fun prunePreCacheList(): List<Episode> {
        val original = loadPreCacheList()
        if (original.isEmpty()) return original
        val dayMs = 86400000L
        val df = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault())
        df.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
        // v3.1.259-fix: 裁剪基准由"系统当前时间"改为"当前播放节目当天日期"。
        // 根因（schedule.log 佐证）：用户回放的是历史节目（如广播日期 2025-04-01），
        // 而此时系统时间已是当天/未来（如 2026-09），旧逻辑按系统时间把这些历史节目的
        // 预缓存全部判为"过早/过期"清空（preCacheList 155→8→2→0），导致 combinedList
        // 骤减、播放计划补不满、界面提示"暂无后续播放计划"。
        // 现改为以 currentEpisode 的广播日期为基准：仅裁剪相对该基准"过早 > MAX_PRELOAD_FUTURE_DAYS 天
        // 或过期 >=30 天前"的节目；回放场景下历史但算"当天/近几天"的节目一律保留。
        // 若 currentEpisode 无有效日期，则回退到系统当前时间兜底。
        val refMs = try {
            val refStr = currentEpisode?.broadcastAt?.take(10)
            if (refStr != null && refStr.length == 10) {
                df.parse(refStr)?.time ?: System.currentTimeMillis()
            } else System.currentTimeMillis()
        } catch (_: Exception) { System.currentTimeMillis() }
        val pruned = original.filter { ep ->
            val d = ep.broadcastAt?.take(10) ?: ""
            if (d.length != 10) return@filter true // 无法解析日期，保守保留
            val ms = try { df.parse(d)?.time } catch (_: Exception) { null } ?: return@filter true
            val diffDays = (refMs - ms) / dayMs
            // v3.2.26: 边界同步放宽为 ±MAX_PRELOAD_FUTURE_DAYS(30天)，与 fetchMoreDaysForPreCache
            // 扫描上限一致，避免"拉进来的节目又被 prune 清掉"的浪费。
            diffDays > -MAX_PRELOAD_FUTURE_DAYS && diffDays < MAX_PRELOAD_FUTURE_DAYS.toLong()
        }
        if (pruned.size < original.size) {
            // 直接写原始存储，绕过 savePreCacheList 的防截断防护（净化已污染大列表）
            val arr = org.json.JSONArray()
            for (ep in pruned) {
                val o = org.json.JSONObject()
                o.put("id", ep.id ?: "")
                o.put("title", ep.title ?: "")
                o.put("audio_url", ep.audioUrl ?: "")
                o.put("station_name", ep.stationName ?: "")
                o.put("station_id", ep.stationId ?: "")
                o.put("duration", ep.duration)
                o.put("broadcast_at", ep.broadcastAt ?: "")
                o.put("start_time", ep.startTime)
                o.put("end_time", ep.endTime)
                arr.put(o)
            }
            getSharedPreferences("precache_list", MODE_PRIVATE)
                .edit().putString("episodes", arr.toString()).apply()
            writePreCacheLog("prunePreCacheList: ${original.size} -> ${pruned.size} (dropped ${original.size - pruned.size})")
        }
        return pruned
    }

    // v3.2.28-fix: 存量净化——删除被同日期真实节目完全覆盖的占位构造条目。
    // 场景（precache.log + 用户反馈佐证）：《听朗读》19:00-24:00 为 5 小时整段长节目，
    // 但普通档位模板/历史槽位会构造出 21:00-24:00《节目》（占位标题），该录制文件
    // 实际不存在，进入 preCacheList/DB 后污染节目单且预缓存永远下载失败。
    // 规则：仅清理"占位标题 + 时间段被同日期另一条（DB 真实节目或列表内条目）
    // 完全覆盖"的条目，不触碰任何真实节目。
    private fun purgeCoveredFakeEpisodes(list: List<Episode>): List<Episode> {
        if (list.size < 2) return list
        val dbHelper = RadioDatabaseHelper.getInstance(this)
        val removeIdx = mutableSetOf<Int>()
        for ((idx, ep) in list.withIndex()) {
            val date = ep.broadcastAt?.take(10) ?: continue
            if (date.length != 10) continue
            // 只清理占位标题（构造《节目》/未知节目/空标题）
            val title = ep.title ?: ""
            val isPlaceholder = title.isBlank() || title == "节目" || title == "未知节目" || title.startsWith("广播节目录音")
            if (!isPlaceholder) continue
            val es = ep.startTime
            val ee = ep.endTime
            if (es <= 0 || ee <= es) continue
            // 覆盖源 1：DB 中该日期同电台的真实节目
            val dbReal = try {
                dbHelper.getEpisodesByDateAndStation(ep.stationId ?: "", date)
            } catch (_: Exception) { emptyList() }
            // v3.2.29-fix: 覆盖判定统一走 isCoveredByRealEpisode（含 endTime 无效时的
            // 最后节目兜底规则），与 DB 清理/显示过滤保持一致
            val realForCover = dbReal.filter { other ->
                other.id != ep.id && other.audioUrl != ep.audioUrl &&
                    !other.title.isNullOrBlank() && other.title != "节目" && other.title != "未知节目"
            }
            val coveredByDb = realForCover.isNotEmpty() && dbHelper.isCoveredByRealEpisode(ep, realForCover)
            // 覆盖源 2：preCacheList 内同日期条目
            val coveredByList = list.any { other ->
                other.id != ep.id && other.audioUrl != ep.audioUrl &&
                    other.broadcastAt?.take(10) == date &&
                    other.startTime > 0 && other.endTime > other.startTime &&
                    other.startTime <= es && other.endTime >= ee
            }
            if (coveredByDb || coveredByList) {
                removeIdx.add(idx)
                // v3.2.29-fix: 同步删除 DB 残留记录（该虚假条目曾直接落库，episode_id 与
                // API 真实节目不同，手动刷新只覆盖同 ID 记录，必须显式删除才能消失）
                try {
                    val removed = dbHelper.deleteEpisodeInfo(ep.id ?: "")
                    if (removed > 0) {
                        writePreCacheLog("purgeCoveredFakeEpisodes: also deleted DB record ep=${ep.id}")
                    }
                } catch (_: Exception) {}
                writePreCacheLog("purgeCoveredFakeEpisodes: REMOVE fake ep=${ep.id}, title='$title', $date ${es}~${ee} (covered by real episode)")
            }
        }
        if (removeIdx.isEmpty()) return list
        val purged = list.filterIndexed { i, _ -> i !in removeIdx }
        savePreCacheList(purged)
        writePreCacheLog("purgeCoveredFakeEpisodes: ${list.size} -> ${purged.size} (removed ${removeIdx.size} covered fake episodes)")
        return purged
    }

    private fun loadEpisodeList(): List<Episode> {
        val prefs = getSharedPreferences("episode_list", MODE_PRIVATE)
        val json = prefs.getString("list", null) ?: return emptyList()
        return try {
            val gson = Gson()
            val type = object : TypeToken<List<Episode>>() {}.type
            gson.fromJson(json, type)
        } catch (e: Exception) { emptyList() }
    }

    private fun saveEpisodeList(episodes: List<Episode>) {
        val prefs = getSharedPreferences("episode_list", MODE_PRIVATE)
        val gson = Gson()
        prefs.edit().putString("list", gson.toJson(episodes)).apply()
    }

    // v3.1.204: 独立的跨天节目列表存储，不再覆盖当天的savedList。
    // 根因：fetchCrossDayEpisode调用saveEpisodeList(episodes)用跨天数据覆盖savedList，
    // 导致autoPlayNextEpisode/buildPlaybackSchedule找不到当前节目ID → 跳转错误节目/显示"暂无播放计划"。
    private fun loadCrossDayEpisodeList(): List<Episode> {
        val prefs = getSharedPreferences("cross_day_episode_list", MODE_PRIVATE)
        val json = prefs.getString("list", null) ?: return emptyList()
        return try {
            val gson = Gson()
            val type = object : TypeToken<List<Episode>>() {}.type
            gson.fromJson(json, type)
        } catch (e: Exception) { emptyList() }
    }

    private fun saveCrossDayEpisodeList(episodes: List<Episode>) {
        val prefs = getSharedPreferences("cross_day_episode_list", MODE_PRIVATE)
        val gson = Gson()
        prefs.edit().putString("list", gson.toJson(episodes)).apply()
    }

    private fun findPrevInList(list: List<Episode>, curId: String, settings: AppSettings): Episode? {
        // [v2.0.43] Issue 2 Fix: 按 ID 或 audioUrl 找当前位置，找不到时返回 null 触发跨天获取
        // 之前的bug: curId不在列表时返回首/尾节目导致循环（跨天节目ID不在列表→回到第一天→再跨天→再回到第一天）
        var foundCurrent = false
        // v3.1.204: findPrevInList也增加文件名匹配
        val prevCurFilename = currentPlayingUrl?.substringAfterLast("/")?.substringBefore(".") ?: ""
        for (i in list.indices.reversed()) {
            val ep = list[i]
            val prevEpFilename = ep.audioUrl?.substringAfterLast("/")?.substringBefore(".") ?: ""
            if (ep.id == curId || ep.audioUrl == currentPlayingUrl ||
                (prevCurFilename.isNotBlank() && prevCurFilename == prevEpFilename)) { foundCurrent = true; continue }
            // v2.4.134: 与 findNextInList 行为一致——跳过无需预处理的节目。
            // 用户反馈"无需预处理的节目连续播放或手动切换节目时自动跳过"。
            // findPrevInList 同时被 notifyPrevEpisode（通知栏上一集）和 PlayerActivity
            // 间接路径使用，所以这里加检查后两条路径都获得跳过能力。
            if (foundCurrent && !settings.isDisliked(ep.id) && !settings.isDislikedByTitle(ep.stationId, ep.title)
                && !settings.isNoPreprocess(ep.id ?: "")) {
                return ep
            }
        }
        if (!foundCurrent) {
            writeServiceLog("notification", "findPrevInList: curId=$curId not in list (size=${list.size}), returning null to trigger cross-day fetch")
        }
        return null
    }

    private fun findNextInList(list: List<Episode>, curId: String, settings: AppSettings): Episode? {
        // [v2.0.43] Issue 2 Fix: 按 ID 或 audioUrl 找当前位置，找不到时返回 null 触发跨天获取
        var foundCurrent = false
        // v3.1.135: 获取当前节目的broadcastAt日期，用于限制同一天搜索
        val curDate = currentEpisode?.broadcastAt?.take(10)
        // v3.1.204: 提取当前播放URL的文件名，用于ID格式不匹配时的回退匹配
        val currentFilename = currentPlayingUrl?.substringAfterLast("/")?.substringBefore(".") ?: ""
        for (ep in list) {
            if (!foundCurrent) {
                // v3.1.204: 增加文件名匹配——ep.id可能有日期后缀（跨天构造）或没有（API原始），
                // 但audioUrl指向同一个MP4文件时，文件名是相同的
                val epFilename = ep.audioUrl?.substringAfterLast("/")?.substringBefore(".") ?: ""
                if (ep.id == curId || ep.audioUrl == currentPlayingUrl ||
                    (currentFilename.isNotBlank() && currentFilename == epFilename)) foundCurrent = true
                continue
            }
            // v3.1.135: 如果当前节目有日期且下一个节目日期不同，跳过（防止跨月跨年跳转）
            if (curDate != null) {
                val epDate = ep.broadcastAt?.take(10)
                if (epDate != null && epDate != curDate) {
                    writeServiceLog("notification", "findNextInList: skipping ep ${ep.id} (date=$epDate != curDate=$curDate) - date mismatch, triggering cross-day")
                    continue
                }
            }
            // v2.4.91: Skip no-preprocess episodes in continuous play
            if (!settings.isDisliked(ep.id) && !settings.isDislikedByTitle(ep.stationId, ep.title)
                && !settings.isNoPreprocess(ep.id ?: "")) {
                return ep
            }
        }
        if (!foundCurrent) {
            writeServiceLog("notification", "findNextInList: curId=$curId not in list (size=${list.size}), returning null to trigger cross-day fetch")
        }
        return null
    }

    fun setPreCacheEpisodeList(episodes: List<Episode>) {
        // v3.1.271-fix: 覆盖防护——禁止用"全部早于当前播放节目日期"的旧列表覆盖 precache_list 存储。
        // 根因（schedule.log 15:45:36.489 佐证）：PlayerActivity.setupPreCacheList 在重新加载失败后
        // 仍用内存旧节目单（05-06）调用本函数，直接 putString 覆盖存储（119条→11条，全为05-06），
        // 随后 buildPlaybackSchedule 读到被污染的预缓存队列，播放计划被更早日期旧节目污染。
        // 现在若传入列表没有任何节目 >= 当前节目日期，则拒绝覆盖并丢弃，保留原有正确预缓存。
        val curDateRef = currentEpisode?.broadcastAt?.take(10)
        if (curDateRef != null && curDateRef.length == 10) {
            val hasRelevant = episodes.any { ep ->
                val d = ep.broadcastAt?.take(10)
                d != null && d.length == 10 && d >= curDateRef
            }
            if (!hasRelevant) {
                writePreCacheLog("setPreCacheEpisodeList: BLOCKED - all ${episodes.size} episodes are before current date $curDateRef (old-list pollution guard), preserving existing pre-cache list")
                Log.w(TAG, "Pre-cache: BLOCKED setPreCacheEpisodeList (all ${episodes.size} eps < current date $curDateRef), preserving existing list")
                return
            }
        }
        val arr = org.json.JSONArray()
        for (ep in episodes) {
            val obj = org.json.JSONObject()
            obj.put("id", ep.id ?: "")
            obj.put("title", ep.title ?: "")
            obj.put("audio_url", ep.audioUrl ?: "")
            obj.put("station_name", ep.stationName ?: "")
            obj.put("station_id", ep.stationId ?: "")
            obj.put("duration", ep.duration)
            obj.put("broadcast_at", ep.broadcastAt ?: "")
            arr.put(obj)
        }
        // 保存电台ID和当前日期用于跨天预缓存
        val stationId = episodes.firstOrNull()?.stationId ?: currentEpisode?.stationId ?: ""
        val broadcastAt = episodes.firstOrNull()?.broadcastAt ?: currentEpisode?.broadcastAt ?: ""
        val currentDate = if (broadcastAt.length >= 10) broadcastAt.substring(0, 10) else ""
        
        getSharedPreferences("precache_list", MODE_PRIVATE)
            .edit()
            .putString("episodes", arr.toString())
            .putString("station_id", stationId)
            .putString("current_date", currentDate)
            .putInt("days_fetched", 0)  // 重置跨天计数
            .apply()
        writePreCacheLog("setPreCacheEpisodeList: updated ${episodes.size} episodes, station=$stationId, date=$currentDate")
        writePreCacheLog("setPreCacheEpisodeList: episodes: ${episodes.map { "${it.id}:${it.title}[${it.broadcastAt?.take(10) ?: "?"}]" }}")
        Log.d(TAG, "Pre-cache list updated: ${episodes.size} episodes, station=$stationId, date=$currentDate")
        // 立即触发预缓存检查（独立于下载状态）
        writePreCacheLog("setPreCacheEpisodeList: triggering pre-cache check")
        triggerPreCache()
    }

    /**
     * 独立触发预缓存：不依赖当前下载状态，按预缓存个数设置缓存节目
     */
    fun triggerPreCacheIndependently() {
        Log.d(TAG, "Pre-cache: independent trigger")
        triggerPreCache()
        // [v2.4.13] Also trigger subtitle patrol when episode changes (with delay to allow pre-cache list update)
        Handler(Looper.getMainLooper()).postDelayed({
            patrolSubtitleGeneration()
        }, 5_000)
    }

    // v3.2.27-fix: 记录预缓存下载失败目标进黑名单，findPreCacheTarget 将跳过它，
    // 避免 continueChain 死循环反复重试同一个不可下载的节目
    private fun markPreCacheFailed(fileName: String, episode: Episode) {
        if (fileName.isNotBlank() && fileName != "unknown.mp4") {
            // v3.2.68-fix: 记录拉黑时刻（30分钟TTL），而非永久黑名单
            failedPreCacheTargets[fileName] = System.currentTimeMillis()
        }
        writePreCacheLog("markPreCacheFailed: blacklisted file=$fileName, ep=${episode.id}, failedPreCacheTargets.size=${failedPreCacheTargets.size}")
    }

    // v3.2.97: 延播缓存 A 方案——Range 取头部前 5 分钟 + 末尾 moov，改写 mdat size 后拼接
    private fun u32be(b: ByteArray, o: Int): Long =
        ((b[o].toLong() and 0xFF) shl 24) or ((b[o + 1].toLong() and 0xFF) shl 16) or
            ((b[o + 2].toLong() and 0xFF) shl 8) or (b[o + 3].toLong() and 0xFF)

    private fun u64be(b: ByteArray, o: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (b[o + i].toLong() and 0xFF)
        return v
    }

    private fun boxType(b: ByteArray, o: Int): String = String(b, o + 4, 4, Charsets.ISO_8859_1)

    private fun findChildBox(b: ByteArray, start: Int, end: Int, type: String): IntArray? {
        var p = start
        while (p + 8 <= end) {
            val sz = u32be(b, p).toInt()
            if (sz < 8 || p + sz > end) return null
            if (boxType(b, p) == type) return intArrayOf(p + 8, p + sz)
            p += sz
        }
        return null
    }

    private fun httpRangeGet(url: String, start: Long, end: Long): ByteArray? {
        var conn: HttpURLConnection? = null
        return try {
            val c = URL(url).openConnection() as HttpURLConnection
            conn = c
            c.connectTimeout = 30000
            c.readTimeout = 120000
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36")
            c.setRequestProperty("Referer", "https://www.hndt.com/")
            c.setRequestProperty("Range", "bytes=$start-$end")
            c.connect()
            if (c.responseCode != 206) {
                writePreCacheLog("DELAY-PLAY: A 部分下载失败：服务器未返回 206 code=${c.responseCode}，由调用方按方案A决定重试或回退")
                null
            } else {
                val expect = end - start + 1
                val data = c.inputStream.use { it.readBytes() }
                if (data.size.toLong() != expect) {
                    writePreCacheLog("DELAY-PLAY: A 部分下载失败：Range 长度不符 ${data.size}/$expect，由调用方按方案A决定重试或回退")
                    null
                } else data
            }
        } catch (e: Exception) {
            writePreCacheLog("DELAY-PLAY: A 部分下载异常：${e.message}，由调用方按方案A决定重试或回退")
            null
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    /** 解析 moov，返回前 300 秒音频样本字节数（含 10% 余量）；解析失败返回 null。 */
    private fun calcFirst300sBytes(moov: ByteArray): Long? {
        val mvhd = findChildBox(moov, 8, moov.size, "mvhd") ?: return null
        val p = mvhd[0]
        val timescale: Long
        val duration: Long
        if (moov[p].toInt() == 0) {
            timescale = u32be(moov, p + 12); duration = u32be(moov, p + 16)
        } else {
            timescale = u32be(moov, p + 20); duration = u64be(moov, p + 24)
        }
        if (timescale <= 0 || duration <= 0) return null
        val trak = findChildBox(moov, 8, moov.size, "trak") ?: return null
        val mdia = findChildBox(moov, trak[0], trak[1], "mdia") ?: return null
        val hdlr = findChildBox(moov, mdia[0], mdia[1], "hdlr") ?: return null
        if (String(moov, hdlr[0] + 8, 4, Charsets.ISO_8859_1) != "soun") return null
        val minf = findChildBox(moov, mdia[0], mdia[1], "minf") ?: return null
        val stbl = findChildBox(moov, minf[0], minf[1], "stbl") ?: return null
        val stts = findChildBox(moov, stbl[0], stbl[1], "stts") ?: return null
        val stsz = findChildBox(moov, stbl[0], stbl[1], "stsz") ?: return null
        val sttsCount = u32be(moov, stts[0] + 4).toInt()
        val sampleSize = u32be(moov, stsz[0] + 4).toInt()
        val sampleCount = u32be(moov, stsz[0] + 8).toInt()
        if (sampleCount <= 0) return null
        val limit = 300L * timescale
        var acc = 0L
        var si = 0
        var bytes = 0L
        for (e in 0 until sttsCount) {
            val cnt = u32be(moov, stts[0] + 8 + e * 8).toInt()
            val delta = u32be(moov, stts[0] + 12 + e * 8)
            var c = 0
            while (c < cnt && acc < limit && si < sampleCount) {
                bytes += if (sampleSize != 0) sampleSize.toLong() else u32be(moov, stsz[0] + 12 + si * 4)
                si++
                acc += delta
                c++
            }
            if (acc >= limit) break
        }
        if (si == 0 || bytes <= 0) return null
        return bytes * 11 / 10
    }

    private fun validatePartialMp4(file: File, moovSize: Long): Boolean {
        if (!file.exists() || file.length() <= 1024) return false
        val head = ByteArray(65536)
        var n = 0
        FileInputStream(file).use { ins ->
            while (n < head.size) {
                val r = ins.read(head, n, head.size - n)
                if (r <= 0) break
                n += r
            }
        }
        var pos = 0
        var mdatEnd = -1L
        while (pos + 8 <= n) {
            val sz = u32be(head, pos)
            if (sz < 8) return false
            if (boxType(head, pos) == "mdat") { mdatEnd = pos + sz; break }
            pos += sz.toInt()
        }
        return mdatEnd > 0 && mdatEnd == file.length() - moovSize
    }

    private fun downloadDelayPlayPartial(url: String, fileName: String, targetFile: File): Boolean {
        val tmp = File(targetFile.parentFile, "$fileName.tmp")
        try {
            val total: Long
            val acceptRanges: String?
            val headConn = URL(url).openConnection() as HttpURLConnection
            headConn.connectTimeout = 30000
            headConn.readTimeout = 120000
            headConn.requestMethod = "HEAD"
            headConn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36")
            headConn.setRequestProperty("Referer", "https://www.hndt.com/")
            headConn.connect()
            try {
                if (headConn.responseCode !in 200..299) {
                    writePreCacheLog("DELAY-PLAY: A 部分下载失败：HEAD HTTP ${headConn.responseCode}，由调用方按方案A决定重试或回退")
                    return false
                }
                total = headConn.contentLengthLong
                acceptRanges = headConn.getHeaderField("Accept-Ranges")
            } finally {
                headConn.disconnect()
            }
            if (total <= 0) {
                writePreCacheLog("DELAY-PLAY: A 部分下载失败：无法获取总大小，由调用方按方案A决定重试或回退")
                return false
            }
            if (acceptRanges != null && !acceptRanges.lowercase().contains("bytes")) {
                writePreCacheLog("DELAY-PLAY: A 部分下载失败：Accept-Ranges=$acceptRanges，由调用方按方案A决定重试或回退")
                return false
            }
            if (httpRangeGet(url, 0, 0) == null) return false

            // 文件末尾 8MB 内定位 moov（要求 moov 结束于文件末尾）
            val tailLen = minOf(total, 8L * 1024 * 1024)
            val tailStart = total - tailLen
            val tail = httpRangeGet(url, tailStart, total - 1) ?: return false
            var moovAt = -1
            var moovSize = 0L
            var i = 0
            while (i + 8 <= tail.size) {
                if (tail[i + 4] == 0x6D.toByte() && tail[i + 5] == 0x6F.toByte() &&
                    tail[i + 6] == 0x6F.toByte() && tail[i + 7] == 0x76.toByte()
                ) {
                    val sz = u32be(tail, i)
                    if (sz >= 8 && tailStart + i + sz == total) { moovAt = i; moovSize = sz; break }
                }
                i++
            }
            if (moovAt < 0) {
                writePreCacheLog("DELAY-PLAY: A 部分下载失败：moov 不在文件末尾，由调用方按方案A决定重试或回退")
                return false
            }
            val moov = tail.copyOfRange(moovAt, tail.size)
            val headBytes = calcFirst300sBytes(moov) ?: run {
                writePreCacheLog("DELAY-PLAY: A 部分下载失败：moov 解析失败，由调用方按方案A决定重试或回退")
                return false
            }

            val probe = httpRangeGet(url, 0, minOf(total - 1, 65535L)) ?: return false
            var p = 0
            var mdatDataStart = -1L
            var mdatHeader = 0
            while (p + 8 <= probe.size) {
                var sz = u32be(probe, p)
                val type = boxType(probe, p)
                val hdr = if (sz == 1L) { sz = u64be(probe, p + 8); 16 } else 8
                if (type == "mdat") { mdatDataStart = p + hdr.toLong(); mdatHeader = hdr; break }
                if (sz < 8) break
                p += sz.toInt()
            }
            if (mdatDataStart < 0) {
                writePreCacheLog("DELAY-PLAY: A 部分下载失败：未找到 mdat，由调用方按方案A决定重试或回退")
                return false
            }
            val headEnd = mdatDataStart + headBytes - 1
            if (headEnd >= total) {
                writePreCacheLog("DELAY-PLAY: A 部分下载失败：头部区间越界，由调用方按方案A决定重试或回退")
                return false
            }
            val headPart = httpRangeGet(url, 0, headEnd) ?: return false
            val payload = headPart.size - mdatDataStart
            val mdatOff = (mdatDataStart - mdatHeader).toInt()
            if (mdatHeader == 8) {
                val v = (payload + 8).toInt()
                headPart[mdatOff] = (v ushr 24).toByte(); headPart[mdatOff + 1] = (v ushr 16).toByte()
                headPart[mdatOff + 2] = (v ushr 8).toByte(); headPart[mdatOff + 3] = v.toByte()
            } else {
                var v = payload + 16L
                for (k in 7 downTo 0) { headPart[mdatOff + k] = (v and 0xFF).toByte(); v = v ushr 8 }
            }
            FileOutputStream(tmp).use { out -> out.write(headPart); out.write(moov) }
            if (!validatePartialMp4(tmp, moovSize)) {
                writePreCacheLog("DELAY-PLAY: A 部分下载失败：拼接文件校验不通过，由调用方按方案A决定重试或回退")
                tmp.delete(); return false
            }
            if (targetFile.exists()) targetFile.delete()
            if (!tmp.renameTo(targetFile)) {
                writePreCacheLog("DELAY-PLAY: A 部分下载失败：tmp 改名失败，由调用方按方案A决定重试或回退")
                tmp.delete(); return false
            }
            writePreCacheLog("DELAY-PLAY: A 部分下载完成 file=$fileName, 头部=${headPart.size}字节, moov=${moov.size}字节, 文件=${targetFile.length()}字节, 原文件=${total}字节")
            return true
        } catch (e: Exception) {
            writePreCacheLog("DELAY-PLAY: A 部分下载异常：${e.message}，由调用方按方案A决定重试或回退")
            try { tmp.delete() } catch (_: Exception) {}
            return false
        }
    }

    // v3.2.120: 长按菜单「立即缓存此节目」的结果提示（服务侧统一弹 Toast，启动/完成/失败都走这里）
    private fun showManualCacheToast(msg: String) {
        Handler(Looper.getMainLooper()).post {
            try {
                android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {}
        }
    }

    /**
     * v3.2.120: 用户主动「立即缓存此节目」——直接复用预缓存的整档下载路径
     * （downloadPreCacheEpisode：MP4 结构校验、写缓存标记、ACTION_CACHE_STATE_CHANGED 刷新徽标全沿用），
     * 区别只在于：不受「只在 WiFi 下载」与预缓存名额/顺序限制；坏文件标记有效期内允许本次手动重试
     * （先清标记，失败仍按原有逻辑重新记标记）。
     */
    private fun cacheEpisodeNow(episodeJson: String?, waitedSec: Int = 0) {
        val episode = try {
            if (episodeJson.isNullOrBlank()) null
            else com.google.gson.Gson().fromJson(episodeJson, Episode::class.java)
        } catch (_: Exception) { null }
        if (episode == null || episode.audioUrl.isNullOrBlank()) {
            showManualCacheToast("缓存失败：节目信息无效")
            writeServiceLog("notification", "MANUAL-CACHE: 失败 原因=节目信息无效(无音频地址)")
            return
        }
        // 预缓存正在下载时不并发写缓存目录（两个写入者会互相截断）：等它本轮结束，最多等 60 秒
        if (isPrecaching && waitedSec < 60) {
            if (waitedSec == 0) {
                showManualCacheToast("正在等预缓存本轮结束，随后开始缓存：${episode.title}")
                writeServiceLog("notification", "MANUAL-CACHE: 等待 ep=${episode.id} 原因=预缓存下载中, 每秒重试最多60s")
            }
            Handler(Looper.getMainLooper()).postDelayed({ cacheEpisodeNow(episodeJson, waitedSec + 1) }, 1_000)
            return
        }
        val fileName = extractCacheFileName(episode.audioUrl)
        val episodesDir = com.radio.app.RadioApplication.getEpisodesCacheDir(this)
        if (!episodesDir.exists()) episodesDir.mkdirs()
        val targetFile = File(episodesDir, fileName)
        // 用户主动重试：清掉坏文件标记（连同残留文件），失败时由下载路径按原有逻辑重新记标记
        val badReason = if (isBadCacheFile(this, fileName)) badCacheFileReason(this, fileName) ?: "未知" else null
        if (badReason != null) {
            clearBadCacheFileMark(this, fileName)
            try { if (targetFile.exists()) targetFile.delete() } catch (_: Exception) {}
            writeServiceLog("notification", "MANUAL-CACHE: 清除坏文件标记(手动重试) ep=${episode.id} file=$fileName, 原判定原因=$badReason")
        }
        if (targetFile.exists() && targetFile.length() > 1024) {
            showManualCacheToast("已缓存，无需下载：${episode.title}")
            writeServiceLog("notification", "MANUAL-CACHE: 跳过 ep=${episode.id} file=$fileName size=${targetFile.length()}, 原因=已缓存")
            return
        }
        writeServiceLog("notification", "MANUAL-CACHE: 开始 ep=${episode.id} title=${episode.title} file=$fileName " +
            "触发=长按菜单立即缓存(不受WiFi/名额/顺序限制), 清除坏文件标记=${badReason != null}, url=${episode.audioUrl}")
        showManualCacheToast("开始缓存：${episode.title}")
        downloadPreCacheEpisode(episode, DelayCacheKind.NONE, manual = true)
    }

    /**
     * v3.2.121: 用户主动「缓存 5 分钟」——复用 A 方案部分下载（downloadDelayPlayPartial +
     * calcFirst300sBytes 那套），成功后按既有标记逻辑打半档标记，节目单显示「缓存 5 分钟」。
     * 与「立即缓存此节目」相反：A 部分下载失败不回退整档，直接失败返回并提示改用整档。
     * 手动操作同样不受「只在 WiFi 下载」、预缓存名额与顺序限制；坏文件标记有效期内允许手动重试。
     */
    private fun cacheEpisodePartialNow(episodeJson: String?, waitedSec: Int = 0) {
        val episode = try {
            if (episodeJson.isNullOrBlank()) null
            else com.google.gson.Gson().fromJson(episodeJson, Episode::class.java)
        } catch (_: Exception) { null }
        if (episode == null || episode.audioUrl.isNullOrBlank()) {
            showManualCacheToast("缓存 5 分钟失败：节目信息无效")
            writeServiceLog("notification", "MANUAL-CACHE: 失败(5分钟) 原因=节目信息无效(无音频地址)")
            return
        }
        // 预缓存正在下载时不并发写缓存目录（两个写入者会互相截断）：等它本轮结束，最多等 60 秒
        if (isPrecaching && waitedSec < 60) {
            if (waitedSec == 0) {
                showManualCacheToast("正在等预缓存本轮结束，随后缓存 5 分钟：${episode.title}")
                writeServiceLog("notification", "MANUAL-CACHE: 等待(5分钟) ep=${episode.id} 原因=预缓存下载中, 每秒重试最多60s")
            }
            Handler(Looper.getMainLooper()).postDelayed({ cacheEpisodePartialNow(episodeJson, waitedSec + 1) }, 1_000)
            return
        }
        val fileName = extractCacheFileName(episode.audioUrl)
        val episodesDir = com.radio.app.RadioApplication.getEpisodesCacheDir(this)
        if (!episodesDir.exists()) episodesDir.mkdirs()
        val targetFile = File(episodesDir, fileName)
        // 用户主动重试：清掉坏文件标记（连同残留文件），失败时由下载路径按原有逻辑重新记标记
        val badReason = if (isBadCacheFile(this, fileName)) badCacheFileReason(this, fileName) ?: "未知" else null
        if (badReason != null) {
            clearBadCacheFileMark(this, fileName)
            try { if (targetFile.exists()) targetFile.delete() } catch (_: Exception) {}
            writeServiceLog("notification", "MANUAL-CACHE: 清除坏文件标记(手动重试5分钟) ep=${episode.id} file=$fileName, 原判定原因=$badReason")
        }
        if (targetFile.exists() && targetFile.length() > 1024) {
            // 与节目单徽标同一口径：半档标记在 → 已缓存 5 分钟；否则视为整档
            if (isDelayPlayPartialCacheFile(this, fileName)) {
                showManualCacheToast("已缓存 5 分钟，无需再下：${episode.title}")
                writeServiceLog("notification", "MANUAL-CACHE: 跳过(5分钟) ep=${episode.id} file=$fileName size=${targetFile.length()}, 原因=已有5分钟半档缓存")
            } else {
                showManualCacheToast("已是整档缓存，无需再下：${episode.title}")
                writeServiceLog("notification", "MANUAL-CACHE: 跳过(5分钟) ep=${episode.id} file=$fileName size=${targetFile.length()}, 原因=已是整档缓存")
            }
            return
        }
        writeServiceLog("notification", "MANUAL-CACHE: 开始(5分钟) ep=${episode.id} title=${episode.title} file=$fileName " +
            "触发=长按菜单缓存5分钟(不受WiFi/名额/顺序限制), 失败不回退整档, 清除坏文件标记=${badReason != null}, url=${episode.audioUrl}")
        showManualCacheToast("开始缓存 5 分钟：${episode.title}")
        downloadPreCacheEpisode(episode, DelayCacheKind.PARTIAL, manual = true)
    }

    /**
     * v3.2.124: 调休虚拟节目的缓存落地。
     * 1) 先确保该条目引用的源站整档文件已缓存（按普通整档下载：占名额、参与容量清理、用完不删）；
     * 2) 在本地用 MediaExtractor + MediaMuxer 按样本边界切/拼成虚拟条目自己的文件；
     * 3) 切/拼失败 → 记「缓存异常」（48 小时红色徽标），节目仍可流式回退播放；
     * 4) 启动下载前先检查剩余空间，空间不够只记日志、不启动下载。
     */
    private fun cacheVirtualEpisode(episode: Episode, delayKind: DelayCacheKind, manual: Boolean) {
        val fileName = extractCacheFileName(episode.audioUrl ?: "")
        val episodesDir = com.radio.app.RadioApplication.getEpisodesCacheDir(this)
        if (!episodesDir.exists()) episodesDir.mkdirs()
        val targetFile = File(episodesDir, fileName)
        if (targetFile.exists() && targetFile.length() > 1024) {
            writePreCacheLog("VIRTUAL: 已缓存，跳过 ep=${episode.id} file=$fileName")
            if (manual) showManualCacheToast("已缓存，无需下载：${episode.title}")
            isPrecaching = false
            Handler(Looper.getMainLooper()).post { triggerPreCache(continueChain = true) }
            return
        }
        if (isBadCacheFile(this, fileName)) {
            writePreCacheLog("VIRTUAL: 坏文件标记有效期内跳过 ep=${episode.id} file=$fileName 原因=${badCacheFileReason(this, fileName) ?: "未知"}")
            if (manual) showManualCacheToast("缓存失败：该节目仍在坏文件标记期内")
            isPrecaching = false
            Handler(Looper.getMainLooper()).postDelayed({ triggerPreCache(continueChain = true) }, 3_000)
            return
        }
        val spec = com.radio.app.utils.VirtualSchedule.loadSpec(this, episode.id)
        if (spec == null || spec.spans.isEmpty()) {
            writePreCacheLog("VIRTUAL: 无映射/无音频 ep=${episode.id} → 不下载、不伪造音频，跳过（不标坏文件）")
            if (manual) showManualCacheToast("该时段源站无对应音频，无法缓存")
            markPreCacheFailed(fileName, episode)
            isPrecaching = false
            Handler(Looper.getMainLooper()).postDelayed({ triggerPreCache(continueChain = true) }, 10_000)
            return
        }
        serviceScope.launch {
            try {
                // 1) 源档整档缓存（缺哪块补哪块；同一块只下一次）
                val sourceFiles = LinkedHashMap<String, File>()
                val missing = mutableListOf<com.radio.app.utils.VirtualSchedule.Span>()
                for (span in spec.spans) {
                    if (span.blockUrl.isBlank()) continue
                    if (sourceFiles.containsKey(span.blockUrl)) continue
                    val f = File(episodesDir, extractCacheFileName(span.blockUrl))
                    sourceFiles[span.blockUrl] = f
                    if (!f.exists() || f.length() <= 1024) missing.add(span)
                }
                if (missing.isNotEmpty()) {
                    // 空间检查：待下载源档（HEAD 预估）+ 切片输出（按时长/码率估算）+ 100MB 余量
                    var needBytes = estimatedVirtualOutputBytes(spec) + 100L * 1024 * 1024
                    for (m in missing) needBytes += headContentLength(m.blockUrl)
                    val freeBytes = try { episodesDir.usableSpace } catch (_: Exception) { 0L }
                    if (freeBytes in 1 until needBytes) {
                        writePreCacheLog(
                            "VIRTUAL-SPACE: 空间不足，不启动下载 ep=${episode.id} 需要≈${needBytes / 1024 / 1024}MB " +
                                "剩余=${freeBytes / 1024 / 1024}MB（待下源档=${missing.size}块）"
                        )
                        writeServiceLog("notification", "VIRTUAL-SPACE: 空间不足，不启动下载 ep=${episode.id}, 需要≈${needBytes / 1024 / 1024}MB 剩余=${freeBytes / 1024 / 1024}MB")
                        if (manual) showManualCacheToast("空间不足：需要约 ${needBytes / 1024 / 1024}MB，剩余 ${freeBytes / 1024 / 1024}MB")
                        isPrecaching = false
                        Handler(Looper.getMainLooper()).postDelayed({ triggerPreCache(continueChain = true) }, 60_000)
                        return@launch
                    }
                    writePreCacheLog("VIRTUAL: 源档缺失 ${missing.size} 块，开始整档下载 ep=${episode.id}")
                    for (m in missing) {
                        val f = sourceFiles[m.blockUrl] ?: continue
                        val ok = downloadAudioFile(m.blockUrl, f)
                        if (!ok || !f.exists() || f.length() <= 1024) {
                            writePreCacheLog("VIRTUAL: 源档下载失败 block=${f.name} → 标缓存异常 ep=${episode.id}")
                            recordBadCacheFile(fileName, "源档下载失败:${f.name}")
                            if (manual) showManualCacheToast("缓存失败：源档下载失败（${f.name}）")
                            sendCacheStateChangedBroadcast()
                            isPrecaching = false
                            Handler(Looper.getMainLooper()).postDelayed({ triggerPreCache(continueChain = true) }, 10_000)
                            return@launch
                        }
                        writePreCacheLog("VIRTUAL: 源档整档缓存完成 block=${f.name} size=${f.length()}")
                    }
                }
                // 2) 本地按样本边界切/拼
                val segments = ArrayList<com.radio.app.utils.VirtualAudioCutter.Segment>()
                for (span in spec.spans) {
                    val f = sourceFiles[span.blockUrl] ?: continue
                    if (!f.exists() || f.length() <= 1024) continue
                    segments.add(com.radio.app.utils.VirtualAudioCutter.Segment(f, span.offsetMs, span.durationMs))
                }
                if (segments.size != spec.spans.size || segments.isEmpty()) {
                    writePreCacheLog("VIRTUAL: 源档不齐（需要${spec.spans.size}段，实际${segments.size}段）→ 标缓存异常 ep=${episode.id}")
                    recordBadCacheFile(fileName, "源档不齐")
                    sendCacheStateChangedBroadcast()
                    isPrecaching = false
                    Handler(Looper.getMainLooper()).postDelayed({ triggerPreCache(continueChain = true) }, 10_000)
                    return@launch
                }
                val tmp = File(episodesDir, "$fileName.tmp")
                val err = com.radio.app.utils.VirtualAudioCutter.cut(segments, tmp)
                if (err != null || !tmp.exists() || tmp.length() <= 1024) {
                    try { tmp.delete() } catch (_: Exception) {}
                    writePreCacheLog("VIRTUAL: 本地切/拼失败 ep=${episode.id} 原因=$err → 标缓存异常，允许流式播放")
                    writeServiceLog("notification", "VIRTUAL: 本地切/拼失败 ep=${episode.id} 原因=$err, 已记缓存异常(48h), 播放时回退源档流式")
                    recordBadCacheFile(fileName, "本地切/拼失败:${err ?: "输出为空"}")
                    if (manual) showManualCacheToast("缓存失败：本地切/拼失败，可流式播放")
                    sendCacheStateChangedBroadcast()
                    isPrecaching = false
                    Handler(Looper.getMainLooper()).postDelayed({ triggerPreCache(continueChain = true) }, 10_000)
                    return@launch
                }
                val mp4 = com.radio.app.utils.Mp4StructureValidator.validate(tmp)
                if (!mp4.ok) {
                    try { tmp.delete() } catch (_: Exception) {}
                    writePreCacheLog("VIRTUAL: 切片 MP4 校验失败 ep=${episode.id} 原因=${mp4.reason} → 标缓存异常")
                    recordBadCacheFile(fileName, "切片MP4校验失败:${mp4.reason}")
                    if (manual) showManualCacheToast("缓存失败：切片结构校验不通过（${mp4.reason}）")
                    sendCacheStateChangedBroadcast()
                    isPrecaching = false
                    Handler(Looper.getMainLooper()).postDelayed({ triggerPreCache(continueChain = true) }, 10_000)
                    return@launch
                }
                try { if (targetFile.exists()) targetFile.delete() } catch (_: Exception) {}
                if (!tmp.renameTo(targetFile)) {
                    writePreCacheLog("VIRTUAL: 切片落盘失败 ep=${episode.id} tmp=$tmp target=$targetFile")
                    try { tmp.delete() } catch (_: Exception) {}
                    recordBadCacheFile(fileName, "切片落盘失败")
                    isPrecaching = false
                    Handler(Looper.getMainLooper()).postDelayed({ triggerPreCache(continueChain = true) }, 10_000)
                    return@launch
                }
                // 3) 成功：按普通缓存计数、写映射、参与容量清理（不使用"用完即删"）
                precacheCompletedCount++
                synchronized(precacheCompletedFileNames) { precacheCompletedFileNames.add(fileName) }
                failedPreCacheTargets.remove(fileName)
                try {
                    getSharedPreferences("cache_episode_mapping", MODE_PRIVATE).edit()
                        .putString(fileName, com.google.gson.Gson().toJson(episode)).apply()
                    com.radio.app.database.RadioDatabaseHelper.getInstance(this@RadioPlaybackService).saveEpisodeInfo(episode)
                } catch (_: Exception) {}
                writePreCacheLog(
                    "VIRTUAL: SUCCESS ep=${episode.id} file=$fileName size=${targetFile.length()} " +
                        "spans=${segments.size} 时长=${mp4.durationMs / 1000}s (源档整档按普通缓存占名额)"
                )
                if (manual) showManualCacheToast("缓存完成：${episode.title}（${targetFile.length() / 1024 / 1024}MB）")
                sendCacheStateChangedBroadcast()
                cleanupPrecacheAudioCache()
                isPrecaching = false
                Handler(Looper.getMainLooper()).post { triggerPreCache(continueChain = true) }
            } catch (e: Exception) {
                writePreCacheLog("VIRTUAL: 缓存异常 ep=${episode.id} ${e.message}")
                recordBadCacheFile(fileName, "虚拟缓存异常:${e.message}")
                sendCacheStateChangedBroadcast()
                isPrecaching = false
                Handler(Looper.getMainLooper()).postDelayed({ triggerPreCache(continueChain = true) }, 10_000)
            }
        }
    }

    /** 虚拟切片输出体积估算（按 96kbps ≈ 12KB/s，用于空间预检）。 */
    private fun estimatedVirtualOutputBytes(spec: com.radio.app.utils.VirtualSchedule.Spec): Long {
        val durMs = spec.spans.sumOf { it.durationMs }
        return (durMs / 1000L) * 12_000L
    }

    /** HEAD 取源档大小（失败返回 0，仅用于空间预检）。 */
    private fun headContentLength(url: String): Long {
        if (url.isBlank()) return 0L
        var conn: java.net.HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as java.net.HttpURLConnection
            conn.requestMethod = "HEAD"
            conn.connectTimeout = 10_000
            conn.readTimeout = 10_000
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36")
            conn.setRequestProperty("Referer", "https://www.hndt.com/")
            conn.connect()
            if (conn.responseCode in 200..299) conn.contentLengthLong.coerceAtLeast(0L) else 0L
        } catch (_: Exception) {
            0L
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun downloadPreCacheEpisode(episode: Episode, delayKind: DelayCacheKind = DelayCacheKind.NONE,
                                        manual: Boolean = false) {
        // v3.2.124: 调休虚拟节目——源档按普通整档缓存，虚拟条目在本地按样本边界切/拼成独立文件。
        if (com.radio.app.utils.VirtualSchedule.isVirtualEpisode(episode)) {
            cacheVirtualEpisode(episode, delayKind, manual)
            return
        }
        val url = episode.audioUrl
        if (url == null || url.isBlank() || !url.startsWith("http")) {
            Log.w(TAG, "Pre-cache: invalid URL for ${episode.title}, skipping: $url")
            if (manual) {
                showManualCacheToast("缓存失败：音频地址无效")
                writeServiceLog("notification", "MANUAL-CACHE: 失败 ep=${episode.id} 原因=音频地址无效 url=$url")
            }
            markPreCacheFailed(extractCacheFileName(url ?: ""), episode)
            isPrecaching = false
            Handler(Looper.getMainLooper()).postDelayed({ triggerPreCache(continueChain = true) }, 3_000)
            return
        }
        val fileName = extractCacheFileName(url)
        // [v2.1.0] Use centralized cache dir
        val episodesDir = com.radio.app.RadioApplication.getEpisodesCacheDir(this@RadioPlaybackService)
        if (!episodesDir.exists()) episodesDir.mkdirs()
        val targetFile = File(episodesDir, fileName)
        // v3.2.118: 坏文件标记有效期内直接跳过，不反复重下（到期自动失效，恢复尝试一次）
        if (isBadCacheFile(this, fileName)) {
            writePreCacheLog("downloadPreCacheEpisode: 跳过坏文件(标记有效期内) file=$fileName, 原因=${badCacheFileReason(this, fileName) ?: "未知"}")
            if (manual) {
                showManualCacheToast("缓存失败：该节目仍在坏文件标记期内")
                writeServiceLog("notification", "MANUAL-CACHE: 失败 ep=${episode.id} file=$fileName 原因=坏文件标记仍有效")
            }
            isPrecaching = false
            Handler(Looper.getMainLooper()).postDelayed({ triggerPreCache(continueChain = true) }, 3_000)
            return
        }
        if (targetFile.exists() && targetFile.length() > 1024) {
            Log.d(TAG, "Pre-cache: already exists: ${episode.title} ($fileName)")
            if (manual) {
                showManualCacheToast("已缓存，无需下载：${episode.title}")
                writeServiceLog("notification", "MANUAL-CACHE: 跳过 ep=${episode.id} file=$fileName 原因=已缓存")
            }
            // Already cached, release guard and schedule next pre-cache check
            isPrecaching = false
            Handler(Looper.getMainLooper()).post { triggerPreCache(continueChain = true) }
            return
        }
        Log.d(TAG, "Pre-cache: downloading ${episode.title} from $url")
        serviceScope.launch {
            try {
                // v3.2.99: 延播目标 A 部分下载（不计普通名额）；失败清理半成品后回退整档下载，不改成在线流
                // v3.2.121: 手动「缓存 5 分钟」不看延播下载方式设置，按用户所选直接走 A 部分下载
                if (delayKind == DelayCacheKind.PARTIAL &&
                    (manual || AppSettings.getInstance(this@RadioPlaybackService).delayPlayDownloadMode == "partial")) {
                    val partialOk = downloadDelayPlayPartial(url!!, fileName, targetFile)
                    if (partialOk) {
                        delayPlayPartialAttempts.remove(fileName)
                        precacheCompletedCount++
                        failedPreCacheTargets.remove(fileName)
                        // v3.2.99: 部分下载成功即打延播专用标记（播完即删），不写入整档延播缓存集合（不占名额）
                        markDelayPlayCacheFile(fileName)
                        sendCacheStateChangedBroadcast()
                        synchronized(precacheCompletedFileNames) { precacheCompletedFileNames.add(fileName) }
                        writeServiceLog("notification", "downloadPreCacheEpisode: PARTIAL SUCCESS (延播缓存, 不计普通名额), file=$fileName, size=${targetFile.length()}")
                        if (manual) {
                            showManualCacheToast("已缓存 5 分钟：${episode.title}（${targetFile.length() / 1024 / 1024}MB）")
                            writeServiceLog("notification", "MANUAL-CACHE: 完成(5分钟半档) ep=${episode.id} file=$fileName " +
                                "size=${targetFile.length()}, 已打半档标记(节目单显示「缓存 5 分钟」)")
                        }
                        cleanupPrecacheAudioCache()
                        try {
                            getSharedPreferences("cache_episode_mapping", MODE_PRIVATE).edit()
                                .putString(fileName, com.google.gson.Gson().toJson(episode)).apply()
                        } catch (_: Exception) {}
                        isPrecaching = false
                        Handler(Looper.getMainLooper()).post { triggerPreCache(continueChain = true) }
                        return@launch
                    }
                    // v3.2.121: 手动「缓存 5 分钟」不回退整档——A 部分下载失败即失败返回，由用户改用整档
                    if (manual) {
                        delayPlayPartialAttempts.remove(fileName)
                        try { File(targetFile.parentFile, "$fileName.tmp").delete() } catch (_: Exception) {}
                        try { if (targetFile.exists()) targetFile.delete() } catch (_: Exception) {}
                        writePreCacheLog("MANUAL-CACHE: 手动 5 分钟不回退整档 file=$fileName（A 部分下载失败：源文件结构不支持只取前 5 分钟）")
                        writeServiceLog("notification", "MANUAL-CACHE: 失败(5分钟) ep=${episode.id} file=$fileName " +
                            "原因=A部分下载失败, 手动5分钟不回退整档")
                        showManualCacheToast("缓存 5 分钟失败：源文件结构不支持只取前 5 分钟，请改用「立即缓存此节目」")
                        isPrecaching = false
                        Handler(Looper.getMainLooper()).postDelayed({ triggerPreCache(continueChain = true) }, 3_000)
                        return@launch
                    }
                    // A 失败：删除 .tmp 与半成品。
                    // v3.2.123 方案A（用户 2026-12-29 口径）：连续失败 <3 次不回退整档——本轮放弃、
                    // 下轮巡逻重试半档（防一次 Connection reset 就白下 29MB 整档）；满 3 次才回退整档。
                    try { File(targetFile.parentFile, "$fileName.tmp").delete() } catch (_: Exception) {}
                    try { if (targetFile.exists()) targetFile.delete() } catch (_: Exception) {}
                    val attempts = (delayPlayPartialAttempts[fileName] ?: 0) + 1
                    if (attempts < 3) {
                        delayPlayPartialAttempts[fileName] = attempts
                        writePreCacheLog("DELAY-PLAY: A 部分下载第 $attempts/3 次失败，本轮不回退整档、下轮巡逻重试 file=$fileName")
                        isPrecaching = false
                        Handler(Looper.getMainLooper()).postDelayed({ triggerPreCache(continueChain = true) }, 3_000)
                        return@launch
                    }
                    delayPlayPartialAttempts.remove(fileName)
                    writePreCacheLog("DELAY-PLAY: A 部分下载连续 $attempts 次失败，清理半成品后回退整档下载 file=$fileName（该档按普通缓存计入名额）")
                }
                val connection = URL(url).openConnection() as HttpURLConnection
                connection.connectTimeout = 30000
                connection.readTimeout = 180000
                connection.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36")
                connection.setRequestProperty("Referer", "https://www.hndt.com/")
                connection.connect()
                if (connection.responseCode != 200) {
                    Log.e(TAG, "Pre-cache download failed: HTTP ${connection.responseCode} for $fileName")
                    if (manual) {
                        showManualCacheToast("缓存失败：服务器返回 HTTP ${connection.responseCode}")
                        writeServiceLog("notification", "MANUAL-CACHE: 失败 ep=${episode.id} file=$fileName 原因=HTTP ${connection.responseCode}")
                    }
                    // v3.2.27-fix: 失败目标进黑名单 + 延迟续链，避免立即重试同一目标死循环
                    markPreCacheFailed(fileName, episode)
                    // Download failed, release guard and schedule next pre-cache check
                    isPrecaching = false
                    Handler(Looper.getMainLooper()).postDelayed({ triggerPreCache(continueChain = true) }, 3_000)
                    return@launch
                }
                val expectedSize = connection.contentLengthLong
                val input = connection.inputStream
                val output = FileOutputStream(targetFile)
                val buffer = ByteArray(8192)
                var bytesRead: Int
                var totalRead = 0L
                while (input.read(buffer).also { bytesRead = it } != -1) {
                    output.write(buffer, 0, bytesRead)
                    totalRead += bytesRead
                }
                output.close()
                input.close()
                connection.disconnect()

                // v2.4.142: Reject truncated downloads before they poison the PCM decoder.
                if (expectedSize > 0 && totalRead < expectedSize * 0.99) {
                    throw java.io.IOException("Pre-cache download incomplete: $totalRead / $expectedSize bytes")
                }

                // v3.2.118: 整档写盘后先验证 MP4 结构（能定位 moov + 能解析时长 + 至少一条音频轨）。
                // 校验不过按下载失败处理：删坏文件、不写 files/full_files 标记、不计数、记坏文件标记。
                val mp4 = com.radio.app.utils.Mp4StructureValidator.validate(targetFile)
                if (!mp4.ok) {
                    writePreCacheLog("downloadPreCacheEpisode: MP4 校验失败→判下载失败 file=$fileName, 原因=${mp4.reason}, size=${targetFile.length()}")
                    writeServiceLog("notification", "cache: MP4 校验失败 file=$fileName, 原因=${mp4.reason}, 已删除坏文件、不写缓存标记")
                    try { targetFile.delete() } catch (_: Exception) {}
                    recordBadCacheFile(fileName, mp4.reason)
                    if (manual) {
                        showManualCacheToast("缓存失败：音频结构校验不通过（${mp4.reason}）")
                        writeServiceLog("notification", "MANUAL-CACHE: 失败 ep=${episode.id} file=$fileName 原因=MP4结构校验失败(${mp4.reason}), 已重新记坏文件标记")
                    }
                    markPreCacheFailed(fileName, episode)
                    sendCacheStateChangedBroadcast()
                    isPrecaching = false
                    Handler(Looper.getMainLooper()).postDelayed({ triggerPreCache(continueChain = true) }, 3_000)
                    return@launch
                }
                writePreCacheLog("downloadPreCacheEpisode: MP4 校验通过 file=$fileName, 时长=${mp4.durationMs / 1000}s, moov在尾=${mp4.moovAtEnd}")

                Log.d(TAG, "Pre-cache: downloaded ${targetFile.length()} bytes to ${targetFile.name}")
                // 预缓存下载成功，递增计数，记录文件名
                precacheCompletedCount++
                // v3.2.27-fix: 下载成功后从失败黑名单移除（此前可能因临时网络故障被误列入）
                failedPreCacheTargets.remove(fileName)
                synchronized(precacheCompletedFileNames) {
                    precacheCompletedFileNames.add(fileName)
                }
                writeServiceLog("notification", "downloadPreCacheEpisode: SUCCESS, file=$fileName, count=$precacheCompletedCount")
                if (manual) {
                    showManualCacheToast("缓存完成：${episode.title}（${targetFile.length() / 1024 / 1024}MB）")
                    writeServiceLog("notification", "MANUAL-CACHE: 完成 ep=${episode.id} file=$fileName size=${targetFile.length()} " +
                        "时长=${mp4.durationMs / 1000}s, MP4校验通过(moov在尾=${mp4.moovAtEnd})")
                }
                // v3.2.107: 整档文件已覆盖同名 5 分钟半档 → 移除延播半档标记，节目单改显"已缓存"
                clearPartialMarkAfterFullDownload(fileName, "precache")
                // v3.2.99: 延播目标整档下载完成（D 整档，或 A 部分下载失败回退的整档）——
                // 打延播专用标记并记入整档延播缓存集合，该档按普通缓存计入名额。
                if (delayKind != DelayCacheKind.NONE) {
                    markDelayPlayCacheFile(fileName)
                    markDelayPlayFullCacheFile(fileName)
                    writePreCacheLog("DELAY-PLAY: 整档延播缓存完成 file=$fileName, 已计入普通名额(现存整档延播=${fullDelayCachedFileCount()})")
                }
                sendCacheStateChangedBroadcast()
                // v2.4.175: 每次成功下载后按总容量清理，避免预缓存无限增长。
                cleanupPrecacheAudioCache()
                // Save cache file -> episode mapping for dislike filtering
                try {
                    val cacheMappingPrefs = getSharedPreferences("cache_episode_mapping", MODE_PRIVATE)
                    cacheMappingPrefs.edit()
                        .putString(fileName, com.google.gson.Gson().toJson(episode))
                        .apply()
                    Log.d(TAG, "Pre-cache: saved cache_episode_mapping for $fileName")
                } catch (e: Exception) {
                    Log.e(TAG, "Pre-cache: failed to save cache_episode_mapping: ${e.message}")
                }
                // [v2.4.61] 不再自动生成5分钟PCM文件，手动生成字幕时再生成
                // startPcmPreDecode(episode.id ?: "", targetFile, episode.title ?: "unknown")
                // startPcmPreDecodeIfNeeded()
                // [Fix] Persist the episode's metadata (date/title) to the episode_info table
                // now that the background recording has been saved. RadioPlaybackService never
                // wrote episode_info before, so auto-started subtitle tasks found no date/title.
                // saveEpisodeInfo fills the current date and a default title if the pre-cache
                // episode came in without them.
                try {
                    com.radio.app.database.RadioDatabaseHelper.getInstance(this@RadioPlaybackService).saveEpisodeInfo(episode)
                } catch (e: Exception) {
                    Log.w(TAG, "Pre-cache: failed to save episode_info for ${episode.id}: ${e.message}")
                }
                // [v2.4.10] 预缓存完成后，自动生成字幕（使用Whisper base模型）
                startPreCacheSubtitleGeneration(episode)
                // Download complete, release guard and schedule next pre-cache check
                isPrecaching = false
                Handler(Looper.getMainLooper()).post { triggerPreCache(continueChain = true) }
            } catch (e: Exception) {
                Log.e(TAG, "Pre-cache download error: ${e.message}")
                if (manual) {
                    showManualCacheToast("缓存失败：${e.message ?: e.javaClass.simpleName}")
                    writeServiceLog("notification", "MANUAL-CACHE: 失败 ep=${episode.id} file=$fileName " +
                        "原因=${e.javaClass.simpleName}: ${e.message}")
                }
                // 删除不完整的文件
                if (targetFile.exists()) {
                    writeServiceLog("notification", "DELETING file: ${targetFile.absolutePath}, size=${targetFile.length()} (pre-cache download error)")
                    targetFile.delete()
                }
                // v3.2.27-fix: 失败目标进黑名单 + 延迟续链，避免立即重试同一目标死循环
                markPreCacheFailed(fileName, episode)
                // Download error, release guard and schedule next pre-cache check
                isPrecaching = false
                Handler(Looper.getMainLooper()).postDelayed({ triggerPreCache(continueChain = true) }, 3_000)
            }
        }
    }

    /**
     * v2.4.188: Compute expected audio duration in milliseconds for an episode.
     * Uses episode metadata first, then falls back to parsing the URL time range
     * (e.g. sijiache_20240917_1730_1930.mp4 -> 2 hours), then start/end times.
     */
    private fun getExpectedAudioDurationMs(episode: Episode): Long {
        // 1. Episode metadata duration (seconds)
        val metaDuration = episode.duration?.let { if (it in 60..100000) it * 1000L else 0L } ?: 0L
        if (metaDuration > 0) return metaDuration

        // v3.1.119: 预缓存已将节目时长入库，优先从数据库获取
        // 即使episode.duration为0，DB中可能已有预缓存时存储的时长
        try {
            val dbHelper = RadioDatabaseHelper.getInstance(this)
            val dbEp = dbHelper.getEpisodeInfo(episode.id ?: "")
            if (dbEp != null && dbEp.duration > 0) {
                return dbEp.duration * 1000L
            }
        } catch (_: Exception) {}

        // 2. Parse URL path for HHMM_HHMM pattern at end of filename
        // v3.1.67: FIXED: regex now anchors at end of filename (\\.\\w+$) to avoid matching
        // date digits (e.g. "20241126_0700" instead of "0700_0900" in "sijiache_20241126_0700_0900.mp4").
        // The old regex `(\\d{2})(\\d{2})_(\\d{2})(\\d{2})` matched the first occurrence of 4digits_4digits
        // in the path, which could incorrectly match date parts like "41126_0700" → "1126_0700" (startHour=11,
        // startMin=26, endHour=07, endMin=00), producing a wildly wrong expected duration (~70440000ms for
        // a 2-hour segment) and causing validateCachedAudioFile to delete valid audio files.
        val audioUrl = episode.audioUrl
        if (!audioUrl.isNullOrBlank()) {
            val path = audioUrl.substringBeforeLast("?").substringAfterLast("/")
            val regex = Regex("(\\d{2})(\\d{2})_(\\d{2})(\\d{2})\\.\\w+$")
            val match = regex.find(path)
            if (match != null) {
                val (_, startHour, startMin, endHour, endMin) = match.groupValues
                try {
                    var start = startHour.toInt() * 3600000L + startMin.toInt() * 60000L
                    var end = endHour.toInt() * 3600000L + endMin.toInt() * 60000L
                    if (end < start) end += 24 * 3600000L
                    val duration = end - start
                    if (duration > 0) return duration
                } catch (_: Exception) {}
            }
        }

        // 3. Start/end time if available
        if (episode.startTime > 0 && episode.endTime > episode.startTime) {
            return episode.endTime - episode.startTime
        }

        return 0L
    }

    /**
     * v2.4.189: Validate a cached audio file. Returns true if MediaExtractor can read
     * a positive audio duration and the duration is not even slightly shorter than expected.
     * Truncated downloads (e.g. a 20MB file for a 2-hour programme) will fail this check
     * and be re-downloaded instead of poisoning the PCM decoder.
     *
     * Threshold: if actual duration is shorter than 98% of expected duration, treat as invalid.
     */
    private fun validateCachedAudioFile(audioFile: File, expectedDurationMs: Long): Boolean {
        if (!audioFile.exists() || audioFile.length() <= 1024 * 100) return false
        var extractor: MediaExtractor? = null
        try {
            extractor = MediaExtractor()
            extractor.setDataSource(audioFile.absolutePath)
            var actualDurationMs = 0L
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/") && format.containsKey(MediaFormat.KEY_DURATION)) {
                    actualDurationMs = format.getLong(MediaFormat.KEY_DURATION) / 1000
                    break
                }
            }
            if (actualDurationMs <= 0) return false
            if (expectedDurationMs > 0 && actualDurationMs < expectedDurationMs * 0.98) return false
            return true
        } catch (e: Exception) {
            Log.w(TAG, "validateCachedAudioFile failed for ${audioFile.name}: ${e.message}")
            return false
        } finally {
            extractor?.release()
        }
    }

    /**
     * v2.4.188: Delete cached PCM and .info files for an episode so they are regenerated
     * after the audio file is re-downloaded.
     */
    private fun cleanupPcmFilesForEpisode(episodeId: String) {
        try {
            val pcmCacheDir = com.radio.app.RadioApplication.getPcmCacheDir(this@RadioPlaybackService)
            listOf(
                "${episodeId}_full.pcm",
                "${episodeId}_full.info"
            ).forEach { name ->
                File(pcmCacheDir, name).takeIf { it.exists() }?.delete()
            }
        } catch (_: Exception) {}
    }

    /**
     * 预缓存下载完成后，后台解码前30分钟音频为PCM并缓存
     * 后续字幕生成时可直接使用预解码的PCM文件，跳过下载和解码阶段
     */
    private fun startPcmPreDecode(episodeId: String, audioFile: File, episodeTitle: String) {
        // v3.2.93: 延播期间只跳过"自动"预处理；用户手动生成字幕触发的 PCM 解码照常执行
        if (episodeId.isBlank()) {
            writePreCacheLog("startPcmPreDecode: empty episodeId, skipping PCM pre-decode")
            return
        }
        writePreCacheLog("startPcmPreDecode: launching PCM pre-decode for $episodeTitle ($episodeId)")
        serviceScope.launch {
            try {
                // [v2.1.0] Use centralized cache dir from RadioApplication
                val pcmCacheDir = com.radio.app.RadioApplication.getPcmCacheDir(this@RadioPlaybackService)
                if (!pcmCacheDir.exists()) pcmCacheDir.mkdirs()
                val pcmFile = File(pcmCacheDir, "${episodeId}_full.pcm")
                if (pcmFile.exists() && pcmFile.length() > 1024) {
                    // Validate format - must have .info file with version=3 (original rate, no resampling)
                    val infoFile = File(pcmFile.parentFile, pcmFile.nameWithoutExtension + ".info")
                    if (infoFile.exists() && infoFile.readText().contains("version=3")) {
                        writePreCacheLog("startPcmPreDecode: PCM cache already exists for $episodeTitle, skipping")
                        return@launch
                    }
                    writePreCacheLog("startPcmPreDecode: PCM format outdated, regenerating")
                    writeServiceLog("notification", "DELETING file: ${pcmFile.absolutePath}, size=${pcmFile.length()} (PCM format outdated)")
                    pcmFile.delete()
                    writeServiceLog("notification", "DELETING file: ${infoFile.absolutePath}, size=${infoFile.length()} (PCM info outdated)")
                    infoFile.delete()
                } else if (pcmFile.exists()) {
                    writeServiceLog("notification", "DELETING file: ${pcmFile.absolutePath}, size=${pcmFile.length()} (PCM too small/invalid)")
                    pcmFile.delete()
                }
                writePreCacheLog("startPcmPreDecode: decoding ${audioFile.length()} bytes from ${audioFile.name} to PCM...")
                val startTime = System.currentTimeMillis()

                // 获取音频时长
                val durationExtractor = MediaExtractor()
                var audioDurationUs = 0L
                try {
                    durationExtractor.setDataSource(audioFile.absolutePath)
                    for (i in 0 until durationExtractor.trackCount) {
                        val fmt = durationExtractor.getTrackFormat(i)
                        if (fmt.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                            audioDurationUs = fmt.getLong(MediaFormat.KEY_DURATION)
                            break
                        }
                    }
                } catch (e: Exception) {
                    writePreCacheLog("startPcmPreDecode: warning, failed to get duration: ${e.message}")
                } finally {
                    durationExtractor.release()
                }
                // [v2.0.72] PCM2 Fix: Pass ACTUAL audio duration, not capped at 5min.
                // The 5-minute window is handled internally by decodeToPcmForPreCache via stopAtUs.
                // Capping here caused bug: after seek to 15min, sampleTime(900M) >= durationUs(300M) → immediate EOS.
                writePreCacheLog("startPcmPreDecode: audio duration=${audioDurationUs / 1000000}s")

                // 解码到PCM
                decodeToPcmForPreCache(audioFile, pcmFile, audioDurationUs)

                val elapsed = (System.currentTimeMillis() - startTime) / 1000
                writePreCacheLog("startPcmPreDecode: PCM pre-decode complete for $episodeTitle, ${pcmFile.length()} bytes in ${elapsed}s")
            } catch (e: Exception) {
                writePreCacheLog("startPcmPreDecode: error for $episodeTitle: ${e.message}")
                Log.e(TAG, "PCM pre-decode failed for $episodeTitle", e)
            }
        }
    }

    /**
     * 检查当前播放节目的音频缓存，若已缓存且预处理开关开启，则触发PCM预解码
     * 从正常播放缓存（startBackgroundDownload）和预缓存下载（downloadPreCacheEpisode）都会调用
     */
    private fun startPcmPreDecodeIfNeeded() {
        // v3.2.93: 延播期间跳过自动 PCM 预生成（手动生成字幕触发的 PCM 不受影响）
        if (delayPlayActive) {
            writePreCacheLog("startPcmPreDecodeIfNeeded: skipped (delay-play active)")
            return
        }
        val appSettings = AppSettings.getInstance(this)
        if (!appSettings.enablePreprocessing) {
            writePreCacheLog("startPcmPreDecodeIfNeeded: preprocessing disabled, skipping")
            return
        }
        val episode = currentEpisode ?: return
        val episodeId = episode.id
        if (episodeId.isNullOrBlank()) {
            writePreCacheLog("startPcmPreDecodeIfNeeded: no episode id, skipping")
            return
        }
        val url = currentStreamUrl
        if (url.isBlank()) {
            writePreCacheLog("startPcmPreDecodeIfNeeded: no stream URL, skipping")
            return
        }
        val fileName = extractCacheFileName(url)
        // [v2.1.0] Use centralized cache dir
        val episodesDir = com.radio.app.RadioApplication.getEpisodesCacheDir(this@RadioPlaybackService)
        val audioFile = File(episodesDir, fileName)
        if (!audioFile.exists() || audioFile.length() <= 1024) {
            writePreCacheLog("startPcmPreDecodeIfNeeded: audio file not cached yet for ${episode.title} ($fileName)")
            return
        }
        // 检查PCM是否已解码
        // [v2.1.0] Use centralized cache dir from RadioApplication
        val pcmCacheDir = com.radio.app.RadioApplication.getPcmCacheDir(this@RadioPlaybackService)
        val pcmFile = File(pcmCacheDir, "${episodeId}_full.pcm")
        if (pcmFile.exists() && pcmFile.length() > 1024) {
            // Check if existing PCM needs regeneration (format changed in v2.0.5: original rate, version=3)
            val infoFile = File(pcmFile.parentFile, pcmFile.nameWithoutExtension + ".info")
            if (infoFile.exists() && infoFile.readText().contains("version=3")) {
                writePreCacheLog("startPcmPreDecodeIfNeeded: PCM already exists for ${episode.title}, skipping")
                return
            }
            writePreCacheLog("startPcmPreDecodeIfNeeded: PCM format outdated, regenerating")
            writeServiceLog("notification", "DELETING file: ${pcmFile.absolutePath}, size=${pcmFile.length()} (PCM format outdated, pre-decode-if-needed)")
            pcmFile.delete()
            writeServiceLog("notification", "DELETING file: ${infoFile.absolutePath}, size=${infoFile.length()} (PCM info outdated, pre-decode-if-needed)")
            infoFile.delete()
        }
        writePreCacheLog("startPcmPreDecodeIfNeeded: triggering PCM pre-decode from normal cache for ${episode.title}")
        startPcmPreDecode(episodeId, audioFile, episode.title ?: "unknown")
    }

    /**
     * v2.4.61: 手动触发当前节目的5分钟PCM预解码（手动生成字幕时调用）。
     * 与 startPcmPreDecodeIfNeeded 不同，此方法忽略 enablePreprocessing 开关，
     * 因为用户明确请求了字幕生成，需要准备PCM数据。
     */
    fun requestManualPcmPreDecode() {
        val episode = currentEpisode ?: run {
            writePreCacheLog("requestManualPcmPreDecode: no current episode, skipping")
            return
        }
        val episodeId = episode.id
        if (episodeId.isNullOrBlank()) {
            writePreCacheLog("requestManualPcmPreDecode: no episode id, skipping")
            return
        }
        val url = currentStreamUrl
        if (url.isBlank()) {
            writePreCacheLog("requestManualPcmPreDecode: no stream URL, skipping")
            return
        }
        val fileName = extractCacheFileName(url)
        val episodesDir = com.radio.app.RadioApplication.getEpisodesCacheDir(this@RadioPlaybackService)
        val audioFile = File(episodesDir, fileName)
        if (!audioFile.exists() || audioFile.length() <= 1024) {
            writePreCacheLog("requestManualPcmPreDecode: audio file not cached yet for ${episode.title} ($fileName), PCM will be generated during subtitle processing")
            return
        }
        writePreCacheLog("requestManualPcmPreDecode: triggering manual PCM pre-decode for ${episode.title}")
        startPcmPreDecode(episodeId, audioFile, episode.title ?: "unknown")
    }

    /**
     * v3.1.270-fix: 统一解析节目时长（毫秒）。
     * 修复：跨天节目（fetchCrossDayEpisode构造）的duration单位是毫秒（如5400000=90分钟），
     * 旧逻辑按秒判断（it in 60..100000），导致90分钟节目被误判为无效 → 回退2小时默认值（120分钟）。
     * 解析优先级：
     *   1. 从音频URL的时间范围解析（如 ..._0930_1100.mp4 → 90分钟），最可靠；
     *   2. episode.duration（兼容秒与毫秒两种单位）；
     *   3. 兜底2小时。
     */
    private fun resolveEpisodeDurationMs(episode: Episode): Long {
        // 1. URL时间范围解析（如 sijiache_20250512_0930_1100.mp4 → 5400000ms）
        val urlDuration = com.radio.app.utils.SegmentGenerator.getDurationFromAudioUrl(episode.audioUrl)
        if (urlDuration > 60_000L) return urlDuration

        // 2. episode.duration：兼容两种单位
        //    - API节目: 秒（如 5400 = 90分钟）
        //    - 跨天节目(fetchCrossDayEpisode): 毫秒（如 5400000）
        val d = episode.duration ?: 0L
        val durationMs = when {
            d in 60..100000 -> d * 1000L          // 秒 → 毫秒
            d in 60_000..100_000_000L -> d        // 已是毫秒
            else -> 0L
        }
        if (durationMs > 60_000L) return durationMs

        // 3. 兜底：2小时
        return 7200_000L
    }

    /**
     * v3.1.270-fix: 从音频URL提取时间段（如 _0930_1100.mp4 → "0930_1100"）。
     * 用于跨天节目只合并同一节目时段的分段，避免合并当天无关节目的分段。
     */
    private fun extractTimeSlotFromUrl(audioUrl: String?): String? {
        if (audioUrl.isNullOrBlank()) return null
        try {
            val path = audioUrl.substringAfterLast("/").substringBefore("?")
            val match = Regex("_(\\d{4})_(\\d{4})\\.mp4").find(path) ?: return null
            val slot = "${match.groupValues[1]}_${match.groupValues[2]}"
            // 校验为合法时间段（HHMM_HHMM）
            val parts = slot.split("_")
            if (parts.size == 2 && parts[0].matches(Regex("\\d{4}")) && parts[1].matches(Regex("\\d{4}"))) {
                return slot
            }
        } catch (_: Exception) {}
        return null
    }

    /**
     * v2.4.10: 预缓存完成后自动生成字幕
     * 使用Whisper base模型，预生成字幕的节目数取自设置中的预缓存节目个数
     */
    private fun startPreCacheSubtitleGeneration(episode: Episode) {
        // v3.2.93: 延播期间跳过自动字幕生成；延播专用缓存节目只播 5 分钟即删，不自动生成
        if (delayPlayActive) {
            writePreCacheLog("startPreCacheSubtitleGeneration: skipped (delay-play active)")
            return
        }
        if (isDelayPlayCacheFile(extractCacheFileName(episode.audioUrl))) {
            writePreCacheLog("startPreCacheSubtitleGeneration: skipped (delay-play cache file, ep=${episode.id})")
            return
        }
        val appSettings = AppSettings.getInstance(this)
        // v2.4.96: Check independent pre-generate subtitles toggle
        if (!appSettings.enablePreGenerateSubtitles) {
            writePreCacheLog("startPreCacheSubtitleGeneration: pre-generate subtitles disabled, skipping")
            return
        }
        val episodeId = episode.id
        if (episodeId.isNullOrBlank()) {
            writePreCacheLog("startPreCacheSubtitleGeneration: empty episodeId, skipping")
            return
        }
        // [v2.4.14] Skip episodes marked as "no preprocessing needed"
        if (appSettings.isNoPreprocess(episodeId)) {
            writePreCacheLog("startPreCacheSubtitleGeneration:  episode $episodeId marked as no-preprocess, skipping")
            return
        }
        // v2.4.83: Skip episodes that are disliked
        if (appSettings.isDisliked(episodeId)) {
            writePreCacheLog("startPreCacheSubtitleGeneration:  episode $episodeId is disliked, skipping")
            return
        }
        if (!episode.title.isNullOrBlank() && appSettings.isDislikedByTitle(episode.stationId, episode.title)) {
            writePreCacheLog("startPreCacheSubtitleGeneration:  episode $episodeId title='${episode.title}' is disliked, skipping")
            return
        }
        val audioUrl = episode.audioUrl
        if (audioUrl.isNullOrBlank()) {
            writePreCacheLog("startPreCacheSubtitleGeneration: empty audioUrl, skipping")
            return
        }

        // [v2.4.18] Check if subtitles are COMPLETE (not just existing) — incomplete subtitles need regeneration
        try {
            val dbHelper = com.radio.app.database.RadioDatabaseHelper.getInstance(this)
            if (dbHelper.hasCompleteSubtitles(episodeId)) {
                // v2.4.83: Log detailed info about why it's being skipped
                val segmentCount = try { dbHelper.getSubtitleSegmentCount(episodeId) } catch (_: Exception) { -1 }
                val audioFile = File(getExternalFilesDir("episodes"), extractCacheFileName(audioUrl))
                writePreCacheLog("startPreCacheSubtitleGeneration:  SKIP $episodeId: complete subtitles exist (segments=$segmentCount, audioCached=${audioFile.exists()}, audioSize=${if (audioFile.exists()) audioFile.length() else 0})")
                return
            }
        } catch (e: Exception) {
            writePreCacheLog("startPreCacheSubtitleGeneration: error checking subtitle status: ${e.message}")
        }

        writePreCacheLog("startPreCacheSubtitleGeneration: triggering subtitle generation for ${episode.title} ($episodeId)")

        // v2.4.73: Write episode_info to database BEFORE starting subtitle generation.
        // Previously, episode_info was only created in ensureEpisodeInfo() during subtitle
        // generation, which was too late — the notification showed "广播节目录音" placeholder.
        // Now we save it here, using the title from the Episode object (from radio schedule API).
        try {
            val dbHelper = com.radio.app.database.RadioDatabaseHelper.getInstance(this)
            val existing = dbHelper.getEpisodeInfo(episodeId)
            if (existing == null) {
                // No episode_info row — create one with the title from the Episode object
                val ep = com.radio.app.models.Episode().apply {
                    this.id = episodeId
                    this.title = episode.title.ifBlank { episodeId }
                    this.broadcastAt = episode.broadcastAt
                    this.audioUrl = audioUrl
                }
                dbHelper.saveEpisodeInfo(ep)
                writePreCacheLog("startPreCacheSubtitleGeneration:  saved episode_info (title=${episode.title})")
            } else if (existing.title.isNullOrBlank()) {
                // Row exists but title is empty — fill it in
                existing.title = episode.title.ifBlank { episodeId }
                dbHelper.saveEpisodeInfo(existing)
                writePreCacheLog("startPreCacheSubtitleGeneration:  filled missing title=${episode.title}")
            }
        } catch (e: Exception) {
            writePreCacheLog("startPreCacheSubtitleGeneration:  error saving episode_info: ${e.message}")
        }

        // v2.4.91: Pre-segment with fixed 15-minute segments before subtitle generation
        // This gives immediate segment count in the episode list
        try {
            // v3.1.270-fix: 统一时长解析（URL时间范围优先，兼容秒/毫秒单位），
            // 修复跨天节目duration为毫秒被误判无效导致90分钟节目按120分钟分段的问题
            val durationMs = resolveEpisodeDurationMs(episode)
            com.radio.app.utils.SegmentGenerator.preSegmentFixed(this, episodeId, durationMs)
        } catch (e: Exception) {
            writePreCacheLog("startPreCacheSubtitleGeneration: pre-segment failed: ${e.message}")
        }

        // 发送Intent启动SubtitleGeneratorService，使用"precache_subtitle"作为任务类型
        // 添加extra标记force_whisper_base=true，让SubtitleGeneratorService使用Whisper base模型
        val subtitleIntent = android.content.Intent(this, com.radio.app.services.SubtitleGeneratorService::class.java).apply {
            putExtra("episode_id", episodeId)
            putExtra("audio_url", audioUrl)
            putExtra("task_type", "subtitle")
            putExtra("precache_subtitle", true)
            putExtra("force_whisper_base", true)
        }
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                startForegroundService(subtitleIntent)
            } else {
                startService(subtitleIntent)
            }
            writePreCacheLog("startPreCacheSubtitleGeneration: subtitle service started for $episodeId")
        } catch (e: Exception) {
            writePreCacheLog("startPreCacheSubtitleGeneration: failed to start subtitle service: ${e.message}")
            Log.e(TAG, "Pre-cache subtitle generation failed to start: ${e.message}")
        }
    }

    /**
     * v2.4.123: Start PCM-only generation for an episode.
     * This generates 5-min PCM and full PCM without generating subtitles.
     * Used when pre-generate subtitles is OFF but preprocessing is ON.
     */
    // v3.1.262: 记录一次PCM生成失败。巡逻据此把该节目优先重试。
    private fun recordPcmGenFailure(episodeId: String) {
        if (episodeId.isBlank()) return
        pcmGenFailTimestamps[episodeId] = System.currentTimeMillis()
        writePreCacheLog("recordPcmGenFailure: ${episodeId} 已登记PCM失败，下一巡逻优先重试")
    }

    private fun startPreCachePcmGeneration(episode: Episode) {
        // v3.2.93: 延播期间跳过自动 PCM/预分段；延播专用缓存节目只播 5 分钟即删，不自动生成
        if (delayPlayActive) {
            writePreCacheLog("startPreCachePcmGeneration: skipped (delay-play active)")
            return
        }
        if (isDelayPlayCacheFile(extractCacheFileName(episode.audioUrl))) {
            writePreCacheLog("startPreCachePcmGeneration: skipped (delay-play cache file, ep=${episode.id})")
            return
        }
        val episodeId = episode.id ?: return
        if (episodeId.isBlank()) return
        val audioUrl = episode.audioUrl ?: return
        if (audioUrl.isBlank()) return

        writePreCacheLog("startPreCachePcmGeneration:  starting PCM + fixed 15-min segment generation for $episodeId (url=$audioUrl)")

        // Step 1: Run pre-segmentation (creates fixed 15-min placeholder segments)
        try {
            // v3.1.270-fix: 统一时长解析（URL时间范围优先，兼容秒/毫秒单位）
            val durationMs = resolveEpisodeDurationMs(episode)
            writePreCacheLog("startPreCachePcmGeneration:  calling preSegmentFixed for $episodeId, durationMs=$durationMs (fixed 15-min segments)")
            com.radio.app.utils.SegmentGenerator.preSegmentFixed(this, episodeId, durationMs)
            writePreCacheLog("startPreCachePcmGeneration:  preSegmentFixed completed for $episodeId")
        } catch (e: Exception) {
            writePreCacheLog("startPreCachePcmGeneration: pre-segment failed: ${e.message}")
        }

        // Step 2: Pre-generate PCM files (5-min + full) in background thread.
        // v2.4.125: Previously this started SubtitleGeneratorService with task_type="segment",
        // which triggered AI ASR segmentation (Whisper/Vosk) that could fail with
        // "分段失败" errors. Now we directly decode PCM without AI segmentation.
        // v3.1.2: 添加进度通知，类似预分段。
        // v3.1.4: 取消进度条，改为显示已用时间和估计剩余时间。
        // v3.2.0: 使用唯一通知ID避免多节目循环显示；增加取消按钮和取消标志。
        // v3.1.8: 防止同一节目重复触发预生成
        if (pcmPregenCancelFlags.containsKey(episodeId)) {
            writePreCacheLog("startPreCachePcmGeneration:  already generating PCM for $episodeId, skipping duplicate")
            return
        }
        pcmPregenCancelFlags[episodeId] = false
        val notifId = getPcmPregenNotificationId(episodeId)
        // v3.1.65: 提前创建通知通道，确保通知栏正常显示
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                if (nm.getNotificationChannel("pcm_pregen_channel") == null) {
                    nm.createNotificationChannel(android.app.NotificationChannel(
                        "pcm_pregen_channel", "PCM预生成", NotificationManager.IMPORTANCE_LOW
                    ))
                }
            }
        } catch (_: Exception) {}
        Thread {
            // v3.1.83: 计时器在Thread开始时初始化，但首次进度回调时重置为实际解码开始时间
            // 不包含队列等待、文件检查等前置操作，只统计当前文件解码时间，与pcm_gen.log记录一致
            var pcmStartTime = System.currentTimeMillis()
            var pcmDecodeStartMs = 0L  // v3.1.83: 首次进度回调时设为实际解码开始时间
            try {
                // 检查取消标志，如果已被取消则提前返回
                if (pcmPregenCancelFlags[episodeId] == true) {
                    writePreCacheLog("startPreCachePcmGeneration:  cancelled before starting PCM decode for $episodeId")
                    pcmPregenCancelFlags.remove(episodeId)
                    return@Thread
                }

                // v3.1.73: 在开始解码前检查音频文件是否已缓存。
                // 如果未缓存，下载MP4再解码，替代流式解码。
                // 即使重新下载mp4再解码，总时间也远少于流式解码。
                val episodesDir = com.radio.app.RadioApplication.getEpisodesCacheDir(this@RadioPlaybackService)
                val audioFileName = extractCacheFileName(audioUrl)
                val cachedAudioFile = File(episodesDir, audioFileName)
                if (!cachedAudioFile.exists() || cachedAudioFile.length() <= 1024) {
                    writePreCacheLog("startPreCachePcmGeneration:  audio file not cached for $episodeId (file=$audioFileName), downloading MP4 first...")
                    // v3.1.73: 下载MP4文件到缓存目录
                    try {
                        val downloadSuccess = downloadAudioFile(audioUrl, cachedAudioFile)
                        if (downloadSuccess && cachedAudioFile.exists() && cachedAudioFile.length() > 1024) {
                            writePreCacheLog("startPreCachePcmGeneration:  MP4 downloaded for $episodeId: ${cachedAudioFile.length()} bytes")
                        } else {
                            writePreCacheLog("startPreCachePcmGeneration:  MP4 download FAILED for $episodeId")
                            recordPcmGenFailure(episodeId)
                            pcmPregenCancelFlags.remove(episodeId)
                            try {
                                val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                                nm.cancel(notifId)
                            } catch (_: Exception) {}
                            return@Thread
                        }
                    } catch (e: Exception) {
                        writePreCacheLog("startPreCachePcmGeneration:  MP4 download exception for $episodeId: ${e.message}")
                        recordPcmGenFailure(episodeId)
                        pcmPregenCancelFlags.remove(episodeId)
                        try {
                            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                            nm.cancel(notifId)
                        } catch (_: Exception) {}
                        return@Thread
                    }
                }

                writePreCacheLog("startPreCachePcmGeneration:  starting PCM decode for $episodeId")
                // v3.1.80: 先显示初始通知（0%），加上日期和标题
                try {
                    val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                    val title = "预生成PCM [${episode.title ?: episodeId}]"
                    val epDateStr = when {
                        episode.startTime > 0 && episode.endTime > episode.startTime -> {
                            val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
                            fmt.format(java.util.Date(episode.startTime))
                        }
                        episode.broadcastAt.length >= 10 -> episode.broadcastAt.substring(0, 10)
                        else -> ""
                    }
                    val initialContent = if (epDateStr.isNotEmpty()) {
                        "$epDateStr · 正在准备解码..."
                    } else {
                        "正在准备解码..."
                    }
                    val cancelIntent = Intent(ACTION_CANCEL_PCM_PREGEN)
                        .setClass(this@RadioPlaybackService, com.radio.app.utils.PcmPregenCancelReceiver::class.java)
                        .apply {
                            putExtra("episode_id", episodeId)
                            putExtra("notif_id", notifId)
                        }
                    val cancelPendingIntent = PendingIntent.getBroadcast(
                        this@RadioPlaybackService, notifId, cancelIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    val initialNotif = NotificationCompat.Builder(this@RadioPlaybackService, "pcm_pregen_channel")
                        .setSmallIcon(android.R.drawable.ic_media_ff)
                        .setContentTitle(title)
                        .setContentText(initialContent)
                        .setOngoing(false)
                        .setOnlyAlertOnce(true)
                        .addAction(android.R.drawable.ic_menu_close_clear_cancel, "取消", cancelPendingIntent)
                        .build()
                    nm.notify(notifId, initialNotif)
                } catch (_: Exception) {}
                // v2.4.139: Pass episode metadata duration so the analyzer can fall back when
                // MediaExtractor fails to read the MP4 duration (a common cause of mp4DurationMs=0
                // in .info files).
                val expectedDurationMs = episode.duration?.let { if (it > 0) it * 1000L else 0L } ?: 0L
                val success = com.radio.app.utils.AudioSegmentAnalyzer.preGeneratePcmFiles(
                    this, episodeId, audioUrl, expectedDurationMs,
                    progressCallback = { pct ->
                        try {
                            // 每次回调时检查取消标志
                            if (pcmPregenCancelFlags[episodeId] == true) {
                                writePreCacheLog("startPreCachePcmGeneration:  cancelled during PCM decode for $episodeId at ${pct}%")
                                return@preGeneratePcmFiles
                            }

                            // v3.1.83: 首次进度回调标记解码开始时间，排除文件检查等前置操作
                            // 与pcm_gen.log记录方案一致：只统计实际解码时间，不包含队列等待、文件检查
                            if (pcmDecodeStartMs == 0L) {
                                pcmDecodeStartMs = System.currentTimeMillis()
                            }

                            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                                if (nm.getNotificationChannel("pcm_pregen_channel") == null) {
                                    nm.createNotificationChannel(NotificationChannel("pcm_pregen_channel", "PCM预生成", NotificationManager.IMPORTANCE_LOW))
                                }
                            }
                            val title = "预生成PCM [${episode.title ?: episodeId}]"
                            val epDateStr = when {
                                episode.startTime > 0 && episode.endTime > episode.startTime -> {
                                    val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
                                    fmt.format(java.util.Date(episode.startTime))
                                }
                                episode.broadcastAt.length >= 10 -> episode.broadcastAt.substring(0, 10)
                                else -> ""
                            }
                            val elapsedMs = System.currentTimeMillis() - pcmDecodeStartMs
                            val elapsedStr = if (pct > 0) {
                                val estTotalMs = (elapsedMs * 100L) / pct
                                val etaMs = (estTotalMs - elapsedMs).coerceAtLeast(0L)
                                val elapsed = formatDurationMmSs(elapsedMs)
                                val eta = formatDurationMmSs(etaMs)
                                "已用 $elapsed，预计剩余 $eta"
                            } else {
                                "已用 ${formatDurationMmSs(elapsedMs)}"
                            }
                            val contentText = if (pct >= 100) {
                                "$epDateStr · PCM生成完成 ($elapsedStr)"
                            } else {
                                "$epDateStr · 正在解码... ${pct}% ($elapsedStr)"
                            }

                            // 创建取消按钮的 PendingIntent
                            // v3.1.64: 显式设置接收器类名（Android 12+ 要求显式广播），
                            // 同时传递 notif_id 以便接收器立即取消通知。
                            val cancelIntent = Intent(ACTION_CANCEL_PCM_PREGEN)
                                .setClass(this@RadioPlaybackService, com.radio.app.utils.PcmPregenCancelReceiver::class.java)
                                .apply {
                                    putExtra("episode_id", episodeId)
                                    putExtra("notif_id", notifId)
                                }
                            val cancelPendingIntent = PendingIntent.getBroadcast(
                                this@RadioPlaybackService,
                                notifId,
                                cancelIntent,
                                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                            )

                            val notif = NotificationCompat.Builder(this@RadioPlaybackService, "pcm_pregen_channel")
                                .setSmallIcon(android.R.drawable.ic_media_ff)
                                .setContentTitle(title)
                                .setContentText(contentText)
                                // v3.1.64: 全程设为ongoing（0-99%），确保取消按钮始终可见
                                .setOngoing(pct < 100)
                                .setAutoCancel(false)
                                .setOnlyAlertOnce(true)
                                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "取消", cancelPendingIntent)
                                .build()
                            nm.notify(notifId, notif)
                        } catch (_: Exception) {}
                    }
                )
                if (success) {
                    // v3.1.262: PCM生成成功，清除失败标记，解除优先重试身份
                    pcmGenFailTimestamps.remove(episodeId)
                    writePreCacheLog("startPreCachePcmGeneration:  PCM generation SUCCESS for $episodeId")
                } else {
                    // v3.1.67: 记录PCM生成失败原因到专用日志
                    val pcmCacheDir = com.radio.app.RadioApplication.getPcmCacheDir(this@RadioPlaybackService)
                    val fullPcmFile = File(pcmCacheDir, "${episodeId}_full.pcm")
                    val episodesDir = com.radio.app.RadioApplication.getEpisodesCacheDir(this@RadioPlaybackService)
                    // v3.1.73: 按URL文件名搜索而非episodeId，因为缓存文件名是URL文件名而非episodeId
                    val audioFileName = extractCacheFileName(audioUrl)
                    val audioFile = if (audioFileName.isNotBlank()) {
                        File(episodesDir, audioFileName).takeIf { it.exists() && it.length() > 1024 }
                    } else {
                        episodesDir.listFiles()?.find { it.name.contains(episodeId) && it.length() > 1024 }
                    }
                    val pcmExists = fullPcmFile.exists().let { if (it) "fullPCM=${fullPcmFile.length()}" else "noFullPCM" }
                    val audioInfo = if (audioFile != null) "audioExist=${audioFile.length()}" else "audioMissing"
                    // v3.1.72: 记录PCM生成失败时的详细状态，包括是否尝试了流式解码
                    val streamingAttempted = if (audioFile == null && audioUrl.startsWith("http")) "streamingAttempted" else "noStreamingAttempt"
                    val extraInfo = "$pcmExists $audioInfo $streamingAttempted"
                    writePcmFailureLog(
                        episodeId = episodeId,
                        episodeTitle = episode.title,
                        audioUrl = audioUrl,
                        failureReason = "decodeAudioToPcm_failed",
                        extraInfo = extraInfo
                    )
                    // v3.1.73: 记录失败到pcm_gen.log
                    val failTimeMs = System.currentTimeMillis() - pcmStartTime
                    writePcmGenLog(episodeId, audioUrl, failTimeMs, 0L, false, "preGeneratePcmFiles_failed audioFile=$audioInfo")
                    writePreCacheLog("startPreCachePcmGeneration:  PCM generation FAILED for $episodeId (audio file may not be cached)")
                    recordPcmGenFailure(episodeId)
                }
                // 完成后清除取消标志并取消进度通知
                pcmPregenCancelFlags.remove(episodeId)
                try {
                    val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                    nm.cancel(notifId)
                } catch (_: Exception) {}
            } catch (e: Exception) {
                writePreCacheLog("startPreCachePcmGeneration:  PCM generation exception: ${e.message}")
                recordPcmGenFailure(episodeId)
                writePcmFailureLog(
                    episodeId = episodeId,
                    episodeTitle = episode.title,
                    audioUrl = audioUrl,
                    failureReason = "decodeAudioToPcm_exception",
                    extraInfo = "exception=${e.message}"
                )
                // v3.1.73: 记录异常到pcm_gen.log
                val failTimeMs = System.currentTimeMillis() - pcmStartTime
                writePcmGenLog(episodeId, audioUrl, failTimeMs, 0L, false, "exception=${e.message}")
                pcmPregenCancelFlags.remove(episodeId)
                try {
                    val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                    nm.cancel(notifId)
                } catch (_: Exception) {}
            }
        }.start()
    }

    private fun formatDurationMmSs(ms: Long): String {
        val totalSec = (ms / 1000).toInt()
        val min = totalSec / 60
        val sec = totalSec % 60
        return String.format(java.util.Locale.US, "%02d:%02d", min, sec)
    }

    /**
     * v3.2.50-fix: PCM 预生成进度通知固定使用单一通知 ID。
     * 根因：原实现每个节目递增一个新 ID（2000, 2001, 2002...），当前播放节目 PCM 重试
     * 反复取消队列任务并启动新任务，旧任务通知若未及时 cancel，多个"预生成PCM"通知
     * 连续堆积（ongoing 不可被用户清除），超出系统每应用活跃通知配额后，
     * 最早发出的播放通知（ID=1）被系统挤出 → 播放通知栏消失。
     * 改为固定单条：新任务进度直接覆盖旧任务通知，同屏永远最多一条预生成通知，不堆积。
     */
    private fun getPcmPregenNotificationId(episodeId: String): Int {
        return 2000
    }

    /**
     * v2.4.13: Subtitle Patrol - scan cached episodes after current one and auto-generate
     * subtitles for episodes that are cached but don't have subtitles yet.
     * Only runs when subtitle generation service is idle (not busy with other tasks).
     */
    private fun patrolSubtitleGeneration() {
        // v3.2.93: 延播 5 分钟期间跳过自动字幕/PCM/分段巡检（用户手动操作不受影响）
        if (delayPlayActive) {
            writePreCacheLog("patrolSubtitle: skipped (delay-play active)")
            return
        }
        val appSettings = AppSettings.getInstance(this)
        // v3.1.61: 是否预生成PCM由预处理开关和预生成开关共同决定。
        // 两个开关都关闭时，不生成PCM，但巡逻本身继续执行（检查缓存等）。
        val subtitlesEnabled = appSettings.enablePreGenerateSubtitles
        val preprocessingEnabled = appSettings.enablePreprocessing
        if (!subtitlesEnabled && !preprocessingEnabled) {
            writePreCacheLog("patrolSubtitle:  both subtitles/preprocessing disabled, PCM generation skipped")
        } else if (!subtitlesEnabled && preprocessingEnabled) {
            writePreCacheLog("patrolSubtitle:  subtitles OFF but preprocessing ON, PCM generation enabled")
        }
        // [v2.4.13] Check if subtitle service is busy (cross-process via flag file)
        val busyFlag = java.io.File(
            android.os.Environment.getExternalStorageDirectory(),
            "RadioApp/subtitle_service_busy.flag"
        )
        if (busyFlag.exists()) {
            // v2.4.65: Reduced stale timeout from 15min to 2min.
            // With heartbeat (flag timestamp updated every chunk), a live task updates the flag
            // every ~15-30 seconds. If no update for 2 minutes, the service is definitely dead.
            val flagAge = System.currentTimeMillis() - busyFlag.lastModified()
            if (flagAge > 2 * 60 * 1000L) {
                writePreCacheLog("patrolSubtitle:  stale busy flag detected (age=${flagAge/1000}s > 2min), deleting and continuing patrol")
                busyFlag.delete()
            } else {
                writePreCacheLog("patrolSubtitle:  subtitle service is busy (flag age=${flagAge/1000}s), skipping patrol")
                return
            }
        }
        // v2.4.59: Check if subtitle service is already running (component check)
        val subtitleRunning = try {
            val mgr = getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            @Suppress("DEPRECATION")
            mgr.getRunningServices(100)?.any { it.service.className == "com.radio.app.services.SubtitleGeneratorService" } ?: false
        } catch (_: Exception) { false }
        if (subtitleRunning) {
            writePreCacheLog("patrolSubtitle:  SubtitleGeneratorService is running, skipping patrol")
            return
        }

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val currentEp = currentEpisode ?: return@launch
                if (currentEp.id.isNullOrBlank()) return@launch

                writePreCacheLog("patrolSubtitle:  patrol started, currentEp=${currentEp.title}")

                // Load pre-cache list and find episodes after current one
                // v3.1.257: 字幕巡逻也基于有界净化后的预缓存队列，避免遍历数百条未来节目
                val preCacheList = prunePreCacheList()
                var currentIdx = preCacheList.indexOfFirst { it.id == currentEp.id }
                if (currentIdx < 0) {
                    currentIdx = preCacheList.indexOfFirst { it.audioUrl == currentEp.audioUrl }
                }
                if (currentIdx < 0) {
                    writePreCacheLog("patrolSubtitle:  current episode not in preCacheList, scanning all episodes")
                    currentIdx = -1  // [v2.4.19] Scan all episodes if current not found
                }

                val episodesDir = com.radio.app.RadioApplication.getEpisodesCacheDir(this@RadioPlaybackService)
                val dbHelper = com.radio.app.database.RadioDatabaseHelper.getInstance(this@RadioPlaybackService)
                val pcmCacheDir = com.radio.app.RadioApplication.getPcmCacheDir(this@RadioPlaybackService)
                val cachedNames = episodesDir.listFiles()
                    ?.filter { it.isFile && it.length() > 1024 }
                    ?.map { it.name }?.toSet() ?: emptySet()
                val settings = AppSettings.getInstance(this@RadioPlaybackService)
                val targetCount = settings.preloadCacheCount

                // v2.4.93: Only scan episodes AFTER the current one.
                // Previously also scanned episodes before current — this wasted resources
                // processing past episodes that the user has already moved past.
                // v3.1.59: 优先处理近期节目，非近期节目也会被扫描（两遍扫描策略）
                val recentDateRange = getRecentDateRange()
                val baseOrder = if (currentIdx >= 0) {
                    if (recentDateRange != null) {
                        val recent = mutableListOf<Int>()
                        val nonRecent = mutableListOf<Int>()
                        for (i in (currentIdx + 1) until preCacheList.size) {
                            val ep = preCacheList[i]
                            val epDate = ep.broadcastAt?.take(10) ?: ""
                            if (epDate.isNotBlank() && (epDate < recentDateRange.first || epDate > recentDateRange.second)) {
                                nonRecent.add(i)
                            } else {
                                recent.add(i)
                            }
                        }
                        recent + nonRecent  // 近期优先
                    } else {
                        ((currentIdx + 1) until preCacheList.size).toList()
                    }
                } else {
                    writePreCacheLog("patrolSubtitle:  current episode not in preCacheList, cannot determine position — skipping patrol")
                    emptyList()
                }
                // v3.1.262: "补全PCM"优先——把PCM生成失败过的节目排到本轮扫描最前，尽快再次重试生成PCM。
                // 失败节目会先被再次尝试(仍缺音频则先触发预缓存下载)，成功后(或超过窗口期)自动降级回普通顺序。
                val failCutoff = System.currentTimeMillis() - PCM_FAIL_RETRY_WINDOW_MS
                val pcmFailFirst = baseOrder.filter { i ->
                    val eid = preCacheList[i].id ?: return@filter false
                    val t = pcmGenFailTimestamps[eid]
                    t != null && t > failCutoff
                }
                val scanOrder = if (pcmFailFirst.isNotEmpty()) {
                    writePreCacheLog("patrolSubtitle:  检测到 ${pcmFailFirst.size} 个PCM生成失败的节目，优先重试补全PCM")
                    (pcmFailFirst + baseOrder).distinct()
                } else {
                    baseOrder
                }

                // [v2.4.81] Better patrol logging: count what was scanned
                var totalScanned = 0
                var withAudio = 0
                var withSubtitles = 0
                var withoutAudio = 0

                var validEpisodeCounter = 0
                var processedCount = 0  // v3.1.4: 批量处理计数，每次巡逻最多处理 preloadCacheCount 个节目
                for (i in scanOrder) {
                    var ep = preCacheList[i]
                    if (ep.id.isNullOrBlank() || ep.audioUrl.isBlank()) continue
                    // v2.4.148: The pre-cache list may contain only id+url. Enrich from the
                    // episode_info DB so patrol notifications and skip-by-title work offline.
                    ep = enrichEpisodeFromDbIfNeeded(ep)
                    totalScanned++

                    // v3.1.2: 跳过不喜欢和无需预处理的节目，不计入有效节目计数
                    if (settings.isNoPreprocess(ep.id)) {
                        // v3.2.31-fix: SKIP 明细降为 logcat（不写文件），巡逻完成仍有汇总计数
                        Log.d(TAG, "patrolSubtitle: SKIP ep=${ep.id}, noPreprocess")
                        continue
                    }
                    if (settings.isDisliked(ep.id) || (!ep.title.isNullOrBlank() && settings.isDislikedByTitle(ep.stationId, ep.title))) {
                        Log.d(TAG, "patrolSubtitle: SKIP ep=${ep.id}, disliked")
                        continue
                    }

                    validEpisodeCounter++

                    // Check if audio is cached
                    val fileName = extractCacheFileName(ep.audioUrl)
                    if (fileName !in cachedNames) {
                        // v3.2.68-fix: 死锁修复——目标节目音频已被下载失败黑名单锁定时，
                        // 预缓存永远不会再下载它（findPreCacheTarget 跳过黑名单目标），
                        // 在此"等待预缓存"会形成互等死锁：巡逻等它下载好才继续，
                        // 预缓存又永远不下载它（precache.log 佐证：09-24-9 拉黑后
                        // 141 轮巡逻原地打转 9 小时+，后续节目 PCM 预生成整条队列停摆）。
                        // 与 PCM 失败窗口让位逻辑一致：跳过该节目，继续处理后续已缓存节目。
                        if (isPreCacheFailedNow(fileName)) {
                            writePreCacheLog("patrolSubtitle:  ${ep.id} 音频下载失败已拉黑（TTL内），跳过等待继续本轮（不阻塞后续节目PCM/分段）")
                            continue
                        }
                        // v3.2.68-fix: 非法URL同理——预缓存侧永远选不中它，等待只会死锁
                        if (!ep.audioUrl.startsWith("http")) {
                            writePreCacheLog("patrolSubtitle:  ${ep.id} 非法音频URL，跳过等待继续本轮（预缓存不下载此类目标）")
                            continue
                        }
                        withoutAudio++
                        // v3.1.2: 如果该未缓存节目在预缓存目标范围内，停止巡逻并触发预缓存，
                        // 避免跳过临近节目去处理更远的已缓存节目。
                        if (validEpisodeCounter <= targetCount) {
                            writePreCacheLog("patrolSubtitle:  ep=${ep.id} ( #$validEpisodeCounter <= target $targetCount) audio NOT cached, triggering pre-cache")
                            if (!isPrecaching) {
                                try { serviceScope.launch { triggerPreCache() } } catch (_: Exception) {}
                            }
                            // v3.2.50-fix: 触发预缓存后停止本轮扫描（原为 continue，v2.4.188"减少空轮次"）。
                            // 根因（用户报"09-17-9 下班路上被跳过、优先分段了第2天早间节目"）：
                            // 近节目缺音频/PCM 时继续向后扫，更远的已缓存节目先被分段，
                            // 分段顺序倒置。改为停止本轮，等近节目就绪后下轮从头按顺序处理，
                            // 保证分段顺序与播放计划/列表顺序一致。
                            writePreCacheLog("patrolSubtitle:  ${ep.id} 等待预缓存，停止本轮扫描（顺序优先，不跳过近节目）")
                            return@launch
                        }
                        // v3.2.31-fix: SKIP 明细降为 logcat（不写文件），巡逻完成仍有汇总计数
                        Log.d(TAG, "patrolSubtitle: SKIP ep=${ep.id}, audio NOT cached (beyond target range #$validEpisodeCounter > $targetCount)")
                        continue
                    }

                    // v2.4.188: Validate cached audio file integrity. Truncated or corrupted
                    // downloads (e.g. a 20MB file for a 2-hour programme) are seen as "cached"
                    // by the simple length>1024 check above, but they poison the PCM decoder
                    // and cause an endless loop of failed PCM generation. Detect these files
                    // and delete them so the pre-cache flow re-downloads a valid copy.
                    val audioFile = File(episodesDir, fileName)
                    val expectedDurationMs = getExpectedAudioDurationMs(ep)
                    if (!validateCachedAudioFile(audioFile, expectedDurationMs)) {
                        withoutAudio++
                        // v3.1.67: 记录PCM失败原因到专用日志
                        val actualDurationMs = try {
                            val extractor = android.media.MediaExtractor()
                            extractor.setDataSource(audioFile.absolutePath)
                            var dur = 0L
                            for (i in 0 until extractor.trackCount) {
                                val fmt = extractor.getTrackFormat(i)
                                if ((fmt.getString(android.media.MediaFormat.KEY_MIME) ?: "").startsWith("audio/") && fmt.containsKey(android.media.MediaFormat.KEY_DURATION)) {
                                    dur = fmt.getLong(android.media.MediaFormat.KEY_DURATION) / 1000
                                    break
                                }
                            }
                            extractor.release()
                            dur
                        } catch (_: Exception) { -1L }
                        writePcmFailureLog(
                            episodeId = ep.id,
                            episodeTitle = ep.title,
                            audioUrl = ep.audioUrl,
                            failureReason = "validateCachedAudioFile_failed",
                            extraInfo = "file=$fileName size=${audioFile.length()} expected=${expectedDurationMs}ms actual=${actualDurationMs}ms threshold=${(expectedDurationMs * 0.98).toLong()}ms"
                        )
                        writePreCacheLog("patrolSubtitle:  INVALID audio cache for ep=${ep.id}, file=$fileName, size=${audioFile.length()}, expected=${expectedDurationMs}ms, deleting and re-downloading")
                        writeServiceLog("notification", "DELETING invalid audio cache: ${audioFile.absolutePath}, size=${audioFile.length()}, expected=${expectedDurationMs}ms")
                        try { audioFile.delete() } catch (_: Exception) {}
                        cleanupPcmFilesForEpisode(ep.id)
                        if (!isPrecaching) {
                            try {
                                serviceScope.launch { triggerPreCache() }
                            } catch (_: Exception) {}
                        }
                        continue
                    }

                    withAudio++
                    writePreCacheLog("patrolSubtitle:  ep=${ep.id}, audio cached ($fileName), checking subtitles...")

                    // v3.1.2: noPreprocess/disliked checks moved earlier (before audio cache check)
                    // to ensure valid episode counting is accurate.

                    // v2.4.176: Pre-segment episodes that already have a full PCM file and no real segments yet.
                    if (settings.enablePreSegment && preprocessingEnabled) {
                        val fullPcmFile = java.io.File(pcmCacheDir, "${ep.id}_full.pcm")
                        if (fullPcmFile.exists() && fullPcmFile.length() > 1024 * 100) {
                            val existingSegs = dbHelper.getVoiceSegments(ep.id)
                            var hasRealSegs = existingSegs.any { !it.isSimulated }
                            // v3.2.3-fix: 检查分段结果是否异常（只有1个分段），异常则删除旧分段重新分段
                            val epDurationMin = ep.duration // 节目时长(分钟)
                            val hasBadSegments = hasRealSegs && epDurationMin >= 60 &&
                                    existingSegs.count { !it.isSimulated } <= 2 &&
                                    existingSegs.all { it.hasVoice } // 全部干货说明YAMNet可能失败
                            if (hasBadSegments) {
                                 writePreCacheLog("patrolSubtitle:  ${ep.id} 分段结果异常（仅${existingSegs.count { !it.isSimulated }}个干货段），删除旧分段重新分段")
                                 dbHelper.clearVoiceSegments(ep.id)
                                 dbHelper.deleteSegmentAnalysisInfo(ep.id)
                                 hasRealSegs = false
                             }
                            // v3.2.51-fix 的"旧引擎分段清除重做"逻辑已回滚（v3.2.52）。
                            // 用户纠正：09-16-9 并非被跳过分段——它已有 3.2.44 产出的完整分段。
                            // 误判根因：preSegmentAudio 三层无结果时回退 VAD+YAMNet，engineName="VAD+YAMNet"
                            // 不含"三层"关键词，被旧引擎检测误杀清除重做，重做窗口期节目单列表页
                            // 无分段可显示（只显示"已缓存"），被误认为跳过分段。
                            // 有真实分段即视为已处理，不再按引擎名清除。
                            if (!hasRealSegs) {
                                // v3.1.270-fix: 统一时长解析（URL时间范围优先，兼容秒/毫秒单位）
                                val durMs = resolveEpisodeDurationMs(ep)
                                writePreCacheLog("patrolSubtitle:  full PCM exists and no real segments, pre-segmenting ${ep.id}")
                                val segmented = com.radio.app.utils.SegmentGenerator.preSegmentAudio(
                                    this@RadioPlaybackService,
                                    ep.id,
                                    durMs,
                                    ep.audioUrl
                                )
                                if (segmented) {
                                    // v2.4.183: Refresh the in-memory segment list for the current
                                    // episode so segment-button navigation reads from memory instead
                                    // of competing with the DB writer.
                                    try {
                                        val freshSegments = dbHelper.getVoiceSegments(ep.id)
                                        synchronized(this@RadioPlaybackService) {
                                            if (currentEpisode?.id == ep.id) {
                                                currentEpisode?.voiceSegments = freshSegments
                                            }
                                        }
                                    } catch (_: Exception) {}
                                    LocalBroadcastManager.getInstance(this@RadioPlaybackService)
                                        .sendBroadcast(Intent(ACTION_SEGMENTS_UPDATED))
                                }
                                // 已预分段的节目数+1，继续扫描后续节目
                                processedCount++
                                if (processedCount >= settings.preloadCacheCount) {
                                    writePreCacheLog("patrolSubtitle:  reached batch limit ($processedCount), will continue next patrol")
                                    return@launch
                                }
                                continue
                            }
                        }
                    }

                    // 检查设置开关：两个开关都关闭时，不生成PCM
                    if (!preprocessingEnabled && !subtitlesEnabled) {
                        writePreCacheLog("patrolSubtitle:  both preprocessing and subtitles disabled, skipping PCM generation for ${ep.id}")
                        continue
                    }
                    // 检查节目是否已有PCM文件，没有则触发生成。
                    // v3.1.68: 修复巡逻逻辑：全量PCM已存在时不应重复生成。
                    // 之前只检查5分钟PCM，但v3.1.40已不再自动生成5分钟PCM，
                    // 导致全量PCM即使存在也被反复触发重新生成。
                    val pcmFull = java.io.File(pcmCacheDir, "${ep.id}_full.pcm")
                    val hasPcmFull = pcmFull.exists() && pcmFull.length() > 1024 * 100

                    if (hasPcmFull) {
                        withSubtitles++ // count as "already processed"
                    } else {
                        // Found a cached episode without PCM — trigger PCM generation.
                        writePreCacheLog("patrolSubtitle: ${com.radio.app.RadioApplication.appVersionTag()} found cached episode without PCM: ${ep.title} (${ep.id})")
                        startPreCachePcmGeneration(ep)
                        // v3.2.50-fix: 删除此处额外弹出的"预处理PCM"通知（原硬编码 notify(2001) 且从不 cancel）。
                        // 该通知与 startPreCachePcmGeneration 内部的进度通知（ID=2000）并存，
                        // 造成"连续出现多个预生成PCM通知"；且本轮扫描结束后 2001 常驻不清，
                        // 通知栏堆积最终把最早的播放通知挤出系统通知配额。
                        // startPreCachePcmGeneration 自身已在 0% 时显示进度通知并负责完成/失败时 cancel。
                        processedCount++
                        if (processedCount >= settings.preloadCacheCount) {
                            writePreCacheLog("patrolSubtitle:  reached batch limit ($processedCount), will continue next patrol")
                            return@launch
                        }
                        // v3.2.50-fix: 触发 PCM 生成后停止本轮扫描（原为 continue）。
                        // 根因（用户报 09-17-9 被跳过）：近节目 PCM 未就绪时继续向后扫，
                        // 更远的已就绪节目（如次日 09-18-1）先被分段，顺序倒置。
                        // 失败窗口内的节目除外——继续让位，避免永久失败节目卡死后续队列。
                        val pcmFailT = pcmGenFailTimestamps[ep.id]
                        val inFailWindow = pcmFailT != null &&
                            System.currentTimeMillis() - pcmFailT < PCM_FAIL_RETRY_WINDOW_MS
                        if (inFailWindow) {
                            writePreCacheLog("patrolSubtitle:  ${ep.id} PCM生成失败窗口内，本轮让位后续节目（窗口过期后优先重试）")
                            continue
                        }
                        writePreCacheLog("patrolSubtitle:  ${ep.id} PCM已排队，停止本轮扫描（顺序优先，等其就绪后按计划顺序分段）")
                        return@launch
                    }

                    // v2.4.123: When subtitles are disabled, skip subtitle-specific checks.
                    if (!subtitlesEnabled) {
                        continue
                    }

                    var isComplete = false
                    try {
                        isComplete = dbHelper.hasCompleteSubtitles(ep.id)
                    } catch (e: Exception) {
                        writePreCacheLog("patrolSubtitle:  hasCompleteSubtitles failed for ${ep.id}: ${e.message}, treating as incomplete")
                    }
                    if (isComplete) {
                        withSubtitles++
                        // v2.4.91: Auto-generate keyword-based segments after subtitles complete
                        try {
                            val existingSegs = dbHelper.getVoiceSegments(ep.id)
                            val hasRealSegs = existingSegs.any { !it.isSimulated }
                            if (!hasRealSegs) {
                                // v3.1.270-fix: 统一时长解析（URL时间范围优先，兼容秒/毫秒单位）
                                val durMs = resolveEpisodeDurationMs(ep)
                                writePreCacheLog("patrolSubtitle:  subtitles complete but no real segments, auto-segmenting ${ep.id}")
                                com.radio.app.utils.SegmentGenerator.postSegmentKeyword(this@RadioPlaybackService, ep.id, durMs)
                            }
                        } catch (e: Exception) {
                            writePreCacheLog("patrolSubtitle:  auto-segment failed for ${ep.id}: ${e.message}")
                        }
                        continue
                    }

                    // [v2.4.14] Check if there's a leftover _full.pcm (interrupted generation)
                    // If so, this episode needs resume — prioritize it
                    val fullPcmFile = java.io.File(pcmCacheDir, "${ep.id}_full.pcm")
                    if (fullPcmFile.exists() && fullPcmFile.length() > 1024 * 100) {
                        writePreCacheLog("patrolSubtitle:  found leftover full PCM for ${ep.id}, resuming subtitle generation")
                        startPreCacheSubtitleGeneration(ep)
                        return@launch
                    }

                    // Found a cached episode without subtitles — trigger subtitle generation
                    writePreCacheLog("patrolSubtitle:  found cached episode without subtitles: ${ep.title} (${ep.id}), triggering generation")
                    startPreCacheSubtitleGeneration(ep)
                    // v2.4.135: 如果预生成字幕已关闭，不显示字幕生成通知
                    if (!subtitlesEnabled) return@launch
                    // v2.4.80: Show notification when patrol finds episode to process
                    try {
                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                            if (nm.getNotificationChannel("subtitle_patrol_channel") == null) {
                                nm.createNotificationChannel(NotificationChannel("subtitle_patrol_channel", "预生成字幕", NotificationManager.IMPORTANCE_LOW))
                            }
                        }
                        // v2.4.148: Prefer DB-cached startTime/endTime/timeRange for subtitle patrol notification.
                        val subDateStr = when {
                            ep.startTime > 0 && ep.endTime > ep.startTime -> {
                                val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
                                fmt.format(java.util.Date(ep.startTime)) + "-" + fmt.format(java.util.Date(ep.endTime)).substringAfter(' ')
                            }
                            ep.broadcastAt.length >= 16 -> ep.broadcastAt.substring(0, 10) + " " + ep.broadcastAt.substring(11, 16)
                            ep.broadcastAt.length >= 10 -> ep.broadcastAt.substring(0, 10)
                            else -> {
                                val dateMatch = Regex("(\\d{4}-\\d{2}-\\d{2})").find(ep.id)
                                dateMatch?.value ?: "未知日期"
                            }
                        }
                        val notif = NotificationCompat.Builder(this@RadioPlaybackService, "subtitle_patrol_channel")
                            .setSmallIcon(android.R.drawable.ic_media_ff)
                            .setContentTitle("预生成字幕 [${ep.title ?: ep.id}]")
                            .setContentText("$subDateStr · 正在生成字幕...")
                            .setAutoCancel(true)
                            .build()
                        val notifManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                        notifManager.notify(2001, notif)
                    } catch (_: Exception) {}
                    return@launch  // Only generate one at a time; next patrol will pick up the next one
                }

                writePreCacheLog("patrolSubtitle:  patrol complete (scanned=$totalScanned, withAudio=$withAudio, withSubtitles=$withSubtitles, withoutAudio=$withoutAudio)")

                // v2.4.93: Only process episodes AFTER the current one.
                // Parse current episode's date for comparison.
                val currentDateStr = currentEp.broadcastAt?.take(10) ?: run {
                    // Fallback: parse from URL (e.g., sijiache_20240806_0700_0900.mp4)
                    val urlMatch = Regex("(\\d{4})(\\d{2})(\\d{2})").find(currentEp.audioUrl ?: "")
                    if (urlMatch != null) "${urlMatch.groupValues[1]}-${urlMatch.groupValues[2]}-${urlMatch.groupValues[3]}"
                    else ""
                }
                writePreCacheLog("patrolSubtitle:  current episode date=$currentDateStr, only processing episodes after this date")

                // v2.4.92: Fallback — scan episodes directory for cached files NOT in preCacheList.
                // v2.4.93: Restricted to only files dated >= current episode's date.
                val preCacheFileNames = mutableSetOf<String>()
                for (ep in preCacheList) {
                    if (ep.audioUrl.isNotBlank()) {
                        preCacheFileNames.add(extractCacheFileName(ep.audioUrl))
                    }
                }
                var orphanFound = false
                for (cachedName in cachedNames) {
                    if (cachedName in preCacheFileNames) continue
                    // v2.4.93: Parse date from filename, skip if before current episode's date
                    val fileDateMatch = Regex("(\\d{4})(\\d{2})(\\d{2})").find(cachedName)
                    val fileDateStr = if (fileDateMatch != null) {
                        "${fileDateMatch.groupValues[1]}-${fileDateMatch.groupValues[2]}-${fileDateMatch.groupValues[3]}"
                    } else ""
                    if (currentDateStr.isNotBlank() && fileDateStr.isNotBlank() && fileDateStr < currentDateStr) {
                        // v3.2.25-fix: 当前播放日期之前的缓存文件静默跳过，不再写日志。
                        // 根因（precache.log 佐证）：缓存目录含全部历史回放文件（sijiache_202504~0715 等），
                        // 每个 past 文件都打一行 ORPHAN SKIP，占日志 68%（2704/3963 行），日志爆炸。
                        // 预缓存/字幕巡逻本就不该扫描当前播放日期之前的节目，直接跳过即可。
                        continue
                    }
                    // Try to find episode in DB by audio filename
                    val dbEp = try { dbHelper.getEpisodeByAudioFileName(cachedName) } catch (_: Exception) { null }
                    val episodeId = dbEp?.id ?: cachedName.substringBeforeLast(".")
                    // Skip if already has complete subtitles
                    val isComplete = try { dbHelper.hasCompleteSubtitles(episodeId) } catch (_: Exception) { false }
                    if (isComplete) {
                        writePreCacheLog("patrolSubtitle:  ORPHAN SKIP $cachedName: subtitles already complete (id=$episodeId)")
                        continue
                    }
                    // Skip if noPreprocess or disliked
                    if (settings.isNoPreprocess(episodeId)) {
                        writePreCacheLog("patrolSubtitle:  ORPHAN SKIP $cachedName: noPreprocess (id=$episodeId)")
                        continue
                    }
                    if (settings.isDisliked(episodeId)) {
                        writePreCacheLog("patrolSubtitle:  ORPHAN SKIP $cachedName: disliked (id=$episodeId)")
                        continue
                    }
                    // Construct Episode and trigger subtitle generation
                    val stationId = dbEp?.stationId ?: cachedName.substringBefore("_")
                    val episodeTitle = dbEp?.title ?: cachedName.substringBeforeLast(".")
                    val audioUrl = dbEp?.audioUrl ?: "https://placeholder/$cachedName"
                    writePreCacheLog("patrolSubtitle:  ORPHAN FOUND: $cachedName (date=$fileDateStr) has no subtitles (id=$episodeId), triggering generation")
                    val orphanEp = Episode(
                        id = episodeId,
                        title = episodeTitle,
                        audioUrl = audioUrl,
                        stationId = stationId,
                        stationName = dbEp?.stationName ?: "",
                        duration = dbEp?.duration ?: 0,
                        broadcastAt = dbEp?.broadcastAt ?: ""
                    )
                    startPreCacheSubtitleGeneration(orphanEp)
                    orphanFound = true
                    break  // Only generate one at a time
                }
                if (orphanFound) return@launch

                writePreCacheLog("patrolSubtitle:  no future orphaned files found, all done")

                // v2.4.82: If there are episodes without audio, trigger pre-cache download
                if (withoutAudio > 0 && !isPrecaching) {
                    writePreCacheLog("patrolSubtitle:  found $withoutAudio episodes without audio, triggering pre-cache download")
                    try {
                        serviceScope.launch { triggerPreCache() }
                    } catch (_: Exception) {}
                }
                // v2.4.135: 如果预生成字幕已关闭，不显示"预生成字幕"总结通知
                if (!subtitlesEnabled) return@launch
                // v2.4.92: Clear notification text — explain what was done and what will happen next
                try {
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                        if (nm.getNotificationChannel("subtitle_patrol_channel") == null) {
                            nm.createNotificationChannel(NotificationChannel("subtitle_patrol_channel", "预生成字幕", NotificationManager.IMPORTANCE_LOW))
                        }
                    }
                    val notifText = when {
                        withoutAudio > 0 && withSubtitles > 0 ->
                            "字幕已完成${withSubtitles}集，剩余${withoutAudio}集将自动下载音频并生成字幕"
                        withoutAudio > 0 && withSubtitles == 0 ->
                            "${withoutAudio}集待下载音频后自动生成字幕"
                        withoutAudio == 0 && withSubtitles > 0 ->
                            "字幕已全部完成（${withSubtitles}集）"
                        else -> "暂无待处理节目"
                    }
                    val notif = NotificationCompat.Builder(this@RadioPlaybackService, "subtitle_patrol_channel")
                        .setSmallIcon(android.R.drawable.ic_media_ff)
                        .setContentTitle("预生成字幕")
                        .setContentText(notifText)
                        .setAutoCancel(true)
                        .build()
                    val notifManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                    notifManager.notify(2002, notif)
                } catch (_: Exception) {}
            } catch (e: Exception) {
                writePreCacheLog("patrolSubtitle:  patrol failed: ${e.message}")
            }
        }
    }

    /**
     * v2.0.72 Issue 6 Fix: PCM Patrol - scan cached audio files and auto-generate
     * missing/invalid PCM files. This addresses cases where episodes were cached
     * (downloaded) but PCM preparation failed (e.g., bug PCM1 in v2.0.67-71 produced
     * 0-byte PCM files). Runs on episode change and service start.
     */
    private fun patrolAndRepairPcmFiles() {
        val appSettings = AppSettings.getInstance(this)
        if (!appSettings.enablePreprocessing) {
            writePreCacheLog("patrolPcm: preprocessing disabled, skipping patrol")
            return
        }
        CoroutineScope(Dispatchers.IO).launch {
            try {
                // [v2.1.0] Use centralized cache dirs from RadioApplication
                val episodesDir = com.radio.app.RadioApplication.getEpisodesCacheDir(this@RadioPlaybackService)
                val pcmCacheDir = com.radio.app.RadioApplication.getPcmCacheDir(this@RadioPlaybackService)
                if (!episodesDir.exists() || !pcmCacheDir.exists()) {
                    writePreCacheLog("patrolPcm: directories missing (episodes=${episodesDir.exists()}, pcm=${pcmCacheDir.exists()})")
                    return@launch
                }

                // Use preCacheList + current episode to find episodes with cached audio but missing PCM
                val episodesToCheck = mutableListOf<Episode>()
                currentEpisode?.let { episodesToCheck.add(it) }
                episodesToCheck.addAll(loadPreCacheList())

                val minValidPcmBytes = 1024 * 500  // At least 500KB (about 15s @16kHz mono)
                var repaired = 0
                var alreadyOk = 0
                var skipped = 0

                // Deduplicate by ID
                val checkedIds = mutableSetOf<String>()
                for (ep in episodesToCheck) {
                    if (ep.id.isNullOrBlank() || ep.id in checkedIds) continue
                    checkedIds.add(ep.id)
                    try {
                        val fileName = extractCacheFileName(ep.audioUrl)
                        val audioFile = File(episodesDir, fileName)
                        if (!audioFile.exists() || audioFile.length() <= 1024 * 100) {
                            skipped++
                            continue
                        }

                        val pcmFile = File(pcmCacheDir, "${ep.id}_full.pcm")
                        val infoFile = File(pcmCacheDir, "${ep.id}_full.info")

                        val pcmValid = pcmFile.exists() && pcmFile.length() > minValidPcmBytes
                        val infoValid = infoFile.exists() && infoFile.readText().contains("version=3")

                        if (pcmValid && infoValid) {
                            alreadyOk++
                            continue
                        }

                        // Delete invalid files
                        if (pcmFile.exists() && pcmFile.length() <= minValidPcmBytes) {
                            writePreCacheLog("patrolPcm: deleting invalid PCM: ${pcmFile.name} (${pcmFile.length()} bytes)")
                            pcmFile.delete()
                        }
                        if (infoFile.exists() && !infoFile.readText().contains("version=3")) {
                            infoFile.delete()
                        }

                        // Regenerate PCM
                        writePreCacheLog("patrolPcm: REPAIRING PCM for episode=${ep.id}, audio=${audioFile.name} (${audioFile.length()/1024/1024}MB)")
                        // Get actual audio duration
                        val audioDuration = try {
                            val de = MediaExtractor()
                            de.setDataSource(audioFile.absolutePath)
                            var dur = 0L
                            for (i in 0 until de.trackCount) {
                                val fmt = de.getTrackFormat(i)
                                if (fmt.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                                    dur = fmt.getLong(MediaFormat.KEY_DURATION)
                                    break
                                }
                            }
                            de.release()
                            dur
                        } catch (e: Exception) { 0L }
                        decodeToPcmForPreCache(audioFile, pcmFile, audioDuration)
                        if (pcmFile.exists() && pcmFile.length() > minValidPcmBytes) {
                            repaired++
                            writePreCacheLog("patrolPcm: successfully repaired PCM for ${ep.id} (${pcmFile.length()/1024}KB)")
                        } else {
                            writePreCacheLog("patrolPcm: FAILED to repair PCM for ${ep.id}")
                        }
                    } catch (e: Exception) {
                        writePreCacheLog("patrolPcm: error processing ${ep.id}: ${e.message}")
                    }
                }
                writePreCacheLog("patrolPcm: complete - $repaired repaired, $alreadyOk OK, $skipped skipped (no cached audio), total checked=${checkedIds.size}")
            } catch (e: Exception) {
                writePreCacheLog("patrolPcm: patrol failed: ${e.message}")
            }
        }
    }

    /**
     * v2.1.1: Continuous resampling with cross-chunk phase preservation.
     * Solves the "low-pitched and slow" audio bug by:
     * 1. Maintaining resample phase across MediaCodec chunk boundaries (no periodic clicks)
     * 2. Using fractional position accumulation (no floor-truncation timing drift)
     * 3. Carrying last sample from previous chunk for boundary interpolation
     *
     * Returns: Triple(outputBytes, newPhase, lastSample)
     */
    private fun resampleChunkContinuous(
        input: ShortArray, inSampleRate: Int, inChannels: Int,
        outSampleRate: Int, outChannels: Int,
        prevPhase: Double, prevLastSample: Short
    ): Triple<ByteArray, Double, Short> {
        // No resampling needed
        if (inSampleRate == outSampleRate && inChannels == outChannels) {
            val bytes = ByteArray(input.size * 2)
            java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(input)
            return Triple(bytes, 0.0, if (input.isNotEmpty()) input[input.size - 1] else prevLastSample)
        }

        val ratio = inSampleRate.toDouble() / outSampleRate
        val inputFrames = input.size / inChannels

        // Step 1: Downmix to mono (average all channels per frame)
        val monoInput: ShortArray = if (inChannels > 1) {
            val arr = ShortArray(inputFrames)
            for (i in 0 until inputFrames) {
                var sum = 0
                for (c in 0 until inChannels) {
                    sum += input[i * inChannels + c].toInt()
                }
                arr[i] = (sum / inChannels).toShort()
            }
            arr
        } else {
            input
        }

        if (monoInput.size < 1) {
            return Triple(ByteArray(0), prevPhase, prevLastSample)
        }

        // Step 2: Continuous linear interpolation with phase carry-over
        // prevPhase is the fractional position within the PREVIOUS chunk's last frame.
        // We prepend prevLastSample to the input to allow interpolation at chunk start.
        val extendedInput = ShortArray(monoInput.size + 1)
        extendedInput[0] = prevLastSample
        System.arraycopy(monoInput, 0, extendedInput, 1, monoInput.size)

        // Calculate how many output samples we can produce
        // Available input range: [0, extendedInput.size - 1] for interpolation
        val availableInputRange = extendedInput.size - 1  // need srcIdx+1 < size
        // Start from prevPhase (carried from previous chunk)
        var currentPhase = prevPhase
        val outputSamples = ArrayList<Short>(512)

        while (currentPhase < availableInputRange) {
            val srcIdx = currentPhase.toInt()
            val frac = currentPhase - srcIdx
            if (srcIdx + 1 < extendedInput.size) {
                val sample = (extendedInput[srcIdx] * (1.0 - frac) + extendedInput[srcIdx + 1] * frac).toInt().toShort()
                outputSamples.add(sample)
            }
            currentPhase += ratio
        }

        // Carry over the phase (subtract consumed input range)
        val newPhase = currentPhase - availableInputRange
        val newLastSample = monoInput[monoInput.size - 1]

        // Step 3: Output is always mono (outChannels=1), no channel duplication needed
        val outShorts = outputSamples.toShortArray()
        val outBytes = ByteArray(outShorts.size * 2)
        java.nio.ByteBuffer.wrap(outBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(outShorts)
        return Triple(outBytes, newPhase, newLastSample)
    }

    /**
     * v2.1.0: Generate WAV file from PCM raw data.
     * WAV header: 44 bytes RIFF header + PCM data.
     */
    private fun generateWavFromPcm(pcmFile: File, sampleRate: Int, channels: Int) {
        try {
            val wavFile = File(pcmFile.parentFile, pcmFile.nameWithoutExtension + ".wav")
            val pcmData = pcmFile.readBytes()
            if (pcmData.isEmpty()) {
                writePreCacheLog("generateWavFromPcm: PCM empty, skipping WAV generation")
                return
            }
            val dataLen = pcmData.size
            val wavHeader = java.io.ByteArrayOutputStream(44)
            val bb = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            bb.put("RIFF".toByteArray())                         // ChunkID
            bb.putInt(36 + dataLen)                              // ChunkSize
            bb.put("WAVE".toByteArray())                         // Format
            bb.put("fmt ".toByteArray())                         // Subchunk1ID
            bb.putInt(16)                                       // Subchunk1Size (PCM)
            bb.putShort(1)                                      // AudioFormat (PCM=1)
            bb.putShort(channels.toShort())                     // NumChannels
            bb.putInt(sampleRate)                                // SampleRate
            bb.putInt(sampleRate * channels * 2)                 // ByteRate
            bb.putShort((channels * 2).toShort())               // BlockAlign
            bb.putShort(16)                                     // BitsPerSample
            bb.put("data".toByteArray())                        // Subchunk2ID
            bb.putInt(dataLen)                                  // Subchunk2Size
            wavFile.outputStream().use { out ->
                out.write(bb.array())
                out.write(pcmData)
            }
            writePreCacheLog("generateWavFromPcm: created ${wavFile.name} (${wavFile.length()} bytes, ${sampleRate}Hz, ${channels}ch)")
        } catch (e: Exception) {
            writePreCacheLog("generateWavFromPcm: error: ${e.message}")
        }
    }

    /**
     * 为预缓存解码音频到PCM (16kHz mono 16bit)
     * 使用简单的线性插值重采样，不使用leftover机制，避免chunk边界处理误差导致"低沉缓慢"问题
     */
    private fun decodeToPcmForPreCache(audioFile: File, pcmFile: File, durationUs: Long) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var fos: FileOutputStream? = null
        try {
            extractor.setDataSource(audioFile.absolutePath)
            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                if (format.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    audioTrackIndex = i; audioFormat = format; break
                }
            }
            if (audioTrackIndex < 0 || audioFormat == null) {
                writePreCacheLog("decodeToPcmForPreCache: no audio track found")
                return
            }

            extractor.selectTrack(audioTrackIndex)
            val mime = audioFormat.getString(MediaFormat.KEY_MIME)!!
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(audioFormat, null, null, 0)
            codec.start()

            val sampleRate = audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channelCount = audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            // [v2.0.97] Force 16kHz mono output to match SubtitleGeneratorService.decodeToPcm.
            val outSampleRate = 16000
            val outChannels = 1
            // [v2.1.1] Mutable: will be updated on INFO_OUTPUT_FORMAT_CHANGED
            var actualInSampleRate = sampleRate
            var actualInChannels = channelCount
            writePreCacheLog("decodeToPcmForPreCache:  sampleRate=$sampleRate→${outSampleRate}, channels=$channelCount→${outChannels} (resampling to 16kHz mono)")

            // [v2.0.70] Issue 6 Fix: Seek to 15-min offset to match subtitle service's expected range (15-20 min).
            // Previously decoded from 0 min, but subtitle service adds 15-min offset to timestamps,
            // causing mismatch between audio content and displayed timestamps.
            val seekTargetUs = 15L * 60 * 1000 * 1000  // 15 minutes in microseconds
            val didSeek = if (durationUs <= 0 || durationUs > seekTargetUs) {
                // [v2.0.72] PCM2 Fix: Seek when duration unknown OR longer than 15min.
                // Previously didn't seek when durationUs=0 (unknown), causing 0-5min decode instead of 15-20min.
                extractor.seekTo(seekTargetUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                writePreCacheLog("decodeToPcmForPreCache:  seeked to 15min offset, duration=${durationUs / 1000000}s")
                true
            } else {
                writePreCacheLog("decodeToPcmForPreCache:  audio shorter than 15min (${durationUs/1000000}s), decoding from start")
                false
            }

            fos = FileOutputStream(pcmFile)
            val bufferInfo = MediaCodec.BufferInfo()

            var inputDone = false
            var outputDone = false
            var decodedBytes = 0L
            var resampledBytes = 0L
            val maxPcmBytes = 5L * 60 * outSampleRate * outChannels * 2  // 5min at actual rate
            val decodeStartTime = System.currentTimeMillis()
            val maxDecodeTimeMs = 5 * 60 * 1000L

            // [v2.1.1] Global continuous resampler state - maintains phase across chunks
            // Previous per-chunk resampling caused periodic clicks (~43Hz buzz) and
            // floor-truncation timing errors, making audio sound "low-pitched and slow".
            var resamplePhase = 0.0  // accumulated output position in input-sample units
            var lastSample: Short = 0  // last sample from previous chunk for interpolation

            // [v2.0.70] Track the seek offset for stopping at 20 min
            val stopAtUs = seekTargetUs + 5L * 60 * 1000 * 1000  // 20 min

            while (!outputDone) {
                val now = System.currentTimeMillis()
                if (resampledBytes >= maxPcmBytes) { outputDone = true; break }
                if (now - decodeStartTime > maxDecodeTimeMs) { outputDone = true; break }

                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10000)
                    if (inIdx >= 0) {
                        val buffer = codec.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(buffer, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val currentSampleTime = extractor.sampleTime
                            if (currentSampleTime >= stopAtUs) {
                                // [v2.0.72] PCM2 Fix: Use stopAtUs (absolute 20min) as primary stop condition.
                                // Previously also checked `sampleTime >= durationUs` which was buggy when
                                // durationUs was capped at 5min but we seeked to 15min (900M >= 300M = true immediately).
                                codec.queueInputBuffer(inIdx, 0, sampleSize, currentSampleTime, 0)
                                extractor.advance()
                                val eosIdx = codec.dequeueInputBuffer(10000)
                                if (eosIdx >= 0) {
                                    codec.queueInputBuffer(eosIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                }
                                inputDone = true
                                writePreCacheLog("decodeToPcmForPreCache:  reached stop time at ${currentSampleTime / 1000000}s (stopAt=${stopAtUs / 1000000}s)")
                            } else if (durationUs > 0 && currentSampleTime >= durationUs) {
                                // End of actual audio (for short files or when not seeked)
                                codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                                writePreCacheLog("decodeToPcmForPreCache:  reached end of audio at ${currentSampleTime / 1000000}s (duration=${durationUs / 1000000}s)")
                            } else {
                                codec.queueInputBuffer(inIdx, 0, sampleSize, currentSampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, 5000)
                when {
                    outIdx >= 0 -> {
                        val buffer = codec.getOutputBuffer(outIdx)!!
                        if (bufferInfo.size > 0 && (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            val pcmBytes = ByteArray(bufferInfo.size)
                            buffer.position(bufferInfo.offset)
                            buffer.get(pcmBytes)
                            decodedBytes += pcmBytes.size

                            // Convert chunk to shorts
                            val chunkShorts = ShortArray(pcmBytes.size / 2)
                            java.nio.ByteBuffer.wrap(pcmBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(chunkShorts)

                            // [v2.1.1] Global continuous resampling with leftover state
                            // This prevents periodic clicks at chunk boundaries and timing drift
                            val resampled = resampleChunkContinuous(
                                chunkShorts, actualInSampleRate, actualInChannels,
                                outSampleRate, outChannels, resamplePhase, lastSample
                            )
                            resamplePhase = resampled.second  // save phase for next chunk
                            lastSample = resampled.third      // save last sample for next chunk
                            val outBytes = resampled.first
                            fos.write(outBytes)
                            resampledBytes += outBytes.size
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            outputDone = true
                        }
                    }
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {}
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        // [v2.1.1] Re-read actual output format from codec
                        val newFormat = codec.outputFormat
                        try {
                            actualInSampleRate = newFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            actualInChannels = newFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            writePreCacheLog("decodeToPcmForPreCache:  FORMAT_CHANGED: sampleRate=$actualInSampleRate, channels=$actualInChannels")
                        } catch (e: Exception) {
                            writePreCacheLog("decodeToPcmForPreCache:  FORMAT_CHANGED but failed to read format: ${e.message}")
                        }
                    }
                    else -> {}
                }
            }

            writePreCacheLog("decodeToPcmForPreCache: decoded $decodedBytes raw bytes, resampled to $resampledBytes bytes")
            writePreCacheLog("decodeToPcmForPreCache: PCM file size=${pcmFile.length()} bytes, expected duration=${pcmFile.length() / (outSampleRate * 2 * outChannels)}s")

            // After decode loop, write sample rate info
            // [v3.1.69] PCM is now always 16kHz mono (outSampleRate=16000, outChannels=1).
            // No need to generate a separate _16k file - the main file IS the 16kHz file.
            val infoFile = File(pcmFile.parentFile, pcmFile.nameWithoutExtension + ".info")
            infoFile.writeText("sampleRate=$outSampleRate\nchannels=$outChannels\nversion=3")
            writePreCacheLog("decodeToPcmForPreCache: wrote info file: $infoFile (sampleRate=$outSampleRate, channels=$outChannels)")

            // [v2.1.2] WAV generation removed per user request. PCM file is sufficient.
            // generateWavFromPcm(pcmFile, outSampleRate, outChannels)

            // [v3.1.69] Removed: duplicate _16k.pcm generation (lines 1833-1871).
            // Previously this code created a second PCM file with _16k suffix by re-reading
            // and re-resampling the already-16kHz PCM. This was redundant (v2.0.97
            // already forces 16kHz output) and the resample used wrong source rate (44100
            // instead of 16000), producing a corrupt 6MB file alongside the correct 9MB file.
        } catch (e: Exception) {
            writePreCacheLog("decodeToPcmForPreCache: error: ${e.message}")
            throw e
        } finally {
            try { codec?.stop(); codec?.release() } catch (_: Exception) {}
            try { fos?.close() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    /**
     * 简单线性插值重采样函数（无leftover机制）
     * 输入: 任意采样率/声道的PCM shorts
     * 输出: 目标采样率/声道的PCM字节数组
     *
     * 不使用leftover跨chunk拼接，避免v2.0.0的leftover计算误差导致的"低沉缓慢"问题。
     * chunk边界处的微小不连续对语音内容几乎不可感知。
     */
    private fun resampleChunkForPreCache(input: ShortArray, inSampleRate: Int, inChannels: Int,
                                         outSampleRate: Int, outChannels: Int): Pair<ByteArray, ShortArray?> {
        // 采样率和声道都匹配时，直接转换为字节数组
        if (inSampleRate == outSampleRate && inChannels == outChannels) {
            val bytes = ByteArray(input.size * 2)
            java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(input)
            return Pair(bytes, null)
        }

        val ratio = inSampleRate.toDouble() / outSampleRate
        val inputFrames = input.size / inChannels

        // Step 1: 转换为单声道（多声道时取平均值，避免只取一个声道导致相位抵消/音量减半）
        val monoInput: ShortArray = if (inChannels > 1) {
            val arr = ShortArray(inputFrames)
            for (i in 0 until inputFrames) {
                var sum = 0
                for (c in 0 until inChannels) {
                    sum += input[i * inChannels + c].toInt()
                }
                arr[i] = (sum / inChannels).toShort()
            }
            arr
        } else {
            input
        }

        // Step 2: 线性插值重采样到目标采样率
        // 需要至少2个输入样本才能做插值
        if (monoInput.size < 2) {
            return Pair(ByteArray(0), null)
        }

        val outFrames = (inputFrames / ratio).toInt()
        if (outFrames <= 0) {
            return Pair(ByteArray(0), null)
        }

        val monoOut = ShortArray(outFrames)
        for (i in 0 until outFrames) {
            val srcPos = i * ratio
            val srcIdx = srcPos.toInt()
            val frac = srcPos - srcIdx
            if (srcIdx + 1 >= monoInput.size) {
                // 超出范围则使用最后一个样本
                monoOut[i] = monoInput[monoInput.size - 1]
            } else {
                monoOut[i] = ((monoInput[srcIdx] * (1.0 - frac) +
                        monoInput[srcIdx + 1] * frac).toInt()).toShort()
            }
        }

        // Step 3: 如果输出是多声道，复制到所有声道
        val finalShorts: ShortArray = if (outChannels > 1) {
            val arr = ShortArray(outFrames * outChannels)
            for (i in 0 until outFrames) {
                for (c in 0 until outChannels) {
                    arr[i * outChannels + c] = monoOut[i]
                }
            }
            arr
        } else {
            monoOut
        }

        val outBytes = ByteArray(finalShorts.size * 2)
        java.nio.ByteBuffer.wrap(outBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(finalShorts)
        return Pair(outBytes, null)  // 不使用leftover
    }

    private fun applySavedPosition() {
        if (!savePlaybackPosition && pendingStartPosition < 0) return
        val ep = currentEpisode ?: return
        val savedPos = if (pendingStartPosition >= 0) {
            val pos = pendingStartPosition
            pendingStartPosition = -1L
            pos
        } else {
            val episodeKey = ep.id ?: ""
            if (episodeKey.isBlank()) -1L else getSharedPreferences("playback_positions", MODE_PRIVATE).getLong(episodeKey, -1L)
        }
        if (savedPos > 0 && !isLive) {
            // v3.2.124: 虚拟节目回退源档流式时，进度按虚拟条目 0 起记账，seek 时补上源档内偏移。
            val seekPos = if (virtualStreamOffsetMs > 0) savedPos + virtualStreamOffsetMs else savedPos
            isSeekingToPosition = true
            lastPositionRestoreTime = System.currentTimeMillis()
            runOnPlayerThread { player?.playWhenReady = false }  // Keep paused until seek completes
            // v3.2.83: 恢复位置的 seek 同样在 Player 线程执行，并带代际超时保护。
            val restoreGen = ++seekGeneration
            scheduleSeekTimeout(restoreGen)
            playerSeekTo(seekPos) { ok ->
                if (ok) lastSeekAtMs = System.currentTimeMillis()
            }
            Log.d(TAG, "Restored position: ${seekPos}ms (virtualOffset=$virtualStreamOffsetMs), waiting for seek completion before play, will not save position for 5s")
            // v2.4.37: 5 秒宽限期，避免恢复位置期间被周期保存覆盖。
            positionSaveHandler?.postDelayed({
                if (restoreGen == seekGeneration) {
                    isSeekingToPosition = false
                    cancelSeekTimeout()
                }
                Log.d(TAG, "Position restore grace period ended, position saving enabled")
            }, 5000)
        }
    }

    // v3.2.75-fix: saveCurrentPosition 同值去重状态（防连发洪水，见 saveCurrentPosition 内注释）
    private var lastSavedEpisodeKey: String = ""
    private var lastSavedPos: Long = -1L
    private var lastSavedTimeMs: Long = 0L

    // v3.2.75-fix: 保存链只允许存在一条的幂等标志（见 startPositionSaver 注释）
    private var positionSaverStarted = false

    private fun startPositionSaver() {
        // v3.2.75-fix: 幂等启动——本函数此前在 onCreate 和每次 seek 完成
        // (onPositionDiscontinuity) 时都被调用，每次都新建 Runnable 并 post 入队，
        // 旧链永远不取消 → 链条持续累积（实测 42 条：每 5 秒连发 42 次
        // saveCurrentPosition，间隔 1-3ms）。42 连发造成主线程 Handler 洪水 +
        // SharedPreferences.apply() 向 QueuedWork 突发塞 42 个写盘任务，
        // Activity pause/stop 时 QueuedWork.waitToFinish 阻塞主线程等待全部落盘
        // → 播放期间多次"应用无响应"。修复：首次启动后直接返回，不再重复排链。
        if (positionSaverStarted) return
        positionSaverStarted = true
        positionSaveRunnable = Runnable {
            // [v2.4.6] Save position when prepared (not just when playing).
            // Previously only saved when isPlaying==true, which meant if the user
            // paused and the app crashed, the position was lost.
            if (savePlaybackPosition && !isLive && prepared) {
                saveCurrentPosition()
            }
            positionSaveHandler?.postDelayed(positionSaveRunnable!!, POSITION_SAVE_INTERVAL)
        }
        positionSaveRunnable?.let { positionSaveHandler?.post(it) }
    }

    private fun saveCurrentPosition() {
        val perfT0 = SystemClock.elapsedRealtime()
        try {
        if (isSeekingToPosition || pendingStartPosition >= 0) {
            // v2.4.37: Log why save is blocked for debugging
            writeServiceLog("playback", " saveCurrentPosition: BLOCKED (isSeekingToPosition=$isSeekingToPosition, pendingStartPosition=$pendingStartPosition)")
            return
        }
        // v2.4.108: Block saves during episode switching to prevent old position being
        // saved under new episode's ID. episodeSwitching is set in playEpisode() and
        // cleared in STATE_READY. If the player hasn't reached STATE_READY for the new
        // episode yet, the position is still from the old episode.
        if (episodeSwitching) {
            writeServiceLog("playback", " saveCurrentPosition: BLOCKED (episodeSwitching=true)")
            return
        }
        // v2.4.36: Reduced from 30000ms to 5000ms - 30s block was too long, causing
        // positions to not be saved for 30 seconds after starting playback.
        // v2.4.114: Increased from 5000ms to 10000ms. Logs show stale positions being
        // saved 8.9 seconds after episode switch (5s window expired at 5s, stale save
        // happened at 8.9s). 10s window covers the full stale position period.
        // v2.4.137: Extend to 15000ms to match getCurrentPosition switch window and block
        // the stale positions seen at 10-12s after rapid episode switches.
        if (System.currentTimeMillis() - lastPositionRestoreTime < 15000) {
            writeServiceLog("playback", " saveCurrentPosition: BLOCKED (within 15s of restore)")
            return
        }
        val ep = currentEpisode ?: return
        // v3.2.93: 延播 5 分钟期间不写入该节目的播放进度（历史照常记录），
        // 否则周期保存会把 5:00 写回 playback_positions，导致下次从 5 分钟处续播。
        if (!delayPlayEpisodeId.isNullOrBlank() && ep.id == delayPlayEpisodeId) {
            writeServiceLog("playback", " saveCurrentPosition: SKIP (delay-play episode ${ep.id})")
            return
        }
        var pos = getCurrentPosition()  // [v2.0.62] Use authoritative position
        // v3.2.124: 虚拟节目回退源档流式时，播放器位置含源档内偏移；落库必须换算回虚拟条目自身的 0 起进度。
        if (virtualStreamOffsetMs > 0) pos = (pos - virtualStreamOffsetMs).coerceAtLeast(0L)
        // v2.4.36: Allow saving even at pos=0 - previously pos<=0 was skipped, but
        // this meant if user started playing from beginning, position was never saved.
        if (pos < 0) return
        // v2.4.116: Reject saves where the position is far from the episode's start position.
        // v2.4.114 compared pos with authoritativePosition, but these were the SAME variable
        // (getCurrentPosition returns authoritativePosition), so delta was always 0.
        // v2.4.116 compares pos with episodeStartPos (a separate fixed reference point).
        // If pos is more than 120s ahead of episodeStartPos, it's likely stale.
        val expectedStart = episodeStartPos
        if (expectedStart > 0 && pos > 0) {
            val delta = pos - expectedStart
            // v2.4.121: Removed forward delta check (was delta > 120000).
            // The 120s threshold was rejecting NORMAL playback progress after 2 minutes!
            // Log showed 1068 REJECTED entries with delta 21-31 minutes — all valid positions
            // from normal playback. This caused progress to NEVER be saved.
            // Now only check if position went backward by more than 5s (impossible in normal
            // playback, indicates stale position from a different episode).
            if (delta < -5000) {
                writeServiceLog("playback", " saveCurrentPosition: REJECTED (pos=$pos vs episodeStartPos=$expectedStart, delta=${delta}ms, position went backward, likely stale)")
                return
            }
            // v2.4.130: Re-introduce forward delta check with TIME-BASED filtering.
            // The old 120s fixed threshold rejected valid positions after 2 min of playback.
            // New approach: only reject if delta is impossibly large for the elapsed time.
            // E.g., if episode started 12 seconds ago at pos=441691, but pos=4196935
            // (delta=3755244ms = 62 min), it's impossible to play 62 min in 12 seconds.
            // Formula: max reasonable delta = elapsed_time + 10s buffer
            val elapsedMs = System.currentTimeMillis() - episodeStartTimeMs
            val maxReasonableDelta = elapsedMs + 10000
            if (delta > maxReasonableDelta && episodeStartTimeMs > 0) {
                writeServiceLog("playback", " saveCurrentPosition: REJECTED (pos=$pos vs episodeStartPos=$expectedStart, delta=${delta}ms > maxReasonable=${maxReasonableDelta}ms, elapsed=${elapsedMs}ms, likely leaked position)")
                return
            }
        }
        // v2.4.63: Use episode ID as the primary key (unique per episode).
        // Previously used stationId::title which is shared across different dates of the
        // same program, causing position to be overwritten when switching between dates.
        val episodeKey = ep.id ?: ""
        if (episodeKey.isBlank()) return
        // v3.2.75-fix: 同节目同位置 2 秒内去重——即使其他调用源出现连发（实测曾每 5 秒
        // 42 连发），也不重复 apply()/写日志，双保险压掉 QueuedWork 突发与日志洪水
        val nowMs = System.currentTimeMillis()
        if (episodeKey == lastSavedEpisodeKey && pos == lastSavedPos && nowMs - lastSavedTimeMs < 2000) {
            return
        }
        lastSavedEpisodeKey = episodeKey
        lastSavedPos = pos
        lastSavedTimeMs = nowMs
        // v2.4.182: Use apply() (asynchronous) instead of commit() to avoid blocking the main
        // thread with synchronous disk I/O during periodic position saves.
        getSharedPreferences("playback_positions", MODE_PRIVATE)
            .edit().putLong(episodeKey, pos).apply()
        writeServiceLog("playback", " saveCurrentPosition: SAVED pos=$pos for episodeId=$episodeKey")
        } finally { logPerfIfSlow("saveCurrentPosition", perfT0, 20L) }
    }

    // v2.4.86: Clear saved position from BOTH SharedPreferences AND database when episode completes.
    // Previously only cleared SharedPreferences, leaving stale DB/Activity cache progress which
    // caused "cannot replay" issue when PlayerActivity restored from cache and skipped to near-end.
    private fun clearSavedPosition() {
        val ep = currentEpisode ?: return
        val episodeKey = ep.id ?: ""
        if (episodeKey.isBlank()) return
        // 1. Clear service-side SharedPreferences
        getSharedPreferences("playback_positions", MODE_PRIVATE)
            .edit().remove(episodeKey).apply()
        // 2. Clear SQLite database progress
        try {
            val dbHelper = com.radio.app.database.RadioDatabaseHelper.getInstance(this)
            dbHelper.deletePlayProgress(episodeKey)
        } catch (e: Exception) {
            writeServiceLog("playback", " clearSavedPosition: DB delete failed: ${e.message}")
        }
        // 3. Clear Activity's player_position_cache so replay doesn't jump to stale near-end position
        try {
            getSharedPreferences("player_position_cache", MODE_PRIVATE)
                .edit().remove("cached_position").remove("cached_episode_id").apply()
        } catch (_: Exception) {}
        writeServiceLog("playback", " clearSavedPosition: cleared all progress for episode=$episodeKey")
    }

    private fun saveLastEpisode(episode: Episode) {
        val prefs = getSharedPreferences("last_episode", MODE_PRIVATE)
        prefs.edit().apply {
            putString("episode_id", episode.id)
            putString("title", episode.title)
            putString("audio_url", episode.audioUrl)
            putString("station_name", episode.stationName)
            putString("station_id", episode.stationId)
            putLong("duration", episode.duration)
            putString("broadcast_at", episode.broadcastAt)
            putString("program_name", episode.programName)
            putLong("saved_at", System.currentTimeMillis())
        }.apply()
    }

    fun getSavedPosition(episode: Episode?): Long {
        val ep = episode ?: return -1L
        // v2.4.63: Use episode ID as key (unique per episode, not shared across dates)
        val episodeKey = ep.id ?: ""
        if (episodeKey.isBlank()) return -1L
        return getSharedPreferences("playback_positions", MODE_PRIVATE).getLong(episodeKey, -1L)
    }

    /**
     * v2.4.63: Force save current position immediately (bypasses the 5s restore guard).
     * Called when user manually pauses playback.
     */
    fun forceSaveCurrentPosition() {
        val ep = currentEpisode ?: return
        // v3.2.93: 延播节目进度不落盘（历史保留）
        if (!delayPlayEpisodeId.isNullOrBlank() && ep.id == delayPlayEpisodeId) {
            writeServiceLog("playback", " forceSaveCurrentPosition: SKIP (delay-play episode ${ep.id})")
            return
        }
        val pos = getCurrentPosition()
        if (pos < 0) return
        // v2.4.133: Add forward delta check (same as saveCurrentPosition).
        // Prevents leaked positions from old episode from being saved.
        if (episodeStartPos > 0 && pos > 0) {
            val delta = pos - episodeStartPos
            if (delta < -5000) {
                writeServiceLog("playback", " forceSaveCurrentPosition: REJECTED (pos=$pos vs episodeStartPos=$episodeStartPos, delta=${delta}ms, backward, likely stale)")
                return
            }
            val elapsedMs = System.currentTimeMillis() - episodeStartTimeMs
            val maxReasonableDelta = elapsedMs + 10000
            if (delta > maxReasonableDelta && episodeStartTimeMs > 0) {
                writeServiceLog("playback", " forceSaveCurrentPosition: REJECTED (pos=$pos vs episodeStartPos=$episodeStartPos, delta=${delta}ms > maxReasonable=${maxReasonableDelta}ms, elapsed=${elapsedMs}ms, likely leaked)")
                return
            }
        }
        val episodeKey = ep.id ?: ""
        if (episodeKey.isBlank()) return
        // v3.1.250: 手动暂停/手动切换等低频用户主动动作，改为 commit() 同步落盘，
        // 保证即使退出APP、进程被杀死，下次启动也能读到该进度（apply() 异步且可能丢失）。
        getSharedPreferences("playback_positions", MODE_PRIVATE)
            .edit().putLong(episodeKey, pos).commit()
        writeServiceLog("playback", " forceSaveCurrentPosition: SAVED(sync) pos=$pos for episodeId=$episodeKey")
    }

    /**
     * v2.4.63: Force save last episode info (bypasses normal saveLastEpisode which may not be called on pause).
     * Called when user manually pauses playback to ensure last played episode is remembered.
     */
    fun forceSaveLastEpisode(episode: Episode) {
        val prefs = getSharedPreferences("last_episode", MODE_PRIVATE)
        prefs.edit().apply {
            putString("episode_id", episode.id)
            putString("title", episode.title)
            putString("audio_url", episode.audioUrl)
            putString("station_name", episode.stationName)
            putString("station_id", episode.stationId)
            putLong("duration", episode.duration)
            putString("broadcast_at", episode.broadcastAt)
            putString("program_name", episode.programName)
            putLong("saved_at", System.currentTimeMillis())
        }.apply()  // v2.4.182: Use apply() to avoid blocking the main thread.
        writeServiceLog("playback", " forceSaveLastEpisode: SAVED episode=${episode.title}, id=${episode.id}")
    }

    private fun startProgressPolling() {
        progressRunnable = Runnable {
            run {
                // v3.1.146-fix: 未播放时跳过轮询，减少CPU占用
                if (!cachedIsPlaying) {
                    progressHandler?.postDelayed(progressRunnable!!, 1000)
                    return@Runnable
                }
                callback?.let { cb ->
                    try {
                        // [v2.0.62] Issue 1 Fix: Use authoritative position from getCurrentPosition()
                        val pos = getCurrentPosition()
                        // [v2.4.16] Fix: Use getSafeDuration() instead of raw p.duration
                        // This prevents old episode's duration leaking to UI during episode switch
                        var dur = getSafeDuration()
                        // [v2.0.62] Issue 1 Fix: When player duration is 0 (not prepared) but we have episode duration, use it
                        // This prevents seekBar max from being 0 during buffering
                        if (dur <= 0 && !isLive) {
                            val epDur = currentEpisode?.duration ?: 0L
                            if (epDur > 0) {
                                // episode.duration might be in seconds; convert to ms if needed
                                dur = if (epDur < 100000) epDur * 1000 else epDur
                            }
                        }
                        val effectiveDur = if (dur > 0) dur else if (isLive) -1L else 0L
                        cb.onPositionChanged(pos, effectiveDur)
                        if (prepared && !isLive && dur > 0) {
                            val bp = ((pos * 100) / dur).toInt().coerceIn(0, 100)
                            if (bp != bufferPercent) {
                                bufferPercent = bp
                                cb.onBufferUpdate(bp)
                            }
                        }
                    } catch (_: Exception) {}
                }
            }
            // v3.1.146-fix: 从500ms改为1000ms轮询，减少CPU占用50%
            progressHandler?.postDelayed(progressRunnable!!, 1000)
        }
        progressRunnable?.let { progressHandler?.post(it) }
    }

    private fun startNotificationProgressUpdater() {
        notificationRunnable = Runnable {
            // [v2.0.62] Issue 5 Fix: Update notification progress even when not fully prepared.
            // During episode switches (prepared=false), getCurrentPosition() returns authoritative
            // position (never 0), and updateNotificationProgressOnly uses episode duration fallback.
            // This prevents the notification progress bar from disappearing during cross-day switches.
            // [v2.0.87] Also update MediaSession state during polling so the system MediaStyle
            // progress bar (used by compact notifications) stays in sync. Without this, the
            // system progress bar freezes because setPlaybackState is only called on play/pause.
            // [v2.0.94] Removed !isPrecaching guard — notification must update during episode switch
            // v3.1.146-fix: 用户暂停时跳过，减少CPU占用
            if (!isLive && player != null && !userPaused) {
                updateNotificationProgressOnly()
                // [v2.0.87] Update MediaSession PlaybackState with current position for system progress bar
                updateMediaSessionState()
            }
            notificationHandler?.postDelayed(notificationRunnable!!, 5000)
        }
        notificationRunnable?.let { notificationHandler?.post(it) }
    }

    // v3.1.17: 获取中文星期几
    private fun getDayOfWeekText(dateStr: String): String {
        return try {
            val sdf = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault())
            sdf.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
            val date = sdf.parse(if (dateStr.length >= 10) dateStr.substring(0, 10) else dateStr)
            if (date == null) return ""
            val cal = java.util.Calendar.getInstance()
            cal.time = date
            val weekDays = arrayOf("周日", "周一", "周二", "周三", "周四", "周五", "周六")
            weekDays[cal.get(java.util.Calendar.DAY_OF_WEEK) - 1]
        } catch (e: Exception) {
            ""
        }
    }

    /**
     * v3.1.204: 获取当前播放位置所在的分段信息，返回"第X分段/总共Y分段"格式字符串。
     * 如果分段数据不可用或全是模拟分段，返回空字符串。
     */
    private fun getCurrentSegmentDisplay(): String {
        val perfT0 = SystemClock.elapsedRealtime()
        try {
        // v3.2.85: 该函数在每次通知刷新时被调用多次，必须只读内存分段。
        // 根因：3H/6H 节目 DB 无分段，旧实现走 getSegmentList 第2步同步查库并
        // Thread.sleep(100) 重试 2 次；每次通知刷新叠加多次调用，主线程被卡数秒，
        // 表现为加载 3H/6H 后连列表滑动都卡，点击跳转后界面长时间无响应。
        val segments = (currentEpisode?.voiceSegments ?: emptyList()).sortedBy { it.start }
        if (segments.isEmpty()) {
            writeServiceLog("notification", "getCurrentSegmentDisplay: segments empty, returning ''")
            return ""
        }

        val totalSegments = segments.size
        val currentPos = getCurrentPosition()

        var segmentIndex = segments.indexOfFirst { currentPos >= it.start && currentPos < it.end }
        if (segmentIndex < 0) {
            // 边界情况：当前位置在第一个分段之前或最后一个分段之后
            if (currentPos < segments.first().start) segmentIndex = 0
            else if (currentPos >= segments.last().end) segmentIndex = totalSegments - 1
        }

        return if (segmentIndex >= 0) {
            val result = "第${segmentIndex + 1}分段/总共${totalSegments}分段"
            writeServiceLog("notification", "getCurrentSegmentDisplay: pos=$currentPos, segCount=$totalSegments, idx=$segmentIndex -> '$result'")
            result
        } else {
            writeServiceLog("notification", "getCurrentSegmentDisplay: segmentIndex<0 after all fallbacks, pos=$currentPos, segCount=$totalSegments")
            ""
        }
        } finally { logPerfIfSlow("getCurrentSegmentDisplay", perfT0, 5L) }
    }

    /**
     * 构建通知栏副文本：将 notificationSubText 与日期/时间段信息拼接。
     * 日期格式化为 "2024-06-04T07:00:00" -> "06-04"，统一供 updateNotification()、
     * updateNotificationProgressOnly()、buildMediaStyleNotification() 使用，避免重复代码。
     */
    private fun buildNotificationSubText(): String {
        val dateTimeInfo = buildString {
            if (notificationDate.isNotBlank()) {
                // [v2.0.45] Issue 2 Fix: Include year in date display
                // Format date: "2024-06-04T07:00:00" -> "2024-06-04" (was "06-04")
                if (notificationDate.length >= 10) {
                    append(notificationDate.substring(0, 10))
                    // v3.1.17: 日期后添加周几
                    val weekDay = getDayOfWeekText(notificationDate)
                    if (weekDay.isNotBlank()) append(" $weekDay")
                    // v3.1.204: 周几后边增加"第xx分段/总共xx分段"
                    val segmentDisplay = getCurrentSegmentDisplay()
                    if (segmentDisplay.isNotBlank()) append(" $segmentDisplay")
                }
            }
            if (notificationTimeRange.isNotBlank()) {
                if (isNotEmpty()) append(" ")
                append(notificationTimeRange)
            }
        }
        return if (dateTimeInfo.isNotBlank()) "$notificationSubText  $dateTimeInfo" else notificationSubText
    }

    private fun updateNotification(): Notification {
        val perfT0 = SystemClock.elapsedRealtime()
        try {
        writeServiceLog("notification", "updateNotification: title=$notificationTitle, subText=$notificationSubText, date=$notificationDate, timeRange=$notificationTimeRange, playing=${cachedIsPlaying}, userPaused=$userPaused, prepared=$prepared, contentHash=$lastNotificationContentHash")
        // [Issue 5 Fix] 构建通知栏前先刷新 MediaSession 元数据，避免显示上一集陈旧信息
        updateMediaSessionMetadata()
        // 每次更新时重新加载通知栏样式，确保设置更改即时生效
        reloadNotificationStyle()
        writeServiceLog("notification", "updateNotification: BEFORE build - title='$notificationTitle', fullSubText='${buildNotificationSubText()}', date='$notificationDate', timeRange='$notificationTimeRange', style='$notificationStyle'")
        // [v2.0.78] Issue 5/6 Fix: Also check pauseConfirmedUntil to prevent post-pause flicker.
        // For 2 seconds after pause(), force playing=false regardless of ExoPlayer transient state.
        val inPauseConfirmWindow = System.currentTimeMillis() < pauseConfirmedUntil
        val playing = playbackStarted && !userPaused && !pausedByAudioFocus && !inPauseConfirmWindow

        // Build informative subtitle with date and time
        val fullSubText = buildNotificationSubText()

        val deleteIntent = PendingIntent.getService(this, 99,
            Intent(this, RadioPlaybackService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        // 紧凑模式：使用系统标准MediaStyle通知栏，支持seekbar和拖动手势
        if (notificationStyle == "compact") {
            return buildMediaStyleNotification(playing, deleteIntent)
        }

        // 其他模式：使用自定义RemoteViews布局
        val remoteViews = when (notificationStyle) {
            "minimal" -> RemoteViews(packageName, R.layout.notification_minimal)
            else -> RemoteViews(packageName, R.layout.notification_custom)
        }
        applyNotificationIntents(remoteViews)

        remoteViews.setImageViewResource(R.id.play_pause_icon,
            if (playing) R.drawable.notif_pause else R.drawable.notif_play)
        remoteViews.setTextViewText(R.id.play_pause_text, if (playing) "暂停" else "播放")

        // 动态更新快进快退按钮文字
        try { remoteViews.setTextViewText(R.id.rewind_text, "-${skipSeconds}s") } catch (_: Exception) {}
        try { remoteViews.setTextViewText(R.id.forward_text, "+${skipSeconds}s") } catch (_: Exception) {}

        // v2.4.107: Title = title + time range (no date)
        val notifTimeStr = notificationTimeRange
        val displayTitle = buildString {
            append(notificationTitle)
            if (notifTimeStr.isNotBlank()) append(" $notifTimeStr")
        }

        remoteViews.setTextViewText(R.id.notification_title, displayTitle)
        remoteViews.setTextViewText(R.id.notification_subtitle,
            if (playing) "正在播放 $fullSubText" else "已暂停 $fullSubText")

        // [v2.0.67] Issue 5 Fix: Always show progress bar for non-live content, even when not prepared.
        // Cross-day episode switches set prepared=false, which previously hid the progress area.
        // Use authoritative position and episode duration fallback to keep progress visible.
        // [v2.0.73] Issue 5 Fix: Use getSafeDuration() for all notification progress calculations.
        // Also log detailed progress state per user request.
        if (!isLive) {
            remoteViews.setViewVisibility(R.id.notification_progress_area, android.view.View.VISIBLE)
            val pos = getCurrentPosition()
            val rawPlayerDur = cachedDuration
            val dur = getSafeDuration()
            val epId = currentEpisode?.id ?: "null"
            val epTitle = currentEpisode?.title ?: "null"
            val isPlaying = cachedIsPlaying
            writeServiceLog("notification", "[v2.0.77-PROGRESS] progress_area=VISIBLE, pos=$pos, rawPlayerDur=$rawPlayerDur, safeDur=$dur, prepared=$prepared, isPlaying=$isPlaying, playbackStarted=$playbackStarted, userPaused=$userPaused, pausedByAF=$pausedByAudioFocus, epId=$epId, epTitle=$epTitle, progressBar will show=${dur > 0}")
            if (dur > 0) {
                // [v2.0.77] Issue 6 Fix: Cap pos to dur to prevent overflow/full-progress bug.
                // pos can temporarily exceed dur during seek storms or after episode switches.
                val safePos = pos.coerceIn(0L, dur)
                val progress = ((safePos * 1000) / dur).toInt().coerceIn(0, 1000)
                remoteViews.setProgressBar(R.id.notification_progress, 1000, progress, false)
                val totalSec = dur.toInt() / 1000
                val curSec = pos.toInt() / 1000
                remoteViews.setTextViewText(R.id.notification_time_text,
                    "${formatTimeNotif(curSec)}/${formatTimeNotif(totalSec)}")
                writeServiceLog("notification", "[v2.0.73-PROGRESS] progress set: progress=$progress/1000, curTime=${formatTimeNotif(curSec)}, totalTime=${formatTimeNotif(totalSec)}")
            } else {
                // [v2.0.93] Fix: When dur=0 (new episode not yet prepared), explicitly set progress=0
                // instead of leaving the old progress bar value (which could be 100% from previous episode).
                remoteViews.setProgressBar(R.id.notification_progress, 1000, 0, false)
                remoteViews.setTextViewText(R.id.notification_time_text, "00:00/--:--")
                writeServiceLog("notification", "[v2.0.93-PROGRESS] dur=0, set progress=0 (was keeping old value causing 100% bug)")
            }
        } else {
            remoteViews.setViewVisibility(R.id.notification_progress_area, android.view.View.GONE)
            writeServiceLog("notification", "[v2.0.73-PROGRESS] live content, progress hidden")
        }

        applyThemeToNotification(remoteViews)
        if (notificationStyle == "full") {
            applySeekIntents(remoteViews)
        }

        val dateStr = if (notificationDate.length >= 10) notificationDate.substring(5, 10) else ""
        val timeStr = notificationTimeRange
        val contentText = buildString {
            append(if (playing) "正在播放" else "已暂停")
            // v2.4.98: Combine date and start-end time as one unit
            if (dateStr.isNotBlank()) {
                append(" · $dateStr")
                // v3.1.17: 日期后添加周几
                val weekDay = getDayOfWeekText(notificationDate)
                if (weekDay.isNotBlank()) append(" $weekDay")
                // v3.1.205: 通知栏显示"第xx分段/总共xx分段"
                val segmentDisplay = getCurrentSegmentDisplay()
                if (segmentDisplay.isNotBlank()) append(" $segmentDisplay")
                if (timeStr.isNotBlank()) append(" $timeStr")
            } else if (timeStr.isNotBlank()) {
                append(" · $timeStr")
            }
        }
        // Issue 4: Set date/time on RemoteViews (contentText is hidden when custom layout is used)
        writeNotifDetailLog("updateNotification: BEFORE setTextViewText - notificationTitle='$notificationTitle', notificationDate='$notificationDate', notificationTimeRange='$notificationTimeRange', contentText='$contentText', segmentDisplay='${getCurrentSegmentDisplay()}', notificationStyle='$notificationStyle', lastNotificationContentHash=$lastNotificationContentHash")
        remoteViews.setTextViewText(R.id.notification_subtitle, contentText)
        writeNotifDetailLog("updateNotification: AFTER setTextViewText - remoteViews.setTextViewText(notification_subtitle, '$contentText') called=true, lastNotificationContentHash=$lastNotificationContentHash")
        val builder = NotificationCompat.Builder(this, RadioApplication.CHANNEL_ID)
            .setContentTitle(displayTitle)
            .setContentText(fullSubText)
            .setSubText(buildNotificationSubText())
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(createContentIntent())
            .setOngoing(true)
            .setAutoCancel(false)
            .setDeleteIntent(deleteIntent)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCustomContentView(remoteViews)

        if (notificationStyle == "full") {
            builder.setCustomBigContentView(remoteViews)
        }

        val notification: Notification = builder.build()
        notification.flags = notification.flags or Notification.FLAG_NO_CLEAR or Notification.FLAG_ONGOING_EVENT
        writeServiceLog("notification", "updateNotification: AFTER notify - title='$notificationTitle', fullSubText='${buildNotificationSubText()}', date='$notificationDate', timeRange='$notificationTimeRange'")
        return notification
        } finally { logPerfIfSlow("updateNotification", perfT0) }
    }

    /**
     * 通知栏更新：调用 manager.notify() 推送通知
     * 从 updateNotification() 分离出来，避免在 startForeground 前被进度轮询覆盖
     */
    private fun notifyNotification() {
        val now = System.currentTimeMillis()
        val elapsed = now - lastNotificationTime

        // If handler is not available, just update directly（handler 为 null 时直接更新，避免防抖失效）
        if (notificationHandler == null) {
            lastNotificationTime = now
            doNotifyNotification()
            return
        }

        // Cancel any pending delayed notification
        pendingNotificationRunnable?.let { notificationHandler!!.removeCallbacks(it) }

        // v2.4.109: Increased debounce from 500ms to 1500ms to prevent notification burst
        // during state transitions (PAUSED→PLAYING + PROGRESS-POLL within 1 second).
        // Multiple notifyNotification() calls within 1.5s are coalesced into one update.
        if (elapsed < 1500) {
            // Debounce: schedule a delayed update
            pendingNotificationRunnable = Runnable {
                lastNotificationTime = System.currentTimeMillis()
                doNotifyNotification()
            }
            notificationHandler!!.postDelayed(pendingNotificationRunnable!!, 1500 - elapsed)
            return
        }

        lastNotificationTime = now
        doNotifyNotification()
    }

    private fun doNotifyNotification() {
        val notification = updateNotification()

        // [v2.0.75] Issue 5 Fix: Content hash must ALWAYS include position (using getCurrentPosition()
        // which returns authoritativePosition), not just when prepared=true.
        // v2.0.74 bug: when prepared=false (during cross-day episode switch), position was 0 in hash,
        // causing deduplication to skip all updates since title/date/playing state didn't change.
        // [v2.0.87] Fix: Include pausedByAudioFocus and inPauseConfirmWindow in hash to detect
        // all playing state changes. Previous hash only used playbackStarted && !userPaused,
        // which missed audio focus changes (e.g., Pinduoduo video pausing playback).
        val inPauseConfirmWindow = System.currentTimeMillis() < pauseConfirmedUntil
        val effectivePlaying = playbackStarted && !userPaused && !pausedByAudioFocus && !inPauseConfirmWindow
        // v2.4.118: Removed position from contentHash. Position changes every 5s poll (~5000ms),
        // so including it (even at 2s granularity) means the hash is ALWAYS different, making
        // dedup impossible. Position-based dedup is already handled by the posChanged check
        // in the progress poll (v2.4.108 "pos unchanged SKIPPING").
        // ContentHash now only tracks metadata changes (title/date/playing state/prepared).
        val contentHash = Objects.hash(
            notificationTitle,
            notificationDate,
            notificationTimeRange,
            buildNotificationSubText(),
            effectivePlaying,
            prepared
        )
        // Issue 3: forceNotificationUpdate bypasses the hash check after episode switch
        val shouldForce = forceNotificationUpdate
        if (shouldForce) {
            forceNotificationUpdate = false
        }
        if (!shouldForce && contentHash == lastNotificationContentHash) {
            return  // Skip identical notification update
        }
        lastNotificationContentHash = contentHash
        // v2.4.139: Remember the playing state that was actually notified, so the progress poll
        // can detect when the state changes and force a rebuild even if position is unchanged.
        lastNotifiedPlayingState = effectivePlaying

        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        try {
            val pos = getCurrentPosition()
            val dur = if (!isLive) getSafeDuration() else 0L
            writeServiceLog("notification", "[v2.0.75-PROGRESS-NOTIFY] manager.notify(ID=$NOTIFICATION_ID), pos=$pos, dur=$dur, prepared=$prepared, playing=${playbackStarted && !userPaused}, hash=$contentHash")
            writeNotifDetailLog("doNotifyNotification: BEFORE manager.notify - notificationId=$NOTIFICATION_ID, contentHash=$contentHash, notificationTitle='$notificationTitle', notificationDate='$notificationDate', notificationTimeRange='$notificationTimeRange'")
            manager.notify(NOTIFICATION_ID, notification)
            writeNotifDetailLog("doNotifyNotification: AFTER manager.notify - success")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to update notification", e)
        }
    }

    /**
     * 切换节目失败时展示一次性反馈通知（3秒后自动取消）
     */
    private fun showEpisodeSwitchFailedNotification(reason: String) {
        try {
            val notification = NotificationCompat.Builder(this, RadioApplication.CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("切换节目")
                .setContentText(reason)
                .setAutoCancel(true)
                .setOngoing(false)
                .build()
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            manager.notify(1002, notification)
            // Auto-cancel after 3 seconds
            Handler(Looper.getMainLooper()).postDelayed({
                manager.cancel(1002)
            }, 3000)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to show switch failed notification", e)
        }
    }

    /**
     * v2.0.75 Issue 5 Fix: 更新通知栏进度条。
     *
     * v2.0.74及之前的关键bug：
     * 1. non-minimal样式调用updateNotification()但不调用manager.notify()，导致compact/full样式
     *    的进度条在5秒轮询中从不更新，只在play/pause/episode switch时更新；
     * 2. lastNotifiedPosition=-1重置后，首次轮询pos=0或很小值时abs(pos-(-1))<2000导致跳过更新；
     * 3. doNotifyNotification()内容hash在prepared=false时位置字段固定为0，导致去重跳过更新；
     * 4. minimal布局没有progress_area，进度条无法显示。
     *
     * 修复：所有样式都通过notifyNotification()正确推送通知；首次重置后强制更新；
     * minimal布局已添加progress_area并正确设置可见性。
     */
    private fun updateNotificationProgressOnly() {
        val perfT0 = SystemClock.elapsedRealtime()
        try {
        val pos = getCurrentPosition()
        val dur = if (!isLive) getSafeDuration() else 0L
        val rawPlayerDur = cachedDuration
        // [v2.0.78] Include pauseConfirmedUntil to prevent flicker
        val inPauseConfirmWindow = System.currentTimeMillis() < pauseConfirmedUntil
        var playing = playbackStarted && !userPaused && !pausedByAudioFocus && !inPauseConfirmWindow
        // v3.1.2: 通知栏状态与实际播放不同步修复。
        // 当 ExoPlayer 实际在播放但标志位显示暂停时，自动修正标志位并强制刷新通知。
        val actualPlaying = prepared && cachedIsPlaying
        if (actualPlaying && !playing && !episodeSwitching) {
            writeServiceLog("notification", "[v3.1.2-PROGRESS-POLL] STATE MISMATCH: player.isPlaying=true but computed playing=false (userPaused=$userPaused, pausedByAudioFocus=$pausedByAudioFocus, inPauseConfirmWindow=$inPauseConfirmWindow). Resetting flags.")
            userPaused = false
            pausedByAudioFocus = false
            pauseConfirmedUntil = 0L
            playing = true
            forceNotificationUpdate = true
        }
        val epId = currentEpisode?.id ?: "null"
        val epTitle = currentEpisode?.title ?: "null"
        // [v2.0.75] Issue 5: 详细日志 - 进度条状态、总时长、播放进度、关键标志
        writeServiceLog("notification", "[v2.0.75-PROGRESS-POLL] pos=$pos, dur=$dur, rawPlayerDur=$rawPlayerDur, isLive=$isLive, style=$notificationStyle, prepared=$prepared, isPlaying=$playing, userPaused=$userPaused, lastNotifiedPos=$lastNotifiedPosition, epId=$epId, epTitle=$epTitle")
        if (isLive) {
            writeServiceLog("notification", "[v2.0.75-PROGRESS-POLL] live content, hiding progress")
            return
        }
        if (dur <= 0) {
            // v2.4.110: During episode switching, getSafeDuration() returns 0 because
            // player.duration is ignored (episodeSwitching=true) and episode duration
            // may not be available yet. Previously this forced a full notification rebuild
            // every 5 seconds, causing the notification progress bar to reset/loop.
            // Now: skip the rebuild during episode switching; the notification will be
            // properly updated when STATE_READY fires (clears episodeSwitching).
            if (episodeSwitching || !prepared) {
                writeServiceLog("notification", "[v2.4.110-PROGRESS-POLL] dur<=0 but episodeSwitching=$episodeSwitching, prepared=$prepared, SKIPPING rebuild (will update on STATE_READY)")
                return
            }
            writeServiceLog("notification", "[v2.0.75-PROGRESS-POLL] dur<=0, forcing full notification rebuild to recover")
            // [v2.0.75] Issue 5: dur<=0时不要直接返回，强制重建通知恢复进度条
            forceNotificationUpdate = true
            // v2.4.117: removed — forceNotificationUpdate=true is sufficient
            notifyNotification()
            return
        }

        // [v2.4.6] Detect playback stuck near the end of an episode.
        // ExoPlayer sometimes doesn't fire STATE_ENDED when audio reaches the end,
        // leaving position frozen near dur with isPlaying=true. The notification
        // progress bar then stays at 100% (999/1000) forever, and continuous play
        // (autoPlayNextEpisode) is never triggered.
        // Fix: when pos is within 3s of dur AND position hasn't changed for 15s
        // (3 consecutive 5s polls), manually trigger episode end handling.
        // [v2.4.81] FIX: Also handle pos >= dur (position exceeds duration).
        // When pos > dur, distToEnd is negative, and the old check `distToEnd in 0..3000`
        // fails. This causes the progress bar to stay at 100% forever.
        if (prepared && !isLive && !userPaused && continuousPlay && dur > 10000) {
            val distToEnd = dur - pos
            // v2.4.81: Handle both near-end (0..3000) AND past-end (negative distToEnd)
            val isNearOrPastEnd = distToEnd in -10000..3000
            // v2.4.84: If pos > dur (position EXCEEDS duration), trigger immediately!
            // No need to wait 15s - the audio is clearly done.
            val isPastEnd = pos > dur
            // v2.4.113: Skip isPastEnd/isNearOrPastEnd if within 10 seconds of episode switch.
             // v2.4.114: Increased from 5s to 10s to match saveCurrentPosition block window.
             // Root cause: after setMediaItem(newItem, startPos), getCurrentPosition() may still
             // return old episode's position which is > new episode's duration. This falsely
             // triggers isPastEnd → clearSavedPosition → autoPlayNextEpisode with wrong startPos.
             val withinEpisodeSwitchWindow = System.currentTimeMillis() - lastPositionRestoreTime < 10000
            // v3.1.135: 如果用户最近10秒内手动seek过，不触发autoPlayNextEpisode
            // 避免用户点击最后一个分段后，播放器立即检测到pos>dur自动跳转下一个节目
            val withinUserSeekWindow = System.currentTimeMillis() - lastUserSeekWallTime < 10000
            // v3.1.136: 如果用户seek到节目末尾附近（最后60秒），不触发autoPlayNextEpisode
            // 用户点击最后一个水分段后，应让用户听完当前节目而非自动跳转
            val userSeekedToEnd = lastUserSeekNearEnd && dur > 0
            // v3.1.138: 用户在当前节目手动seek过，阻止autoPlayNextEpisode。
            // 根因：用户点击最后一个水分段时seek位置可能离末尾>10分钟，lastUserSeekNearEnd为false。
            // 任何用户手动seek都表示用户想在当前节目听到指定位置，不应自动跳转。
            val userSeekCurrentEpisode = userSeekOnCurrentEpisode && dur > 0
            if (isPastEnd && !withinEpisodeSwitchWindow && !episodeSwitching && !withinUserSeekWindow && !userSeekedToEnd && !userSeekCurrentEpisode) {
                writeServiceLog("notification", " PAST-END: pos=$pos > dur=$dur, clearing progress and triggering autoPlayNextEpisode")
                // v2.4.86: Clear saved progress BEFORE switching to next episode
                // so the completed episode can be replayed from the beginning
                clearSavedPosition()
                stuckAtEndSince = 0L
                stuckAtEndPos = 0L
                prepared = false
                authoritativePosition = 0L
                maxKnownPosition = 0L
                lastNotifiedPosition = -1L
                lastNotifiedSegmentIndex = -1
                if (continuousPlay && !isLive) {
                    autoPlayNextEpisode()
                } else {
                    forceNotificationUpdate = true
                    // v2.4.117: removed — forceNotificationUpdate=true is sufficient
                    updateNotification()
                }
                return
            // v3.1.139: 用户在当前节目手动seek过（无论是否末尾），也阻止STUCK-AT-END自动跳转。
            // 根因：v3.1.138只在isPastEnd路径检查了userSeekCurrentEpisode，但STUCK-AT-END路径未检查。
            // 用户seek到中间位置后自然播放到结尾，STUCK-AT-END的5秒计时器仍会触发autoPlayNextEpisode。
            } else if (isNearOrPastEnd && !withinEpisodeSwitchWindow && !withinUserSeekWindow && !userSeekedToEnd && !userSeekCurrentEpisode) {
                // Position is near the end (within 3s before dur)
                if (stuckAtEndSince == 0L) {
                    stuckAtEndSince = System.currentTimeMillis()
                    stuckAtEndPos = pos
                    writeServiceLog("notification", " STUCK-AT-END detected: pos=$pos, dur=$dur, distToEnd=${distToEnd}ms, starting 5s timer")
                } else if (pos == stuckAtEndPos) {
                    // Position hasn't changed since we first detected near-end
                    val stuckDuration = System.currentTimeMillis() - stuckAtEndSince
                    // v2.4.84: Reduced from 15s to 5s - user sees progress bar at 100% for too long
                    if (stuckDuration >= 5000) {
                        writeServiceLog("notification", " STUCK-AT-END CONFIRMED: pos=$pos unchanged for ${stuckDuration}ms, clearing progress and triggering autoPlayNextEpisode")
                        // v2.4.86: Clear saved progress BEFORE switching to next episode
                        clearSavedPosition()
                        stuckAtEndSince = 0L
                        stuckAtEndPos = 0L
                        // Simulate STATE_ENDED handling to trigger continuous play
                        prepared = false
                        authoritativePosition = 0L
                        maxKnownPosition = 0L
                        lastNotifiedPosition = -1L
                        lastNotifiedSegmentIndex = -1
                        if (continuousPlay && !isLive) {
                            autoPlayNextEpisode()
                        } else {
                            forceNotificationUpdate = true
                            // v2.4.117: removed — forceNotificationUpdate=true is sufficient
                            updateNotification()
                        }
                        return
                    } else {
                        writeServiceLog("notification", " STUCK-AT-END waiting: pos=$pos unchanged for ${stuckDuration}ms (need 5000ms)")
                    }
                } else {
                    // Position changed (advanced slightly), reset timer
                    stuckAtEndSince = System.currentTimeMillis()
                    stuckAtEndPos = pos
                }
            } else {
                // Not near end, reset
                if (stuckAtEndSince != 0L) {
                    writeServiceLog("notification", " STUCK-AT-END cancelled: pos=$pos moved away from end (distToEnd=${distToEnd}ms)")
                    stuckAtEndSince = 0L
                    stuckAtEndPos = 0L
                }
            }
        } else {
            // Not in a state where we should check, reset
            stuckAtEndSince = 0L
            stuckAtEndPos = 0L
        }

        // [v2.0.87] Fix: Removed posDelta < 2000 early return. This was causing the notification
        // to freeze when position didn't change (e.g., during buffering, at end of audio, or when
        // player was in a bad state). The content hash dedup in doNotifyNotification() already
        // prevents redundant updates when nothing has changed, so the posDelta check was redundant
        // and harmful — it prevented legitimate updates (e.g., play/pause state changes).
        val isReset = lastNotifiedPosition < 0
        // v2.4.91: Save previous position before overwriting, to detect if position actually changed
        val prevNotifiedPos = lastNotifiedPosition
        val posChanged = !isReset && abs(pos - prevNotifiedPos) > 500
        lastNotifiedPosition = pos

        if (isReset) {
            // v2.4.112: Prevent notification burst during episode switch.
            // Multiple RESET detections (from playEpisode + state transitions + progress poll)
            // each force a full rebuild, causing 2-5 manager.notify calls in 1.5-3 seconds.
            // Now: only allow one RESET-triggered rebuild per 5 seconds.
            val now = System.currentTimeMillis()
            if (now - lastResetRebuildTime < 5000) {
                writeServiceLog("notification", "[v2.4.112-PROGRESS-POLL] RESET detected but throttled (last rebuild ${now - lastResetRebuildTime}ms ago), skipping. pos=$pos, dur=$dur")
                // Still update position tracking, just don't force rebuild
                return
            }
            lastResetRebuildTime = now
            writeServiceLog("notification", "[v2.0.87-PROGRESS-POLL] RESET detected (lastNotifiedPosition was <0), forcing full notification rebuild. pos=$pos, dur=$dur")
        } else if (posChanged) {
            writeServiceLog("notification", "[v2.0.87-PROGRESS-POLL] updating notification. pos=$pos, dur=$dur")
        } else {
            // v2.4.91: Position unchanged (frozen/buffering) — skip forced rebuild to prevent "几秒循环"
            writeServiceLog("notification", "[v2.4.91-PROGRESS-POLL] pos unchanged ($pos), skipping forced rebuild")
        }

        // [v2.0.75] Issue 5 Fix: non-minimal样式必须正确推送通知。
        // v2.4.91: Only force update when position changed or on reset, NOT every poll.
        // v2.4.108: Also SKIP notifyNotification() entirely when position is unchanged
        // to prevent progress bar animation restart (the "几秒循环" bug).
        // v2.4.121: Don't set forceNotificationUpdate=true for posChanged. Previously, every
        // 5s progress poll set force=true, which bypassed contentHash dedup and caused
        // doNotifyNotification to rebuild the entire notification (2651 times!). This made
        // the notification progress bar animation restart every 5s ("循环"), and blocked
        // the main UI progress bar from updating.
        // Now: only force on isReset (episode switch). For posChanged, just call
        // updateMediaSessionState() which updates the MediaSession playback position.
        // The MediaSession API updates the system's progress bar without rebuilding
        // the notification's RemoteViews.
        // v2.4.139: Also rebuild when the computed playing state changes, otherwise the
        // notification can get stuck showing "已暂停" after playback has actually resumed
        // (e.g. pauseConfirmedUntil expired, or a transient pause during state transitions).
        val playingStateChanged = playing != lastNotifiedPlayingState
        if (notificationStyle != "minimal") {
            if (isReset) {
                forceNotificationUpdate = true
                writeServiceLog("notification", "[v2.0.75-PROGRESS-POLL] style=$notificationStyle, RESET — calling notifyNotification() for full rebuild")
                notifyNotification()
            } else if (playingStateChanged) {
                forceNotificationUpdate = true
                writeServiceLog("notification", "[v2.4.139-PROGRESS-POLL] playing state changed ($lastNotifiedPlayingState -> $playing), pos=$pos — calling notifyNotification() for full rebuild")
                notifyNotification()
            } else if (posChanged) {
                // v2.4.121: Just update MediaSession position — NO full notification rebuild.
                // This updates the system's progress bar (lock screen, media controls) without
                // restarting the notification's progress bar animation.
                updateMediaSessionState()
                // v3.1.205: Segment变化时强制重建通知，因为系统MediaStyle通知栏不会在
                // MediaSession metadata更新后自动刷新副标题UI。
                val segments = getSegmentList()
                if (segments.isNotEmpty()) {
                    val currentPos = getCurrentPosition()
                    var segIdx = segments.indexOfFirst { currentPos >= it.start && currentPos < it.end }
                    if (segIdx < 0) {
                        if (currentPos < segments.first().start) segIdx = 0
                        else if (currentPos >= segments.last().end) segIdx = segments.size - 1
                    }
                    if (segIdx >= 0 && segIdx != lastNotifiedSegmentIndex) {
                        writeServiceLog("notification", "[v3.1.205-SEGMENT-CHANGE] segment $lastNotifiedSegmentIndex -> $segIdx, forcing notification rebuild")
                        lastNotifiedSegmentIndex = segIdx
                        forceNotificationUpdate = true
                        notifyNotification()
                    }
                }
            } else {
                writeServiceLog("notification", "[v2.4.108-PROGRESS-POLL] pos unchanged ($pos), SKIPPING notifyNotification() to prevent progress bar loop")
            }
            return
        }

        // [v2.0.75] Issue 5 Fix: minimal样式更新 - minimal布局现已包含progress_area
        try {
            val rv = RemoteViews(packageName, R.layout.notification_minimal)
            // Set progress area VISIBLE for non-live
            rv.setViewVisibility(R.id.notification_progress_area, android.view.View.VISIBLE)
            // [v2.0.77] Issue 6 Fix: Cap pos to dur
            val safePos = pos.coerceIn(0L, dur)
            val progress = ((safePos * 1000) / dur).toInt().coerceIn(0, 1000)
            rv.setProgressBar(R.id.notification_progress, 1000, progress, false)
            rv.setTextViewText(R.id.notification_time_text, "${formatTimeNotif(safePos.toInt() / 1000)}/${formatTimeNotif(dur.toInt() / 1000)}")
            applyNotificationIntents(rv)
            applyThemeToNotification(rv)
            rv.setImageViewResource(R.id.play_pause_icon,
                if (playing) R.drawable.notif_pause else R.drawable.notif_play)
            rv.setTextViewText(R.id.play_pause_text, if (playing) "暂停" else "播放")
            val dateStr = if (notificationDate.length >= 10) notificationDate.substring(5, 10) else ""
            val timeStr = notificationTimeRange
            // v2.4.107: Title = title + time range (no date)
            val displayTitleProgress = buildString {
                append(notificationTitle)
                if (timeStr.isNotBlank()) append(" $timeStr")
            }
            rv.setTextViewText(R.id.notification_title, displayTitleProgress)
            val contentText = buildString {
                append(if (playing) "正在播放" else "已暂停")
                if (dateStr.isNotBlank()) {
                    append(" · $dateStr")
                    if (timeStr.isNotBlank()) append(" $timeStr")
                } else if (timeStr.isNotBlank()) {
                    append(" · $timeStr")
                }
            }
            rv.setTextViewText(R.id.notification_subtitle, contentText)
            val fullSubText = buildNotificationSubText()
            val builder = NotificationCompat.Builder(this, RadioApplication.CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(displayTitleProgress)
                .setContentText(fullSubText)
                .setSubText(fullSubText)
                .setCustomContentView(rv)
                .setOngoing(true)
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            writeServiceLog("notification", "[v2.0.75-PROGRESS-POLL] manager.notify (minimal), pos=$pos/$dur, progress=$progress")
            manager.notify(NOTIFICATION_ID, builder.build())
        } catch (e: Exception) {
            writeServiceLog("notification", "[v2.0.75-PROGRESS-POLL] minimal update FAILED: ${e.message}, falling back to notifyNotification()")
            forceNotificationUpdate = true
            // v2.4.117: removed — forceNotificationUpdate=true is sufficient
            notifyNotification()
        }
        } finally { logPerfIfSlow("updateNotificationProgressOnly", perfT0) }
    }

    /**
     * 构建系统标准MediaStyle通知栏（五按钮，支持seekbar和拖动手势）
     */
    private fun buildMediaStyleNotification(playing: Boolean, deleteIntent: PendingIntent): Notification {
        writeServiceLog("notification", "buildMediaStyleNotification: BEFORE build - title='$notificationTitle', fullSubText='${buildNotificationSubText()}', date='$notificationDate', timeRange='$notificationTimeRange'")
        val dateStr = if (notificationDate.length >= 10) notificationDate.substring(5, 10) else ""
        val timeStr = notificationTimeRange

        // v2.4.107: Title = title + time range (no date). Date stays in subtitle only.
        val displayTitle = buildString {
            append(notificationTitle)
            if (timeStr.isNotBlank()) append(" $timeStr")
        }

        val contentText = buildString {
            append(if (playing) "正在播放" else "已暂停")
            // v2.4.98: Combine date and start-end time as one unit
            if (dateStr.isNotBlank()) {
                append(" · $dateStr")
                // v3.1.17: 日期后添加周几
                val weekDay = getDayOfWeekText(notificationDate)
                if (weekDay.isNotBlank()) append(" $weekDay")
                // v3.1.205: 通知栏显示"第xx分段/总共xx分段"
                val segmentDisplay = getCurrentSegmentDisplay()
                if (segmentDisplay.isNotBlank()) append(" $segmentDisplay")
                if (timeStr.isNotBlank()) append(" $timeStr")
            } else if (timeStr.isNotBlank()) {
                append(" · $timeStr")
            }
        }

        // 创建展开视图（含进度条和50点seek）
        val expandedView = RemoteViews(packageName, R.layout.notification_media_expanded)
        expandedView.setTextViewText(R.id.notification_title, displayTitle)
        writeNotifDetailLog("buildMediaStyleNotification: BEFORE setTextViewText - displayTitle='$displayTitle', notificationTitle='$notificationTitle', notificationDate='$notificationDate', notificationTimeRange='$notificationTimeRange', contentText='$contentText', segmentDisplay='${getCurrentSegmentDisplay()}', notificationStyle='$notificationStyle', lastNotificationContentHash=$lastNotificationContentHash")
        expandedView.setTextViewText(R.id.notification_subtitle, contentText)
        writeNotifDetailLog("buildMediaStyleNotification: AFTER setTextViewText - remoteViews.setTextViewText(notification_subtitle, '$contentText') called=true, lastNotificationContentHash=$lastNotificationContentHash")

        // [v2.0.64] Issue 5 Fix: Always show progress bar for non-live content, even when not prepared.
        // During episode switches, prepared=false causes the progress bar to disappear.
        // Use getCurrentPosition() (authoritative, never 0) and episode duration as fallback.
        if (!isLive) {
            expandedView.setViewVisibility(R.id.notification_progress_area, android.view.View.VISIBLE)
            val pos = getCurrentPosition()
            // [v2.0.73] Issue 5 Fix: Use getSafeDuration() which filters out Long.MIN_VALUE
            // (C.TIME_UNSET from ExoPlayer during reset) and falls back to cached/episode/default duration
            val rawPlayerDur = cachedDuration
            val dur = getSafeDuration()
            val epId = currentEpisode?.id ?: "null"
            val epTitle = currentEpisode?.title ?: "null"
            val isPlaying = cachedIsPlaying
            writeServiceLog("notification", "[v2.0.77-PROGRESS-MEDIA] progress_area=VISIBLE, pos=$pos, rawPlayerDur=$rawPlayerDur, safeDur=$dur, prepared=$prepared, isPlaying=$isPlaying, playbackStarted=$playbackStarted, userPaused=$userPaused, pausedByAF=$pausedByAudioFocus, epId=$epId, epTitle=$epTitle, progressBar will show=${dur > 0}")
            if (dur > 0) {
                // [v2.0.77] Issue 6 Fix: Cap pos to dur
                val safePos = pos.coerceIn(0L, dur)
                val progress = ((safePos * 1000) / dur).toInt().coerceIn(0, 1000)
                expandedView.setProgressBar(R.id.notification_progress, 1000, progress, false)
                val totalSec = dur.toInt() / 1000
                val curSec = safePos.toInt() / 1000
                expandedView.setTextViewText(R.id.notification_time_text,
                    "${formatTimeNotif(curSec)}/${formatTimeNotif(totalSec)}")
                writeServiceLog("notification", "[v2.0.77-PROGRESS-MEDIA] progress set: progress=$progress/1000, curTime=${formatTimeNotif(curSec)}, totalTime=${formatTimeNotif(totalSec)}")
            } else {
                // [v2.0.93] Fix: dur=0 — set progress=0 instead of keeping old value (100% bug)
                expandedView.setProgressBar(R.id.notification_progress, 1000, 0, false)
                expandedView.setTextViewText(R.id.notification_time_text, "00:00/--:--")
                writeServiceLog("notification", "[v2.0.93-PROGRESS-MEDIA] dur=0, set progress=0")
            }
            applySeekIntents(expandedView)
        } else {
            expandedView.setViewVisibility(R.id.notification_progress_area, android.view.View.GONE)
            writeServiceLog("notification", "[v2.0.73-PROGRESS-MEDIA] live content, progress hidden")
        }

        // Issue 4: Use fullSubText (with date/time) for setContentText so compact view shows date
        val fullSubText = buildNotificationSubText()

        // v2.4.101: displayTitle already computed above with date+time

        val builder = NotificationCompat.Builder(this, RadioApplication.CHANNEL_ID)
            .setContentTitle(displayTitle)
            .setContentText(fullSubText)
            .setSubText(buildNotificationSubText())
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(createContentIntent())
            .setOngoing(true)
            .setAutoCancel(false)
            .setDeleteIntent(deleteIntent)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setStyle(androidx.media.app.NotificationCompat.MediaStyle()
                .setShowActionsInCompactView(0, 2, 4)
                .setMediaSession(mediaSession?.sessionToken))
            // 5个按钮：后退 | 上一片段 | 播放/暂停 | 下一片段 | 前进
            .addAction(createNotificationAction(ACTION_REWIND, R.drawable.notif_rewind, "后退${skipSeconds}s", 10))
            .addAction(createNotificationAction(ACTION_PREV_SEGMENT, R.drawable.notif_prev, "上一片段", 11))
            .addAction(createNotificationAction(
                if (playing) ACTION_PAUSE else ACTION_PLAY,
                if (playing) R.drawable.notif_pause else R.drawable.notif_play,
                if (playing) "暂停" else "播放", 12))
            .addAction(createNotificationAction(ACTION_NEXT_SEGMENT, R.drawable.notif_next, "下一片段", 13))
            .addAction(createNotificationAction(ACTION_FORWARD, R.drawable.notif_forward, "前进${skipSeconds}s", 14))
            // 展开状态使用自定义布局（含进度条和seek区）
            .setCustomBigContentView(expandedView)

        val notification: Notification = builder.build()
        notification.flags = notification.flags or Notification.FLAG_NO_CLEAR or Notification.FLAG_ONGOING_EVENT
        writeServiceLog("notification", "buildMediaStyleNotification: AFTER notify - title='$notificationTitle', fullSubText='${buildNotificationSubText()}', date='$notificationDate', timeRange='$notificationTimeRange'")
        return notification
    }

    private fun createNotificationAction(action: String, iconRes: Int, title: String, requestCode: Int): NotificationCompat.Action {
        val intent = Intent(this, RadioPlaybackService::class.java).apply {
            this.action = action
        }
        val pi = PendingIntent.getService(this, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Action.Builder(iconRes, title, pi).build()
    }

    private fun reloadNotificationStyle() {
        val prefs = getSharedPreferences("radio_app_settings", Context.MODE_PRIVATE)
        notificationStyle = prefs.getString("notification_style", "compact") ?: "compact"
    }

    private fun buildNotification(): Notification {
        // [v2.0.78] Issue 5/6 Fix: playing state includes pauseConfirmedUntil to prevent flicker.
        val inPauseConfirmWindow = System.currentTimeMillis() < pauseConfirmedUntil
        val playing = playbackStarted && !userPaused && !pausedByAudioFocus && !inPauseConfirmWindow
        // 紧凑模式使用MediaStyle
        if (notificationStyle == "compact") {
            return NotificationCompat.Builder(this, RadioApplication.CHANNEL_ID)
                .setContentTitle("Radio App")
                .setContentText("准备播放")
                .setSmallIcon(R.drawable.ic_notification)
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setStyle(androidx.media.app.NotificationCompat.MediaStyle()
                    .setShowActionsInCompactView(0, 2, 4)
                    .setMediaSession(mediaSession?.sessionToken))
                .addAction(createNotificationAction(ACTION_REWIND, R.drawable.notif_rewind, "后退${skipSeconds}s", 10))
                .addAction(createNotificationAction(ACTION_PREV_SEGMENT, R.drawable.notif_prev, "上一片段", 11))
                .addAction(createNotificationAction(
                    if (playing) ACTION_PAUSE else ACTION_PLAY,
                    if (playing) R.drawable.notif_pause else R.drawable.notif_play,
                    if (playing) "暂停" else "播放", 12))
                .addAction(createNotificationAction(ACTION_NEXT_SEGMENT, R.drawable.notif_next, "下一片段", 13))
                .addAction(createNotificationAction(ACTION_FORWARD, R.drawable.notif_forward, "前进${skipSeconds}s", 14))
                .build()
        }
        val remoteViews = when (notificationStyle) {
            "minimal" -> RemoteViews(packageName, R.layout.notification_minimal)
            else -> RemoteViews(packageName, R.layout.notification_custom)
        }
        applyNotificationIntents(remoteViews)
        if (notificationStyle == "full") {
            applySeekIntents(remoteViews)
        }
        applyThemeToNotification(remoteViews)
        // Issue 4: Set title and date/time on RemoteViews (contentText is hidden when custom layout is used)
        // v2.4.101: Include date+time in title
        val dateStr = if (notificationDate.length >= 10) notificationDate.substring(5, 10) else ""
        val timeStr = notificationTimeRange
        // v2.4.107: Title = title + time range (no date)
        val displayTitleBuild = buildString {
            append(notificationTitle)
            if (timeStr.isNotBlank()) append(" $timeStr")
        }
        remoteViews.setTextViewText(R.id.notification_title, displayTitleBuild)
        val contentText = buildString {
            append(if (playing) "正在播放" else "已暂停")
            // v2.4.98: Combine date and start-end time as one unit
            if (dateStr.isNotBlank()) {
                append(" · $dateStr")
                // v3.1.17: 日期后添加周几
                val weekDay = getDayOfWeekText(notificationDate)
                if (weekDay.isNotBlank()) append(" $weekDay")
                if (timeStr.isNotBlank()) append(" $timeStr")
            } else if (timeStr.isNotBlank()) {
                append(" · $timeStr")
            }
        }
        remoteViews.setTextViewText(R.id.notification_subtitle, contentText)

        // [v2.0.74] Issue 5 Fix: buildNotification() (called from onCreate/onTaskRemoved) must
        // also set progress area visibility. Previously it didn't, so the default "gone" in XML
        // persisted when service restarted or task was removed, making progress bar disappear
        // until updateNotification() was next called.
        try {
            if (!isLive) {
                remoteViews.setViewVisibility(R.id.notification_progress_area, android.view.View.VISIBLE)
                val pos = getCurrentPosition()
                val dur = getSafeDuration()
                if (dur > 0) {
                    // [v2.0.77] Issue 6 Fix: Cap pos to dur
                    val safePos = pos.coerceIn(0L, dur)
                    val progress = ((safePos * 1000) / dur).toInt().coerceIn(0, 1000)
                    remoteViews.setProgressBar(R.id.notification_progress, 1000, progress, false)
                    val totalSec = dur.toInt() / 1000
                    val curSec = safePos.toInt() / 1000
                    remoteViews.setTextViewText(R.id.notification_time_text,
                        "${formatTimeNotif(curSec)}/${formatTimeNotif(totalSec)}")
                } else {
                    remoteViews.setProgressBar(R.id.notification_progress, 1000, 0, false)
                    remoteViews.setTextViewText(R.id.notification_time_text, "00:00/00:00")
                }
                writeServiceLog("notification", "[v2.0.74-PROGRESS] buildNotification: progress_area=VISIBLE, pos=$pos, dur=$dur")
            } else {
                remoteViews.setViewVisibility(R.id.notification_progress_area, android.view.View.GONE)
            }
        } catch (e: Exception) {
            // Minimal layout doesn't have progress_area - that's expected
            writeServiceLog("notification", "[v2.0.74-PROGRESS] buildNotification: layout doesn't support progress (minimal style): ${e.message}")
        }

        return NotificationCompat.Builder(this, RadioApplication.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setCustomContentView(remoteViews)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun applySeekIntents(remoteViews: RemoteViews) {
        try {
        // 50个跳转点，每2%一个，精度更高
        val pcts = FloatArray(51) { it * 0.02f }
        val ids = intArrayOf(
            R.id.btn_seek_0, R.id.btn_seek_2, R.id.btn_seek_4, R.id.btn_seek_6, R.id.btn_seek_8,
            R.id.btn_seek_10, R.id.btn_seek_12, R.id.btn_seek_14, R.id.btn_seek_16, R.id.btn_seek_18,
            R.id.btn_seek_20, R.id.btn_seek_22, R.id.btn_seek_24, R.id.btn_seek_26, R.id.btn_seek_28,
            R.id.btn_seek_30, R.id.btn_seek_32, R.id.btn_seek_34, R.id.btn_seek_36, R.id.btn_seek_38,
            R.id.btn_seek_40, R.id.btn_seek_42, R.id.btn_seek_44, R.id.btn_seek_46, R.id.btn_seek_48,
            R.id.btn_seek_50, R.id.btn_seek_52, R.id.btn_seek_54, R.id.btn_seek_56, R.id.btn_seek_58,
            R.id.btn_seek_60, R.id.btn_seek_62, R.id.btn_seek_64, R.id.btn_seek_66, R.id.btn_seek_68,
            R.id.btn_seek_70, R.id.btn_seek_72, R.id.btn_seek_74, R.id.btn_seek_76, R.id.btn_seek_78,
            R.id.btn_seek_80, R.id.btn_seek_82, R.id.btn_seek_84, R.id.btn_seek_86, R.id.btn_seek_88,
            R.id.btn_seek_90, R.id.btn_seek_92, R.id.btn_seek_94, R.id.btn_seek_96, R.id.btn_seek_98,
            R.id.btn_seek_100
        )
        for (i in pcts.indices) {
            val pi = PendingIntent.getService(this, 20 + i,
                Intent(this, RadioPlaybackService::class.java).apply {
                    action = ACTION_SEEK_PCT; putExtra(EXTRA_SEEK_PCT, pcts[i])
                }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            remoteViews.setOnClickPendingIntent(ids[i], pi)
        }
        } catch (_: Exception) {}
    }

    private fun formatTimeNotif(seconds: Int): String {
        // v2.4.91: Support hours for content longer than 60 minutes
        val hours = seconds / 3600
        val minutes = (seconds % 3600) / 60
        val secs = seconds % 60
        return if (hours > 0) {
            String.format("%d:%02d:%02d", hours, minutes, secs)
        } else {
            String.format("%02d:%02d", minutes, secs)
        }
    }

    private fun loadSettings() {
        val prefMgr = PreferenceManager(this)
        val settings: AppSettings = prefMgr.loadSettings()
        continuousPlay = settings.continuousPlay
        savePlaybackPosition = settings.savePlaybackPosition
        // 从 radio_app_settings 读取（与 AppSettings.save() 和热切换监听器使用同一文件）
        val appPrefs = getSharedPreferences("radio_app_settings", Context.MODE_PRIVATE)
        notificationStyle = appPrefs.getString("notification_style", "compact") ?: "compact"
        skipSeconds = appPrefs.getInt("skip_seconds", 15)
        Log.d(TAG, "loadSettings: raw skip_seconds from prefs = ${appPrefs.getInt("skip_seconds", -1)}")
        // 强制迁移：旧版本残留值5必须覆盖为15
        if (skipSeconds == 5) {
            skipSeconds = 15
            appPrefs.edit().putInt("skip_seconds", 15).apply()
            // 同时清理所有可能的旧pref文件
            try {
                getSharedPreferences("radio_app_prefs", Context.MODE_PRIVATE)
                    .edit().putInt("skip_seconds", 15).apply()
            } catch (_: Exception) {}
            Log.w(TAG, "loadSettings: FORCED migration skip_seconds 5→15")
        }
        Log.d(TAG, "loadSettings: final skipSeconds=$skipSeconds, notificationStyle=$notificationStyle")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        intent?.action?.let { action ->
            when (action) {
                ACTION_PLAY -> play()
                ACTION_PAUSE -> pause()
                ACTION_STOP -> stop()
                ACTION_PREV_SEGMENT -> jumpToPrevSegment()
                ACTION_NEXT_SEGMENT -> jumpToNextSegment()
                ACTION_REWIND -> skipBackward()
                ACTION_FORWARD -> skipForward()
                ACTION_PREV_EPISODE -> notifyPrevEpisode()
                ACTION_NEXT_EPISODE -> notifyNextEpisode()
                ACTION_SEEK_PCT -> {
                    val pct = intent.getFloatExtra(EXTRA_SEEK_PCT, 0f)
                    seekToPercent(pct)
                }
                ACTION_SEEK_SEC -> {
                    val sec = intent.getIntExtra(EXTRA_SEEK_SEC, 0)
                    seekToSec(sec)
                }
                // v3.2.101: 设置页「立即测试延播」/「停止延播测试」
                // v3.2.102: 长按按钮 = 强制删除目标缓存并重新下载（验证 A 下载链路）
                ACTION_DELAY_TEST -> startDelayPlayTest(intent.getBooleanExtra(EXTRA_DELAY_TEST_FORCE, false))
                ACTION_DELAY_TEST_STOP -> stopDelayPlayTest()
                // v3.2.120: 长按菜单「立即缓存此节目」
                ACTION_CACHE_EPISODE_NOW -> cacheEpisodeNow(intent.getStringExtra(EXTRA_EPISODE_JSON))
                // v3.2.121: 长按菜单「缓存 5 分钟」
                ACTION_CACHE_EPISODE_PARTIAL_NOW -> cacheEpisodePartialNow(intent.getStringExtra(EXTRA_EPISODE_JSON))
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // 保存当前播放位置，防止服务被意外杀死后位置丢失
        saveCurrentPosition()
        // 用户从最近任务划掉应用时，确保服务不被杀死
        // 如果正在播放，重新启动前台通知
        if (playbackStarted || cachedIsPlaying) {
            Log.d(TAG, "onTaskRemoved: playback is active, keeping service alive")
            val notification = buildNotification()
            isForegroundService = true  // [v2.0.77] mark as foreground
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }
    }

    private fun seekToPercent(pct: Float) {
        if (isLive || !prepared) return
        val dur = cachedDuration
        if (dur <= 0) return
        // v2.4.179: Manual seek breaks the segment-button chain.
        lastSegmentNavTarget = -1L
        // v3.2.82-fix: 进度条 seek 同样移出主线程（拖动进度条是"跳转进度卡顿"的主要入口）
        val pctTarget = (dur * pct).toLong()
        playerSeekTo(pctTarget)
        notifyNotification()
    }

    private fun seekToSec(sec: Int) {
        if (isLive || !prepared) return
        // v2.4.179: Manual seek breaks the segment-button chain.
        lastSegmentNavTarget = -1L
        // v3.2.82-fix: 秒级跳转同样移出主线程
        val secTarget = (sec * 1000L).coerceAtLeast(0)
        playerSeekTo(secTarget)
        notifyNotification()
    }

    private fun requestAudioFocus(): Boolean {
        val am = audioManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setWillPauseWhenDucked(false)
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener(this).build()
            audioFocusRequest = request
            am.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(this, AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && audioFocusRequest != null) {
            am.abandonAudioFocusRequest(audioFocusRequest!!)
        } else {
            @Suppress("DEPRECATION") am.abandonAudioFocus(this)
        }
    }

    // [v2.0.72] Issue 7 Fix: Audio focus debounce to prevent rapid pause/resume cycles
    // when other apps (notifications, short videos) repeatedly grab/release focus.
    // [v2.0.74] Initialize to currentTimeMillis to avoid timeSinceLast overflow (was 0, causing ~56 year values)
    private var lastAudioFocusChangeTime = System.currentTimeMillis()
    private var pendingAudioFocusResume = false
    private val audioFocusHandler = Handler(Looper.getMainLooper())
    private val audioFocusResumeRunnable = Runnable {
        // [v2.0.74] Issue 6/7 Fix: Only resume for TRANSIENT loss, not PERMANENT.
        // Permanent loss (Pinduoduo video) requires user to manually press play.
        if (pendingAudioFocusResume && pausedByAudioFocus && !userPaused && audioFocusLossType == FOCUS_LOSS_TRANSIENT) {
            writeServiceLog("audiofocus", " debounce: executing delayed resume after TRANSIENT loss")
            pendingAudioFocusResume = false
            pausedByAudioFocus = false
            audioFocusLossType = FOCUS_LOSS_NONE
            runOnPlayerThread { player?.volume = 1.0f }
            play()
        } else {
            writeServiceLog("audiofocus", " debounce: NOT resuming (pending=$pendingAudioFocusResume, pausedByAF=$pausedByAudioFocus, userPaused=$userPaused, lossType=$audioFocusLossType)")
            pendingAudioFocusResume = false
            // If ducked, restore volume
            if (audioFocusLossType == FOCUS_LOSS_DUCK) {
                runOnPlayerThread { player?.volume = 1.0f }
                audioFocusLossType = FOCUS_LOSS_NONE
                pausedByAudioFocus = false
            }
        }
    }

    override fun onAudioFocusChange(focusChange: Int) {
        val now = System.currentTimeMillis()
        val timeSinceLastChange = now - lastAudioFocusChangeTime
        lastAudioFocusChangeTime = now
        writeServiceLog("audiofocus", " onAudioFocusChange: $focusChange (${focusChangeToString(focusChange)}), timeSinceLast=${timeSinceLastChange}ms, userPaused=$userPaused, pausedByAudioFocus=$pausedByAudioFocus, lossType=$audioFocusLossType, isPlaying=${cachedIsPlaying}, playbackStarted=$playbackStarted")
        when (focusChange) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                // Cancel any pending debounced resume and probing
                audioFocusHandler.removeCallbacks(audioFocusResumeRunnable)
                audioFocusHandler.removeCallbacks(permanentLossRecoveryRunnable)
                smartResumeRunning = false; audioFocusHandler.removeCallbacks(smartResumeRunnable)
                audioFocusHandler.removeCallbacks(focusProbeRunnable)  // [v2.0.77] stop probing
                focusRecoveryAttempts = 0

                // [v2.0.74] Issue 6/7 Fix: Handle based on loss type
                when (audioFocusLossType) {
                    FOCUS_LOSS_DUCK -> {
                        // Ducking: just restore volume, no resume needed (we never paused)
                        runOnPlayerThread { player?.volume = 1.0f }
                        writeServiceLog("audiofocus", " AUDIOFOCUS_GAIN: restoring volume from duck, NOT resuming (was just ducked)")
                        pausedByAudioFocus = false
                        audioFocusLossType = FOCUS_LOSS_NONE
                        pendingAudioFocusResume = false
                        return
                    }
                    FOCUS_LOSS_PERMANENT -> {
                        // Permanent loss (Pinduoduo/Douyin video): try auto-resume on GAIN for 60s.
                        // Many Chinese apps incorrectly use AUDIOFOCUS_GAIN instead of GAIN_TRANSIENT.
                        // If GAIN arrives within 60s, resume. After 60s, give up and require manual play.
                        runOnPlayerThread { player?.volume = 1.0f }
                        if (pausedByAudioFocus && !userPaused) {
                            writeServiceLog("audiofocus", " AUDIOFOCUS_GAIN: PERMANENT loss ended within 60s, auto-resuming (app like Pinduoduo used permanent focus incorrectly)")
                            pausedByAudioFocus = false
                            audioFocusLossType = FOCUS_LOSS_NONE
                            audioFocusHandler.removeCallbacks(permanentLossRecoveryRunnable)
                            smartResumeRunning = false; audioFocusHandler.removeCallbacks(smartResumeRunnable)
                            play()
                        } else {
                            writeServiceLog("audiofocus", " AUDIOFOCUS_GAIN: PERMANENT loss ended but not resuming (pausedByAF=$pausedByAudioFocus, userPaused=$userPaused)")
                            audioFocusLossType = FOCUS_LOSS_NONE
                            pausedByAudioFocus = false
                        }
                        return
                    }
                    FOCUS_LOSS_TRANSIENT -> {
                        // Transient loss (navigation, call): debounced resume
                        if (pausedByAudioFocus && !userPaused) {
                            pendingAudioFocusResume = true
                            audioFocusHandler.postDelayed(audioFocusResumeRunnable, 300)
                            writeServiceLog("audiofocus", " AUDIOFOCUS_GAIN: scheduling debounced resume in 300ms (TRANSIENT loss)")
                        } else {
                            writeServiceLog("audiofocus", " AUDIOFOCUS_GAIN: TRANSIENT loss ended but not resuming (pausedByAF=$pausedByAudioFocus, userPaused=$userPaused)")
                            audioFocusLossType = FOCUS_LOSS_NONE
                        }
                        return
                    }
                    else -> {
                        // No recorded loss: check if we're playing and restore volume
                        runOnPlayerThread { player?.volume = 1.0f }
                        if (cachedIsPlaying && !userPaused) {
                            writeServiceLog("audiofocus", " AUDIOFOCUS_GAIN: already playing, restoring volume")
                        } else if (!userPaused && !playbackInitializing && playbackStarted) {
                            writeServiceLog("audiofocus", " AUDIOFOCUS_GAIN: no loss recorded but not playing, attempting resume")
                            play()
                        } else {
                            writeServiceLog("audiofocus", " AUDIOFOCUS_GAIN: no action needed (userPaused=$userPaused, initializing=$playbackInitializing)")
                        }
                    }
                }
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                // Permanent focus loss (Pinduoduo/Douyin video playing long-form content)
                audioFocusHandler.removeCallbacks(audioFocusResumeRunnable)
                audioFocusHandler.removeCallbacks(permanentLossRecoveryRunnable)
                smartResumeRunning = false; audioFocusHandler.removeCallbacks(smartResumeRunnable)
                audioFocusHandler.removeCallbacks(focusProbeRunnable)  // [v2.0.77] cancel any prior probe
                focusRecoveryAttempts = 0
                pendingAudioFocusResume = false
                audioFocusLossType = FOCUS_LOSS_PERMANENT
                if (!userPaused && playbackStarted) {
                    pausedByAudioFocus = true
                    // [v2.1.2] Read detection interval from settings (default 5s, was hardcoded 15s)
                    try {
                        val settings = AppSettings.getInstance(this@RadioPlaybackService)
                        smartResumePollMs = settings.pinduoduoDetectionInterval.toLong() * 1000
                    } catch (_: Exception) { smartResumePollMs = 5000L }
                    writeServiceLog("audiofocus", " AUDIOFOCUS_LOSS (PERMANENT): pausing, starting smart resume polling every ${smartResumePollMs/1000}s")
                    pause(userInitiated = false)
                    // [v2.0.88] Issue 3 Fix: Start smart resume polling.
                    // Instead of waiting passively for GAIN, actively check if other
                    // apps stopped playing, then re-request focus.
                    smartResumeRunning = true
                    audioFocusHandler.postDelayed(smartResumeRunnable, smartResumePollMs)
                } else {
                    writeServiceLog("audiofocus", " AUDIOFOCUS_LOSS (PERMANENT): not pausing (userPaused=$userPaused, playbackStarted=$playbackStarted)")
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                // Temporary loss (navigation voice, phone call, notification sound with audio)
                audioFocusHandler.removeCallbacks(audioFocusResumeRunnable)
                audioFocusHandler.removeCallbacks(focusProbeRunnable)  // [v2.0.77] cancel probe
                focusRecoveryAttempts = 0
                pendingAudioFocusResume = false
                audioFocusLossType = FOCUS_LOSS_TRANSIENT
                if (!userPaused && playbackStarted && cachedIsPlaying) {
                    pausedByAudioFocus = true
                    writeServiceLog("audiofocus", " AUDIOFOCUS_LOSS_TRANSIENT: pausing for transient interruption (navigation/call), will auto-resume")
                    pause(userInitiated = false)
                } else if (!userPaused && playbackStarted) {
                    // Player is buffering or preparing, mark flag but don't force pause
                    pausedByAudioFocus = true
                    writeServiceLog("audiofocus", " AUDIOFOCUS_LOSS_TRANSIENT: player not playing (buffering?), marking flag for resume")
                } else {
                    writeServiceLog("audiofocus", " AUDIOFOCUS_LOSS_TRANSIENT: not pausing (userPaused=$userPaused, playbackStarted=$playbackStarted)")
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                // Short audio chime (navigation turn indicator, notification beep)
                // [v2.0.74] Issue 7 Fix: ONLY duck, do NOT pause or set pausedByAudioFocus.
                // Previous bug: this was grouped with LOSS_TRANSIENT and incorrectly set
                // pausedByAudioFocus=true even though we only ducked, causing state mismatch.
                audioFocusHandler.removeCallbacks(audioFocusResumeRunnable)
                pendingAudioFocusResume = false
                audioFocusLossType = FOCUS_LOSS_DUCK
                runOnPlayerThread { player?.volume = 0.2f }
                writeServiceLog("audiofocus", " AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK: ducking volume to 20% (no pause, will restore on GAIN)")
            }
        }
    }

    private fun focusChangeToString(fc: Int): String = when (fc) {
        AudioManager.AUDIOFOCUS_GAIN -> "GAIN"
        AudioManager.AUDIOFOCUS_LOSS -> "LOSS"
        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> "LOSS_TRANSIENT"
        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> "LOSS_TRANSIENT_CAN_DUCK"
        else -> "UNKNOWN($fc)"
    }

    fun playStation(station: RadioStation) {
        Log.d(TAG, "playStation called: ${station.name}, playbackStarted before: $playbackStarted, url=${station.streamUrl}")
        currentStation = station; currentEpisode = null; isLive = true
        prepared = false; currentStreamUrl = station.streamUrl ?: ""
        currentPlaybackUri = currentStreamUrl
        currentPlayingUrl = currentStreamUrl
        playbackStarted = true
        userPaused = false // Starting new playback, not user-paused
        errorRetryCount = 0; isRetrying = false; stopAutoSkipCheck()
        // [v2.3.1] Cancel pending retry from previous failed playback (null-safe)
        retryRunnable?.let { retryHandler?.removeCallbacks(it) }
        retryRunnable = null
        playbackInitializing = false
        episodeSwitching = false
        positionRestoreRequested = false
        downloadProgressPct = 0; downloadDoneBytes = 0; downloadTotalBytes = 0
        ensurePlayerInitialized()
        try {
            runOnPlayerThread {
                player?.let {
                    // v3.1.119: 移除 stop() + clearMediaItems()，与 playEpisode 的 v2.4.108 修复保持一致。
                    // stop() 将播放器置入 STATE_IDLE，后续 prepare() 可能失效导致直播卡死。
                    // setMediaItem() 会自动替换之前的媒体项，无需先 clearMediaItems()。
                    it.playWhenReady = true
                    it.setMediaItem(MediaItem.fromUri(currentPlaybackUri))
                    it.prepare()
                }
            }
            notificationTitle = station.name; notificationSubText = "[直播]"
            notificationDate = ""; notificationTimeRange = ""; notificationPlaying = true
            requestAudioFocus(); notifyNotification()
            updateMediaSessionState()
        } catch (e: Exception) { Log.e(TAG, "playStation failed", e) }
    }

    /**
     * v2.4.148: Enrich an Episode object with metadata from the pre-cached episode_info table.
     * This ensures the notification shows title/date/time even when offline or the caller's
     * Episode object was created from a minimal intent/extra without full metadata.
     */
    private fun enrichEpisodeFromDbIfNeeded(episode: Episode): Episode {
        if (episode.id.isNullOrBlank()) return episode
        val hasTitle = !episode.title.isNullOrBlank()
        val hasBroadcastAt = !episode.broadcastAt.isNullOrBlank()
        val hasDuration = episode.duration > 0
        val hasTimeRange = episode.startTime > 0 && episode.endTime > 0
        if (hasTitle && hasBroadcastAt && hasDuration && hasTimeRange) return episode
        try {
            val dbHelper = com.radio.app.database.RadioDatabaseHelper.getInstance(this)
            val cached = dbHelper.getEpisodeInfo(episode.id) ?: return episode
            val merged = episode.copy()
            // v3.1.212-fix: 只要原始episode标题为空，就用数据库中的值覆盖，不管数据库中值是否为空
            // 根因：如果数据库中title已经是空字符串（而非null），!cached.title.isNullOrBlank()为false，
            // 导致即使原始episode标题为空也不会覆盖，最终结果仍然是空。
            if (episode.title.isNullOrBlank()) {
                merged.title = cached.title
            }
            if (episode.broadcastAt.isNullOrBlank()) {
                merged.broadcastAt = cached.broadcastAt
            }
            if (episode.duration <= 0) {
                merged.duration = cached.duration
            }
            if (episode.startTime <= 0) {
                merged.startTime = cached.startTime
            }
            // v3.1.207-fix: 如果DB中的startTime也为0，尝试从broadcastAt解析
            if (merged.startTime <= 0 && !merged.broadcastAt.isNullOrBlank()) {
                try {
                    val sdf = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.getDefault())
                    sdf.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
                    val parsedTime = sdf.parse(merged.broadcastAt)?.time ?: 0L
                    if (parsedTime > 0) merged.startTime = parsedTime
                } catch (_: Exception) {}
            }
            if (episode.endTime <= 0) {
                merged.endTime = cached.endTime
            }
            if (episode.audioUrl.isNullOrBlank()) {
                merged.audioUrl = cached.audioUrl
            }
            writeServiceLog("notification", " enrichEpisodeFromDb: episode=${episode.id}, filledTitle=${!hasTitle && !merged.title.isNullOrBlank()}, filledBroadcast=${!hasBroadcastAt && !merged.broadcastAt.isNullOrBlank()}, filledTimeRange=${!hasTimeRange && merged.startTime > 0 && merged.endTime > 0}")
            return merged
        } catch (e: Exception) {
            writeServiceLog("notification", " enrichEpisodeFromDb failed: ${e.message}")
            return episode
        }
    }

    fun playEpisode(
        episode: Episode?,
        live: Boolean,
        startPositionMs: Long = -1L,
        trustExplicitStartPos: Boolean = false,  // v3.1.229-fix: 用户显式指定位置(如历史点击)时信任传入值，跳过prefs覆盖
        delayPlay: Boolean = false,  // v3.2.93: 本次切换是延播 5 分钟启动（不重建/推动播放计划）
        skipHistory: Boolean = false  // v3.2.101: 延播测试切换不写播放历史（避免测试污染真实数据）
    ) {
        // [v2.3.2] Null-safety: episode can be null in rare race conditions
        if (episode == null) {
            Log.e(TAG, "playEpisode: episode is NULL, ignoring")
            writeServiceLog("playback", "playEpisode: episode is NULL, ignoring")
            return
        }
        // v3.2.93: 任何节目切换都取消进行中的延播 5 分钟定时器；
        // 仅当本次切换本身是延播启动时才保持延播状态（用于跳过播放计划重建、标记延播专用缓存）
        delayPlayRunnable?.let { delayPlayHandler.removeCallbacks(it) }
        delayPlayRunnable = null
        delayPlayActive = delayPlay
        val previousDelayPlayEpisodeId = delayPlayEpisodeId

        // v2.4.106: Force-save current episode's position BEFORE switching.
        // Previously, position was only saved by periodic timer (every 5s) and
        // on pause. If user switches episodes quickly, the current episode's
        // position might not be saved, causing progress to be lost.
        if (currentEpisode != null && currentEpisode?.id != episode.id) {
            val oldEp = currentEpisode!!
            val oldPos = getCurrentPosition()
            if (!previousDelayPlayEpisodeId.isNullOrBlank() && oldEp.id == previousDelayPlayEpisodeId) {
                // v3.2.93: 延播节目不写播放进度（历史保留），避免把约 5:00 的进度写回后下次从此续播
                writeServiceLog("playback", " playEpisode: SKIP force-save for delay-play episode ${oldEp.id} (pos=$oldPos)")
            } else if (oldPos > 1000 && oldEp.id?.isNotBlank() == true) {
                // v2.4.121: Removed forward delta check (was staleDelta > 120000).
                // The 120s threshold was rejecting valid positions after 2 min of playback.
                val staleDelta = if (episodeStartPos > 0) oldPos - episodeStartPos else 0
                // v2.4.129: Re-introduce forward delta check with time-based filtering.
                // The old 120s fixed threshold rejected valid positions after 2 min of playback.
                // New approach: only reject if the delta is impossibly large for the elapsed time.
                // E.g., if episode started 5 seconds ago at pos=591736, but oldPos=2186681
                // (delta=1594945ms = 26 min), it's impossible to play 26 min in 5 seconds.
                // Formula: max reasonable delta = elapsed_time + 10s buffer (for seek + processing)
                val elapsedMs = System.currentTimeMillis() - episodeStartTimeMs
                val maxReasonableDelta = elapsedMs + 10000  // 10s buffer
                if (staleDelta < -5000) {
                    writeServiceLog("playback", " playEpisode: force-saved REJECTED (oldPos=$oldPos vs episodeStartPos=$episodeStartPos, delta=${staleDelta}ms, position went backward) for oldEpId=${oldEp.id}")
                } else if (staleDelta > maxReasonableDelta && episodeStartTimeMs > 0) {
                    // v2.4.129: Position is impossibly far ahead of start position.
                    // This is leaked from the previous episode — don't save it.
                    writeServiceLog("playback", " playEpisode: force-saved REJECTED (oldPos=$oldPos vs episodeStartPos=$episodeStartPos, delta=${staleDelta}ms > maxReasonable=${maxReasonableDelta}ms, elapsed=${elapsedMs}ms, likely leaked position) for oldEpId=${oldEp.id}")
                    // Keep existing saved position — don't overwrite with leaked value
                } else {
                    getSharedPreferences("playback_positions", MODE_PRIVATE)
                        .edit().putLong(oldEp.id!!, oldPos).apply()
                    writeServiceLog("playback", " playEpisode: force-saved pos=$oldPos for oldEpId=${oldEp.id} before switching to ${episode.id}")
                }
            }
            // v2.4.108: episodeSwitching flag (set above) now blocks saveCurrentPosition
            // until STATE_READY fires for the new episode. No need for lastPositionRestoreTime.
        }
        // v3.2.93: 切离延播节目后解除标记——该节目将来被正常播放时仍可正常保存进度
        if (!previousDelayPlayEpisodeId.isNullOrBlank() && previousDelayPlayEpisodeId != episode.id) {
            delayPlayEpisodeId = null
        }

        // v2.4.125: Shadow the parameter with a mutable local var so we can verify and adjust it.
        var startPositionMs = startPositionMs

        // v2.4.133: Implement user's exact logic:
        // 1. If startPositionMs < 0 (not specified), ALWAYS read saved position from SharedPreferences
        // 2. If saved position found, use it
        // 3. If no saved position, start from 0
        // This replaces the v2.4.125 verification check which was rejecting legitimate saved positions.
        val epIdForCheck = episode.id ?: ""
        if (epIdForCheck.isNotBlank()) {
            val newEpSavedPos = getSharedPreferences("playback_positions", MODE_PRIVATE)
                .getLong(epIdForCheck, -1L)
            if (startPositionMs < 0) {
                // No start position specified by caller — load from saved
                if (newEpSavedPos > 0) {
                    startPositionMs = newEpSavedPos
                    writeServiceLog("playback", " playEpisode: loaded savedPos=$newEpSavedPos for $epIdForCheck from SharedPreferences")
                } else {
                    writeServiceLog("playback", " playEpisode: no savedPos for $epIdForCheck, starting from 0")
                }
            } else if (!trustExplicitStartPos && startPositionMs > 30000 && newEpSavedPos > 0) {
                // Caller specified a start position > 30s. Verify it matches saved position.
                // If difference > 5min, it's likely an old episode position leaking through.
                // v3.1.229-fix: 当调用方显式指定位置(trustExplicitStartPos=true，如播放历史点击)时，
                // 不再用 playback_positions prefs 里的旧值覆盖传入位置——历史中的 lastPosition
                // 就是用户期望恢复的进度，覆盖会导致"载入更早进度/不载入进度"。
                val delta = startPositionMs - newEpSavedPos
                if (delta > 300000) {
                    writeServiceLog("playback", " playEpisode: REJECTED startPos=$startPositionMs for $epIdForCheck (savedPos=$newEpSavedPos, delta=${delta}ms > 5min), using savedPos=$newEpSavedPos instead")
                    startPositionMs = newEpSavedPos
                }
            }
        }
        val epTitle = try { episode.title ?: "unknown" } catch (_: Exception) { "unknown" }
        val epAudioUrl = try { episode.audioUrl ?: "" } catch (_: Exception) { "" }
        Log.d(TAG, "playEpisode called: $epTitle, playbackStarted before: $playbackStarted, prepared=$prepared, url=$epAudioUrl, startPositionMs=$startPositionMs")
        if (epAudioUrl.isEmpty()) {
            Log.e(TAG, "playEpisode: episode audioUrl is empty, ignoring")
            writeServiceLog("playback", "playEpisode: audioUrl is empty for $epTitle")
            try { callback?.onError("节目音频URL为空") } catch (_: Exception) {}
            return
        }

        // [v2.0.73] Issue 1 Fix: 防抖——500ms内同一节目的重复调用跳过
        // v3.1.146-fix: 移除防抖，快速切换节目时不应丢弃调用
        // (保留epId和时间记录，供其他逻辑使用)
        // [v2.0.91] Reset skip protection state on new episode
        val now = System.currentTimeMillis()
        lastEpisodeStartTime = now
        skipRequestCount = 0
        if (now >= skipCircuitBreakerUntil) {
            skipCircuitBreakerUntil = 0L
        }
        consecutiveBackwardSkips = 0
        firstBackwardSkipWindowStart = now
        val epId = episode.id ?: ""
        lastPlayEpisodeEpisodeId = epId
        lastPlayEpisodeTime = now

        // [v2.0.69] Issue 1 Fix: Only preserve position when the service was actually running
        // (playbackStarted=true). When the service was killed (playbackStarted=false),
        // authoritativePosition is stale from the old service instance and must NOT be used.
        // The player will be recreated and seek to startPositionMs instead.
        val isSameEpisode = currentEpisode != null && currentEpisode?.id == episode.id
        val wasServiceRunning = playbackStarted
        val preservedPosition = if (isSameEpisode && wasServiceRunning && authoritativePosition > 0) {
            Log.d(TAG, "playEpisode: same episode, service running, preserving authoritativePosition=$authoritativePosition")
            authoritativePosition
        } else -1L
        if (isSameEpisode && !wasServiceRunning) {
            Log.d(TAG, "playEpisode: same episode but service was killed, NOT preserving stale authoritativePosition=$authoritativePosition, will use startPositionMs=$startPositionMs")
        }

        // v2.4.148: When offline or the Episode object lacks metadata, enrich it from the
        // pre-cached episode_info table so the notification always shows title/date/time.
        var episode = enrichEpisodeFromDbIfNeeded(episode)
        currentEpisode = episode; currentStation = null; isLive = live
        // v3.1.246-fix: 就地写入播放历史，避免依赖 PlayerActivity 前台广播。
        // 根因：连续播放/后台自动切集时 UI 播放页可能已回收或未注册广播接收器，
        // 导致自动连播进入的节目不进播放历史（BROADCAST_EPISODE_CHANGED 未被接收）。
        // playEpisode 是所有播放路径（手动/续播/上一集下一集/自动连播/跨天）的唯一入口，
        // 在此切集时写历史即可保证后台连播的每一集都被记录。仅当真正切换节目时记录。
        if (!isSameEpisode && !skipHistory) {
            val historyPos = if (startPositionMs >= 0) startPositionMs else 0L
            try {
                PlayHistoryUtils.recordHistory(this, episode, historyPos)
                writeServiceLog("notification", "playEpisode: history recorded for ${episode.id} (title=${episode.title}, pos=$historyPos)")
            } catch (e: Exception) {
                Log.w(TAG, "recordHistory failed on episode switch", e)
            }
        }
        // v3.1.179-fix: 立即同步加载当前节目的分段到内存，消除异步竞态条件
        // 根因：之前updatePlaybackSchedule异步加载，如果getSegmentList()提前被调用（如分段导航），
        // 会因为voiceSegments为空回退到生成15分钟固定分段。畅行早高峰是跨天第一个节目，最容易触发。
        val loadedSync = loadEpisodeSegmentsFromDb(currentEpisode)
        val segCount = episode.voiceSegments.size
        writeServiceLog("segment", "playEpisode: sync loaded segments for current ep=$epId ($epTitle), loaded=$loadedSync, segmentCount=$segCount")
        // v3.1.136: 切换到新节目时重置末尾seek标志
        // v3.1.138: 同时重置userSeekOnCurrentEpisode，允许新节目正常auto-play
        lastUserSeekNearEnd = false
        userSeekOnCurrentEpisode = false
        prepared = false; errorRetryCount = 0; isRetrying = false
        // [v2.3.1] Cancel any pending retry from previous failed episode (null-safe)
        retryRunnable?.let { retryHandler?.removeCallbacks(it) }
        retryRunnable = null
        // [v2.3.1] Reset all state flags that could block new playback
        playbackInitializing = false
        episodeSwitching = !isSameEpisode
        // [v2.0.75] Issue 5 Fix: When switching to a DIFFERENT episode (cross-day), reset
        // authoritativePosition to startPositionMs (or 0) so notification doesn't show old episode's
        // position (1028s) on the new episode. v2.0.74 logs showed pos=1028118 from old episode
        // appearing on new episode immediately after cross-day switch.
        if (!isSameEpisode) {
            authoritativePosition = if (startPositionMs >= 0) startPositionMs else 0L
            maxKnownPosition = authoritativePosition
            // v2.4.116: Save the episode start position for continuous stale-position validation.
            // Unlike lastPositionRestoreTime (10s window), episodeStartPos is ALWAYS checked in
            // getCurrentPosition() to reject rawPos values that are far behind the start position
            // (indicating they come from the old episode leaking through ExoPlayer).
            episodeStartPos = if (startPositionMs >= 0) startPositionMs else 0L
            // v2.4.129: Record when this episode started
            episodeStartTimeMs = System.currentTimeMillis()
            // v2.4.116: Reset stale position rejection counter for new episode
            stalePosRejectCount = 0
            // [v2.0.92] Reset lastValidDurationMs to prevent getSafeDuration() from returning
            // the old episode's duration during the transition window, which causes the
            // notification progress bar to show 100% (old pos / old dur).
            lastValidDurationMs = 0L
            writeServiceLog("notification", "[v2.0.75-PROGRESS] episode switch: reset pos to $authoritativePosition, lastValidDur=0 for new ep=${episode.id}")
        }
        // [v2.0.72] Issue 5 Fix: Reset notification state on new episode to prevent
        // stale position/title from previous episode showing in notification bar.
        lastNotifiedPosition = -1L
        // v2.4.117: Don't reset lastNotificationContentHash — forceNotificationUpdate=true is sufficient.
        // Resetting the hash destroys dedup state, causing duplicate notifications during episode switch.
        forceNotificationUpdate = true
        // [v2.4.6] Reset stuck-at-end detection for new episode
        stuckAtEndSince = 0L
        stuckAtEndPos = 0L
        // [v2.0.69] Issue 1 Fix: When service was killed (preservedPosition=-1), use startPositionMs
        // as authoritative position. This is the actual position the player will seek to.
        // Old v2.0.68 code always used preservedPosition for same episode, but when service was killed,
        // preservedPosition is stale and the player actually seeks to startPositionMs.
        // [v2.0.62] Issue 1 Fix (PowerAmp approach): Initialize authoritative position
        if (preservedPosition >= 0) {
            // Same episode, service still running: preserve current position (just resume)
            Log.d(TAG, "playEpisode: same episode, service running, using preservedPosition=$preservedPosition")
            authoritativePosition = preservedPosition
            maxKnownPosition = preservedPosition
            seekTargetPosition = preservedPosition
            isSeekingToPosition = true
        } else if (startPositionMs >= 0) {
            // Service was killed or different episode with saved position: use saved position
            Log.d(TAG, "playEpisode: using startPositionMs=$startPositionMs as authoritativePosition")
            authoritativePosition = startPositionMs
            maxKnownPosition = startPositionMs
            seekTargetPosition = startPositionMs
            isSeekingToPosition = true
        } else {
            authoritativePosition = 0L
            maxKnownPosition = 0L
            seekTargetPosition = 0L
            isSeekingToPosition = false
        }
        userPaused = false // Starting new playback, not user-paused
        // v2.4.139: A newly started episode must show the playing state. If a previous
        // pause() set pauseConfirmedUntil, the notification would incorrectly show "已暂停"
        // for up to 2 seconds even though playback has moved on to a new episode.
        pauseConfirmedUntil = 0L
        stopAutoSkipCheck()
        if (startPositionMs >= 0) {
            // 位置恢复通过 prepare 前 seek 完成
            positionRestoreRequested = true  // 标记，STATE_READY 时清除 pendingStartPosition
            pendingStartPosition = startPositionMs
        } else {
            pendingStartPosition = -1L
            positionRestoreRequested = false
        }
        downloadProgressPct = 0; downloadDoneBytes = 0; downloadTotalBytes = 0
        currentStreamUrl = episode.audioUrl ?: ""
        virtualStreamOffsetMs = 0L
        // v3.2.124: 虚拟节目切片缺失/损坏时允许"只做流式播放"——回退到源档 URL，并记下段内偏移；
        // 有本地切片时仍按普通缓存文件播放（getLocalCacheFile 按虚拟条目自己的文件名命中）。
        if (com.radio.app.utils.VirtualSchedule.isVirtualEpisode(episode) &&
            getLocalCacheFile(currentStreamUrl) == null
        ) {
            val plan = com.radio.app.utils.VirtualSchedule.resolveStreamingPlan(this, episode)
            if (plan != null) {
                currentStreamUrl = plan.first
                virtualStreamOffsetMs = plan.second
                writeServiceLog(
                    "playback",
                    " playEpisode: 虚拟节目无本地切片，回退源档流式播放 ep=${episode.id} url=${plan.first} offset=${plan.second}ms"
                )
            }
        }
        currentPlayingUrl = currentStreamUrl
        // v2.4.144: Prefer locally cached audio file for playback if available.
        val localCacheFile = getLocalCacheFile(currentStreamUrl)
        currentPlaybackUri = if (localCacheFile != null) {
            writeServiceLog("playback", " playEpisode: using local cache ${localCacheFile.absolutePath} (${localCacheFile.length()} bytes)")
            Uri.fromFile(localCacheFile).toString()
        } else {
            currentStreamUrl
        }
        playbackStarted = true
        playbackInitializing = true
        notificationTitle = episode.title; notificationSubText = "[回放]"
        notificationPlaying = true
        // Parse broadcastAt for date and time range
        notificationDate = ""
        notificationTimeRange = ""
        // v2.4.117: removed lastNotificationContentHash=0 — forceNotificationUpdate=true is sufficient
        forceNotificationUpdate = true  // Issue 3: bypass content hash check for next notification update
        precacheNotificationShown = false  // Reset for new episode
        // [v2.2.7] Don't reset lastPreCacheCheckTime to 0 on episode change.
        // This caused pre-cache to be re-triggered every time user switches episodes,
        // even within the 2-minute throttle window. The throttle will naturally allow
        // the next check after the window expires.

        // v2.4.155: Always use Asia/Shanghai timezone for notification date/time because
        // the schedule API returns timestamps in Shanghai time. Previous code used device
        // default timezone / raw epoch minutes, causing wrong hours when the device was not
        // in Shanghai time or when startTime/endTime were stored as epoch millis.
        val shanghaiTz = java.util.TimeZone.getTimeZone("Asia/Shanghai")
        val epStartMs = episode.startTime
        val epEndMs = episode.endTime
        if (epStartMs > 0 && epEndMs > epStartMs) {
            val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault()).apply { timeZone = shanghaiTz }
            val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).apply { timeZone = shanghaiTz }
            notificationTimeRange = "${timeFmt.format(Date(epStartMs))}-${timeFmt.format(Date(epEndMs))}"
            notificationDate = dateFmt.format(Date(epStartMs))
        } else if (episode.broadcastAt != null && episode.broadcastAt.length >= 16) {
            notificationDate = episode.broadcastAt.substring(0, 10) // "2024-06-04"
            val timePart = episode.broadcastAt.substring(11, 16) // "07:00"
            val durationMin = episode.duration / 60
            if (durationMin > 0) {
                val startHour = timePart.substring(0, 2).toIntOrNull() ?: 0
                val startMin = timePart.substring(3, 5).toIntOrNull() ?: 0
                val totalMin = startHour * 60 + startMin + durationMin
                val endHour = (totalMin / 60) % 24
                val endMin = totalMin % 60
                notificationTimeRange = "${timePart}-${String.format("%02d:%02d", endHour, endMin)}"
            } else {
                notificationTimeRange = timePart
            }
        }
        // [v2.0.72] Issue 5 Fix: Fallback: parse date/time from URL (e.g., sijiache_20240604_0700_0900.mp4)
        // v3.1.205: URL中解析的时间应优先于节目标称时间，因为URL对应实际音频文件起止范围
        // 而startTime/endTime/duration可能返回节目全长（含广告/片花），与实际音频时长不符。
        val url = episode.audioUrl ?: ""
        // 先检查URL是否能解析出date和timeRange
        var urlDate = ""
        var urlTimeRange = ""
        val dateMatch = Regex("(\\d{4})(\\d{2})(\\d{2})").find(url)
        if (dateMatch != null) {
            urlDate = "${dateMatch.groupValues[1]}-${dateMatch.groupValues[2]}-${dateMatch.groupValues[3]}"
        }
        val timeMatch = Regex("_(\\d{2})(\\d{2})_(\\d{2})(\\d{2})").find(url)
        if (timeMatch != null) {
            urlTimeRange = "${timeMatch.groupValues[1]}:${timeMatch.groupValues[2]}-${timeMatch.groupValues[3]}:${timeMatch.groupValues[4]}"
        }
        // 如果URL解析出更精确的时间范围，优先使用URL的
        if (urlTimeRange.isNotBlank()) {
            notificationTimeRange = urlTimeRange
        }
        if (urlDate.isNotBlank() && notificationDate.isBlank()) {
            notificationDate = urlDate
        }
        writeServiceLog("notification", "playEpisode: URL fallback date/time - date='$notificationDate', timeRange='$notificationTimeRange', url='${episode.audioUrl}'")
        writeServiceLog("notification", "playEpisode: final date/time - date='$notificationDate', timeRange='$notificationTimeRange'")
        writeNotifDetailLog("playEpisode: SET notificationTitle='$notificationTitle', notificationDate='$notificationDate', notificationTimeRange='$notificationTimeRange', episode=${episode.title}")
        // [Issue 5 Fix] 节目切换后立即刷新 MediaSession 元数据，确保通知栏显示新一集信息
        updateMediaSessionMetadata()
        val notification = updateNotification()
        // 立即推送前台通知，确保通知栏立即更新，不被进度轮询覆盖
        // [v2.0.77] Issue 6 Fix: Use notify() if already foreground
        if (!isForegroundService) {
            isForegroundService = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } else {
            try {
                (getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager)
                    .notify(NOTIFICATION_ID, notification)
            } catch (_: Exception) {}
        }
        writeServiceLog("notification", "playEpisode: title=${episode.title}, notificationTitle=$notificationTitle, notificationSubText=$notificationSubText, notificationDate=$notificationDate, updateNotification called")
        writeServiceLog("notification", "playEpisode: FULL subText='${buildNotificationSubText()}', notificationTitle='$notificationTitle', notificationDate='$notificationDate', notificationTimeRange='$notificationTimeRange'")
        // Broadcast to notify UI that episode changed
        try {
            val broadcastIntent = Intent(BROADCAST_EPISODE_CHANGED)
            broadcastIntent.putExtra("episode_title", episode.title)
            broadcastIntent.putExtra("episode_id", episode.id)
            broadcastIntent.setPackage(packageName)
            LocalBroadcastManager.getInstance(this).sendBroadcast(broadcastIntent)
        } catch (e: Exception) { Log.w(TAG, "Failed to broadcast episode change", e) }
        saveLastEpisode(episode)
        ensurePlayerInitialized()
        try {
            // v3.2.83: 主线程只更新恢复标志，Player 写操作全部投递到 Player 线程。
            if (startPositionMs >= 0) {
                positionRestoreRequested = false
                pendingStartPosition = -1L
                lastPositionRestoreTime = System.currentTimeMillis()
                writeServiceLog("playback", " playEpisode: setMediaItem+startPos($startPositionMs), prepared")
            }
            val uriToPlay = currentPlaybackUri
            val startPosToApply = startPositionMs
            runOnPlayerThread {
            player?.let {
                // v2.4.108: Remove stop() + clearMediaItems() which caused player stall.
                // stop() puts player in STATE_IDLE, and subsequent seekTo() doesn't
                // take effect. Instead, use setMediaItem(item, startPos) which sets
                // the start position BEFORE loading, so ExoPlayer seeks during
                // initial buffering rather than after.
                // setMediaItem() already replaces all previous items (no need for clearMediaItems).
                if (startPosToApply >= 0) {
                    it.playWhenReady = true
                    // v2.4.108: setMediaItem(item, startPos) 在加载前设置起始位置，比加载后再 seek 可靠。
                    it.setMediaItem(MediaItem.fromUri(uriToPlay), startPosToApply)
                    it.prepare()
                } else {
                    it.playWhenReady = true
                    it.setMediaItem(MediaItem.fromUri(uriToPlay))
                    it.prepare()
                }
            }
            }
            requestAudioFocus()
            updateMediaSessionState()
            startAutoSkipCheck()
            // [v2.1.4] If this was a cross-episode segment jump, seek to target segment
            onCrossEpisodeSwitchComplete()
        } catch (e: Exception) { Log.e(TAG, "playEpisode failed", e) }
        // Force immediate notification update
        // v2.4.117: removed lastNotificationContentHash=0 — forceNotificationUpdate=true is sufficient
        forceNotificationUpdate = true  // Issue 3: bypass content hash check
        notifyNotification()

        // v3.1.133: 节目切换后异步更新播放计划，预载下下个节目的分段和构建播放计划列表
        // v3.1.179-fix: 当前节目的分段已在 playEpisode 中同步加载（loadEpisodeSegmentsFromDb），
        // 不再依赖此异步调用。此异步调用仅用于预载下下个节目的分段和更新播放计划列表。
        // v3.2.4-fix: 同步构建播放计划列表（futurePlannedEpisodes），确保UI立即读到最新计划。
        // 根因：异步调用可能导致用户打开播放计划对话框时futurePlannedEpisodes还未更新，
        // 显示的是旧节目（前一次切换）的计划列表。同步构建后，用户每次切歌都能看到正确计划。
        // v3.2.93: 延播节目不进入播放计划，也不推动播放计划——切到延播节目时不重建队列，
        // 保留原计划队列（其队头正是该不喜欢节目之后的第一个喜欢节目），5 分钟后再按它继续。
        if (!delayPlayActive) {
            buildPlaybackSchedule()
            serviceScope.launch(Dispatchers.IO) {
                // 异步部分：仅预载下下个节目的分段
                preloadNextEpisodeSegments()
            }
        } else {
            writeServiceLog("schedule", " playEpisode: delay-play episode, skip buildPlaybackSchedule (不进入/不推动播放计划)")
        }
    }

    fun play() {
        userPaused = false
        // [v2.0.74] Issue 6 Fix: When user manually presses play, clear audio focus loss state.
        pausedByAudioFocus = false
        audioFocusLossType = FOCUS_LOSS_NONE
        pendingAudioFocusResume = false
        audioFocusHandler.removeCallbacks(audioFocusResumeRunnable)
        // [v2.0.76] Also cancel permanent loss recovery timer
        audioFocusHandler.removeCallbacks(permanentLossRecoveryRunnable)
        smartResumeRunning = false; audioFocusHandler.removeCallbacks(smartResumeRunnable)
        // [v2.0.77] Issue 5 Fix: Also cancel active focus probing
        audioFocusHandler.removeCallbacks(focusProbeRunnable)
        focusRecoveryAttempts = 0
        // [v2.0.91] User-initiated play resets skip storm state (but preserve active breaker)
        skipRequestCount = 0
        val nowPlay = System.currentTimeMillis()
        if (nowPlay >= skipCircuitBreakerUntil) {
            skipCircuitBreakerUntil = 0L
        }
        consecutiveBackwardSkips = 0
        firstBackwardSkipWindowStart = nowPlay
        // [v2.0.78] Issue 5 Fix: Clear pause confirmation window on play
        pauseConfirmedUntil = 0L

        // [v2.3.5] If player is null (was released after error), recreate it and resume current episode
        if (player == null) {
            writeServiceLog("playback", " play(): player is null, attempting recovery")
            // Reset error state so we can retry
            errorRetryCount = 0
            isRetrying = false
            if (currentEpisode != null && currentStreamUrl.isNotEmpty()) {
                writeServiceLog("playback", " play(): recovering with current episode at pos=${authoritativePosition}ms")
                playEpisode(currentEpisode!!, isLive, authoritativePosition.coerceAtLeast(0L))
                return
            } else {
                writeServiceLog("playback", " play(): no current episode to recover, callback onError")
                try { callback?.onError("播放器已重置，请重新选择节目") } catch (_: Exception) {}
                return
            }
        }

        // [v2.0.87] Fix: If player has ended (STATE_ENDED), seek to 0 before playing.
        // ExoPlayer does NOT restart from beginning when play() is called in STATE_ENDED.
        // This was the root cause of "notification stuck at 100% progress, pause/play doesn't fix it".
        val playerState = cachedPlaybackState
        if (playerState == Player.STATE_ENDED) {
            writeServiceLog("playback", " play(): player in STATE_ENDED, seeking to 0 before play")
            playerSeekTo(0)
            authoritativePosition = 0L
            maxKnownPosition = 0L
            lastNotifiedPosition = -1L
            isSeekingToPosition = false
            cancelSeekTimeout()
        }

        requestAudioFocus()
        runOnPlayerThread { player?.play() }
        // [v2.3.5] Only set prepared=true if player actually exists
        if (player != null) {
            prepared = true
        }
        // [v2.0.76] Issue 6 Fix: Immediately update MediaSession to STATE_PLAYING
        writeServiceLog("notification", " play() called, userPaused=false, updating MediaSession to STATE_PLAYING")
        forceNotificationUpdate = true
        // v2.4.117: removed lastNotificationContentHash=0 — force flag is sufficient
        mediaSession?.setPlaybackState(PlaybackStateCompat.Builder()
            .setState(PlaybackStateCompat.STATE_PLAYING, getCurrentPosition(), 1.0f)
            .setActions(PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
                PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or PlaybackStateCompat.ACTION_SEEK_TO or
                PlaybackStateCompat.ACTION_STOP)
            .build())
        val notification = updateNotification()
        // [v2.0.77] Issue 6 Fix: Use notify() instead of startForeground() after initial startup
        // to prevent notification flicker/disappear on OEM devices.
        if (!isForegroundService) {
            isForegroundService = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } else {
            try {
                (getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager)
                    .notify(NOTIFICATION_ID, notification)
            } catch (e: Exception) {
                Log.w(TAG, "notify failed, falling back to startForeground", e)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
            }
        }
        // v2.4.157: Keep notification dedup state in sync with the direct manager.notify() above,
        // so progress polling doesn't get stuck thinking the previous (paused) state is still current.
        val inPauseConfirmWindowPlay = System.currentTimeMillis() < pauseConfirmedUntil
        val effectivePlayingPlay = playbackStarted && !userPaused && !pausedByAudioFocus && !inPauseConfirmWindowPlay
        lastNotifiedPlayingState = effectivePlayingPlay
        lastNotificationContentHash = Objects.hash(
            notificationTitle,
            notificationDate,
            notificationTimeRange,
            buildNotificationSubText(),
            effectivePlayingPlay,
            prepared
        )
        writeServiceLog("notification", " play(): synced lastNotifiedPlayingState=$effectivePlayingPlay, hash=$lastNotificationContentHash")
    }
    fun pause(userInitiated: Boolean = true) {
        if (userInitiated) {
            userPaused = true
            // [v2.0.77] When user manually pauses, clear audio focus recovery state
            pausedByAudioFocus = false
            audioFocusLossType = FOCUS_LOSS_NONE
        }
        // [v2.0.78] Issue 5 Fix: Set pause-confirmed window (2 seconds) to prevent notification
        // flicker. ExoPlayer's isPlaying may briefly return true after pause() due to state
        // propagation delay; buildNotification() checks this flag to force playing=false.
        pauseConfirmedUntil = System.currentTimeMillis() + 2000L
        // [v2.0.91] Reset skip protection state on pause - user is actively controlling playback
        skipRequestCount = 0
        val nowPause = System.currentTimeMillis()
        if (nowPause >= skipCircuitBreakerUntil) {
            skipCircuitBreakerUntil = 0L
        }
        inPostResumeProtection = false
        consecutiveBackwardSkips = 0
        firstBackwardSkipWindowStart = nowPause
        // [v2.0.76] Cancel any pending audio focus resume timers when pausing
        audioFocusHandler.removeCallbacks(audioFocusResumeRunnable)
        audioFocusHandler.removeCallbacks(permanentLossRecoveryRunnable)
        smartResumeRunning = false; audioFocusHandler.removeCallbacks(smartResumeRunnable)
        audioFocusHandler.removeCallbacks(focusProbeRunnable)  // [v2.0.77] cancel probe
        focusRecoveryAttempts = 0
        runOnPlayerThread { player?.pause() }
        // [v2.0.78] Issue 5/6 Fix: Immediately update MediaSession PlaybackState to STATE_PAUSED
        writeServiceLog("notification", " pause(userInitiated=$userInitiated) called, userPaused=$userPaused, pausedByAF=$pausedByAudioFocus, updating MediaSession to STATE_PAUSED")
        forceNotificationUpdate = true
        // v2.4.117: removed lastNotificationContentHash=0 — force flag is sufficient
        mediaSession?.setPlaybackState(PlaybackStateCompat.Builder()
            .setState(PlaybackStateCompat.STATE_PAUSED, getCurrentPosition(), 1.0f)
            .setActions(PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
                PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or PlaybackStateCompat.ACTION_SEEK_TO or
                PlaybackStateCompat.ACTION_STOP)
            .build())
        val notification = updateNotification()
        // [v2.0.77] Issue 6 Fix: Use notify() instead of startForeground() after initial startup
        if (!isForegroundService) {
            isForegroundService = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } else {
            try {
                (getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager)
                    .notify(NOTIFICATION_ID, notification)
            } catch (e: Exception) {
                Log.w(TAG, "notify failed in pause(), falling back to startForeground", e)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
            }
        }
        // v2.4.157: Sync notification dedup state after the direct manager.notify() above.
        val inPauseConfirmWindowPause = System.currentTimeMillis() < pauseConfirmedUntil
        val effectivePlayingPause = playbackStarted && !userPaused && !pausedByAudioFocus && !inPauseConfirmWindowPause
        lastNotifiedPlayingState = effectivePlayingPause
        lastNotificationContentHash = Objects.hash(
            notificationTitle,
            notificationDate,
            notificationTimeRange,
            buildNotificationSubText(),
            effectivePlayingPause,
            prepared
        )
        writeServiceLog("notification", " pause(): synced lastNotifiedPlayingState=$effectivePlayingPause, hash=$lastNotificationContentHash")
        // v2.4.134: 暂停时强制保存进度。用户反馈"切换节目时，暂停时，用户手动拖动进度时，
        // 都强制保存进度"。forceSaveCurrentPosition 内置脏位置检测（向后 >5s 或向前
        // >elapsed+10s 都会被拒绝），所以即使在 episodeSwitching 期间误调用也是安全的。
        // 注意：seekTo 已在 line ~4669 同步保存，playEpisode 已在切换前 force-save 旧位置，
        // 这里补全第三种场景（暂停）。
        if (userInitiated && savePlaybackPosition && !isLive) {
            forceSaveCurrentPosition()
        }
    }
    fun stop() {
        stopAutoSkipCheck(); saveCurrentPosition()
        downloadingJob?.cancel()
        downloadActive.set(false)
        runOnPlayerThread { player?.stop() }
        abandonAudioFocus()
        isForegroundService = false  // [v2.0.77] reset foreground flag
        stopForeground(STOP_FOREGROUND_REMOVE)  // [v2.0.77] properly exit foreground before cancel
        (getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager)
            .cancel(NOTIFICATION_ID)
        stopSelf()
    }
    fun seekTo(pos: Long) {
        if (isLive) return
        // v2.4.110: Block ALL seekTo calls during episode switching.
        // During episode switch, playEpisode() sets the start position via
        // setMediaItem(item, startPos). External callers (MediaSession onSeekTo,
        // Activity reconnection, etc.) may call seekTo with OLD saved positions
        // that override the correct start position. Since the start position is
        // already set, any seekTo during this window is unnecessary and harmful.
        if (episodeSwitching) {
            writeServiceLog("playback", " seekTo($pos) BLOCKED (episodeSwitching=true, start pos already set via setMediaItem)")
            return
        }
        val now = System.currentTimeMillis()
        // [v2.1.7] Removed largeBackward and zeroStorm anti-seek-storm protections.
        // These protections blocked ALL legitimate backward seeks >45s, including:
        // - Previous segment button (segment jumps are typically 15min = 900s apart)
        // - Progress bar drag to earlier position
        // - Search result jump to a specific timestamp
        // Only keep rate-limiting (200ms) and duplicate detection (500ms same pos).
        val dupSamePos = (pos == lastSeekTargetPos) && (now - lastSeekCallTime < 500L)
        val rateLimited = (now - lastSeekCallTime < 200L) && lastSeekCallTime > 0
        if (dupSamePos) {
            writeServiceLog("playback", " seekTo: DROPPED duplicate seek to $pos (lastSeek was ${now - lastSeekCallTime}ms ago)")
            return
        }
        if (rateLimited) {
            writeServiceLog("playback", " seekTo: DROPPED rate-limited seek to $pos (lastSeek was ${now - lastSeekCallTime}ms ago)")
            return
        }
        lastSeekCallTime = now
        lastUserSeekWallTime = now
        lastSeekTargetPos = pos
        // v3.1.136: 如果seek到节目末尾附近（最后60秒），标记为末尾seek
        // 防止用户点击最后一个水分段后，autoPlayNextEpisode自动跳转
        // v3.1.137: 阈值从60秒增大到10分钟——最后一个水分段可能在节目结束前10分钟
        // v3.1.138: 同时设置userSeekOnCurrentEpisode=true，在整个节目期间阻止auto-play。
        // 根因：用户点击最后一个水分段时，seek位置可能离末尾很远（>10分钟），
        // lastUserSeekNearEnd为false，10秒保护窗口过期后auto-play仍会触发。
        // 任何用户手动seek都应阻止当前节目的auto-play。
        val dur = currentEpisode?.duration?.toLong() ?: 0L
        lastUserSeekNearEnd = dur > 0 && (dur - pos) < 600000
        userSeekOnCurrentEpisode = true
        // [v2.0.72] Issue 1/10 Fix: Queue seek when player is not prepared instead of
        // silently dropping it. Previously, seeking during episode switch/buffering
        // (prepared=false) would return immediately with no effect.
        isSeekingToPosition = true
        seekTargetPosition = pos
        authoritativePosition = pos
        // v2.4.116: Update episodeStartPos on user seek so the REJECTED check in
        // saveCurrentPosition uses the seeked position as the new reference point.
        episodeStartPos = pos
        // v2.4.129: Also update episodeStartTimeMs so the time-based forward delta
        // check in playEpisode force-save doesn't reject positions after a seek.
        episodeStartTimeMs = now
        stalePosRejectCount = 0
        // [v2.0.91] Only update maxKnownPosition when seeking FORWARD — never lower it.
        // maxKnownPosition is used for anti-storm detection (zeroStorm, largeBackward) and must
        // remain monotonic. When user skips backward or a misfire seeks to 0, maxKnownPosition
        // must keep the highest position we've ever reached.
        if (pos > maxKnownPosition) {
            maxKnownPosition = pos
        }
        if (prepared && player != null) {
            // v3.2.83: seek 投递到 ExoPlayer 专用线程执行；主线程不再直接触碰 Player。
            // 成功前不写 SharedPreferences：只有位置校验通过才落盘，避免把失败的目标值持久化。
            val gen = ++seekGeneration
            scheduleSeekTimeout(gen)
            pendingSeekSavePos = pos
            // v3.2.84: 发起 seek 时就让预缓存让路，覆盖 p.seekTo 内部耗时窗口。
            lastSeekAtMs = System.currentTimeMillis()
            writeServiceLog("playback", " seekTo: immediate seek to $pos (prepared=true)")
            playerSeekTo(pos) { ok ->
                if (gen != seekGeneration) return@playerSeekTo
                if (ok) {
                    writeServiceLog("playback", " seekTo: player accepted seek to $pos, awaiting position verification")
                    // 兜底校验：若不再回调 discontinuity，600ms 后按快照位置确认一次。
                    mainHandler.postDelayed({
                        if (gen == seekGeneration && isSeekingToPosition) {
                            val actual = cachedPosition
                            if (kotlin.math.abs(actual - pos) <= 5000) {
                                isSeekingToPosition = false
                                cancelSeekTimeout()
                                commitSeekPositionIfNeeded(actual)
                                safeUpdatePosition(actual)
                                forceNotificationUpdate = true
                                notifyNotification()
                            }
                        }
                    }, 600L)
                } else {
                    resetSeekingState("player.seekTo failed")
                }
            }
        } else {
            // Player not ready - store seek and apply when STATE_READY fires
            pendingStartPosition = pos
            positionRestoreRequested = true
            writeServiceLog("playback", " seekTo: queued seek to $pos (prepared=$prepared, will apply on STATE_READY)")
        }
        // v3.1.2: seekTo 后刷新通知，修复跳转片段后通知栏状态/进度不更新。
        // v3.2.84: 通知构建在 MIUI 上实测约 2 秒，必须移出主线程，否则点击跳转后 UI 继续卡。
        forceNotificationUpdate = true
        notifyAsync()
    }
    fun skipForward() {
        if (isLive) return
        val now = System.currentTimeMillis()

        // [v2.0.88] Self-extending circuit breaker + post-breaker cooldown (same as skipBackward).
        val inBlackout = lastClientBindTime > 0 && now - lastClientBindTime < POST_RESUME_BLACKOUT_MS
        val inBreaker = now < skipCircuitBreakerUntil

        if (inBlackout || inBreaker) {
            // v2.4.35: Log but still allow - the blackout was blocking ALL user skips
            writeServiceLog("playback", " skipForward: would be blocked by ${if (inBlackout) "blackout" else "breaker"}, but ALLOWING (user-initiated)")
        }

        // [v2.4.44] REMOVED post-breaker cooldown for skipForward.
        // With storm detection removed, breaker will never trip, so cooldown is dead code.

        // [v2.0.86] After protection window: only basic checks, no rate limiting
        // Episode-change cooldown
        if (lastEpisodeStartTime > 0 && now - lastEpisodeStartTime < EPISODE_CHANGE_SKIP_COOLDOWN_MS) {
            writeServiceLog("playback", " skipForward: BLOCKED by episode-change cooldown (${now - lastEpisodeStartTime}ms)")
            return
        }
        // Debounce: 500ms to prevent double-tap
        if (now - lastSkipDirectionTime < SKIP_DEBOUNCE_MS && lastSkipDirectionTime > 0) {
            writeServiceLog("playback", " skipForward: DROPPED (debounced, ${now - lastSkipDirectionTime}ms)")
            return
        }
        lastSkipDirectionTime = now

        val curPos = getCurrentPosition()
        val pPos = curPos + skipSeconds * 1000
        val dur = if (prepared) cachedDuration else currentEpisode?.let {
            val d = it.duration; if (d < 100000) d * 1000 else d
        } ?: 0
        val targetPos = if (dur > 0 && pPos > dur) dur else pPos
        writeServiceLog("playback", " skipForward: curPos=$curPos -> targetPos=$targetPos")
        // [v2.0.91] Reset backward skip counter when user skips forward (active user control)
        consecutiveBackwardSkips = 0
        firstBackwardSkipWindowStart = now
        // v2.4.179: Manual skip breaks the segment-button chain so the next segment click uses
        // the real current position.
        lastSegmentNavTarget = -1L
        seekTo(targetPos)
    }
    fun skipBackward() {
        if (isLive) return
        val now = System.currentTimeMillis()

        // [v2.0.91] Strengthened protection: blackout + breaker + post-breaker cooldown
        // + consecutive backward skip limit (prevents frog-boiling to 0).
        val inBlackout = lastClientBindTime > 0 && now - lastClientBindTime < POST_RESUME_BLACKOUT_MS
        val inBreaker = now < skipCircuitBreakerUntil

        if (inBlackout || inBreaker) {
            // v2.4.35: Log but still allow - the blackout was blocking ALL user skips
            // for 5 seconds after switching back to app, making buttons appear "unavailable"
            writeServiceLog("playback", " skipBackward: would be blocked by ${if (inBlackout) "blackout" else "breaker"}, but ALLOWING (user-initiated)")
        }

        // [v2.4.44] REMOVED post-breaker cooldown for skipBackward.
        // With storm detection removed, breaker will never trip, so cooldown is dead code.

        // Episode-change cooldown
        if (lastEpisodeStartTime > 0 && now - lastEpisodeStartTime < EPISODE_CHANGE_SKIP_COOLDOWN_MS) {
            writeServiceLog("playback", " skipBackward: BLOCKED by episode-change cooldown (${now - lastEpisodeStartTime}ms)")
            return
        }

        // [v2.4.44] REMOVED consecutive backward skip storm detection.
        // This was blocking legitimate user skips after 4 rapid presses (MAX_CONSECUTIVE_BACKWARD_SKIPS=3).
        // User reported "skip buttons sometimes unavailable" - this was the cause.
        // SEEK-LOCK in PlayerActivity now handles position correctly during rapid skips.
        // The storm detection was originally for misbehaving notification/headset buttons,
        // but it also blocked intentional rapid seeking by the user.

        // [v2.0.91] Strengthened debounce: 1000ms (was 500ms) to prevent rapid repeats
        // [v2.4.36] Reduced debounce from 1000ms to 200ms - 1000ms was dropping too many
        // legitimate user skip requests. UI already has 500ms debounce.
        if (now - lastSkipDirectionTime < 200L && lastSkipDirectionTime > 0) {
            writeServiceLog("playback", " skipBackward: DROPPED (debounced, ${now - lastSkipDirectionTime}ms)")
            return
        }

        val curPos = getCurrentPosition()
        val targetPos = maxOf(0, curPos - skipSeconds * 1000)

        // Low-position dedup
        if (targetPos == 0L) {
            if (now - lastSeekToZeroTime < LOW_POSITION_SKIP_DEDUP_MS && lastSeekToZeroTime > 0) {
                writeServiceLog("playback", " skipBackward: DROPPED low-pos dedup (targetPos=0, ${now - lastSeekToZeroTime}ms since last seekTo(0))")
                return
            }
            lastSeekToZeroTime = now
        }

        lastSkipDirectionTime = now
        writeServiceLog("playback", " skipBackward: curPos=$curPos -> targetPos=$targetPos (consecutive=$consecutiveBackwardSkips)")
        // v2.4.179: Manual skip breaks the segment-button chain so the next segment click uses
        // the real current position.
        lastSegmentNavTarget = -1L
        seekTo(targetPos)
    }
    fun isPlaying(): Boolean = cachedIsPlaying
    fun isLive(): Boolean = isLive
    fun isPrepared(): Boolean = prepared
    fun getCurrentStreamUrl(): String = currentStreamUrl
    fun getCurrentPlayingUrl(): String = currentPlayingUrl
    fun isPlaybackStarted(): Boolean = playbackStarted
    fun isPlaybackInitializing(): Boolean = playbackInitializing
    fun isSameEpisodePlaying(url: String): Boolean {
        return playbackStarted && currentPlayingUrl.isNotBlank() && currentPlayingUrl == url
    }
    fun getCurrentPosition(): Long {
        val rawPos = cachedPosition
        // [v2.0.62] Issue 1 Fix (PowerAmp approach): Authoritative position
        // The service NEVER reports 0 when there's a known target position.
        // During preparation/seeking/buffering, ExoPlayer reports 0 or intermediate positions.
        // We return authoritativePosition which tracks where playback SHOULD be.
        // [v2.0.72] Issue 5 Fix: During seek (isSeekingToPosition), report target position.
        if (isSeekingToPosition && seekTargetPosition > 0) {
            // During seek: if player reports 0 or very small position (still buffering to target),
            // return the seek target. If player reports position near target, accept it and clear seek state.
            if (rawPos < seekTargetPosition - 2000) {
                // Still buffering/seeking - report target position, NOT 0
                return maxOf(authoritativePosition, seekTargetPosition)
            } else {
                // Close enough to target - clear seeking state and use player position
                // v2.4.137: Guard against accepting a leaked old-episode position. During rapid
                // episode switching, rawPos may still be from the previous episode. Only clear
                // seeking state when rawPos is actually close to the target we asked for.
                if (kotlin.math.abs(rawPos - seekTargetPosition) <= 3000) {
                    isSeekingToPosition = false
                    cancelSeekTimeout()
                    commitSeekPositionIfNeeded(rawPos)
                    if (rawPos > authoritativePosition) {
                        authoritativePosition = rawPos
                    }
                    if (rawPos > maxKnownPosition) {
                        maxKnownPosition = rawPos
                    }
                } else {
                    writeServiceLog("playback", " getCurrentPosition: rawPos=$rawPos far from seekTarget=$seekTargetPosition, keeping seeking state")
                    return maxOf(authoritativePosition, seekTargetPosition)
                }
            }
        }
        // [v2.0.72] Issue 5 Fix: When not prepared and starting a new episode without
        // a saved position, authoritativePosition was set to 0 in playEpisode().
        // When not prepared AND not seeking, don't let stale rawPos leak through.
        // If authoritativePosition is 0 (fresh episode start) and player reports a non-zero
        // position from previous media item, ignore it.
        if (!prepared) {
            // [v2.4.17] During episode switch, return authoritativePosition only.
            // This prevents old episode's seekTargetPosition from leaking through isSeekingToPosition.
            if (episodeSwitching) {
                return authoritativePosition
            }
            // When not prepared, only return authoritativePosition (set by playEpisode/seekTo).
            // Do NOT update from rawPos during preparation - rawPos may be from old media source.
            if (isSeekingToPosition) {
                return maxOf(authoritativePosition, seekTargetPosition)
            }
            return authoritativePosition
        }
        // Normal playback: maintain monotonic position (never go backward)
        // Only update from rawPos if player is prepared and position moves forward
        // v2.4.117: Use centralized safeUpdatePosition() which rejects stale positions >60s ahead.
        // This replaces the inline check from v2.4.116 and ensures ALL update paths use the same logic.
        // v2.4.136: During the episode-switch window, ignore rawPos even if prepared. ExoPlayer may
        // still report the previous episode's position for a brief time after setMediaItem(), which
        // causes the notification/UI to jump to the old position and then loop back.
        val switchWindowMs = 15000L
        val isWithinSwitchWindow = System.currentTimeMillis() - lastPositionRestoreTime < switchWindowMs
        if (prepared && rawPos > authoritativePosition && !isWithinSwitchWindow) {
            safeUpdatePosition(rawPos)
        } else if (prepared && rawPos > authoritativePosition && isWithinSwitchWindow) {
            writeServiceLog("playback", " getCurrentPosition: ignoring rawPos=$rawPos during switch window (authPos=$authoritativePosition, elapsed=${System.currentTimeMillis() - lastPositionRestoreTime}ms)")
        }
        // Also maintain maxKnownPosition for backward compatibility
        if (rawPos > maxKnownPosition && prepared) {
            maxKnownPosition = rawPos
        } else if (!prepared && maxKnownPosition < authoritativePosition) {
            maxKnownPosition = authoritativePosition
        }
        return authoritativePosition
    }

    // v3.1.135: 获取播放计划列表（供PlayerActivity显示）
    fun getPlaybackSchedule(): List<Episode> {
        synchronized(futurePlannedEpisodes) {
            return futurePlannedEpisodes.toList()
        }
    }

    /**
     * v3.1.282-fix: 无当前播放时，从持久化档期(precache_list 的 station_id/current_date)派生一个
     * 锚点节目，使 buildPlaybackSchedule 在未播放/回到前台时也能构建出未来播放计划，
     * 避免"回前台播放计划是空的"。优先复用本地真实档期节目；无则构造最小锚点走"按日补拉 + 退化就近"。
     */
    private fun buildScheduleAnchorEpisode(): Episode? {
        return try {
            val prefs = getSharedPreferences("precache_list", MODE_PRIVATE)
            val stationId = prefs.getString("station_id", null)
            val date = prefs.getString("current_date", null)
            if (stationId.isNullOrBlank() || date.isNullOrBlank()) {
                writeServiceLog("schedule", "buildScheduleAnchorEpisode: 无持久化档期(station/date)，无法派生锚点")
                null
            } else {
                val localReal = (loadEpisodeList() + prunePreCacheList())
                    .filter { (it.stationId ?: "") == stationId && it.broadcastAt?.take(10) == date }
                    .maxByOrNull { it.startTime }
                if (localReal != null) {
                    writeServiceLog("schedule", "buildScheduleAnchorEpisode: 复用本地真实档期 ${localReal.id} (${localReal.title})")
                    localReal
                } else {
                    writeServiceLog("schedule", "buildScheduleAnchorEpisode: 构造最小锚点 station=$stationId date=$date")
                    Episode(
                        id = "schedule-anchor-$stationId-$date",
                        stationId = stationId,
                        stationName = stationId,
                        broadcastAt = "$date"
                    )
                }
            }
        } catch (e: Exception) {
            writeServiceLog("schedule", "buildScheduleAnchorEpisode: 异常 ${e.message}")
            null
        }
    }

    /**
     * v3.1.139: 客户端请求重新构建播放计划，解决"暂无节目"问题。
     * 当用户点击播放计划按钮时，如果列表为空，客户端会调用此方法强制重建。
     */
    fun rebuildPlaybackSchedule() {
        // v3.1.282-fix: 回到前台时 currentEpisode 可能为 null（未在播放），原 buildPlaybackSchedule()
        // 开头 curId==null 会直接 return emptyList()，导致"打开播放计划是空的"。此处若无当前节目，
        // 先用持久化档期派生的锚点注入构建，再于 finally 中还原，保证回前台也能补足未来播放计划。
        val hadAnchor = currentEpisode
        val anchor = if (currentEpisode == null) buildScheduleAnchorEpisode() else null
        if (anchor != null) currentEpisode = anchor
        try {
            // 同步重建播放计划，更新futurePlannedEpisodes
            buildPlaybackSchedule()
        } finally {
            currentEpisode = hadAnchor
        }
    }

    // v2.0.73: Safely get player duration, filtering out invalid values (0, negative, TIME_UNSET).
    // Returns last known valid duration or default 2 hours when player duration is unavailable.
    // [v2.0.77] Issue 6 Fix: Also reject absurdly small durations (< 60s) to prevent "full progress" bug.
    // When player briefly reports dur=1000ms during reset, we must NOT cache that as lastValidDurationMs
    // or subsequent pos=22min/dur=1s shows as 100% progress.
    private fun getSafeDuration(): Long {
        // [v2.0.94] During episode switch, player.duration may return the OLD episode's duration.
        // Ignore player.duration until STATE_READY clears episodeSwitching flag.
        val rawDur = if (episodeSwitching) 0L else cachedDuration
        // [v2.0.77] Valid: positive, >=60s, <24h. Reject tiny durations (player reset artifacts).
        if (rawDur >= 60_000L && rawDur < 24L * 60 * 60 * 1000) {
            lastValidDurationMs = rawDur
            return rawDur
        }
        // Invalid duration - try episode duration
        val epDur = currentEpisode?.duration ?: 0L
        val epDurMs = if (epDur in 60..100000) epDur * 1000 else if (epDur > 100000 && epDur < 24L*60*60*1000) epDur else 0L
        if (epDurMs >= 60_000L) {
            lastValidDurationMs = epDurMs
            return epDurMs
        }
        // Fallback to last known valid duration
        return lastValidDurationMs
    }

    fun getDuration(): Long { return getSafeDuration() }
    fun getBufferedPercentage(): Int = cachedBufferedPercentage
    fun getBufferedPosition(): Long = cachedBufferedPosition
    fun getCurrentEpisode(): Episode? = currentEpisode
    fun getCurrentStation(): RadioStation? = currentStation

    /**
     * 根据节目信息，从 SharedPreferences 中获取已保存的播放位置（毫秒）
     * 用于 Activity 重建时恢复播放进度，避免从 0 开始播放导致位置抖动
     */
    fun getSavedPositionForEpisode(episode: Episode): Long {
        // v2.4.63: Use episode ID as key (unique per episode)
        val episodeKey = episode.id ?: ""
        if (episodeKey.isBlank()) return -1L
        return getSharedPreferences("playback_positions", MODE_PRIVATE).getLong(episodeKey, -1L)
    }

    fun setCallback(cb: Callback?) { callback = cb }

    /** 获取后台下载进度（0-100），用于缓存进度显示 */
    fun getDownloadProgress(): Int = downloadProgressPct
    fun getDownloadTotalBytes(): Long = downloadTotalBytes
    fun getDownloadDoneBytes(): Long = downloadDoneBytes
    fun isDownloading(): Boolean = downloadActive.get()

    // ==================== v3.1.133: 分段预加载和播放计划 ====================

    /**
     * v3.1.133: 从数据库加载真实分段到episode.voiceSegments内存。
     * 解决"已有真实分段的节目，按钮有时按照固定15分钟跳转"的问题。
     * 在playEpisode()完成后立即调用，确保分段导航时真实分段已在内存中。
     * 也用于预加载下个节目的分段。
     */
    private fun loadEpisodeSegmentsFromDb(episode: Episode?): Boolean {
        val episodeId = episode?.id ?: return false
        if (episodeId.isBlank()) return false
        try {
            val dbHelper = RadioDatabaseHelper.getInstance(this)
            val queryId = if (episodeId.endsWith("-cross")) {
                episodeId.substring(0, episodeId.length - 6)
            } else {
                episodeId
            }
            // v3.1.270-fix: 跨天节目先尝试精确匹配完整ID（分段可能已保存到-cross自身名下）
            var dbSegments = dbHelper.getVoiceSegments(episodeId)
            if (dbSegments.isEmpty() && queryId != episodeId) {
                dbSegments = dbHelper.getVoiceSegments(queryId)
            }
            if (dbSegments.isNotEmpty()) {
                episode.voiceSegments = dbSegments
                val realCount = dbSegments.count { !it.isSimulated }
                writeServiceLog("segment", "loadEpisodeSegmentsFromDb: loaded ${dbSegments.size} segments (${realCount} real, ${dbSegments.size - realCount} simulated) for $episodeId")
                return true
            }
            // v3.1.195-fix: 跨天节目精确匹配无结果时，尝试合并各独立部分的分段。
            // v3.1.270-fix: 改用时间段过滤，只合并同一节目时段的分段，避免合并当天无关节目的
            // 分段（旧逻辑LIKE前缀合并会把当天所有节目如-1/-2/-3/-9的分段叠加，用户反馈分段总数
            // 暴涨到300+）。先按URL时间段（如0930_1100）过滤，再按音频文件名精确定位对应部分。
            if (episodeId.endsWith("-cross")) {
                val slot = extractTimeSlotFromUrl(episode.audioUrl)
                var prefixSegments = if (slot != null) {
                    dbHelper.getVoiceSegmentsByPrefixAndTime(queryId, slot)
                } else {
                    emptyList()
                }
                if (prefixSegments.isEmpty()) {
                    // 兜底：按音频文件名找到对应独立节目ID，精确加载其分段
                    val fileName = episode.audioUrl?.substringAfterLast("/")?.substringBefore("?")
                    val partEp = fileName?.let { dbHelper.getEpisodeByAudioFileName(it) }
                    if (partEp != null && partEp.id != episodeId) {
                        prefixSegments = dbHelper.getVoiceSegments(partEp.id)
                    }
                }
                if (prefixSegments.isNotEmpty()) {
                    episode.voiceSegments = prefixSegments
                    val realCount = prefixSegments.count { !it.isSimulated }
                    writeServiceLog("segment", "loadEpisodeSegmentsFromDb: loaded ${prefixSegments.size} segments via slot-filtered prefix match (${realCount} real, ${prefixSegments.size - realCount} simulated) for cross-day $episodeId slot=$slot")
                    return true
                }
            }
            writeServiceLog("segment", "loadEpisodeSegmentsFromDb: no segments found for $episodeId")
        } catch (e: Exception) {
            writeServiceLog("segment", "loadEpisodeSegmentsFromDb: failed for $episodeId: ${e.message}")
        }
        return false
    }

    /**
     * v3.1.133: 预载下个计划播放节目的真实分段。
     * 从preCacheList/savedList中查找下一个节目，将其分段从DB加载到内存，
     * 这样用户切换到下个节目时分段已经就绪，不会回退到固定15分钟分段。
     */
    private fun preloadNextEpisodeSegments() {
        val settings = AppSettings.getInstance(this)
        val curId = currentEpisode?.id ?: return
        if (curId.isBlank()) return

        val preCacheList = prunePreCacheList()
        var savedList = loadEpisodeList()

        // v3.1.212-fix: 当savedList为空时，主动从API获取当前日期的节目列表。
        // 根因：savedList可能被fetchCrossDayEpisode（saveEpisodeList覆盖）或其他路径清空，
        // 此时combinedList=preCacheList（可能只有少量跨天缓存节目），后续不足FUTURE_PLAN_COUNT个。
        // 即使有fallback4，它在currentIdx<0时才触发，而currentIdx可能刚好找到（preCacheList中有当前节目），
        // 但后续节目被dislike/no-preprocess全部跳过，API补充获取的跨天节目也被过滤，导致nextPlanned=0。
        if (savedList.isEmpty()) {
            val curStation = currentEpisode?.stationId
            val curDate = currentEpisode?.broadcastAt?.take(10)
            if (curStation != null && !curDate.isNullOrBlank()) {
                try {
                    val apiService = com.radio.app.network.EpisodeApiService.getInstance()
                    val freshEpisodes = apiService.fetchEpisodesByDateSync(curStation, curDate)
                    if (!freshEpisodes.isNullOrEmpty()) {
                        saveEpisodeList(freshEpisodes)
                        savedList = freshEpisodes
                        writeServiceLog("schedule", "buildPlaybackSchedule: savedList为空，从API获取了${freshEpisodes.size}个节目 for $curStation $curDate")
                    }
                } catch (_: Exception) {}
            }
        }

        // 先找preCacheList，再找savedList
        val nextEpisode = findNextInList(preCacheList, curId, settings)
            ?: findNextInList(savedList, curId, settings)

        if (nextEpisode != null) {
            val epId = nextEpisode.id ?: ""
            if (epId.isNotBlank()) {
                // 加载到nextEpisode的voiceSegments，这样playEpisode时直接用
                loadEpisodeSegmentsFromDb(nextEpisode)
                writeServiceLog("segment", "preloadNextEpisodeSegments: preloaded segments for next ep=$epId (${nextEpisode.title})")
            }
        }
    }

    /**
     * v3.1.133: 构建后续FUTURE_PLAN_COUNT(5)个节目的播放计划列表。
     * 从preCacheList和savedList中查找当前节目之后的节目，排除不喜欢和无需预处理的节目。
     * 检查异常跳过（时间间隔过大等）。
     * 更新futurePlannedEpisodes列表，每次切换节目时调用。
     */
    /**
     * 从节目ID中提取节目在同天内的序号，用于排序。
     * ID格式如 "henan-private-car-2025-02-26-9"，最后一位数字是节目序号（0~11）。
     * 使用序号排序比用 startTime 更可靠，因为URL构造的节目 startTime 可能为0。
     * 也兼容可能存在的 "-cross" 后缀。
     */
    // v3.2.20-fix: 过滤 API 返回的占位/无效标题节目（如 title="节目"、空白、"未知节目"等），
    // 根因（schedule.log 佐证 12:53/13:23）：06-13 返回了 henan-private-car-2025-06-13-12:节目，
    // 序号-12 超出正常 0-11 档位且标题为占位符，未经过滤直接进入播放计划，用户反馈
    // "播放计划任务列表异常出现名叫'节目'的节目"。此类无效数据一律不得进入计划。
    private fun isPlaceholderTitle(title: String?): Boolean {
        if (title.isNullOrBlank()) return true
        val t = title.trim()
        return t == "节目" || t == "未知节目" || t == "暂无节目" || t == "节目内容"
    }

    private fun extractEpisodeIndex(ep: Episode): Int {
        val idStr = ep.id ?: return Int.MAX_VALUE
        val lastDash = idStr.lastIndexOf('-')
        if (lastDash < 0 || lastDash >= idStr.length - 1) return Int.MAX_VALUE
        val suffix = idStr.substring(lastDash + 1)
        // 处理可能的后缀如 "-cross"
        val cleanSuffix = suffix.takeWhile { it.isDigit() }
        return cleanSuffix.toIntOrNull() ?: Int.MAX_VALUE
    }

    // v3.1.276-fix: 按audioUrl去重。同一节目槽位的"构造版(URL生成)"与"API版"ID序号可能不同，
    // distinctBy{id}无法合并，但audioUrl（jmd_日期/电台_日期_时段.mp4）唯一标识一个播出时段。
    // 两版并存时优先保留"带完整时间戳broadcastAt（长度>=16，可解析为HH:mm）"的版本，
    // 避免节目单/播放计划出现重复节目且保留可显示的开始时间。
    private fun dedupeEpisodesByUrl(list: List<Episode>): List<Episode> {
        val byUrl = HashMap<String, Episode>()
        val result = mutableListOf<Episode>()
        for (ep in list) {
            val key = ep.audioUrl?.takeIf { it.isNotBlank() } ?: (ep.id ?: "")
            if (key.isBlank()) {
                result.add(ep)
                continue
            }
            val existing = byUrl[key]
            if (existing == null) {
                byUrl[key] = ep
                result.add(ep)
            } else {
                val existingFull = (existing.broadcastAt?.length ?: 0) >= 16
                val newFull = (ep.broadcastAt?.length ?: 0) >= 16
                if (newFull && !existingFull) {
                    val idx = result.indexOf(existing)
                    if (idx >= 0) {
                        result[idx] = ep
                        byUrl[key] = ep
                    }
                }
            }
        }
        return result
    }

    private fun buildPlaybackSchedule(): List<Episode> {
        val settings = AppSettings.getInstance(this)
        val curId = currentEpisode?.id ?: return emptyList()
        if (curId.isBlank()) return emptyList()

        // v3.1.259-fix: 把接口内"今天/未来"判定基准同步为当前播放节目当天日期。
        // 回放历史节目时，fetchEpisodesByDateSync 的跨天补满才能以"节目当天"为基准
        // 拉取后续节目，而非被系统当前时间误判为 future 返回空。
        com.radio.app.network.EpisodeApiService.getInstance().currentPlayStationDate = currentEpisode?.broadcastAt?.take(10)

        // v3.1.257: 播放计划基于有界净化后的预缓存队列，防止读到已污染的数百条未来节目
        val preCacheList = prunePreCacheList()
        val savedList = loadEpisodeList()

        // 合并列表，preCacheList优先，去重
        // v3.1.139: 改为var，fallback4需要重新赋值
        var combinedList = (preCacheList + savedList).distinctBy { it.id }

        // v3.1.263-fix: 冷启动/缓存未就绪时，若合并列表为空且能拿到当前电台与日期，提前同步拉取当日节目，
        // 避免"首次构建 combinedList=空 → 退化起点 idx=-1 → 后续0个 → 界面提示暂无后续播放计划"。
        // 根因（schedule.log 佐证）：preCacheList/savedList 均为空（尚未预缓存/DB未加载）时，整个函数在
        // 空列表上走 fallback1~4 + 退化 + 循环回绕，回绕池为空，最终 nextPlanned=0，UI 闪提示"暂无后续播放计划"。
        if (combinedList.isEmpty()) {
            val curStation0 = currentEpisode?.stationId
            val curDate0 = currentEpisode?.broadcastAt?.take(10)
            if (curStation0 != null && curDate0 != null) {
                try {
                    // v3.2.29-fix: 主线程守卫——同步补拉含多次 httpGet（每次超时10s），
                    // 在 playEpisode 末尾（Binder 主线程）调用时会阻塞 UI 导致 ANR。
                    // 主线程上跳过网络补拉，仅走内存/DB 路径；网络补拉由 IO 线程的
                    // triggerPreCache / fetchMoreDaysForPreCache 链完成。
                    val fresh0 = if (Looper.myLooper() == Looper.getMainLooper()) {
                        writeServiceLog("schedule", "buildPlaybackSchedule: main thread, skip network top-up for empty list (avoid ANR)")
                        emptyList()
                    } else {
                        com.radio.app.network.EpisodeApiService.getInstance().fetchEpisodesByDateSync(curStation0, curDate0)
                    }
                    if (!fresh0.isNullOrEmpty()) {
                        val merged0 = (preCacheList + fresh0).distinctBy { it.id }
                        if (merged0.isNotEmpty()) {
                            combinedList = merged0
                            writeServiceLog("schedule", "buildPlaybackSchedule: combinedList为空，提前同步拉取当日${fresh0.size}个节目（${curDate0}）以规避空计划")
                        }
                    }
                } catch (e: Exception) {
                    writeServiceLog("schedule", "buildPlaybackSchedule: 提前补拉当日节目失败: ${e.message}")
                }
            }
        } else {
            // v3.1.263-fix: 合并列表非空但"不含当前节目归属日期"时，同步补拉当前日一批。
            // 根因（schedule.log 佐证 14:56:58）：缓存/预缓存只存了 04-01（combinedList=12），
            // 但当前正播 04-02-1（唱行早高峰）；curId 在 combinedList 中找不到 → 退化起点 idx=-1，
            // 主前向扫描把 04-01 全部判为 earlier-day 过滤，循环回绕池也全是 04-01，最终计划=4(<5)。
            val curStation1 = currentEpisode?.stationId
            val curDate1 = currentEpisode?.broadcastAt?.take(10)
            if (curStation1 != null && curDate1 != null) {
                // v3.2.52-fix: 补拉窗口从"仅当日"扩为"当日+后续3天"。
                // 根因（schedule.log 01:47:01 实证）：combinedList 仅含 09-08 当日 11 个节目时，
                // 09-08 后续 6 个 disliked、剩 1 个可用 → 播放计划只有 1 个节目；
                // preCacheList=73（含后续天）时同样起点却凑出 5 个 → 计划数随预缓存/保存列表
                // 快照内容时变。跨天补凑只在"列表内已有晚于当日的节目"时才生效，列表缺后续日期
                // 无从跨天。现对当日与后续 3 天逐日检查，缺失的日期补拉后合并，保证计划数据基础稳定。
                val curDateCal = try {
                    java.util.Calendar.getInstance().apply {
                        time = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).parse(curDate1)!!
                    }
                } catch (_: Exception) { null }
                val needDates = if (curDateCal != null) {
                    (0..3).map { off ->
                        val c = curDateCal.clone() as java.util.Calendar
                        c.add(java.util.Calendar.DAY_OF_MONTH, off)
                        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(c.time)
                    }.filter { d -> combinedList.none { (it.broadcastAt?.take(10) ?: "") == d } }
                } else {
                    if (combinedList.none { (it.broadcastAt?.take(10) ?: "") == curDate1 }) listOf(curDate1) else emptyList()
                }
                if (needDates.isNotEmpty()) {
                    try {
                        // v3.2.29-fix: 主线程守卫，同分支1——避免播放/切歌路径 ANR
                        // v3.2.51-fix: 主线程不再放弃补拉，改为异步补拉后重建计划。
                        // v3.2.52-fix: 补拉范围扩为 needDates（当日+后续3天缺失日）。
                        val fresh1 = if (Looper.myLooper() == Looper.getMainLooper()) {
                            writeServiceLog("schedule", "buildPlaybackSchedule: main thread, async top-up for missing dates $needDates (rebuild after fetch)")
                            if (scheduleDayTopUpInFlight.compareAndSet(false, true)) {
                                serviceScope.launch {
                                    try {
                                        val fetchedAll = needDates.flatMap { d ->
                                            com.radio.app.network.EpisodeApiService.getInstance()
                                                .fetchEpisodesByDateSync(curStation1, d) ?: emptyList()
                                        }
                                        val anyCurDayFetched = fetchedAll.any {
                                            needDates.contains(it.broadcastAt?.take(10) ?: "")
                                        }
                                        if (anyCurDayFetched) {
                                            writeServiceLog("schedule", "buildPlaybackSchedule: async top-up fetched ${fetchedAll.size} eps for $needDates, rebuilding schedule")
                                            buildPlaybackSchedule()
                                        } else {
                                            writeServiceLog("schedule", "buildPlaybackSchedule: async top-up got no valid eps for $needDates, no rebuild")
                                        }
                                    } catch (e: Exception) {
                                        writeServiceLog("schedule", "buildPlaybackSchedule: async top-up failed: ${e.message}")
                                    } finally {
                                        scheduleDayTopUpInFlight.set(false)
                                    }
                                }
                            }
                            emptyList()
                        } else {
                            needDates.flatMap { d ->
                                com.radio.app.network.EpisodeApiService.getInstance()
                                    .fetchEpisodesByDateSync(curStation1, d) ?: emptyList()
                            }
                        }
                        if (!fresh1.isNullOrEmpty()) {
                            val merged1 = (combinedList + fresh1).distinctBy { it.id }
                            if (merged1.size > combinedList.size) {
                                combinedList = merged1
                                writeServiceLog("schedule", "buildPlaybackSchedule: 合并列表缺失日期$needDates，补拉${fresh1.size}个节目入样（combinedList ${combinedList.size}）")
                            }
                        }
                    } catch (e: Exception) {
                        writeServiceLog("schedule", "buildPlaybackSchedule: 补拉缺失日期失败: ${e.message}")
                    }
                }
            }
        }

        // v3.1.276-fix: 同一节目槽位可能同时存在"构造版"与"API版"（audioUrl相同但ID序号不同），
        // distinctBy{id}无法合并 → 再按audioUrl去重一次，优先保留带完整时间戳的版本，
        // 避免播放计划/节目单出现重复节目。必须在startTime推导与排序之前执行。
        combinedList = dedupeEpisodesByUrl(combinedList)
        // v3.2.124: 某日生成虚拟节目单后，被引用的源站整档文件不再作为独立节目进计划；
        // 无音频的虚拟条目也不进计划（避免计划里出现必然放不出的条目）。
        val sizeBeforeVirtualFilter = combinedList.size
        combinedList = com.radio.app.utils.VirtualSchedule.filterScheduleCandidates(this, combinedList)
        if (combinedList.size != sizeBeforeVirtualFilter) {
            writeServiceLog("schedule", "buildPlaybackSchedule: 虚拟节目单过滤 ${sizeBeforeVirtualFilter - combinedList.size} 条（源档整档/无音频虚拟）")
        }

        // v3.1.212-fix: 先遍历combinedList，为所有startTime=0的节目从broadcastAt推导时间戳，
        // 再按broadcastAt日期+startTime排序。顺序不可调换：推导必须在排序之前进行。
        //
        // 根因（日志验证）：preCacheList中URL构造的节目（如索引1）有正确的startTime，
        // 但savedList中API返回的节目（如索引9、10、11）startTime=0（JSON反序列化未设置）。
        // 如果在排序后才推导startTime，排序时早间节目（startTime>0，来自preCacheList）被排到
        // 晚间节目（startTime=0，来自savedList）后面，导致播放完晚间节目后跳转到同天早间节目。
        //
        // 存量pre-cache数据中构造节目的broadcastAt可能只包含日期（如"2025-02-28"），
        // 此时无法推导，显示时会回退到显示日期字符串。
        // 对于API获取的节目，broadcastAt格式为"2025-02-28T07:00:00"（16+字符），可正常解析。
        combinedList = combinedList.map { ep ->
            if (ep.startTime <= 0 && !ep.broadcastAt.isNullOrBlank() && ep.broadcastAt!!.length >= 16) {
                try {
                    val sdf = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.getDefault())
                    sdf.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
                    val parsedTime = sdf.parse(ep.broadcastAt!!)?.time ?: 0L
                    if (parsedTime > 0) {
                        ep.copy(startTime = parsedTime)
                    } else ep
                } catch (_: Exception) { ep }
            } else ep
        }

        // 排序：先按broadcastAt日期，再按ID序号（extractEpisodeIndex），最后按startTime。
        // v3.1.247-fix: 同一天内"ID序号"为主、startTime为次级。
        // 根因（v3.1.246用户日志）：同一天内有的节目startTime=0（savedList=API拉取且broadcastAt
        // 未含完整时间、推导失败时不满足length>=16），此时 thenBy{startTime} 会把 startTime>0 的
        // 早间档（ID 0/1/2）排到 startTime=0 的上午~晚间档（ID 3~11）之后，导致：
        //   "手动播放晚间档『下班路上·全城娱乐』(-9)后，向后取后续计划取到同日早间档(-0/-1/-2)，
        //     后续播放计划错乱显示为同日早间节目"。
        // 修复：同天按ID序号排序——序号 -0~-11 即一天从早到晚的播出顺序，天然正确且不受startTime影响。
        //
        // v3.1.256-fix: 标题→序号映射，把"-cross"跨天节目归位到其固有播出时段。
        // 根因（schedule.log 佐证 22:41:35）：跨天节目 ID 形如 henan-private-car-2025-03-28-cross，
        // extractEpisodeIndex() 因无数字后缀返回 Int.MAX_VALUE，被排到"同日期块末尾"。当当前节目恰是
        // 该跨天早间档时，计划从它之后寻址，同天的 老杨说车/旅行大玩家/下班路上 等档位（排序靠前）
        // 全被错失，计划跳跃数日直到下一个可播早间档，表现为"早间跳早间"（刚播完 03-28 早间，
        // 下一个计划直接是 03-31 早间）。修复：跨天节目按标题匹配同名常规节目的序号归位，
        // 使 03-28-cross(唱行早高峰 07:00) 排列在 -0 与 -2 之间，自然衔接当天后续档位。
        val titleIndexMap = HashMap<String, Int>()
        for (ep in combinedList) {
            if (ep.id?.endsWith("-cross") == true) continue
            val idx = extractEpisodeIndex(ep)
            val title = ep.title ?: ""
            if (idx != Int.MAX_VALUE && title.isNotBlank()) {
                val cur = titleIndexMap[title]
                if (cur == null || idx < cur) titleIndexMap[title] = idx
            }
        }
        combinedList = combinedList.sortedWith(
            compareBy<Episode> { it.broadcastAt?.take(10) ?: "" }
                .thenBy { ep ->
                    if (ep.id?.endsWith("-cross") == true) {
                        titleIndexMap[ep.title ?: ""] ?: Int.MAX_VALUE
                    } else {
                        extractEpisodeIndex(ep)
                    }
                }
                .thenBy { it.startTime }
        )

        // v3.2.20-fix: 过滤占位/无效标题节目（title="节目"/空白/"未知节目"等）。
        // 必须在主扫描/兜底循环补齐之前执行，使两类取节目路径都拿不到无效数据。
        // 覆盖所有 combinedList 来源（preCacheList + savedList + fallback4/补拉重新赋值），
        // 因主扫描与兜底都基于此处过滤后的列表。
        val sizeBeforePlaceholderFilter = combinedList.size
        combinedList = combinedList.filter { !isPlaceholderTitle(it.title) }
        if (combinedList.size < sizeBeforePlaceholderFilter) {
            writeServiceLog("schedule", "buildPlaybackSchedule: 过滤 ${sizeBeforePlaceholderFilter - combinedList.size} 个占位/无效标题节目（如 title=\"节目\"）")
        }

        // v3.1.270-fix: 严格日期过滤——只保留"广播日期 >= 当前节目日期"的节目进入播放计划。
        // 根因（schedule.log 佐证 15:45:36）：App重启后持久化的 precache_list/episode_list 可能只
        // 剩更早日期（如05-06）的旧数据，合并列表不含当前日期(05-09)时 poolHasDateGeCurrent=false，
        // 旧逻辑(v3.1.264)为防"暂无后续播放计划"放宽 earlier-day 守卫，把这些旧节目塞进
        // futurePlannedEpisodes、覆盖掉正确计划（05-09 之后）→ 播放计划队列被旧节目污染。
        // 现在无论池内是否存在 >= 当前日期的节目，一律不允许早于当前节目日期的节目入计划；
        // 计划缺口由后续"跨天API补充获取"（只拉未来日期）补足，宁可计划暂缺也不回放旧节目。
        val curDateForFilter = currentEpisode?.broadcastAt?.take(10)
        if (curDateForFilter != null) {
            val sizeBeforeFilter = combinedList.size
            combinedList = combinedList.filter { ep ->
                val d = ep.broadcastAt?.take(10)
                d == null || d >= curDateForFilter
            }
            if (combinedList.size < sizeBeforeFilter) {
                writeServiceLog("schedule", "buildPlaybackSchedule: 严格日期过滤移除 ${sizeBeforeFilter - combinedList.size} 个早于当前($curDateForFilter)的旧节目（剩余${combinedList.size}个）")
            }
        }

        // 详细日志：记录combinedList中的所有节目，便于排查遗漏
        val combinedSummary = combinedList.map { "${it.id}:${it.title}[${it.broadcastAt?.take(10) ?: "?"}]" }
        writeServiceLog("schedule", "buildPlaybackSchedule: preCacheList.size=${preCacheList.size}, savedList.size=${savedList.size}, combinedList.size=${combinedList.size}")
        writeServiceLog("schedule", "buildPlaybackSchedule: combinedList content: ${combinedSummary.joinToString(", ")}")
        writeServiceLog("schedule", "buildPlaybackSchedule: curId=$curId, curTitle=${currentEpisode?.title}, curDate=${currentEpisode?.broadcastAt?.take(10) ?: "?"}")

        // 找到当前节目的位置
        // v3.1.204: 增加文件名匹配，解决ID格式不匹配问题
        val currentFilename = currentPlayingUrl?.substringAfterLast("/")?.substringBefore(".") ?: ""
        var currentIdx = combinedList.indexOfFirst {
            it.id == curId || it.audioUrl == currentPlayingUrl ||
            (currentFilename.isNotBlank() && it.audioUrl?.substringAfterLast("/")?.substringBefore(".") == currentFilename)
        }
        // v3.1.138: 增强fallback匹配逻辑，防止"暂无节目"。
        // 根因：跨天节目ID可能带"-cross"后缀，或preCacheList/savedList中的ID格式与当前节目不同，
        // 导致indexOfFirst找不到匹配，返回空列表显示"暂无节目"。
        if (currentIdx < 0) {
            // Fallback 1: 尝试去掉"-cross"后缀
            val baseId = if (curId.endsWith("-cross")) curId.substring(0, curId.length - 6) else curId
            currentIdx = combinedList.indexOfFirst {
                it.id == baseId || it.audioUrl == currentPlayingUrl ||
                (currentFilename.isNotBlank() && it.audioUrl?.substringAfterLast("/")?.substringBefore(".") == currentFilename)
            }
            writeServiceLog("schedule", "buildPlaybackSchedule: fallback1 (strip -cross) curId=$baseId -> idx=$currentIdx")
        }
        if (currentIdx < 0) {
            // Fallback 2: 尝试按audioUrl子串匹配
            val curUrl = currentPlayingUrl ?: currentEpisode?.audioUrl ?: ""
            if (curUrl.isNotBlank()) {
                currentIdx = combinedList.indexOfFirst { ep ->
                    ep.audioUrl.isNotBlank() && (curUrl.contains(ep.audioUrl) || ep.audioUrl.contains(curUrl))
                }
                writeServiceLog("schedule", "buildPlaybackSchedule: fallback2 (audioUrl substring) -> idx=$currentIdx")
            }
        }
        if (currentIdx < 0) {
            // Fallback 3: 如果combinedList非空但currentEpisode不在其中，尝试用stationId+broadcastAt匹配
            val curStation = currentEpisode?.stationId
            val curDate = currentEpisode?.broadcastAt?.take(10)
            if (curStation != null && curDate != null) {
                currentIdx = combinedList.indexOfFirst { it.stationId == curStation && it.broadcastAt?.take(10) == curDate }
                writeServiceLog("schedule", "buildPlaybackSchedule: fallback3 (stationId+broadcastAt) -> idx=$currentIdx")
            }
        }
        if (currentIdx < 0) {
            // Fallback 4: 尝试从API重新获取当前节目的日期列表
            // 根因：preCacheList可能为空（未加载），savedList可能被跨天获取覆盖，
            // 导致combinedList中找不到当前节目，返回空列表显示"暂无节目"。
            val curStation = currentEpisode?.stationId
            val curDate = currentEpisode?.broadcastAt?.take(10)
            writeServiceLog("schedule", "buildPlaybackSchedule: fallback4 - trying fresh API fetch for station=$curStation date=$curDate")
            try {
                if (curStation != null && !curDate.isNullOrBlank()) {
                    val apiService = com.radio.app.network.EpisodeApiService.getInstance()
                    val freshEpisodes = apiService.fetchEpisodesByDateSync(curStation, curDate)
                    if (!freshEpisodes.isNullOrEmpty()) {
                        saveEpisodeList(freshEpisodes)
                        // v3.1.212-fix: fallback4也需先推导startTime再排序，与主路径一致
                        combinedList = (preCacheList + freshEpisodes).distinctBy { it.id }.map { ep ->
                            if (ep.startTime <= 0 && !ep.broadcastAt.isNullOrBlank() && ep.broadcastAt!!.length >= 16) {
                                try {
                                    val sdf = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.getDefault())
                                    sdf.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
                                    val parsedTime = sdf.parse(ep.broadcastAt!!)?.time ?: 0L
                                    if (parsedTime > 0) ep.copy(startTime = parsedTime) else ep
                                } catch (_: Exception) { ep }
                            } else ep
                        }
                        // v3.1.247-fix: 排序键与主路径一致（日期→ID序号→startTime），避免fallback4下同日早间档错乱
                        // v3.1.256-fix: 同步加入标题→序号归位，正确处理 list 中的"-cross"跨天节目
                        val titleIndexMap2 = HashMap<String, Int>()
                        for (epb in combinedList) {
                            if (epb.id?.endsWith("-cross") == true) continue
                            val idx2 = extractEpisodeIndex(epb)
                            val title2 = epb.title ?: ""
                            if (idx2 != Int.MAX_VALUE && title2.isNotBlank()) {
                                val cur2 = titleIndexMap2[title2]
                                if (cur2 == null || idx2 < cur2) titleIndexMap2[title2] = idx2
                            }
                        }
                        combinedList = combinedList.sortedWith(
                            compareBy<Episode> { it.broadcastAt?.take(10) ?: "" }
                                .thenBy { ep ->
                                    if (ep.id?.endsWith("-cross") == true) {
                                        titleIndexMap2[ep.title ?: ""] ?: Int.MAX_VALUE
                                    } else {
                                        extractEpisodeIndex(ep)
                                    }
                                }
                                .thenBy { it.startTime }
                        )
                        // v3.2.124: fallback4 重建列表后同样按虚拟节目单过滤（源档整档/无音频虚拟）
                        combinedList = com.radio.app.utils.VirtualSchedule.filterScheduleCandidates(this@RadioPlaybackService, combinedList)
                        currentIdx = combinedList.indexOfFirst {
                            it.id == curId || it.id == curId.removeSuffix("-cross") || it.audioUrl == currentPlayingUrl ||
                            (currentFilename.isNotBlank() && it.audioUrl?.substringAfterLast("/")?.substringBefore(".") == currentFilename)
                        }
                        if (currentIdx >= 0) {
                            writeServiceLog("schedule", "buildPlaybackSchedule: fallback4 succeeded, fresh list has ${freshEpisodes.size} episodes, idx=$currentIdx")
                        } else {
                            writeServiceLog("schedule", "buildPlaybackSchedule: fallback4 fetched ${freshEpisodes.size} episodes but still can't find curId=$curId")
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "buildPlaybackSchedule: fallback4 failed", e)
            }
        }
        if (currentIdx < 0) {
            writeServiceLog("schedule", "buildPlaybackSchedule: curId=$curId not found in combined list, 退化按时间就近选起点（不返回空计划）")
            // v3.1.227-fix: 不再 return emptyList()。
            // 根因：当当前节目不在（preCacheList+savedList）合并列表中时，原先直接返回空列表，
            // 导致整个播放计划为空，后续所有"既非不喜欢、也非无需预处理"的节目被一并跳过（异常跳过）。
            // 修复：退化为在combinedList（已按 日期+startTime+序号 升序排序）中定位起点：
            //   1) 优先取"第一个广播时间严格晚于当前节目时间"的节目作为计划起始（保证不倒退到已播时间）；
            //   2) 若当前节目时间<=0或不存在更晚的节目，则从列表开头开始；
            //   3) 仅当合并列表本身为空时才可能仍为空（无任何可排数据，属正常空态）。
            // 说明：起点设为 anchor-1，使下方 while(idx = currentIdx+1) 从 anchor 开始取满计划数。
            val curDateForAnchor = currentEpisode?.broadcastAt?.take(10)
            val curStartTime = currentEpisode?.startTime ?: 0L
            if (curDateForAnchor != null) {
                // v3.1.254-fix: 退化锚点必须兼顾"同日期 + 时段(startTime)"，彻底修复"早间跳早间"。
                // 根因（schedule.log 佐证 2025-09-20 23:09:46）：当前节目(03-25-1 唱行早高峰)在 combinedList
                // 匹配失败后进入退化，旧逻辑(v3.1.249)只用 `date >= curDate` 取第一个节目作为块起点，
                // 丢弃了时段维度。由于每天第一档正是早高峰(07:00)，退化后计划被重新锚定到
                // "当天(或最近一日)的第一档"——恰好又是早高峰，于是自动连播"早间跳早间"：
                // 刚播完 03-25 早高峰，连播又 03-27 早高峰(跨天缓存缺失时)，或 03-25 老杨说车被早高峰覆盖。
                // 修复策略：
                //   1) 若 combinedList 中存在"与当前同日期"的节目 → 在该日期块内，锚定到
                //      `startTime 严格晚于当前节目 startTime 的第一个节目` 的前一项，
                //      使 while(idx=currentIdx+1) 从"当前时段的下一档"开始排计划（不再回当天第一档）；
                //   2) 若当前节目已是该日期块最后一档(同日无更晚时段) → 锚定到该日期块末尾，
                //      让计划自然跨向更晚日期（从次日第一档继续）；
                //   3) 若 combinedList 无同日期节目(缓存缺当天) → 回退到 `date >= curDate` 的第一个日期块开头。
                val sameDayStart = combinedList.indexOfFirst { (it.broadcastAt?.take(10) ?: "") == curDateForAnchor }
                if (sameDayStart >= 0) {
                    val nextSlot = combinedList.indexOfFirst {
                        (it.broadcastAt?.take(10) ?: "") >= curDateForAnchor && it.startTime > curStartTime
                    }
                    currentIdx = if (nextSlot >= 0) nextSlot - 1
                                else combinedList.indexOfLast { (it.broadcastAt?.take(10) ?: "") == curDateForAnchor }
                } else {
                    val anchor2 = combinedList.indexOfFirst { (it.broadcastAt?.take(10) ?: "") >= curDateForAnchor }
                    currentIdx = if (anchor2 >= 0) anchor2 - 1 else -1
                }
            } else if (curStartTime > 0) {
                val anchor = combinedList.indexOfFirst { it.startTime > curStartTime }
                currentIdx = if (anchor >= 0) anchor - 1 else -1
            } else {
                currentIdx = -1
            }
            writeServiceLog("schedule", "buildPlaybackSchedule: 退化起点 idx=$currentIdx (combinedList.size=${combinedList.size}, curDate=$curDateForAnchor)")
        }

        // v3.1.135: 获取当前节目日期，用于日期边界检查
        val curDateStr = currentEpisode?.broadcastAt?.take(10)
        val dateFormat = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault())
        dateFormat.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
        val curDateParsed = curDateStr?.let { try { dateFormat.parse(it) } catch (_: Exception) { null } }

        // v3.1.270-fix: 移除 v3.1.264 的"池内无 >= 当前日期节目时放宽守卫"逻辑。
        // 该放宽正是"旧节目污染播放计划"的根源（schedule.log 佐证 15:45:36：重启后池内只剩
        // 05-06 旧数据、当前节目为 05-09 时，放宽守卫把 05-06 节目塞进计划覆盖正确计划）。
        // 现在 earlier-day 守卫恒为严格：早于当前节目日期的节目一律禁止入计划，
        // 计划不足时由"跨天API补充获取（仅未来日期）"补足；若远端也无后续数据则计划暂缺，
        // 由下一次切换节目时重建，绝不以"回放旧节目"为代价填满计划。

        // v3.1.212-fix: 获取今天日期字符串，用于时间检查（仅当天节目才做past-time过滤）
        val todayStr = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault()).format(java.util.Date(System.currentTimeMillis()))

        // 取后续FUTURE_PLAN_COUNT个节目（跳过不喜欢和无需预处理的）
        // v3.1.139-fix: 放宽日期边界检查——如果当前天不足5个，允许跨天继续寻找。
        // 根因：日期边界检查（超过1天break）导致列表末尾不足5个节目时直接截断。
        // 修复：跨天时只记录日志，不再break，继续寻找直到满5个或列表结束。
        val nextPlanned = mutableListOf<Episode>()
        var idx = currentIdx + 1
        while (nextPlanned.size < FUTURE_PLAN_COUNT && idx < combinedList.size) {
            val ep = combinedList[idx]
            // v3.1.135: 日期边界检查——如果下一个节目日期与当前节目日期相差超过1天，停止添加
            // v3.1.139-fix: 改为仅记录日志，不再break，允许跨天寻找满5个
            if (curDateParsed != null) {
                val epDateStr = ep.broadcastAt?.take(10)
                if (epDateStr != null) {
                    try {
                        val epDateParsed = dateFormat.parse(epDateStr)
                        if (epDateParsed != null) {
                            val diffMs = epDateParsed.time - curDateParsed.time
                            if (diffMs > 86400000L) { // 超过1天
                                writeServiceLog("schedule", "buildPlaybackSchedule: cross-day ep ${ep.id} (date=$epDateStr > curDate=$curDateStr by ${diffMs/86400000L} days) - continuing to search for ${FUTURE_PLAN_COUNT - nextPlanned.size} more")
                            }
                        }
                    } catch (_: Exception) {}
                }
            }
            val isDislikedById = settings.isDisliked(ep.id)
            val isDislikedByTitle = settings.isDislikedByTitle(ep.stationId, ep.title)
            val isNoPreprocess = settings.isNoPreprocess(ep.id ?: "")
            val isDisliked = isDislikedById || isDislikedByTitle
            // v3.1.212-fix: 仅对当天节目做时间检查，跳过已超过当前播出时间的节目。
            // 历史节目（非当天）不做时间过滤，否则 startTime（2025年绝对时间戳）必然小于当前时间（2026年），导致全部被跳过。
            val epDate = ep.broadcastAt?.take(10)
            val isTimePassed = ep.startTime > 0 && epDate == todayStr && ep.startTime < System.currentTimeMillis()
            // v3.1.249-fix: 统一守卫——日期早于当前节目的节目不得进入后继播放计划。
            // 兜底某些匹配/退化路径把更早日期节目（如 18 号）漏进 19 号计划的情况。
            // v3.1.270-fix: 守卫恒为严格（v3.1.264 的"池内无 >= 当前日期节目时放宽"已移除）——
            // 早于当前节目日期的节目一律禁止入计划，杜绝重启后旧日期数据污染播放计划队列。
            val isEarlierDay = curDateStr != null && epDate != null && epDate < curDateStr
            if (!isEarlierDay && !isDisliked && !isNoPreprocess && !isTimePassed) {
                nextPlanned.add(ep)
            } else {
                val reason = when {
                    isEarlierDay -> "earlier-day（早于当前节目日期，禁止入计划）"
                    isDislikedById -> "disliked-by-id"
                    isDislikedByTitle -> "disliked-by-title"
                    isNoPreprocess -> "no-preprocess"
                    isTimePassed -> "time-passed（已超过当前时间）"
                    else -> "unknown"
                }
                writeServiceLog("schedule", "buildPlaybackSchedule: SKIP ep=${ep.id}, title=${ep.title}, date=${ep.broadcastAt?.take(10) ?: "?"}, reason=$reason")
            }
            idx++
        }

        // v3.1.140-fix: 如果combinedList不足5个节目，尝试从API获取更多后续日期的节目
        if (nextPlanned.size < FUTURE_PLAN_COUNT) {
            val curStation = currentEpisode?.stationId
            val curDate = currentEpisode?.broadcastAt?.take(10)
            // v3.1.257-fix: curDate 允许为空/缺省——当 currentEpisode 未携带广播日期时，
            // 用"今天"作为基准日继续跨天补满，避免保满整个被跳过导致计划为空、界面提示"暂无后续播放计划"。
            if (curStation != null) {
                try {
                    val apiService = com.radio.app.network.EpisodeApiService.getInstance()
                    // v3.1.252-fix: 未来覆盖由 3 天放宽到 7 天，且改为逐日独立容错（单日拉取失败不影响后续天）。
                    // 根因：当日 preCacheList 仅覆盖单日(如 combinedList=12 个全为当天)时，计划很快用尽，
                    // 连播便跌入 fetchCrossDayEpisode 的跨天构造；配合旧跨天逻辑固定取 07:00 早间档，
                    // 造成"连续多天只播放早间节目"。放宽覆盖后 real 多档节目(老杨说车/旅行大玩家/下班路上)
                    // 也能进入播放计划，减少对跨天兜底的依赖。
                    val dateFormat2 = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault())
                    dateFormat2.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
                    val curDateObj = try { dateFormat2.parse(if (curDate.isNullOrBlank() || curDate.length != 10) todayStr else curDate) } catch (_: Exception) { null }
                    if (curDateObj != null) {
                        // v3.1.253-fix: 补充获取改为"保满语义"——不再人为限死 3/7 天上限，而是持续向后拉取，
                        // 直到 nextPlanned 凑满 FUTURE_PLAN_COUNT 或确实拉完未来 MAX_FUTURE_DAYS 天（真正到数据边界）。
                        // 根因（用户确认"每次切集都应更新计划、理应始终保持5个"）：
                        //   原实现即使每次都重建，补充范围有限+单日失败即中断，重建结果可能 <5 甚至 0，
                        //   消费即删的队列最终耗空 → 转入跨天兜底（旧跨天还固定 07:00 早间档）。
                        // 保满后，只要远端未来 MAX_PRELOAD_FUTURE_DAYS 天内有 ≥FUTURE_PLAN_COUNT 个可播真实节目，
                        // 每次重建都必然补满，彻底消除"计划耗尽→跨天"的路径。
                        // v3.1.257-fix: 保满补拉覆盖放宽到 PLAN_FILL_MAX_FUTURE_DAYS(30天)，确保"后续播放计划"始终能
                        // 从远端未来足够的天数内补出可播节目，杜绝界面提示"暂无后续播放计划"。
                        // （预缓存队列仍限 MAX_PRELOAD_FUTURE_DAYS=30天，二者解耦，互不影响。）
                        for (dayOffset in 1..PLAN_FILL_MAX_FUTURE_DAYS) {
                            if (nextPlanned.size >= FUTURE_PLAN_COUNT) break
                            try {
                                val nextDate = java.util.Date(curDateObj.time + dayOffset * 86400000L)
                                val nextDateStr = dateFormat2.format(nextDate)
                                // v3.2.21-fix: 周末数据被过滤时顺延到下周一，勿直接跳过周末。
                                // 正确行为：周六/周日虽能拉到12档API数据，但会被 disliked-by-title 或
                                // fetchEpisodesByDateSync 自动标上的 weekend no-preprocess 过滤掉；
                                // 本循环本就逐日推进（PLAN_FILL_MAX_FUTURE_DAYS=30天前向顺延），
                                // 拉到的周末节目全被下方过滤后，循环自然前进到下周一取到有效节目，
                                // 无需在此 continue 跳过（v3.2.21 曾用 continue 直接跳过，被用户否定）。
                                val freshEpisodes = apiService.fetchEpisodesByDateSync(curStation, nextDateStr)
                                if (!freshEpisodes.isNullOrEmpty()) {
                                    writeServiceLog("schedule", "buildPlaybackSchedule: API补充获取 $nextDateStr 共${freshEpisodes.size}个节目")
                                    val plannedFresh = com.radio.app.utils.VirtualSchedule.filterScheduleCandidates(this@RadioPlaybackService, freshEpisodes)
                                    for (ep in plannedFresh) {
                                        if (nextPlanned.size >= FUTURE_PLAN_COUNT) break
                                        val isDislikedById2 = settings.isDisliked(ep.id)
                                        val isDislikedByTitle2 = settings.isDislikedByTitle(ep.stationId, ep.title)
                                        val isNoPreprocess2 = settings.isNoPreprocess(ep.id ?: "")
                                        val isDisliked2 = isDislikedById2 || isDislikedByTitle2
                                        // v3.1.212-fix: 仅对当天节目做时间检查
                                        val epDate2 = ep.broadcastAt?.take(10)
                                        val isTimePassed2 = ep.startTime > 0 && epDate2 == todayStr && ep.startTime < System.currentTimeMillis()
                                        if (!isDisliked2 && !isNoPreprocess2 && !isTimePassed2) {
                                            nextPlanned.add(ep)
                                        } else {
                                            val reason2 = when {
                                                isDislikedById2 -> "disliked-by-id"
                                                isDislikedByTitle2 -> "disliked-by-title"
                                                isNoPreprocess2 -> "no-preprocess"
                                                isTimePassed2 -> "time-passed（已超过当前时间）"
                                                else -> "unknown"
                                            }
                                            writeServiceLog("schedule", "buildPlaybackSchedule: API补充获取 SKIP ${ep.id} (${ep.title}) - $reason2")
                                        }
                                    }
                                }
                            } catch (e: Exception) {
                                writeServiceLog("schedule", "buildPlaybackSchedule: API补充获取 第${dayOffset}天 失败，继续下一天: ${e.message}")
                            }
                        }
                    }
                } catch (e: Exception) {
                    writeServiceLog("schedule", "buildPlaybackSchedule: API补充获取失败: ${e.message}")
                }
            }
        }

        // v3.1.259-fix: 最终兜底——跨天补拉不足时，从该电台已有列表中"循环回绕"补齐节目，
        // 保证播放计划始终有 FUTURE_PLAN_COUNT 个后续可播节目，杜绝界面提示"暂无后续播放计划"。
        // 根因（schedule.log v3.1.256/258 佐证）：长假断更/频道无新档期时，preCache 被 prune 清空，
        // combinedList 只剩当天(savedList)少量档位；当当前节目恰处于当天靠后档位（如 -9 下班路上），
        // 其后仅剩的档位又多被 disliked 过滤，跨天补拉又因远端未来日期返回空而未命中，
        // 最终 nextPlanned=0/1，且"手动切换节目"也一样补不满。
        // 兜底：从 combinedList 当前节目之后的位置开始，循环扫描整个电台已有列表，
        // 复用"仍未播、非 disliked、非 no-preprocess"的真实节目补足名额，确保计划永不落空。
        if (nextPlanned.size < FUTURE_PLAN_COUNT) {
            val poolSize = combinedList.size
            if (poolSize > 0) {
                val starting = if (currentIdx >= 0) (currentIdx + 1) % poolSize else 0
                var scan = 0
                var added = 0
                while (nextPlanned.size < FUTURE_PLAN_COUNT && scan < poolSize) {
                    val ep = combinedList[(starting + scan) % poolSize]
                    scan++
                    val alreadyPlanned = nextPlanned.any { it.id.isNotBlank() && it.id == ep.id }
                    if (alreadyPlanned || (ep.id != null && ep.id == curId)) continue
                    // v3.1.261-fix: 兜底循环补齐会回绕列表开头，可能把"早于当前节目日期"的节目
                    // (例如播放 04-02 时把 04-01)卷进计划 —— 用户日志"播放4月2日节目，计划却是4月1日"。
                    // 主前向扫描有 isEarlierDay 守卫，此处回绕路径缺失才导致跨天日期倒退。补上同一守卫，
                    // 只允许复用"当前节目当天及之后"的节目；同天回绕复用(较早档位)保留原设计。
                    // v3.1.270-fix: 守卫恒为严格（v3.1.264 的放宽已随主扫描一并移除），
                    // 兜底循环同样禁止早于当前节目日期的旧节目入计划。
                    val epDate3 = ep.broadcastAt?.take(10)
                    val isEarlierDay3 = curDateStr != null && epDate3 != null && epDate3 < curDateStr
                    if (isEarlierDay3) {
                        writeServiceLog("schedule", "buildPlaybackSchedule: 兜底循环补齐 SKIP ${ep.id}（${epDate3} 早于当前 ${curDateStr}，回绕禁止入计划）")
                        continue
                    }
                    // v3.2.20-fix: 同天"已播时段"守卫——回绕到当天更早时段的节目禁止入计划。
                    // 根因（schedule.log 佐证 13:23：播放 06-12-9 下班路上17:30 时，兜底回绕把同天
                    // 06-12-1 唱行早高峰07:00、06-12-3 旅行大玩家09:30 又补进计划，用户反馈
                    // "6月13日后边异常出现6月12日的节目"）。同天更早档位已被当前节目覆盖/播过，
                    // 复用会造成"计划日期回退到当天已播时段"的观感。仅当当前节目与候选节目都有
                    // 有效 startTime 时启用；startTime 缺失（0）时不启用，避免误杀无法判断的节目。
                    val curStartForFill = currentEpisode?.startTime ?: 0L
                    if (epDate3 == curDateStr && curStartForFill > 0 && ep.startTime > 0 && ep.startTime <= curStartForFill) {
                        writeServiceLog("schedule", "buildPlaybackSchedule: 兜底循环补齐 SKIP ${ep.id}（${epDate3} 同天时段 ${ep.startTime} 不晚于当前 ${curStartForFill}，已播回绕禁止入计划）")
                        continue
                    }
                    val dId = settings.isDisliked(ep.id)
                    val dTitle = settings.isDislikedByTitle(ep.stationId, ep.title)
                    val noPre = settings.isNoPreprocess(ep.id ?: "")
                    if (dId || dTitle || noPre) continue
                    nextPlanned.add(ep)
                    added++
                }
                if (added > 0) {
                    writeServiceLog("schedule", "buildPlaybackSchedule: 兜底循环补齐 ${added} 个（复用该电台${poolSize}条，扫描${scan}次）")
                }
            }
        }

        // 更新futurePlannedEpisodes
        // v3.1.xxx: 对每个节目进行富化，确保标题/起止时间完整
        val enrichedPlanned = nextPlanned.map { enrichEpisodeFromDbIfNeeded(it) }
        synchronized(futurePlannedEpisodes) {
            futurePlannedEpisodes.clear()
            futurePlannedEpisodes.addAll(enrichedPlanned)
        }

        // v3.1.197-fix: 为播放计划中的每个节目预加载真实分段，确保切换节目时分段已就绪。
        // 根因：之前仅在playEpisode()时同步加载当前节目的分段，但当用户连续跳转（如segment导航
        // 跨越多个节目）时，目标节目的分段可能还未加载到内存。如果该节目DB中有真实分段（来自
        // preSegmentFixed或模型预分段），但getSegmentList()因内存为空而回退到固定分段，导致
        // 15分钟跳转问题。预加载后，playEpisode()的voiceSegments已有分段，getSegmentList()的
        // 第1步（内存检查）直接返回，不会回退到第4步。
        for (ep in enrichedPlanned) {
            val epId = ep.id
            if (!epId.isNullOrBlank()) {
                loadEpisodeSegmentsFromDb(ep)
            }
        }

        // 构建日志
        val sb = StringBuilder("播放计划: 后续${nextPlanned.size}个节目")
        nextPlanned.forEachIndexed { i, ep ->
            val timeStr = if (ep.startTime > 0) {
                val sdf = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                sdf.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
                sdf.format(java.util.Date(ep.startTime))
            } else {
                ep.broadcastAt?.take(16) ?: "未知时间"
            }
            sb.append("\n  ${i+1}. ${ep.title} ($timeStr)")
        }

        // 检查时间间隔异常（>10分钟视为异常）
        if (nextPlanned.size >= 2) {
            for (i in 0 until nextPlanned.size - 1) {
                val curr = nextPlanned[i]
                val next = nextPlanned[i + 1]
                if (curr.endTime > 0 && next.startTime > 0) {
                    val gap = next.startTime - curr.endTime
                    if (gap > 600000) { // 10分钟
                        sb.append(" | ⚠异常: ${curr.title}→${next.title}间隔${gap/60000}分钟")
                    }
                }
            }
        }

        // 检查是否有节目被跳过（列表不连续）
        if (nextPlanned.size < FUTURE_PLAN_COUNT) {
            val skipped = FUTURE_PLAN_COUNT - nextPlanned.size
            sb.append(" | 提示: 后续不足${FUTURE_PLAN_COUNT}个节目（缺${skipped}个），可能因跨天或列表结束")
        }

        writeServiceLog("schedule", sb.toString())
        return nextPlanned
    }

    /**
     * v3.1.133: 每次切换节目时更新播放计划：
     * 1. 加载当前节目的真实分段到内存
     * 2. 预载下个节目的真实分段
     * 3. 构建后续5个节目的播放计划列表
     */
    private fun updatePlaybackSchedule() {
        // 1. 加载当前节目的真实分段
        val loaded = loadEpisodeSegmentsFromDb(currentEpisode)
        writeServiceLog("segment", "updatePlaybackSchedule: current episode segments loaded=${loaded}")

        // 2. 预载下个节目的真实分段
        preloadNextEpisodeSegments()

        // 3. 构建播放计划列表
        buildPlaybackSchedule()
    }

    private fun getSegmentList(): List<VoiceSegment> {
        val perfT0 = SystemClock.elapsedRealtime()
        try {
        val episode = currentEpisode
        val segments = episode?.voiceSegments

        // v3.1.127: 三段式优先策略：
        // 1. 内存中有真实分段（非模拟）→ 直接使用，避免DB竞态条件
        // 2. 内存中全为模拟分段或空 → 查DB，数据库可能有预先生成的真实分段
        // 3. DB为空但有内存模拟分段 → 回退到模拟分段（优于生成新分段）
        // 4. 全空 → 生成15分钟固定分段作为最后手段
        //
        // 背景：Episode从API创建时voiceSegments被初始化为8个固定模拟分段（isSimulated=true），
        // 但数据库可能已有预先生成的真实分段（来自patrolSubtitle后台预分段）。
        // v3.1.121移除了模拟分段检查，导致即使DB有真实分段也永远不会被查询到。
        // 本版本重新引入检查，但保留了DB为空时的模拟分段回退机制，避免竞态条件下生成新分段。

        // 第1步：内存中有真实分段 → 直接使用
        // v3.1.178-fix: 移除 isSimulated 检查。loadEpisodeSegmentsFromDb 现在会加载任意分段，
        // 包括 preSegmentFixed 生成的模拟分段，避免 getSegmentList 回退到第4步生成15分钟固定分段。
        // v3.1.197-fix: 如果全是模拟分段，继续查DB获取真实分段，不要原地返回。
        // 根因：v3.1.196为跨天节目创建了8个模拟分段，Step 1直接返回模拟分段导致Step 2的DB查询
        // 永远不会执行，DB中已有的真实分段（来自preSegmentFixed或模型预分段）被忽略。
        // 解决：Step 1只返回包含真实分段的列表；Step 2查DB后Step 3回退到模拟分段。
        if (segments != null && segments.isNotEmpty() && segments.any { !it.isSimulated }) {
            return segments.sortedBy { it.start }
        }

        // 第2步：尝试从数据库加载真实分段
        // v3.2.85: 主线程禁止查库 + Thread.sleep 重试。DB 无分段的长节目会让每次
        // 通知/位置刷新都阻塞主线程 200ms 以上，累积成持续卡顿。
        val episodeId = episode?.id
        if (!episodeId.isNullOrBlank() && Looper.myLooper() != Looper.getMainLooper()) {
            try {
                // v3.1.124: 处理跨天节目ID（以"-cross"结尾）
                val queryId = if (episodeId.endsWith("-cross")) {
                    episodeId.substring(0, episodeId.length - 6)
                } else {
                    episodeId
                }
                // v3.1.270-fix: 跨天节目先精确匹配完整ID（分段可能已保存到-cross自身名下）
                val dbHelper = com.radio.app.database.RadioDatabaseHelper.getInstance(this)
                var dbSegments = if (queryId != episodeId) dbHelper.getVoiceSegments(episodeId) else emptyList()
                // v3.1.142-fix: 最多重试2次，应对saveVoiceSegments的DELETE+INSERT事务窗口
                if (dbSegments.isEmpty()) {
                    dbSegments = dbHelper.getVoiceSegments(queryId)
                    var retryCount = 0
                    while (dbSegments.isEmpty() && retryCount < 2) {
                        try { Thread.sleep(100) } catch (_: InterruptedException) { break }
                        dbSegments = dbHelper.getVoiceSegments(queryId)
                        retryCount++
                    }
                }
                // v3.1.195-fix: 跨天节目精确匹配无结果时，合并各独立部分的分段。
                // v3.1.270-fix: 改用时间段过滤，只合并同一节目时段的分段，避免合并当天无关节目的
                // 分段（旧逻辑LIKE前缀合并会把当天所有节目分段叠加，分段总数暴涨到300+）。
                if (dbSegments.isEmpty() && episodeId.endsWith("-cross")) {
                    val slot = extractTimeSlotFromUrl(episode?.audioUrl)
                    dbSegments = if (slot != null) {
                        dbHelper.getVoiceSegmentsByPrefixAndTime(queryId, slot)
                    } else {
                        emptyList()
                    }
                    if (dbSegments.isEmpty()) {
                        // 兜底：按音频文件名找到对应独立节目ID，精确加载其分段
                        val fileName = episode?.audioUrl?.substringAfterLast("/")?.substringBefore("?")
                        val partEp = fileName?.let { dbHelper.getEpisodeByAudioFileName(it) }
                        if (partEp != null && partEp.id != episodeId) {
                            dbSegments = dbHelper.getVoiceSegments(partEp.id)
                        }
                    }
                    writeServiceLog("segment", "getSegmentList: slot-filtered query for cross-day $episodeId returned ${dbSegments.size} segments (slot=$slot)")
                }
                if (dbSegments.isNotEmpty()) {
                    // v3.1.120: 只要DB有分段就使用，不要生成新的固定分段。
                    episode?.voiceSegments = dbSegments
                    return dbSegments.sortedBy { it.start }
                }
            } catch (_: Exception) {}
        }

        // 第3步：DB为空，但内存有模拟分段 → 回退到模拟分段
        // 这发生在saveVoiceSegments使用DELETE+INSERT导致DB临时为空时，
        // 使用内存中已有的模拟分段比生成新的15分钟分段更合理。
        if (segments != null && segments.isNotEmpty()) {
            return segments.sortedBy { it.start }
        }

        // 第4步：全空 → 生成8等分模拟分段作为最后手段
        // v3.1.196-fix: 改为8等分（与generateSimpleSegments一致），替代原来的15分钟固定分段。
        // 根因：15分钟固定分段对长节目（如2小时）产生8个分段还算合理，但对短节目（如30分钟）
        // 只有2个分段，导航跳转幅度过大。8等分在任何时长下都提供均匀的分段粒度。
        // 同时保存到内存，避免后续调用再次进入第4步。
        val dur = cachedDuration
        if (dur <= 0) return emptyList()
        val simSegCount = 8
        val segDuration = (dur / simSegCount).coerceAtLeast(1L)
        val result = (0 until simSegCount).map { j ->
            VoiceSegment(
                start = j * segDuration,
                end = (j + 1) * segDuration,
                hasVoice = true,
                isSimulated = true
            )
        }
        // 保存到内存，避免后续调用再次回退到第4步
        currentEpisode?.voiceSegments = result
        return result
        } finally { logPerfIfSlow("getSegmentList", perfT0, 10L) }
    }

    fun jumpToNextSegment() {
        // v3.2.104: 延播 5 分钟期间"下一段"不再按整档 15 分钟分段 seek（那会 seek 到 A 半档缓存
        // 不可读区域，触发 onPlayerError 换网络 URL 从 0 在线播整档），而是直接结束延播、
        // 清 5 分钟定时器、删延播缓存，然后按播放计划接下一档。
        if (delayPlayActive) {
            val cacheFile = delayPlayCacheFileName
            writeServiceLog("notification", "jumpToNextSegment: 延播进行中 -> 结束延播并接下一档, " +
                    "延播节目=${delayPlayEpisodeId}, 删除缓存=${cacheFile ?: "无"}")
            writeNotifDetailLog("delayPlay: 用户点下一段，结束延播并接下一档（删除缓存=${cacheFile ?: "无"}）")
            delayPlayActive = false
            delayPlayRunnable?.let { delayPlayHandler.removeCallbacks(it) }
            delayPlayRunnable = null
            releaseDelayPlayCache()
            autoPlayNextEpisode(skipDelayPlay = true)
            return
        }
        val now = System.currentTimeMillis()
        // v2.4.179: Debounce rapid clicks to avoid seek storms.
        if (now - lastSegmentNavTime < SEGMENT_NAV_DEBOUNCE_MS && lastSegmentNavTime > 0) {
            writeServiceLog("notification", "jumpToNextSegment: DROPPED (debounced, ${now - lastSegmentNavTime}ms)")
            return
        }

        // v2.4.181: Sort segments by start time for reliable navigation.
        val segments = getSegmentList().sortedBy { it.start }

        // v2.4.179: Use the last navigation target as the reference while we are still within
        // the chain window. This avoids reading getCurrentPosition() during an active seek.
        val chainElapsed = now - lastSegmentNavTime
        val referencePos = if (lastSegmentNavTarget >= 0 && chainElapsed < SEGMENT_NAV_CHAIN_WINDOW_MS) {
            lastSegmentNavTarget
        } else {
            getCurrentPosition()
        }
        val autoSkipWater = AppSettings.getInstance(this).autoSkipWater
        writeServiceLog("notification", "jumpToNextSegment: segments=${segments.size}, referencePos=$referencePos, autoSkipWater=$autoSkipWater (chain=${chainElapsed}ms)")

        if (segments.isEmpty()) {
            lastSegmentNavTarget = -1L
            // Fallback: skip forward 30 seconds
            val pos = referencePos + 30000
            val dur = cachedDuration
            if (dur > 0 && pos < dur) seekTo(pos)
            return
        }

        // v2.4.181: Find the segment containing referencePos using [start, end) intervals.
        var currentSegmentIdx = -1
        for (i in segments.indices) {
            if (referencePos >= segments[i].start && referencePos < segments[i].end) {
                currentSegmentIdx = i
                break
            }
        }
        if (currentSegmentIdx < 0) {
            // In a gap (or before the first segment): jump to the first segment that starts
            // strictly after referencePos. When auto-skip water is enabled, prefer the next dry segment.
            for (i in segments.indices) {
                if (segments[i].start > referencePos) {
                    val targetPos = if (autoSkipWater) {
                        segments.subList(i, segments.size).firstOrNull { it.isEffectiveDry() }?.start ?: segments[i].start
                    } else {
                        segments[i].start
                    }
                    writeServiceLog("notification", "jumpToNextSegment: in gap, seeking to $targetPos (next ${if (autoSkipWater) "dry " else ""}segment start)")
                    lastSegmentNavTarget = targetPos
                    lastSegmentNavTime = now
                    seekTo(targetPos)
                    return
                }
            }
            // referencePos is after the last segment.
            writeServiceLog("notification", "jumpToNextSegment: referencePos after last segment, crossing to next episode")
            lastSegmentNavTarget = -1L
            crossToNextEpisodeFirstSegment()
            return
        }

        if (currentSegmentIdx >= segments.size - 1) {
            writeServiceLog("notification", "jumpToNextSegment: at last segment, crossing to next episode")
            lastSegmentNavTarget = -1L
            crossToNextEpisodeFirstSegment()
            return
        }

        // v2.4.181: When auto-skip water is enabled, "next segment" means the next dry segment,
        // so we never land on a water segment only to be immediately skipped forward again.
        // When disabled, navigate to the literal next segment.
        val targetPos = if (autoSkipWater) {
            var targetIdx = -1
            for (i in currentSegmentIdx + 1 until segments.size) {
                if (segments[i].isEffectiveDry()) {
                    targetIdx = i
                    break
                }
            }
            if (targetIdx < 0) {
                writeServiceLog("notification", "jumpToNextSegment: no later dry segment, crossing to next episode")
                lastSegmentNavTarget = -1L
                crossToNextEpisodeFirstSegment()
                return
            }
            segments[targetIdx].start
        } else {
            segments[currentSegmentIdx + 1].start
        }
        writeServiceLog("notification", "jumpToNextSegment: seeking to $targetPos (next ${if (autoSkipWater) "dry " else ""}segment start)")
        lastSegmentNavTarget = targetPos
        lastSegmentNavTime = now
        seekTo(targetPos)
    }

    // [v2.1.4] Cross to previous episode and jump to its last segment
    private fun crossToPrevEpisodeLastSegment() {
        writeServiceLog("notification", "crossToPrevEpisodeLastSegment: START")
        // Use the existing notifyPrevEpisode logic but with a flag to seek to last segment
        crossEpisodeTargetSegment = Pair(false, true)  // (isNext, seekLast)
        notifyPrevEpisode()
    }

    // [v2.1.4] Cross to next episode and jump to its first segment
    private fun crossToNextEpisodeFirstSegment() {
        writeServiceLog("notification", "crossToNextEpisodeFirstSegment: START")
        // v3.1.135: 重置用户seek时间，允许跨节目后正常触发autoPlayNextEpisode
        lastUserSeekWallTime = 0L
        // v3.1.136: 重置末尾seek标志，切换到新节目后允许新节目正常auto-play
        // v3.1.138: 同时重置userSeekOnCurrentEpisode
        lastUserSeekNearEnd = false
        userSeekOnCurrentEpisode = false
        crossEpisodeTargetSegment = Pair(true, false)  // (isNext, seekLast)
        notifyNextEpisode()
    }

    // [v2.1.4] Called after cross-episode switch to seek to the target segment
    private var crossEpisodeTargetSegment: Pair<Boolean, Boolean>? = null  // (isNext, seekLastSegment)
    fun onCrossEpisodeSwitchComplete() {
        crossEpisodeTargetSegment?.let { (_, seekLast) ->
            // v2.4.179: Reset segment-nav chain when crossing episodes so the next segment-button
            // click uses the new episode's current position rather than a stale target.
            lastSegmentNavTarget = -1L
            val segments = getSegmentList()
            if (segments.isNotEmpty()) {
                val autoSkipWater = AppSettings.getInstance(this).autoSkipWater
                // v2.4.181: When auto-skip water is enabled, cross-episode segment navigation should
                // land on a dry segment so the user isn't immediately auto-skipped forward again.
                val targetPos = if (autoSkipWater) {
                    if (seekLast) {
                        segments.lastOrNull { it.isEffectiveDry() }?.start ?: segments.last().start
                    } else {
                        segments.firstOrNull { it.isEffectiveDry() }?.start ?: segments.first().start
                    }
                } else {
                    val targetIdx = if (seekLast) segments.size - 1 else 0
                    segments[targetIdx].start
                }
                writeServiceLog("notification", "onCrossEpisodeSwitchComplete: seeking to pos=$targetPos (seekLast=$seekLast, autoSkipWater=$autoSkipWater)")
                seekTo(targetPos)
            }
            crossEpisodeTargetSegment = null
        }
    }

    /**
     * v2.4.140: 判断某天是否"按周末口径处理"。
     * v3.2.124: 改由 WorkdayCalendar 统一判定（周末 / 法定节假日 / 调休放假）；表外年份回退只看周几。
     */
    private fun isNonWorkdayDate(dateStr: String): Boolean {
        if (dateStr.length < 10) return false
        return try {
            com.radio.app.utils.WorkdayCalendar.isNonWorkday(dateStr)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * v2.4.140: Wrapper around fetchCrossDayEpisode that keeps skipping dates until it finds a
     * cross-day episode that is NOT marked as "no preprocessing needed" and is NOT on a weekend.
     * This prevents "上一集/下一集" from jumping to weekend/no-preprocess episodes.
     */
    private fun fetchCrossDayEpisodeSkippingNoPreprocess(nextDate: Boolean, maxDays: Int = 7): Episode? {
        val originalEpisode = currentEpisode
        val originalUrl = currentPlayingUrl
        var days = 0
        while (days < maxDays) {
            val ep = fetchCrossDayEpisode(nextDate)
            if (ep == null) {
                currentEpisode = originalEpisode
                currentPlayingUrl = originalUrl
                return null
            }
            val dateStr = ep.broadcastAt?.take(10) ?: ""
            val settings = AppSettings.getInstance(this)
            val noPreprocess = settings.isNoPreprocess(ep.id ?: "") || isNonWorkdayDate(dateStr)
            if (!noPreprocess) {
                // Restore original current state; the caller will set the new episode itself.
                currentEpisode = originalEpisode
                currentPlayingUrl = originalUrl
                return ep
            }
            writeServiceLog("notification", "fetchCrossDayEpisodeSkippingNoPreprocess: skipping no-preprocess cross-day episode ${ep.id} (date=$dateStr), will try next date")
            // Advance one more day from this skipped episode.
            currentEpisode = ep
            currentPlayingUrl = ep.audioUrl
            days++
        }
        currentEpisode = originalEpisode
        currentPlayingUrl = originalUrl
        writeServiceLog("notification", "fetchCrossDayEpisodeSkippingNoPreprocess: gave up after $maxDays days, all skipped")
        return null
    }

    private fun fetchCrossDayEpisode(nextDate: Boolean): Episode? {
        writeServiceLog("notification", "fetchCrossDayEpisode: START, nextDate=$nextDate, currentPlayingUrl=$currentPlayingUrl, currentEpisode=${currentEpisode?.title}")
        val curEp = currentEpisode
        val curUrl = currentPlayingUrl

        // Extract station and date from URL or episode
        val stationId: String
        val currentDate: String
        if (curEp != null) {
            stationId = curEp.stationId
            currentDate = curEp.broadcastAt?.take(10) ?: run {
                writeServiceLog("notification", "fetchCrossDayEpisode: RETURN null - currentEpisode.broadcastAt is null or too short")
                return null
            }
        } else if (curUrl.isNotBlank()) {
            // Extract from URL: e.g., sijiache_20240604_0700_0900.mp4
            val urlParts = curUrl.substringAfterLast("/").split("_")
            // Issue 2: If the current episode is a cross-day episode (ID ends with "-cross")
            // the URL may encode a stale date. Fall back to currentEpisode?.broadcastAt?.take(10)
            // when URL parsing fails so targetDate is computed from the real broadcast date.
            val fallbackDate = currentEpisode?.broadcastAt?.take(10)
            if (urlParts.size < 2) {
                if (fallbackDate != null) {
                    stationId = currentEpisode?.stationId ?: urlParts.getOrNull(0) ?: ""
                    currentDate = fallbackDate
                    writeServiceLog("notification", "fetchCrossDayEpisode: URL parse failed (urlParts.size=${urlParts.size}), using broadcastAt fallback=$fallbackDate")
                } else {
                    writeServiceLog("notification", "fetchCrossDayEpisode: RETURN null - urlParts.size=${urlParts.size} < 2, curUrl=$curUrl")
                    return null
                }
            } else {
                stationId = urlParts[0] // "sijiache"
                val datePart = urlParts.getOrNull(1)
                if (datePart == null || datePart.length < 8) {
                    if (fallbackDate != null) {
                        currentDate = fallbackDate
                        writeServiceLog("notification", "fetchCrossDayEpisode: URL date parse failed (datePart=$datePart), using broadcastAt fallback=$fallbackDate")
                    } else {
                        writeServiceLog("notification", "fetchCrossDayEpisode: RETURN null - datePart invalid, datePart=$datePart")
                        return null
                    }
                } else {
                    currentDate = "${datePart.substring(0, 4)}-${datePart.substring(4, 6)}-${datePart.substring(6, 8)}"
                }
            }
        } else {
            writeServiceLog("notification", "fetchCrossDayEpisode: RETURN null - both currentEpisode and currentPlayingUrl are empty")
            return null
        }

        val dateFormat = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault())
        dateFormat.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")

        try {
            val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("Asia/Shanghai"))
            cal.time = dateFormat.parse(currentDate) ?: run {
                writeServiceLog("notification", "fetchCrossDayEpisode: RETURN null - failed to parse currentDate=$currentDate")
                return null
            }
            cal.add(java.util.Calendar.DAY_OF_YEAR, if (nextDate) 1 else -1)
            val targetDate = dateFormat.format(cal.time)

            writeServiceLog("notification", "fetchCrossDayEpisode: fetching $stationId on $targetDate (nextDate=$nextDate), currentDate=$currentDate")
            Log.d(TAG, "fetchCrossDayEpisode: fetching $stationId on $targetDate (nextDate=$nextDate)")

            // [v2.4.81] FIX: Removed the 3-day retry loop that skipped dates.
            // Old behavior: if API returned 0 episodes for 07-31, it advanced to 08-01
            // and returned 08-01 episodes, SKIPPING 07-31 entirely.
            // New behavior: try API once for target date. If 0 episodes, fall through
            // to saved list and URL construction, which correctly handles dates
            // that the API doesn't have but episodes exist for.
            val apiService = com.radio.app.network.EpisodeApiService.getInstance()
            var episodes: List<Episode>? = null
            val fetched = apiService.fetchEpisodesByDateSync(stationId, targetDate)
            writeServiceLog("notification", "fetchCrossDayEpisode: network fetch returned episodes=${fetched?.size ?: "null"} for $stationId on $targetDate")
            if (fetched != null && fetched.isNotEmpty()) {
                episodes = fetched
            }

            if (episodes != null && episodes.isNotEmpty()) {
                val settings = AppSettings.getInstance(this)
                val result = if (nextDate) {
                    episodes.firstOrNull { !settings.isDisliked(it.id) && !settings.isDislikedByTitle(it.stationId, it.title) && !settings.isNoPreprocess(it.id ?: "") }
                } else {
                    episodes.lastOrNull { !settings.isDisliked(it.id) && !settings.isDislikedByTitle(it.stationId, it.title) && !settings.isNoPreprocess(it.id ?: "") }
                }
                if (result != null) {
                    writeServiceLog("notification", "fetchCrossDayEpisode: RETURN result from network - title=${result.title}, id=${result.id}, broadcastAt=${result.broadcastAt}")
                    Log.d(TAG, "fetchCrossDayEpisode: found ${result.title} from network")
                    // v3.1.204: 保存到独立的跨天key，不再覆盖当天的savedList
                    // 根因：用saveEpisodeList覆盖后，autoPlayNextEpisode/buildPlaybackSchedule找不到当天节目ID
                    saveCrossDayEpisodeList(episodes)
                    return result
                } else {
                    writeServiceLog("notification", "fetchCrossDayEpisode: network episodes found but all disliked/filtered (count=${episodes.size})")
                }
            }

            // Fallback: try saved episode list (cross-day specific key first, fall back to main key)
            writeServiceLog("notification", "fetchCrossDayEpisode: network fetch failed or no result, trying saved list")
            Log.d(TAG, "fetchCrossDayEpisode: network fetch failed, trying saved list")
            // v3.1.204: 读取跨天独立存储，避免覆盖当天savedList后找不到跨天数据
            val savedList = loadCrossDayEpisodeList().ifEmpty { loadEpisodeList() }
            val targetEpisodes = savedList.filter { it.broadcastAt?.startsWith(targetDate) == true && it.stationId == stationId }
            writeServiceLog("notification", "fetchCrossDayEpisode: saved list filtered - savedListSize=${savedList.size}, targetEpisodesSize=${targetEpisodes.size} for $stationId on $targetDate")
            if (targetEpisodes.isNotEmpty()) {
                val settings = AppSettings.getInstance(this)
                val result = if (nextDate) {
                    targetEpisodes.firstOrNull { !settings.isDisliked(it.id) && !settings.isDislikedByTitle(it.stationId, it.title) && !settings.isNoPreprocess(it.id ?: "") }
                } else {
                    targetEpisodes.lastOrNull { !settings.isDisliked(it.id) && !settings.isDislikedByTitle(it.stationId, it.title) && !settings.isNoPreprocess(it.id ?: "") }
                }
                if (result != null) {
                    writeServiceLog("notification", "fetchCrossDayEpisode: RETURN result from saved list - title=${result.title}, id=${result.id}, broadcastAt=${result.broadcastAt}")
                    Log.d(TAG, "fetchCrossDayEpisode: found ${result.title} from saved list")
                    return result
                } else {
                    writeServiceLog("notification", "fetchCrossDayEpisode: saved list target episodes found but all disliked/filtered (count=${targetEpisodes.size})")
                }
            }

            // Final fallback: construct URL directly from pattern
            writeServiceLog("notification", "fetchCrossDayEpisode: network and saved list both failed, trying URL construction")
            val curUrl = currentPlayingUrl ?: currentEpisode?.audioUrl ?: ""
            if (curUrl.isNotBlank()) {
                // Extract date from URL: sijiache_20240604_0700_0900.mp4
                val dateMatch = Regex("(\\d{4})(\\d{2})(\\d{2})").find(curUrl)
                if (dateMatch != null) {
                    val newDateStr = targetDate.replace("-", "") // "20240605"

                    // v3.1.204: URL构造时优先读取跨天存储（含之前获取的跨天节目详情），回退到当天列表
                    val episodeList = loadCrossDayEpisodeList().ifEmpty { loadEpisodeList() }
                    writeServiceLog("notification", "fetchCrossDayEpisode: URL construction - episodeList.size=${episodeList.size}, stationId=$stationId, targetDate=$targetDate")
                    if (episodeList.isEmpty()) {
                        writeServiceLog("notification", "fetchCrossDayEpisode: WARNING - episodeList is EMPTY, cannot find matching title")
                    } else {
                        writeServiceLog("notification", "fetchCrossDayEpisode: episodeList titles=${episodeList.map { "${it.id}:${it.title}:${it.broadcastAt?.take(10)}" }.take(5)}")
                    }
                    // Issue 2: Find first/last NON-DISLIKED episode's time slot for cross-day.
                    // 跨天切换节目的逻辑与时间段无关，仅仅是跳过不喜欢的而已。
                    // 如果当天剩下的节目都是不喜欢的，那就取第2天的节目；上一个节目的逻辑也是这样。
                    val settings = AppSettings.getInstance(this)
                    val targetTimeSlot = if (nextDate) {
                        // v3.1.252-fix: 前向跨天时段必须"延续当前正播节目的时段"，而不是取"列表第一个非不喜欢节目"。
                        // 根因（notification.log 佐证）：用户把早期档(如 -0 音乐自动驾驶)标为不喜欢/无需预处理后，
                        // firstNonDisliked 几乎恒为 07:00 的「唱行早高峰」→ 每次跨天都构造次日 0700_0900 早间档，
                        // 导致连续播放跨天后反复只播早间节目（用户反馈：连续三天只播放早间节目）。
                        // 修复：从当前节目自身 URL 解析时段(如 sijiache_20250327_0700_0900 → 0700_0900)续播。
                        val curParts = curUrl.substringAfterLast("/").substringBefore(".").split("_")
                        val curSlot = if (curParts.size >= 4 &&
                            curParts[2].matches(Regex("\\d{4}")) && curParts[3].matches(Regex("\\d{4}"))) {
                            "${curParts[2]}_${curParts[3]}"
                        } else null
                        if (curSlot != null) {
                            curSlot
                        } else {
                            // 兜底：解析失败才用列表第一个非不喜欢节目
                            val firstNonDisliked = episodeList.firstOrNull { ep ->
                                !settings.isDisliked(ep.id) && !settings.isDislikedByTitle(ep.stationId, ep.title)
                            }
                            firstNonDisliked?.audioUrl?.let { url ->
                                val parts = url.substringAfterLast("/").substringBefore(".").split("_")
                                if (parts.size >= 4) "${parts[2]}_${parts[3]}" else "0700_0900"
                            } ?: "0700_0900"
                        }
                    } else {
                        // Going backward: find last non-disliked episode's time slot
                        val lastNonDisliked = episodeList.lastOrNull { ep ->
                            !settings.isDisliked(ep.id) && !settings.isDislikedByTitle(ep.stationId, ep.title)
                        }
                        lastNonDisliked?.audioUrl?.let { url ->
                            val parts = url.substringAfterLast("/").substringBefore(".").split("_")
                            if (parts.size >= 4) "${parts[2]}_${parts[3]}" else "1700_1900"
                        } ?: "1700_1900"
                    }
                    writeServiceLog("notification", "fetchCrossDayEpisode: targetTimeSlot=$targetTimeSlot (nextDate=$nextDate, filtered by dislike)")

                    // Construct new URL with target time slot
                    val stationPart = curUrl.substringAfterLast("/").substringBefore("_")
                    val pathPrefix = curUrl.substringBeforeLast("/").substringBeforeLast("/")
                    val newUrl = "$pathPrefix/jmd_$newDateStr/${stationPart}_${newDateStr}_$targetTimeSlot.mp4"

                    writeServiceLog("notification", "fetchCrossDayEpisode: constructed URL: $newUrl")

                    // Issue 2: Find matching title from episode list for the SAME time slot on the TARGET date.
                    val targetStart = targetTimeSlot.substringBefore("_")
                    val targetEnd = targetTimeSlot.substringAfter("_")
                    val targetDateFormatted = "${newDateStr.substring(0, 4)}-${newDateStr.substring(4, 6)}-${newDateStr.substring(6, 8)}"
                    // First, look for an episode on the target date with the same time slot
                    val matchEpisode = episodeList.firstOrNull { ep ->
                        val epDate = ep.broadcastAt?.take(10) ?: ""
                        val epUrl = ep.audioUrl ?: ""
                        epDate == targetDateFormatted && ep.stationId == stationId &&
                            epUrl.contains("_${targetStart}_") && epUrl.contains("_${targetEnd}.") &&
                            !settings.isDisliked(ep.id) && !settings.isDislikedByTitle(ep.stationId, ep.title)
                    }
                    // Fallback: look for any episode with the same time slot (any date)
                    val matchEpisodeFallback = matchEpisode ?: episodeList.firstOrNull { ep ->
                        val epUrl = ep.audioUrl ?: ""
                        ep.stationId == stationId &&
                            epUrl.contains("_${targetStart}_") && epUrl.contains("_${targetEnd}.") &&
                            !settings.isDisliked(ep.id) && !settings.isDislikedByTitle(ep.stationId, ep.title)
                    }

                    val dateDisplay = if (newDateStr.length >= 8) "${newDateStr.substring(4, 6)}月${newDateStr.substring(6, 8)}日" else ""
                    // [v2.0.98] Fix: Ensure stationName is never empty
                    val stationName = currentEpisode?.stationName?.takeIf { it.isNotBlank() } ?: stationPart
                    val timeDisplay = if (targetStart.length >= 4 && targetEnd.length >= 4) {
                        "${targetStart.substring(0, 2)}:${targetStart.substring(2, 4)}-${targetEnd.substring(0, 2)}:${targetEnd.substring(2, 4)}"
                    } else ""
                    // [v2.0.98] Fix: Use real episode title when available (from matchEpisodeFallback).
                    // v2.4.94: Do NOT construct title from stationName + date + time — that causes
                    // notification title confusion (title becomes "电台名 日期 时间段"). Date and time
                    // are already shown in the notification subtext. Use real title only, or a simple
                    // fallback like station name alone.
                    val realTitle = matchEpisodeFallback?.title ?: matchEpisode?.title
                    val constructedTitle: String = if (!realTitle.isNullOrBlank()) {
                        realTitle!!
                    } else {
                        // v2.4.94: Try to find title from episode_info DB table
                        val dbEpisodeId = "${stationId}-$targetDate"
                        val dbEp = try {
                            com.radio.app.database.RadioDatabaseHelper.getInstance(this@RadioPlaybackService)
                                .getEpisodeInfo(dbEpisodeId)
                        } catch (_: Exception) { null }
                        val dbTitle = dbEp?.title?.takeIf { it.isNotBlank() && !it.startsWith("广播节目录音") }
                        if (!dbTitle.isNullOrBlank()) {
                            dbTitle!!
                        } else {
                            // v2.4.94: Use station name only, NOT date+time (they're in subtext)
                            stationName.takeIf { it.isNotBlank() } ?: "广播节目"
                        }
                    }

                    // [v2.0.43] Issue 1 Fix: Calculate duration from time slot to avoid duration=0
                    // duration=0 causes savedPos validation to fail in PlayerActivity, leading to progress regression
                    val calculatedDuration = try {
                        val timeParts = targetTimeSlot.split("_")
                        if (timeParts.size >= 2) {
                            val startMin = timeParts[0].substring(0, 2).toInt() * 60 + timeParts[0].substring(2, 4).toInt()
                            val endMin = timeParts[1].substring(0, 2).toInt() * 60 + timeParts[1].substring(2, 4).toInt()
                            ((endMin - startMin).coerceAtLeast(0) * 60 * 1000).toLong()  // milliseconds
                        } else {
                            7200_000L  // Default 2 hours
                        }
                    } catch (_: Exception) {
                        7200_000L  // Default 2 hours
                    }

                    // v3.1.196-fix: 为跨天节目创建8个模拟分段，防止getSegmentList()回退到15分钟固定分段。
                    // 根因：普通API节目通过generateSimpleSegments()创建8个模拟分段，但跨天节目通过
                    // fetchCrossDayEpisode()创建时voiceSegments默认为emptyList()，如果preSegmentFixed()
                    // 尚未完成（异步预生成），getSegmentList()的Step 1（内存检查）和Step 2（DB查询）都失败，
                    // 最终回退到Step 4生成15分钟固定分段，导致分段导航跳15分钟。
                    val simSegCount = 8
                    val simSegDuration = (calculatedDuration / simSegCount).coerceAtLeast(1L)
                    val simulatedSegments = (0 until simSegCount).map { j ->
                        VoiceSegment(
                            start = j * simSegDuration,
                            end = (j + 1) * simSegDuration,
                            hasVoice = true,
                            label = "节目内容",
                            isSimulated = true
                        )
                    }
                    val newEpisode = Episode(
                        id = "${stationId}-$targetDate-cross",  // [v2.1.6] Use stationId not stationPart
                        title = constructedTitle,
                        stationId = currentEpisode?.stationId ?: stationPart,
                        // [v2.0.93] Fix: Set stationName to prevent empty string in Episode object.
                        // Previously stationName was not passed, defaulting to "" in Episode data class.
                        stationName = stationName,  // [v2.0.98] Use non-empty stationName from above
                        audioUrl = newUrl,
                        // [v2.0.92] Fix: Include time part in broadcastAt (length >= 16) so that
                        // playEpisode() can parse notificationDate and notificationTimeRange correctly.
                        // Previously only "2024-07-11" (10 chars) caused fallback to URL regex parsing.
                        broadcastAt = if (targetStart.length >= 4) {
                            "${newDateStr.substring(0, 4)}-${newDateStr.substring(4, 6)}-${newDateStr.substring(6, 8)}T${targetStart.substring(0, 2)}:${targetStart.substring(2, 4)}"
                        } else {
                            "${newDateStr.substring(0, 4)}-${newDateStr.substring(4, 6)}-${newDateStr.substring(6, 8)}"
                        },
                        duration = calculatedDuration,
                        voiceSegments = simulatedSegments
                    )
                    // Check if the constructed episode's title is disliked
                    if (settings.isDislikedByTitle(newEpisode.stationId, newEpisode.title)) {
                        writeServiceLog("notification", "fetchCrossDayEpisode: constructed episode title '${newEpisode.title}' is disliked, returning null")
                        return null
                    }
                    writeServiceLog("notification", "fetchCrossDayEpisode: RETURN constructed episode: ${newEpisode.title}, url=${newEpisode.audioUrl}")
                    return newEpisode
                }
            }

            writeServiceLog("notification", "fetchCrossDayEpisode: RETURN null - all methods failed (network, saved list, URL construction)")
        } catch (e: Exception) {
            writeServiceLog("notification", "fetchCrossDayEpisode: RETURN null - exception: ${e.message}")
            Log.e(TAG, "fetchCrossDayEpisode error", e)
        }
        writeServiceLog("notification", "fetchCrossDayEpisode: END - returning null, nextDate=$nextDate")
        return null
    }

    private fun notifyPrevEpisode() {
        writeServiceLog("notification", "notifyPrevEpisode: BEFORE switch - current title='${currentEpisode?.title}', date='$notificationDate', timeRange='$notificationTimeRange'")
        writeServiceLog("notification", "notifyPrevEpisode: called, currentEpisode=${currentEpisode?.title ?: "null"}")
        val settings = AppSettings.getInstance(this)
        val curId = currentEpisode?.id
        if (curId == null) {
            writeServiceLog("notification", "notifyPrevEpisode: currentEpisode is null, cannot switch")
            showEpisodeSwitchFailedNotification("无法切换到上一个节目：当前无播放节目")
            return
        }

        // Try preCacheList first
        // v3.1.257: 统一基于净化后的预缓存队列，避免旧大列表被再次写回
        val preCacheList = prunePreCacheList()
        val savedList = loadEpisodeList()
        writeServiceLog("notification", "notifyPrevEpisode: searching for prev of curId=$curId, preCacheList.size=${preCacheList.size}, savedList.size=${savedList.size}")
        writeServiceLog("notification", "notifyPrevEpisode: preCacheList episodes: ${preCacheList.map { "${it.id}:${it.title}" }.take(5)}")
        writeServiceLog("notification", "notifyPrevEpisode: curId in preCacheList: ${preCacheList.any { it.id == curId }}, curId in savedList: ${savedList.any { it.id == curId }}")
        var prevEpisode = findPrevInList(preCacheList, curId, settings)
        // Fallback to saved episode list
        if (prevEpisode == null) {
            prevEpisode = findPrevInList(savedList, curId, settings)
        }
        // [v2.1.5] Anti-loop: if prevEpisode is the same as current, don't switch
        if (prevEpisode != null && prevEpisode.id == curId) {
            writeServiceLog("notification", "notifyPrevEpisode: [ANTI-LOOP] prevEpisode.id == curId ($curId), skipping to cross-day")
            prevEpisode = null
        }

        if (prevEpisode != null) {
            val episodeKey = prevEpisode.id ?: ""
            val savedPos = if (episodeKey.isNotBlank()) getSharedPreferences("playback_positions", MODE_PRIVATE).getLong(episodeKey, -1L) else -1L
            val startPos = if (savedPos > 0) savedPos else -1L
            playEpisode(prevEpisode, false, startPos)
            writeServiceLog("notification", "notifyPrevEpisode: AFTER switch - new title='${prevEpisode.title}', new date='$notificationDate', new timeRange='$notificationTimeRange', fullSubText='${buildNotificationSubText()}'")
            callback?.onEpisodeChanged(prevEpisode)
            // Also send broadcast for UI update
            val intent = Intent(BROADCAST_STATE_CHANGED).apply {
                putExtra(EXTRA_IS_PLAYING, true)
                putExtra("episode_title", prevEpisode.title)
                putExtra("episode_id", prevEpisode.id)
            }
            LocalBroadcastManager.getInstance(this).sendBroadcast(intent)
        } else {
            // Try cross-day fetch before giving up
            writeServiceLog("notification", "notifyPrevEpisode: no more episodes in current list, trying cross-day fetch (previous day)")
            val crossDayEp = fetchCrossDayEpisodeSkippingNoPreprocess(nextDate = false)
            if (crossDayEp != null) {
                writeServiceLog("notification", "notifyPrevEpisode: cross-day episode found: ${crossDayEp.title}")
                // Issue 2 Fix: 将跨天节目加入 preCacheList，以便后续搜索能找到它，
                // 避免只在 2 天节目（2024-06-19 / 2024-06-20）之间反复循环。
                val preCacheListForCross = loadPreCacheList().toMutableList()
                if (preCacheListForCross.none { it.id == crossDayEp.id }) {
                    preCacheListForCross.add(crossDayEp)
                    savePreCacheList(preCacheListForCross)
                    writeServiceLog("notification", "notifyPrevEpisode: added cross-day episode to preCacheList: ${crossDayEp.id}")
                }
                val episodeKey = crossDayEp.id ?: ""
                val savedPos = if (episodeKey.isNotBlank()) getSharedPreferences("playback_positions", MODE_PRIVATE).getLong(episodeKey, -1L) else -1L
                val startPos = if (savedPos > 0) savedPos else -1L
                playEpisode(crossDayEp, false, startPos)
                callback?.onEpisodeChanged(crossDayEp)
                val intent = Intent(BROADCAST_STATE_CHANGED).apply {
                    putExtra(EXTRA_IS_PLAYING, true)
                    putExtra("episode_title", crossDayEp.title)
                    putExtra("episode_id", crossDayEp.id)
                }
                LocalBroadcastManager.getInstance(this).sendBroadcast(intent)
                return
            }
            writeServiceLog("notification", "notifyPrevEpisode: no more episodes available (cross-day also failed)")
            showEpisodeSwitchFailedNotification("已经是第一个节目了")
        }
    }
    private fun notifyNextEpisode() {
        writeServiceLog("notification", "notifyNextEpisode: BEFORE switch - current title='${currentEpisode?.title}', date='$notificationDate', timeRange='$notificationTimeRange'")
        writeServiceLog("notification", "notifyNextEpisode: called, currentEpisode=${currentEpisode?.title ?: "null"}")
        val settings = AppSettings.getInstance(this)
        val curId = currentEpisode?.id
        if (curId == null) {
            writeServiceLog("notification", "notifyNextEpisode: currentEpisode is null, cannot switch")
            showEpisodeSwitchFailedNotification("无法切换到下一个节目：当前无播放节目")
            return
        }

        // Try preCacheList first
        // v3.1.257: 统一基于净化后的预缓存队列，避免旧大列表被再次写回
        val preCacheList = prunePreCacheList()
        val savedList = loadEpisodeList()
        writeServiceLog("notification", "notifyNextEpisode: searching for next of curId=$curId, preCacheList.size=${preCacheList.size}, savedList.size=${savedList.size}")
        writeServiceLog("notification", "notifyNextEpisode: preCacheList episodes: ${preCacheList.map { "${it.id}:${it.title}" }.take(5)}")
        writeServiceLog("notification", "notifyNextEpisode: curId in preCacheList: ${preCacheList.any { it.id == curId }}, curId in savedList: ${savedList.any { it.id == curId }}")

        // v3.2.48-fix: "下一片段"跨节目优先按播放计划队列切换（与节目自然播完的
        // autoPlayNextEpisode 同源），修复"不按播放计划切换节目"。
        // 根因：本函数原先只在 preCacheList/savedList 中按列表顺序 findNextInList，
        // 完全不读取 buildPlaybackSchedule 构建的播放计划 futurePlannedEpisodes，
        // 与 autoPlayNextEpisode 走两条不同路径。列表查找遇到当前节目不在预缓存列表
        // （如跨天构造节目）、列表被旧数据污染、或同日找不到项时走独立的 cross-day 获取，
        // 选出的节目与播放计划显示的下一个不一致。
        // 现在与 autoPlayNextEpisode 一致：从播放计划队列取（取走即删除、跳过早于当前
        // 日期的旧数据、跳过不喜欢/免预处理节目）；队列为空时回退原有列表查找逻辑。
        val plannedFromQueue: Episode? = synchronized(futurePlannedEpisodes) {
            val iterator = futurePlannedEpisodes.iterator()
            val curDateCmp = currentEpisode?.broadcastAt?.take(10)
            var found: Episode? = null
            while (iterator.hasNext()) {
                val ep = iterator.next()
                iterator.remove()
                val epDateCmp = ep.broadcastAt?.take(10)
                // 队列残留的更早日期旧数据直接丢弃（与 autoPlayNextEpisode 同防线）
                if (curDateCmp != null && epDateCmp != null && epDateCmp < curDateCmp) continue
                // 防环：计划队列基准过时导致取到当前节目自己
                if (ep.id == curId) continue
                if (!settings.isDisliked(ep.id ?: "") && !settings.isDislikedByTitle(ep.stationId, ep.title)
                    && !settings.isNoPreprocess(ep.id ?: "")) {
                    found = ep
                    writeServiceLog("notification", "notifyNextEpisode: 播放计划队列 -> ${ep.title} (${ep.id}) (date=${ep.broadcastAt?.take(10)})")
                    break
                }
            }
            found
        }
        var nextEpisode: Episode? = plannedFromQueue
        // Fallback: 播放计划队列不可用时，回退原有 preCacheList/savedList 列表查找
        if (nextEpisode == null) {
            writeServiceLog("notification", "notifyNextEpisode: 播放计划队列为空，回退列表查找")
            nextEpisode = findNextInList(preCacheList, curId, settings)
        }
        // Fallback to saved episode list
        if (nextEpisode == null) {
            nextEpisode = findNextInList(savedList, curId, settings)
        }
        // v3.1.124: 同样处理savedList被跨天覆盖的问题
        if (nextEpisode == null && savedList.isNotEmpty() && savedList.none { it.id == curId || it.audioUrl == currentPlayingUrl }) {
            val curEp = currentEpisode
            if (curEp != null) {
                val stationId = curEp.stationId
                val dateStr = curEp.broadcastAt?.take(10)
                if (stationId.isNotBlank() && !dateStr.isNullOrBlank() && !curId.endsWith("-cross")) {
                    writeServiceLog("notification", "notifyNextEpisode: curId not found in savedList, fetching fresh list for station=$stationId date=$dateStr")
                    try {
                        val apiService = com.radio.app.network.EpisodeApiService.getInstance()
                        val freshEpisodes = apiService.fetchEpisodesByDateSync(stationId, dateStr)
                        if (!freshEpisodes.isNullOrEmpty()) {
                            saveEpisodeList(freshEpisodes)
                            nextEpisode = findNextInList(freshEpisodes, curId, settings)
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "notifyNextEpisode: failed to refresh episode list", e)
                    }
                }
            }
        }
        // [v2.1.5] Anti-loop: if nextEpisode is the same as current, don't switch
        if (nextEpisode != null && nextEpisode.id == curId) {
            writeServiceLog("notification", "notifyNextEpisode: [ANTI-LOOP] nextEpisode.id == curId ($curId), skipping to cross-day")
            nextEpisode = null
        }

        // v3.1.xxx: 当所有搜索（preCacheList、savedList、fresh API）都失败时，
        // 从preCacheList直接取第一个有效节目，不依赖foundCurrent。
        // 根因：当前节目可能是当天最后一个节目，preCacheList只有后续日期的节目（不含当前节目），
        // savedList也为空，导致findNextInList找不到下一节目，触发跨天获取构造的节目（无标题/起止时间）。
        // 此兜底直接从preCacheList取第一个有效节目，优先使用真实节目而非构造的跨天节目。
        if (nextEpisode == null && preCacheList.isNotEmpty()) {
            for (ep in preCacheList) {
                if (!settings.isDisliked(ep.id) && !settings.isDislikedByTitle(ep.stationId, ep.title)
                    && !settings.isNoPreprocess(ep.id ?: "")) {
                    nextEpisode = ep
                    writeServiceLog("notification", "notifyNextEpisode: fallback scan found next ep ${ep.id} (date=${ep.broadcastAt?.take(10)}, title=${ep.title})")
                    break
                }
            }
        }

        if (nextEpisode != null) {
            val episodeKey = nextEpisode.id ?: ""
            val savedPos = if (episodeKey.isNotBlank()) getSharedPreferences("playback_positions", MODE_PRIVATE).getLong(episodeKey, -1L) else -1L
            val startPos = if (savedPos > 0) savedPos else -1L
            playEpisode(nextEpisode, false, startPos)
            writeServiceLog("notification", "notifyNextEpisode: AFTER switch - new title='${nextEpisode.title}', new date='$notificationDate', new timeRange='$notificationTimeRange', fullSubText='${buildNotificationSubText()}'")
            callback?.onEpisodeChanged(nextEpisode)
            // Also send broadcast for UI update
            val intent = Intent(BROADCAST_STATE_CHANGED).apply {
                putExtra(EXTRA_IS_PLAYING, true)
                putExtra("episode_title", nextEpisode.title)
                putExtra("episode_id", nextEpisode.id)
            }
            LocalBroadcastManager.getInstance(this).sendBroadcast(intent)
        } else {
            // Try cross-day fetch before giving up
            writeServiceLog("notification", "notifyNextEpisode: no more episodes in current list, trying cross-day fetch")
            val crossDayEp = fetchCrossDayEpisodeSkippingNoPreprocess(nextDate = true)
            if (crossDayEp != null) {
                writeServiceLog("notification", "notifyNextEpisode: cross-day episode found: ${crossDayEp.title}")
                // Issue 2 Fix: 将跨天节目加入 preCacheList，以便后续搜索能找到它，
                // 避免只在 2 天节目（2024-06-19 / 2024-06-20）之间反复循环。
                val preCacheListForCross = loadPreCacheList().toMutableList()
                if (preCacheListForCross.none { it.id == crossDayEp.id }) {
                    preCacheListForCross.add(crossDayEp)
                    savePreCacheList(preCacheListForCross)
                    writeServiceLog("notification", "notifyNextEpisode: added cross-day episode to preCacheList: ${crossDayEp.id}")
                }
                val episodeKey = crossDayEp.id ?: ""
                val savedPos = if (episodeKey.isNotBlank()) getSharedPreferences("playback_positions", MODE_PRIVATE).getLong(episodeKey, -1L) else -1L
                val startPos = if (savedPos > 0) savedPos else -1L
                playEpisode(crossDayEp, false, startPos)
                callback?.onEpisodeChanged(crossDayEp)
                val intent = Intent(BROADCAST_STATE_CHANGED).apply {
                    putExtra(EXTRA_IS_PLAYING, true)
                    putExtra("episode_title", crossDayEp.title)
                    putExtra("episode_id", crossDayEp.id)
                }
                LocalBroadcastManager.getInstance(this).sendBroadcast(intent)
                return
            }
            writeServiceLog("notification", "notifyNextEpisode: no more episodes available (cross-day also failed)")
            showEpisodeSwitchFailedNotification("已经是最后一个节目了")
        }
    }

    /**
     * 自动播放下一个节目（服务端直接执行，跳过不喜欢的节目）
     * 然后通过回调通知 Activity 更新 UI
     */
    /** v3.2.93: 是否处于延播 5 分钟状态（供界面层/自动流程区分延播期间）。 */
    fun isDelayPlayActive(): Boolean = delayPlayActive

    // v3.2.93: 延播专用缓存标记（文件名集合，持久化）——预缓存提前下载，5 分钟播完即删除
    private fun delayPlayCachePrefs() = getSharedPreferences("delay_play_cache", MODE_PRIVATE)

    private fun markDelayPlayCacheFile(fileName: String?) {
        if (fileName.isNullOrBlank()) return
        try {
            val prefs = delayPlayCachePrefs()
            val files = prefs.getStringSet("files", emptySet())?.toMutableSet() ?: mutableSetOf()
            // 清理已被删除的旧标记，避免集合无限增长
            val dir = com.radio.app.RadioApplication.getEpisodesCacheDir(this)
            val it = files.iterator()
            while (it.hasNext()) {
                if (!java.io.File(dir, it.next()).exists()) it.remove()
            }
            if (files.add(fileName)) {
                prefs.edit().putStringSet("files", files).apply()
            }
            writePreCacheLog("markDelayPlayCacheFile: $fileName 标记为延播专用缓存（5 分钟播完即删）")
        } catch (_: Exception) {}
    }

    // v3.2.118: 补日志——原来移除标记不留痕，事后分不清是"整档覆盖""播完删除"还是"容量清理"清的
    private fun unmarkDelayPlayCacheFile(fileName: String?, reason: String = "") {
        if (fileName.isNullOrBlank()) return
        try {
            val prefs = delayPlayCachePrefs()
            val files = prefs.getStringSet("files", emptySet())?.toMutableSet() ?: mutableSetOf()
            val removed = files.remove(fileName)
            if (removed) prefs.edit().putStringSet("files", files).apply()
            writePreCacheLog("DELAY-PLAY: unmark files name=$fileName removed=$removed 原因=${reason.ifBlank { "未标注" }}, 剩余=${files.size}")
        } catch (_: Exception) {}
    }

    private fun isDelayPlayCacheFile(fileName: String?): Boolean {
        if (fileName.isNullOrBlank()) return false
        return try {
            delayPlayCachePrefs().getStringSet("files", emptySet())?.contains(fileName) == true
        } catch (_: Exception) { false }
    }

    // v3.2.118: 记录「坏文件」（源文件结构损坏，下载校验不通过）。首次判定时间只记一次，
    // 重复失败不会把时间往后推，保证 48 小时后一定能重新尝试。
    private fun recordBadCacheFile(fileName: String?, reason: String) {
        if (fileName.isNullOrBlank()) return
        var firstTs = System.currentTimeMillis()
        try {
            val prefs = getSharedPreferences(BAD_CACHE_PREFS, MODE_PRIVATE)
            firstTs = prefs.getString(fileName, null)?.substringBefore('|')?.toLongOrNull()
                ?: System.currentTimeMillis()
            prefs.edit().putString(fileName, "$firstTs|$reason").apply()
        } catch (_: Exception) {}
        val tsDesc = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(firstTs))
        writePreCacheLog("BAD-CACHE: 记录坏文件 file=$fileName, 首次判定=$tsDesc, 原因=$reason, " +
                "有效期=${BAD_CACHE_TTL_MS / 3_600_000}h")
        writeServiceLog("notification", "BAD-CACHE: 记录坏文件 file=$fileName, 原因=$reason" +
                "（有效期内不再重下，节目单显示「缓存异常」）")
    }

    /** v3.2.118: 清理过期的坏文件标记（到期即允许重新尝试一次），返回清除条数。 */
    private fun purgeExpiredBadCacheFiles(): Int {
        return try {
            val prefs = getSharedPreferences(BAD_CACHE_PREFS, MODE_PRIVATE)
            val now = System.currentTimeMillis()
            var removed = 0
            for ((k, v) in prefs.all.toMap()) {
                val ts = (v as? String)?.substringBefore('|')?.toLongOrNull() ?: 0L
                if (now - ts > BAD_CACHE_TTL_MS) {
                    prefs.edit().remove(k).apply()
                    removed++
                    writePreCacheLog("BAD-CACHE: 标记到期清除 file=$k（允许重新尝试一次）")
                }
            }
            removed
        } catch (_: Exception) { 0 }
    }

    /** v3.2.107: 现有缓存是否为"只下前 5 分钟"的半档（已打标，或体积明显小于整档；无文件视为半档）。 */
    private fun isDelayPlayPartialCacheForEpisode(ep: Episode?, fileName: String?): Boolean {
        if (fileName.isNullOrBlank()) return false
        if (isDelayPlayCacheFile(fileName)) return true
        val f = try {
            java.io.File(com.radio.app.RadioApplication.getEpisodesCacheDir(this), fileName)
        } catch (_: Exception) { return true }
        if (!f.exists() || f.length() <= 1024) return true
        val durSec = try { if (ep != null) getExpectedAudioDurationMs(ep) / 1000 else 0L } catch (_: Exception) { 0L }
        return if (durSec > 0) f.length() < durSec * 8000L * 0.3 else f.length() < 20L * 1024 * 1024
    }

    /**
     * v3.2.107: 整档文件写入完成后，把同名的 5 分钟半档标记改判为整档。
     * 普通整档只从 files 移除，不写入 full_files（full_files 仅用于延播整档名额统计）。
     */
    private fun clearPartialMarkAfterFullDownload(fileName: String, source: String) {
        if (!isDelayPlayCacheFile(fileName)) return
        unmarkDelayPlayCacheFile(fileName, "整档覆盖半档 source=$source")
        writeServiceLog("notification", "cache: 整档下载完成，$fileName 由 5 分钟半档改判为整档（$source），节目单改显已缓存")
        writePreCacheLog("CACHE: 整档覆盖半档 file=$fileName, source=$source, 已移除 5 分钟标记（普通整档不写入整档延播集合）")
        sendCacheStateChangedBroadcast()
    }

    // v3.2.99: 整档延播缓存集合（key=full_files）。
    // 用于把这些大文件按普通预缓存名额统计，避免"延播免名额"导致整档无限下载。
    private fun markDelayPlayFullCacheFile(fileName: String?) {
        if (fileName.isNullOrBlank()) return
        try {
            val prefs = delayPlayCachePrefs()
            val files = prefs.getStringSet("full_files", emptySet())?.toMutableSet() ?: mutableSetOf()
            if (files.add(fileName)) prefs.edit().putStringSet("full_files", files).apply()
        } catch (_: Exception) {}
    }

    private fun unmarkDelayPlayFullCacheFile(fileName: String?, reason: String = "") {
        if (fileName.isNullOrBlank()) return
        try {
            val prefs = delayPlayCachePrefs()
            val files = prefs.getStringSet("full_files", emptySet())?.toMutableSet() ?: mutableSetOf()
            val removed = files.remove(fileName)
            if (removed) prefs.edit().putStringSet("full_files", files).apply()
            writePreCacheLog("DELAY-PLAY: unmark full_files name=$fileName removed=$removed 原因=${reason.ifBlank { "未标注" }}, 剩余=${files.size}")
        } catch (_: Exception) {}
    }

    /** v3.2.99: 现存整档延播缓存数量（顺带清理已删除文件的标记），按普通预缓存名额统计。 */
    private fun fullDelayCachedFileCount(): Int {
        return try {
            val prefs = delayPlayCachePrefs()
            val files = prefs.getStringSet("full_files", emptySet())?.toMutableSet() ?: return 0
            val dir = com.radio.app.RadioApplication.getEpisodesCacheDir(this)
            var changed = false
            val it = files.iterator()
            while (it.hasNext()) {
                if (!java.io.File(dir, it.next()).exists()) {
                    it.remove()
                    changed = true
                }
            }
            if (changed) prefs.edit().putStringSet("full_files", files).apply()
            files.size
        } catch (_: Exception) { 0 }
    }

    /** v3.2.93: 删除延播专用缓存文件（5 分钟播完调用）。 */
    private fun releaseDelayPlayCache() {
        val fname = delayPlayCacheFileName ?: return
        // v3.2.107: 只删除登记在 delay_play_cache.files 的延播专用缓存；
        // 复用的普通整档缓存必须保留，仅清定时器与标记（原先会无条件删除整个整档文件）。
        if (!isDelayPlayCacheFile(fname)) {
            writeServiceLog("notification", "delayPlay: $fname 不是延播专用缓存（普通整档），保留文件不删除，仅清理延播状态")
            writeNotifDetailLog("delayPlay: 释放延播缓存跳过删除（非延播专用）$fname")
            unmarkDelayPlayFullCacheFile(fname, "延播结束(非延播专用，保留文件)")
            delayPlayCacheFileName = null
            sendCacheStateChangedBroadcast()
            return
        }
        try {
            val f = java.io.File(com.radio.app.RadioApplication.getEpisodesCacheDir(this), fname)
            if (f.exists() && f.delete()) {
                writeServiceLog("notification", "delayPlay: 已删除延播专用缓存 $fname")
            }
        } catch (e: Exception) {
            writeServiceLog("notification", "delayPlay: 删除延播缓存失败 ${e.message}")
        }
        unmarkDelayPlayCacheFile(fname, "延播结束删除文件")
        // v3.2.99: 同时清除整档延播缓存标记，播放完即释放该档占用的名额
        unmarkDelayPlayFullCacheFile(fname, "延播结束释放名额")
        delayPlayCacheFileName = null
        // v3.2.106: 缓存已删除，通知节目单把"缓存 5 分钟"恢复为未缓存
        sendCacheStateChangedBroadcast()
    }

    /**
     * v3.2.93: 取"时间上紧邻的下一档节目"（不区分喜欢/不喜欢）。
     * 只用本地数据（当日节目单 DB + 预缓存队列 + 当日保存列表），避免主线程网络请求。
     * 排序键与 buildPlaybackSchedule 一致：日期 → ID 序号（跨天节目按同名档位归位）→ startTime。
     */
    private fun findNextAdjacentEpisode(): Episode? = findAdjacentNextWithPrev().second

    /**
     * v3.2.114: 取"紧邻下一档"及其前档。
     * 根因（12-18 实测）：原实现只按列表顺序取当前节目的下一条，而列表可能因缺档/乱序
     * 直接跳过中间档——早高峰 -1 之后列表直接给出 11:00 的《数码大玩家》，9:00/10:00 两档缺席，
     * 导致延播播了 11 点的节目。现改为"时间优先"：按 startTime 取时间上紧邻的那一档，
     * 列表顺序与时间顺序不一致时采用时间更早者，并把两侧结果与当前±3 快照写日志便于核对。
     */
    private fun findAdjacentNextWithPrev(): Pair<Episode?, Episode?> {
        val cur = currentEpisode ?: return null to null
        val curId = cur.id ?: ""
        val curDate = cur.broadcastAt?.take(10) ?: ""
        val list = buildAdjacentOrderedList(cur)
        val curIdx = adjacentIndexOf(list, cur)
        if (curIdx < 0) {
            // 兜底：同日期按 ID 序号取当前节目之后的第一条
            val curIdxNum = extractEpisodeIndex(cur)
            if (curDate.isNotBlank() && curIdxNum != Int.MAX_VALUE) {
                val fb = list.firstOrNull {
                    it.broadcastAt?.take(10) == curDate && extractEpisodeIndex(it) > curIdxNum
                }
                return cur to fb
            }
            writeNotifDetailLog("delayPlay: 当前节目不在本地节目单中，无法定位时间上紧邻的下一档")
            return null to null
        }
        var nextByList: Episode? = null
        for (i in (curIdx + 1) until list.size) {
            val ep = list[i]
            if (ep.id == curId) continue
            nextByList = ep
            break
        }
        val curStart = list[curIdx].startTime
        var nextByTime: Episode? = null
        if (curStart > 0) {
            for (ep in list) {
                if (ep.id == curId) continue
                if (ep.startTime <= curStart) continue
                if (nextByTime == null || ep.startTime < nextByTime.startTime) nextByTime = ep
            }
        }
        val nl = nextByList
        val nt = nextByTime
        val picked = when {
            nt == null -> nl
            nl == null -> nt
            nt.startTime < nl.startTime -> nt
            else -> nl
        }
        if (nl != null && nt != null && nl.id != nt.id) {
            val fmt = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US)
                .apply { timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai") }
            writeNotifDetailLog("delayPlay: 紧邻目标校正——列表顺序=${nl.title}(${fmt.format(nl.startTime)}), " +
                "时间紧邻=${nt.title}(${fmt.format(nt.startTime)}), 采用时间优先")
        }
        // 诊断快照：当前±3，用于定位列表缺档/乱序（下次复现可直接看出少哪一档）
        try {
            val fmt = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US)
                .apply { timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai") }
            val lo = (curIdx - 1).coerceAtLeast(0)
            val hi = (curIdx + 3).coerceAtMost(list.size - 1)
            val snap = (lo..hi).joinToString(" | ") { i ->
                val ep = list[i]
                val mark = if (i == curIdx) "*" else ""
                "$mark${fmt.format(ep.startTime)}:${ep.title}(${ep.id})"
            }
            writePreCacheLog("DELAY-PLAY: 紧邻快照(listSize=${list.size}, curIdx=$curIdx): $snap")
        } catch (_: Exception) {}
        // 前档：时间紧邻目标在列表中的上一条（用于判定"喜欢→不喜欢"切换点）
        val prev = if (picked != null) {
            val pi = list.indexOfFirst { it.id == picked.id }
            if (pi > 0) list[pi - 1] else null
        } else null
        return prev to picked
    }

    /**
     * v3.2.101: 取"当前播放位置之后最近的 喜欢→不喜欢 切换点"（延播测试用）。
     * 判定与预缓存延播目标一致：前一档非不喜欢、当档不喜欢且非当天首档、满足延播候选条件。
     */
    private fun findNextDelaySwitchTarget(cur: Episode): Episode? {
        val settings = AppSettings.getInstance(this)
        val list = buildAdjacentOrderedList(cur)
        val curIdx = adjacentIndexOf(list, cur)
        if (curIdx < 0) {
            writeDelayTestLog("TARGET: 当前节目 ${cur.title}(${cur.id}) 不在本地排序节目单中，无法定位切换点")
            return null
        }
        val dayFirstIndex = HashMap<String, Int>()
        for (i in list.indices) {
            val d = list[i].broadcastAt?.take(10) ?: ""
            if (d.isNotBlank() && !dayFirstIndex.containsKey(d)) dayFirstIndex[d] = i
        }
        for (i in (curIdx + 1) until list.size) {
            val ep = list[i]
            val disliked = settings.isDisliked(ep.id) || settings.isDislikedByTitle(ep.stationId, ep.title)
            if (!disliked) continue
            if (!isDelayPlayCandidate(ep, settings)) continue
            val day = ep.broadcastAt?.take(10) ?: ""
            if (day.isNotBlank() && dayFirstIndex[day] == i) continue
            val prev = if (i > 0) list[i - 1] else null
            val prevDisliked = prev != null &&
                (settings.isDisliked(prev.id) || settings.isDislikedByTitle(prev.stationId, prev.title))
            if (prevDisliked) continue
            writeDelayTestLog("TARGET: 命中切换点 ${ep.title}(${ep.id})，前档=${prev?.title}(${prev?.id})")
            return ep
        }
        return null
    }

    /** v3.2.101: 构建与播放计划一致的排序列表（日期 → 同名档位序号 → startTime）。 */
    private fun buildAdjacentOrderedList(cur: Episode): List<Episode> {
        val curDate = cur.broadcastAt?.take(10) ?: ""
        val pool = mutableListOf<Episode>()
        if (curDate.isNotBlank() && !cur.stationId.isNullOrBlank()) {
            try {
                pool.addAll(RadioDatabaseHelper.getInstance(this)
                    .getEpisodesByDateAndStation(cur.stationId, curDate))
            } catch (_: Exception) {}
        }
        pool.addAll(prunePreCacheList())
        pool.addAll(loadEpisodeList())

        var list = dedupeEpisodesByUrl(pool).distinctBy { it.id }
            .filter { !isPlaceholderTitle(it.title) }
        // startTime 为 0 时从 broadcastAt 推导，保证同日排序稳定
        list = list.map { ep ->
            if (ep.startTime <= 0 && !ep.broadcastAt.isNullOrBlank() && ep.broadcastAt!!.length >= 16) {
                try {
                    val sdf = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.getDefault())
                    sdf.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
                    val parsed = sdf.parse(ep.broadcastAt!!)?.time ?: 0L
                    if (parsed > 0) ep.copy(startTime = parsed) else ep
                } catch (_: Exception) { ep }
            } else ep
        }
        val titleIndexMap = HashMap<String, Int>()
        for (ep in list) {
            if (ep.id?.endsWith("-cross") == true) continue
            val idxNum = extractEpisodeIndex(ep)
            val title = ep.title ?: ""
            if (idxNum != Int.MAX_VALUE && title.isNotBlank()) {
                val prev = titleIndexMap[title]
                if (prev == null || idxNum < prev) titleIndexMap[title] = idxNum
            }
        }
        return list.sortedWith(
            compareBy<Episode> { it.broadcastAt?.take(10) ?: "" }
                .thenBy { ep ->
                    if (ep.id?.endsWith("-cross") == true) titleIndexMap[ep.title ?: ""] ?: Int.MAX_VALUE
                    else extractEpisodeIndex(ep)
                }
                .thenBy { it.startTime }
        )
    }

    /** v3.2.101: 在排序列表中定位当前节目下标（兼容 -cross 与文件名匹配）。 */
    private fun adjacentIndexOf(list: List<Episode>, cur: Episode): Int {
        val curId = cur.id ?: ""
        val curUrl = cur.audioUrl ?: ""
        val curFile = curUrl.substringAfterLast("/").substringBefore(".")
        return list.indexOfFirst { ep ->
            ep.id == curId || (curId.endsWith("-cross") && ep.id == curId.removeSuffix("-cross")) ||
                (curUrl.isNotBlank() && ep.audioUrl == curUrl) ||
                (curFile.isNotBlank() && ep.audioUrl.substringAfterLast("/").substringBefore(".") == curFile)
        }
    }

    /** v3.2.93: 节目是否满足"延播 5 分钟"条件（不喜欢、且非无需预处理）。 */
    private fun isDelayPlayCandidate(ep: Episode?, settings: AppSettings): Boolean {
        if (ep == null) return false
        if (ep.id.isNullOrBlank() || ep.audioUrl.isBlank()) return false
        if (isPlaceholderTitle(ep.title)) return false
        if (settings.isNoPreprocess(ep.id ?: "")) return false
        return settings.isDisliked(ep.id) || settings.isDislikedByTitle(ep.stationId, ep.title)
    }

    /**
     * v3.2.93: 延播 5 分钟入口。
     * 触发条件：开关开启，且"时间上紧邻的下一档节目"是"不喜欢"的（不再看播放计划队列头）。
     * 满足则从头播放该节目前 5 分钟（不受不喜欢限制）；延播节目不进入/不推动播放计划。
     * 到点后按既有播放计划接下一个喜欢的节目，并删除延播专用缓存。
     * 返回 true = 已进入延播，调用方应直接返回。
     */
    private fun startDelayPlayIfNextDisliked(settings: AppSettings): Boolean {
        if (delayPlayActive) return false
        if (!settings.delayPlayNext5Min) return false
        val pair = findAdjacentNextWithPrev()
        val ep = pair.second
        if (!isDelayPlayCandidate(ep, settings)) {
            writeNotifDetailLog("delayPlay: 时间上紧邻的下一档 ${ep?.title}(${ep?.id}) 非延播目标（喜欢/无需预处理/无效），走正常连播")
            return false
        }
        val target = ep!!
        // v3.2.114: 严格按"仅喜欢→不喜欢切换点"规则——前档也是不喜欢时（连续多个不喜欢）
        // 当前档不是切换点，不延播，走正常连播（与预缓存切换点判定保持同一口径）。
        val prevEp = pair.first
        if (prevEp != null && prevEp.id != target.id) {
            val prevDisliked = settings.isDisliked(prevEp.id) ||
                settings.isDislikedByTitle(prevEp.stationId, prevEp.title)
            if (prevDisliked) {
                writeNotifDetailLog("delayPlay: 紧邻下一档 ${target.title}(${target.id}) 的前档 " +
                    "${prevEp.title}(${prevEp.id}) 也是不喜欢，非切换点，不延播（走正常连播）")
                return false
            }
        }
        val delayName = try { extractCacheFileName(target.audioUrl) } catch (_: Exception) { null }
        // v3.2.119: 真正要启动延播这一刻再判一次坏文件——预缓存阶段跳过的坏文件也不该进延播
        //（半档/整档都下不完整，硬进去只会播 5 分钟失败再退回）。标记有效期内直接按「未延播」的
        // 正常顺序继续（等价延播关掉的走向）；到期后 isBadCacheFile 自动清标记，照旧可重试。
        if (isBadCacheFile(this, delayName)) {
            val nowTs = System.currentTimeMillis()
            val markedAt = badCacheFileMarkedAt(this, delayName) ?: nowTs
            val usedMs = (nowTs - markedAt).coerceAtLeast(0L)
            val usedH = String.format(java.util.Locale.US, "%.1f", usedMs / 3_600_000.0)
            val remainH = String.format(java.util.Locale.US, "%.1f",
                (BAD_CACHE_TTL_MS - usedMs).coerceAtLeast(0L) / 3_600_000.0)
            val markedAtDesc = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault())
                .format(java.util.Date(markedAt))
            val markedDesc = "判定时间=$markedAtDesc(${markedAt}ms), 已过=${usedH}h, " +
                "剩余有效期=${remainH}h/${BAD_CACHE_TTL_MS / 3_600_000}h"
            writeNotifDetailLog("DELAY-PLAY: 跳过延播(坏文件) —— 目标 ${target.title}(${target.id}) 缓存 file=$delayName " +
                "已被判为坏文件(MP4结构校验失败), $markedDesc, 原因=${badCacheFileReason(this, delayName) ?: "未知"}; " +
                "本轮不启动延播，按未延播的正常顺序继续（等价延播关闭）")
            writeServiceLog("notification", "DELAY-PLAY: SKIP delay-play badFile ep=${target.id} file=$delayName $markedDesc " +
                "原因=${badCacheFileReason(this, delayName) ?: "未知"}（按未延播正常顺序继续）")
            return false
        }
        delayPlayEpisodeId = target.id
        // v3.2.107: 只有半档才登记为延播专用缓存；已有普通整档缓存直接复用、播完不删除
        if (isDelayPlayPartialCacheForEpisode(target, delayName)) {
            delayPlayCacheFileName = delayName
            markDelayPlayCacheFile(delayName)
        } else {
            delayPlayCacheFileName = null
            writeNotifDetailLog("delayPlay: ${target.title}(${target.id}) 复用普通整档缓存 $delayName，播完不删除")
        }
        writeNotifDetailLog("delayPlay: 接不喜欢节目 ${target.title} (${target.id}) 播前 5 分钟（不进入播放计划，缓存=${delayPlayCacheFileName ?: "普通整档(保留)"}）")
        writeServiceLog("notification", "delayPlay: ${target.title} (${target.id}) 前5分钟开始")
        // 从头播放（显式 0 位置，不沿用旧进度）；playEpisode 保留延播状态并跳过播放计划重建
        playEpisode(target, false, 0L, trustExplicitStartPos = true, delayPlay = true)
        if (currentEpisode?.id != target.id) {
            // 切换未生效（如音频地址异常）：立即退出延播状态，避免后续自动流程一直被跳过
            writeNotifDetailLog("delayPlay: 延播节目切换未生效，放弃本轮延播")
            delayPlayActive = false
            delayPlayEpisodeId = null
            return false
        }
        delayPlayActive = true
        // 5 分钟定时器：删除延播专用缓存，再按既有播放计划接下一个喜欢的节目
        delayPlayRunnable?.let { delayPlayHandler.removeCallbacks(it) }
        val task = Runnable {
            delayPlayActive = false
            val cur = currentEpisode
            if (cur?.id != target.id) {
                writeNotifDetailLog("delayPlay: 5 分钟到，但当前节目已切为 ${cur?.title}，放弃本轮跳转")
                releaseDelayPlayCache()
                return@Runnable
            }
            writeNotifDetailLog("delayPlay: 5 分钟到，当前=${cur?.title}，按播放计划接下一个喜欢的节目（不回填延播节目进度）")
            // 延播期间该节目进度一律未落盘，这里只删缓存，不再清/写任何进度
            releaseDelayPlayCache()
            autoPlayNextEpisode(skipDelayPlay = true)
        }
        delayPlayRunnable = task
        delayPlayHandler.postDelayed(task, 5 * 60 * 1000L)
        return true
    }

    // ================= v3.2.101: 延播 5 分钟测试入口（设置页「立即测试延播」） =================
    // 流程：定位当前播放位置之后最近的 喜欢→不喜欢 切换点 → 没有缓存先按 A/D 方式下载 →
    // 用主播放器从头播该档 5 分钟（不写播放进度、不改播放计划、不进播放历史）→
    // 播满 5 分钟 / 失败 / 手动终止后回到测试前的节目与位置，并删除该档延播缓存。
    private fun writeDelayTestLog(msg: String) = writeServiceLog("delay_test", msg)

    private fun broadcastDelayTestStatus(stage: String, message: String) {
        try {
            val i = Intent(BROADCAST_DELAY_TEST_STATUS).apply {
                putExtra(EXTRA_DELAY_TEST_STAGE, stage)
                putExtra(EXTRA_DELAY_TEST_MESSAGE, message)
            }
            LocalBroadcastManager.getInstance(this).sendBroadcast(i)
        } catch (_: Exception) {}
    }

    /** v3.2.101: A 方案可用性结论，日志里直接可读。v3.2.102: 复用 A 半档缓存也给出结论。 */
    private fun delayTestAVerdict(playbackOk: Boolean): String {
        return when {
            delayTestPartialOk && playbackOk ->
                "A方案=可用（A 下载 ${delayTestDownloadedBytes} 字节后播放正常）"
            delayTestPartialOk ->
                "A方案=不可用（A 下载 ${delayTestDownloadedBytes} 字节后播放失败/异常）"
            delayTestPartialFailed ->
                "A方案=不可用（A 部分下载失败，本次已回退整档）"
            delayTestReusedPartial && playbackOk ->
                "A方案=可用（复用 A 半档缓存，未验证下载链路，文件 ${delayTestReusedBytes} 字节，播放正常）"
            delayTestReusedPartial ->
                "A方案=不可用（复用 A 半档缓存但播放失败/异常，文件 ${delayTestReusedBytes} 字节）"
            else ->
                "A方案=未测试（D 整档模式或复用整档缓存）"
        }
    }

    /** v3.2.103: 界面展示用的结论文案（不含 A/D 字样）；日志仍用 delayTestAVerdict() 保留 A方案= 字段。 */
    private fun delayTestAVerdictUi(playbackOk: Boolean): String {
        return when {
            delayTestPartialOk && playbackOk ->
                "部分下载可用（下载 ${delayTestDownloadedBytes} 字节后播放正常）"
            delayTestPartialOk ->
                "部分下载不可用（下载 ${delayTestDownloadedBytes} 字节后播放失败）"
            delayTestPartialFailed ->
                "部分下载不可用（下载失败，本次已改用整档下载）"
            delayTestReusedPartial && playbackOk ->
                "部分下载可用（复用已有 5 分钟缓存，未验证下载链路，文件 ${delayTestReusedBytes} 字节）"
            delayTestReusedPartial ->
                "部分下载不可用（已有 5 分钟缓存播放失败，文件 ${delayTestReusedBytes} 字节）"
            else ->
                "未验证部分下载（当前为整档缓存或整档下载模式）"
        }
    }

    /**
     * v3.2.102: 判断复用的缓存是否"体积明显小于整档"的 A 半档缓存。
     * 电台音频约 64kbps（≈8KB/s），用整档估算的 30% 作阈值；拿不到时长时退回 20MB 阈值。
     */
    private fun isLikelyDelayPartialCache(ep: Episode, sizeBytes: Long): Boolean {
        val durSec = try { getExpectedAudioDurationMs(ep) / 1000 } catch (_: Exception) { 0L }
        if (durSec > 0) {
            val expectedFullBytes = durSec * 8000L
            return sizeBytes < expectedFullBytes * 0.3
        }
        return sizeBytes < 20L * 1024 * 1024
    }

    private fun startDelayPlayTest(forceRedownload: Boolean = false) {
        if (delayTestActive) {
            writeDelayTestLog("START-IGNORED: 已有延播测试在进行中")
            broadcastDelayTestStatus("playing", "延播测试已在进行中，可再次点击按钮停止")
            return
        }
        if (delayPlayActive) {
            writeDelayTestLog("START-REFUSED: 正式延播进行中，暂不启动测试")
            broadcastDelayTestStatus("error", "正式延播进行中，请等本轮延播结束后再测试")
            return
        }
        val settings = AppSettings.getInstance(this)
        val before = currentEpisode
        if (before == null) {
            writeDelayTestLog("START-REFUSED: 当前没有播放中的节目")
            broadcastDelayTestStatus("error", "当前没有播放中的节目，请先播放一个节目再测试")
            return
        }
        // v3.2.109: 与预缓存同规则——开启"只在 WiFi 下载"时，非 WiFi 不硬下测试缓存，只提示
        if (settings.wifiOnlyPreCache && !NetworkUtils.isWifiConnected(this)) {
            writeDelayTestLog("START-REFUSED: 非 WiFi 且已开启「只在 WiFi 下载」，未下载延播缓存（部分下载/整档均不下）")
            broadcastDelayTestStatus("error", "当前不是 WiFi 网络，已开启「只在 WiFi 下载」：未下载延播缓存。请连上 WiFi 后再测，或临时关闭该开关")
            return
        }
        delayTestActive = true
        delayTestBeforeEpisode = before
        delayTestBeforePosition = getCurrentPosition().coerceAtLeast(0L)
        delayTestBeforeWasPlaying = isPlaying()
        delayTestStartAtMs = System.currentTimeMillis()
        delayTestPartialOk = false
        delayTestPartialFailed = false
        delayTestLastPosMs = -1L
        delayTestLastPosChangeAt = System.currentTimeMillis()
        delayTestLastLoggedSec = -1
        delayTestFile = null
        delayTestTargetId = null
        delayTestTargetTitle = null
        delayTestPrevPosMs = -1L
        delayTestCumSeekMs = 0L
        delayTestSeekCount = 0
        delayTestDownloadedBytes = 0L
        delayTestReusedPartial = false
        delayTestReusedBytes = 0L
        val mode = settings.delayPlayDownloadMode
        writeDelayTestLog("START: 方式=${if (mode == "partial") "A 部分下载" else "D 整档下载"}, " +
                "强制重下=$forceRedownload, 测试前节目=${before.title}(${before.id}), " +
                "测试前位置=${delayTestBeforePosition / 1000}s, 测试前是否播放中=$delayTestBeforeWasPlaying")
        broadcastDelayTestStatus("preparing", "正在定位当前节目之后的「喜欢→不喜欢」切换点…")
        serviceScope.launch(Dispatchers.IO) {
            val target: Episode? = try {
                findNextDelaySwitchTarget(before)
            } catch (e: Exception) {
                writeDelayTestLog("TARGET: 定位切换点异常 ${e.javaClass.simpleName}: ${e.message}")
                null
            }
            if (target == null) {
                delayTestActive = false
                writeDelayTestLog("START-REFUSED: 当前节目 ${before.title}(${before.id}) 之后没有 喜欢→不喜欢 切换点")
                Handler(Looper.getMainLooper()).post {
                    broadcastDelayTestStatus("error", "当前节目之后没有「喜欢→不喜欢」切换点，无法测试延播")
                }
                return@launch
            }
            delayTestTargetId = target.id
            delayTestTargetTitle = target.title
            writeDelayTestLog("TARGET-SELECTED: ${target.title}(${target.id}), URL=${target.audioUrl}, " +
                    "缓存文件=${extractCacheFileName(target.audioUrl)}")
            try {
                val dir = com.radio.app.RadioApplication.getEpisodesCacheDir(this@RadioPlaybackService)
                if (!dir.exists()) dir.mkdirs()
                val fileName = extractCacheFileName(target.audioUrl)
                val f = File(dir, fileName)
                var reused = false
                if (forceRedownload) {
                    val oldSize = if (f.exists()) f.length() else -1L
                    var deleted = false
                    try { deleted = !f.exists() || f.delete() } catch (_: Exception) {}
                    try { File(dir, "$fileName.tmp").delete() } catch (_: Exception) {}
                    writeDelayTestLog("CACHE: 强制重下，已删除旧缓存 file=$fileName, oldSize=${if (oldSize >= 0) "$oldSize 字节" else "不存在"}, deleted=$deleted")
                }
                if (f.exists() && f.length() > 1024) {
                    reused = true
                    val reusedSize = f.length()
                    delayTestReusedBytes = reusedSize
                    delayTestReusedPartial = isLikelyDelayPartialCache(target, reusedSize)
                    writeDelayTestLog("CACHE: 复用已有缓存 file=$fileName, size=$reusedSize 字节, 判定=${if (delayTestReusedPartial) "A 半档缓存(体积明显小于整档)" else "整档缓存"}")
                } else {
                    broadcastDelayTestStatus("downloading", "测试目标：${target.title}\n正在下载缓存（${if (mode == "partial") "只下载前 5 分钟" else "下载整档节目"}）…")
                    var ok = false
                    if (mode == "partial") {
                        ok = downloadDelayPlayPartial(target.audioUrl, fileName, f)
                        if (ok) {
                            delayTestPartialOk = true
                        } else {
                            delayTestPartialFailed = true
                            writeDelayTestLog("DOWNLOAD: A 部分下载失败，清理半成品后回退整档下载 file=$fileName（A 方案对该档不可用，继续用整档验证播放）")
                            try { File(dir, "$fileName.tmp").delete() } catch (_: Exception) {}
                            try { if (f.exists()) f.delete() } catch (_: Exception) {}
                        }
                    }
                    if (!ok) ok = downloadFullForDelayTest(target.audioUrl, f)
                    if (!ok) throw java.io.IOException("缓存下载失败（A/D 均未成功）")
                    if (delayTestPartialOk) delayTestDownloadedBytes = f.length()
                }
                val size = f.length()
                writeDelayTestLog("CACHE READY: file=$fileName, size=$size 字节, 复用=$reused, " +
                        "A下载=${when {
                            reused -> "未执行(已有缓存)"
                            delayTestPartialOk -> "成功，字节数=$size"
                            delayTestPartialFailed -> "失败已回退整档"
                            else -> "未使用(D 模式)"
                        }}, 来源=${when {
                            delayTestPartialOk -> "A 下载(本次)"
                            reused && delayTestReusedPartial -> "复用 A 半档缓存"
                            reused -> "复用整档缓存"
                            else -> "D 整档下载(本次)"
                        }}")
                Handler(Looper.getMainLooper()).post { beginDelayTestPlayback(target, f, size) }
            } catch (e: Exception) {
                writeDelayTestLog("FAIL: 缓存准备异常 ${e.javaClass.simpleName}: ${e.message}")
                Handler(Looper.getMainLooper()).post {
                    finishDelayPlayTest("缓存准备失败", "${e.javaClass.simpleName}: ${e.message}", true)
                }
            }
        }
    }

    private fun beginDelayTestPlayback(target: Episode, file: File, size: Long) {
        if (!delayTestActive) return
        delayTestFile = file
        delayPlayEpisodeId = target.id
        // v3.2.118: 只有「半档」才登记延播专用缓存；复用的普通整档不标记、测试结束也不删除。
        // v3.2.107 的「整档保留」修复此前漏了测试路径：这里无条件打标，导致复用整档在
        // finishDelayPlayTest → releaseDelayPlayCache 时被当成 5 分钟专用缓存删掉。
        if (isDelayPlayPartialCacheForEpisode(target, file.name)) {
            delayPlayCacheFileName = file.name
            markDelayPlayCacheFile(file.name)
        } else {
            delayPlayCacheFileName = null
            writeDelayTestLog("CACHE: 复用普通整档缓存 file=${file.name}，不标记延播专用、测试结束不删除")
        }
        // v3.2.102: 播放开始才起算实际耗时，seek 基准清零（下载耗时不计入播放一致性判定）
        delayTestStartAtMs = System.currentTimeMillis()
        delayTestPrevPosMs = -1L
        delayTestCumSeekMs = 0L
        delayTestSeekCount = 0
        delayTestLastPosMs = -1L
        delayTestLastPosChangeAt = System.currentTimeMillis()
        val sizeMb = String.format(Locale.US, "%.1f", size / 1024.0 / 1024.0)
        writeDelayTestLog("PLAY START: target=${target.title}(${target.id}), file=${file.name}, " +
                "size=$size 字节(${sizeMb}MB), 从 0 开始播放, 上限 300s, 不写进度/不进历史/不改播放计划")
        broadcastDelayTestStatus("playing", "正在测试：${target.title}\n文件 ${sizeMb}MB，播放 0s / 300s")
        playEpisode(target, false, 0L, trustExplicitStartPos = true, delayPlay = true, skipHistory = true)
        val checkStart = System.currentTimeMillis()
        val startCheck = object : Runnable {
            override fun run() {
                if (!delayTestActive) return
                if (currentEpisode?.id == delayTestTargetId) {
                    delayTestLastPosChangeAt = System.currentTimeMillis()
                    scheduleDelayTestTick()
                } else if (System.currentTimeMillis() - checkStart > 5000) {
                    writeDelayTestLog("FAIL: 延播测试节目切换未生效（当前=${currentEpisode?.title}(${currentEpisode?.id})）")
                    finishDelayPlayTest("播放异常", "延播测试节目切换未生效", true)
                } else {
                    delayTestHandler.postDelayed(this, 300)
                }
            }
        }
        delayTestHandler.postDelayed(startCheck, 300)
    }

    private fun scheduleDelayTestTick() {
        val tick = object : Runnable {
            override fun run() {
                if (!delayTestActive) return
                delayTestHandler.postDelayed(this, 1000)
                onDelayTestTick()
            }
        }
        delayTestTickRunnable = tick
        delayTestHandler.postDelayed(tick, 1000)
    }

    private fun onDelayTestTick() {
        if (!delayTestActive) return
        val now = System.currentTimeMillis()
        if (currentEpisode?.id != delayTestTargetId) {
            writeDelayTestLog("FAIL: 测试播放被切换走（当前=${currentEpisode?.title}(${currentEpisode?.id})）")
            finishDelayPlayTest("播放被切换", "当前节目已变为 ${currentEpisode?.title}", true)
            return
        }
        val rawPos = try { getCurrentPosition() } catch (_: Exception) { 0L }
        val pos = rawPos.coerceAtLeast(0L)
        val sec = (pos / 1000).toInt()
        // v3.2.102: 捕获测试播放中的用户 seek（快进/快退），1 秒一次的采样下正常推进 ≤2s，
        // 位置变化超过 +5s / -3s 即视为一次 seek；写 SEEK 日志并把跳变量累计进 seek 偏移，
        // 后续停滞判定与"位置/实际耗时一致性"判定都按 (实际耗时 + seek 偏移) 对齐，避免误判。
        val prevPos = delayTestPrevPosMs
        delayTestPrevPosMs = pos
        if (prevPos >= 0) {
            val deltaMs = pos - prevPos
            if (deltaMs > 5000 || deltaMs < -3000) {
                delayTestCumSeekMs += deltaMs
                delayTestSeekCount++
                delayTestLastPosChangeAt = now
                writeDelayTestLog("SEEK: from=${prevPos / 1000}s to=${pos / 1000}s, 跳变=${deltaMs / 1000}s, " +
                        "累计seek=${delayTestCumSeekMs / 1000}s, 次数=$delayTestSeekCount")
            }
        }
        if (kotlin.math.abs(pos - delayTestLastPosMs) > 500) {
            delayTestLastPosMs = pos
            delayTestLastPosChangeAt = now
        }
        val sinceChangeSec = (now - delayTestLastPosChangeAt) / 1000
        val elapsedSec = ((now - delayTestStartAtMs) / 1000).toInt()
        // v3.2.102: 一致性判定（已扣除 seek 偏移）：位置推进明显快于真实播放 → 停播判定为异常
        val expectedPosMs = (now - delayTestStartAtMs) + delayTestCumSeekMs
        val posAheadSec = (pos - expectedPosMs) / 1000
        if (posAheadSec > 60) {
            writeDelayTestLog("FAIL: 位置与实际耗时不一致（pos=${sec}s 比 实际+seek 快 ${posAheadSec}s，" +
                    "seek次数=$delayTestSeekCount, 累计seek=${delayTestCumSeekMs / 1000}s），排除 seek 后仍异常, " +
                    delayTestAVerdict(false))
            finishDelayPlayTest("位置与实际耗时不一致", "pos=${sec}s 快于 实际+seek ${posAheadSec}s", true)
            return
        }
        if (sec != delayTestLastLoggedSec && (sec % 10 == 0 || elapsedSec % 15 == 0)) {
            delayTestLastLoggedSec = sec
            writeDelayTestLog("PROGRESS: pos=${sec}s/300s, 实际耗时=${elapsedSec}s, file=${delayTestFile?.name}, size=${delayTestFile?.length() ?: 0} 字节")
        }
        val sizeMb = String.format(Locale.US, "%.1f", (delayTestFile?.length() ?: 0L) / 1024.0 / 1024.0)
        broadcastDelayTestStatus("playing", "正在测试：${delayTestTargetTitle}\n播放 ${sec}s / 300s，文件 ${sizeMb}MB" +
                if (delayTestSeekCount > 0) "，已快进/快退 ${delayTestSeekCount} 次" else "")
        if (sec >= 300 || elapsedSec >= 300) {
            writeDelayTestLog("END: 原因=正常满5分钟, pos=${sec}s, 实际耗时=${elapsedSec}s, " +
                    "seek次数=$delayTestSeekCount, 累计seek=${delayTestCumSeekMs / 1000}s, " + delayTestAVerdict(true))
            finishDelayPlayTest("正常满5分钟", "播放到 ${sec}s", false)
            return
        }
        if (sinceChangeSec >= 20) {
            writeDelayTestLog("FAIL: 播放停滞 ${sinceChangeSec}s（pos=${sec}s），部分缓存无法连续播放, " + delayTestAVerdict(false))
            finishDelayPlayTest("播放停滞", "位置停在 ${sec}s 超过 ${sinceChangeSec}s", true)
            return
        }
    }

    private fun stopDelayPlayTest() {
        if (!delayTestActive) {
            writeDelayTestLog("STOP-IGNORED: 当前没有进行中的延播测试")
            broadcastDelayTestStatus("done", "当前没有进行中的延播测试")
            return
        }
        writeDelayTestLog("STOP: 用户手动终止延播测试")
        finishDelayPlayTest("手动终止", "用户点击停止", false)
    }

    private fun finishDelayPlayTest(reason: String, detail: String, isError: Boolean) {
        if (!delayTestActive) return
        delayTestActive = false
        delayTestTickRunnable?.let { delayTestHandler.removeCallbacks(it) }
        delayTestTickRunnable = null
        val posSec = (try { getCurrentPosition() } catch (_: Exception) { 0L } / 1000).toInt()
        val verdict = delayTestAVerdict(reason == "正常满5分钟")
        writeDelayTestLog("END: 原因=$reason, 详情=$detail, 播放到=${posSec}s, 目标=${delayTestTargetTitle}(${delayTestTargetId}), $verdict")
        val before = delayTestBeforeEpisode
        val beforePos = delayTestBeforePosition
        val wasPlaying = delayTestBeforeWasPlaying
        delayTestBeforeEpisode = null
        // 先恢复到测试前的节目与位置（skipHistory 避免污染历史；delayPlay=false 恢复正常播放计划）
        if (before != null && !before.id.isNullOrBlank()) {
            writeDelayTestLog("RESTORE: 回到测试前节目=${before.title}(${before.id}), 位置=${beforePos / 1000}s, 原播放状态=$wasPlaying")
            playEpisode(before, false, if (beforePos > 0) beforePos else 0L, trustExplicitStartPos = true, delayPlay = false, skipHistory = true)
            if (!wasPlaying) pause()
        } else {
            writeDelayTestLog("RESTORE: 无测试前节目可恢复")
        }
        // 延播专用缓存按规则删除（测试完也删）
        releaseDelayPlayCache()
        val uiVerdict = delayTestAVerdictUi(reason == "正常满5分钟")
        val msg = if (isError) {
            "测试失败：$reason\n$detail\n$uiVerdict"
        } else {
            "测试结束：$reason（播放到 ${posSec}s）\n$uiVerdict"
        }
        broadcastDelayTestStatus(if (isError) "error" else "done", msg)
    }

    /** v3.2.101: 测试用整档下载（D 模式或 A 失败回退）。 */
    private fun downloadFullForDelayTest(url: String, targetFile: File): Boolean {
        var conn: HttpURLConnection? = null
        try {
            val c = URL(url).openConnection() as HttpURLConnection
            conn = c
            c.connectTimeout = 30000
            c.readTimeout = 180000
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36")
            c.setRequestProperty("Referer", "https://www.hndt.com/")
            c.connect()
            if (c.responseCode != 200) {
                writeDelayTestLog("DOWNLOAD: 整档下载失败 HTTP ${c.responseCode}")
                return false
            }
            val total = c.contentLengthLong
            var read = 0L
            var lastPct = -1
            c.inputStream.use { input ->
                FileOutputStream(targetFile).use { out ->
                    val buf = ByteArray(8192)
                    var n = 0
                    while (input.read(buf).also { n = it } != -1) {
                        out.write(buf, 0, n)
                        read += n
                        if (total > 0) {
                            val pct = (read * 100 / total).toInt()
                            if (pct >= lastPct + 10) {
                                lastPct = pct
                                broadcastDelayTestStatus("downloading", "测试目标：${delayTestTargetTitle}\n整档下载中 ${pct}%")
                            }
                        }
                    }
                }
            }
            if (total > 0 && read < total * 0.99) {
                writeDelayTestLog("DOWNLOAD: 整档下载不完整 read=$read/$total")
                try { targetFile.delete() } catch (_: Exception) {}
                return false
            }
            writeDelayTestLog("DOWNLOAD: 整档下载完成 size=${targetFile.length()} 字节")
            return targetFile.exists() && targetFile.length() > 1024
        } catch (e: Exception) {
            writeDelayTestLog("DOWNLOAD: 整档下载异常 ${e.javaClass.simpleName}: ${e.message}")
            try { targetFile.delete() } catch (_: Exception) {}
            return false
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun autoPlayNextEpisode(skipDelayPlay: Boolean = false) {
        writeNotifDetailLog("autoPlayNextEpisode: START, currentEpisode=${currentEpisode?.title}, skipDelayPlay=$skipDelayPlay")
        // v3.2.101: 延播测试期间触发自动连播（部分缓存提前播完/出错），立即结束测试并恢复原节目
        if (delayTestActive) {
            writeDelayTestLog("AUTO-NEXT: 延播测试期间触发自动连播，判定播放提前结束, " + delayTestAVerdict(false))
            finishDelayPlayTest("播放提前结束", "部分缓存播完/触发自动连播", true)
            return
        }
        if (currentEpisode == null) return
        try {
            val settings = AppSettings.getInstance(this)
            // v3.2.93: 延播 5 分钟——仅当"时间上紧邻的下一档节目"是"不喜欢"的才触发；
            // 连续两个喜欢的节目走正常连播，不延播。开关实时读取，设置页改动立即生效。
            // skipDelayPlay=true 表示本轮由延播定时器发起，直接接播放计划里的下一个喜欢节目。
            if (!skipDelayPlay && settings.delayPlayNext5Min && startDelayPlayIfNextDisliked(settings)) {
                writeNotifDetailLog("autoPlayNextEpisode: delay-play 5min started for disliked next episode")
                return
            }
            val curId = currentEpisode!!.id
            var nextEpisode: Episode? = null

            // v3.1.212-fix: 直接使用播放计划列表 futurePlannedEpisodes（由 buildPlaybackSchedule 构建），
            // 顺序与播放计划任务列表完全一致。取走即删除，避免重复播放。
            synchronized(futurePlannedEpisodes) {
                if (futurePlannedEpisodes.isNotEmpty()) {
                    writeNotifDetailLog("autoPlayNextEpisode: reading futurePlannedEpisodes (size=${futurePlannedEpisodes.size})")
                    writeServiceLog("notification", "autoPlayNext: reading from futurePlannedEpisodes (${futurePlannedEpisodes.size})")
                    val iterator = futurePlannedEpisodes.iterator()
                    val curDateCmp = currentEpisode?.broadcastAt?.take(10)
                    while (iterator.hasNext()) {
                        val ep = iterator.next()
                        iterator.remove()  // 取出即删除，避免重复播放
                        val epDateCmp = ep.broadcastAt?.take(10)
                        // v3.1.269-fix: 跳过日期早于当前节目的条目（App重启后旧数据可能污染队列，
                        // 如播放 05-09 时队列首个却是 05-06-1）。否则取出后被 day-backward 防线拦截，
                        // 剩余队列被丢弃并坠入 cross-day，导致"05-09 旅行大玩家→05-12 旅行大玩家"。
                        if (curDateCmp != null && epDateCmp != null && epDateCmp < curDateCmp) {
                            writeNotifDetailLog("autoPlayNextEpisode: skip earlier-date ${ep.id} (${epDateCmp} < ${curDateCmp})")
                            continue
                        }
                        if (!settings.isDisliked(ep.id) && !settings.isDislikedByTitle(ep.stationId, ep.title)
                            && !settings.isNoPreprocess(ep.id ?: "")) {
                            nextEpisode = ep
                            writeNotifDetailLog("autoPlayNextEpisode: futurePlannedEpisodes->${ep.id} (${ep.title})")
                            writeServiceLog("notification", "autoPlayNext: futurePlannedEpisodes -> ${ep.title} (${ep.id})")
                            break
                        }
                    }
                } else {
                    writeNotifDetailLog("autoPlayNextEpisode: futurePlannedEpisodes empty")
                    writeServiceLog("notification", "autoPlayNext: futurePlannedEpisodes empty")
                }
            }

            // v3.1.269-fix: 队列无合适节目时，先重建播放计划并重试一次，再考虑跨天。
            // 根因（用户日志 2026-10-03 17:32）：App 重启后旧数据污染队列（首个节目日期早于当前日期），
            // 且该日数据未及时补拉，直接 cross-day 会跳到下个工作日（05-09→05-12），跳过当天剩余节目
            // （05-09-9 下班路上·全城娱乐）。重建会触发 buildPlaybackSchedule 的当前日补拉，通常能取回
            // 当天后续真实节目；仅当重建后仍无合适节目（远端确无该日数据）才允许坠入跨天兜底。
            if (nextEpisode == null) {
                writeNotifDetailLog("autoPlayNextEpisode: queue has no valid episode, rebuilding schedule & retry")
                writeServiceLog("notification", "autoPlayNext: queue no valid episode, rebuild schedule & retry")
                buildPlaybackSchedule()
                synchronized(futurePlannedEpisodes) {
                    val retryIterator = futurePlannedEpisodes.iterator()
                    val curDateCmp2 = currentEpisode?.broadcastAt?.take(10)
                    while (retryIterator.hasNext()) {
                        val ep = retryIterator.next()
                        retryIterator.remove()
                        val epDateCmp2 = ep.broadcastAt?.take(10)
                        if (curDateCmp2 != null && epDateCmp2 != null && epDateCmp2 < curDateCmp2) {
                            writeNotifDetailLog("autoPlayNextEpisode: retry skip earlier-date ${ep.id} (${epDateCmp2})")
                            continue
                        }
                        if (!settings.isDisliked(ep.id) && !settings.isDislikedByTitle(ep.stationId, ep.title)
                            && !settings.isNoPreprocess(ep.id ?: "")) {
                            nextEpisode = ep
                            writeNotifDetailLog("autoPlayNextEpisode: retry got ${ep.id} (${ep.title})")
                            break
                        }
                    }
                }
                if (nextEpisode != null) {
                    writeNotifDetailLog("autoPlayNextEpisode: retry success, will play: ${nextEpisode!!.title} (${nextEpisode!!.id})")
                }
            }

            // Anti-loop check
            val antiLoopEp = nextEpisode  // local copy to avoid smart cast capture issue
            if (antiLoopEp != null && antiLoopEp.id == curId) {
                writeNotifDetailLog("autoPlayNextEpisode: [ANTI-LOOP] nextId == curId ($curId), forcing cross-day")
                writeServiceLog("notification", "autoPlayNext: anti-loop for $curId, trying cross-day")
                nextEpisode = null
            }

            // v3.1.212-fix: 防御性检查——如果下一个节目与当前节目同天但播出时间更早，跳过。
            // 根因：buildPlaybackSchedule的排序如仍有漏洞（如startTime=0且ID序号错乱），
            // 会导致晚间节目后跳转同天早间节目。此处作为最后防线捕获此类异常跳转。
            if (nextEpisode != null) {
                val curDate = currentEpisode?.broadcastAt?.take(10)
                val nextDate = nextEpisode?.broadcastAt?.take(10)
                if (curDate != null && curDate == nextDate && currentEpisode != null) {
                    val curStart = currentEpisode!!.startTime
                    val nextStart = nextEpisode!!.startTime
                    if (curStart > 0 && nextStart > 0 && nextStart < curStart) {
                        writeNotifDetailLog("autoPlayNextEpisode: [BACKWARD-JUMP] next=${nextEpisode!!.title} (startTime=$nextStart) < cur=${currentEpisode!!.title} (startTime=$curStart) on same date, skipping")
                        writeServiceLog("notification", "autoPlayNext: backward-jump blocked: ${nextEpisode!!.title} (start=$nextStart) < ${currentEpisode!!.title} (start=$curStart) on $curDate, trying cross-day")
                        nextEpisode = null
                    }
                }
            }

            // v3.1.248-fix: 硬防线——连续播放不得回跳到更早日期。
            // 根因：受播放计划构建在个别退化/匹配失败场景（cross-day 进入、startTime 推导失败等）影响，
            // combinedList 起点可能被锚定到更早节目；队列第一个取到比当前更早日期的节目即出现
            // "播完 19号节目后连播跳到 18号"（日志 autoPlayNext: episode changed to: ...-2025-03-18-2）。
            // 此处把"下一节目日期 < 当前节目日期"判为异常回跳，交由下方 cross-day（nextDate=true）前向继续寻找。
            if (nextEpisode != null) {
                val curDateD = currentEpisode?.broadcastAt?.take(10)
                val nextDateD = nextEpisode?.broadcastAt?.take(10)
                if (curDateD != null && nextDateD != null && nextDateD < curDateD) {
                    writeServiceLog("notification", "autoPlayNext: day-backward-jump blocked: ${nextEpisode!!.title} (date=$nextDateD) < current date=$curDateD, forcing cross-day")
                    nextEpisode = null
                }
            }

            if (nextEpisode == null) {
                // 播放计划列表已用尽 → 尝试跨天
                writeServiceLog("notification", "autoPlayNext: futurePlannedEpisodes exhausted, trying cross-day")
                writeNotifDetailLog("autoPlayNextEpisode: trying cross-day")
                val crossDayEp = fetchCrossDayEpisodeSkippingNoPreprocess(nextDate = true)
                if (crossDayEp != null) {
                    writeNotifDetailLog("autoPlayNextEpisode: cross-day found: ${crossDayEp.title} (${crossDayEp.id})")
                    writeServiceLog("notification", "autoPlayNext: cross-day -> ${crossDayEp.title}")
                    val enrichedEp = enrichEpisodeFromDbIfNeeded(crossDayEp)
                    playEpisode(enrichedEp, false)
                    updateMediaSessionMetadata()
                    forceNotificationUpdate = true
                    updateNotification()
                    callback?.onEpisodeChanged(enrichedEp)
                    try {
                        val broadcastIntent = Intent(BROADCAST_EPISODE_CHANGED)
                        broadcastIntent.putExtra("episode_title", enrichedEp.title)
                        broadcastIntent.putExtra("episode_id", enrichedEp.id)
                        broadcastIntent.setPackage(packageName)
                        LocalBroadcastManager.getInstance(this).sendBroadcast(broadcastIntent)
                    } catch (e: Exception) { Log.w(TAG, "Failed to broadcast cross-day episode change", e) }
                    writeServiceLog("notification", "autoPlayNext: cross-day done: ${enrichedEp.title}")
                    writeNotifDetailLog("autoPlayNextEpisode: cross-day done")
                    // v3.1.250: 跨天自动切集后立即重建播放计划任务，杜绝计划滞后
                    buildPlaybackSchedule()
                    return
                }
                writeNotifDetailLog("autoPlayNextEpisode: no cross-day episodes available, stopping")
                writeServiceLog("notification", "autoPlayNext: no cross-day available, stopping")
                return
            }

            val nextEp = nextEpisode!!
            writeNotifDetailLog("autoPlayNextEpisode: playing next: ${nextEp.title} (${nextEp.id})")
            val enrichedEp = enrichEpisodeFromDbIfNeeded(nextEp)
            val episodeKey = enrichedEp.id ?: ""
            val savedPos = if (episodeKey.isNotBlank()) getSharedPreferences("playback_positions", MODE_PRIVATE).getLong(episodeKey, -1L) else -1L
            val startPos = if (savedPos > 0) savedPos else -1L
            playEpisode(enrichedEp, false, startPos)
            updateMediaSessionMetadata()
            forceNotificationUpdate = true
            updateNotification()
            callback?.onEpisodeChanged(enrichedEp)
            try {
                val broadcastIntent = Intent(BROADCAST_EPISODE_CHANGED)
                broadcastIntent.putExtra("episode_title", enrichedEp.title)
                broadcastIntent.putExtra("episode_id", enrichedEp.id)
                broadcastIntent.setPackage(packageName)
                LocalBroadcastManager.getInstance(this).sendBroadcast(broadcastIntent)
            } catch (e: Exception) { Log.w(TAG, "Failed to broadcast episode change", e) }
            writeServiceLog("notification", "autoPlayNext: episode changed to: ${enrichedEp.title} (${enrichedEp.id})")
            // v3.1.250: 自动连播切集后立即重建播放计划任务，杜绝计划滞后
            buildPlaybackSchedule()
        } catch (e: Exception) {
            Log.e(TAG, "autoPlayNextEpisode failed", e)
            notifyNextEpisode()
        }
    }
    fun jumpToPrevSegment() {
        // v3.2.104: 延播 5 分钟期间"上一段"= 回到这 5 分钟开头（0s），不按整档分段回退。
        if (delayPlayActive) {
            writeServiceLog("notification", "jumpToPrevSegment: 延播进行中 -> seekTo(0) 回到 5 分钟开头, " +
                    "延播节目=${delayPlayEpisodeId}")
            lastSegmentNavTarget = -1L
            lastSegmentNavTime = System.currentTimeMillis()
            seekTo(0)
            return
        }
        val now = System.currentTimeMillis()
        // v2.4.179: Debounce rapid clicks to avoid seek storms.
        if (now - lastSegmentNavTime < SEGMENT_NAV_DEBOUNCE_MS && lastSegmentNavTime > 0) {
            writeServiceLog("notification", "jumpToPrevSegment: DROPPED (debounced, ${now - lastSegmentNavTime}ms)")
            return
        }

        // v2.4.181: Always work with segments sorted by start time so boundary/gap logic is reliable.
        val segments = getSegmentList().sortedBy { it.start }

        // v2.4.179: Use the last navigation target as the reference while we are still within
        // the chain window. This avoids reading getCurrentPosition() during an active seek,
        // which was causing erratic jumps on rapid clicks.
        val chainElapsed = now - lastSegmentNavTime
        val referencePos = if (lastSegmentNavTarget >= 0 && chainElapsed < SEGMENT_NAV_CHAIN_WINDOW_MS) {
            lastSegmentNavTarget
        } else {
            getCurrentPosition()
        }
        val autoSkipWater = AppSettings.getInstance(this).autoSkipWater
        writeServiceLog("notification", "jumpToPrevSegment: segments=${segments.size}, referencePos=$referencePos, autoSkipWater=$autoSkipWater (chain=${chainElapsed}ms)")

        if (segments.isEmpty()) {
            lastSegmentNavTarget = -1L
            // Fallback: skip backward 30 seconds
            val pos = referencePos - 30000
            seekTo(maxOf(0L, pos))
            return
        }

        // v2.4.181: Find the segment that contains referencePos. On exact boundaries
        // (referencePos == some segment's end == next segment's start) we prefer the later
        // segment, because the user is logically "in" the next segment at that point.
        var currentSegmentIdx = -1
        for (i in segments.indices) {
            if (referencePos >= segments[i].start && referencePos < segments[i].end) {
                currentSegmentIdx = i
                break
            }
        }
        if (currentSegmentIdx < 0) {
            // Not inside any segment (e.g., in a gap). Pick the last segment that starts
            // at or before referencePos so "previous" means the one before it.
            for (i in segments.indices.reversed()) {
                if (segments[i].start <= referencePos) {
                    currentSegmentIdx = i
                    break
                }
            }
        }

        writeServiceLog("notification", "jumpToPrevSegment: currentSegmentIdx=$currentSegmentIdx, referencePos=$referencePos")

        // v2.4.181: If referencePos is before the first segment, jump to the first segment start
        // (or first dry segment when auto-skip is enabled) instead of crossing episodes.
        if (currentSegmentIdx < 0) {
            val targetPos = if (autoSkipWater) {
                segments.firstOrNull { it.isEffectiveDry() }?.start ?: segments.first().start
            } else {
                segments.first().start
            }
            writeServiceLog("notification", "jumpToPrevSegment: referencePos before first segment, seeking to $targetPos")
            lastSegmentNavTarget = targetPos
            lastSegmentNavTime = now
            seekTo(targetPos)
            return
        }

        // v2.4.181: If we are already at the first segment, cross to the previous episode.
        if (currentSegmentIdx == 0) {
            writeServiceLog("notification", "jumpToPrevSegment: at first segment, crossing to previous episode")
            lastSegmentNavTarget = -1L
            crossToPrevEpisodeLastSegment()
            return
        }

        // v2.4.181: When auto-skip water is enabled, "previous segment" means the previous
        // dry segment, so we never land on a water segment only to be immediately skipped
        // forward again. When disabled, navigate to the literal previous segment.
        val targetPos = if (autoSkipWater) {
            var targetIdx = -1
            for (i in currentSegmentIdx - 1 downTo 0) {
                if (segments[i].isEffectiveDry()) {
                    targetIdx = i
                    break
                }
            }
            if (targetIdx < 0) {
                writeServiceLog("notification", "jumpToPrevSegment: no earlier dry segment, crossing to previous episode")
                lastSegmentNavTarget = -1L
                crossToPrevEpisodeLastSegment()
                return
            }
            segments[targetIdx].start
        } else {
            segments[currentSegmentIdx - 1].start
        }
        writeServiceLog("notification", "jumpToPrevSegment: seeking to $targetPos (prev ${if (autoSkipWater) "dry " else ""}segment start)")
        lastSegmentNavTarget = targetPos
        lastSegmentNavTime = now
        seekTo(targetPos)
    }

    fun markSegment(index: Int, isDry: Boolean) {
        val segments = currentEpisode?.voiceSegments ?: return
        if (index < 0 || index >= segments.size) return
        val seg = segments[index]
        seg.isManuallyMarked = true; seg.hasVoice = isDry
        seg.label = if (isDry) "手动标记:干货" else "手动标记:水分"
        currentEpisode?.id?.let { episodeId ->
            RadioDatabaseHelper.getInstance(this).saveManualSegmentMark(episodeId, seg.start, seg.end, isDry)
        }
    }
    /**
     * v3.2.127: 用户手动起止与当前分段不一致时，按手动时间切分该分段。
     * 结果 1~3 段：左残段 [old.start,newStart)、小节目本体 [newStart,newEnd]、右残段 (newEnd,old.end]，
     * 残段继承原段全部属性；只改被切这一段，写回 voice_segments_ai，返回实际切出的段区间。
     */
    fun applyUserMiniProgramCut(segStart: Long, segEnd: Long, newStart: Long, newEnd: Long): List<LongArray> {
        val ep = currentEpisode ?: return emptyList()
        val segs = ep.voiceSegments.toMutableList()
        val idx = segs.indexOfFirst { it.start == segStart && it.end == segEnd }
        if (idx < 0) return emptyList()
        val old = segs[idx]
        val s = newStart.coerceIn(old.start, old.end)
        val e = newEnd.coerceIn(old.start, old.end)
        if (e <= s) return emptyList()
        val cut = mutableListOf<com.radio.app.models.VoiceSegment>()
        val out = mutableListOf<LongArray>()
        segs.removeAt(idx)
        var pos = idx
        if (s > old.start) {
            val left = old.copy(start = old.start, end = s, isManuallyMarked = false)
            cut += left; segs.add(pos++, left); out += longArrayOf(old.start, s)
        }
        val body = old.copy(start = s, end = e)
        cut += body; segs.add(pos++, body); out += longArrayOf(s, e)
        if (e < old.end) {
            val right = old.copy(start = e, end = old.end, isManuallyMarked = false)
            cut += right; segs.add(pos, right); out += longArrayOf(e, old.end)
        }
        ep.voiceSegments = segs
        RadioDatabaseHelper.getInstance(this).replaceAiSegment(ep.id, old.start, cut)
        return out
    }

    fun setSkipThisTime(index: Int, skip: Boolean) {
        val segments = currentEpisode?.voiceSegments ?: return
        if (index < 0 || index >= segments.size) return
        segments[index].isSkipThisTime = skip
    }

    private fun startAutoSkipCheck() {
        stopAutoSkipCheck()
        autoSkipRunnable = Runnable {
            val perfT0 = SystemClock.elapsedRealtime()
            run {
                // v3.2.83: 主线程只读缓存快照，不再每秒直接读 Player（原先会卡 playerLock）。
                if (cachedIsPlaying && !isLive) {
                    // v2.4.181: Only auto-skip water segments when the user has enabled the setting.
                    // Without this check the switch was effectively ignored.
                    if (!AppSettings.getInstance(this@RadioPlaybackService).autoSkipWater) {
                        writeServiceLog("playback", "autoSkipCheck: skipped (autoSkipWater=false)")
                    } else {
                        val segments = currentEpisode?.voiceSegments
                        if (segments != null) {
                            val currentPos = cachedPosition
                            // v3.1.146-fix: 二分查找代替线性遍历，segments按start排序
                            var lo = 0
                            var hi = segments.size - 1
                            while (lo <= hi) {
                                val mid = (lo + hi) / 2
                                val seg = segments[mid]
                                if (currentPos < seg.start) {
                                    hi = mid - 1
                                } else if (currentPos >= seg.end) {
                                    lo = mid + 1
                                } else {
                                    if (seg.shouldAutoSkip()) jumpToNextDrySegment(seg)
                                    break
                                }
                            }
                        }
                    }
                }
            }
            logPerfIfSlow("autoSkipCheck", perfT0, 20L)
            maybeLogMemory()
            // v2.4.184: Always schedule the next check exactly once per iteration.
            // Previously the skipped branch also scheduled a runnable, causing the
            // runnable count to double every second and eventually ANR the main thread.
            autoSkipHandler?.postDelayed(autoSkipRunnable!!, 1000)
        }
        autoSkipRunnable?.let { autoSkipHandler?.postDelayed(it, 1000) }
    }
    private fun jumpToNextDrySegment(currentSeg: VoiceSegment) {
        val segments = currentEpisode?.voiceSegments ?: return
        for (seg in segments) {
            if (seg.start > currentSeg.end && seg.isEffectiveDry()) { seekTo(seg.start); return }
        }
    }
    private fun stopAutoSkipCheck() {
        autoSkipRunnable?.let { autoSkipHandler?.removeCallbacks(it) }; autoSkipRunnable = null
    }

    private fun createContentIntent(): PendingIntent {
        // Issue 1: Cache the PendingIntent - creating it on every notification update may cause Activity recreation
        cachedContentIntent?.let { return it }

        val intent = Intent(this, PlayerActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("from_notification", true)
        }
        val pi = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_IMMUTABLE
        )
        cachedContentIntent = pi
        return pi
    }

    private fun applyNotificationIntents(remoteViews: RemoteViews) {
        // [v2.0.78] Fix: include pausedByAudioFocus and pauseConfirmedUntil
        val inPauseConfirmWindow = System.currentTimeMillis() < pauseConfirmedUntil
        val playing = playbackStarted && !userPaused && !pausedByAudioFocus && !inPauseConfirmWindow
        try { remoteViews.setOnClickPendingIntent(R.id.btn_rewind,
            PendingIntent.getService(this, 1, Intent(this, RadioPlaybackService::class.java).apply { action = ACTION_REWIND },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)) } catch (_: Exception) {}
        try { remoteViews.setOnClickPendingIntent(R.id.btn_prev_segment,
            PendingIntent.getService(this, 2, Intent(this, RadioPlaybackService::class.java).apply { action = ACTION_PREV_SEGMENT },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)) } catch (_: Exception) {}
        try { remoteViews.setOnClickPendingIntent(R.id.btn_prev_episode,
            PendingIntent.getService(this, 3, Intent(this, RadioPlaybackService::class.java).apply { action = ACTION_PREV_EPISODE },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)) } catch (_: Exception) {}
        try { remoteViews.setOnClickPendingIntent(R.id.btn_play_pause,
            PendingIntent.getService(this, 4, Intent(this, RadioPlaybackService::class.java).apply { action = if (playing) ACTION_PAUSE else ACTION_PLAY },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)) } catch (_: Exception) {}
        try { remoteViews.setOnClickPendingIntent(R.id.btn_next_episode,
            PendingIntent.getService(this, 5, Intent(this, RadioPlaybackService::class.java).apply { action = ACTION_NEXT_EPISODE },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)) } catch (_: Exception) {}
        try { remoteViews.setOnClickPendingIntent(R.id.btn_next_segment,
            PendingIntent.getService(this, 6, Intent(this, RadioPlaybackService::class.java).apply { action = ACTION_NEXT_SEGMENT },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)) } catch (_: Exception) {}
        try { remoteViews.setOnClickPendingIntent(R.id.btn_forward,
            PendingIntent.getService(this, 7, Intent(this, RadioPlaybackService::class.java).apply { action = ACTION_FORWARD },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)) } catch (_: Exception) {}
    }

    private fun applyThemeToNotification(remoteViews: RemoteViews) {
        try {
            val theme = ThemeManager.getCurrentTheme(this)
            val bgColor: Int; val textColor: Int; val subTextColor: Int; val timeTextColor: Int
            when (theme) {
                "dark" -> {
                    bgColor = android.graphics.Color.parseColor("#CC16213e")
                    textColor = android.graphics.Color.parseColor("#e0e0e0")
                    subTextColor = android.graphics.Color.parseColor("#b0b0b0")
                    timeTextColor = android.graphics.Color.parseColor("#90caf9")
                }
                "fresh" -> {
                    bgColor = android.graphics.Color.parseColor("#CCFFFFFF")
                    textColor = android.graphics.Color.parseColor("#1A1A1A")
                    subTextColor = android.graphics.Color.parseColor("#555555")
                    timeTextColor = android.graphics.Color.parseColor("#1976D2")
                }
                "classic" -> {
                    bgColor = android.graphics.Color.parseColor("#CCFFFFFF")
                    textColor = android.graphics.Color.parseColor("#2C1810")
                    subTextColor = android.graphics.Color.parseColor("#7B6B5A")
                    timeTextColor = android.graphics.Color.parseColor("#8B4513")
                }
                "minimal" -> {
                    bgColor = android.graphics.Color.parseColor("#CCFFFFFF")
                    textColor = android.graphics.Color.parseColor("#2D1B3D")
                    subTextColor = android.graphics.Color.parseColor("#6B5A7B")
                    timeTextColor = android.graphics.Color.parseColor("#673AB7")
                }
                else -> {
                    bgColor = android.graphics.Color.parseColor("#CC16213e")
                    textColor = android.graphics.Color.parseColor("#e0e0e0")
                    subTextColor = android.graphics.Color.parseColor("#b0b0b0")
                    timeTextColor = android.graphics.Color.parseColor("#90caf9")
                }
            }
            try { remoteViews.setInt(R.id.notification_root, "setBackgroundColor", bgColor) } catch (_: Exception) {}
            try { remoteViews.setTextColor(R.id.notification_title, textColor) } catch (_: Exception) {}
            try { remoteViews.setTextColor(R.id.notification_subtitle, subTextColor) } catch (_: Exception) {}
            try { remoteViews.setTextColor(R.id.notification_time_text, timeTextColor) } catch (_: Exception) {}
        } catch (e: Exception) { Log.e(TAG, "Failed to apply theme", e) }
    }

    private fun sendStateBroadcast(playing: Boolean) {
        LocalBroadcastManager.getInstance(this).sendBroadcast(
            Intent(BROADCAST_STATE_CHANGED).apply { putExtra(EXTRA_IS_PLAYING, playing) })
    }

    override fun onBind(intent: Intent?): IBinder {
        // [v2.0.91] Track when client (Activity) binds to service.
        // Don't reset an already-active circuit breaker.
        val now = System.currentTimeMillis()
        lastClientBindTime = now
        skipRequestCount = 0
        breakerWasTripped = false  // [v2.2.7] Reset on new bind
        if (now >= skipCircuitBreakerUntil) {
            skipCircuitBreakerUntil = 0L
        }
        inPostResumeProtection = true
        consecutiveBackwardSkips = 0
        firstBackwardSkipWindowStart = now
        writeServiceLog("playback", " onBind: client connected, starting post-resume blackout for ${POST_RESUME_BLACKOUT_MS}ms")
        audioFocusHandler.postDelayed({
            inPostResumeProtection = false
            skipRequestCount = 0
        }, POST_RESUME_BLACKOUT_MS + SKIP_CIRCUIT_BREAKER_MS + 1000L)
        return binder
    }

    override fun onRebind(intent: Intent?) {
        val now = System.currentTimeMillis()
        lastClientBindTime = now
        skipRequestCount = 0
        breakerWasTripped = false  // [v2.2.7] Reset on rebind
        if (now >= skipCircuitBreakerUntil) {
            skipCircuitBreakerUntil = 0L
        }
        inPostResumeProtection = true
        consecutiveBackwardSkips = 0
        firstBackwardSkipWindowStart = now
        writeServiceLog("playback", " onRebind: client reconnected, starting post-resume blackout for ${POST_RESUME_BLACKOUT_MS}ms")
        audioFocusHandler.postDelayed({
            inPostResumeProtection = false
            skipRequestCount = 0
        }, POST_RESUME_BLACKOUT_MS + SKIP_CIRCUIT_BREAKER_MS + 1000L)
        super.onRebind(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        // v3.1.136: 清除播放服务实例引用
        (application as? com.radio.app.RadioApplication)?.playbackService = null
        // 取消注册监听器
        prefChangeListener?.let {
            getSharedPreferences("radio_app_settings", Context.MODE_PRIVATE)
                .unregisterOnSharedPreferenceChangeListener(it)
        }
        progressRunnable?.let { progressHandler?.removeCallbacks(it) }
        notificationRunnable?.let { notificationHandler?.removeCallbacks(it) }
        positionSaveRunnable?.let { positionSaveHandler?.removeCallbacks(it) }
        try { Choreographer.getInstance().removeFrameCallback(frameCallback) } catch (_: Exception) {}
        // [v2.4.13] Stop subtitle patrol
        if (::subtitlePatrolHandler.isInitialized) {
            subtitlePatrolHandler.removeCallbacks(subtitlePatrolRunnable)
        }
        stopAutoSkipCheck()
        downloadingJob?.cancel()
        downloadActive.set(false)
        saveCurrentPosition()
        abandonAudioFocus()
        mediaSession?.isActive = false
        mediaSession?.release()
        mediaSession = null
        serviceScope.cancel()
        try { notifyExecutor.shutdownNow() } catch (_: Exception) {}
        // v3.2.83: release 必须在 Player 线程执行；随后 quitSafely 会先跑完已排队的 release。
        cancelSeekTimeout()
        val playerToRelease = player
        player = null
        playerHandler?.removeCallbacks(playerSnapshotRunnable)
        runOnPlayerThread {
            try { playerToRelease?.release() } catch (e: Exception) { Log.w(TAG, "player release failed: ${e.message}") }
        }
        playerThread?.quitSafely()
        playerThread = null
        playerHandler = null
        playbackStarted = false
        (getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager)
            .cancel(NOTIFICATION_ID)
    }
}