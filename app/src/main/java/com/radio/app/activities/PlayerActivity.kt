package com.radio.app.activities

import android.content.ClipData
import android.content.ClipboardManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.view.View
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import com.radio.app.BuildConfig
import com.radio.app.R
import com.radio.app.databinding.ActivityPlayerBinding
import com.radio.app.models.Episode
import com.radio.app.models.RadioStation
import com.radio.app.models.VoiceSegment
import com.radio.app.models.Transcript
import com.radio.app.services.RadioPlaybackService
import com.radio.app.adapters.VoiceSegmentAdapter
import com.radio.app.services.AudioFingerprintService
import com.radio.app.services.SubtitleGeneratorService
import com.radio.app.models.AppSettings
import com.radio.app.database.RadioDatabaseHelper
import com.radio.app.utils.PreferenceManager
import com.radio.app.utils.ProgramBoundaryDetector
import com.radio.app.utils.PlayHistoryUtils
import com.radio.app.whisper.MnnLlmBridge
import com.radio.app.widgets.PhantomSafeImageButton
import java.io.File
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.app.ActivityCompat
import android.content.pm.PackageManager
import android.Manifest
import androidx.activity.result.contract.ActivityResultContracts
import android.graphics.Color

class PlayerActivity : AppCompatActivity() {

    private var _binding: ActivityPlayerBinding? = null
    private val binding: ActivityPlayerBinding
        get() = _binding ?: throw IllegalStateException("Binding is only valid between onCreate and onDestroy")

    private var playbackService: RadioPlaybackService? = null
    private var serviceBound = false
    private var currentEpisode: Episode? = null
    private var currentStation: RadioStation? = null
    private var voiceSegments: List<VoiceSegment> = emptyList()
    private var segmentAdapter: VoiceSegmentAdapter? = null
    private var subtitleService: SubtitleGeneratorService? = null
    private var subtitleServiceBound = false
    private var hasError = false
    private var hasErrorToastShown = false
    private var episodeList: ArrayList<Episode> = ArrayList()
    private var currentEpisodeIndex = -1
    // v3.2.79: 正在后台生成分段（含指纹审核）的节目id集合，防并发重复审核；线程安全。
    private val segBgGenEpisodeIds: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    // Issue 4: 持有节目列表对话框的适配器引用，便于切歌后刷新高亮
    private var episodeListAdapter: EpisodeListAdapter? = null
    private var isDragging = false
    private var cacheProgressHandler: Handler? = null
    private var cacheProgressRunnable: Runnable? = null
    private var subtitleProcessing = false
    private var segmentProcessing = false
    // v2.4.155: Track which episode the currently running segment task belongs to so that
    // switching episodes can cleanly cancel stale UI/notification updates for the old one.
    private var segmentTaskEpisodeId: String? = null
    // v2.4.145: Remember the last reported AI segment progress so we can restore the UI
    // and notification when the user returns to the Activity.
    private var lastSegmentProgress = 0

    // v3.1.12: 指纹审核统计（用于手动AI分段结果标注）
    private var lastFingerprintMatchCount = 0
    private var lastFingerprintDryTotal = 0

    // v3.0.4: 通知权限请求与待处理的水分指纹参数
    private data class FingerprintParams(val episodeId: String, val startMs: Long, val endMs: Long, val title: String?)
    private var pendingFingerprintParams: FingerprintParams? = null
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        pendingFingerprintParams?.let { params ->
            if (isGranted) {
                startAddFingerprintInternal(params)
            } else {
                Toast.makeText(this, "需要通知权限才能生成水分指纹", Toast.LENGTH_SHORT).show()
            }
        }
        pendingFingerprintParams = null
    }

    // v3.0.5: 接收指纹服务结果广播，即使管理页未打开也能提示用户
    private val fingerprintResultReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            when (intent?.action) {
                AudioFingerprintService.ACTION_FINGERPRINT_ADDED -> {
                    Toast.makeText(this@PlayerActivity, "水分指纹已添加", Toast.LENGTH_SHORT).show()
                }
                AudioFingerprintService.ACTION_FINGERPRINT_ERROR -> {
                    val msg = intent.getStringExtra(AudioFingerprintService.EXTRA_FINGERPRINT_MESSAGE) ?: "添加指纹失败"
                    Toast.makeText(this@PlayerActivity, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
    }
    // v2.4.146: Persist progress across Activity recreation.
    // v2.4.148: Use episode-specific keys to prevent the "19% -> 0% -> complete" bug where an
    // old Activity instance finishing a different episode cleared the global progress key.
    private val SEGMENT_PROGRESS_PREFS = "segment_progress_prefs"
    private val KEY_EPISODE_PROGRESS_PREFIX = "progress_"
    private val KEY_EPISODE_COMPLETE_PREFIX = "complete_"
    private val KEY_EPISODE_START_PREFIX = "start_"
    private val KEY_EPISODE_ELAPSED_PREFIX = "elapsed_"
    private val KEY_EPISODE_ETA_PREFIX = "eta_"
    private fun segmentProgressKey(episodeId: String?) = "${KEY_EPISODE_PROGRESS_PREFIX}${episodeId ?: "unknown"}"
    private fun segmentCompleteKey(episodeId: String?) = "${KEY_EPISODE_COMPLETE_PREFIX}${episodeId ?: "unknown"}"
    private fun segmentStartKey(episodeId: String?) = "${KEY_EPISODE_START_PREFIX}${episodeId ?: "unknown"}"
    private fun segmentElapsedKey(episodeId: String?) = "${KEY_EPISODE_ELAPSED_PREFIX}${episodeId ?: "unknown"}"
    private fun segmentEtaKey(episodeId: String?) = "${KEY_EPISODE_ETA_PREFIX}${episodeId ?: "unknown"}"
    // v3.2.78: 任务心跳key——任务线程每次进度回调刷新时间戳；用于检测任务是否真实存活
    // （进程被杀/线程中断后 prefs 里的 segment_processing=true 是陈旧残留，会永久卡住按钮）。
    private fun segmentBeatKey(episodeId: String?) = "beat_${episodeId ?: "unknown"}"
    // v3.2.78: 心跳超过该时长未跳动即判定任务已死亡（第三层等无进度阶段的最长盲区考虑）。
    private val SEGMENT_TASK_BEAT_TIMEOUT_MS = 5 * 60_000L
    private fun isSegmentTaskBeatDead(episodeId: String?): Boolean {
        val epId = episodeId ?: return true
        val pp = getSharedPreferences(SEGMENT_PROGRESS_PREFS, MODE_PRIVATE)
        val beat = maxOf(pp.getLong(segmentBeatKey(epId), 0L), pp.getLong(segmentStartKey(epId), 0L))
        return beat > 0L && System.currentTimeMillis() - beat > SEGMENT_TASK_BEAT_TIMEOUT_MS
    }
    // v2.4.147: Poll persisted progress so a recreated Activity can keep up with a running segment task.
    private var segmentProgressPoller: Handler? = null
    private var segmentProgressRunnable: Runnable? = null
    private var segmentListDisplayText: String = ""  // v2.4.50: Store "片段列表" text to prevent overwrite
    private var lastSkipBackwardTime: Long = 0  // v2.4.54: Debounce backward skip
    private var onResumeTimestamp: Long = 0  // v2.4.55: Post-resume seek blackout
    private var pendingSeekMs: Long = -1L  // [v2.1.5] For search-to-seek
    private var isFreshStart = false // true if user explicitly clicked an episode from the list
    private var pendingAiTaskType: String? = null
    private var isActivityRecreated = false // true if system is recreating this activity (config change, etc.)
    private var freshLaunchTs: Long = 0 // timestamp from intent, used to detect real fresh launches

    // Feature B: Real-time position tracking
    private var currentPlaybackPositionMs: Long = 0
    // v2.4.70: Track duration for stale position detection during episode switch
    private var currentPlaybackDurationMs: Long = 0
    // [v2.0.62] Issue 1 Fix: Service is now the authoritative position source (PowerAmp approach).
    // The service never reports 0 during seeking/buffering, so UI just displays what service reports.
    // We keep a simple UI-level monotonic guard as defense-in-depth.
    private var lastDisplayedPositionMs = 0L
    // [v2.0.71] Issue 1 Fix: Track episode ID for jitter guard. When episode changes,
    // backward jumps are legitimate and should NOT be blocked.
    private var lastJitterEpisodeId: String? = null
    private var isUserSeeking = false
    // [v2.4.41] Seek target position and reset runnable (class-level for cross-method access)
    private var seekTargetPositionMs = -1L  // -1 = no active seek target
    private val resetSeekRunnable = Runnable { isUserSeeking = false; seekTargetPositionMs = -1L }
    // [v2.0.72] Issue 1 Fix: Post-sync stabilization. After onResume/onServiceConnected syncs to
    // service position, ExoPlayer may deliver a series of decreasing positions as it re-buffers.
    // [v2.0.76] Issue 1 Fix: Jitter guard stabilization.
    // During stabilization, ALL backward jumps are HELD regardless of size or consecutive count.
    // After stabilization, backward jumps >=5min (300s) are accepted (genuine seek/episode switch).
    // Position=0 is NEVER accepted as backward jump (player reset/buffering artifact).
    private var jitterSyncTimeMs = 0L
    private var jitterSyncBaseline = 0L
    // v2.4.132: Position lock after episode switch. When set (>0), only accept positions
    // within ±5 seconds of this value. Cleared when a matching position is received.
    // This prevents old episode's position from leaking through after stabilization.
    @Volatile
    private var episodeSwitchLockPos = -1L
    // v2.4.141: Track when the lock was set and how many callbacks have been rejected.
    // If the saved position is stale (playback moved on while the UI was away), we must
    // eventually give up and sync to the live service position instead of freezing the UI.
    private var episodeSwitchLockStartMs = 0L
    private var episodeSwitchLockRejectCount = 0
    private val JITTER_STABILIZE_MS_DEFAULT = 5000L  // 5s for cold start / activity recreate
    private var jitterStabilizeMs = JITTER_STABILIZE_MS_DEFAULT  // dynamic duration, set in onResume
    // Count consecutive backward jumps to detect player reset
    private var consecutiveBackwardJumps = 0
    // [v2.0.76] Track when we last intentionally paused to prevent isPlaying race condition
    private var lastPauseIntentTimeMs = 0L
    // [v2.4.16] Track onResume timestamp to skip stale onPositionChanged callbacks
    private var lastOnResumeTimestampMs = 0L
    private var subtitleTranscripts: List<Transcript> = emptyList()
    private var subtitleAdapter: SubtitleEntryAdapter? = null
    private var lastSubtitleHighlightIdx = -1
    // [v2.4.9] Subtitle scroll pause: when user manually scrolls, pause auto-jump for N seconds
    private var lastUserScrollTimeMs: Long = 0L
    private var isSubtitleScrollPaused: Boolean = false
    private var subtitleScrollPauseDurationMs: Long = 10000L  // default 10s, loaded from settings
    // [跨进程] 服务运行在 ":subtitle" 进程，SubtitleCallback 回调对象无法跨进程传递，
    // 改用广播回传结果。这里维护一份通过广播累积的字幕列表（与数据库互为校验，onResume 时从 DB 同步）。
    private val subtitleBroadcastList = mutableListOf<Transcript>()
    // [v2.0.67] Issue 6: Keep the model name reported by the subtitle service for display.
    private var lastReportedModelName: String = ""
    // [跨进程] 字幕广播接收器的注册状态（防止重复注册 / 重复注销导致崩溃）
    private var subtitleReceiverRegistered = false
    // [跨进程] 接收 SubtitleGeneratorService 发出的字幕广播：在字幕进程崩溃后，主进程（播放）仍可收到
    // 已生成的字幕结果。回调机制保留作为同进程回退。
    private val subtitleReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val episodeId = intent.getStringExtra("episodeId") ?: return
            // 仅处理当前节目，避免切集后旧任务的广播污染当前界面
            val currentId = currentEpisode?.id
            if (currentId != null && episodeId != currentId) return
            when (intent.action) {
                "com.radio.app.SUBTITLE_GENERATED" -> {
                    val text = intent.getStringExtra("text") ?: ""
                    val startMs = intent.getLongExtra("startMs", 0)
                    val endMs = intent.getLongExtra("endMs", 0)
                    val modelName = intent.getStringExtra("modelName") ?: ""
                    if (modelName.isNotBlank()) lastReportedModelName = modelName
                    val transcript = Transcript(text = text, segmentStart = startMs, segmentEnd = endMs).apply {
                        this.episodeId = episodeId
                    }
                    // 去重：同进程回退时回调与广播可能同时触发同一字幕
                    if (subtitleBroadcastList.none { it.segmentStart == startMs && it.segmentEnd == endMs && it.text == text }) {
                        subtitleBroadcastList.add(transcript)
                    }
                    runOnUiThread {
                        if (_binding == null) return@runOnUiThread
                        subtitleTranscripts = subtitleBroadcastList.toList()
                        subtitleAdapter?.setTranscripts(subtitleTranscripts)
                        binding.subtitleView.visibility = View.GONE
                        binding.tvSubtitleTitle.visibility = View.VISIBLE
                        binding.recyclerSubtitles.visibility = View.VISIBLE
                        // [v2.0.67] Issue 6: Show the actual model name used by the service
                        val modelLabel = formatModelName(modelName)
                        binding.tvSubtitleStatus.text = "字幕生成中 (${subtitleTranscripts.size}条) · $modelLabel"
                    }
                }
                "com.radio.app.SUBTITLE_PROGRESS" -> {
                    val progress = intent.getIntExtra("progress", 0)
                    runOnUiThread {
                        if (_binding == null) return@runOnUiThread
                        binding.progressSubtitle.progress = progress
                        val modelLabel = formatModelName(lastReportedModelName)
                        binding.tvSubtitleStatus.text = "字幕生成: $progress% · $modelLabel"
                    }
                }
                "com.radio.app.SUBTITLE_ERROR" -> {
                    val message = intent.getStringExtra("message") ?: "未知错误"
                    runOnUiThread {
                        if (_binding == null) return@runOnUiThread
                        finishAiProcessing("subtitle")
                        binding.tvSubtitleStatus.text = "字幕生成失败: $message"
                        binding.tvSubtitleStatus.visibility = View.VISIBLE
                        Toast.makeText(this@PlayerActivity, message, Toast.LENGTH_SHORT).show()
                        android.util.Log.e("PlayerActivity", "Subtitle broadcast error: $message")
                    }
                }
                // [v2.0.69] Issue 6: Receive model info at the start of subtitle generation
                "com.radio.app.SUBTITLE_MODEL_INFO" -> {
                    val modelName = intent.getStringExtra("modelName") ?: ""
                    val engineType = intent.getStringExtra("engineType") ?: ""
                    if (modelName.isNotBlank()) lastReportedModelName = modelName
                    runOnUiThread {
                        if (_binding == null) return@runOnUiThread
                        val modelLabel = formatModelName(modelName)
                        binding.tvSubtitleStatus.text = "字幕生成中 · $modelLabel"
                        binding.tvSubtitleStatus.visibility = View.VISIBLE
                        android.util.Log.d("PlayerActivity", "[${com.radio.app.RadioApplication.appVersionTag()}] Subtitle model info: $modelName ($engineType) -> $modelLabel")
                    }
                }
                "com.radio.app.SUBTITLE_COMPLETE" -> {
                    runOnUiThread {
                        if (_binding == null) return@runOnUiThread
                        finishAiProcessing("subtitle")
                        // [v2.4.3] Also check DB in case broadcast list is empty (cross-process timing)
                        val episode = currentEpisode
                        if (subtitleBroadcastList.isNotEmpty()) {
                            subtitleTranscripts = subtitleBroadcastList.toList()
                        } else if (episode != null) {
                            val dbHelper = RadioDatabaseHelper.getInstance(this@PlayerActivity)
                            subtitleTranscripts = dbHelper.getTranscripts(episode.id)
                            subtitleBroadcastList.clear()
                            subtitleBroadcastList.addAll(subtitleTranscripts)
                        }
                        subtitleAdapter?.setTranscripts(subtitleTranscripts)
                        binding.subtitleView.visibility = View.GONE
                        // [v2.4.12] Show subtitle title with engine info
                        // [v2.4.31] Append total processing time (总耗时) and speed ratio (倍率)
                        val engineName = intent.getStringExtra("engineName") ?: ""
                        val procTimeMs = intent.getLongExtra("processingTimeMs", 0L)
                        val audioDurMs = intent.getLongExtra("audioDurationMs", 0L)
                        if (engineName.isNotBlank()) {
                            binding.tvSubtitleTitle.text = formatSubtitleTitle(engineName, procTimeMs, audioDurMs)
                        } else if (episode != null) {
                            val info = RadioDatabaseHelper.getInstance(this@PlayerActivity).getTranscriptEngineInfo(episode.id)
                            binding.tvSubtitleTitle.text = formatSubtitleTitle(info.engineName, info.processingTimeMs, info.audioDurationMs)
                        } else {
                            binding.tvSubtitleTitle.text = "字幕"
                        }
                        binding.tvSubtitleTitle.visibility = View.VISIBLE
                        binding.recyclerSubtitles.visibility = View.VISIBLE
                        Toast.makeText(this@PlayerActivity, "字幕生成完成，共${subtitleTranscripts.size}条", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }
    private var lastSegmentHighlightIdx = -1
    private val positionUpdateHandler = Handler(Looper.getMainLooper())
    private val positionUpdateRunnable = object : Runnable {
        override fun run() {
            // [v2.0.62] Service is authoritative for position; just update segment highlights
            val pos = playbackService?.getCurrentPosition() ?: 0L
            val dur = playbackService?.getDuration() ?: 0L
            if (pos > 0 && dur > 0) {
                updateCurrentPositionHighlight()
            }
            // v3.2.59: 分段色块条刷新（视图内部有脏检查，数据未变不会重绘）
            binding.segmentStrip.setSegments(voiceSegments, dur)
            positionUpdateHandler.postDelayed(this, 500)
        }
    }

    companion object {
        private const val PREF_NAME = "jitter_guard"
        private const val KEY_LAST_STARTED_URL = "last_started_url"
        private const val KEY_LAST_STARTED_TS = "last_started_ts"
        private const val KEY_PLAYBACK_IN_PROGRESS = "playback_in_progress"

        fun markFreshLaunchHandled(ctx: android.content.Context, ts: Long) {
            val prefs = ctx.getSharedPreferences(PREF_NAME, android.content.Context.MODE_PRIVATE)
            prefs.edit().putLong("lastHandledTs", ts).apply()
        }

        fun getLastHandledTs(ctx: android.content.Context): Long {
            return ctx.getSharedPreferences(PREF_NAME, android.content.Context.MODE_PRIVATE).getLong("lastHandledTs", 0L)
        }

        fun isPlaybackInProgress(ctx: android.content.Context): Boolean {
            val prefs = ctx.getSharedPreferences(PREF_NAME, android.content.Context.MODE_PRIVATE)
            if (!prefs.getBoolean(KEY_PLAYBACK_IN_PROGRESS, false)) return false
            val ts = prefs.getLong(KEY_LAST_STARTED_TS, 0L)
            return System.currentTimeMillis() - ts < 1800000  // 30 minutes (covers typical background switch duration)
        }

        fun setPlaybackInProgress(ctx: android.content.Context, url: String?) {
            val prefs = ctx.getSharedPreferences(PREF_NAME, android.content.Context.MODE_PRIVATE)
            val editor = prefs.edit()
            if (url == null) {
                editor.putBoolean(KEY_PLAYBACK_IN_PROGRESS, false)
                editor.remove(KEY_LAST_STARTED_URL)
            } else {
                editor.putBoolean(KEY_PLAYBACK_IN_PROGRESS, true)
                editor.putString(KEY_LAST_STARTED_URL, url)
                editor.putLong(KEY_LAST_STARTED_TS, System.currentTimeMillis())
            }
            editor.apply()
        }

        fun getLastStartedUrl(ctx: android.content.Context): String? {
            return ctx.getSharedPreferences(PREF_NAME, android.content.Context.MODE_PRIVATE).getString(KEY_LAST_STARTED_URL, null)
        }

        fun getSavedPositionForEpisode(ctx: android.content.Context, episodeId: String): Long {
            return ctx.getSharedPreferences("playback_positions", android.content.Context.MODE_PRIVATE)
                .getLong(episodeId, -1L)
        }
    }

    // 广播接收器：处理连续播放、下一集等事件
    private val episodeActionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == RadioPlaybackService.BROADCAST_STATE_CHANGED) {
                val action = intent.getStringExtra("action")
                when (action) {
                    "next_episode" -> {
                        android.util.Log.d("PlayerActivity", "Received next_episode broadcast")
                        playNextEpisode()
                    }
                    "prev_episode" -> {
                        android.util.Log.d("PlayerActivity", "Received prev_episode broadcast")
                        playPrevEpisode()
                    }
                }
            }
        }
    }

    private val episodeChangedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == RadioPlaybackService.BROADCAST_EPISODE_CHANGED) {
                val newTitle = intent.getStringExtra("episode_title") ?: return
                val newId = intent.getStringExtra("episode_id") ?: return
                writeNotificationLog("episodeChanged broadcast: title=$newTitle, id=$newId")
                // v3.1.117: 保存旧节目播放位置到历史记录（在 currentEpisode 被覆盖之前）
                val oldId = currentEpisode?.id
                if (oldId != null && oldId != newId) {
                    val oldPos = playbackService?.getCurrentPosition() ?: 0L
                    PlayHistoryUtils.updatePosition(this@PlayerActivity, oldId, oldPos)
                    writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] episodeChangedReceiver: saved old episode position, id=$oldId, pos=$oldPos")
                }
                // [v2.0.93] Fix: Update currentEpisode before calling updateUI(), otherwise
                // updateUI() overwrites tvStationName with old currentEpisode.title.
                val ep = playbackService?.getCurrentEpisode()
                if (ep != null) {
                    currentEpisode = ep
                    val newIdx = episodeList.indexOfFirst { it.id == ep.id }
                    if (newIdx >= 0) currentEpisodeIndex = newIdx
                    // v3.2.67: 切换节目保留分段任务——刷新分段 UI 归属（脱离旧界面/恢复新界面）。
                    syncSegmentUiForCurrentEpisode()
                    clearSubtitles()
                    // v2.4.160: Load DB segments first; only generate simulated if DB has none.
                    ensureSegmentsForCurrentEpisode()
                    // v2.4.135: Reset UI position state to the new episode's saved position immediately
                    // so that the previous episode's progress is not shown after switching.
                    val savedPos = getSavedPositionForEpisode(context ?: return@onReceive, ep.id ?: "")
                    lastDisplayedPositionMs = savedPos
                    jitterSyncBaseline = savedPos
                    // Reset jitter stabilization so onPositionChanged will re-sync from the new baseline
                    jitterSyncTimeMs = System.currentTimeMillis()
                    jitterStabilizeMs = JITTER_STABILIZE_MS_DEFAULT
                    consecutiveBackwardJumps = 0
                    setEpisodeSwitchLock(savedPos)
                    // Apply to UI immediately in case service is not yet prepared
                    val svcDur = playbackService?.getDuration() ?: ep.duration
                    binding.seekBar.max = if (svcDur > 0) svcDur.toInt() else binding.seekBar.max
                    binding.seekBar.progress = savedPos.toInt()
                    binding.tvCurrentTime.text = "${formatTime(savedPos.toInt())} / ${if (svcDur > 0) formatTime(svcDur.toInt()) else "--:--"}"
                    writeNotificationLog(" episodeChanged reset UI position to savedPos=$savedPos, dur=$svcDur for ep=${ep.id}")
                }
                updateUI()
                // v2.4.134: 与 onEpisodeChanged 回调路径保持一致——切换节目后必须强制刷新
                // 显示位置，避免旧节目位置（如 90 分钟）残留到新节目 UI 上。
                // 故障现象：用户反馈"当前播放节目在90分钟，切换节目，新的显示播放位置
                // 也在90分钟"——根因是广播路径没有重置 jitter/position lock，导致
                // onPositionChanged 在 stabilize 期间接受了旧位置。
                runOnUiThread {
                    if (_binding == null) return@runOnUiThread
                    writeJitterLog(" episodeChanged broadcast: force-refresh position for ${ep?.id}")
                    lastDisplayedPositionMs = 0
                    val savedPos = if (ep != null) getSavedPositionForEpisode(this@PlayerActivity, ep.id) else 0L
                    jitterSyncBaseline = savedPos
                    jitterSyncTimeMs = System.currentTimeMillis()
                    consecutiveBackwardJumps = 0
                    if (savedPos > 0) {
                        lastDisplayedPositionMs = savedPos
                        binding.tvCurrentTime.text = "${formatTime(savedPos.toInt())} / --:--"
                        binding.seekBar.progress = savedPos.toInt()
                        setEpisodeSwitchLock(savedPos)
                        writeJitterLog(" episodeChanged broadcast: set position lock to savedPos=$savedPos")
                    } else {
                        binding.tvCurrentTime.text = "00:00 / --:--"
                        binding.seekBar.progress = 0
                        setEpisodeSwitchLock(0L)
                        writeJitterLog(" episodeChanged broadcast: set position lock to 0 (no saved position)")
                    }
                    // v3.1.246-fix: 移除此处新节目历史写入。
                    // 现在由 RadioPlaybackService.playEpisode() 在切集时就地写历史（v3.1.246），
                    // 这样后台连续播放/UI 播放页未存活时节目也能进历史；此处只负责 UI 刷新，避免重复写入。
                }
            }
        }
    }

    private fun saveProcessingState() {
        getSharedPreferences("player_processing_state", MODE_PRIVATE).edit().apply {
            putBoolean("subtitle_processing", subtitleProcessing)
            putBoolean("segment_processing", segmentProcessing)
            // v3.2.67: 持久化任务所属节目，而非当前节目——切换后任务归属保持稳定。
            putString("processing_episode_id", if (segmentProcessing) (segmentTaskEpisodeId ?: currentEpisode?.id ?: "") else "")
        }.apply()
    }

    private fun restoreProcessingState() {
        val prefs = getSharedPreferences("player_processing_state", MODE_PRIVATE)
        val savedEpisodeId = prefs.getString("processing_episode_id", "")
        // v2.4.138: AI segmentation runs in a background Thread that survives Activity destruction.
        // Do NOT clear segmentProcessing automatically when the user exits/re-enters the player;
        // otherwise the UI appears cancelled even though the task is still running.
        subtitleProcessing = prefs.getBoolean("subtitle_processing", false)
        segmentProcessing = prefs.getBoolean("segment_processing", false)
        // v3.2.67: 任务归属恢复——只要保存了任务节目 id，就归属该节目（即使已切换到别的节目），
        // 任务继续在后台运行；UI 是否显示进度由"任务节目==当前节目"决定。
        segmentTaskEpisodeId = if (segmentProcessing && !savedEpisodeId.isNullOrBlank()) {
            savedEpisodeId
        } else {
            null
        }
        // 任务有归属但保存的归属为空（陈旧无主状态）才清除。
        if (segmentProcessing && segmentTaskEpisodeId == null) {
            segmentProcessing = false
            lastSegmentProgress = 0
        }
        // v2.4.148: Restore episode-specific progress. If this episode was already marked
        // complete, don't show the progress bar anymore.
        val currentEpisodeId = currentEpisode?.id ?: savedEpisodeId
        val progressPrefs = getSharedPreferences(SEGMENT_PROGRESS_PREFS, MODE_PRIVATE)
        val isComplete = progressPrefs.getBoolean(segmentCompleteKey(currentEpisodeId), false)
        // v2.4.152: Segment progress is now stored as 0-1000 permille.
        lastSegmentProgress = if (isComplete) 1000 else progressPrefs.getInt(segmentProgressKey(currentEpisodeId), 0)
        // v3.2.67: 完成标记只允许结束归属本节目的任务，不误杀其他节目的后台任务。
        if (isComplete && (segmentTaskEpisodeId == null || segmentTaskEpisodeId == currentEpisodeId)) segmentProcessing = false
        // v3.1.4: 安全检查 — 如果 segmentProcessing 为 true 但进度长时间未更新（超过60秒仍为0），
        // 说明之前的任务已取消但状态未正确保存，清除状态释放按钮
        // v3.1.16: 修复 getString 读取 Long 值的类型转换崩溃
        // v3.2.67: 陈旧检查按任务所属节目判断（任务可能属于其他节目）。
        val taskEpId = segmentTaskEpisodeId
        // v3.2.78: 心跳死亡检测——进程/线程被杀后 segment_processing=true 是陈旧残留，
        // 死任务会让按钮永久弹"正在处理中，请稍候"且无进度条可看。beat 超过5分钟未跳动即清。
        if (segmentProcessing && taskEpId != null && isSegmentTaskBeatDead(taskEpId)) {
            android.util.Log.w("PlayerActivity", "restoreProcessingState: segment task heartbeat dead, clearing stale state (task=$taskEpId)")
            segmentProcessing = false
            segmentTaskEpisodeId = null
            lastSegmentProgress = 0
            saveProcessingState()
        }
        if (segmentProcessing && taskEpId != null) {
            val segmentStartTime = progressPrefs.getLong(segmentStartKey(taskEpId), 0L)
            if (segmentStartTime > 0 && segmentStartTime < System.currentTimeMillis() - 60_000L && lastSegmentProgress == 0) {
                android.util.Log.w("PlayerActivity", "restoreProcessingState: stale segment task detected (started=${segmentStartTime}, now=${System.currentTimeMillis()}, progress=$lastSegmentProgress), clearing")
                segmentProcessing = false
                segmentTaskEpisodeId = null
                lastSegmentProgress = 0
                progressPrefs.edit()
                    .putInt(segmentProgressKey(taskEpId), 0)
                    .putBoolean(segmentCompleteKey(taskEpId), false)
                    .remove(segmentStartKey(taskEpId))
                    .remove(segmentElapsedKey(taskEpId))
                    .remove(segmentEtaKey(taskEpId))
                    .apply()
                saveProcessingState()
            }
        }
        android.util.Log.d("PlayerActivity", "restoreProcessingState: restored subtitle=$subtitleProcessing segment=$segmentProcessing progress=$lastSegmentProgress complete=$isComplete savedEpisode=$savedEpisodeId current=$currentEpisodeId")

        // Safety: only on a genuine fresh start (no saved state) do we clear.
        // If a segment task was saved, keep it alive so it can finish in background.
        if (isFreshStart && savedEpisodeId.isNullOrBlank()) {
            subtitleProcessing = false
            segmentProcessing = false
            segmentTaskEpisodeId = null
            lastSegmentProgress = 0
            getSharedPreferences(SEGMENT_PROGRESS_PREFS, MODE_PRIVATE).edit()
                .putInt(segmentProgressKey(currentEpisodeId), 0)
                .putBoolean(segmentCompleteKey(currentEpisodeId), false)
                .apply()
            android.util.Log.d("PlayerActivity", "restoreProcessingState: genuine fresh start with no saved state, cleared processing flags")
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? RadioPlaybackService.LocalBinder ?: return
            playbackService = binder.getService()
            serviceBound = true
            playbackService?.setCallback(playbackCallback)
            // [v2.0.62] Issue 1 Fix: Service is now authoritative for position.
            // It never reports 0 during seeking/buffering, so we just sync UI to service position.
            // v2.4.123: When switching episodes (isFreshStart or different episode), DON'T sync UI
            // to the old service position. This was causing the UI to show the old episode's
            // position (e.g., 40 minutes) when switching to a new episode. Instead, set UI to 0
            // or the new episode's saved position immediately.
            val svcPos = playbackService?.getCurrentPosition() ?: 0L
            val svcDur = playbackService?.getDuration() ?: 0L
            val syncTime = System.currentTimeMillis()
            val newUrl = currentEpisode?.audioUrl
            val svcUrl = playbackService?.getCurrentPlayingUrl()
            val sameEpisode = playbackService?.isSameEpisodePlaying(newUrl ?: "") ?: false

            if (svcPos > 0 && sameEpisode && !isFreshStart) {
                // Same episode and not fresh start: safe to sync UI to service position
                lastDisplayedPositionMs = svcPos
                jitterSyncTimeMs = syncTime
                jitterStabilizeMs = JITTER_STABILIZE_MS_DEFAULT
                jitterSyncBaseline = svcPos
                consecutiveBackwardJumps = 0
                if (svcDur > 0) {
                    binding.tvCurrentTime.text = "${formatTime(svcPos.toInt())} / ${formatTime(svcDur.toInt())}"
                    binding.seekBar.max = svcDur.toInt()
                    binding.seekBar.progress = svcPos.toInt()
                } else {
                    binding.tvCurrentTime.text = "${formatTime(svcPos.toInt())} / --:--"
                    binding.seekBar.progress = svcPos.toInt()
                }
                writeJitterLog(" onServiceConnected: synced UI to service position=$svcPos, dur=$svcDur")
            } else if (isFreshStart || !sameEpisode) {
                // v2.4.123: Switching to a different episode — DON'T sync UI to old service position.
                // Set UI to the new episode's saved position or 0, so the progress bar
                // doesn't show the old episode's position (e.g., 40 min into new episode).
                val savedPos = getSavedPositionForEpisode(this@PlayerActivity, currentEpisode?.id ?: "")
                if (savedPos > 0) {
                    lastDisplayedPositionMs = savedPos
                    binding.tvCurrentTime.text = "${formatTime(savedPos.toInt())} / --:--"
                    binding.seekBar.progress = savedPos.toInt()
                    // v2.4.132: Set position lock to prevent old episode position from leaking
                    setEpisodeSwitchLock(savedPos)
                    writeJitterLog(" onServiceConnected: episode switch, pre-set UI to savedPos=$savedPos (NOT syncing to old svcPos=$svcPos), locked to $savedPos")
                } else {
                    lastDisplayedPositionMs = 0
                    binding.tvCurrentTime.text = "00:00 / --:--"
                    binding.seekBar.progress = 0
                    // v2.4.132: Lock to 0 since no saved position
                    setEpisodeSwitchLock(0L)
                    writeJitterLog(" onServiceConnected: episode switch, reset UI to 0 (NOT syncing to old svcPos=$svcPos), locked to 0")
                }
            } else if (svcPos > 0) {
                lastDisplayedPositionMs = svcPos
                jitterSyncTimeMs = syncTime
                jitterStabilizeMs = JITTER_STABILIZE_MS_DEFAULT
                jitterSyncBaseline = svcPos
                consecutiveBackwardJumps = 0
                if (svcDur > 0) {
                    binding.tvCurrentTime.text = "${formatTime(svcPos.toInt())} / ${formatTime(svcDur.toInt())}"
                    binding.seekBar.max = svcDur.toInt()
                    binding.seekBar.progress = svcPos.toInt()
                } else {
                    binding.tvCurrentTime.text = "${formatTime(svcPos.toInt())} / --:--"
                    binding.seekBar.progress = svcPos.toInt()
                }
                writeJitterLog(" onServiceConnected: synced UI to service position=$svcPos, dur=$svcDur")
            } else {
                // Service reports 0 - either fresh start or just killed. Pre-set UI to saved position.
                val savedPos = getSavedPositionForEpisode(this@PlayerActivity, currentEpisode?.id ?: "")
                if (savedPos > 0) {
                    lastDisplayedPositionMs = savedPos
                    binding.tvCurrentTime.text = "${formatTime(savedPos.toInt())} / --:--"
                    binding.seekBar.progress = savedPos.toInt()
                    binding.tvLiveIndicator.text = "恢复中..."
                    writeJitterLog(" onServiceConnected: service pos=0, pre-set UI to savedPos=$savedPos")
                } else {
                    lastDisplayedPositionMs = 0
                }
            }

            // Issue 1: If currentEpisode is null (recreated from notification without episode data), get from service
            if (currentEpisode == null) {
                val svcEpisode = playbackService?.getCurrentEpisode()
                if (svcEpisode != null) {
                    currentEpisode = svcEpisode
                    val svcList = loadEpisodeListFromPrefs()
                    if (svcList.isNotEmpty()) {
                        episodeList = svcList
                        currentEpisodeIndex = episodeList.indexOfFirst { it.id == svcEpisode.id }.coerceAtLeast(0)
                    }
                    // v2.4.135: Reset UI position to the service episode's saved position so we don't
                    // carry over the cached position from a different episode.
                    val savedPos = getSavedPositionForEpisode(this@PlayerActivity, svcEpisode.id ?: "")
                    lastDisplayedPositionMs = savedPos
                    jitterSyncBaseline = savedPos
                    jitterSyncTimeMs = System.currentTimeMillis()
                    jitterStabilizeMs = JITTER_STABILIZE_MS_DEFAULT
                    consecutiveBackwardJumps = 0
                    setEpisodeSwitchLock(savedPos)
                    clearSubtitles()
                    updateUI()
                    restoreBackgroundResults()
                    writeJitterLog("onServiceConnected: restored episode from service: ${svcEpisode.title}, savedPos=$savedPos")
                    return
                }
            }

            // v2.4.123: newUrl, svcUrl, sameEpisode already declared above for the UI sync logic.
            val svcStarted = playbackService?.isPlaybackStarted() ?: false
            val svcPlaying = playbackService?.isPlaying() ?: false
            val svcPrepared = playbackService?.isPrepared() ?: false

            val logMsg = "=== onServiceConnected DEBUG ===\n" +
                "  isFreshStart=$isFreshStart, svcStarted=$svcStarted, svcPlaying=$svcPlaying, svcPrepared=$svcPrepared\n" +
                "  sameEpisode=$sameEpisode, newUrl=$newUrl, svcUrl=$svcUrl\n" +
                "  episodeList.size=${episodeList.size}, currentIndex=$currentEpisodeIndex\n" +
                "  playbackInProgress=${isPlaybackInProgress(this@PlayerActivity)}, lastStartedUrl=${getLastStartedUrl(this@PlayerActivity)}"
            android.util.Log.d("PlayerActivity", logMsg)
            writeJitterLog(logMsg)
            writeJitterLog("onServiceConnected: sameEpisode=$sameEpisode, svcStarted=$svcStarted, isFreshStart=$isFreshStart, playbackInProgress=${isPlaybackInProgress(this@PlayerActivity)}")

            // Issue 1 Fix: if the Activity's episode list is stale/empty, try to restore it
            // BEFORE the JITTER-GUARD logic below, so the service's current episode can be
            // matched by URL. The playback service does not expose its own episode list, so
            // we restore from the persisted "episode_list" prefs and the launch intent.
            if (episodeList.isEmpty()) {
                try {
                    val prefs = getSharedPreferences("episode_list", MODE_PRIVATE)
                    val json = prefs.getString("list", null)
                    if (json != null) {
                        val gson = com.google.gson.Gson()
                        val type = object : com.google.gson.reflect.TypeToken<List<com.radio.app.models.Episode>>() {}.type
                        episodeList = ArrayList(gson.fromJson<java.util.ArrayList<com.radio.app.models.Episode>>(json, type) ?: java.util.ArrayList())
                        android.util.Log.d("PlayerActivity", "Restored episode list from service prefs before jitter-guard: ${episodeList.size} episodes")
                    }
                } catch (e: Exception) {
                    android.util.Log.e("PlayerActivity", "Failed to restore episode list before jitter-guard", e)
                }
                if (episodeList.isEmpty()) {
                    val intentEpisodes = intent?.getSerializableExtra("episode_list") as? ArrayList<com.radio.app.models.Episode>
                    if (!intentEpisodes.isNullOrEmpty()) {
                        episodeList = intentEpisodes
                        android.util.Log.d("PlayerActivity", "Restored episode list from intent before jitter-guard: ${episodeList.size} episodes")
                    }
                }
            }

            // 核心防抖：如果服务已经播放同一URL，只更新UI（防止抖动）
            // [v2.0.70] Issue 1 Fix: Also check if the service's player is at a reasonable position.
            // If the service reports position near 0 but saved position is large, the player was
            // reset (e.g., after an error or system kill) and needs playEpisode to restore position.
            if (sameEpisode && svcStarted) {
                val svcPos = playbackService?.getCurrentPosition() ?: 0L
                val savedPosForCheck = getSavedPositionForEpisode(this@PlayerActivity, currentEpisode?.id ?: "")
                val playerReset = savedPosForCheck > 30000 && svcPos < 5000
                if (playerReset) {
                    writeJitterLog("JITTER-GUARD: same episode but svcPos=$svcPos << savedPos=$savedPosForCheck, player was reset, falling through to playEpisode for position restore")
                    // Don't return - fall through to playEpisode to restore position
                } else {
                    setPlaybackInProgress(this@PlayerActivity, null)
                    val msg = "JITTER-GUARD: same episode playing, only update UI (svcPos=$svcPos, savedPos=$savedPosForCheck)"
                    android.util.Log.d("PlayerActivity", msg)
                    writeJitterLog(msg)
                    // v3.1.117: 服务已在播放的节目也应记录到播放历史
                    val jitterEp = currentEpisode
                    if (jitterEp != null) {
                        val savedPos = getSavedPositionForEpisode(this@PlayerActivity, jitterEp.id ?: "")
                        PlayHistoryUtils.recordHistory(this@PlayerActivity, jitterEp, if (savedPos > 0) savedPos else 0L)
                        writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] onServiceConnected JITTER-GUARD(same): recorded history for ${jitterEp.title}")
                    }
                    // v2.4.37: Update jitter guard baseline to current service position.
                    // Without this, the first onPositionChanged callback after switching back
                    // would compare against the OLD lastDisplayedPositionMs (from before onPause),
                    // causing the guard to hold the old position and show jitter.
                    lastDisplayedPositionMs = svcPos
                    jitterSyncBaseline = svcPos
                    jitterSyncTimeMs = System.currentTimeMillis()
                    consecutiveBackwardJumps = 0
                    updateUI()
                    startCacheProgressUpdater()
                    restoreBackgroundResults()
                    setupPreCacheList()
                    return@onServiceConnected
                }
            }

            // [v2.0.64] Issue 1 Fix: Also check by TITLE. Radio audio URLs may change between
            // sessions (different CDN, tokens, timestamps) but the episode is the same.
            // If the service is playing an episode with the same title, don't restart playback.
            // [v2.0.71] Issue 10 Fix: ALSO check episode ID. Different dates with the same time slot
            // have the same title but different IDs. Without checking ID, switching between
            // different dates with the same time slot would be blocked by this jitter guard.
            if (svcStarted && !sameEpisode && currentEpisode != null) {
                val svcEpisode = playbackService?.getCurrentEpisode()
                if (svcEpisode != null && svcEpisode.title == currentEpisode!!.title
                    && svcEpisode.id == currentEpisode!!.id) {
                    // [v2.0.71] Only skip restart if BOTH title AND ID match
                    setPlaybackInProgress(this@PlayerActivity, null)
                    val svcPos = playbackService?.getCurrentPosition() ?: 0L
                    val msg = "${com.radio.app.RadioApplication.appVersionTag()} JITTER-GUARD: same episode title+id '${svcEpisode.title}'/'${svcEpisode.id}' (URL differs), syncing to service position=$svcPos without restart"
                    android.util.Log.d("PlayerActivity", msg)
                    writeJitterLog(msg)
                    // v3.1.117: 服务已在播放的节目也应记录到播放历史
                    val jitterEp2 = currentEpisode
                    if (jitterEp2 != null) {
                        val savedPos = getSavedPositionForEpisode(this@PlayerActivity, jitterEp2.id ?: "")
                        PlayHistoryUtils.recordHistory(this@PlayerActivity, jitterEp2, if (savedPos > 0) savedPos else 0L)
                        writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] onServiceConnected JITTER-GUARD(title+id): recorded history for ${jitterEp2.title}")
                    }
                    lastDisplayedPositionMs = svcPos
                    updateUI()
                    startCacheProgressUpdater()
                    restoreBackgroundResults()
                    setupPreCacheList()
                    return@onServiceConnected
                }
            }

            // JITTER-GUARD: Service正在播放不同的episode（如自动切集后），同步Activity到Service的当前状态
            // Service是播放状态的唯一真相源，不要强制切回Activity中过时的episode
            // [v2.0.43] Issue 5 Fix: 当 isFreshStart=true（用户主动从节目列表选择了新节目）时，
            // 绝不同步到service的旧节目。用户的选择优先于service的当前状态。
            // 之前的bug：即使用户选择了"下班路上"，JITTER-GUARD也会强制同步回service正在播放的"旅行大玩家"，
            // 导致"无论点击哪个节目，当前播放的节目都不变"。
            // [v2.2.1] 当 pendingSeekMs > 0（来自搜索跳转）时，跳过JITTER-GUARD，
            // 强制切换到搜索结果中的节目。
            if (svcStarted && !sameEpisode && !isFreshStart && pendingSeekMs <= 0) {
                // Try to find the service's current episode by URL
                val svcMatch = episodeList.firstOrNull { it.audioUrl == svcUrl }
                if (svcMatch != null) {
                    val syncMsg = "JITTER-GUARD: service playing different episode (svc=${svcMatch.title}, url matched), syncing Activity to service instead of restarting (isFreshStart=$isFreshStart)"
                    android.util.Log.d("PlayerActivity", syncMsg)
                    writeJitterLog(syncMsg)
                    currentEpisode = svcMatch
                    clearSubtitles()
                    currentEpisodeIndex = episodeList.indexOf(svcMatch).coerceAtLeast(0)
                    updateUI()
                } else {
                    val syncMsg = "JITTER-GUARD: service playing unknown episode (svcUrl=$svcUrl), updating UI without restarting (isFreshStart=$isFreshStart)"
                    android.util.Log.d("PlayerActivity", syncMsg)
                    writeJitterLog(syncMsg)
                    val svcEpisode = playbackService?.getCurrentEpisode()
                    if (svcEpisode != null) {
                        currentEpisode = svcEpisode
                        clearSubtitles()
                        currentEpisodeIndex = episodeList.indexOfFirst { it.id == svcEpisode.id }.coerceAtLeast(0)
                        updateUI()
                        restoreBackgroundResults()
                    }
                }
                // v3.1.117: 服务已在播放的节目也应记录到播放历史
                val jitterEp3 = currentEpisode
                if (jitterEp3 != null) {
                    val savedPos = getSavedPositionForEpisode(this@PlayerActivity, jitterEp3.id ?: "")
                    PlayHistoryUtils.recordHistory(this@PlayerActivity, jitterEp3, if (savedPos > 0) savedPos else 0L)
                    writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] onServiceConnected JITTER-GUARD(diff): recorded history for ${jitterEp3.title}")
                }
                saveLastEpisode()
                setPlaybackInProgress(this@PlayerActivity, null)
                updateUI()
                startCacheProgressUpdater()
                restoreBackgroundResults()
                setupPreCacheList()
                return@onServiceConnected
            } else if (svcStarted && !sameEpisode && isFreshStart) {
                // [v2.0.43] Issue 5 Fix: 用户主动选择了新节目，service正在播放旧节目。
                // 必须播放用户选择的节目，而不是同步到service的旧节目。
                writeJitterLog(" JITTER-GUARD BYPASSED: isFreshStart=true, user selected '${currentEpisode?.title}' but service playing '${playbackService?.getCurrentEpisode()?.title}'. Playing user's selection.")
                // 不return，继续执行下面的playEpisode逻辑
            }

            // JITTER-PREVENT: skip if we already started this exact URL
            if (getLastStartedUrl(this@PlayerActivity) == newUrl && isPlaybackInProgress(this@PlayerActivity)) {
                val msg = "Already starting playback for same URL, skipping duplicate: $newUrl"
                android.util.Log.d("PlayerActivity", msg)
                writeJitterLog(msg)
                return@onServiceConnected
            }
            
            // 需要开始/重新开始播放
            // 如果服务正在初始化播放，跳过重复启动
            if (playbackService?.playbackInitializing == true) {
                val msg = "Service is initializing playback, skipping duplicate start"
                android.util.Log.d("PlayerActivity", msg)
                writeJitterLog(msg)
                updateUI()
                startCacheProgressUpdater()
                restoreBackgroundResults()
                setupPreCacheList()
                return@onServiceConnected
            }

            setPlaybackInProgress(this@PlayerActivity, newUrl)

            // Issue 1 Fix: 显示保存位置前，先验证其合理性（不超过 episode duration）
            var savedPos = getSavedPositionForEpisode(this@PlayerActivity, currentEpisode?.id ?: "")
            val svcDuration = playbackService?.getDuration() ?: 0L
            val epDuration = currentEpisode?.duration ?: 0L
            // 取服务和 episode 中较大的 duration 作为校验基准（单位可能不同：ms vs s）
            val maxDuration = maxOf(svcDuration, epDuration * if (epDuration > 0 && epDuration < 100000) 1000 else 1)
            // [v2.0.45] Issue 1 Fix: When maxDuration=0 (service killed, episode from memory has no duration),
            // treat savedPos as valid if > 0. Can't validate against unknown duration.
            // Previously: isValidSavedPos=false → UI not pre-set → progress bar shows 0 then jumps → FLICKER
            var isValidSavedPos = if (maxDuration > 0) {
                savedPos > 0 && savedPos <= maxDuration
            } else {
                savedPos > 0  // Can't validate, but position exists
            }

            // Issue 1 Fix [v2.0.42]: 当服务被杀死 (!svcStarted) 时，保留实际 savedPos 传给 playEpisode，
            // 让服务重新初始化时 seek 到正确位置。onResume 已经处理了 UI 防抖（只在服务无位置时显示缓存位置）。
            // 之前设为 0 会导致播放从头开始（进度回退），设为 -1 也一样。
            if (!svcStarted) {
                writeJitterLog(" Service was killed (!svcStarted), keeping savedPos=${savedPos}ms (valid=$isValidSavedPos) to pass to playEpisode for position restore")
            }

            // [v2.0.62] Issue 1 Fix: Pre-set UI to savedPos when service is killed
            // Service will report authoritative position during buffering (never 0)
            if (!svcStarted && currentEpisode != null && isValidSavedPos) {
                binding.tvCurrentTime.text = "${formatTime(savedPos.toInt())} / --:--"
                binding.seekBar.progress = savedPos.toInt()
                binding.tvLiveIndicator.text = "恢复中..."
                lastDisplayedPositionMs = savedPos
                writeJitterLog(" Pre-setting UI to saved position: ${savedPos}ms (svcStarted=$svcStarted, isFreshStart=$isFreshStart)")
            } else if (!isFreshStart && currentEpisode != null && savedPos > 0 && !isValidSavedPos) {
                writeJitterLog("Skipping invalid saved position: ${savedPos}ms exceeds maxDuration=$maxDuration, episode=${currentEpisode?.title}")
            }

            val msg = if (sameEpisode && !svcStarted) {
                "Same episode, service was killed, restoring from saved position: ${savedPos}ms (valid=$isValidSavedPos)"
            } else {
                "${com.radio.app.RadioApplication.appVersionTag()} [EPISODE] Different episode, starting new playback: ${currentEpisode?.title} (was svc=${playbackService?.getCurrentEpisode()?.title}), isFreshStart=$isFreshStart"
            }
            android.util.Log.d("PlayerActivity", msg)
            writeJitterLog(msg)

            if (!svcStarted) {
                writeJitterLog("Service was killed, will restore playback. savedPos=${savedPos}ms, valid=$isValidSavedPos, episode=${currentEpisode?.title}")
            }

            // If episode list is empty (activity recreated without intent), try to restore from prefs
            if (episodeList.isEmpty()) {
                try {
                    val prefs = getSharedPreferences("episode_list", MODE_PRIVATE)
                    val json = prefs.getString("list", null)
                    if (json != null) {
                        val gson = com.google.gson.Gson()
                        val type = object : com.google.gson.reflect.TypeToken<List<com.radio.app.models.Episode>>() {}.type
                        episodeList = ArrayList(gson.fromJson<java.util.ArrayList<com.radio.app.models.Episode>>(json, type) ?: java.util.ArrayList())
                        android.util.Log.d("PlayerActivity", "Restored episode list from prefs: ${episodeList.size} episodes")
                    }
                } catch (e: Exception) {
                    android.util.Log.e("PlayerActivity", "Failed to restore episode list", e)
                }
            }

            if (episodeList.isEmpty()) {
                // Try to get from intent
                val intentEpisodes = intent?.getSerializableExtra("episode_list") as? ArrayList<com.radio.app.models.Episode>
                if (!intentEpisodes.isNullOrEmpty()) {
                    episodeList = intentEpisodes
                    android.util.Log.d("PlayerActivity", "Restored episode list from intent: ${episodeList.size} episodes")
                }
            }

            if (currentStation != null) {
                playbackService?.playStation(currentStation!!)
            } else {
                val audioUrl = currentEpisode?.audioUrl
                if (!audioUrl.isNullOrBlank()) {
                    currentEpisode?.let { episode ->
                        if (isFreshStart) {
                            // v2.4.45: ALWAYS restore saved position when isFreshStart=true.
                            // Previous code only restored when svcStarted=false (service killed).
                            // When service was running, startPos=-1 → played from 0, losing progress.
                            val startPos = if (pendingSeekMs > 0) {
                                pendingSeekMs
                            } else {
                                // Always try to restore saved position
                                val savedPos = playbackService?.getSavedPositionForEpisode(episode) ?: -1L
                                val cachedPos = getSharedPreferences("player_position_cache", MODE_PRIVATE).getLong("cached_position", 0L)
                                val cachedEpId = getSharedPreferences("player_position_cache", MODE_PRIVATE).getString("cached_episode_id", "")
                                val restorePos = if (cachedPos > 30000 && cachedEpId == episode.id) cachedPos else savedPos
                                if (restorePos > 30000) {
                                    writeJitterLog(" onServiceConnected: isFreshStart, restoring pos=$restorePos (saved=$savedPos, cached=$cachedPos, svcStarted=$svcStarted)")
                                }
                                restorePos
                            }
                            writeJitterLog("onServiceConnected: isFreshStart, playEpisode with startPos=$startPos (pendingSeekMs=$pendingSeekMs, svcStarted=$svcStarted)")
                            playbackService?.playEpisode(episode, false, startPos)
                            pendingSeekMs = -1L  // [v2.1.9] Clear after use
                            // v2.4.44: Reset isFreshStart after first play so reconnections restore position
                            isFreshStart = false
                            // v3.1.117: 记录播放历史
                            PlayHistoryUtils.recordHistory(this@PlayerActivity, episode, if (startPos > 0) startPos else 0L)
                        } else {
                            // [v2.2.0] If pendingSeekMs from search, use it instead of savedPosition
                            var savedPosition = if (pendingSeekMs > 0) {
                                writeJitterLog("onServiceConnected: using pendingSeekMs=$pendingSeekMs instead of savedPosition")
                                pendingSeekMs
                            } else {
                                playbackService?.getSavedPositionForEpisode(episode) ?: -1L
                            }
                            // v2.4.66: Prefer SharedPreferences savedPosition over Activity cached pos.
                            // The v2.0.76 logic preferred Activity cache, but the cache is often stale
                            // (saved at onPause time, which may be much earlier than the last periodic save).
                            // SharedPreferences is updated every 5 seconds during playback and on seek,
                            // so it's always the most recent position.
                            val activityCachedPos = getSharedPreferences("player_position_cache", MODE_PRIVATE).getLong("cached_position", 0L)
                            val activityCachedEpId = getSharedPreferences("player_position_cache", MODE_PRIVATE).getString("cached_episode_id", "")
                            // v2.4.66: Only use Activity cache as fallback if SharedPreferences has no position
                            if (!svcStarted && savedPosition <= 0 && activityCachedPos > 30000 && activityCachedEpId == episode.id) {
                                writeJitterLog(" No savedPos in SharedPreferences, using Activity cached pos=$activityCachedPos as fallback")
                                savedPosition = activityCachedPos
                            } else if (!svcStarted && savedPosition > 0 && activityCachedPos > 30000 && activityCachedEpId == episode.id) {
                                // v2.4.66: Use whichever is larger (more recent) position
                                if (savedPosition < activityCachedPos) {
                                    writeJitterLog(" Activity cached pos=$activityCachedPos is more recent than savedPos=$savedPosition, using cached")
                                    savedPosition = activityCachedPos
                                } else {
                                    writeJitterLog(" Using SharedPreferences savedPos=$savedPosition (more recent than Activity cache=$activityCachedPos)")
                                }
                            }
                            val epDurMs = episode.duration * if (episode.duration > 0 && episode.duration < 100000) 1000 else 1
                            if (savedPosition > 0 && epDurMs > 0 && savedPosition > epDurMs) {
                                writeJitterLog("Service killed restore: savedPosition=${savedPosition}ms exceeds episode duration=${epDurMs}ms, clamping to 0")
                                savedPosition = 0L
                            }
                            val msg = "${com.radio.app.RadioApplication.appVersionTag()} restoring position: savedPos=${savedPosition}ms, epDur=${epDurMs}ms, svcStarted=$svcStarted, activityCached=$activityCachedPos"
                            android.util.Log.d("PlayerActivity", msg)
                            writeJitterLog(msg)
                            if (savedPosition > 0) {
                                lastDisplayedPositionMs = savedPosition
                                jitterSyncTimeMs = System.currentTimeMillis()
                                jitterSyncBaseline = savedPosition
                                consecutiveBackwardJumps = 0
                                binding.tvCurrentTime.text = "${formatTime(savedPosition.toInt())} / --:--"
                                binding.seekBar.progress = savedPosition.toInt()
                                binding.tvLiveIndicator.text = "恢复中..."
                            }
                            playbackService?.playEpisode(episode, false, savedPosition)
                            // v3.1.117: 记录播放历史
                            PlayHistoryUtils.recordHistory(this@PlayerActivity, episode, if (savedPosition > 0) savedPosition else 0L)
                        }
                    }
                }
            }
            setupPreCacheList()
            updateUI()
            // v2.4.160: Load DB segments first; only generate simulated if DB has none.
            ensureSegmentsForCurrentEpisode()
            restoreBackgroundResults()
            startCacheProgressUpdater()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            setPlaybackInProgress(this@PlayerActivity, null)
            android.util.Log.d("PlayerActivity", "onServiceDisconnected")
            writeJitterLog("onServiceDisconnected")
            playbackService = null
            serviceBound = false
        }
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

    private fun writeLog(category: String, msg: String) {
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
            // v3.2.122: 超限改为改名备份（与 precache.log 一致），不再截断丢弃历史
            com.radio.app.utils.FileLogUtils.rotateIfTooLarge(logFile)
        } catch (_: Exception) {}
    }
    private fun writeJitterLog(msg: String) = writeLog("jitter", msg)
    private fun writeDislikeLog(msg: String) = writeLog("dislike", msg)
    private fun writeNotificationLog(msg: String) = writeLog("notification", msg)

    // v3.1.111: 将崩溃/异常详情写入指纹日志（与SegmentGenerator/AudioSegmentAnalyzer共用同一日志文件）
    private fun writeFingerprintLog(msg: String) {
        try {
            val logDir = java.io.File(com.radio.app.RadioApplication.getLogDir(this), "fingerprint")
            if (!logDir.exists()) logDir.mkdirs()
            val logFile = java.io.File(logDir, "fingerprint_segment.log")
            val ts = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
            java.io.FileWriter(logFile, true).use { it.append("[$ts] [PlayerActivity] $msg\n") }
            com.radio.app.utils.FileLogUtils.rotateIfTooLarge(logFile)
        } catch (_: Exception) {}
    }

    // v2.4.141: Helpers to manage the episode-switch position lock consistently.
    private fun setEpisodeSwitchLock(pos: Long) {
        episodeSwitchLockPos = pos
        episodeSwitchLockStartMs = System.currentTimeMillis()
        episodeSwitchLockRejectCount = 0
    }
    private fun clearEpisodeSwitchLock() {
        episodeSwitchLockPos = -1L
        episodeSwitchLockStartMs = 0L
        episodeSwitchLockRejectCount = 0
    }

    // Issue 6 & 8: episode list operations (highlight + click-to-switch) now written to
    // the jitter log so they are included in the user's log export.
    private fun writeEpisodeLog(message: String) {
        // Write to jitter log so it's included in user's log export
        writeJitterLog("[EPISODE] $message")
    }

    /**
     * 设置预缓存列表：传递当前节目之后的所有节目（跨天支持）
     * 服务端会根据 preloadCacheCount 限制实际下载数量
     */
    private fun setupPreCacheList() {
        val settings = AppSettings.getInstance(this)
        if (!settings.autoCache) {
            android.util.Log.d("PlayerActivity", "setupPreCacheList: pre-cache disabled (autoCache=false)")
            return
        }
        // v3.1.186: 如果当前节目不在episodeList中（跨天播放后episodeList未更新），
        // 尝试从SharedPreferences或API重新加载正确的节目列表
        val curEp = currentEpisode
        if (curEp != null && (episodeList.isEmpty() || episodeList.indexOfFirst { it.id == curEp.id } < 0)) {
            val curStation = curEp.stationId
            val curDate = curEp.broadcastAt?.take(10)
            android.util.Log.d("PlayerActivity", "setupPreCacheList: current episode not in episodeList, trying to reload (station=$curStation, date=$curDate)")
            writeJitterLog("setupPreCacheList: current episode not in episodeList (id=${curEp.id}), reloading...")
            // 先尝试从SharedPreferences加载
            var reloaded = false
            if (!curStation.isNullOrBlank() && !curDate.isNullOrBlank()) {
                try {
                    val prefs = getSharedPreferences("episode_list", MODE_PRIVATE)
                    val json = prefs.getString("list", null)
                    if (json != null) {
                        val gson = com.google.gson.Gson()
                        val type = object : com.google.gson.reflect.TypeToken<List<com.radio.app.models.Episode>>() {}.type
                        val savedList = gson.fromJson<List<com.radio.app.models.Episode>>(json, type)
                        if (savedList != null && savedList.any { it.id == curEp.id }) {
                            episodeList = ArrayList(savedList)
                            currentEpisodeIndex = savedList.indexOfFirst { it.id == curEp.id }.coerceAtLeast(0)
                            reloaded = true
                            android.util.Log.d("PlayerActivity", "setupPreCacheList: reloaded from SharedPreferences, ${episodeList.size} episodes, idx=$currentEpisodeIndex")
                            writeJitterLog("setupPreCacheList: reloaded from SharedPreferences, size=${episodeList.size}, idx=$currentEpisodeIndex")
                        }
                    }
                } catch (_: Exception) {}
                // 如果SharedPreferences中也没有，从API获取
                if (!reloaded) {
                    try {
                        val apiService = com.radio.app.network.EpisodeApiService.getInstance()
                        val freshEpisodes = apiService.fetchEpisodesByDateSync(curStation, curDate)
                        if (freshEpisodes != null && freshEpisodes.isNotEmpty()) {
                            episodeList = ArrayList(freshEpisodes)
                            currentEpisodeIndex = freshEpisodes.indexOfFirst { it.id == curEp.id }.coerceAtLeast(0)
                            reloaded = true
                            android.util.Log.d("PlayerActivity", "setupPreCacheList: reloaded from API, ${episodeList.size} episodes, idx=$currentEpisodeIndex")
                            writeJitterLog("setupPreCacheList: reloaded from API, size=${episodeList.size}, idx=$currentEpisodeIndex")
                        }
                    } catch (_: Exception) {}
                }
            }
            if (!reloaded) {
                android.util.Log.d("PlayerActivity", "setupPreCacheList: failed to reload episode list for station=$curStation date=$curDate")
                writeJitterLog("setupPreCacheList: FAILED to reload episode list")
                // v3.1.271-fix: 重新加载失败必须中止，禁止继续使用内存中与当前节目无关的旧 episodeList。
                // 根因（schedule.log 15:45:36.167/.173 佐证）：切换节目到 05-09 时内存 episodeList 仍是
                // 05-06 旧节目单，reload 失败后未 return，旧列表 subList 出的 11 个 05-06 节目被
                // setPreCacheEpisodeList 直接覆盖 precache_list 存储（119条→11条），随后 buildPlaybackSchedule
                // 读到的预缓存队列全是 05-06 旧数据 → 播放计划被更早日期旧节目污染。
                return
            }
        }
        if (episodeList.isEmpty() || currentEpisodeIndex < 0) {
            android.util.Log.d("PlayerActivity", "setupPreCacheList: no episode list available (size=${episodeList.size}, index=$currentEpisodeIndex)")
            return
        }
        val startIdx = currentEpisodeIndex + 1
        if (startIdx >= episodeList.size) {
            android.util.Log.d("PlayerActivity", "setupPreCacheList: no more episodes after current (index=$currentEpisodeIndex, total=${episodeList.size})")
            return
        }
        // 传递所有后续节目（不限数量），服务端会根据preloadCacheCount控制下载数
        val upcomingEpisodes = episodeList.subList(startIdx, episodeList.size)
        android.util.Log.d("PlayerActivity", "setupPreCacheList: setting ${upcomingEpisodes.size} upcoming episodes: ${upcomingEpisodes.joinToString(", ") { "${it.title}[${it.broadcastAt?.take(10) ?: "?"}]" }}")
        writeJitterLog("setupPreCacheList: ${upcomingEpisodes.size} episodes from idx=$startIdx, episodes: ${upcomingEpisodes.joinToString(", ") { "${it.id}:${it.title}[${it.broadcastAt?.take(10) ?: "?"}]" }}")
        playbackService?.setPreCacheEpisodeList(upcomingEpisodes)
        playbackService?.triggerPreCacheIndependently()
    }

    private val playbackCallback = object : RadioPlaybackService.Callback {
        override fun onStateChanged(playing: Boolean) {
            runOnUiThread {
                if (_binding == null) return@runOnUiThread
                // v2.4.47: CRITICAL FIX - Suppress ALL button state changes during user seeking.
                // User correctly identified that seek causes ExoPlayer to briefly report
                // isPlaying=false (buffering) then isPlaying=true, which toggles the
                // play/pause button icon and "播放中" text, causing visual flicker.
                // During a seek, we know playback is still active, so don't change button state.
                if (isUserSeeking) {
                    writeJitterLog(" onStateChanged: SUPPRESSED (isUserSeeking, playing=$playing)")
                    return@runOnUiThread
                }
                updatePlayPauseButton(playing)
                if (playing) {
                    hasError = false
                    hasErrorToastShown = false
                    binding.tvAiProgress.visibility = View.INVISIBLE
                    // Clear playback-in-progress flag once playback is confirmed started
                    setPlaybackInProgress(this@PlayerActivity, null)
                }
                binding.tvLiveIndicator.text = if (hasError) "播放失败" else if (playing) "播放中" else "已暂停"
                binding.tvLiveIndicator.visibility = if (playing || hasError) View.VISIBLE else View.INVISIBLE
            }
        }

        override fun onPositionChanged(position: Long, duration: Long) {
            runOnUiThread {
                if (_binding == null) return@runOnUiThread
                val now = System.currentTimeMillis()

                // v2.4.132: Position lock after episode switch. Only accept positions within
                // ±5 seconds of the lock value. Prevents old episode's position from leaking
                // through after stabilization period ends.
                if (episodeSwitchLockPos >= 0 && !isUserSeeking) {
                    val delta = kotlin.math.abs(position - episodeSwitchLockPos)
                    if (delta > 5000L) {
                        // v2.4.141: Don't reject forever. If the saved position is stale
                        // (playback continued while the UI was away), the live service position
                        // will keep drifting away from the lock. After 3 rejected callbacks or
                        // 8 seconds, treat the lock as stale and sync to the live position.
                        episodeSwitchLockRejectCount++
                        val lockElapsed = now - episodeSwitchLockStartMs
                        if (episodeSwitchLockRejectCount >= 3 || lockElapsed > 8000L) {
                            writeJitterLog(" POS-LOCK: stale lock cleared (pos=$position, lock=$episodeSwitchLockPos, rejects=$episodeSwitchLockRejectCount, elapsed=${lockElapsed}ms)")
                            clearEpisodeSwitchLock()
                            lastDisplayedPositionMs = position
                            jitterSyncBaseline = position
                            jitterSyncTimeMs = now
                            consecutiveBackwardJumps = 0
                            lastJitterEpisodeId = currentEpisode?.id
                            // Sync UI to the live service position and continue normally.
                            if (duration > 0) {
                                binding.tvCurrentTime.text = "${formatTime(position.toInt())} / ${formatTime(duration.toInt())}"
                                binding.seekBar.max = duration.toInt()
                                binding.seekBar.progress = position.toInt()
                            } else {
                                binding.tvCurrentTime.text = "${formatTime(position.toInt())} / --:--"
                                binding.seekBar.progress = position.toInt()
                            }
                            return@runOnUiThread
                        }
                        if (consecutiveBackwardJumps == 0 || consecutiveBackwardJumps % 5 == 0) {
                            writeJitterLog(" POS-LOCK: reject pos=$position (lock=$episodeSwitchLockPos, delta=${delta}ms, rejects=$episodeSwitchLockRejectCount)")
                        }
                        consecutiveBackwardJumps++
                        return@runOnUiThread
                    } else {
                        // Position matches lock — clear lock and accept
                        writeJitterLog(" POS-LOCK: accept pos=$position (lock=$episodeSwitchLockPos, delta=${delta}ms), clearing lock")
                        clearEpisodeSwitchLock()
                        lastDisplayedPositionMs = position
                        jitterSyncBaseline = position
                        jitterSyncTimeMs = now
                        consecutiveBackwardJumps = 0
                        // Update UI
                        if (duration > 0) {
                            binding.tvCurrentTime.text = "${formatTime(position.toInt())} / ${formatTime(duration.toInt())}"
                            binding.seekBar.max = duration.toInt()
                            binding.seekBar.progress = position.toInt()
                        } else {
                            binding.tvCurrentTime.text = "${formatTime(position.toInt())} / --:--"
                            binding.seekBar.progress = position.toInt()
                        }
                        lastJitterEpisodeId = currentEpisode?.id
                        return@runOnUiThread
                    }
                }

                // [v2.0.72] Issue 1 Fix: When episode changes, reset jitter guard to allow
                // legitimate backward jumps (e.g., new episode starts from 0, or player
                // was killed and restored to a different position).
                val currentEpId = currentEpisode?.id
                var displayPosition = position
                if (currentEpId != null && currentEpId != lastJitterEpisodeId) {
                    // v2.4.70: Fix continuous playback progress bar stuck at 100%.
                    // When episode auto-switches (continuous play), ExoPlayer may still report
                    // the OLD episode's end position (e.g., 7198144) for a few callbacks before
                    // the new episode loads. If we accept this old position, the progress bar
                    // shows 100% (full) for the new episode until ExoPlayer catches up.
                    // Fix: If position is >90% of the OLD episode's duration, it's likely a
                    // stale position from the old episode — skip it and wait for a valid position.
                    // v2.4.91: Add 5-second timeout to prevent UI from being stuck indefinitely.
                    val oldDuration = currentPlaybackDurationMs
                    val timeSinceEpisodeChange = now - (jitterSyncTimeMs)
                    if (oldDuration > 10000 && position > oldDuration * 0.9 && timeSinceEpisodeChange < 5000) {
                        writeJitterLog(" onPositionChanged: episode changed to $currentEpId, but pos=$position is near old duration=$oldDuration (>90%), likely stale — waiting (timeout in ${(5000-timeSinceEpisodeChange)/1000}s)")
                        return@runOnUiThread
                    }
                    if (oldDuration > 10000 && position > oldDuration * 0.9 && timeSinceEpisodeChange >= 5000) {
                        writeJitterLog(" onPositionChanged: stale position timeout expired, accepting pos=$position")
                    }
                    // [v2.0.73] Issue 1 Fix: Don't accept position=0 on episode change (player not ready yet).
                    // Wait for a valid position (>2s) before setting baseline, otherwise UI flashes 0.
                    // v2.4.123: When episode changes, check if reported position is close to the
                    // new episode's expected startPos. If it's way off (e.g., old episode's position
                    // still being reported by ExoPlayer before seek completes), reject it.
                    // v2.4.128: When expectedStart is 0 (no saved position), reject positions > 30s
                    // as they are likely the old episode's position leaking through.
                    if (position > 2000) {
                        // v2.4.123: Check if this position is reasonable for the new episode
                        val expectedStart = getSavedPositionForEpisode(this@PlayerActivity, currentEpId)
                        if (expectedStart > 0 && position > 0) {
                            val delta = position - expectedStart
                            if (delta > 300000) {
                                // Position is more than 5 minutes ahead of expected start — likely
                                // the old episode's position still being reported by ExoPlayer.
                                writeJitterLog(" onPositionChanged: episode changed to $currentEpId, REJECTING pos=$position (expected ~$expectedStart, delta=${delta}ms, likely old episode position)")
                                lastJitterEpisodeId = currentEpId
                                // Don't update lastDisplayedPositionMs — keep the savedPos set in onServiceConnected
                                return@runOnUiThread
                            }
                        } else if (expectedStart <= 0 && position > 30000) {
                            // v2.4.128: No saved position for new episode, but position > 30s.
                            // This is likely the old episode's position — reject it.
                            writeJitterLog(" onPositionChanged: episode changed to $currentEpId, REJECTING pos=$position (no savedPos, pos > 30s, likely old episode position)")
                            lastJitterEpisodeId = currentEpId
                            return@runOnUiThread
                        }
                        writeJitterLog(" onPositionChanged: episode changed from $lastJitterEpisodeId to $currentEpId, resetting jitter guard (pos=$position)")
                        lastJitterEpisodeId = currentEpId
                        lastDisplayedPositionMs = position
                        consecutiveBackwardJumps = 0
                        jitterSyncTimeMs = now
                        // v2.4.128: Don't set jitterSyncBaseline to the reported position.
                        // Keep the baseline set in onEpisodeChanged (saved position or 0).
                        // This prevents old episode positions from becoming the stabilization baseline.
                        jitterSyncBaseline = if (expectedStart > 0) expectedStart else 0
                    } else {
                        // [v2.4.19] Episode changed with pos=0: reset to 0 instead of HOLDING old position
                        // Old code held lastDisplayedPositionMs which caused flicker between old/new episode positions
                        writeJitterLog(" onPositionChanged: episode changed to $currentEpId, pos=$position (<2s), resetting to 0 (was lastPos=$lastDisplayedPositionMs)")
                        lastJitterEpisodeId = currentEpId
                        lastDisplayedPositionMs = 0
                        consecutiveBackwardJumps = 0
                        jitterSyncTimeMs = now
                        jitterSyncBaseline = 0
                        // Skip seekBar update — wait for valid position
                        return@runOnUiThread
                    }
                }

                // [v2.4.41] COMPLETE REWRITE of jitter guard.
                // Old approach: detect backward jumps and HOLD them. Failed because:
                //   - During isUserSeeking, ALL positions were accepted (including 0, old pos)
                //   - Stabilization was too short (1s) for app switch-back
                //   - Couldn't distinguish transitional ExoPlayer positions from real ones
                //
                // New approach: "Seek Position Lock"
                // 1. During user seek (isUserSeeking + seekTargetPositionMs):
                //    Only accept positions within ±5s of the target. HOLD everything else.
                // 2. During stabilization (app switch-back):
                //    Only accept positions within ±30s of baseline. HOLD everything else.
                // 3. After stabilization: accept forward progress and large backward jumps (>=300s)
                val inStabilization = (now - jitterSyncTimeMs) < jitterStabilizeMs
                val recentPause = (now - lastPauseIntentTimeMs) < 2000L

                // [v2.4.41] SEEK LOCK: During user seek, only accept positions near target
                if (isUserSeeking && seekTargetPositionMs >= 0) {
                    val deltaFromTarget = kotlin.math.abs(position - seekTargetPositionMs)
                    if (deltaFromTarget <= 5000L) {
                        // Position is close to target - seek complete, accept it
                        writeJitterLog(" SEEK-LOCK: accept pos=$position (target=$seekTargetPositionMs, delta=${deltaFromTarget}ms)")
                        lastDisplayedPositionMs = position
                        displayPosition = position
                        seekTargetPositionMs = -1L  // Clear target
                        // v2.4.43: Also update stabilization baseline to the accepted position.
                        // Without this, the next onPositionChanged callback (which might have
                        // seekTargetPositionMs=-1) would fall through to STAB-HOLD with the
                        // OLD baseline (e.g., 0 from episode start), and block the position
                        // even though it's correct.
                        jitterSyncBaseline = position
                        jitterSyncTimeMs = now
                        consecutiveBackwardJumps = 0
                        // v2.4.132/v2.4.141: Clear position lock on user seek completion
                        clearEpisodeSwitchLock()
                    } else {
                        // Position is far from target - ExoPlayer is still buffering
                        // HOLD at last displayed position (which was set to target in performSeek)
                        displayPosition = lastDisplayedPositionMs
                        // Log occasionally
                        if (consecutiveBackwardJumps % 5 == 0) {
                            writeJitterLog(" SEEK-LOCK: hold at $lastDisplayedPositionMs (ignoring pos=$position, target=$seekTargetPositionMs, delta=${deltaFromTarget}ms)")
                        }
                        consecutiveBackwardJumps++
                    }
                } else if (inStabilization) {
                    // [v2.4.41] STABILIZATION: During app switch-back, only accept positions
                    // close to the baseline (±30s). This prevents both forward and backward jitter.
                    val deltaFromBaseline = kotlin.math.abs(position - jitterSyncBaseline)
                    // v2.4.128: Removed STAB-ACCEPT for large deltas (>60s). The old logic
                    // accepted any large position jump during stabilization, which caused the
                    // old episode's position to leak through after episode changes.
                    // Now, positions far from baseline are always HELD during stabilization.
                    if (deltaFromBaseline <= 30000L) {
                        // Position is close to baseline - accept it
                        lastDisplayedPositionMs = position
                        displayPosition = position
                        consecutiveBackwardJumps = 0
                    } else {
                        // Position is far from baseline - HOLD
                        displayPosition = lastDisplayedPositionMs
                        if (consecutiveBackwardJumps == 0 || consecutiveBackwardJumps % 5 == 0) {
                            writeJitterLog(" STAB-HOLD: keep $lastDisplayedPositionMs (ignoring pos=$position, baseline=$jitterSyncBaseline, delta=${deltaFromBaseline}ms, stabRemaining=${jitterStabilizeMs - (now - jitterSyncTimeMs)}ms)")
                        }
                        consecutiveBackwardJumps++
                    }
                } else if (position < lastDisplayedPositionMs - 2000 && !isUserSeeking) {
                    // [v2.4.41] Post-stabilization backward jump handling
                    val backwardDelta = lastDisplayedPositionMs - position
                    val isPositionNearZero = position < 5000L && lastDisplayedPositionMs > 30000L

                    if (isPositionNearZero) {
                        displayPosition = lastDisplayedPositionMs
                        if (consecutiveBackwardJumps == 1 || consecutiveBackwardJumps % 10 == 0) {
                            writeJitterLog(" ZERO-BLOCK: keeping $lastDisplayedPositionMs (ignoring near-zero pos=$position, delta=${backwardDelta}ms)")
                        }
                        consecutiveBackwardJumps++
                    } else if (backwardDelta >= 300_000L && !recentPause) {
                        // Genuine large backward jump: episode switch or user seek to earlier position
                        writeJitterLog(" LEGIT-BACK: accepting $lastDisplayedPositionMs->$position (delta=${backwardDelta}ms)")
                        lastDisplayedPositionMs = position
                        displayPosition = position
                        jitterSyncTimeMs = now
                        jitterSyncBaseline = position
                        consecutiveBackwardJumps = 0
                    } else {
                        displayPosition = lastDisplayedPositionMs
                        if (consecutiveBackwardJumps == 1 || consecutiveBackwardJumps % 10 == 0) {
                            writeJitterLog(" HOLD: keeping $lastDisplayedPositionMs (ignoring backward to $position, delta=${backwardDelta}ms)")
                        }
                        consecutiveBackwardJumps++
                    }
                } else {
                    // [v2.4.41] Normal forward progress - accept
                    if (position > lastDisplayedPositionMs && consecutiveBackwardJumps > 0) {
                        writeJitterLog(" FORWARD after $consecutiveBackwardJumps holds: $lastDisplayedPositionMs->$position")
                    }
                    consecutiveBackwardJumps = 0
                    lastDisplayedPositionMs = position
                    displayPosition = position
                }

                val pos = displayPosition.toInt()
                val dur = duration.toInt()
                // Feature B: store current playback position
                currentPlaybackPositionMs = displayPosition
                currentPlaybackDurationMs = duration  // v2.4.70: Track for stale position detection
                if (isDragging) return@runOnUiThread
                if (dur > 0) {
                    binding.seekBar.max = dur
                    binding.seekBar.progress = pos
                    binding.tvCurrentTime.text = "${formatTime(pos)} / ${formatTime(dur)}"
                    binding.tvTotalTime.text = formatTime(dur)
                    // v2.4.47: Don't touch tvLiveIndicator during seeking (causes flicker)
                    if (!isUserSeeking) {
                        binding.tvLiveIndicator.text = "播放中"
                    }
                    // 同步字幕显示
                    binding.subtitleView.setCurrentPosition(position)
                } else if (playbackService?.isLive() == true) {
                    binding.tvCurrentTime.text = "直播 ${formatTime(pos)}"
                    binding.layoutCacheRow.visibility = View.GONE
                } else {
                    binding.tvCurrentTime.text = "播放: ${formatTime(pos)}"
                }
            }
        }

        override fun onBufferUpdate(percent: Int) {
            runOnUiThread {
                if (_binding == null) return@runOnUiThread
                if (hasError) return@runOnUiThread
                // v2.4.47: Don't update buffer UI during user seeking (causes flicker)
                if (isUserSeeking) return@runOnUiThread
                binding.tvAiProgress.text = "播放: ${percent}%"
                binding.tvAiProgress.visibility = if (percent >= 100) View.INVISIBLE else View.VISIBLE
                binding.progressBuffer.progress = percent
                // v3.2.61: 缓冲条加名称标注与实时百分比，整行统一显隐
                binding.tvBufferPercent.text = "${percent}%"
                binding.layoutBufferRow.visibility = if (percent >= 100) View.GONE else View.VISIBLE
            }
        }

        override fun onError(errorMessage: String) {
            runOnUiThread {
                if (_binding == null) return@runOnUiThread
                hasError = true
                binding.tvLiveIndicator.text = "播放失败"
                binding.tvAiProgress.text = errorMessage
                binding.tvAiProgress.visibility = View.VISIBLE
                if (!hasErrorToastShown) {
                    hasErrorToastShown = true
                    Toast.makeText(this@PlayerActivity, errorMessage, Toast.LENGTH_LONG).show()
                }
                android.util.Log.e("PlayerActivity", "Playback error: $errorMessage")
            }
        }

        override fun onEpisodeChanged(episode: Episode) {
            // 服务端自动切换节目时的回调（连续播放）
            // v3.1.117: 先保存旧节目的播放位置到历史记录
            val oldEpisode = currentEpisode
            if (oldEpisode != null && oldEpisode.id != episode.id) {
                val oldPos = playbackService?.getCurrentPosition() ?: 0L
                PlayHistoryUtils.updatePosition(this@PlayerActivity, oldEpisode.id ?: "", oldPos)
                writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] onEpisodeChanged: saved old episode position, id=${oldEpisode.id}, pos=$oldPos")
            }
            runOnUiThread {
                if (_binding == null) return@runOnUiThread
                android.util.Log.d("PlayerActivity", "onEpisodeChanged: ${episode.title}")
                writeJitterLog("onEpisodeChanged: ${episode.title} (id=${episode.id})")
                currentEpisode = episode
                // [v2.0.62] Reset UI position tracking for new episode
                lastDisplayedPositionMs = 0
                writeJitterLog(" onEpisodeChanged: reset lastDisplayedPositionMs=0 for new episode")
                // v2.4.128: Set jitterSyncBaseline to new episode's saved position.
                // This prevents old episode's position from being accepted during stabilization.
                val savedPos = getSavedPositionForEpisode(this@PlayerActivity, episode.id)
                jitterSyncBaseline = savedPos
                jitterSyncTimeMs = System.currentTimeMillis()
                consecutiveBackwardJumps = 0
                writeJitterLog(" onEpisodeChanged: set jitterSyncBaseline=$savedPos for ${episode.id}, starting stabilization")
                // v2.4.131: Immediately update UI to show saved position for the new episode.
                // Without this, the UI keeps showing the old episode's position until the next
                // onPositionChanged callback, which may take several seconds. This caused the
                // "切换节目，显示位置也在90分钟" bug.
                if (savedPos > 0) {
                    lastDisplayedPositionMs = savedPos
                    binding.tvCurrentTime.text = "${formatTime(savedPos.toInt())} / --:--"
                    binding.seekBar.progress = savedPos.toInt()
                    // v2.4.132: Set position lock to saved position. Only accept positions
                    // within ±5s of this value. Prevents old episode position from leaking.
                    setEpisodeSwitchLock(savedPos)
                    writeJitterLog(" onEpisodeChanged: set position lock to savedPos=$savedPos")
                } else {
                    binding.tvCurrentTime.text = "00:00 / --:--"
                    binding.seekBar.progress = 0
                    // v2.4.132: No saved position — lock to 0
                    setEpisodeSwitchLock(0L)
                    writeJitterLog(" onEpisodeChanged: set position lock to 0 (no saved position)")
                }
                // Issue 10 Fix 2: clear old subtitles so the new episode only shows its own
                clearSubtitles()
                val newIdx = episodeList.indexOfFirst { it.id == episode.id }
                if (newIdx >= 0) currentEpisodeIndex = newIdx
                // v3.2.67: 切换节目保留分段任务——刷新分段 UI 归属（脱离旧界面/恢复新界面）。
                syncSegmentUiForCurrentEpisode()
                saveLastEpisode()
                // v2.4.160: Load DB segments first; only generate simulated if DB has none.
                ensureSegmentsForCurrentEpisode()
                updateUI()
                setupPreCacheList()
                // v3.1.117: 记录新节目到播放历史
                PlayHistoryUtils.recordHistory(this@PlayerActivity, episode, if (savedPos > 0) savedPos else 0L)
            }
        }
    }

    private fun startCacheProgressUpdater() {
        cacheProgressHandler?.removeCallbacksAndMessages(null)
        cacheProgressHandler = Handler(Looper.getMainLooper())
        cacheProgressRunnable = Runnable {
            if (_binding == null) return@Runnable
            try {
                val svc = playbackService ?: return@Runnable
                val dur = svc.getDuration()
                if (dur <= 0) {
                    runOnUiThread {
                        if (_binding == null) return@runOnUiThread
                        binding.layoutCacheRow.visibility = View.GONE
                    }
                    cacheProgressHandler?.postDelayed(cacheProgressRunnable!!, 2000)
                    return@Runnable
                }
                val cachePct = svc.getDownloadProgress()

                runOnUiThread {
                    if (_binding == null) return@runOnUiThread
                    binding.seekBarCache.max = dur.toInt()
                    binding.seekBarCache.progress = ((dur * cachePct) / 100).toInt()
                    binding.tvCacheProgress.text = "${cachePct}%"
                    binding.layoutCacheRow.visibility = View.VISIBLE
                    // v3.2.60-fix: 已完全缓存时不存在网络缓冲，
                    // 强制隐藏缓冲细条（onBufferUpdate 停发会导致其卡在 <100% 常驻）
                    if (cachePct >= 100) {
                        binding.layoutBufferRow.visibility = View.GONE
                        binding.tvAiProgress.visibility = View.GONE
                    }
                }
            } catch (_: Exception) {}
            cacheProgressHandler?.postDelayed(cacheProgressRunnable!!, 2000)
        }
        cacheProgressRunnable?.let { cacheProgressHandler?.post(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        _binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // v3.0.5: 注册指纹服务结果广播
        try {
            LocalBroadcastManager.getInstance(this).registerReceiver(
                fingerprintResultReceiver,
                IntentFilter().apply {
                    addAction(AudioFingerprintService.ACTION_FINGERPRINT_ADDED)
                    addAction(AudioFingerprintService.ACTION_FINGERPRINT_ERROR)
                }
            )
        } catch (e: Exception) {
            android.util.Log.e("PlayerActivity", "register fingerprintResultReceiver failed: ${e.message}")
        }

        // 使用时间戳判断是否为真正的新鲜启动
        // 系统重建Activity时，intent会保留旧数据，但fresh_launch_ts仍然为旧值
        // 通过对比lastHandledTs来判断是否已经处理过这个启动
        freshLaunchTs = intent.getLongExtra("fresh_launch_ts", 0)
        isActivityRecreated = savedInstanceState != null
        // Issue 1 (partial) Fix 5: log WHY the Activity is being (re)created to help diagnose
        // system-killed recreation jitter. savedInstanceState != null => system killed & restored.
        writeJitterLog("onCreate: savedInstanceState=${savedInstanceState != null}, isActivityRecreated=$isActivityRecreated, reason=${if (savedInstanceState != null) "system_killed" else "fresh_launch"}")

        val lastHandled = getLastHandledTs(this)

        currentEpisode = intent.getSerializableExtra("episode") as? Episode
        if (currentEpisode == null) {
            val audioUrl = intent.getStringExtra("audio_url") ?: intent.getStringExtra("stream_url")
            if (audioUrl.isNullOrBlank()) {
                // Issue 1: Don't finish() - this happens when Activity is recreated from notification.
                // Wait for service to connect, then get episode from service.
                writeJitterLog("onCreate: no episode/audioUrl in intent (from_notification=${intent.getBooleanExtra("from_notification", false)}), will sync from service")
                currentEpisode = null
                // Don't return - continue with initialization, service will provide episode
                initViews()
                // Issue 1 Fix 3: 系统重建时不立即恢复缓存位置，等服务连接后获取实际位置。
                // v2.4.135: 即使 freshLaunchTs > 0 也不立即恢复全局缓存位置，避免 Activity 重建后
                // 显示旧 episode 的位置。每个 episode 的进度会由 onServiceConnected /
                // episodeChangedReceiver 根据 episode id 独立恢复。
                writeJitterLog("onCreate: skipping immediate cached position restore; will sync per-episode from service")
                setupListeners()
                restoreProcessingState()
                bindPlaybackService()
                LocalBroadcastManager.getInstance(this).registerReceiver(
                    episodeActionReceiver,
                    IntentFilter(RadioPlaybackService.BROADCAST_STATE_CHANGED)
                )
                LocalBroadcastManager.getInstance(this).registerReceiver(
                    episodeChangedReceiver,
                    IntentFilter(RadioPlaybackService.BROADCAST_EPISODE_CHANGED)
                )
                return
            }
            val isLive = intent.getBooleanExtra("is_live", false)
            if (isLive) {
                currentStation = RadioStation().apply {
                    id = intent.getStringExtra("station_id") ?: ""
                    name = intent.getStringExtra("station_name") ?: ""
                    streamUrl = audioUrl
                    this.isLive = true
                }
                currentEpisode = Episode().apply {
                    id = intent.getStringExtra("station_id") ?: ""
                    title = intent.getStringExtra("station_name") ?: ""
                    this.audioUrl = audioUrl
                    stationName = intent.getStringExtra("station_name") ?: ""
                    this.isLive = true
                }
            } else {
                currentEpisode = Episode().apply {
                    id = intent.getStringExtra("episode_id") ?: ""
                    title = intent.getStringExtra("title") ?: ""
                    this.audioUrl = audioUrl
                    stationName = intent.getStringExtra("station_name") ?: ""
                    duration = intent.getLongExtra("duration", 0)
                    this.isLive = false
                }
            }
        }

        @Suppress("UNCHECKED_CAST")
        voiceSegments = (intent.getSerializableExtra("voice_segments") as? ArrayList<VoiceSegment>) ?: emptyList()

        // [v2.1.6] Check for seek_position_ms from search
        val seekMsOnCreate = intent.getLongExtra("seek_position_ms", -1L)
        if (seekMsOnCreate > 0) {
            pendingSeekMs = seekMsOnCreate
            writeJitterLog("onCreate: pending seek to $seekMsOnCreate ms from search")
        }

        @Suppress("UNCHECKED_CAST")
        episodeList = (intent.getSerializableExtra("episode_list") as? ArrayList<Episode>) ?: ArrayList()
        saveEpisodeListToPrefs()
        currentEpisodeIndex = intent.getIntExtra("episode_index", -1)

        // 真正的新鲜启动：有有效的时间戳，且该时间戳尚未被处理过，
        // 且intent中有实际节目数据
        // 注意：不再依赖 intent.action != null，因为从通知栏/最近任务进入时action可能为null
        isFreshStart = freshLaunchTs > 0 && freshLaunchTs > lastHandled && currentEpisode != null
        if (isFreshStart) {
            markFreshLaunchHandled(this, freshLaunchTs)
        }

        android.util.Log.d("PlayerActivity", "onCreate: freshLaunchTs=$freshLaunchTs, lastHandled=$lastHandled, isFreshStart=$isFreshStart, isActivityRecreated=$isActivityRecreated")
        writeJitterLog("onCreate: freshLaunchTs=$freshLaunchTs, lastHandled=$lastHandled, isFreshStart=$isFreshStart, isActivityRecreated=$isActivityRecreated, action=${intent.action}, episode=${currentEpisode?.title}, hasIntentAction=${intent.action != null}, currentEpisodeNotNull=${currentEpisode != null}")

        // 缓存节目列表用于连续播放
        if (episodeList.isNotEmpty()) {
            val arr = org.json.JSONArray()
            for (ep in episodeList) {
                val obj = org.json.JSONObject()
                obj.put("id", ep.id); obj.put("title", ep.title)
                obj.put("audio_url", ep.audioUrl); obj.put("station_id", ep.stationId)
                obj.put("station_name", ep.stationName); obj.put("duration", ep.duration)
                obj.put("broadcast_at", ep.broadcastAt)
                // v3.1.47: 保存startTime/endTime，确保节目单重建时排序正确
                obj.put("start_time", ep.startTime)
                obj.put("end_time", ep.endTime)
                arr.put(obj)
            }
            getSharedPreferences("episode_list_cache", MODE_PRIVATE).edit()
                .putString("episodes", arr.toString()).apply()
        }

        if (currentEpisode?.audioUrl.isNullOrBlank()) {
            // Issue 1: Don't finish() - wait for service to provide episode
            writeJitterLog("onCreate: currentEpisode has no audioUrl, will sync from service")
            initViews()
            setupListeners()
            restoreProcessingState()
            bindPlaybackService()
            LocalBroadcastManager.getInstance(this).registerReceiver(
                episodeActionReceiver,
                IntentFilter(RadioPlaybackService.BROADCAST_STATE_CHANGED)
            )
            LocalBroadcastManager.getInstance(this).registerReceiver(
                episodeChangedReceiver,
                IntentFilter(RadioPlaybackService.BROADCAST_EPISODE_CHANGED)
            )
            return
        }

        initViews()
        setupListeners()
        // v3.1.16: 防止 SharedPreferences 类型异常导致 app 启动崩溃
        try { restoreProcessingState() } catch (e: Exception) {
            android.util.Log.e("PlayerActivity", "restoreProcessingState in onCreate failed: ${e.message}")
            subtitleProcessing = false
            segmentProcessing = false
            segmentTaskEpisodeId = null
            lastSegmentProgress = 0
        }
        bindPlaybackService()
        // v2.4.45: Register segment cancel receiver
        registerReceiver(segmentCancelReceiver, android.content.IntentFilter(SEGMENT_CANCEL_ACTION), Context.RECEIVER_NOT_EXPORTED)
        // 注册广播接收器处理连续播放等事件
        LocalBroadcastManager.getInstance(this).registerReceiver(
            episodeActionReceiver,
            IntentFilter(RadioPlaybackService.BROADCAST_STATE_CHANGED)
        )
        LocalBroadcastManager.getInstance(this).registerReceiver(
            episodeChangedReceiver,
            IntentFilter(RadioPlaybackService.BROADCAST_EPISODE_CHANGED)
        )
    }

    private fun initViews() {
        binding.tvStationName.text = currentEpisode?.title
        binding.tvNetworkUrl.text = "网络: ${currentEpisode?.audioUrl}"
        binding.tvNetworkUrl.visibility = View.VISIBLE

        val isLive = currentEpisode?.isLive ?: false
        if (!isLive) {
            val audioUrl = currentEpisode?.audioUrl ?: ""
            val cacheFileName = extractCacheFileName(audioUrl)
            binding.tvCacheUrl.text = "本地缓存: ${com.radio.app.RadioApplication.getEpisodesCacheDir(this).absolutePath}/$cacheFileName"
            binding.tvCacheUrl.visibility = View.VISIBLE
            binding.layoutCacheRow.visibility = View.VISIBLE
        } else {
            binding.tvCacheUrl.visibility = View.GONE
            binding.layoutCacheRow.visibility = View.GONE
        }
        binding.tvLiveIndicator.text = "准备播放..."
        binding.tvLiveIndicator.visibility = View.VISIBLE

        // [v2.3.1] Fix: Always pre-fill saved position to avoid "00:00 → real position" flicker
        // when returning to app. The previous logic only pre-filled for freshLaunchTs>0, leaving
        // system-recreated activities showing "00:00" for hundreds of milliseconds until
        // onServiceConnected corrected it, causing visible progress bar jump.
        // If saved position is stale, onServiceConnected will immediately correct it.
        var preFilled = false
        if (currentEpisode != null) {
            val episodeKey = currentEpisode!!.id ?: ""
            val savedPos = if (episodeKey.isNotBlank()) getSharedPreferences("playback_positions", MODE_PRIVATE).getLong(episodeKey, -1L) else -1L
            if (savedPos > 0) {
                binding.tvCurrentTime.text = "${formatTime(savedPos.toInt())} / --:--"
                binding.seekBar.progress = savedPos.toInt()
                binding.tvLiveIndicator.text = "连接中..."
                lastDisplayedPositionMs = savedPos
                preFilled = true
                android.util.Log.d("PlayerActivity", "initViews: [${com.radio.app.RadioApplication.appVersionTag()}] pre-filled saved position ${savedPos}ms to avoid flicker")
            }
        }
        if (!preFilled) {
            binding.tvCurrentTime.text = "00:00 / 00:00"
            if (currentEpisode != null) {
                binding.tvLiveIndicator.text = "连接中..."
            }
        }
        binding.tvTotalTime.text = "00:00"
        binding.tvCacheProgress.text = "0%"
        binding.progressBuffer.visibility = View.GONE
        binding.layoutBufferRow.visibility = View.GONE
        binding.tvAiProgress.visibility = View.GONE
        binding.progressAi.visibility = View.GONE
        binding.tvAiStatus.visibility = View.GONE

        segmentAdapter = VoiceSegmentAdapter()
        segmentAdapter?.setOnSegmentClickListener(object : VoiceSegmentAdapter.OnSegmentClickListener {
            override fun onSegmentClick(position: Int, segment: VoiceSegment) {
                // Feature C: click to seek
                // v2.4.41: Use seek lock to prevent jitter
                val targetPos = segment.start
                isUserSeeking = true
                seekTargetPositionMs = targetPos
                lastDisplayedPositionMs = targetPos
                consecutiveBackwardJumps = 0
                writeJitterLog(" onSegmentClick: seekTarget=$targetPos")
                playbackService?.seekTo(targetPos)
                window.decorView.removeCallbacks(resetSeekRunnable)
                window.decorView.postDelayed(resetSeekRunnable, 5000L)
            }
            override fun onSegmentLongClick(position: Int, segment: VoiceSegment) {
                // [功能1] 长按分段已迁移到 OnItemLongClickListener，弹出"标记为干货/水货"对话框。
            }
        })
        // [功能1] 长按分段手动标记干货/水货
        segmentAdapter?.setOnItemLongClickListener(object : VoiceSegmentAdapter.OnItemLongClickListener {
            override fun onItemLongClick(position: Int, segment: VoiceSegment) {
                showSegmentMarkDialog(position, segment)
            }
        })
        binding.recyclerSegments.layoutManager = LinearLayoutManager(this)
        binding.recyclerSegments.adapter = segmentAdapter
        updateSegmentsUI()

        // v2.4.160: Database is the authoritative source for segments. Load persisted segments
        // first; only fall back to intent/simulated segments when DB has none.
        ensureSegmentsForCurrentEpisode()

        // Feature A: subtitle RecyclerView setup
        subtitleAdapter = SubtitleEntryAdapter()
        // [功能2] 长按字幕提取为干货/水货关键词
        subtitleAdapter?.setOnItemLongClickListener { position, transcript ->
            showSubtitleKeywordDialog(transcript)
        }
        binding.recyclerSubtitles.layoutManager = LinearLayoutManager(this)
        binding.recyclerSubtitles.adapter = subtitleAdapter

        // [v2.4.9] Detect manual scroll on subtitle RecyclerView to pause auto-jump
        // Load pause duration from settings
        subtitleScrollPauseDurationMs = AppSettings.getInstance(this).subtitleScrollPauseSeconds * 1000L
        binding.recyclerSubtitles.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                super.onScrolled(recyclerView, dx, dy)
                // Only treat as user scroll if there's actual movement
                if (dx != 0 || dy != 0) {
                    lastUserScrollTimeMs = System.currentTimeMillis()
                    isSubtitleScrollPaused = true
                }
            }
        })

        updateEpisodeNavVisibility()
    }

    /**
     * v2.4.159: Central helper that decides whether the previous/next episode navigation bar
     * should be visible. Must be called whenever episodeList or currentEpisodeIndex changes,
     * because initViews() runs before the service has restored the persisted episode list.
     */
    private fun updateEpisodeNavVisibility() {
        if (_binding == null) return
        val isLiveNav = currentEpisode?.isLive ?: false
        if (!isLiveNav && episodeList.size > 1 && currentEpisodeIndex >= 0) {
            if (binding.layoutEpisodeNav.visibility != View.VISIBLE) {
                binding.layoutEpisodeNav.visibility = View.VISIBLE
                binding.btnPrevEpisode.setOnClickListener { playPrevEpisode() }
                binding.btnNextEpisode.setOnClickListener { playNextEpisode() }
            }
            binding.tvEpisodeNavHint.text = " ▼ ${currentEpisodeIndex + 1}/${episodeList.size} "
        } else {
            binding.layoutEpisodeNav.visibility = View.GONE
        }
    }

    /**
     * v2.4.159: Load real (non-simulated) voice segments for the current episode from DB.
     */
    private fun loadSegmentsFromDb(): List<VoiceSegment> {
        val episode = currentEpisode ?: return emptyList()
        val episodeId = episode.id ?: return emptyList()
        if (episodeId.isBlank()) return emptyList()
        return try {
            com.radio.app.database.RadioDatabaseHelper.getInstance(this).getVoiceSegments(episodeId)
        } catch (e: Exception) {
            android.util.Log.e("PlayerActivity", "loadSegmentsFromDb failed: ${e.message}")
            emptyList()
        }
    }

    /**
     * v2.4.159: Restore the segment engine/time status text from DB or SharedPreferences.
     * Called both from initViews() and restoreBackgroundResults() so model info is always shown.
     */
    private fun restoreSegmentModelInfo() {
        val episode = currentEpisode ?: return
        val episodeId = episode.id ?: return
        if (episodeId.isBlank()) return
        if (_binding == null) return
        val dbHelper = com.radio.app.database.RadioDatabaseHelper.getInstance(this)
        val dbAnalysisInfo = dbHelper.getSegmentAnalysisInfo(episodeId)
        val prefs = getSharedPreferences("segment_info", MODE_PRIVATE)
        val savedEngine = dbAnalysisInfo?.engineName ?: prefs.getString("seg_engine_${episodeId}", null)
        val savedTime = dbAnalysisInfo?.processingTimeMs ?: prefs.getLong("seg_time_${episodeId}", 0L)
        if (savedEngine != null) {
            val dryPercent = dbHelper.getDryPercentage(episodeId)
            val dryPercentText = String.format(java.util.Locale.US, "%.1f", dryPercent)
            // v3.1.18: 恢复持久化的指纹匹配统计
            val fpMatchCount = prefs.getInt("fp_match_${episodeId}", 0)
            val fpDryTotal = prefs.getInt("fp_dry_${episodeId}", 0)
            val fingerprintSuffix = if (fpMatchCount > 0 && fpDryTotal > 0) {
                val fpPct = "%.1f%%".format(fpMatchCount.toFloat() / fpDryTotal * 100)
                ", 指纹匹配 $fpMatchCount/原干货 $fpDryTotal ($fpPct)"
            } else ""
            // v3.1.xxx-fix: 如果分段时未保存版本号，显示"未保存"而非最新版本号
            val savedVersion = dbAnalysisInfo?.versionName?.takeIf { it.isNotBlank() } ?: "未保存"
            val savedEngineWithVersion = "$savedEngine v$savedVersion"
            val restoredText = "片段列表  分段引擎：$savedEngineWithVersion (耗时: ${com.radio.app.utils.AudioSegmentAnalyzer.formatDurationMs(savedTime)}, 干货 $dryPercentText%)$fingerprintSuffix"
            binding.tvAiStatus.text = restoredText
            segmentListDisplayText = restoredText
            binding.tvAiStatus.visibility = View.VISIBLE
        } else if (segmentListDisplayText.isNotEmpty()) {
            binding.tvAiStatus.text = segmentListDisplayText
            binding.tvAiStatus.visibility = View.VISIBLE
        }
    }

    /**
     * v2.4.160: Central helper to load segments for the current episode. DB real segments always
     * take precedence; only fall back to simulated/fixed segments when DB has none AND there are
     * no segments currently in memory. This prevents fixed segments from overwriting AI-generated
     * DB segments when the service reports an episode change.
     */
    private fun ensureSegmentsForCurrentEpisode() {
        if (_binding == null) return
        // v3.1.59: 防御性加载，防止DB异常导致闪退
        val dbSegments = try {
            loadSegmentsFromDb()
        } catch (e: Exception) {
            android.util.Log.e("PlayerActivity", "ensureSegmentsForCurrentEpisode: loadSegmentsFromDb failed: ${e.message}")
            writeJitterLog(" ensureSegmentsForCurrentEpisode: DB异常 ${e.message}")
            emptyList()
        }
        if (dbSegments.isNotEmpty()) {
            // v3.1.59: 如果DB中已有真实分段，清除可能残留的segmentProcessing状态
            // v3.2.67: 只清理"无主或属于当前节目"的残留状态；属于其他节目的后台任务保留继续运行。
            if (segmentProcessing && (segmentTaskEpisodeId == null || segmentTaskEpisodeId == currentEpisode?.id)) {
                segmentProcessing = false
                segmentTaskEpisodeId = null
                lastSegmentProgress = 0
                saveProcessingState()
                if (_binding != null) {
                    binding.progressAi.visibility = View.GONE
                    binding.btnAiSegment.isEnabled = true
                }
                writeJitterLog(" ensureSegmentsForCurrentEpisode: 清除残留的分段处理状态")
            }
            // v3.1.146-fix: 确保episode_info表中记录分段数，供节目列表显示
            val episodeId = currentEpisode?.id
            if (!episodeId.isNullOrBlank()) {
                try {
                    com.radio.app.database.RadioDatabaseHelper.getInstance(this)
                        .updateEpisodeSegmentCount(episodeId, dbSegments.size)
                } catch (_: Exception) {}
            }
            // Update if currently empty/simulated or count changed (avoids flickering when identical).
            val shouldUpdate = voiceSegments.isEmpty() ||
                    voiceSegments.all { it.isSimulated } ||
                    voiceSegments.size != dbSegments.size
            if (shouldUpdate) {
                voiceSegments = dbSegments
                updateSegmentsUI()
                restoreSegmentModelInfo()
            }
        } else if (voiceSegments.isEmpty()) {
            // v3.1.168-fix: 先检查service的currentEpisode是否有预加载的真实分段
            // 根因：playEpisodeAtIndex等路径已提前从DB加载voiceSegments并附加到episode对象，
            // 但voiceSegments(PlayerActivity字段)仍为空，导致直接回退到模拟分段
            val svcEpisode = playbackService?.getCurrentEpisode()
            val svcSegments = svcEpisode?.voiceSegments
            if (svcSegments != null && svcSegments.isNotEmpty() && svcSegments.any { !it.isSimulated }) {
                writeJitterLog(" ensureSegmentsForCurrentEpisode: 使用service预加载的${svcSegments.size}个真实分段")
                writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] ensureSegmentsForCurrentEpisode: 使用service预加载的${svcSegments.size}个真实分段")
                voiceSegments = svcSegments
                updateSegmentsUI()
                restoreSegmentModelInfo()
            } else {
                // v3.2.79: 指纹审核可能耗时数分钟（固定分段×全量指纹库比对+伸缩匹配），
                // 此前在主线程同步执行导致界面完全无响应（播放不受影响因在服务线程），
                // 且该节目DB无真实分段时每次进入都复现。修复：
                //   ① 主线程先放快速固定分段占位（毫秒级），列表立刻可见；
                //   ② 完整内容分段+指纹审核移到后台线程，完成后回填（同节目门控）。
                val mainDur = try { playbackService?.getDuration()?.toInt() ?: 0 } catch (_: Exception) { 0 }
                val placeholder = try { buildFixedPlaceholderSegments(mainDur) } catch (_: Throwable) { emptyList() }
                if (placeholder.isNotEmpty()) {
                    voiceSegments = placeholder
                    updateSegmentsUI()
                }
                val bgEpisodeId = currentEpisode?.id
                if (playbackService?.isDelayPlayActive() == true) {
                    // v3.2.93: 延播 5 分钟期间只跳过自动分段（含指纹审核）；手动「AI 分段」不受影响
                    writeJitterLog(" ensureSegmentsForCurrentEpisode: SKIP background segments (delay-play active, episode=$bgEpisodeId)")
                } else if (!bgEpisodeId.isNullOrBlank() && !segBgGenEpisodeIds.contains(bgEpisodeId)) {
                    segBgGenEpisodeIds.add(bgEpisodeId)
                    writeJitterLog(" ensureSegmentsForCurrentEpisode: 指纹审核移至后台线程 (episode=$bgEpisodeId, dur=$mainDur)")
                    Thread {
                        val full = try {
                            generateSimulatedSegments(mainDur)
                        } catch (e: Throwable) {
                            writeJitterLog(" ensureSegmentsForCurrentEpisode: 后台分段生成失败: ${e.javaClass.name}: ${e.message}")
                            emptyList<VoiceSegment>()
                        }
                        segBgGenEpisodeIds.remove(bgEpisodeId)
                        runOnUiThread {
                            if (_binding == null || bgEpisodeId != currentEpisode?.id) return@runOnUiThread
                            if (full.isNotEmpty()) {
                                voiceSegments = full
                                updateSegmentsUI()
                                writeJitterLog(" ensureSegmentsForCurrentEpisode: 后台分段完成回填 ${full.size}段")
                            }
                        }
                    }.start()
                }
            }
        }
    }

    private fun extractCacheFileName(url: String): String {
        return try {
            val path = java.net.URL(url).path
            val name = path.substringAfterLast("/")
            if (name.isBlank()) "unknown.mp4" else name
        } catch (e: Exception) {
            val name = url.substringAfterLast("/")
            if (name.isBlank()) "unknown.mp4" else name
        }
    }

    // [功能1] 长按分段弹出对话框，手动标记该分段为干货/水货，或添加为水分指纹。
    // 标记后更新 VoiceSegment.hasVoice 字段并通知 adapter 刷新。
    private fun showSegmentMarkDialog(position: Int, segment: VoiceSegment) {
        // v3.2.77: 指纹去重key改为长按菜单项——有命中key时追加"复制指纹去重key"，
        // 点击复制完整key到剪贴板（列表行显示已退役）。
        // v3.2.111: 追加三个小节目边界标注项（开头/结尾/完整小节目），不改动原有菜单行为。
        // v3.2.115: 追加"删除小节目标记"，用于撤销误点的小节目边界标注（只软删标注记录）。
        val hasHitKey = !segment.hitKey.isNullOrBlank()
        val options = if (hasHitKey) {
            arrayOf(
                "标记为干货", "标记为水货", "添加为水分指纹", "复制指纹去重key",
                "标记为小节目开头", "标记为小节目结尾", "标记为完整小节目",
                "删除小节目标记"
            )
        } else {
            arrayOf(
                "标记为干货", "标记为水货", "添加为水分指纹",
                "标记为小节目开头", "标记为小节目结尾", "标记为完整小节目",
                "删除小节目标记"
            )
        }
        // v3.2.73: 判水原因并入标题——setMessage 与 setItems 共存时菜单列表不显示
        // （v3.2.70 引入），现回归标题+菜单的原组合，判水原因仍随对话框展示。
        val markTitle = "手动标记分段 · ${segment.label ?: "无"}·${segment.judgementReason() ?: "无（干货段）"}"
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(markTitle)
            .setItems(options) { dialog, which ->
                when (val choice = options[which]) {
                    "标记为干货", "标记为水货" -> {
                        val isDry = (choice == "标记为干货")
                        // 更新该分段的 hasVoice 字段（干货=true，水货=false）
                        segment.isManuallyMarked = true
                        segment.hasVoice = isDry
                        segment.label = if (isDry) "手动标记:干货" else "手动标记:水分"
                        // 同步到播放服务并持久化到数据库
                        playbackService?.markSegment(position, isDry)
                        // 通知 adapter 刷新该项
                        segmentAdapter?.notifyItemChanged(position)
                        Toast.makeText(
                            this,
                            if (isDry) "已标记为干货" else "已标记为水货",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    "添加为水分指纹" -> {
                        // v3.0.4: 添加为水分指纹，先检查通知权限
                        val episodeId = currentEpisode?.id
                        if (episodeId.isNullOrBlank()) {
                            Toast.makeText(this, "无法获取节目ID", Toast.LENGTH_SHORT).show()
                        } else {
                            checkNotificationPermissionAndStartFingerprint(
                                episodeId,
                                segment.start,
                                segment.end,
                                currentEpisode?.title
                            )
                        }
                    }
                    "复制指纹去重key" -> {
                        // v3.2.77: 复制指纹去重key到剪贴板，可到指纹管理搜索定位试听
                        val key = segment.hitKey ?: ""
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("指纹去重key", key))
                        val simPart = if (segment.hitSim > 0) " 相似度${segment.hitSim}%" else ""
                        Toast.makeText(this, "去重key已复制${simPart}，可到指纹管理搜索试听", Toast.LENGTH_SHORT).show()
                    }
                    "标记为小节目开头" -> openMiniProgramEditor(segment, "start")
                    "标记为小节目结尾" -> openMiniProgramEditor(segment, "end")
                    "标记为完整小节目" -> openMiniProgramEditor(segment, "both")
                    "删除小节目标记" -> confirmDeleteProgramBoundaryAnnotations(segment)
                }
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * v3.2.126: 打开小节目界面（不再直接写标注）。
     * 默认起止取当前分段起止，类型由长按项带入（start/end/both），名称自动生成后可改；
     * 写入 mini_programs 正式表，保存后刷新片段列表状态。
     */
    private fun openMiniProgramEditor(segment: VoiceSegment, anchor: String) {
        val episode = currentEpisode
        if (episode?.id.isNullOrBlank()) {
            Toast.makeText(this, "无法获取节目ID，未打开小节目界面", Toast.LENGTH_SHORT).show()
            return
        }
        val ep = episode!!
        val start = segment.start
        val end = segment.end
        val programKey = buildProgramAnnotationKey(ep)
        val slot = programKey.substringAfter("@", "")
        val episodeDate = ep.broadcastAt.substringBefore("T").take(10).takeIf { it.isNotBlank() }
        val fingerprintId = try {
            RadioDatabaseHelper.getInstance(this).findFingerprintIdByDedupKey(segment.hitKey)
        } catch (e: Exception) {
            0L
        }
        val base = ep.programName?.takeIf { it.isNotBlank() } ?: ep.title
        val draft = com.radio.app.database.MiniProgram(
            episodeId = ep.id,
            programKey = programKey,
            stationId = ep.stationId,
            startMs = start,
            endMs = end,
            anchor = anchor,
            name = com.radio.app.utils.MiniProgramFormat.autoName(base, anchor, start, end),
            source = "manual",
            fingerprintId = fingerprintId,
            episodeDate = episodeDate,
            slot = slot
        )
        com.radio.app.utils.MiniProgramLog.log(
            this, "open", ep.id, draft.name,
            "start=${start}ms end=${end}ms anchor=$anchor", "ui", "打开小节目界面"
        )
        com.radio.app.utils.MiniProgramEditor.show(this, draft) { ok, program ->
            if (!ok) return@show
            segmentAdapter?.notifyDataSetChanged()
            val ns = program.startMs
            val ne = program.endMs ?: program.startMs
            com.radio.app.utils.MiniProgramLog.log(
                this, "save", ep.id, program.name,
                "start=$ns end=${program.endMs} anchor=$anchor", "ui",
                "写入小节目库 programKey=$programKey"
            )
            // ③ 用户起止与分段不一致 → 按手动时间切分
            val needCut = anchor != "start" && (ns != start || ne != end)
            if (needCut) {
                val cuts = playbackService?.applyUserMiniProgramCut(start, end, ns, ne) ?: emptyList()
                if (cuts.isNotEmpty()) {
                    val ranges = cuts.joinToString(" / ") { "${it[0]}-${it[1]}" }
                    com.radio.app.utils.MiniProgramLog.log(
                        this, "split", ep.id, program.name,
                        "old=${start}-${end} user=$ns-$ne", "ui",
                        "原段=${start}-${end} 用户=$ns-$ne 切 ${cuts.size} 段: $ranges"
                    )
                    com.radio.app.utils.ProgramBoundaryDetector.log(
                        this,
                        "手工切分(小节目): episode=${ep.id} 原段=${start}-${end}ms 用户起止=$ns-$ne 新段数=${cuts.size} 区间=$ranges"
                    )
                    if (anchor == "both") {
                        com.radio.app.utils.MiniProgramLog.log(
                            this, "extract", ep.id, program.name, "$ns-$ne", "ui", "已提取为独立分段"
                        )
                    }
                    updateSegmentsUI()
                }
            }
            // ⑥ 完整小节目 → 金指纹（v3.2.128: 写完即时做一次重复检查）
            if (anchor == "both") {
                Thread {
                    val gold = com.radio.app.utils.MiniProgramGold.add(this, ep.id, ns, ne)
                    val dedup = try {
                        com.radio.app.utils.MiniProgramDedup.run(this, "save")
                    } catch (e: Throwable) {
                        null
                    }
                    runOnUiThread {
                        com.radio.app.utils.MiniProgramLog.log(
                            this, "gold", ep.id, program.name, "$ns-$ne", "ui",
                            if (gold != null) "指纹id=${gold.first} 写入后指纹库条数=${gold.second} 金标准=1"
                            else "skipped=no_pcm 未写入金指纹"
                        )
                        if (dedup != null && (dedup.instanceDuplicates > 0 || dedup.fingerprintsMerged > 0)) {
                            Toast.makeText(
                                this,
                                "重复检查：软删同次重录 ${dedup.instanceDuplicates} 条，合并金指纹 ${dedup.fingerprintsMerged} 条",
                                Toast.LENGTH_LONG
                            ).show()
                            updateSegmentsUI()
                        }
                    }
                }.start()
            } else {
                Thread { tryPairEndpointsAndExtract(ep.id, program) }.start()
            }
        }
    }

    /**
     * v3.2.127: 开头与结尾分别标完后自动配对，提取为独立分段（边界与用户毫秒一致）并写金指纹。
     */
    private fun tryPairEndpointsAndExtract(episodeId: String, p: com.radio.app.database.MiniProgram) {
        try {
            val db = RadioDatabaseHelper.getInstance(this)
            val all = db.getMiniPrograms(episodeId)
            val other = if (p.anchor == "start") {
                all.firstOrNull { it.anchor == "end" && it.id != p.id && (it.endMs ?: 0) > p.startMs }
            } else {
                all.firstOrNull { it.anchor == "start" && it.id != p.id && it.startMs < (p.endMs ?: 0) }
            } ?: return
            val sRec = if (p.anchor == "start") p else other
            val eRec = if (p.anchor == "end") p else other
            val ns = sRec.startMs
            val ne = eRec.endMs ?: return
            if (ne <= ns) return
            val segs = currentEpisode?.voiceSegments ?: return
            val host = segs.firstOrNull { ns >= it.start && ns < it.end } ?: return
            val cuts = playbackService?.applyUserMiniProgramCut(host.start, host.end, ns, ne) ?: return
            if (cuts.isEmpty()) return
            com.radio.app.utils.MiniProgramLog.log(
                this, "extract", episodeId, sRec.name, "$ns-$ne", "ui",
                "两端已标齐 独立分段 切 ${cuts.size} 段: ${cuts.joinToString(" / ") { "${it[0]}-${it[1]}" }}"
            )
            com.radio.app.utils.ProgramBoundaryDetector.log(
                this, "手工切分(小节目-两端配对): episode=$episodeId 原段=${host.start}-${host.end}ms 独立段=$ns-$ne 新段数=${cuts.size}"
            )
            val gold = com.radio.app.utils.MiniProgramGold.add(this, episodeId, ns, ne)
            com.radio.app.utils.MiniProgramLog.log(
                this, "gold", episodeId, sRec.name, "$ns-$ne", "ui",
                if (gold != null) "指纹id=${gold.first} 写入后指纹库条数=${gold.second} 金标准=1"
                else "skipped=no_pcm 未写入金指纹"
            )
            // v3.2.128: 完整小节目写入后即时做一次重复检查（全部记录两两比指纹，后台线程）
            val dedup = try {
                com.radio.app.utils.MiniProgramDedup.run(this, "save")
            } catch (e: Throwable) {
                null
            }
            runOnUiThread {
                updateSegmentsUI()
                segmentAdapter?.notifyDataSetChanged()
                if (dedup != null && (dedup.instanceDuplicates > 0 || dedup.fingerprintsMerged > 0)) {
                    Toast.makeText(
                        this,
                        "重复检查：软删同次重录 ${dedup.instanceDuplicates} 条，合并金指纹 ${dedup.fingerprintsMerged} 条",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        } catch (e: Throwable) {
            com.radio.app.utils.MiniProgramLog.log(this, "extract", episodeId, p.name, "${p.startMs}", "ui", "提取失败: ${e.message}")
        }
    }

    /**
     * v3.2.111: 记录一次小节目边界标注（片段列表长按菜单）。
     * 片段列表当前不支持拖动手柄，边界直接取片段起点/终点（拖动能力接入后此处替换为拖动后的精确毫秒）。
     * 标注时即时算一遍声学特征写入 feat_json，并在界面给一句反馈；同时按统一前缀写日志。
     */
    private fun addProgramBoundaryAnnotation(segment: VoiceSegment, anchor: String, src: String) {
        val episode = currentEpisode
        val episodeId = episode?.id
        if (episodeId.isNullOrBlank()) {
            Toast.makeText(this, "无法获取节目ID，未记录标注", Toast.LENGTH_SHORT).show()
            return
        }
        val startPt = segment.start
        val endPt = segment.end
        // v3.2.117: Episode.duration 单位是秒（API 为 (endTime−beginTime)/1000，见 EpisodeApiService
        // 的 generateSimpleSegments(duration * 1000) 与下方播放列表 duration/60 转分钟），
        // measureHead 需要毫秒。旧代码直接把秒当毫秒传，日志出现 "player=7200ms"（少三个 0）。
        val playerDurationMs = (episode?.duration ?: 0L) * 1000L
        val head = ProgramBoundaryDetector.measureHead(
            this,
            java.io.File(com.radio.app.RadioApplication.getPcmCacheDir(this), "${episodeId}_full.pcm"),
            playerDurationMs,
            java.io.File(com.radio.app.RadioApplication.getPcmCacheDir(this), "${episodeId}_full.info"),
            com.radio.app.utils.AudioSegmentAnalyzer.getCachedAudioFile(this, episodeId, episode?.audioUrl)
        )
        Toast.makeText(this, "正在计算边界特征…", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val pcmFile = java.io.File(com.radio.app.RadioApplication.getPcmCacheDir(this), "${episodeId}_full.pcm")
                val db = RadioDatabaseHelper.getInstance(this)
                val fingerprintId = db.findFingerprintIdByDedupKey(segment.hitKey)
                val programKey = buildProgramAnnotationKey(episode)
                // v3.2.116: 节目播出日期取自 episode_info.date（该节目自己的播出日期），
                // 不用标注动作时间 created_at 代替；查不到则记未知（写 NULL），避免与"当天"混淆。
                val episodeDate = db.getEpisodeBroadcastDate(episodeId)
                    ?: episode?.broadcastAt?.substringBefore("T")?.take(10)?.takeIf { it.isNotBlank() }
                // 即时特征：起点端 + 完整小节目时再算终点端
                val startFeat = ProgramBoundaryDetector.pointFeatures(pcmFile, startPt, head)
                val endFeat = if (anchor == "both") ProgramBoundaryDetector.pointFeatures(pcmFile, endPt, head) else emptyMap()
                val feat = linkedMapOf<String, String>()
                for ((k, v) in startFeat) feat["start_$k"] = v
                for ((k, v) in endFeat) feat["end_$k"] = v
                val hasSeam = startFeat["hasSeam"] == "true" || endFeat["hasSeam"] == "true"
                val conf = when {
                    !hasSeam -> "低"
                    anchor == "both" && startFeat["hasSeam"] == "true" && endFeat["hasSeam"] == "true" -> "高"
                    else -> "中"
                }
                val featJson = ProgramBoundaryDetector.toJson(feat)
                val annotation = com.radio.app.database.SegmentAnnotation(
                    episodeId = episodeId,
                    fingerprintId = fingerprintId,
                    programKey = programKey,
                    startMs = startPt,
                    endMs = if (anchor == "start") null else endPt,
                    anchor = anchor,
                    src = src,
                    featJson = featJson,
                    conf = conf,
                    createdAt = System.currentTimeMillis(),
                    episodeDate = episodeDate,
                    deleted = false
                )
                val newId = db.insertSegmentAnnotation(annotation)
                ProgramBoundaryDetector.log(
                    this,
                    "标注写入: id=$newId episode=$episodeId 播出日期=${episodeDate ?: "未知"} src=$src anchor=$anchor 起点=${startPt}ms " +
                        "终点=${if (anchor == "start") "无(单点)" else "${endPt}ms"} fingerprintId=$fingerprintId " +
                        "programKey=$programKey conf=$conf 特征=$featJson for episode=$episodeId"
                )
                runOnUiThread {
                    val tip = if (!hasSeam) {
                        "该点无明显接缝，已记录，暂不参与后续学习"
                    } else {
                        "边界特征已记录（置信度$conf，${if (anchor == "both") "首尾同源" else "单点"}）"
                    }
                    Toast.makeText(this, if (newId > 0) tip else "标注写入失败", Toast.LENGTH_LONG).show()
                }
            } catch (e: Throwable) {
                ProgramBoundaryDetector.log(this, "标注写入异常: ${e.javaClass.simpleName}: ${e.message} src=$src anchor=$anchor for episode=$episodeId")
                runOnUiThread {
                    Toast.makeText(this, "标注失败：${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    /**
     * v3.2.115: 删除该片段对应的小节目边界标注（撤销误点的"标记为小节目开头/结尾/完整小节目"）。
     * 只软删 segment_annotations 记录（沿用 softDeleteSegmentAnnotation），不动分段结果、不动指纹、不影响播放。
     */
    private fun confirmDeleteProgramBoundaryAnnotations(segment: VoiceSegment) {
        val episodeId = currentEpisode?.id
        if (episodeId.isNullOrBlank()) {
            Toast.makeText(this, "无法获取节目ID，未删除标注", Toast.LENGTH_SHORT).show()
            return
        }
        val range = "${formatTime(segment.start.toInt())} - ${formatTime(segment.end.toInt())}"
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("删除小节目标记")
            .setMessage("将删除片段 $range 的小节目开头/结尾/完整小节目标记。\n只删除标注记录，不影响分段结果与播放。")
            .setPositiveButton("删除") { _, _ ->
                deleteProgramBoundaryAnnotations(episodeId, segment)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** v3.2.115: 后台执行软删除（按片段起点+终点匹配该片段的标注记录），完成后 Toast 说明结果 */
    private fun deleteProgramBoundaryAnnotations(episodeId: String, segment: VoiceSegment) {
        Thread {
            try {
                val db = RadioDatabaseHelper.getInstance(this)
                val targets = db.getSegmentAnnotations(episodeId).filter {
                    it.startMs == segment.start && (it.endMs == null || it.endMs == segment.end)
                }
                var deletedCount = 0
                for (annotation in targets) {
                    if (db.softDeleteSegmentAnnotation(annotation.id)) deletedCount++
                }
                // v3.2.126: 同步软删正式表记录，删除后片段徽标/入口状态立即刷新
                val miniDeleted = db.softDeleteMiniProgramsBySegment(episodeId, segment.start, segment.end)
                ProgramBoundaryDetector.log(
                    this,
                    "标注删除: episode=$episodeId 片段=${segment.start}-${segment.end}ms 命中=${targets.size} " +
                        "已删=$deletedCount ids=${targets.joinToString(",") { it.id.toString() }}"
                )
                runOnUiThread {
                    segmentAdapter?.notifyDataSetChanged()
                    if (_binding == null) return@runOnUiThread
                    when {
                        targets.isEmpty() && miniDeleted == 0 -> Toast.makeText(this, "该片段没有小节目标记", Toast.LENGTH_SHORT).show()
                        deletedCount == targets.size && miniDeleted > 0 -> Toast.makeText(this, "已删除该片段的 $deletedCount 条小节目标记（含小节目 $miniDeleted 条）", Toast.LENGTH_LONG).show()
                        deletedCount > 0 -> Toast.makeText(this, "已删除 $deletedCount/${targets.size} 条小节目标记，小节目 $miniDeleted 条", Toast.LENGTH_LONG).show()
                        miniDeleted > 0 -> Toast.makeText(this, "已删除该片段的小节目 $miniDeleted 条", Toast.LENGTH_LONG).show()
                        else -> Toast.makeText(this, "小节目标记删除失败", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Throwable) {
                ProgramBoundaryDetector.log(this, "标注删除异常: ${e.javaClass.simpleName}: ${e.message} for episode=$episodeId")
                runOnUiThread {
                    if (_binding == null) return@runOnUiThread
                    Toast.makeText(this, "删除失败：${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    /** v3.2.111: 标注用的"栏目+档位"键（栏目取 programName/title，档位取节目起始整点） */
    private fun buildProgramAnnotationKey(episode: Episode?): String {
        if (episode == null) return ""
        val column = episode.programName?.takeIf { it.isNotBlank() } ?: episode.title
        val slot = try {
            val base = if (episode.startTime > 0) episode.startTime else episode.broadcastAt.toLongOrNull() ?: 0L
            if (base <= 0L) "" else {
                val cal = java.util.Calendar.getInstance().apply { timeInMillis = base }
                String.format("%02d:00", cal.get(java.util.Calendar.HOUR_OF_DAY))
            }
        } catch (_: Exception) {
            ""
        }
        return if (slot.isEmpty()) column else "$column@$slot"
    }

    // v3.0.4: 检查通知权限后启动水分指纹服务
    private fun checkNotificationPermissionAndStartFingerprint(
        episodeId: String,
        startMs: Long,
        endMs: Long,
        title: String?
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            when {
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                        PackageManager.PERMISSION_GRANTED -> {
                    startAddFingerprintInternal(FingerprintParams(episodeId, startMs, endMs, title))
                }
                ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.POST_NOTIFICATIONS) -> {
                    androidx.appcompat.app.AlertDialog.Builder(this)
                        .setTitle("需要通知权限")
                        .setMessage("生成水分指纹时需要通过通知栏展示进度，请授予通知权限。")
                        .setPositiveButton("去授权") { _, _ ->
                            pendingFingerprintParams = FingerprintParams(episodeId, startMs, endMs, title)
                            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }
                else -> {
                    pendingFingerprintParams = FingerprintParams(episodeId, startMs, endMs, title)
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
        } else {
            startAddFingerprintInternal(FingerprintParams(episodeId, startMs, endMs, title))
        }
    }

    private fun startAddFingerprintInternal(params: FingerprintParams) {
        com.radio.app.services.AudioFingerprintService.startAddFingerprint(
            this,
            episodeId = params.episodeId,
            startMs = params.startMs,
            endMs = params.endMs,
            episodeTitle = params.title
        )
        Toast.makeText(this, "已开始生成水分指纹，请查看通知栏进度", Toast.LENGTH_SHORT).show()
    }

    // [功能2] 长按字幕弹出对话框，将字幕文本提取为干货/水货关键词。
    // 关键词保存到 SharedPreferences "keyword_prefs"（键名 dry_keywords / water_keywords，逗号分隔）。
    // v2.4.61: 长按弹出菜单时自动复制字幕内容到剪贴板。
    private fun showSubtitleKeywordDialog(transcript: Transcript) {
        val text = transcript.text?.trim()
        if (text.isNullOrEmpty()) {
            Toast.makeText(this, "字幕内容为空", Toast.LENGTH_SHORT).show()
            return
        }
        // v2.4.61: 复制字幕内容到剪贴板
        try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("字幕内容", text)
            clipboard.setPrimaryClip(clip)
            Toast.makeText(this, "已复制字幕内容到剪贴板", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            android.util.Log.e("PlayerActivity", "Failed to copy to clipboard", e)
        }
        val options = arrayOf("提取为干货关键词", "提取为水货关键词", "添加水货分段组合")
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("提取关键词")
            .setItems(options) { dialog, which ->
                // [就AI听] 第三个选项：添加水货分段开头/结尾组合
                if (which == 2) {
                    dialog.dismiss()
                    showAddWaterCombinationDialog()
                    return@setItems
                }
                // v2.4.60: Use AppSettings methods instead of direct SharedPreferences
                // to ensure in-memory cache is updated immediately.
                val settings = com.radio.app.models.AppSettings.getInstance(this)
                if (which == 0) {
                    // 添加到干货关键词
                    val dryList = settings.getDryKeywords().toMutableList()
                    if (!dryList.contains(text)) {
                        dryList.add(text)
                        settings.setDryKeywords(this, dryList)
                    }
                    Toast.makeText(this, "已添加到干货关键词列表", Toast.LENGTH_SHORT).show()
                } else {
                    // 添加到水货关键词
                    val waterList = settings.getWaterKeywords().toMutableList()
                    if (!waterList.contains(text)) {
                        waterList.add(text)
                        settings.setWaterKeywords(this, waterList)
                    }
                    Toast.makeText(this, "已添加到水货关键词列表", Toast.LENGTH_SHORT).show()
                }
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** [就AI听] 弹出两个输入框（开头/结尾），将组合保存到 AppSettings 的水货分段组合列表 */
    private fun showAddWaterCombinationDialog() {
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(60, 40, 60, 20)
        }
        val etStart = android.widget.EditText(this).apply {
            hint = "开头文字"
            setSingleLine(true)
        }
        val etEnd = android.widget.EditText(this).apply {
            hint = "结尾文字"
            setSingleLine(true)
        }
        container.addView(etStart)
        container.addView(etEnd)
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("添加水货分段组合")
            .setMessage("分段的字幕文本以『开头』开始且以『结尾』结束时，判定为水货")
            .setView(container)
            .setPositiveButton("添加") { _, _ ->
                val start = etStart.text.toString().trim()
                val end = etEnd.text.toString().trim()
                if (start.isEmpty() || end.isEmpty()) {
                    Toast.makeText(this, "开头和结尾都不能为空", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                try {
                    val settings = AppSettings.getInstance(this)
                    val list = settings.getWaterCombinations().toMutableList()
                    val combo = start to end
                    if (!list.contains(combo)) {
                        list.add(combo)
                        settings.setWaterCombinations(this, list)
                    }
                    Toast.makeText(this, "已添加水货分段组合：$start ... $end", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    e.printStackTrace()
                    Toast.makeText(this, "保存失败", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun saveEpisodeListToPrefs() {
        try {
            val gson = com.google.gson.Gson()
            val json = gson.toJson(episodeList)
            getSharedPreferences("episode_list", MODE_PRIVATE).edit().putString("list", json).apply()

            // Also save to persistent all-episodes store for cross-day dislike filtering
            saveEpisodesToPersistentStore(episodeList)
        } catch (e: Exception) {
            android.util.Log.e("PlayerActivity", "Failed to save episode list", e)
        }
    }

    // Issue 1: restore the cached episode list (written in onCreate) so that an Activity
    // recreated from the notification (which carries no episode data) can still rebuild its
    // episode list and locate the currently-playing episode returned by the service.
    private fun loadEpisodeListFromPrefs(): ArrayList<Episode> {
        val json = getSharedPreferences("episode_list_cache", MODE_PRIVATE).getString("episodes", "") ?: ""
        if (json.isBlank()) return ArrayList()
        return try {
            val arr = org.json.JSONArray(json)
            ArrayList<Episode>().apply {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    add(Episode().apply {
                        id = obj.getString("id")
                        title = obj.getString("title")
                        audioUrl = obj.getString("audio_url")
                        stationId = obj.optString("station_id", "")
                        stationName = obj.optString("station_name", "")
                        duration = obj.optLong("duration", 0)
                        broadcastAt = obj.optString("broadcast_at", "")
                        // v3.1.47: 恢复startTime/endTime，确保节目单重建时排序正确
                        startTime = obj.optLong("start_time", 0)
                        endTime = obj.optLong("end_time", 0)
                    })
                }
            }
        } catch (_: Exception) { ArrayList() }
    }

    private fun saveEpisodesToPersistentStore(episodes: List<Episode>) {
        try {
            val prefs = getSharedPreferences("all_episodes", MODE_PRIVATE)
            val editor = prefs.edit()
            for (ep in episodes) {
                if (ep.audioUrl.isNullOrBlank()) continue
                val key = ep.audioUrl  // Use audio URL as unique key
                val json = com.google.gson.Gson().toJson(ep)
                editor.putString(key, json)
            }
            editor.apply()
        } catch (e: Exception) {
            android.util.Log.e("PlayerActivity", "Failed to save to persistent episode store", e)
        }
    }

    private fun setupListeners() {
        // v2.4.58: Enable debug logging on PhantomSafeImageButtons
        (binding.btnSkipBackward as? PhantomSafeImageButton)?.setDebugLog(true)
        (binding.btnSkipForward as? PhantomSafeImageButton)?.setDebugLog(true)

        binding.btnPlayPause.setOnClickListener {
            playbackService?.let { service ->
                if (service.isPlaying()) {
                    lastPauseIntentTimeMs = System.currentTimeMillis()
                    service.pause()
                    // v2.4.63: Force save progress on manual pause - position + last episode
                    val pos = service.getCurrentPosition()
                    val dur = service.getDuration()
                    val epId = currentEpisode?.id ?: ""
                    if (pos > 0 && epId.isNotBlank()) {
                        writeJitterLog(" Manual pause: force saving progress pos=$pos, dur=$dur, epId=$epId")
                        // 1. Save to play_progress DB table
                        if (playbackService?.isDelayPlayActive() == true) {
                            // v3.2.93: 延播 5 分钟期间不写该节目进度（历史保留）
                            writeJitterLog(" Manual pause: SKIP play_progress save (delay-play active, epId=$epId, pos=$pos)")
                        } else {
                            try {
                                val dbHelper = RadioDatabaseHelper.getInstance(this)
                                dbHelper.savePlayProgress(com.radio.app.models.PlayProgress(episodeId = epId, progress = pos, recordedAt = System.currentTimeMillis()))
                            } catch (e: Exception) {
                                writeJitterLog(" Manual pause: savePlayProgress failed: ${e.message}")
                            }
                        }
                        // v2.4.63: 2. Force save to playback_positions SharedPreferences via service
                        // This ensures the position is immediately persisted (not just cached in Activity)
                        try {
                            service.forceSaveCurrentPosition()
                        } catch (e: Exception) {
                            writeJitterLog(" Manual pause: forceSaveCurrentPosition failed: ${e.message}")
                        }
                        // v2.4.63: 3. Force save last episode info so it can be restored on next app launch
                        try {
                            currentEpisode?.let { ep -> service.forceSaveLastEpisode(ep) }
                        } catch (e: Exception) {
                            writeJitterLog(" Manual pause: forceSaveLastEpisode failed: ${e.message}")
                        }
                        // v2.4.63: 4. Update Activity's cached position
                        lastDisplayedPositionMs = pos
                        // v3.2.93: 延播 5 分钟期间不缓存该节目进度（否则界面层会把约 5:00 写回并被续播）
                        if (playbackService?.isDelayPlayActive() == true) {
                            writeJitterLog(" Manual pause: SKIP position cache (delay-play active, epId=$epId, pos=$pos)")
                        } else {
                            getSharedPreferences("player_position_cache", MODE_PRIVATE).edit()
                                .putLong("cached_position", pos)
                                .putLong("cached_duration", dur)
                                .putString("cached_episode_id", epId)
                                .commit()
                            writeJitterLog(" Manual pause: position cached and persisted pos=$pos, epId=$epId")
                        }
                    }
                } else {
                    service.play()
                }
            }
        }
        val lastSkipClickTime = longArrayOf(0L)
        // v2.4.42: Reduced debounce from 300ms to 200ms.
        // 300ms was too aggressive - user reported "sometimes unavailable".
        // With SEEK-LOCK, rapid skips are now safe because positions are locked.
        val skipDebounceMs = 200L
        // v2.4.34: Increased reset time from 1500ms to 3000ms - ExoPlayer buffering after seek
        // can take 2-3 seconds, during which old positions are reported
        // v2.4.41: resetSeekRunnable is now a class-level field (used in multiple methods)

        fun shouldSkip(): Boolean {
            val now = System.currentTimeMillis()
            if (now - lastSkipClickTime[0] < skipDebounceMs) return false
            lastSkipClickTime[0] = now
            return true
        }

        fun performSeek(action: () -> Unit, btnName: String) {
            if (playbackService == null) {
                Toast.makeText(this, "播放服务未连接", Toast.LENGTH_SHORT).show()
                return
            }
            if (!shouldSkip()) return
            isUserSeeking = true
            // v2.4.41: Record current position BEFORE seek for target calculation
            val svcPosBefore = playbackService?.getCurrentPosition() ?: 0L
            consecutiveBackwardJumps = 0
            writeJitterLog(" $btnName: isUserSeeking=true, svcPosBefore=$svcPosBefore")
            action()
            // v2.4.41: After seek action, get the NEW position as the seek target.
            // ExoPlayer updates its position immediately after seekTo(), even before buffering completes.
            // This is the position we want to lock onto.
            val svcPosAfter = playbackService?.getCurrentPosition() ?: 0L
            if (svcPosAfter > 0) {
                seekTargetPositionMs = svcPosAfter
                lastDisplayedPositionMs = svcPosAfter  // Show target position immediately
                writeJitterLog(" $btnName: seekTarget=$svcPosAfter (was $svcPosBefore)")
            } else {
                // Service reports 0 - keep target as svcPosBefore (fallback)
                seekTargetPositionMs = svcPosBefore
                writeJitterLog(" $btnName: svcPosAfter=0, using svcPosBefore=$svcPosBefore as target")
            }
            window.decorView.removeCallbacks(resetSeekRunnable)
            // v2.4.41: Keep 5s window. SEEK-LOCK will clear target as soon as
            // ExoPlayer reports a position close to target (seek complete).
            // 5s is the maximum time to wait for buffering.
            window.decorView.postDelayed(resetSeekRunnable, 5000L)
        }

        binding.btnPrevSegment.setOnClickListener {
            // v2.4.66: Force save current position before seeking to prevent position loss
            playbackService?.forceSaveCurrentPosition()
            performSeek({ playbackService?.jumpToPrevSegment() }, "btnPrevSegment")
        }
        binding.btnNextSegment.setOnClickListener {
            // v2.4.66: Force save current position before seeking
            playbackService?.forceSaveCurrentPosition()
            performSeek({ playbackService?.jumpToNextSegment() }, "btnNextSegment")
        }
        binding.btnSkipForward.setOnClickListener {
            // v2.4.66: Force save current position before seeking
            playbackService?.forceSaveCurrentPosition()
            performSeek({ playbackService?.skipForward() }, "btnSkipForward")
        }
        binding.btnSkipBackward.setOnClickListener {
            // v2.4.58: PhantomSafeImageButton blocks phantom clicks at performClick level.
            // If this code runs, it's a REAL touch-initiated click.
            writeJitterLog(" btnSkipBackward onClick: REAL touch confirmed (phantom blocked at view level)")
            // v2.4.66: Force save current position before seeking
            playbackService?.forceSaveCurrentPosition()
            performSeek({ playbackService?.skipBackward() }, "btnSkipBackward")
        }
        binding.btnClose.setOnClickListener {
            writeJitterLog("btnClose: calling finish() to exit to MainActivity")
            finish()
        }
        // v3.1.117: 播放历史按钮
        binding.btnHistory.setOnClickListener {
            showHistoryDialog()
        }
        // v3.1.135: 播放计划列表按钮
        binding.btnSchedule.setOnClickListener {
            showScheduleDialog()
        }
        // Issue 6 & 11: 点击节目导航提示（如 "1/10"）弹出当前节目列表，可高亮当前播放项并点击切换
        binding.tvEpisodeNavHint.setOnClickListener {
            writeEpisodeLog("tvEpisodeNavHint clicked, showing episode list dialog")
            writeJitterLog("tvEpisodeNavHint clicked, showing episode list dialog")
            showEpisodeListDialog()
        }

        binding.btnGenerateSubtitle.setOnClickListener {
            val episode = currentEpisode ?: return@setOnClickListener
            if (episode.id.isBlank()) {
                Toast.makeText(this, "无法生成字幕：缺少节目ID", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (subtitleProcessing) return@setOnClickListener
            // [v2.2.6] DO NOT clear old subtitles before generating.
            // If generation fails or produces 0 subtitles, old subtitles are preserved.
            // Subtitles are replaced only when new ones are successfully generated (in onComplete).
            writeEpisodeLog("btnGenerateSubtitle: starting generation for ${episode.id} (old subtitles preserved until new ones complete)")
            // v2.4.61: 手动生成字幕时，手动触发5分钟PCM预解码（不再自动生成）
            try {
                playbackService?.requestManualPcmPreDecode()
            } catch (e: Exception) {
                android.util.Log.w("PlayerActivity", "Failed to trigger manual PCM pre-decode: ${e.message}")
            }
            startAiProcessing("subtitle")
            bindSubtitleService(episode, "subtitle")
        }

        binding.btnAiSegment.setOnClickListener {
            val episode = currentEpisode ?: run {
                Toast.makeText(this, "无法AI分段：无节目", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (episode.id.isBlank()) {
                Toast.makeText(this, "无法AI分段：缺少节目ID", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (segmentProcessing) {
                // v3.2.78: 点击时校验任务心跳——任务已死（进程曾被杀/线程中断）则清状态放行
                // 新任务，根除"一直显示正在处理中但看不到进度条、也开不了新分段"的假死；
                // 活任务按归属提示，属于当前节目时强制刷新进度UI（防进度条曾被隐藏而干等）。
                val taskEp = segmentTaskEpisodeId
                if (taskEp == null || isSegmentTaskBeatDead(taskEp)) {
                    writeJitterLog(" btnAiSegment: stale segment task cleared on click (taskEp=$taskEp)")
                    segmentProcessing = false
                    segmentTaskEpisodeId = null
                    stopSegmentProgressPoller()
                    saveProcessingState()
                    Toast.makeText(this, "之前的分段任务已中断，重新开始", Toast.LENGTH_SHORT).show()
                    // 继续向下启动新任务
                } else if (taskEp == episode.id) {
                    syncSegmentUiForCurrentEpisode()
                    Toast.makeText(this, "正在处理中，进度条已刷新", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                } else {
                    val taskName = episodeList.find { it.id == taskEp }?.title ?: "其他节目"
                    Toast.makeText(this, "正在为《$taskName》分段，切换后可查看进度", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
            }

            // [v2.4.23] AI分段: use existing subtitles for content-based segmentation
            writeJitterLog(" btnAiSegment CLICKED: episodeId=${episode.id}")
            // v2.4.156: Interrupt any previous analyzer thread and reset stale progress so
            // the notification does not keep showing 100% from an earlier run.
            com.radio.app.utils.AudioSegmentAnalyzer.cancelCurrentAnalysis()
            cancelSegmentNotification()
            // v2.4.155: Tag the segment task with this episode so switching episodes can cancel it.
            segmentTaskEpisodeId = episode.id
            lastSegmentProgress = 0
            getSharedPreferences(SEGMENT_PROGRESS_PREFS, MODE_PRIVATE).edit()
                .putInt(segmentProgressKey(episode.id), 0)
                .putBoolean(segmentCompleteKey(episode.id), false)
                .remove(segmentElapsedKey(episode.id))
                .remove(segmentEtaKey(episode.id))
                .apply()
            startAiProcessing("segment")
            // [v2.4.24] Get duration on main thread BEFORE spawning background thread
            val dur = playbackService?.getDuration()?.toInt() ?: 0
            val settings = AppSettings.getInstance(this)
            // [v2.4.27] Check which AI model to use for segmentation
            val aiModel = settings.safeAiModel()
            // v2.4.44: Record start time for engine/time display
            val segStartTime = System.currentTimeMillis()
            writeJitterLog(" btnAiSegment: aiModel=$aiModel")
            Thread {
                try {
                    val dbHelper = com.radio.app.database.RadioDatabaseHelper.getInstance(this)

                    // v2.4.101: Audio-vad mode doesn't need subtitles - skip the check
                    // v3.1.13: 就AI听方案已重构为音频+指纹方案，不再依赖字幕
                    if (aiModel != AppSettings.AI_MODEL_AUDIO_VAD && aiModel != AppSettings.AI_MODEL_JIU_AI_TING) {
                        val transcriptCount = dbHelper.getTranscriptCount(episode.id)
                        writeJitterLog(" btnAiSegment: transcriptCount=$transcriptCount")

                        // v2.4.74: Removed isComplete check - partial subtitles can also be used for AI segmentation
                        if (transcriptCount < 1) {
                            runOnUiThread {
                                finishAiProcessing("segment")
                                Toast.makeText(this, "无字幕，请先生成字幕", Toast.LENGTH_LONG).show()
                            }
                            return@Thread
                        }
                    } else {
                        writeJitterLog(" btnAiSegment: $aiModel mode, skipping subtitle check")
                    }

                    // Generate content-based segments from subtitles
                    // [v2.4.24] Use dur captured on main thread, fallback to maxEnd from DB
                    // v2.4.101: For audio-vad, also fall back to episode duration if no subtitles
                    val maxEnd = if (dur > 0) {
                        dur
                    } else {
                        val transcriptMax = dbHelper.getMaxTranscriptEndMs(episode.id).toInt()
                        if (transcriptMax > 0) transcriptMax else episode.duration.toInt()
                    }
                    writeJitterLog(" btnAiSegment: dur=$dur, maxEnd=$maxEnd")

                    // [v2.4.28] When AI分段模型 = 阿里MNN-LLM, use OFFLINE MNN-LLM for intelligent classification
                    // If MNN fails, show error directly - NO fallback to keyword-based segmentation
                    var segments: List<VoiceSegment> = emptyList()
                    val segEngineName = when (aiModel) {
                        AppSettings.AI_MODEL_MNN_LLM -> "MNN-LLM"
                        AppSettings.AI_MODEL_AUDIO_VAD -> "VAD+YAMNet"
                        AppSettings.AI_MODEL_JIU_AI_TING -> "就AI听"
                        else -> "关键词"
                    }

                    if (aiModel == AppSettings.AI_MODEL_AUDIO_VAD) {
                        // v2.4.96: Audio-based segmentation using Silero VAD + YAMNet dual model
                        writeJitterLog(" btnAiSegment: using audio-vad segmentation")
                        runOnUiThread { Toast.makeText(this, "音频分段分析中(VAD+YAMNet)...", Toast.LENGTH_SHORT).show() }

                        try {
                            val episodeIdForProgress = episode.id
                            val appCtx = applicationContext
                            val notifTitle = buildSegmentNotificationTitle(episode)
                            val result = com.radio.app.utils.AudioSegmentAnalyzerV399.analyzeEpisode(
                                appCtx, episode.id, maxEnd.toLong(), episode.audioUrl,
                                progressCallback = { rawPermille, elapsedMs, etaMs ->
                                    // v2.4.155: If the user switched episodes, drop stale callbacks.
                                    if (episodeIdForProgress != segmentTaskEpisodeId) return@analyzeEpisode
                                    // v2.4.148: Never report progress backwards; use episode-specific key.
                                    // v2.4.152: rawPermille is 0-1000; keep UI/text in permille for 0.1% resolution.
                                    val pct = maxOf(rawPermille, lastSegmentProgress)
                                    lastSegmentProgress = pct
                                    getSharedPreferences(SEGMENT_PROGRESS_PREFS, MODE_PRIVATE).edit()
                                        .putInt(segmentProgressKey(episodeIdForProgress), pct)
                                        .putBoolean(segmentCompleteKey(episodeIdForProgress), false)
                                        .putLong(segmentElapsedKey(episodeIdForProgress), elapsedMs)
                                        .putLong(segmentEtaKey(episodeIdForProgress), etaMs)
                                        // v3.2.78: 刷新任务心跳，供点击/恢复时判定任务真实存活
                                        .putLong(segmentBeatKey(episodeIdForProgress), System.currentTimeMillis())
                                        .apply()

                                    // v2.4.150: Update notification directly on the analyzer thread
                                    // so it keeps refreshing even when the user leaves PlayerActivity.
                                    // v2.4.186: Pass the episode ID so the helper can ignore stale
                                    // callbacks when a newer segment session has started.
                                    val elapsedText = com.radio.app.utils.AudioSegmentAnalyzer.formatDurationMs(elapsedMs)
                                    val etaText = com.radio.app.utils.AudioSegmentAnalyzer.formatDurationMs(etaMs)
                                    com.radio.app.utils.SegmentNotificationHelper.update(appCtx, episodeIdForProgress, notifTitle, pct)

                                    runOnUiThread {
                                        if (!isDestroyed && !isFinishing && _binding != null && segmentProcessing && episodeIdForProgress == segmentTaskEpisodeId
                                            && episodeIdForProgress == currentEpisode?.id) {
                                            // v2.4.150: Show elapsed + ETA so the UI doesn't look frozen at one percent.
                                            // v2.4.152: Display x.x% from permille.
                                            // v3.2.78: 进度条兜底显示——任务在跑但进度条曾被切换/恢复路径隐藏时，
                                            // 每次进度更新强制拉回可见，用户不再只见提示不见进度。
                                            if (binding.progressAi.visibility != View.VISIBLE) binding.progressAi.visibility = View.VISIBLE
                                            if (binding.tvAiStatus.visibility != View.VISIBLE) binding.tvAiStatus.visibility = View.VISIBLE
                                            val percentText = String.format(java.util.Locale.US, "%.1f", pct / 10f)
                                            binding.tvAiStatus.text = "音频分段分析中($segEngineName) ${percentText}% (已用 $elapsedText，预计剩余 $etaText)"
                                            binding.progressAi.progress = pct
                                        }
                                    }
                                }
                            )
                            writeJitterLog(" btnAiSegment: audio-vad returned ${result.segments.size} segments, engine=${result.engineName}, time=${result.processingTimeMs}ms")
                            segments = result.segments

                            // v2.4.150: Persist engine and timing to database for permanent display.
                            try {
                                val dryCount = result.segments.count { it.hasVoice }
                                com.radio.app.database.RadioDatabaseHelper.getInstance(this).saveSegmentAnalysisInfo(
                                    com.radio.app.database.SegmentAnalysisInfo(
                                        episodeId = episode.id,
                                        engineName = result.engineName,
                                        versionName = BuildConfig.VERSION_NAME,
                                        generatedAt = System.currentTimeMillis(),
                                        processingTimeMs = result.processingTimeMs,
                                        audioDurationMs = result.audioDurationMs,
                                        segmentCount = result.segments.size,
                                        dryCount = dryCount,
                                        waterCount = result.segments.size - dryCount
                                    )
                                )
                            } catch (e: Exception) {
                                writeJitterLog(" btnAiSegment: failed to save segment analysis info: ${e.message}")
                            }
                        } catch (e: Throwable) {
                            // v2.4.112: Catch Throwable (not Exception) to catch UnsatisfiedLinkError
                            // and NoClassDefFoundError which extend Error, not Exception.
                            writeJitterLog(" btnAiSegment: audio-vad error: ${e.javaClass.simpleName}: ${e.message}")
                            // v2.4.171: If the user cancelled, don't show an error; finish gracefully.
                            if (com.radio.app.utils.AudioSegmentAnalyzer.isAnalysisCancelled()) {
                                runOnUiThread {
                                    // v3.2.67: 取消接收器可能已先收尾（含切换后在别的节目上取消的场景），
                                    // 仅在任务状态仍在时收尾，避免把完成标记错写到当前节目。
                                    if (segmentProcessing) finishAiProcessing("segment")
                                    Toast.makeText(this, "AI分段已取消", Toast.LENGTH_SHORT).show()
                                }
                            } else {
                                val elapsed = System.currentTimeMillis() - segStartTime
                                runOnUiThread {
                                    if (_binding != null && episode.id == currentEpisode?.id) {
                                        // v2.4.144: Show engine + elapsed time even on failure so the user sees it finished
                                        binding.tvAiStatus.text = "AI分段失败：$segEngineName (耗时: ${com.radio.app.utils.AudioSegmentAnalyzer.formatDurationMs(elapsed)}) — ${e.javaClass.simpleName}"
                                        binding.tvAiStatus.visibility = View.VISIBLE
                                    }
                                    Toast.makeText(this, "音频分段失败: ${e.javaClass.simpleName}: ${e.message}", Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    } else if (aiModel == AppSettings.AI_MODEL_MNN_LLM) {
                        // v2.4.89: Support Qwen2.5-Coder-1.5B-Instruct-MNN (new), plus older model directories
                        val modelsDir = getExternalFilesDir("models")
                        var mnnModelDir = File(modelsDir, "mnn-llm/Qwen2.5-Coder-1.5B-Instruct-MNN")
                        if (!mnnModelDir.exists()) {
                            mnnModelDir = File(modelsDir, "mnn-llm/Qwen2-1.5B-Instruct-MNN")
                        }
                        if (!mnnModelDir.exists()) {
                            mnnModelDir = File(modelsDir, "mnn-llm/Qwen2.5-1.5B-Instruct-MNN")
                        }
                        if (!mnnModelDir.exists()) {
                            mnnModelDir = File(modelsDir, "mnn-llm/Qwen1.5-1.8B-Chat-MNN")
                        }
                        writeJitterLog(" btnAiSegment: mnnModelDir=${mnnModelDir.absolutePath}, exists=${mnnModelDir.exists()}")

                        if (!MnnLlmBridge.isModelInstalled(mnnModelDir)) {
                            val err = MnnLlmBridge.lastError
                            writeJitterLog(" btnAiSegment: MNN model not installed: $err")
                            runOnUiThread { Toast.makeText(this, "MNN模型未安装或文件不完整: $err\n请在离线引擎页面重新下载。", Toast.LENGTH_LONG).show() }
                        } else {
                            runOnUiThread { Toast.makeText(this, "正在加载MNN离线模型...", Toast.LENGTH_SHORT).show() }
                            try {
                                writeJitterLog(" btnAiSegment: initializing MnnLlmBridge...")
                                val initOk = MnnLlmBridge.init(mnnModelDir, this@PlayerActivity)
                                writeJitterLog(" btnAiSegment: MnnLlmBridge.init result=$initOk")
                                if (!initOk) {
                                    val err = MnnLlmBridge.lastError
                                    writeJitterLog(" btnAiSegment: MNN init failed: $err")
                                    runOnUiThread { Toast.makeText(this, "MNN模型加载失败: $err", Toast.LENGTH_LONG).show() }
                                } else {
                                    val transcripts = dbHelper.getTranscripts(episode.id)
                                    val subtitleData = transcripts.map { Triple(it.segmentStart, it.segmentEnd, it.text ?: "") }
                                    writeJitterLog(" btnAiSegment: feeding ${subtitleData.size} subtitles to MNN-LLM (batched)")

                                    runOnUiThread { Toast.makeText(this, "MNN分析中(分批处理)...", Toast.LENGTH_SHORT).show() }

                                    val results = MnnLlmBridge.classifySubtitles(subtitleData) { current, total, mnnResponse ->
                                        // v2.4.152: Use 0-1000 permille so the progress bar (max=1000) and text move smoothly.
                                        val pct = if (total > 0) current * 1000 / total else 0
                                        writeJitterLog(" btnAiSegment: MNN progress $current/$total (${pct/10}%) response='${mnnResponse.take(60)}'")
                                        runOnUiThread {
                                            // v3.2.67: 切换节目后任务继续后台运行——进度文字/进度条只在任务节目==当前节目时刷新
                                            if (_binding != null && segmentProcessing && episode.id == segmentTaskEpisodeId && episode.id == currentEpisode?.id) {
                                                // v2.4.77: Show MNN response in status text
                                                val responsePreview = if (mnnResponse.isNotBlank()) " → ${mnnResponse.take(30)}" else ""
                                                val percentText = String.format(java.util.Locale.US, "%.1f", pct / 10f)
                                                binding.tvAiStatus.text = "MNN分析中: $current/$total ($percentText%)$responsePreview"
                                                binding.progressAi.progress = pct
                                            }
                                            // v2.4.44: Update notification progress
                                            updateSegmentNotification(pct)
                                        }
                                    }
                                    writeJitterLog(" btnAiSegment: MNN-LLM returned ${results?.size ?: 0} results")

                                    if (results != null && results.isNotEmpty()) {
                                        // v2.4.41: Merge consecutive segments of the same type
                                        // (same as keyword-based path in generateContentBasedSegments)
                                        val rawSegments = results.map { r ->
                                            VoiceSegment().apply {
                                                this.start = r.start
                                                this.end = r.end
                                                this.hasVoice = r.isDry
                                                this.label = r.label
                                                this.isSimulated = false
                                            }
                                        }
                                        val mergedSegments = mutableListOf<VoiceSegment>()
                                        for (seg in rawSegments) {
                                            val last = mergedSegments.lastOrNull()
                                            if (last != null && last.hasVoice == seg.hasVoice) {
                                                last.end = seg.end
                                            } else {
                                                mergedSegments.add(VoiceSegment().apply {
                                                    this.start = seg.start
                                                    this.end = seg.end
                                                    this.hasVoice = seg.hasVoice
                                                    this.label = seg.label
                                                    this.isSimulated = false
                                                })
                                            }
                                        }
                                        segments = mergedSegments
                                        writeJitterLog(" btnAiSegment: MNN merged ${rawSegments.size} → ${mergedSegments.size} segments (dry=${mergedSegments.count{it.hasVoice}}, water=${mergedSegments.count{!it.hasVoice}})")
                                        // v2.4.57: Detect abnormal results (all same type = likely garbage)
                                        if (mergedSegments.size == 1) {
                                            writeJitterLog(" btnAiSegment: ABNORMAL - only 1 segment (all ${if (mergedSegments[0].hasVoice) "dry" else "water"}), likely MNN garbage output")
                                            runOnUiThread {
                                                finishAiProcessing("segment")
                                                Toast.makeText(this, "MNN分段异常：所有内容被划分为同一类型，可能是模型输出异常。请尝试重新分段。", Toast.LENGTH_LONG).show()
                                            }
                                            return@Thread
                                        }
                                    } else {
                                        writeJitterLog(" btnAiSegment: MNN-LLM returned no results")
                                        runOnUiThread { Toast.makeText(this, "MNN分析无结果，请检查日志", Toast.LENGTH_LONG).show() }
                                    }
                                }
                                MnnLlmBridge.release()
                            } catch (e: Exception) {
                                writeJitterLog(" btnAiSegment: MNN-LLM error: ${e.message}")
                                runOnUiThread { Toast.makeText(this, "MNN离线分析错误: ${e.message}", Toast.LENGTH_LONG).show() }
                                try { MnnLlmBridge.release() } catch (_: Exception) {}
                            }
                        }
                    } else if (aiModel == AppSettings.AI_MODEL_JIU_AI_TING) {
                        // v3.1.15: 就AI听方案 = 音频+指纹方案，和字幕无关
                        writeJitterLog(" btnAiSegment: 开始就AI听音频+指纹分段")
                        runOnUiThread { Toast.makeText(this, "就AI听音频分段分析中...", Toast.LENGTH_SHORT).show() }

                        try {
                            val episodeIdForProgress = episode.id
                            val appCtx = applicationContext
                            val notifTitle = buildSegmentNotificationTitle(episode)
                            val audioUrl = try {
                                com.radio.app.database.RadioDatabaseHelper.getInstance(this).getEpisodeInfo(episode.id)?.audioUrl
                            } catch (_: Exception) { null }
                            val jiuResult = com.radio.app.utils.SegmentGenerator.generateJiuAiTingSegments(
                                this, episode.id, maxEnd.toLong(), audioUrl,
                                progressCallback = { rawPermille, elapsedMs, etaMs ->
                                    if (episodeIdForProgress != segmentTaskEpisodeId) return@generateJiuAiTingSegments
                                    val pct = maxOf(rawPermille, lastSegmentProgress)
                                    lastSegmentProgress = pct
                                    getSharedPreferences(SEGMENT_PROGRESS_PREFS, MODE_PRIVATE).edit()
                                        .putInt(segmentProgressKey(episodeIdForProgress), pct)
                                        .putBoolean(segmentCompleteKey(episodeIdForProgress), false)
                                        .putLong(segmentElapsedKey(episodeIdForProgress), elapsedMs)
                                        .putLong(segmentEtaKey(episodeIdForProgress), etaMs)
                                        // v3.2.78: 刷新任务心跳，供点击/恢复时判定任务真实存活
                                        .putLong(segmentBeatKey(episodeIdForProgress), System.currentTimeMillis())
                                        .apply()
                                    val elapsedText = com.radio.app.utils.AudioSegmentAnalyzer.formatDurationMs(elapsedMs)
                                    val etaText = com.radio.app.utils.AudioSegmentAnalyzer.formatDurationMs(etaMs)
                                    com.radio.app.utils.SegmentNotificationHelper.update(appCtx, episodeIdForProgress, notifTitle, pct)
                                    runOnUiThread {
                                        if (!isDestroyed && !isFinishing && _binding != null && segmentProcessing && episodeIdForProgress == segmentTaskEpisodeId
                                            && episodeIdForProgress == currentEpisode?.id) {
                                            // v3.2.78: 进度条兜底显示——防切换/恢复路径隐藏后只见提示不见进度。
                                            if (binding.progressAi.visibility != View.VISIBLE) binding.progressAi.visibility = View.VISIBLE
                                            if (binding.tvAiStatus.visibility != View.VISIBLE) binding.tvAiStatus.visibility = View.VISIBLE
                                            val percentText = String.format(java.util.Locale.US, "%.1f", pct / 10f)
                                            binding.tvAiStatus.text = "音频分段分析中(${segEngineName}) ${percentText}% (已用 $elapsedText，预计剩余 $etaText)"
                                            binding.progressAi.progress = pct
                                        }
                                    }
                                }
                            )
                            if (jiuResult != null) {
                                segments = jiuResult.segments
                                // 保存指纹匹配统计
                                lastFingerprintMatchCount = jiuResult.matchedCount
                                lastFingerprintDryTotal = jiuResult.totalDrySegments
                                // 保存分段分析信息（含引擎名和耗时）
                                try {
                                    val dryCount = segments.count { it.hasVoice }
                                    com.radio.app.database.RadioDatabaseHelper.getInstance(this).saveSegmentAnalysisInfo(
                                        com.radio.app.database.SegmentAnalysisInfo(
                                            episodeId = episode.id,
                                            engineName = jiuResult.engineName,
                                            versionName = BuildConfig.VERSION_NAME,
                                            generatedAt = System.currentTimeMillis(),
                                            processingTimeMs = jiuResult.processingTimeMs,
                                            audioDurationMs = maxEnd.toLong(),
                                            segmentCount = segments.size,
                                            dryCount = dryCount,
                                            waterCount = segments.size - dryCount
                                        )
                                    )
                                } catch (_: Exception) {}
                                writeJitterLog(" btnAiSegment: 就AI听完成: ${segments.size}段, 引擎=${jiuResult.engineName}, 耗时=${jiuResult.processingTimeMs}ms, 指纹匹配=${jiuResult.matchedCount}/${jiuResult.totalDrySegments}")
                            } else {
                                writeJitterLog(" btnAiSegment: 就AI听 returned null")
                            }
                        } catch (e: Exception) {
                            writeJitterLog(" btnAiSegment: 就AI听 error: ${e.javaClass.simpleName}: ${e.message}")
                        }
                    } else {
                        // v2.4.58: 关键词方案 = 基于字幕关键词的分类方案
                        val engineLabel = "关键词"
                        writeJitterLog(" btnAiSegment: using $engineLabel segmentation (aiModel=$aiModel)")
                        if (maxEnd > 0) segments = generateContentBasedSegments(episode.id, maxEnd)
                    }
                    writeJitterLog(" btnAiSegment: generated ${segments.size} segments")

                    // v2.4.44: Save segments to database for persistence
                    try {
                        val dbHelper = com.radio.app.database.RadioDatabaseHelper.getInstance(this)
                        dbHelper.saveVoiceSegments(episode.id, segments)
                        // v2.4.44: Update episode segment count in DB
                        dbHelper.updateEpisodeSegmentCount(episode.id, segments.size)
                        // v2.4.150: Also persist engine/time for non-audio-vad / non-jiu-ai-ting engines.
                        // Audio-vad and 就AI听 paths already saved exact analyzer timing above.
                        if (aiModel != AppSettings.AI_MODEL_AUDIO_VAD && aiModel != AppSettings.AI_MODEL_JIU_AI_TING) {
                            val dryCount = segments.count { it.hasVoice }
                            val segElapsed = System.currentTimeMillis() - segStartTime
                            dbHelper.saveSegmentAnalysisInfo(
                                com.radio.app.database.SegmentAnalysisInfo(
                                    episodeId = episode.id,
                                    engineName = segEngineName,
                                    versionName = BuildConfig.VERSION_NAME,
                                    generatedAt = System.currentTimeMillis(),
                                    processingTimeMs = segElapsed,
                                    audioDurationMs = maxEnd.toLong(),
                                    segmentCount = segments.size,
                                    dryCount = dryCount,
                                    waterCount = segments.size - dryCount
                                )
                            )
                        }
                        writeJitterLog(" btnAiSegment: saved ${segments.size} segments to DB for episode=${episode.id}")
                    } catch (e: Exception) {
                        writeJitterLog(" btnAiSegment: failed to save segments to DB: ${e.message}")
                    }

                    val segElapsed = System.currentTimeMillis() - segStartTime

                    runOnUiThread {
                        // v2.4.155: If the user switched episodes before the segment thread finished,
                        // skip UI/notification updates for the old episode.
                        if (episode.id != segmentTaskEpisodeId) {
                            com.radio.app.utils.SegmentNotificationHelper.cancel(applicationContext)
                            // v3.2.78: 归属已被清/换——收尾残留状态，防止 segmentProcessing 卡 true
                            // 导致按钮永久弹"正在处理中"。
                            if (segmentProcessing) {
                                segmentProcessing = false
                                stopSegmentProgressPoller()
                                saveProcessingState()
                            }
                            return@runOnUiThread
                        }
                        // v3.2.67: 切换节目不再取消分段任务——任务在后台跑完且结果已存库（上方）。
                        // 此时只收尾任务状态、把任务节目标记完成，
                        // 不把旧节目的分段结果/完成标记/Toast写到当前（新）节目界面。
                        if (episode.id != currentEpisode?.id) {
                            writeJitterLog(" segment task finished in background: ${episode.id} (current=${currentEpisode?.id})")
                            segmentProcessing = false
                            segmentTaskEpisodeId = null
                            stopSegmentProgressPoller()
                            lastSegmentProgress = 0
                            getSharedPreferences(SEGMENT_PROGRESS_PREFS, MODE_PRIVATE).edit()
                                .putInt(segmentProgressKey(episode.id), 1000)
                                .putBoolean(segmentCompleteKey(episode.id), true)
                                .apply()
                            saveProcessingState()
                            if (_binding != null) {
                                binding.btnAiSegment.isEnabled = true
                                binding.progressAi.visibility = View.GONE
                                if (isSegmentProgressText()) binding.tvAiStatus.visibility = View.GONE
                            }
                            com.radio.app.utils.SegmentNotificationHelper.cancel(applicationContext)
                            return@runOnUiThread
                        }
                        // v2.4.45: Always call finishAiProcessing even if _binding==null
                        // (otherwise notification stays visible forever)
                        if (_binding == null) {
                            finishAiProcessing("segment")
                            return@runOnUiThread
                        }
                        if (segments.isNotEmpty()) {
                            voiceSegments = segments
                            segmentAdapter?.setSegments(segments)
                            binding.recyclerSegments.visibility = View.VISIBLE
                            // v2.4.44: Show engine name and elapsed time after "片段列表"
                            val dryCount = segments.count { it.hasVoice }
                            val waterCount = segments.size - dryCount
                            // v2.4.150: Load persisted engine/time from DB (audio-vad path saved it above).
                            val dbHelper = com.radio.app.database.RadioDatabaseHelper.getInstance(this)
                            val dbAnalysisInfo = dbHelper.getSegmentAnalysisInfo(episode.id)
                            val displayEngine = dbAnalysisInfo?.engineName ?: segEngineName
                            val displayTimeText = com.radio.app.utils.AudioSegmentAnalyzer.formatDurationMs(dbAnalysisInfo?.processingTimeMs ?: segElapsed)
                            // v2.4.155: Append dry percentage after processing time.
                            val dryPercent = dbHelper.getDryPercentage(episode.id)
                            val dryPercentText = String.format(java.util.Locale.US, "%.1f", dryPercent)
                            // v3.1.12: 标注指纹匹配数量及百分比
                            // v3.1.17: 从SharedPreferences恢复持久化的指纹匹配统计
                            val fpMatchCount = if (lastFingerprintMatchCount > 0) lastFingerprintMatchCount
                                else getSharedPreferences("segment_info", MODE_PRIVATE).getInt("fp_match_${episode.id}", 0)
                            val fpDryTotal = if (lastFingerprintDryTotal > 0) lastFingerprintDryTotal
                                else getSharedPreferences("segment_info", MODE_PRIVATE).getInt("fp_dry_${episode.id}", 0)
                            val fingerprintSuffix = if (fpMatchCount > 0 && fpDryTotal > 0) {
                                val fpPct = "%.1f%%".format(fpMatchCount.toFloat() / fpDryTotal * 100)
                                ", 指纹匹配 $fpMatchCount/原干货 $fpDryTotal ($fpPct)"
                            } else ""
                            // v3.1.xxx-fix: 如果分段时未保存版本号，显示"未保存"而非最新版本号
                            val displayVersion = dbAnalysisInfo?.versionName?.takeIf { it.isNotBlank() } ?: "未保存"
                            val displayEngineWithVersion = "$displayEngine v$displayVersion"
                            binding.tvAiStatus.text = "片段列表  分段引擎：$displayEngineWithVersion (耗时: $displayTimeText, 干货 $dryPercentText%)$fingerprintSuffix"
                            segmentListDisplayText = binding.tvAiStatus.text.toString()  // v2.4.50: Store for persistence
                            // v2.4.57: Also persist to SharedPreferences so it survives Activity recreation
                            getSharedPreferences("segment_info", MODE_PRIVATE).edit()
                                .putString("seg_engine_${episode.id}", displayEngine)
                                .putLong("seg_time_${episode.id}", dbAnalysisInfo?.processingTimeMs ?: segElapsed)
                                // v3.1.17: 持久化指纹匹配统计
                                .putInt("fp_match_${episode.id}", lastFingerprintMatchCount)
                                .putInt("fp_dry_${episode.id}", lastFingerprintDryTotal)
                                .apply()
                            binding.tvAiStatus.visibility = View.VISIBLE
                            Toast.makeText(this,
                                "AI分段完成: ${segments.size}段 (干货${dryCount} 水货${waterCount})",
                                Toast.LENGTH_LONG).show()
                        } else {
                            // v2.4.144: Show engine + elapsed time even when no segments were generated
                            binding.tvAiStatus.text = "AI分段无结果：$segEngineName (耗时: ${com.radio.app.utils.AudioSegmentAnalyzer.formatDurationMs(segElapsed)})"
                            binding.tvAiStatus.visibility = View.VISIBLE
                            Toast.makeText(this, "AI分段失败：无法生成分段", Toast.LENGTH_SHORT).show()
                        }
                        finishAiProcessing("segment")
                    }
                } catch (e: Exception) {
                    writeJitterLog(" btnAiSegment ERROR: ${e.message}")
                    runOnUiThread {
                        // v3.2.67: 若已被取消接收器收尾（任务状态已清），不再重复收尾/提示
                        if (segmentProcessing) {
                            finishAiProcessing("segment")
                            Toast.makeText(this, "AI分段错误: ${e.message}", Toast.LENGTH_SHORT).show()
                        }
                    }
                } finally {
                    // v2.4.150: Always cancel the notification when the segment thread ends,
                    // even if PlayerActivity has been destroyed and runOnUiThread cannot run.
                    com.radio.app.utils.SegmentNotificationHelper.cancel(applicationContext)
                }
            }.start()
        }

        binding.btnSubtitleToggle.setOnClickListener {
            // Toggle subtitle RecyclerView visibility instead of overlay
            if (binding.recyclerSubtitles.visibility == View.VISIBLE) {
                binding.recyclerSubtitles.visibility = View.GONE
            } else {
                binding.recyclerSubtitles.visibility = View.VISIBLE
            }
        }

        binding.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val dur = seekBar?.max ?: 0
                    binding.tvCurrentTime.text = "${formatTime(progress)} / ${formatTime(dur)}"
                    // v3.2.59: 拖动预览气泡——目标时间 + 目标段类型（干货/水货）
                    updateSeekBubble(seekBar, progress)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isDragging = true; isUserSeeking = true
                binding.tvSeekBubble.visibility = View.VISIBLE
                seekBar?.let { updateSeekBubble(it, it.progress) }
            }
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isDragging = false
                binding.tvSeekBubble.visibility = View.GONE
                // v2.4.41: Set seek target to lock position during buffering
                seekBar?.let {
                    val targetPos = it.progress.toLong()
                    seekTargetPositionMs = targetPos
                    lastDisplayedPositionMs = targetPos
                    consecutiveBackwardJumps = 0
                    writeJitterLog(" seekBar: seekTarget=$targetPos")
                    playbackService?.seekTo(targetPos)
                }
                window.decorView.removeCallbacks(resetSeekRunnable)
                window.decorView.postDelayed(resetSeekRunnable, 5000L)
            }
        })
    }

    /** v3.2.59: 定位并更新拖动预览气泡（时间 + 段类型），横向跟随滑块并防止出屏 */
    private fun updateSeekBubble(seekBar: SeekBar?, progress: Int) {
        seekBar ?: return
        val bubble = binding.tvSeekBubble
        val dur = seekBar.max
        val typeLabel = binding.segmentStrip.segmentTypeAt(progress.toLong())
        bubble.text = if (typeLabel != null) {
            "${formatTime(progress)} / ${formatTime(dur)} · $typeLabel"
        } else {
            "${formatTime(progress)} / ${formatTime(dur)}"
        }
        bubble.post {
            val trackStart = seekBar.left + seekBar.paddingLeft
            val trackWidth = seekBar.width - seekBar.paddingLeft - seekBar.paddingRight
            val thumbX = if (dur > 0) trackStart + trackWidth * progress / dur else trackStart
            val parentWidth = (bubble.parent as? View)?.width ?: seekBar.width
            val x = (thumbX - bubble.width / 2).coerceIn(0, (parentWidth - bubble.width).coerceAtLeast(0))
            bubble.translationX = x.toFloat()
        }
    }

    private fun bindPlaybackService() {
        val intent = Intent(this, RadioPlaybackService::class.java)
        // 必须先 startService 再 bindService，确保服务作为"启动服务"运行
        // 仅 bindService 的服务在 Activity 解绑时会被系统杀死，导致后台播放被杀
        startService(intent)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    private val subtitleServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? SubtitleGeneratorService.LocalBinder ?: return
            subtitleService = binder.getService()
            subtitleServiceBound = true
            val episode = currentEpisode ?: return
            val taskType = pendingAiTaskType
            pendingAiTaskType = null
            if (taskType == "segment") {
                // v2.4.155: Tag the service-based segment task with this episode too.
                segmentTaskEpisodeId = episode.id
                subtitleService?.generateSegmentsForEpisode(
                    episode.id, episode.audioUrl,
                    object : SubtitleGeneratorService.SegmentCallback {
                        override fun onSegmentGenerated(segment: VoiceSegment) {
                            runOnUiThread {
                                if (_binding == null) return@runOnUiThread
                                val updated = voiceSegments.toMutableList()
                                updated.add(segment)
                                voiceSegments = updated
                                segmentAdapter?.setSegments(voiceSegments)
                                binding.recyclerSegments.visibility = View.VISIBLE
                            }
                        }
                        override fun onProgressUpdate(progress: Int, total: Int) {
                            runOnUiThread {
                                if (_binding == null) return@runOnUiThread
                                // v2.4.50: Don't overwrite "片段列表" text after segmentation is done
                                if (!segmentProcessing && segmentListDisplayText.isNotEmpty()) return@runOnUiThread
                                // v2.4.152: Service reports 0-100%; map to 0-1000 permille for the progress bar.
                                val permille = (progress * 10).coerceIn(0, 1000)
                                binding.progressAi.progress = permille
                                binding.tvAiStatus.text = buildStatusText("segment", permille)
                            }
                        }
                        override fun onComplete(segments: List<VoiceSegment>) {
                            runOnUiThread {
                                if (_binding == null) return@runOnUiThread
                                voiceSegments = voiceSegments.filter { !it.isSimulated }
                                voiceSegments = segments
                                segmentAdapter?.setSegments(segments)
                                binding.recyclerSegments.visibility = View.VISIBLE
                                // v2.4.56: Fix - Flow 2 onComplete was NOT setting segment list text!
                                // This is why "片段列表" never showed engine/time for several versions.
                                val dryCount2 = segments.count { it.hasVoice }
                                val waterCount2 = segments.size - dryCount2
                                val flow2Engine = when (AppSettings.getInstance(this@PlayerActivity).safeAiModel()) {
                                    AppSettings.AI_MODEL_MNN_LLM -> "MNN-LLM"
                                    AppSettings.AI_MODEL_JIU_AI_TING -> "就AI听"
                                    else -> "关键词"
                                }
                                // v3.1.xxx-fix: 从DB获取分段时保存的版本号，避免使用最新版本号
                                val flow2Version = currentEpisode?.let { ep2 ->
                                    try {
                                        com.radio.app.database.RadioDatabaseHelper.getInstance(this@PlayerActivity)
                                            .getSegmentAnalysisInfo(ep2.id)?.versionName?.takeIf { it.isNotBlank() }
                                    } catch (_: Exception) { null }
                                } ?: "未保存"
                                val flow2Text = "片段列表  分段引擎：$flow2Engine v$flow2Version"
                                binding.tvAiStatus.text = flow2Text
                                segmentListDisplayText = flow2Text
                                // v2.4.57: Persist to SharedPreferences
                                currentEpisode?.let { ep ->
                                    getSharedPreferences("segment_info", MODE_PRIVATE).edit()
                                        .putString("seg_engine_${ep.id}", flow2Engine)
                                        .putLong("seg_time_${ep.id}", 0L)
                                        .apply()
                                }
                                segmentListDisplayText = binding.tvAiStatus.text.toString()
                                binding.tvAiStatus.visibility = View.VISIBLE
                                finishAiProcessing("segment")
                                Toast.makeText(this@PlayerActivity, "AI分段完成，共${segments.size}个片段", Toast.LENGTH_SHORT).show()
                            }
                        }
                        override fun onError(error: String) {
                            runOnUiThread {
                                if (_binding == null) return@runOnUiThread
                                finishAiProcessing("segment")
                                binding.tvAiStatus.text = "AI分段失败: $error"
                                binding.tvAiStatus.visibility = View.VISIBLE
                                Toast.makeText(this@PlayerActivity, error, Toast.LENGTH_SHORT).show()
                                android.util.Log.e("PlayerActivity", "AI Segment error: $error")
                            }
                        }
                    }
                )
            } else {
                subtitleService?.generateSubtitlesForEpisode(
                    episode,  // [v2.2.4] Pass full Episode to save metadata to DB
                    object : SubtitleGeneratorService.SubtitleCallback {
                        private val subtitleList = mutableListOf<com.radio.app.models.Transcript>()
                        override fun onSubtitleGenerated(transcript: com.radio.app.models.Transcript) {
                            subtitleList.add(transcript)
                            runOnUiThread {
                                if (_binding == null) return@runOnUiThread
                                // Only show subtitle RecyclerView, hide overlay to avoid covering segments.
                                // Issue 8: keep recyclerSegments visible; subtitles live in their own area
                                // below the button and must not cover the segment list.
                                binding.subtitleView.visibility = View.GONE
                                // Feature A: update subtitle RecyclerView
                                subtitleTranscripts = subtitleList.toList()
                                subtitleAdapter?.setTranscripts(subtitleTranscripts)
                                binding.tvSubtitleTitle.visibility = View.VISIBLE
                                binding.recyclerSubtitles.visibility = View.VISIBLE
                            }
                        }
                        override fun onProgressUpdate(progress: Int, total: Int) {
                            runOnUiThread {
                                if (_binding == null) return@runOnUiThread
                                binding.progressSubtitle.progress = progress
                                binding.tvSubtitleStatus.text = "字幕生成: $progress% (引擎: ${getDetailedAsrLabel()})"
                            }
                        }
                        override fun onComplete(transcripts: List<com.radio.app.models.Transcript>) {
                            runOnUiThread {
                                if (_binding == null) return@runOnUiThread
                                finishAiProcessing("subtitle")
                                // Feature A: update subtitle RecyclerView with final list
                                subtitleTranscripts = transcripts
                                subtitleAdapter?.setTranscripts(subtitleTranscripts)
                                binding.subtitleView.visibility = View.GONE  // Hide overlay, use RecyclerView only
                                binding.tvSubtitleTitle.visibility = View.VISIBLE
                                binding.recyclerSubtitles.visibility = View.VISIBLE
                                Toast.makeText(this@PlayerActivity, "字幕生成完成，共${transcripts.size}条", Toast.LENGTH_SHORT).show()
                            }
                        }
                        override fun onError(error: String) {
                            runOnUiThread {
                                if (_binding == null) return@runOnUiThread
                                finishAiProcessing("subtitle")
                                binding.tvSubtitleStatus.text = "字幕生成失败: $error"
                                binding.tvSubtitleStatus.visibility = View.VISIBLE
                                Toast.makeText(this@PlayerActivity, error, Toast.LENGTH_SHORT).show()
                                android.util.Log.e("PlayerActivity", "Subtitle error: $error")
                            }
                        }
                    }
                )
            }
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            android.util.Log.w("PlayerActivity", "Subtitle service disconnected (process may have crashed)")
            writeJitterLog(" Subtitle service disconnected (process crashed?)")
            subtitleService = null
            subtitleServiceBound = false
            // Issue 9 (partial): the subtitle service died while we may have been showing
            // progress (cancelled via notification or killed by the system). Hide any
            // progress UI immediately so it does not get stuck visible or race to 100%.
            // [v2.0.59] Don't show error here - the error broadcast will handle it.
            // But if no broadcast was received, the process was killed before sending one.
            // v3.2.67: 字幕服务断开只清理字幕状态；分段任务独立于该服务，继续后台运行。
            if (subtitleProcessing) {
                val keepSeg = segmentProcessing
                val keepTaskId = segmentTaskEpisodeId
                cancelAiProcessing()
                segmentProcessing = keepSeg
                segmentTaskEpisodeId = keepTaskId
                if (keepSeg) saveProcessingState()
            }
        }
    }

    private fun bindSubtitleService(episode: Episode, taskType: String) {
        if (subtitleServiceBound && subtitleService != null) {
            if (taskType == "segment") {
                subtitleService?.generateSegmentsForEpisode(
                    episode.id, episode.audioUrl,
                    object : SubtitleGeneratorService.SegmentCallback {
                        override fun onSegmentGenerated(segment: VoiceSegment) {
                            runOnUiThread {
                                if (_binding == null) return@runOnUiThread
                                val updated = voiceSegments.toMutableList()
                                updated.add(segment)
                                voiceSegments = updated
                                segmentAdapter?.setSegments(voiceSegments)
                                binding.recyclerSegments.visibility = View.VISIBLE
                            }
                        }
                        override fun onProgressUpdate(progress: Int, total: Int) {
                            runOnUiThread {
                                if (_binding == null) return@runOnUiThread
                                // v2.4.50: Don't overwrite "片段列表" text after segmentation is done
                                if (!segmentProcessing && segmentListDisplayText.isNotEmpty()) return@runOnUiThread
                                // v2.4.152: Service reports 0-100%; map to 0-1000 permille for the progress bar.
                                val permille = (progress * 10).coerceIn(0, 1000)
                                binding.progressAi.progress = permille
                                binding.tvAiStatus.text = buildStatusText("segment", permille)
                            }
                        }
                        override fun onComplete(segments: List<VoiceSegment>) {
                            runOnUiThread {
                                if (_binding == null) return@runOnUiThread
                                voiceSegments = voiceSegments.filter { !it.isSimulated }
                                voiceSegments = segments
                                segmentAdapter?.setSegments(segments)
                                binding.recyclerSegments.visibility = View.VISIBLE
                                // v2.4.56: Fix - second Flow 2 onComplete also missing text
                                val flow2Engine2 = when (AppSettings.getInstance(this@PlayerActivity).safeAiModel()) {
                                    AppSettings.AI_MODEL_MNN_LLM -> "MNN-LLM"
                                    AppSettings.AI_MODEL_JIU_AI_TING -> "就AI听"
                                    else -> "关键词"
                                }
                                // v3.1.xxx-fix: 从DB获取分段时保存的版本号，避免使用最新版本号
                                val flow2Version2 = currentEpisode?.let { ep2 ->
                                    try {
                                        com.radio.app.database.RadioDatabaseHelper.getInstance(this@PlayerActivity)
                                            .getSegmentAnalysisInfo(ep2.id)?.versionName?.takeIf { it.isNotBlank() }
                                    } catch (_: Exception) { null }
                                } ?: "未保存"
                                val flow2Text2 = "片段列表  分段引擎：$flow2Engine2 v$flow2Version2"
                                binding.tvAiStatus.text = flow2Text2
                                segmentListDisplayText = flow2Text2
                                // v2.4.57: Persist to SharedPreferences
                                currentEpisode?.let { ep ->
                                    getSharedPreferences("segment_info", MODE_PRIVATE).edit()
                                        .putString("seg_engine_${ep.id}", flow2Engine2)
                                        .putLong("seg_time_${ep.id}", 0L)
                                        .apply()
                                }
                                binding.tvAiStatus.visibility = View.VISIBLE
                                finishAiProcessing("segment")
                                Toast.makeText(this@PlayerActivity, "AI分段完成，共${segments.size}个片段", Toast.LENGTH_SHORT).show()
                            }
                        }
                        override fun onError(error: String) {
                            runOnUiThread {
                                if (_binding == null) return@runOnUiThread
                                finishAiProcessing("segment")
                                binding.tvAiStatus.text = "AI分段失败: $error"
                                binding.tvAiStatus.visibility = View.VISIBLE
                                Toast.makeText(this@PlayerActivity, error, Toast.LENGTH_SHORT).show()
                                android.util.Log.e("PlayerActivity", "AI Segment error (bound): $error")
                            }
                        }
                    }
                )
            } else {
                subtitleService?.generateSubtitlesForEpisode(
                    episode,  // [v2.2.4] Pass full Episode to save metadata to DB
                    object : SubtitleGeneratorService.SubtitleCallback {
                        private val subtitleList = mutableListOf<com.radio.app.models.Transcript>()
                        override fun onSubtitleGenerated(transcript: com.radio.app.models.Transcript) {
                            subtitleList.add(transcript)
                            runOnUiThread {
                                if (_binding == null) return@runOnUiThread
                                // Only show subtitle RecyclerView, hide overlay to avoid covering segments.
                                // Issue 8: keep recyclerSegments visible; subtitles live in their own area
                                // below the button and must not cover the segment list.
                                binding.subtitleView.visibility = View.GONE
                                // Feature A: update subtitle RecyclerView
                                subtitleTranscripts = subtitleList.toList()
                                subtitleAdapter?.setTranscripts(subtitleTranscripts)
                                binding.tvSubtitleTitle.visibility = View.VISIBLE
                                binding.recyclerSubtitles.visibility = View.VISIBLE
                            }
                        }
                        override fun onProgressUpdate(progress: Int, total: Int) {
                            runOnUiThread {
                                if (_binding == null) return@runOnUiThread
                                binding.progressSubtitle.progress = progress
                                binding.tvSubtitleStatus.text = "字幕生成: $progress% (引擎: ${getDetailedAsrLabel()})"
                            }
                        }
                        override fun onComplete(transcripts: List<com.radio.app.models.Transcript>) {
                            runOnUiThread {
                                if (_binding == null) return@runOnUiThread
                                finishAiProcessing("subtitle")
                                // Feature A: update subtitle RecyclerView with final list
                                subtitleTranscripts = transcripts
                                subtitleAdapter?.setTranscripts(subtitleTranscripts)
                                binding.subtitleView.visibility = View.GONE  // Hide overlay, use RecyclerView only
                                binding.tvSubtitleTitle.visibility = View.VISIBLE
                                binding.recyclerSubtitles.visibility = View.VISIBLE
                                Toast.makeText(this@PlayerActivity, "字幕生成完成，共${transcripts.size}条", Toast.LENGTH_SHORT).show()
                            }
                        }
                        override fun onError(error: String) {
                            runOnUiThread {
                                if (_binding == null) return@runOnUiThread
                                finishAiProcessing("subtitle")
                                binding.tvSubtitleStatus.text = "字幕生成失败: $error"
                                binding.tvSubtitleStatus.visibility = View.VISIBLE
                                Toast.makeText(this@PlayerActivity, error, Toast.LENGTH_SHORT).show()
                                android.util.Log.e("PlayerActivity", "Subtitle error (bound): $error")
                            }
                        }
                    }
                )
            }
            return
        }
        pendingAiTaskType = taskType
        val ep = currentEpisode ?: return
        // Start foreground service to keep running in background
        val intent = Intent(this, SubtitleGeneratorService::class.java).apply {
            putExtra("episode_id", ep.id)
            putExtra("audio_url", ep.audioUrl)
            putExtra("task_type", taskType)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        bindService(intent, subtitleServiceConnection, Context.BIND_AUTO_CREATE)
    }

    private fun updateUI() {
        if (_binding == null) return
        val ep = currentEpisode ?: playbackService?.getCurrentEpisode()
        if (ep != null && currentEpisode == null) {
            currentEpisode = ep
            val idx = episodeList.indexOfFirst { it.id == ep.id }
            if (idx >= 0) currentEpisodeIndex = idx
        }
        // 更新标题
        if (currentEpisode != null) {
            binding.tvStationName.text = currentEpisode!!.title ?: "节目回放"
            // v2.4.159: Keep episode nav visibility in sync whenever the title/index changes.
            updateEpisodeNavVisibility()
            // Show broadcast date, duration
            val infoParts = mutableListOf<String>()
            if (!currentEpisode!!.broadcastAt.isNullOrBlank()) {
                infoParts.add("日期: ${currentEpisode!!.broadcastAt.take(10)}")
            }
            val dur = playbackService?.getDuration() ?: currentEpisode!!.duration
            if (dur > 0) {
                val totalMin = dur / 60000
                infoParts.add("时长: ${totalMin}分钟")
            }
            binding.tvEpisodeInfo.text = infoParts.joinToString("  |  ")
            binding.tvEpisodeInfo.visibility = if (infoParts.isNotEmpty()) View.VISIBLE else View.GONE
        } else if (currentStation != null) {
            binding.tvStationName.text = currentStation!!.name
            binding.tvEpisodeNavHint.text = " [直播] "
        }
        // 更新播放/暂停按钮
        // v2.4.47: Don't update button during user seeking (causes flicker)
        if (!isUserSeeking) {
            playbackService?.let { updatePlayPauseButton(it.isPlaying()) }
        }
        // [v2.1.5] Execute pending seek from search result
        if (pendingSeekMs > 0 && playbackService?.isPrepared() == true) {
            writeJitterLog("updateUI: executing pending seek to $pendingSeekMs ms")
            // v2.4.41: Use seek lock
            seekTargetPositionMs = pendingSeekMs
            lastDisplayedPositionMs = pendingSeekMs
            isUserSeeking = true
            consecutiveBackwardJumps = 0
            playbackService?.seekTo(pendingSeekMs)
            pendingSeekMs = -1L
            window.decorView.removeCallbacks(resetSeekRunnable)
            window.decorView.postDelayed(resetSeekRunnable, 5000L)
        }
        // 同步seekbar位置
        if (playbackService?.isPrepared() == true) {
            val svcPos = playbackService?.getCurrentPosition() ?: 0L
            val svcDur = playbackService?.getDuration() ?: -1L
            // v2.4.42: CRITICAL FIX - updateUI was bypassing the jitter guard!
            // Old code read svcPos directly and overwrote lastDisplayedPositionMs,
            // which fought with the Seek Position Lock in onPositionChanged.
            // This was THE root cause of seek jitter that was "never fixed".
            //
            // Fix: When isUserSeeking or in stabilization, DON'T read svcPos.
            // Use lastDisplayedPositionMs (which was set by performSeek or jitter guard).
            val now = System.currentTimeMillis()
            val inStabilization = (now - jitterSyncTimeMs) < jitterStabilizeMs
            if (!isUserSeeking && !inStabilization && svcPos > 0 && svcPos >= lastDisplayedPositionMs - 2000) {
                // Normal case: accept forward progress from service
                lastDisplayedPositionMs = svcPos
            } else if (isUserSeeking || inStabilization) {
                // v2.4.45: Log when updateUI is holding (diagnosing jitter)
                val delta = svcPos - lastDisplayedPositionMs
                if (kotlin.math.abs(delta) > 3000) {
                    writeJitterLog(" updateUI HOLD: isUserSeeking=$isUserSeeking, stab=$inStabilization, svcPos=$svcPos, displayPos=$lastDisplayedPositionMs, delta=$delta")
                }
            }
            // When isUserSeeking or in stabilization: keep lastDisplayedPositionMs as-is
            // (it was already set to the seek target or jitter baseline)
            val isPlaying = playbackService?.isPlaying() ?: false
            val displayPos = lastDisplayedPositionMs
            if (displayPos > 0 || !isPlaying) {
                if (displayPos > 0) {
                    binding.seekBar.max = if (svcDur > 0) svcDur.toInt() else binding.seekBar.max
                    binding.seekBar.progress = displayPos.toInt()
                    binding.tvCurrentTime.text = "${formatTime(displayPos.toInt())} / ${if (svcDur > 0) formatTime(svcDur.toInt()) else "--:--"}"
                }
            }
            // v2.4.47: Don't update tvLiveIndicator during seeking (causes flicker)
            if (!isUserSeeking) {
                binding.tvLiveIndicator.text = if (playbackService?.isPlaying() == true) "播放中" else "已暂停"
                binding.tvLiveIndicator.visibility = View.VISIBLE
            }
        }
        // Show playback progress percentage in the middle (tv_ai_progress)
        if (playbackService?.isPrepared() == true) {
            val svcPos = playbackService?.getCurrentPosition() ?: 0L
            val svcDur = playbackService?.getDuration() ?: -1L
            if (svcDur > 0) {
                val pct = (svcPos * 100 / svcDur).toInt()
                binding.tvAiProgress.text = "${pct}%"
                binding.tvAiProgress.visibility = View.VISIBLE
            }
        }
        // 更新缓存URL显示
        if (currentEpisode != null) {
            val cacheFileName = extractCacheFileName(currentEpisode!!.audioUrl ?: "")
            binding.tvNetworkUrl.text = "网络: ${currentEpisode!!.audioUrl}"
            binding.tvNetworkUrl.visibility = View.VISIBLE
            binding.tvCacheUrl.text = "本地缓存: ${com.radio.app.RadioApplication.getEpisodesCacheDir(this).absolutePath}/$cacheFileName"
            binding.tvCacheUrl.visibility = View.VISIBLE
        }
        // 更新缓存进度
        if (playbackService?.isLive() == true) {
            binding.layoutCacheRow.visibility = View.GONE
        }
    }

    private fun playEpisodeAtIndex(index: Int) {
        if (index < 0 || index >= episodeList.size) {
            writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] playEpisodeAtIndex: INVALID index=$index, episodeList.size=${episodeList.size}")
            return
        }
        writeJitterLog(" playEpisodeAtIndex: START, index=$index, episodeList.size=${episodeList.size}")
        writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] playEpisodeAtIndex: START, index=$index, episodeList.size=${episodeList.size}")
        if (playbackService == null) {
            writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] playEpisodeAtIndex: ERROR - playbackService is null, cannot switch episode")
            Toast.makeText(this, "播放服务未连接，无法切换", Toast.LENGTH_SHORT).show()
            return
        }
        // v3.2.67: 切换节目时保留分段任务继续在后台运行，不再取消分析器/清除进度。
        // 旧任务的界面脱离与新节目界面的恢复由切换入口（episodeChangedReceiver /
        // onEpisodeChanged）统一处理，完成时按任务所属节目收尾（见完成门控分支）。
        if (segmentProcessing) {
            writeJitterLog(" playEpisodeAtIndex: KEEP segment task ${segmentTaskEpisodeId} running in background (oldEpisode=${segmentTaskEpisodeId}, index=$index)")
        }
        var targetIdx = index
        var targetEpisode = episodeList[targetIdx]
        writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] playEpisodeAtIndex: targetEpisode title=${targetEpisode.title}, id=${targetEpisode.id}, audioUrl=${targetEpisode.audioUrl}")
        val settings = AppSettings.getInstance(this)
        // 跳过不喜欢的节目（最多跳过10个，避免死循环）
        var skipCount = 0
        while (skipCount < 10) {
            if (!settings.isDisliked(targetEpisode.id) && !settings.isDislikedByTitle(targetEpisode.stationId, targetEpisode.title)) {
                break
            }
            skipCount++
            // 向前或向后继续找
            targetIdx = if (index > currentEpisodeIndex) targetIdx + 1 else targetIdx - 1
            if (targetIdx < 0 || targetIdx >= episodeList.size) {
                Toast.makeText(this, "附近没有非不喜欢的节目了", Toast.LENGTH_SHORT).show()
                return
            }
            targetEpisode = episodeList[targetIdx]
        }
        // Issue 5 Fix: Toast 即时反馈，让用户知道点击已生效
        Toast.makeText(this, "切换到: ${targetEpisode.title}", Toast.LENGTH_SHORT).show()
        currentEpisodeIndex = targetIdx
        currentEpisode = targetEpisode
        // v3.2.67: 手动切换节目也刷新分段 UI 归属（幂等，广播路径会再次同步）。
        syncSegmentUiForCurrentEpisode()
        // v2.4.159: Refresh episode nav buttons immediately when switching episodes.
        updateEpisodeNavVisibility()
        // Issue 10 Fix 2: clear old subtitles when switching episodes
        clearSubtitles()
        saveLastEpisode()
        // v3.1.146-fix: 提前载入真实分段信息，彻底解决播放时使用模拟分段（15分钟固定跳转）的问题
        // 在调用playEpisode前，从数据库加载真实分段数据并附加到targetEpisode上
        // 这样service设置currentEpisode时，voiceSegments已包含真实数据
        val dbSegments = try {
            com.radio.app.database.RadioDatabaseHelper.getInstance(this).getVoiceSegments(targetEpisode.id)
        } catch (e: Exception) {
            writeJitterLog(" playEpisodeAtIndex: getVoiceSegments异常 ${e.message}")
            emptyList()
        }
        if (dbSegments.isNotEmpty()) {
            targetEpisode = targetEpisode.copy(voiceSegments = dbSegments)
            currentEpisode = targetEpisode
            writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] playEpisodeAtIndex: preloaded ${dbSegments.size} real segments from DB for ${targetEpisode.id}")
            writeJitterLog(" playEpisodeAtIndex: 提前载入${dbSegments.size}个真实分段")
        } else {
            writeJitterLog(" playEpisodeAtIndex: 数据库无真实分段，后续使用模拟分段")
        }
        writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] playEpisodeAtIndex: BEFORE playEpisode - target=${targetEpisode.title}, id=${targetEpisode.id}, url=${targetEpisode.audioUrl}")
        val beforeEpisode = playbackService?.getCurrentEpisode()
        writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] playEpisodeAtIndex: BEFORE - service current=${beforeEpisode?.title} (id=${beforeEpisode?.id})")
        playbackService?.playEpisode(targetEpisode, false)
        // Issue 5 Fix: 立即验证切换是否生效（不依赖延迟）
        val immediateAfter = playbackService?.getCurrentEpisode()
        writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] playEpisodeAtIndex: IMMEDIATE AFTER - service=${immediateAfter?.title} (id=${immediateAfter?.id}), target=${targetEpisode.title}, match=${targetEpisode.id == immediateAfter?.id}")
        if (targetEpisode.id != immediateAfter?.id) {
            writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] playEpisodeAtIndex: WARNING - service episode did NOT change! before=${beforeEpisode?.id}, after=${immediateAfter?.id}, target=${targetEpisode.id}")
        }
        // Issue 5 Fix: 延迟校验（500ms）确认切换是否真正生效
        Handler(Looper.getMainLooper()).postDelayed({
            val verifyEpisode = playbackService?.getCurrentEpisode()
            writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] playEpisodeAtIndex: DELAYED VERIFY (500ms) - service=${verifyEpisode?.title} (id=${verifyEpisode?.id}), target=${targetEpisode.title} (id=${targetEpisode.id}), match=${targetEpisode.id == verifyEpisode?.id}")
        }, 500)
        // Issue 5 Fix: 再延迟2秒做最终校验
        Handler(Looper.getMainLooper()).postDelayed({
            val finalEpisode = playbackService?.getCurrentEpisode()
            writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] playEpisodeAtIndex: FINAL VERIFY (2s) - service=${finalEpisode?.title} (id=${finalEpisode?.id}), target=${targetEpisode.title} (id=${targetEpisode.id}), match=${targetEpisode.id == finalEpisode?.id}")
        }, 2000)
        // Issue 4: 切歌后刷新节目列表适配器，使高亮跟随当前播放节目
        episodeListAdapter?.let { adapter ->
            adapter.currentlyPlayingId = targetEpisode.id
            adapter.notifyDataSetChanged()
            writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] playEpisodeAtIndex: refreshed adapter, currentlyPlayingId=${adapter.currentlyPlayingId}")
        }
        // v2.4.160: Load DB segments first; only generate simulated if DB has none.
        ensureSegmentsForCurrentEpisode()
        updateUI()
        setupPreCacheList()
        // v3.1.117: 记录播放历史 - 先保存旧节目位置，再记录新节目
        val oldId = beforeEpisode?.id
        if (oldId != null && oldId != targetEpisode.id) {
            val oldPos = playbackService?.getCurrentPosition() ?: 0L
            PlayHistoryUtils.updatePosition(this, oldId, oldPos)
        }
        val targetSavedPos = com.radio.app.activities.PlayerActivity.Companion.getSavedPositionForEpisode(this, targetEpisode.id ?: "")
        PlayHistoryUtils.recordHistory(this, targetEpisode, if (targetSavedPos > 0) targetSavedPos else 0L)
        writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] playEpisodeAtIndex: DONE, switched to ${targetEpisode.title}, index=$currentEpisodeIndex")
    }

    // Issue 6 & 11: 弹出当前节目列表对话框。高亮正在播放的节目（Issue 6），点击任意节目通过
    // playEpisodeAtIndex 切换播放并关闭对话框（Issue 11，修复点击切换失效的回归）。
    // v3.1.146-fix: 提前载入真实分段数，显示在节目列表中，彻底解决15分钟固定跳转问题
    private fun showEpisodeListDialog() {
        if (episodeList.isEmpty()) {
            Toast.makeText(this, "没有可显示的节目列表", Toast.LENGTH_SHORT).show()
            return
        }
        writeJitterLog("showEpisodeListDialog: START, episodeList.size=${episodeList.size}, currentEpisodeIndex=$currentEpisodeIndex, currentEpisodeId=${currentEpisode?.id}")
        writeEpisodeLog("showEpisodeListDialog: START, episodeList.size=${episodeList.size}, currentEpisodeIndex=$currentEpisodeIndex, currentEpisodeId=${currentEpisode?.id}")
        val currentId = currentEpisode?.id ?: playbackService?.getCurrentEpisode()?.id
        // 确保当前索引与正在播放的节目一致
        val actualIdx = episodeList.indexOfFirst { it.id == currentId }
        if (actualIdx >= 0) currentEpisodeIndex = actualIdx

        // v3.1.146-fix: 提前从数据库载入所有节目的真实分段数，用于列表显示
        // v3.1.168-fix: 优先查segment_analysis_info表，再查voiceSegments表，最后回退episode_info
        val dbHelper = com.radio.app.database.RadioDatabaseHelper.getInstance(this)
        val segmentCountMap = HashMap<String, Int>()
        for (ep in episodeList) {
            if (ep.id.isNotBlank()) {
                var count = 0
                // 1. segment_analysis_info表（分段完成后一定有值）
                val analysis = dbHelper.getSegmentAnalysisInfo(ep.id)
                if (analysis != null && analysis.segmentCount > 0) {
                    count = analysis.segmentCount
                } else {
                    // 2. voice_segments_ai表（真实分段数）
                    val segs = dbHelper.getVoiceSegments(ep.id)
                    val realSegs = segs.filter { !it.isSimulated }
                    if (realSegs.isNotEmpty()) {
                        count = realSegs.size
                    } else {
                        // 3. episode_info.segment_count
                        count = dbHelper.getEpisodeSegmentCount(ep.id)
                    }
                }
                if (count > 0) segmentCountMap[ep.id] = count
            }
        }
        writeJitterLog("showEpisodeListDialog: preloaded ${segmentCountMap.size} real segment counts from DB")

        val recyclerView = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@PlayerActivity)
            setHasFixedSize(true)
            val pad = (12 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            // 限制最大高度，长列表时内部滚动，避免对话框超出屏幕
            val maxHeight = (resources.displayMetrics.heightPixels * 0.7).toInt()
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxHeight)
        }
        val listAdapter = EpisodeListAdapter(episodeList, currentId, segmentCountMap)
        // Issue 4: 持有适配器引用，切歌后可刷新高亮
        episodeListAdapter = listAdapter
        writeEpisodeLog("showEpisodeListDialog: creating adapter with currentId=$currentId, episodeList.size=${episodeList.size}")
        writeJitterLog("showEpisodeListDialog: adapter created, currentlyPlayingId=${currentEpisode?.id}")
        writeEpisodeLog("showEpisodeListDialog: adapter created, currentlyPlayingId=${currentEpisode?.id}, listAdapter.currentlyPlayingId=$currentId")
        listAdapter.onItemClicked = { position ->
            writeEpisodeLog("showEpisodeListDialog: onItemClicked position=$position, episode=${episodeList.getOrNull(position)?.title}")
            if (position in episodeList.indices) {
                val episode = episodeList[position]
                writeJitterLog("showEpisodeListDialog: episode clicked at position=$position, episode=${episode.title}, id=${episode.id}")
                writeEpisodeLog("showEpisodeListDialog: episode clicked at position=$position, episode=${episode.title}, id=${episode.id}")
                writeJitterLog("showEpisodeListDialog: calling playEpisodeAtIndex($position)")
                writeEpisodeLog("showEpisodeListDialog: calling playEpisodeAtIndex($position)")
                playEpisodeAtIndex(position)
            }
        }
        recyclerView.adapter = listAdapter

        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("节目列表 (${episodeList.size})")
            .setView(recyclerView)
            .setNegativeButton("关闭", null)
            .create()
        listAdapter.onDismiss = { dialog.dismiss() }

        // 滚动到当前播放项，便于用户定位
        if (currentEpisodeIndex in episodeList.indices) {
            recyclerView.post {
                (recyclerView.layoutManager as? LinearLayoutManager)
                    ?.scrollToPositionWithOffset(currentEpisodeIndex, 0)
            }
        }
        writeEpisodeLog("showEpisodeListDialog: showing dialog with ${episodeList.size} episodes, currentEpisodeIndex=$currentEpisodeIndex, currentId=$currentId")
        dialog.show()
    }

    // v3.1.117: 播放历史弹窗
    private fun showHistoryDialog() {
        val historyList = PlayHistoryUtils.getHistory(this)
        if (historyList.isEmpty()) {
            Toast.makeText(this, "暂无播放历史", Toast.LENGTH_SHORT).show()
            return
        }
        writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] showHistoryDialog: historyList.size=${historyList.size}")

        val recyclerView = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@PlayerActivity)
            setHasFixedSize(true)
            val pad = (12 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            val maxHeight = (resources.displayMetrics.heightPixels * 0.6).toInt()
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxHeight)
        }

        val currentId = currentEpisode?.id ?: playbackService?.getCurrentEpisode()?.id
        val adapter = HistoryListAdapter(historyList, currentId)
        adapter.onItemClicked = { position ->
            val item = historyList.getOrNull(position)
            if (item != null) {
                writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] showHistoryDialog: clicked history item pos=$position, title=${item.title}, lastPosition=${item.lastPosition}")
                // v3.1.215-fix: 从历史列表点击节目时，始终传递 item.lastPosition，
                // 不使用 playEpisodeAtIndex（不走不喜欢跳过，不使用 SharedPreferences 回退）。
                // v3.1.229-fix: 播放过程中历史 lastPosition 仅在 onPause/切换/recordHistory 时更新，
                // 可能晚于服务端实时保存在的 playback_positions prefs。因此取"历史值"与"服务端实时值"
                // 中较新者恢复，避免点击历史后载入更早的进度。同时 trustExplicitStartPos=true 防止
                // 服务层误用其它旧值覆盖最终传入的进度。
                var resumePos = item.lastPosition
                val serviceLatest = try {
                    getSharedPreferences("playback_positions", MODE_PRIVATE).getLong(item.episodeId, -1L)
                } catch (_: Exception) { -1L }
                if (serviceLatest > resumePos) {
                    writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] showHistoryDialog: 用服务端实时进度 $serviceLatest (>历史 $resumePos) 作为恢复点")
                    resumePos = serviceLatest
                }
                val foundInList = episodeList.any { it.id == item.episodeId }
                val actualEpisode = if (foundInList) {
                    episodeList.first { it.id == item.episodeId }
                } else {
                    item.toEpisode()
                }
                // 保存旧节目播放位置到历史记录
                val oldId = currentEpisode?.id
                if (oldId != null && oldId != item.episodeId) {
                    val oldPos = playbackService?.getCurrentPosition() ?: 0L
                    PlayHistoryUtils.updatePosition(this@PlayerActivity, oldId, oldPos)
                    writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] showHistoryDialog: saved old episode position, id=$oldId, pos=$oldPos")
                }
                if (playbackService == null) {
                    Toast.makeText(this, "播放服务未连接", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "切换到: ${actualEpisode.title}", Toast.LENGTH_SHORT).show()
                    // 设置 currentEpisode / currentEpisodeIndex
                    if (!foundInList) {
                        currentEpisode = actualEpisode
                        currentEpisodeIndex = -1
                    } else {
                        val idx = episodeList.indexOfFirst { it.id == item.episodeId }
                        currentEpisode = actualEpisode
                        currentEpisodeIndex = idx
                        clearSubtitles()
                    }
                    saveLastEpisode()
                    // v3.1.146-fix: 提前载入真实分段
                    val preloadedEp = try {
                        val segs = com.radio.app.database.RadioDatabaseHelper.getInstance(this).getVoiceSegments(actualEpisode.id)
                        if (segs.isNotEmpty()) actualEpisode.copy(voiceSegments = segs) else actualEpisode
                    } catch (_: Exception) { actualEpisode }
                    playbackService?.playEpisode(preloadedEp, false, resumePos, trustExplicitStartPos = true)
                    ensureSegmentsForCurrentEpisode()
                    updateUI()
                    setupPreCacheList()
                    // 记录历史（更新位置）
                    PlayHistoryUtils.recordHistory(this, actualEpisode, if (resumePos > 0) resumePos else 0L)
                }
            }
        }
        recyclerView.adapter = adapter

        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("播放历史")
            .setView(recyclerView)
            .setNegativeButton("关闭", null)
            .create()

        dialog.show()
    }

    // v3.1.135: 显示播放计划列表对话框（后续即将播放的节目）
    // v3.1.147-fix: 提前载入真实分段信息并显示分段数，彻底解决跨天跨周固定分段跳转
    private fun showScheduleDialog() {
        var scheduleList = playbackService?.getPlaybackSchedule() ?: emptyList()
        // v3.1.139: 如果播放计划为空，尝试重新构建
        if (scheduleList.isEmpty()) {
            playbackService?.rebuildPlaybackSchedule()
            scheduleList = playbackService?.getPlaybackSchedule() ?: emptyList()
        }
        // v3.1.139-fix: 不再以当前节目作为fallback——播放计划不应包含当前播放节目
        if (scheduleList.isEmpty()) {
            Toast.makeText(this, "暂无后续播放计划", Toast.LENGTH_SHORT).show()
            return
        }
        writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] showScheduleDialog: scheduleList.size=${scheduleList.size}")

        // v3.1.147-fix: 提前从数据库载入所有计划节目的真实分段数
        // v3.1.168-fix: 优先查segment_analysis_info表，再查voiceSegments表，最后回退episode_info
        val dbHelper = com.radio.app.database.RadioDatabaseHelper.getInstance(this)
        val segmentCountMap = HashMap<String, Int>()
        for (ep in scheduleList) {
            if (ep.id.isNotBlank()) {
                var count = 0
                // 1. segment_analysis_info表（分段完成后一定有值）
                val analysis = dbHelper.getSegmentAnalysisInfo(ep.id)
                if (analysis != null && analysis.segmentCount > 0) {
                    count = analysis.segmentCount
                } else {
                    // 2. voice_segments_ai表（真实分段数）
                    val segs = dbHelper.getVoiceSegments(ep.id)
                    val realSegs = segs.filter { !it.isSimulated }
                    if (realSegs.isNotEmpty()) {
                        count = realSegs.size
                    } else {
                        // 3. episode_info.segment_count
                        count = dbHelper.getEpisodeSegmentCount(ep.id)
                    }
                }
                if (count > 0) segmentCountMap[ep.id] = count
            }
        }
        writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] showScheduleDialog: preloaded ${segmentCountMap.size} real segment counts from DB")

        val recyclerView = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@PlayerActivity)
            setHasFixedSize(true)
            val pad = (12 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            val maxHeight = (resources.displayMetrics.heightPixels * 0.6).toInt()
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxHeight)
        }

        val currentId = currentEpisode?.id ?: playbackService?.getCurrentEpisode()?.id
        val adapter = PlaybackScheduleListAdapter(scheduleList, currentId, segmentCountMap)
        adapter.onItemClicked = { position ->
            val item = scheduleList.getOrNull(position)
            if (item != null) {
                writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] showScheduleDialog: clicked item pos=$position, title=${item.title}")
                // v3.1.147-fix: 提前载入真实分段数据，避免使用模拟分段
                val preloadedEp = try {
                    val segs = dbHelper.getVoiceSegments(item.id)
                    if (segs.isNotEmpty()) {
                        writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] showScheduleDialog: preloaded ${segs.size} real segments for ${item.id}")
                        item.copy(voiceSegments = segs)
                    } else item
                } catch (_: Exception) { item }
                val episode = preloadedEp
                // 直接通过 service 播放
                if (playbackService == null) {
                    Toast.makeText(this, "播放服务未连接", Toast.LENGTH_SHORT).show()
                } else {
                    // 保存旧节目播放位置到历史记录
                    val oldId = currentEpisode?.id
                    val oldPos = playbackService?.getCurrentPosition() ?: 0L
                    // v3.2.93: 延播节目不写播放进度（历史保留）
                    if (oldId != null && playbackService?.isDelayPlayActive() != true) {
                        dbHelper.savePlayProgress(com.radio.app.models.PlayProgress(episodeId = oldId, progress = oldPos, recordedAt = System.currentTimeMillis()))
                        writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] showScheduleDialog: saved old episode position, id=$oldId, pos=$oldPos")
                    }
                    Toast.makeText(this, "切换到: ${episode.title}", Toast.LENGTH_SHORT).show()
                    currentEpisode = episode
                    currentEpisodeIndex = -1
                    saveLastEpisode()
                    // v3.1.147-fix: 使用已载入真实分段的episode
                    playbackService?.playEpisode(episode, false)
                    ensureSegmentsForCurrentEpisode()
                    updateUI()
                    setupPreCacheList()
                }
            }
        }
        recyclerView.adapter = adapter

        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("播放计划")
            .setView(recyclerView)
            .setNegativeButton("关闭", null)
            .create()

        dialog.show()
    }

    // 播放计划列表适配器
    // v3.1.147-fix: 添加segmentCountMap参数，显示数据库中的真实分段数
    inner class PlaybackScheduleListAdapter(
        private val scheduleItems: List<Episode>,
        var currentlyPlayingId: String?,
        private val segmentCountMap: Map<String, Int> = emptyMap()
    ) : RecyclerView.Adapter<PlaybackScheduleListAdapter.ViewHolder>() {
        var onItemClicked: ((Int) -> Unit)? = null
        private val timeFormat = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
        // v3.1.139: 增加日期格式，用于显示节目日期
        private val dateFormat = java.text.SimpleDateFormat("MM/dd", java.util.Locale.getDefault())
        private val dateTimeFormat = java.text.SimpleDateFormat("MM/dd HH:mm", java.util.Locale.getDefault())

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_schedule, parent, false)
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = scheduleItems[position]
            val episodeId = item.id ?: ""
            val isPlaying = episodeId == currentlyPlayingId

            // 节目序号
            holder.tvIndex.text = "${position + 1}."
            // 节目标题
            holder.tvTitle.text = item.title
            // 播放时间（含日期）
            // v3.1.139: 增加日期显示，让用户知道节目具体是哪一天
            val timeStr = if (item.startTime > 0) {
                dateTimeFormat.format(java.util.Date(item.startTime))
            } else {
                val rawDate = item.broadcastAt?.take(16)
                if (rawDate != null && rawDate.length >= 10) {
                    // broadcastAt格式如"2024-12-18T09:30"，提取日期和时分
                    try {
                        val datePart = rawDate.take(10) // "2024-12-18"
                        val timePart = rawDate.substring(11, 16) // "09:30"
                        val parsedDate = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault()).parse(datePart)
                        if (parsedDate != null) {
                            dateFormat.format(parsedDate) + " " + timePart
                        } else {
                            rawDate
                        }
                    } catch (_: Exception) {
                        rawDate
                    }
                } else {
                    "未知时间"
                }
            }
            holder.tvTime.text = timeStr

            // v3.1.147-fix: 显示真实分段数
            val segmentCount = segmentCountMap[episodeId] ?: 0
            if (segmentCount > 0) {
                holder.tvDesc.text = "${segmentCount}个片段"
                holder.tvDesc.visibility = View.VISIBLE
            } else {
                holder.tvDesc.visibility = View.GONE
            }

            // 当前播放项背景高亮
            val ctx = holder.itemView.context
            val typedArray = ctx.obtainStyledAttributes(intArrayOf(android.R.attr.colorBackground, android.R.attr.textColorPrimary, android.R.attr.textColorSecondary))
            val bgColor = typedArray.getColor(0, android.graphics.Color.TRANSPARENT)
            val primaryTxtColor = typedArray.getColor(1, android.graphics.Color.BLACK)
            val secondaryTxtColor = typedArray.getColor(2, android.graphics.Color.GRAY)
            typedArray.recycle()
            if (isPlaying) {
                holder.itemView.setBackgroundColor(0x33000000.toInt())
                holder.tvTitle.setTextColor(primaryTxtColor)
                holder.tvTime.setTextColor(secondaryTxtColor)
                holder.tvIndex.setTextColor(primaryTxtColor)
            } else {
                holder.itemView.setBackgroundColor(android.graphics.Color.TRANSPARENT)
                holder.tvTitle.setTextColor(primaryTxtColor)
                holder.tvTime.setTextColor(secondaryTxtColor)
                holder.tvIndex.setTextColor(primaryTxtColor)
            }

            holder.itemView.setOnClickListener {
                onItemClicked?.invoke(position)
            }
        }

        override fun getItemCount(): Int = scheduleItems.size

        inner class ViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            val tvIndex: TextView = itemView.findViewById(R.id.tv_index)
            val tvTitle: TextView = itemView.findViewById(R.id.tv_title)
            val tvTime: TextView = itemView.findViewById(R.id.tv_time)
            // v3.1.147-fix: 分段数显示
            val tvDesc: TextView = itemView.findViewById(R.id.tv_desc)
        }
    }

    // 历史列表适配器
    inner class HistoryListAdapter(
        private val historyItems: List<PlayHistoryUtils.HistoryItem>,
        var currentlyPlayingId: String?
    ) : RecyclerView.Adapter<HistoryListAdapter.ViewHolder>() {
        var onItemClicked: ((Int) -> Unit)? = null

        private val dateIn = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.getDefault())
        private val dateOut = java.text.SimpleDateFormat("MM/dd", java.util.Locale.getDefault())

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_history, parent, false)
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = historyItems[position]
            val isPlaying = item.episodeId == currentlyPlayingId

            // 日期
            holder.tvDate.text = try {
                dateIn.parse(item.broadcastAt)?.let { dateOut.format(it) } ?: item.broadcastAt
            } catch (_: Exception) {
                item.broadcastAt
            }

            // 标题
            holder.tvTitle.text = if (isPlaying) "▶ ${item.title}" else item.title

            // 电台名
            holder.tvStation.text = item.stationName

            // 最后播放位置
            // Episode.duration 单位是秒（API中 (endTime-beginTime)/1000），需 /60 转为分钟
            // v3.1.119: 预缓存已将节目时长入库，若duration为0则从数据库获取
            var totalSec = item.duration
            if (totalSec <= 0) {
                try {
                    val dbEp = RadioDatabaseHelper.getInstance(holder.itemView.context).getEpisodeInfo(item.episodeId)
                    if (dbEp != null && dbEp.duration > 0) {
                        totalSec = dbEp.duration
                    }
                } catch (_: Exception) {}
            }
            if (totalSec <= 0) {
                holder.tvPosition.text = "未知时长"
            } else {
                val totalMin = totalSec / 60
                if (item.lastPosition <= 0) {
                    holder.tvPosition.text = "0:00 / ${totalMin}分钟"
                } else {
                    val posMin = item.lastPosition / 60000
                    val posSec = (item.lastPosition % 60000) / 1000
                    holder.tvPosition.text = "${posMin}:${String.format("%02d", posSec)} / ${totalMin}分钟"
                }
            }

            val ctx = holder.itemView.context
            val accentColor = resolveThemeColor(ctx, android.R.attr.colorPrimary)
            val titleColor = resolveThemeColor(ctx, com.radio.app.R.attr.appTextPrimary)

            if (isPlaying) {
                val tint = Color.argb(180, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
                holder.itemView.setBackgroundColor(tint)
                val density = ctx.resources.displayMetrics.density
                holder.itemView.setPadding((3 * density).toInt(), holder.itemView.paddingTop,
                    holder.itemView.paddingEnd, holder.itemView.paddingBottom)
                holder.tvTitle.setTypeface(null, android.graphics.Typeface.BOLD)
                holder.tvTitle.setTextColor(accentColor)
                holder.btnPlay.setImageResource(android.R.drawable.ic_media_pause)
                holder.btnPlay.setColorFilter(accentColor)
            } else {
                holder.itemView.background = holder.originalBackground
                val density = ctx.resources.displayMetrics.density
                holder.itemView.setPadding((4 * density).toInt(), holder.itemView.paddingTop,
                    holder.itemView.paddingEnd, holder.itemView.paddingBottom)
                holder.tvTitle.setTypeface(null, android.graphics.Typeface.NORMAL)
                holder.tvTitle.setTextColor(titleColor)
                holder.btnPlay.setImageResource(R.drawable.ic_play)
                holder.btnPlay.clearColorFilter()
            }

            holder.itemView.setOnClickListener {
                val clickPos = holder.bindingAdapterPosition
                if (clickPos >= 0 && clickPos < historyItems.size) {
                    onItemClicked?.invoke(clickPos)
                }
                // 找到 dialog 并关闭
                var parent = holder.itemView.parent
                while (parent != null) {
                    if (parent is androidx.appcompat.app.AlertDialog) {
                        parent.dismiss()
                        break
                    }
                    parent = (parent as? View)?.parent
                }
            }
        }

        override fun getItemCount(): Int = historyItems.size

        inner class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val tvDate: TextView = view.findViewById(R.id.tv_history_date)
            val tvTitle: TextView = view.findViewById(R.id.tv_history_title)
            val tvStation: TextView = view.findViewById(R.id.tv_history_station)
            val tvPosition: TextView = view.findViewById(R.id.tv_history_position)
            val btnPlay: ImageView = view.findViewById(R.id.btn_history_play)
            val originalBackground: android.graphics.drawable.Drawable? = view.background
        }
    }

    // 解析主题属性对应的颜色（兼容直接颜色值与颜色资源引用）
    private fun resolveThemeColor(context: Context, attrId: Int): Int {
        val tv = android.util.TypedValue()
        if (!context.theme.resolveAttribute(attrId, tv, true)) return Color.BLACK
        return if (tv.type >= android.util.TypedValue.TYPE_FIRST_COLOR_INT &&
            tv.type <= android.util.TypedValue.TYPE_LAST_COLOR_INT) {
            tv.data
        } else if (tv.resourceId != 0) {
            ContextCompat.getColor(context, tv.resourceId)
        } else {
            Color.BLACK
        }
    }

    // Issue 6: 节目列表适配器，高亮当前正在播放的节目
    // 高亮方式：背景色 + "正在播放" 标签 + 加粗标题 + 播放按钮变为暂停图标
    // v3.1.146-fix: 添加 segmentCountMap 参数，显示数据库中的真实分段数
    inner class EpisodeListAdapter(
        private val episodes: List<Episode>,
        // Issue 4: 改为 var 以便切歌后更新高亮的当前播放项
        var currentlyPlayingId: String?,
        private val segmentCountMap: Map<String, Int> = emptyMap()
    ) : RecyclerView.Adapter<EpisodeListAdapter.ViewHolder>() {
        var onItemClicked: ((Int) -> Unit)? = null
        var onDismiss: (() -> Unit)? = null

        private val dateIn = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.getDefault())
        private val dateOut = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_episode, parent, false)
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val episode = episodes[position]
            // Issue 4 Fix: 同时匹配 episode ID 和基于 title 的匹配（跨天同一节目也能高亮）
            val isPlaying = episode.id == currentlyPlayingId ||
                (currentlyPlayingId.isNullOrEmpty() && currentEpisode?.title == episode.title) ||
                (currentEpisode != null && episode.title != null &&
                 currentEpisode?.title == episode.title &&
                 currentEpisode?.stationId == episode.stationId)
            writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] onBindViewHolder: pos=$position, title=${episode.title}, id=${episode.id}, isPlaying=$isPlaying, currentlyPlayingId=$currentlyPlayingId")

            holder.tvTitle.text = if (isPlaying) "▶ ${episode.title}" else episode.title
            holder.tvTime.text = try {
                dateIn.parse(episode.broadcastAt)?.let { dateOut.format(it) } ?: episode.broadcastAt
            } catch (_: Exception) {
                episode.broadcastAt
            }
            val durationMin = episode.duration / 60
            // v3.1.146-fix: 优先使用数据库中的真实分段数，仅当episode已加载voiceSegments时使用其size
            val segments = if (episode.voiceSegments.isNotEmpty()) {
                episode.voiceSegments.size
            } else {
                segmentCountMap[episode.id] ?: 0
            }
            holder.tvDescription.text = "${durationMin}分钟 · ${segments}片段"

            val ctx = holder.itemView.context
            val accentColor = resolveThemeColor(ctx, android.R.attr.colorPrimary)
            val titleColor = resolveThemeColor(ctx, com.radio.app.R.attr.appTextPrimary)

            if (isPlaying) {
                // Issue 4 Fix: 大幅提高高亮可见度——alpha从60提高到180，添加左侧色条
                val tint = Color.argb(180, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
                holder.itemView.setBackgroundColor(tint)
                // 左侧添加3dp宽的强调色条（通过padding+background实现）
                val density = ctx.resources.displayMetrics.density
                holder.itemView.setPadding((3 * density).toInt(), holder.itemView.paddingTop,
                    holder.itemView.paddingEnd, holder.itemView.paddingBottom)
                holder.tvTitle.setTypeface(null, android.graphics.Typeface.BOLD)
                holder.tvTitle.setTextColor(accentColor)
                holder.tvPlayingIndicator.text = "正在播放"
                holder.tvPlayingIndicator.setTextColor(accentColor)
                holder.tvPlayingIndicator.visibility = View.VISIBLE
                holder.btnPlay.setImageResource(android.R.drawable.ic_media_pause)
                holder.btnPlay.setColorFilter(accentColor)
                writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] onBindViewHolder: HIGHLIGHT pos=$position title=${episode.title}, alpha=180, accentColor=$accentColor")
            } else {
                holder.itemView.background = holder.originalBackground
                val density = ctx.resources.displayMetrics.density
                holder.itemView.setPadding((4 * density).toInt(), holder.itemView.paddingTop,
                    holder.itemView.paddingEnd, holder.itemView.paddingBottom)
                holder.tvTitle.setTypeface(null, android.graphics.Typeface.NORMAL)
                holder.tvTitle.setTextColor(titleColor)
                holder.tvPlayingIndicator.visibility = View.GONE
                holder.btnPlay.setImageResource(R.drawable.ic_play)
                holder.btnPlay.clearColorFilter()
            }

            // Issue 5 Fix: 使用 bindingAdapterPosition 替代 position，确保点击位置准确
            holder.itemView.setOnClickListener {
                val clickPos = holder.bindingAdapterPosition
                writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] onItemClick: bindingAdapterPosition=$clickPos, position=$position, title=${episodes.getOrNull(clickPos)?.title}")
                if (clickPos >= 0 && clickPos < episodes.size) {
                    onItemClicked?.invoke(clickPos)
                }
                onDismiss?.invoke()
            }
        }

        override fun getItemCount(): Int = episodes.size

        inner class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val tvTime: TextView = view.findViewById(R.id.tv_time)
            val tvTitle: TextView = view.findViewById(R.id.tv_title)
            val tvDescription: TextView = view.findViewById(R.id.tv_description)
            // 复用缓存指示位作为 "正在播放" 标签展示位
            val tvPlayingIndicator: TextView = view.findViewById(R.id.tv_cached_indicator)
            // Issue 6 Fix: 引用播放按钮，高亮时切换为暂停图标
            val btnPlay: ImageView = view.findViewById(R.id.btn_play)
            // Issue 6 Fix: 保存原始背景，用于在非播放项上恢复 selectableItemBackground
            val originalBackground: android.graphics.drawable.Drawable? = view.background
        }
    }

    private fun updatePlayPauseButton(isPlaying: Boolean) {
        if (_binding == null) return
        binding.btnPlayPause.setImageResource(
            if (isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        )
    }

    private fun formatTime(millis: Int): String {
        // v2.4.91: Support hours for content longer than 60 minutes
        val seconds = millis / 1000
        val hours = seconds / 3600
        val minutes = (seconds % 3600) / 60
        val secs = seconds % 60
        return if (hours > 0) {
            String.format("%d:%02d:%02d", hours, minutes, secs)
        } else {
            String.format("%02d:%02d", minutes, secs)
        }
    }

    private fun getCurrentAiModelLabel(): String {
        val settings = AppSettings.getInstance(this)
        return when (settings.safeAiModel()) {
            AppSettings.AI_MODEL_WENXIN -> "文心一言"
            AppSettings.AI_MODEL_DEEPSEEK -> "DeepSeek"
            AppSettings.AI_MODEL_QWEN -> "通义千问"
            AppSettings.AI_MODEL_FUNASR -> "FunASR"
            AppSettings.AI_MODEL_WHISPER -> "Whisper"
            AppSettings.AI_MODEL_JIU_AI_TING -> "就AI听"
            AppSettings.AI_MODEL_MNN_LLM -> "阿里MNN-LLM"
            else -> settings.safeAiModel()
        }
    }

    private fun getCurrentAsrLabel(): String {
        val settings = AppSettings.getInstance(this)
        return when (settings.safeAsrProvider()) {
            AppSettings.ASR_BAIDU -> "百度ASR"
            AppSettings.ASR_FUNASR -> "FunASR"
            AppSettings.ASR_WHISPER -> "Whisper"
            AppSettings.ASR_VOSK -> "Vosk离线"
            else -> settings.safeAsrProvider()
        }
    }

    // [v2.4.6] Get detailed ASR label including specific model name (e.g., "Whisper Tiny" instead of "Whisper")
    private fun getDetailedAsrLabel(): String {
        val settings = AppSettings.getInstance(this)
        val provider = settings.safeAsrProvider()
        // [v2.4.6] If we already have a lastReportedModelName set by subtitle service, use it
        if (lastReportedModelName.isNotBlank()) {
            return lastReportedModelName
        }
        return when {
            provider == AppSettings.ASR_WHISPER || provider == "whisper-local" -> {
                val modelDir = settings.whisperModelDir
                if (modelDir.isNotBlank()) {
                    val friendlyName = getFriendlyModelName(modelDir)
                    if (friendlyName.startsWith("Whisper ")) friendlyName
                    else "Whisper $friendlyName"
                } else "Whisper"
            }
            provider == AppSettings.ASR_VOSK -> {
                val modelDir = settings.voskModelDir
                if (modelDir.isNotBlank()) getFriendlyModelName(modelDir)
                else "Vosk离线"
            }
            provider == AppSettings.ASR_BAIDU -> "百度ASR"
            provider == AppSettings.ASR_FUNASR -> "FunASR"
            else -> provider
        }
    }

    // [v2.4.6] Format model path/dir to friendly name
    private fun getFriendlyModelName(path: String): String {
        val name = File(path).name.lowercase()
        return when {
            name.contains("tiny") -> "Whisper Tiny"
            name.contains("base") -> "Whisper Base"
            name.contains("small") && !name.contains("vosk") -> "Whisper Small"
            name.contains("medium") -> "Whisper Medium"
            name.contains("large") -> "Whisper Large"
            name.contains("vosk") && name.contains("small") -> "Vosk 小模型"
            name.contains("vosk") && name.contains("large") -> "Vosk 大模型"
            name.contains("vosk") -> "Vosk 模型"
            else -> name.replace(".bin", "").replace("ggml-", "Whisper ").replace("vosk-model-", "Vosk ")
                .split("-").joinToString(" ") { it.replaceFirstChar { c -> if (c.isLowerCase()) c.titlecase() else c.toString() } }
        }
    }

    // [v2.0.67] Issue 6: Format raw model directory name into a user-readable label.
    private fun formatModelName(rawName: String): String {
        if (rawName.isBlank()) return getDetailedAsrLabel()
        // [v2.4.3] If the name already looks like a friendly name, return as-is
        // (SubtitleGeneratorService now sends "Whisper Tiny", "Whisper Base", etc.)
        if (rawName.startsWith("Whisper ") || rawName.startsWith("Vosk ")) {
            return rawName
        }
        return when {
            // Vosk models: check specific patterns first
            rawName.contains("small-cn", ignoreCase = true) -> "Vosk中文小模型"
            rawName.contains("cn-0.22", ignoreCase = true) -> "Vosk中文大模型"
            rawName.contains("small-en", ignoreCase = true) -> "Vosk英文小模型"
            rawName.contains("en-us-0.22-lgraph", ignoreCase = true) -> "Vosk英文中模型"
            rawName.contains("en-us-0.22", ignoreCase = true) -> "Vosk英文大模型"
            // Whisper models by filename
            rawName.contains("tiny", ignoreCase = true) -> "Whisper Tiny"
            rawName.contains("base", ignoreCase = true) -> "Whisper Base"
            rawName.contains("medium", ignoreCase = true) -> "Whisper Medium"
            rawName.contains("large", ignoreCase = true) -> "Whisper Large"
            rawName.contains("small", ignoreCase = true) -> "Whisper Small"
            rawName.contains("vosk", ignoreCase = true) -> "Vosk模型"
            rawName.contains("whisper", ignoreCase = true) -> "Whisper"
            else -> rawName
        }
    }

    // [v2.4.31] Build the subtitle title string, appending total processing time (总耗时) and
    // speed ratio (倍率 = audio_duration / processing_time) after the engine name.
    // Example output: "字幕  生成所用引擎：Whisper Tiny (总耗时: 238s, 倍率: 1.1x)"
    // If processing time is unknown (0), only the engine name is shown.
    private fun formatSubtitleTitle(engineName: String?, processingTimeMs: Long, audioDurationMs: Long): String {
        if (engineName.isNullOrBlank()) return "字幕"
        var title = "字幕  生成所用引擎：$engineName"
        if (processingTimeMs > 0) {
            val procSec = processingTimeMs / 1000
            title += " (总耗时: ${procSec}s"
            if (audioDurationMs > 0 && procSec > 0) {
                val audioSec = audioDurationMs / 1000.0
                val ratio = audioSec / procSec
                title += ", 倍率: ${String.format("%.1f", ratio)}x"
            }
            title += ")"
        }
        return title
    }

    private fun startAiProcessing(taskType: String) {
        // v3.2.93: 延播 5 分钟只跳过"自动"预处理；用户手动点字幕/分段必须照常跑完，
        // 因此这里不做延播拦截（否则进度条/通知被挡、任务却在后台空跑）。
        if (taskType == "subtitle") subtitleProcessing = true
        else if (taskType == "segment") {
            segmentProcessing = true
            val currentEpisodeId = currentEpisode?.id
            val progressKey = segmentProgressKey(currentEpisodeId)
            val completeKey = segmentCompleteKey(currentEpisodeId)
            val progressPrefs = getSharedPreferences(SEGMENT_PROGRESS_PREFS, MODE_PRIVATE)
            // v2.4.148: Only reset progress when starting a brand-new task for this episode.
            // If a previous run left progress in-flight (e.g. user rotated the screen),
            // keep the existing persisted value so the progress bar doesn't jump back to 0%.
            if (progressPrefs.getBoolean(completeKey, false)) {
                lastSegmentProgress = 0
                progressPrefs.edit()
                    .putInt(progressKey, 0)
                    .putBoolean(completeKey, false)
                    .apply()
            } else {
                lastSegmentProgress = progressPrefs.getInt(progressKey, 0)
            }
            // v2.4.150: Record start time so the poller can show elapsed time even when the
            // integer percent stays the same (e.g. stuck at 34% for a while on long audio).
            getSharedPreferences(SEGMENT_PROGRESS_PREFS, MODE_PRIVATE).edit()
                .putLong(segmentStartKey(currentEpisodeId), System.currentTimeMillis())
                // v3.2.78: 启动即写入心跳
                .putLong(segmentBeatKey(segmentTaskEpisodeId ?: currentEpisodeId), System.currentTimeMillis())
                .apply()
            // v2.4.147: Start polling persisted progress for this task.
            startSegmentProgressPoller()
        }
        saveProcessingState()
        // v2.4.44: Show notification for AI segmentation (like subtitle generation)
        // v2.4.186: Start an explicit notification session so concurrent segment tasks
        // (manual + background pre-segment) don't flip the same notification between
        // two different percentages.
        if (taskType == "segment") {
            val sessionEpisodeId = segmentTaskEpisodeId ?: currentEpisode?.id
            if (!sessionEpisodeId.isNullOrBlank()) {
                com.radio.app.utils.SegmentNotificationHelper.startSession(
                    this,
                    sessionEpisodeId,
                    buildSegmentNotificationTitle(currentEpisode),
                    com.radio.app.utils.SegmentNotificationHelper.PRIORITY_MANUAL
                )
            }
            showSegmentNotification(0)
        }
        if (_binding == null) return
        if (taskType == "subtitle") {
            // [跨进程] 新任务开始时清空广播累积列表，避免残留上一轮字幕
            subtitleBroadcastList.clear()
            binding.progressSubtitle.progress = 0
            binding.progressSubtitle.visibility = View.VISIBLE
            binding.tvSubtitleStatus.visibility = View.VISIBLE
            binding.tvSubtitleStatus.text = "字幕生成: 0% (引擎: ${getDetailedAsrLabel()})"
            binding.btnGenerateSubtitle.isEnabled = false
        } else {
            binding.progressAi.progress = 0
            binding.progressAi.visibility = View.VISIBLE
            binding.tvAiStatus.visibility = View.VISIBLE
            binding.tvAiStatus.text = buildStatusText(taskType, 0)
            binding.btnAiSegment.isEnabled = false
        }
    }

    private fun finishAiProcessing(taskType: String) {
        if (taskType == "subtitle") {
            subtitleProcessing = false
            if (_binding != null) {
                binding.progressSubtitle.visibility = View.GONE
                binding.tvSubtitleStatus.visibility = View.GONE
                binding.btnGenerateSubtitle.isEnabled = true
            }
        } else {
            segmentProcessing = false
            // v2.4.148: Mark this episode as complete instead of resetting to 0. Keeping 1000‰
            // in prefs prevents a recreated Activity from briefly showing 0% before the result UI.
            // v3.2.67: 完成标记写给任务所属节目——切换节目后任务节目≠当前节目，
            // 避免把后台任务的完成标记错写到当前节目；界面只在任务节目==当前节目时收尾。
            val taskEpisodeId = segmentTaskEpisodeId
            val uiOwner = taskEpisodeId == null || taskEpisodeId == currentEpisode?.id
            val currentEpisodeId = taskEpisodeId ?: currentEpisode?.id
            getSharedPreferences(SEGMENT_PROGRESS_PREFS, MODE_PRIVATE).edit()
                .putInt(segmentProgressKey(currentEpisodeId), 1000)
                .putBoolean(segmentCompleteKey(currentEpisodeId), true)
                .apply()
            if (uiOwner) lastSegmentProgress = 1000
            // v2.4.147: Stop the progress poller.
            stopSegmentProgressPoller()
            if (_binding != null && uiOwner) {
                binding.progressAi.visibility = View.GONE
                binding.tvAiStatus.visibility = if (voiceSegments.isNotEmpty()) View.VISIBLE else View.GONE
                binding.btnAiSegment.isEnabled = true
            }
            // v2.4.44: Cancel segment notification
            cancelSegmentNotification()
        }
        saveProcessingState()
    }

    // v2.4.147: Start a poller that reads the persisted progress and updates the UI/notification.
    // This is needed because the progress callback is tied to the original Activity instance;
    // if Android destroys/recreates the Activity, the new instance won't receive callbacks.
    private fun startSegmentProgressPoller() {
        stopSegmentProgressPoller()
        val handler = Handler(Looper.getMainLooper())
        segmentProgressPoller = handler
        val runnable = object : Runnable {
            override fun run() {
                if (!segmentProcessing) return
                // v2.4.156: Only update UI if the running task belongs to the current episode.
                if (currentEpisode?.id != segmentTaskEpisodeId) {
                    stopSegmentProgressPoller()
                    return
                }
                // v2.4.148: Read episode-specific progress; never go backwards.
                val currentEpisodeId = currentEpisode?.id
                val progressPrefs = getSharedPreferences(SEGMENT_PROGRESS_PREFS, MODE_PRIVATE)
                val rawProgress = progressPrefs.getInt(segmentProgressKey(currentEpisodeId), lastSegmentProgress)
                val progress = maxOf(rawProgress, lastSegmentProgress)
                if (progress != lastSegmentProgress) {
                    lastSegmentProgress = progress
                }
                if (_binding != null) {
                    binding.progressAi.progress = progress
                    val restoreAiModel = AppSettings.getInstance(this@PlayerActivity).safeAiModel()
                    val engineName = when (restoreAiModel) {
                        AppSettings.AI_MODEL_MNN_LLM -> "MNN-LLM"
                        AppSettings.AI_MODEL_AUDIO_VAD -> "VAD+YAMNet"
                        AppSettings.AI_MODEL_JIU_AI_TING -> "就AI听"
                        else -> "关键词"
                    }
                    // v2.4.150: Read elapsed/ETA persisted by the analyzer callback and refresh the
                    // text so the UI doesn't look frozen when integer percent stays the same.
                    val elapsedMs = progressPrefs.getLong(segmentElapsedKey(currentEpisodeId), 0L)
                    val etaMs = progressPrefs.getLong(segmentEtaKey(currentEpisodeId), 0L)
                    val elapsedText = com.radio.app.utils.AudioSegmentAnalyzer.formatDurationMs(elapsedMs)
                    val etaText = com.radio.app.utils.AudioSegmentAnalyzer.formatDurationMs(etaMs)
                    // v2.4.152: progress is permille; display as x.x%.
                    val percentText = String.format(java.util.Locale.US, "%.1f", progress / 10f)
                    binding.tvAiStatus.text = "音频分段分析中($engineName) ${percentText}% (已用 $elapsedText，预计剩余 $etaText)"
                }
                if (segmentProcessing) {
                    handler.postDelayed(this, 500)
                }
            }
        }
        segmentProgressRunnable = runnable
        handler.post(runnable)
    }

    private fun stopSegmentProgressPoller() {
        segmentProgressRunnable?.let { segmentProgressPoller?.removeCallbacks(it) }
        segmentProgressRunnable = null
        segmentProgressPoller = null
    }

    // v2.4.44/v2.4.150: AI segmentation notification action. ID/channel live in SegmentNotificationHelper.
    private val SEGMENT_CANCEL_ACTION = "com.radio.app.CANCEL_SEGMENT"
    private val segmentCancelReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == SEGMENT_CANCEL_ACTION) {
                writeJitterLog(" Segment notification cancel clicked")
                // v2.4.156: Interrupt the analyzer thread so the long-running decode/classify stops.
                com.radio.app.utils.AudioSegmentAnalyzer.cancelCurrentAnalysis()
                val cancelledEpisodeId = segmentTaskEpisodeId
                // v3.2.67: 先按任务节目收尾（finish 内部读取 segmentTaskEpisodeId 作为标记对象），
                // 再清除任务归属——否则切换节目后在新节目上取消后台任务，
                // 完成标记会错写到当前（新）节目。
                finishAiProcessing("segment")
                segmentTaskEpisodeId = null
                stopSegmentProgressPoller()
                cancelSegmentNotification()
                if (!cancelledEpisodeId.isNullOrBlank()) {
                    getSharedPreferences(SEGMENT_PROGRESS_PREFS, MODE_PRIVATE).edit()
                        .remove(segmentProgressKey(cancelledEpisodeId))
                        .remove(segmentCompleteKey(cancelledEpisodeId))
                        .remove(segmentElapsedKey(cancelledEpisodeId))
                        .remove(segmentEtaKey(cancelledEpisodeId))
                        .apply()
                }
                Toast.makeText(this@PlayerActivity, "AI分段已取消", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun buildSegmentNotificationTitle(episode: com.radio.app.models.Episode?): String {
        val dateMatch = Regex("(\\d{4}-\\d{2}-\\d{2})").find(episode?.id ?: "")
        val dateStr = dateMatch?.value ?: ""
        val title = episode?.title ?: episode?.id ?: "未知节目"
        return if (dateStr.isNotEmpty()) "$dateStr $title" else title
    }

    private fun showSegmentNotification(progress: Int, elapsedText: String = "", etaText: String = "") {
        // v2.4.150: Delegate to the independent helper so the same code runs from both
        // PlayerActivity and the analyzer background thread.
        // v2.4.186: Tag updates with the episode ID so stale sessions cannot take over
        // the shared notification while a newer task is running.
        val episodeId = segmentTaskEpisodeId ?: currentEpisode?.id ?: return
        // v3.2.67: 通知标题取任务所属节目（切换节目后 currentEpisode 已是新节目）
        val notifyEpisode = episodeList.find { it.id == episodeId } ?: currentEpisode
        com.radio.app.utils.SegmentNotificationHelper.update(
            this, episodeId, buildSegmentNotificationTitle(notifyEpisode), progress
        )
    }

    private fun updateSegmentNotification(progress: Int, elapsedText: String = "", etaText: String = "") {
        showSegmentNotification(progress, elapsedText, etaText)
    }

    private fun cancelSegmentNotification() {
        // v2.4.186: Force-cancel the active notification regardless of which episode owns it.
        com.radio.app.utils.SegmentNotificationHelper.cancel(this)
    }

    /**
     * Issue 9 (partial): Hide ALL AI/subtitle progress UI immediately when generation is
     * cancelled (or when a stale processing state is detected on resume).
     *
     * finishAiProcessing(taskType) only clears a single task type, so a cancelled subtitle
     * task could leave the segment progress bar visible (and vice-versa). This helper clears
     * BOTH the subtitle and segment progress UI/flags so a cancelled task can never leave a
     * dangling progress bar that flashes or races to 100%.
     */
    private fun cancelAiProcessing() {
        subtitleProcessing = false
        segmentProcessing = false
        if (_binding != null) {
            binding.progressSubtitle.visibility = View.GONE
            binding.progressAi.visibility = View.GONE
            binding.tvSubtitleStatus.visibility = View.GONE
            binding.tvAiStatus.visibility = View.GONE
            binding.btnGenerateSubtitle.isEnabled = true
            binding.btnAiSegment.isEnabled = true
        }
        saveProcessingState()
    }

    // v3.2.67: 状态文本是否为分段任务进度文本（用于切换节目时安全隐藏，不误伤字幕状态）。
    private fun isSegmentProgressText(): Boolean {
        if (_binding == null) return false
        val t = binding.tvAiStatus.text?.toString() ?: return false
        return t.startsWith("AI分段") || t.startsWith("音频分段分析中") || t.startsWith("MNN分析中")
    }

    // v3.2.67: 切换节目后统一刷新分段相关 UI——任务继续后台运行：
    // 任务属于当前节目 → 恢复进度条/状态/按钮禁用并续跑轮询；
    // 任务属于其他节目（或无任务） → 界面脱离（隐藏进度、启用按钮），任务在后台跑完。
    private fun syncSegmentUiForCurrentEpisode() {
        if (_binding == null) return
        val taskEpId = segmentTaskEpisodeId
        if (segmentProcessing && !taskEpId.isNullOrBlank() && taskEpId == currentEpisode?.id) {
            lastSegmentProgress = getSharedPreferences(SEGMENT_PROGRESS_PREFS, MODE_PRIVATE)
                .getInt(segmentProgressKey(taskEpId), 0)
            binding.progressAi.visibility = View.VISIBLE
            binding.progressAi.progress = lastSegmentProgress
            binding.tvAiStatus.visibility = View.VISIBLE
            binding.tvAiStatus.text = buildStatusText("segment", lastSegmentProgress)
            binding.btnAiSegment.isEnabled = false
            startSegmentProgressPoller()
        } else {
            stopSegmentProgressPoller()
            lastSegmentProgress = 0
            binding.progressAi.visibility = View.GONE
            if (isSegmentProgressText()) binding.tvAiStatus.visibility = View.GONE
            binding.btnAiSegment.isEnabled = true
            if (segmentProcessing && !taskEpId.isNullOrBlank()) {
                writeJitterLog(" syncSegmentUi: task ${taskEpId} kept in background, UI detached (current=${currentEpisode?.id})")
            }
        }
    }

    private fun buildStatusText(taskType: String, progress: Int): String {
        val modelLabel = if (taskType == "segment") getCurrentAiModelLabel() else getCurrentAsrLabel()
        // v2.4.152: progress is now 0-1000 permille (0.1% steps). Display as x.x%.
        val percentText = String.format(java.util.Locale.US, "%.1f", progress / 10f)
        return if (taskType == "segment") "AI分段: $percentText% (模型: $modelLabel)" else "字幕生成: $percentText% (引擎: $modelLabel)"
    }

    private fun playNextEpisode() {
        // v2.4.66: Force save current position before switching episodes
        playbackService?.forceSaveCurrentPosition()
        getSharedPreferences("player_processing_state", MODE_PRIVATE).edit().apply {
            putBoolean("subtitle_processing", false)
            // v3.2.67: 切换节目不清除 segment_processing，保留后台分段任务状态。
        }.apply()

        val settings = AppSettings.getInstance(this)
        val episodes = episodeList
        if (episodes.isEmpty()) return

        // Ensure currentEpisodeIndex is correct
        val actualIdx = episodes.indexOfFirst { it.id == currentEpisode?.id }
        // v3.2.66-fix: 当前节目不在列表中（从播放历史跳转、或服务恢复后索引过期）时，
        // 用过期索引扫描会立刻越界、误入跨天分支——在 20250918《下班路上》按"上一个节目"
        // 却直接跳到 20250917 同名节目的根因。先按当前节目自身日期重建列表定位，再继续切换。
        if (actualIdx < 0 && currentEpisode != null) {
            repairEpisodeListForCurrent { playNextEpisode() }
            return
        }
        if (actualIdx >= 0) currentEpisodeIndex = actualIdx
        android.util.Log.d("PlayerActivity", "playNextEpisode: currentIdx=$currentEpisodeIndex, listSize=${episodes.size}")

        var targetIdx = currentEpisodeIndex + 1
        var skipCount = 0
        while (targetIdx < episodes.size && skipCount < 20) {
            val ep = episodes[targetIdx]
            // v2.4.91: Skip no-preprocess episodes in continuous play
            if (!settings.isDisliked(ep.id) && !settings.isDislikedByTitle(ep.stationId, ep.title)
                && !settings.isNoPreprocess(ep.id ?: "")) {
                // Found a non-disliked episode
                // v3.1.117: 保存旧节目播放位置（在 currentEpisode 被覆盖之前）
                val oldId = currentEpisode?.id
                if (oldId != null) {
                    val oldPos = playbackService?.getCurrentPosition() ?: 0L
                    PlayHistoryUtils.updatePosition(this@PlayerActivity, oldId, oldPos)
                }
                currentEpisode = ep
                // Issue 10 Fix 2: clear old subtitles when switching to next episode
                clearSubtitles()
                currentEpisodeIndex = targetIdx
                saveLastEpisode()
                val episodeKey = ep.id ?: ""
                val savedPos = if (episodeKey.isNotBlank()) getSharedPreferences("playback_positions", MODE_PRIVATE).getLong(episodeKey, -1L) else -1L
                val startPos = if (savedPos > 0) savedPos else -1L
                // v3.1.146-fix: 提前载入真实分段信息，避免播放时使用模拟分段
                val preloadedEp = try {
                    val segs = com.radio.app.database.RadioDatabaseHelper.getInstance(this).getVoiceSegments(ep.id)
                    if (segs.isNotEmpty()) ep.copy(voiceSegments = segs) else ep
                } catch (_: Exception) { ep }
                playbackService?.playEpisode(preloadedEp, false, startPos)
                // v3.1.117: 记录播放历史
                PlayHistoryUtils.recordHistory(this@PlayerActivity, ep, if (startPos > 0) startPos else 0L)
                // v2.4.160: Load DB segments first; only generate simulated if DB has none.
                ensureSegmentsForCurrentEpisode()
                updateUI()
                setupPreCacheList()
                android.util.Log.d("PlayerActivity", "playNextEpisode: switched to ${ep.title}, index=$targetIdx (skipped $skipCount disliked)")
                return
            }
            skipCount++
            targetIdx++
        }

        // No more episodes in current list, try cross-day
        fetchAndPlayCrossDayEpisode(1)
    }

    private fun playPrevEpisode() {
        // v2.4.66: Force save current position before switching episodes
        playbackService?.forceSaveCurrentPosition()
        getSharedPreferences("player_processing_state", MODE_PRIVATE).edit().apply {
            putBoolean("subtitle_processing", false)
            // v3.2.67: 切换节目不清除 segment_processing，保留后台分段任务状态。
        }.apply()

        val settings = AppSettings.getInstance(this)
        val episodes = episodeList
        if (episodes.isEmpty()) return

        // Ensure currentEpisodeIndex is correct
        val actualIdx = episodes.indexOfFirst { it.id == currentEpisode?.id }
        // v3.2.66-fix: 同 playNextEpisode——当前节目不在列表时禁止用过期索引扫描，
        // 先按其日期重建列表定位真实位置，避免"上一个节目"直接误跳到前一天。
        if (actualIdx < 0 && currentEpisode != null) {
            repairEpisodeListForCurrent { playPrevEpisode() }
            return
        }
        if (actualIdx >= 0) currentEpisodeIndex = actualIdx
        android.util.Log.d("PlayerActivity", "playPrevEpisode: currentIdx=$currentEpisodeIndex, listSize=${episodes.size}")

        var targetIdx = currentEpisodeIndex - 1
        var skipCount = 0
        while (targetIdx >= 0 && skipCount < 20) {
            val ep = episodes[targetIdx]
            // v2.4.134: 与 playNextEpisode 行为一致——跳过无需预处理的节目。
            // 用户反馈"无需预处理的节目连续播放或手动切换节目时自动跳过"。
            if (!settings.isDisliked(ep.id) && !settings.isDislikedByTitle(ep.stationId, ep.title)
                && !settings.isNoPreprocess(ep.id ?: "")) {
                // v3.1.117: 保存旧节目播放位置（在 currentEpisode 被覆盖之前）
                val oldId = currentEpisode?.id
                if (oldId != null) {
                    val oldPos = playbackService?.getCurrentPosition() ?: 0L
                    PlayHistoryUtils.updatePosition(this@PlayerActivity, oldId, oldPos)
                }
                currentEpisode = ep
                // Issue 10 Fix 2: clear old subtitles when switching to prev episode
                clearSubtitles()
                currentEpisodeIndex = targetIdx
                saveLastEpisode()
                val episodeKey = ep.id ?: ""
                val savedPos = if (episodeKey.isNotBlank()) getSharedPreferences("playback_positions", MODE_PRIVATE).getLong(episodeKey, -1L) else -1L
                val startPos = if (savedPos > 0) savedPos else -1L
                // v3.1.146-fix: 提前载入真实分段信息，避免播放时使用模拟分段
                val preloadedEp = try {
                    val segs = com.radio.app.database.RadioDatabaseHelper.getInstance(this).getVoiceSegments(ep.id)
                    if (segs.isNotEmpty()) ep.copy(voiceSegments = segs) else ep
                } catch (_: Exception) { ep }
                playbackService?.playEpisode(preloadedEp, false, startPos)
                // v3.1.117: 记录播放历史
                PlayHistoryUtils.recordHistory(this@PlayerActivity, ep, if (startPos > 0) startPos else 0L)
                // v2.4.160: Load DB segments first; only generate simulated if DB has none.
                ensureSegmentsForCurrentEpisode()
                updateUI()
                setupPreCacheList()
                android.util.Log.d("PlayerActivity", "playPrevEpisode: switched to ${ep.title}, index=$targetIdx (skipped $skipCount disliked/no-preprocess)")
                return
            }
            skipCount++
            targetIdx--
        }

        // No more episodes in current list, try cross-day
        fetchAndPlayCrossDayEpisode(-1)
    }

    private fun findAdjacentEpisode(current: Episode?, direction: Int): Episode? {
        if (current == null) return null
        val episodes = getEpisodeList()
        val idx = episodes.indexOfFirst { it.id == current.id }
        if (idx < 0) return null
        val targetIdx = idx + direction
        return if (targetIdx in episodes.indices) episodes[targetIdx] else null
    }

    /**
     * v3.2.66-fix: 修复"上一个/下一个节目"跨天误跳（2026-11-13 日志实证）。
     * 根因：从播放历史点击进入的节目可能不在 episodeList 中（列表仍是别天的），
     * 或服务恢复时 indexOfFirst 找不到被 coerce 成 0；playPrev/Next 拿过期索引扫描
     * 会立刻越界并误入 fetchAndPlayCrossDayEpisode——在 20250918《下班路上》按
     * "上一个节目"却跳到 20250917 同名节目。
     * 此处按当前节目自身日期重新拉取当日列表（保留当前节目自身），定位到真实索引后
     * 才回调 afterRepair；失败时只提示、不回调，保证既不递归、也不再误跳别天。
     */
    private fun repairEpisodeListForCurrent(afterRepair: () -> Unit) {
        val episode = currentEpisode
        if (episode == null) {
            Toast.makeText(this, "无法定位当前节目，无法切换", Toast.LENGTH_SHORT).show()
            return
        }
        val stationId = episode.stationId
        val broadcastAt = episode.broadcastAt ?: ""
        val dateStr = if (broadcastAt.length >= 10) broadcastAt.substring(0, 10) else ""
        if (stationId.isBlank() || dateStr.isBlank()) {
            Toast.makeText(this, "无法定位当前节目日期，无法切换", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, "正在定位相邻节目...", Toast.LENGTH_SHORT).show()
        android.util.Log.w("PlayerActivity", "repairEpisodeListForCurrent: current=${episode.id} not in list(size=${episodeList.size}), rebuilding from $dateStr")
        Thread {
            try {
                val apiService = com.radio.app.network.EpisodeApiService.getInstance()
                val settings = AppSettings.getInstance(this@PlayerActivity)
                val dayEpisodes = apiService.fetchEpisodesByDateSync(stationId, dateStr)
                val valid = dayEpisodes?.filter { it.audioUrl.isNotBlank() && it.audioUrl.startsWith("http") } ?: emptyList()
                // 保留当前节目自身（即使被标记不喜欢/无需预处理），其余沿用连续播放的过滤规则
                val repaired = valid.filter {
                    it.id == episode.id ||
                        (!settings.isDisliked(it.id) && !settings.isDislikedByTitle(it.stationId, it.title)
                            && !settings.isNoPreprocess(it.id ?: ""))
                }
                runOnUiThread {
                    if (_binding == null) return@runOnUiThread
                    val idx = repaired.indexOfFirst { it.id == episode.id }
                    if (idx < 0) {
                        android.util.Log.w("PlayerActivity", "repairEpisodeListForCurrent: ${episode.id} not found on $dateStr, abort switch")
                        Toast.makeText(this@PlayerActivity, "未找到当前节目所在日期的列表，无法切换", Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }
                    episodeList = ArrayList(repaired)
                    saveEpisodeListToPrefs()
                    currentEpisodeIndex = idx
                    android.util.Log.d("PlayerActivity", "repairEpisodeListForCurrent: rebuilt ${repaired.size} episodes on $dateStr, currentIdx=$idx")
                    afterRepair()
                }
            } catch (e: Exception) {
                android.util.Log.e("PlayerActivity", "repairEpisodeListForCurrent failed", e)
                runOnUiThread {
                    if (_binding == null) return@runOnUiThread
                    Toast.makeText(this@PlayerActivity, "获取节目列表失败，无法切换", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    /**
     * 跨天获取相邻日期的节目列表并播放
     * v3.1.25: 支持跨周连续搜索，最多尝试14天（2周）
     * @param direction 1=下一天, -1=前一天
     */
    private fun fetchAndPlayCrossDayEpisode(direction: Int) {
        val episode = currentEpisode ?: return
        val stationId = episode.stationId
        if (stationId.isBlank()) {
            Toast.makeText(this, if (direction > 0) "没有更多节目了" else "没有更早的节目了", Toast.LENGTH_SHORT).show()
            return
        }
        val broadcastAt = episode.broadcastAt ?: ""
        val currentDateStr = if (broadcastAt.length >= 10) broadcastAt.substring(0, 10) else ""
        if (currentDateStr.isBlank()) {
            Toast.makeText(this, if (direction > 0) "没有更多节目了" else "没有更早的节目了", Toast.LENGTH_SHORT).show()
            return
        }

        Toast.makeText(this, if (direction > 0) "正在搜索后续节目..." else "正在搜索更早节目...", Toast.LENGTH_SHORT).show()

        Thread {
            try {
                val dateFormat = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault())
                dateFormat.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
                val apiService = com.radio.app.network.EpisodeApiService.getInstance()
                val settings = AppSettings.getInstance(this)

                // v3.1.25: 跨周连续搜索，最多尝试14天
                val maxSearchDays = 14
                var searchDay = 0
                var foundEpisodes: List<com.radio.app.models.Episode>? = null
                var foundDate: String? = null

                while (searchDay < maxSearchDays) {
                    searchDay++
                    val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("Asia/Shanghai"))
                    cal.time = dateFormat.parse(currentDateStr) ?: break
                    cal.add(java.util.Calendar.DAY_OF_YEAR, direction * searchDay)
                    val targetDate = dateFormat.format(cal.time)

                    android.util.Log.d("PlayerActivity", "fetchAndPlayCrossDayEpisode: searching $stationId on $targetDate (day=$searchDay/$maxSearchDays, direction=$direction)")
                    val newEpisodes = apiService.fetchEpisodesByDateSync(stationId, targetDate)

                    if (newEpisodes.isNullOrEmpty()) {
                        android.util.Log.d("PlayerActivity", "fetchAndPlayCrossDayEpisode: no episodes on $targetDate, continuing search")
                        continue
                    }

                    // 过滤掉没有有效音频URL的节目
                    val validEpisodes = newEpisodes.filter { it.audioUrl.isNotBlank() && it.audioUrl.startsWith("http") }
                    if (validEpisodes.isEmpty()) {
                        android.util.Log.d("PlayerActivity", "fetchAndPlayCrossDayEpisode: no valid audio on $targetDate, continuing search")
                        continue
                    }

                    // 过滤掉已不喜欢和无需预处理的节目
                    val nonDisliked = validEpisodes.filter {
                        !settings.isDisliked(it.id) && !settings.isDislikedByTitle(it.stationId, it.title)
                            && !settings.isNoPreprocess(it.id ?: "")
                    }
                    if (nonDisliked.isEmpty()) {
                        android.util.Log.d("PlayerActivity", "fetchAndPlayCrossDayEpisode: all episodes disliked on $targetDate, continuing search")
                        continue
                    }

                    foundEpisodes = nonDisliked
                    foundDate = targetDate
                    break
                }

                if (foundEpisodes == null || foundDate == null) {
                    runOnUiThread {
                        Toast.makeText(this, if (direction > 0) "没有更多节目了" else "没有更早的节目了", Toast.LENGTH_SHORT).show()
                    }
                    return@Thread
                }

                val finalDate = foundDate
                val finalEpisodes = foundEpisodes
                runOnUiThread {
                    // 更新节目列表为新一天的节目
                    // v3.1.117: 保存旧节目播放位置到历史记录
                    val oldId = currentEpisode?.id
                    if (oldId != null) {
                        val oldPos = playbackService?.getCurrentPosition() ?: 0L
                        PlayHistoryUtils.updatePosition(this@PlayerActivity, oldId, oldPos)
                        writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] fetchAndPlayCrossDayEpisode: saved old episode position, id=$oldId, pos=$oldPos")
                    }
                    episodeList = ArrayList(finalEpisodes)
                    saveEpisodeListToPrefs()
                    // direction > 0 (next): 播放第一天第一个节目
                    // direction < 0 (prev): 播放最后一天最后一个节目
                    val targetIndex = if (direction > 0) 0 else finalEpisodes.size - 1
                    currentEpisodeIndex = targetIndex
                    val targetEpisode = finalEpisodes[targetIndex]
                    currentEpisode = targetEpisode
                    // Issue 10 Fix 2: clear old subtitles when crossing to another day's episode
                    clearSubtitles()
                    saveLastEpisode()
                    val episodeKey = targetEpisode.id ?: ""
                    val savedPos = if (episodeKey.isNotBlank()) getSharedPreferences("playback_positions", MODE_PRIVATE).getLong(episodeKey, -1L) else -1L
                    val startPos = if (savedPos > 0) savedPos else -1L
                    // v3.1.146-fix: 提前载入真实分段信息，避免播放时使用模拟分段
                    val preloadedTarget = try {
                        val segs = com.radio.app.database.RadioDatabaseHelper.getInstance(this@PlayerActivity).getVoiceSegments(targetEpisode.id)
                        if (segs.isNotEmpty()) targetEpisode.copy(voiceSegments = segs) else targetEpisode
                    } catch (_: Exception) { targetEpisode }
                    playbackService?.playEpisode(preloadedTarget, false, startPos)
                    // v3.1.117: 记录播放历史
                    PlayHistoryUtils.recordHistory(this@PlayerActivity, targetEpisode, if (startPos > 0) startPos else 0L)
                    // v2.4.160: Load DB segments first; only generate simulated if DB has none.
                    ensureSegmentsForCurrentEpisode()
                    updateUI()
                    setupPreCacheList()
                    android.util.Log.d("PlayerActivity", "fetchAndPlayCrossDayEpisode: crossed to $finalDate, playing ${targetEpisode.title}, index=$currentEpisodeIndex (searchDays=$searchDay)")
                }
            } catch (e: Exception) {
                android.util.Log.e("PlayerActivity", "fetchAndPlayCrossDayEpisode failed", e)
                runOnUiThread {
                    Toast.makeText(this, "获取跨天节目失败: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    private fun getEpisodeList(): List<Episode> {
        // 优先使用内存中的列表
        if (episodeList.isNotEmpty()) return episodeList
        // 从缓存获取
        val prefs = getSharedPreferences("episode_list_cache", MODE_PRIVATE)
        val json = prefs.getString("episodes", null) ?: return emptyList()
        try {
            val arr = org.json.JSONArray(json)
            val list = mutableListOf<Episode>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(Episode().apply {
                    id = obj.optString("id", "")
                    title = obj.optString("title", "")
                    audioUrl = obj.optString("audio_url", "")
                    stationId = obj.optString("station_id", "")
                    stationName = obj.optString("station_name", "")
                    duration = obj.optLong("duration", 0)
                    broadcastAt = obj.optString("broadcast_at", "")
                })
            }
            return list
        } catch (e: Exception) {
            return emptyList()
        }
    }

    private fun saveLastEpisode() {
        currentEpisode?.let { ep ->
            getSharedPreferences("last_episode", MODE_PRIVATE).edit().apply {
                putString("episode_id", ep.id)
                putString("title", ep.title)
                putString("audio_url", ep.audioUrl)
                putString("station_name", ep.stationName)
                putString("station_id", ep.stationId)
                putLong("duration", ep.duration)
                putString("broadcast_at", ep.broadcastAt)
                putString("program_name", ep.programName)
            }.apply()
        }
    }

    private fun generateSimulatedSegments(durationMs: Int): List<VoiceSegment> {
        val dur = durationMs
        if (dur <= 0) return emptyList()

        // [v2.4.21] If complete subtitles exist, use content-based AI segmentation
        // instead of fixed 5-minute segments
        val episode = currentEpisode
        if (episode != null && episode.id.isNotBlank()) {
            val contentSegments = generateContentBasedSegments(episode.id, dur)
            if (contentSegments.isNotEmpty()) return contentSegments
        }

        // Fallback: fixed 5-minute segments
        return buildFixedPlaceholderSegments(dur)
    }

    // v3.2.79: 快速占位固定分段（毫秒级，无指纹审核）——用于把耗时的内容分段+指纹审核
    // 移到后台线程前先让列表立刻可见，主线程不再被审核卡死。
    private fun buildFixedPlaceholderSegments(dur: Int): List<VoiceSegment> {
        if (dur <= 0) return emptyList()
        val segmentDuration = 300 // 5分钟一段
        val count = minOf((dur / 1000 / segmentDuration).coerceAtLeast(3), 20)
        val segments = mutableListOf<VoiceSegment>()
        for (i in 0 until count) {
            val startMs = (i * dur) / count
            val endMs = if (i == count - 1) dur else ((i + 1) * dur) / count
            val seg = VoiceSegment().apply {
                this.start = startMs.toLong()
                this.end = endMs.toLong()
                this.label = "${formatTime(startMs)} - ${formatTime(endMs)}"
                this.isSimulated = true
            }
            segments.add(seg)
        }
        return segments
    }

    // [v2.4.25] Generate content-based segments from subtitles
    // Groups subtitles into meaningful segments and classifies as 干货(content) or 水货(filler)
    // v3.1.13: 就AI听方案不依赖字幕，无字幕时生成固定分段+指纹审核
    private fun generateContentBasedSegments(episodeId: String, durationMs: Int): List<VoiceSegment> {
        try {
            val dbHelper = com.radio.app.database.RadioDatabaseHelper.getInstance(this)
            val transcripts = dbHelper.getTranscripts(episodeId)
            if (transcripts.size < 3) {
                // v3.1.13: 无字幕时，生成固定分段，然后走指纹审核
                writeJitterLog(" generateContentBasedSegments: 无字幕，使用固定分段+指纹审核")
                val fixedSegments = com.radio.app.utils.SegmentGenerator.generateFixedSegments(durationMs.toLong())
                // 直接对固定分段进行指纹审核（跳过关键词分类）
                val waterFingerprints = try { dbHelper.getAllAudioFingerprints() } catch (_: Exception) { emptyList() }
                // v3.1.58: 确保Chromaprint库可用后再进行指纹审核，避免UnsatisfiedLinkError崩溃
                if (waterFingerprints.isNotEmpty() && com.radio.app.utils.ChromaprintExtractor.ensureLibraryLoaded(this)) {
                    return applyFingerprintWithMerge(episodeId, fixedSegments, waterFingerprints)
                }
                // v3.1.58: 库不可用时跳过指纹审核，直接返回固定分段
                return fixedSegments
            }

            // [v2.4.25] Default keywords for content-based classification
            // v2.4.61: Merge with user-customized keywords from AppSettings (就AI听 scheme)
            val defaultDryKeywords = listOf("新闻", "资讯", "报道", "访谈", "评论", "分析", "数据", "调查",
                "采访", "记者", "专家", "研究", "政策", "经济", "社会", "科技", "教育", "健康",
                "事故", "事件", "天气", "路况", "交通", "市场", "价格")
            val defaultWaterKeywords = listOf("广告", "音乐", "歌曲", "休息", "片头", "片尾", "赞助",
                "微信", "公众号", "下载", "关注", "扫码", "二维码", "推广",
                "欢迎收听", "感谢收听", "这里是", "您正在收听", "广播电台",
                "接下来", "稍后", "马上回来", "不要走开",
                "早安", "晚安", "再见", "拜拜",
                "片花", "预告", "下周", "明天同一时间")
            // v2.4.61: Merge defaults with user-customized keywords (deduped, user keywords take priority)
            val settings = AppSettings.getInstance(this)
            val dryKeywords = (defaultDryKeywords + settings.getDryKeywords()).distinct()
            val waterKeywords = (defaultWaterKeywords + settings.getWaterKeywords()).distinct()

            // Group transcripts into segments (every ~3-5 minutes of content)
            val segmentDurationMs = 3 * 60 * 1000L  // 3 minutes per segment
            val segments = mutableListOf<VoiceSegment>()
            var currentSegStart = 0L
            var currentSegEnd = segmentDurationMs
            var currentTexts = mutableListOf<String>()

            for (t in transcripts) {
                while (t.segmentStart >= currentSegEnd && currentTexts.isNotEmpty()) {
                    // Close current segment
                    val combinedText = currentTexts.joinToString("")
                    val isDry = classifySegment(combinedText, dryKeywords, waterKeywords, segmentDurationMs)
                    val seg = VoiceSegment().apply {
                        this.start = currentSegStart
                        this.end = currentSegEnd
                        this.hasVoice = isDry  // 干货 = hasVoice=true, 水货 = hasVoice=false
                        this.label = if (isDry) "干货" else "水货"
                        this.isSimulated = false
                    }
                    segments.add(seg)
                    currentSegStart = currentSegEnd
                    currentSegEnd = currentSegStart + segmentDurationMs
                    currentTexts = mutableListOf()
                }
                currentTexts.add(t.text ?: "")
            }
            // Close last segment
            if (currentTexts.isNotEmpty()) {
                val combinedText = currentTexts.joinToString("")
                val isDry = classifySegment(combinedText, dryKeywords, waterKeywords, segmentDurationMs)
                val seg = VoiceSegment().apply {
                    this.start = currentSegStart
                    this.end = durationMs.toLong()
                    this.hasVoice = isDry
                    this.label = if (isDry) "干货" else "水货"
                    this.isSimulated = false
                }
                segments.add(seg)
            }

            // v2.4.39: Merge consecutive segments of the same type (dry/dry or water/water)
            // into larger segments. This reduces the number of 3-minute fragments and creates
            // more meaningful content blocks.
            val mergedSegments = mutableListOf<VoiceSegment>()
            for (seg in segments) {
                val last = mergedSegments.lastOrNull()
                if (last != null && last.hasVoice == seg.hasVoice) {
                    // Merge: extend the last segment's end to this segment's end
                    last.end = seg.end
                } else {
                    // Different type or first segment: add as new
                    mergedSegments.add(VoiceSegment().apply {
                        this.start = seg.start
                        this.end = seg.end
                        this.hasVoice = seg.hasVoice
                        this.label = seg.label
                        this.isSimulated = false
                    })
                }
            }

            // v3.1.12: 对就AI听方案的干货片段进行音频指纹二次审核
            val waterFingerprints = try { dbHelper.getAllAudioFingerprints() } catch (_: Exception) { emptyList() }
            var finalSegments = mergedSegments
            lastFingerprintMatchCount = 0
            lastFingerprintDryTotal = 0

            if (waterFingerprints.isNotEmpty() && com.radio.app.utils.ChromaprintExtractor.ensureLibraryLoaded(this)) {
                val drySegments = mergedSegments.count { it.hasVoice }
                lastFingerprintDryTotal = drySegments

                // 使用SegmentGenerator的applyAudioFingerprintSecondaryCheck方法
                // 但由于它是private，我们直接在这里实现指纹检查
                val libraryChecked = com.radio.app.utils.ChromaprintExtractor.ensureLibraryLoaded(this)
                if (libraryChecked) {
                    val checkedSegments = mergedSegments.map { it.copy() }.toMutableList()
                    var matchedDryCount = 0
                    val matchedDetails = mutableListOf<String>()

                    for (i in checkedSegments.indices) {
                        val seg = checkedSegments[i]
                        if (!seg.hasVoice) continue
                        if (seg.end - seg.start < 3000L) continue

                        var tempPcmFile: java.io.File? = null
                        try {
                            tempPcmFile = com.radio.app.utils.PcmSegmentExtractor.extractSegmentPcm(
                                this, episodeId, seg.start, seg.end
                            )
                            if (tempPcmFile == null || !tempPcmFile.exists() || tempPcmFile.length() <= 0) continue

                            val fingerprint = com.radio.app.utils.ChromaprintExtractor.extractFingerprintFromFile(tempPcmFile)
                            if (fingerprint.isNullOrBlank()) continue

                            // 与所有水分指纹比对
                            for (waterFp in waterFingerprints) {
                                val durationRatio = minOf(seg.end - seg.start, waterFp.durationMs).toFloat() /
                                        maxOf(seg.end - seg.start, waterFp.durationMs).toFloat()
                                if (durationRatio < 0.4f) continue

                                val isMatch = com.radio.app.utils.ChromaprintExtractor.isMatch(
                                    fingerprint, waterFp.fingerprint, 0.75f
                                )
                                if (isMatch) {
                                    seg.hasVoice = false
                                    seg.label = "指纹水货"
                                    matchedDryCount++
                                    matchedDetails.add("${seg.start/1000}秒-${seg.end/1000}秒")
                                    writeJitterLog(" generateContentBasedSegments: 片段${seg.start/1000}秒-${seg.end/1000}秒匹配水印指纹（来源: ${waterFp.episodeId}）")
                                    break
                                }

                                // 尝试伸缩容错比较
                                val stretchDetail = com.radio.app.utils.ChromaprintExtractor.compareFingerprintsWithStretch(
                                    fingerprint, waterFp.fingerprint
                                )
                                if (stretchDetail.similarity >= 0.75f) {
                                    seg.hasVoice = false
                                    seg.label = "指纹水货"
                                    matchedDryCount++
                                    matchedDetails.add("${seg.start/1000}秒-${seg.end/1000}秒")
                                    writeJitterLog(" generateContentBasedSegments: 片段${seg.start/1000}秒-${seg.end/1000}秒伸缩匹配水印指纹（来源: ${waterFp.episodeId}，相似度: ${"%.0f".format(stretchDetail.similarity * 100)}%）")
                                    break
                                }
                            }
                        } catch (e: Exception) {
                            writeJitterLog(" generateContentBasedSegments: 片段${seg.start/1000}秒-${seg.end/1000}秒指纹审核异常: ${e.message}")
                        } finally {
                            try { tempPcmFile?.delete() } catch (_: Exception) {}
                        }
                    }

                    lastFingerprintMatchCount = matchedDryCount

                    // 合并相邻水货片段
                    val afterFingerprint = mutableListOf<VoiceSegment>()
                    for (seg in checkedSegments) {
                        val last = afterFingerprint.lastOrNull()
                        if (last != null && last.hasVoice == seg.hasVoice) {
                            last.end = seg.end
                            if (!seg.hasVoice) last.label = "指纹水货"
                        } else {
                            afterFingerprint.add(VoiceSegment().apply {
                                this.start = seg.start
                                this.end = seg.end
                                this.hasVoice = seg.hasVoice
                                this.label = seg.label
                                this.isSimulated = false
                            })
                        }
                    }
                    finalSegments = afterFingerprint

                    if (matchedDryCount > 0) {
                        val dryPct = if (drySegments > 0) "%.1f%%".format(matchedDryCount.toFloat() / drySegments * 100) else "0%"
                        val mergedWaterCount = afterFingerprint.count { !it.hasVoice }
                        writeJitterLog(" generateContentBasedSegments: 指纹审核完成, 匹配${matchedDryCount}个干货片段, 合并后${mergedWaterCount}段指纹水货, 原干货匹配率$dryPct")
                    }
                }
            }

            writeJitterLog(" generateContentBasedSegments: 完成: ${finalSegments.size}段, 干货${finalSegments.count{it.hasVoice}}段, 水货${finalSegments.count{!it.hasVoice}}段, 指纹匹配${lastFingerprintMatchCount}段")
            return finalSegments
        } catch (e: Throwable) {
            writeJitterLog(" generateContentBasedSegments failed: ${e.javaClass.name}: ${e.message}")
            val sw = java.io.StringWriter()
            val pw = java.io.PrintWriter(sw)
            e.printStackTrace(pw)
            writeFingerprintLog("generateContentBasedSegments 崩溃: ${e.javaClass.name}: ${e.message}\n${sw.toString().take(500)}")
            return emptyList()
        }
    }

    // v3.1.13: 对分段进行指纹审核并合并相邻水货片段
    private fun applyFingerprintWithMerge(
        episodeId: String,
        segments: List<com.radio.app.models.VoiceSegment>,
        waterFingerprints: List<com.radio.app.database.AudioFingerprint>
    ): List<com.radio.app.models.VoiceSegment> {
        val checkedSegments = segments.map { it.copy() }.toMutableList()
        var matchedDryCount = 0
        val drySegments = segments.count { it.hasVoice }
        lastFingerprintMatchCount = 0
        lastFingerprintDryTotal = drySegments

        for (i in checkedSegments.indices) {
            val seg = checkedSegments[i]
            if (!seg.hasVoice) continue
            if (seg.end - seg.start < 3000L) continue

            val segDuration = seg.end - seg.start
            var isWaterMatch = false
            var matchLogExtra = ""

            if (segDuration < 30_000L) {
                // 短段(<30s)：单段指纹比对（原有逻辑）
                var tempPcmFile: java.io.File? = null
                try {
                    tempPcmFile = com.radio.app.utils.PcmSegmentExtractor.extractSegmentPcm(this, episodeId, seg.start, seg.end)
                    if (tempPcmFile != null && tempPcmFile.exists() && tempPcmFile.length() > 0) {
                        val fingerprint = com.radio.app.utils.ChromaprintExtractor.extractFingerprintFromFile(tempPcmFile)
                        if (!fingerprint.isNullOrBlank()) {
                            for (waterFp in waterFingerprints) {
                                val durationRatio = minOf(segDuration, waterFp.durationMs).toFloat() /
                                        maxOf(segDuration, waterFp.durationMs).toFloat()
                                if (durationRatio < 0.4f) continue

                                val directMatch = com.radio.app.utils.ChromaprintExtractor.isMatch(fingerprint, waterFp.fingerprint, 0.75f)
                                if (directMatch) {
                                    isWaterMatch = true
                                    matchLogExtra = "（来源: ${waterFp.episodeId}）"
                                    break
                                }

                                val stretchDetail = com.radio.app.utils.ChromaprintExtractor.compareFingerprintsWithStretch(fingerprint, waterFp.fingerprint)
                                if (stretchDetail.similarity >= 0.75f) {
                                    isWaterMatch = true
                                    matchLogExtra = "（伸缩相似度: ${"%.0f".format(stretchDetail.similarity * 100)}%）"
                                    break
                                }
                            }
                        }
                    }
                } catch (e: Throwable) {
                    writeJitterLog(" applyFingerprintWithMerge: 片段${seg.start/1000}秒-${seg.end/1000}秒异常: ${e.message}")
                } finally {
                    try { tempPcmFile?.delete() } catch (_: Exception) {}
                }
            } else {
                // v3.1.209-fix: 长段(>=30s)拆分为30秒窗口(15秒步进)逐个指纹比对。
                // 避免整段指纹被局部音乐主导导致末尾纯人声段也被误判为水货。
                // 仅当匹配子段比例>=50%时才标记为指纹水货，否则保持干货。
                val CHUNK_MS = 30_000L
                val STEP_MS = 15_000L
                var matchCount = 0
                var totalChunks = 0

                var chunkStart = seg.start
                while (chunkStart + CHUNK_MS <= seg.end) {
                    val chunkEnd = chunkStart + CHUNK_MS
                    totalChunks++
                    var chunkPcm: java.io.File? = null
                    try {
                        chunkPcm = com.radio.app.utils.PcmSegmentExtractor.extractSegmentPcm(this, episodeId, chunkStart, chunkEnd)
                        if (chunkPcm != null && chunkPcm.exists() && chunkPcm.length() > 0) {
                            val chunkFp = com.radio.app.utils.ChromaprintExtractor.extractFingerprintFromFile(chunkPcm)
                            if (!chunkFp.isNullOrBlank()) {
                                for (waterFp in waterFingerprints) {
                                    val durRatio = minOf(CHUNK_MS, waterFp.durationMs).toFloat() /
                                            maxOf(CHUNK_MS, waterFp.durationMs).toFloat()
                                    if (durRatio < 0.4f) continue
                                    if (com.radio.app.utils.ChromaprintExtractor.isMatch(chunkFp, waterFp.fingerprint, 0.75f)) {
                                        matchCount++
                                        break
                                    }
                                    if (com.radio.app.utils.ChromaprintExtractor.compareFingerprintsWithStretch(chunkFp, waterFp.fingerprint).similarity >= 0.75f) {
                                        matchCount++
                                        break
                                    }
                                }
                            }
                        }
                    } catch (_: Throwable) {}
                    finally { try { chunkPcm?.delete() } catch (_: Exception) {} }
                    chunkStart += STEP_MS
                }

                if (totalChunks > 0) {
                    val matchRatio = matchCount.toFloat() / totalChunks
                    matchLogExtra = "（${matchCount}/${totalChunks}子段匹配，比例${"%.0f".format(matchRatio * 100)}%）"
                    if (matchRatio >= 0.5f) {
                        isWaterMatch = true
                    }
                }
            }

            if (isWaterMatch) {
                seg.hasVoice = false
                seg.label = "指纹水货"
                matchedDryCount++
                writeJitterLog(" applyFingerprintWithMerge: 片段${seg.start/1000}秒-${seg.end/1000}秒匹配水印指纹$matchLogExtra")
            }
        }

        lastFingerprintMatchCount = matchedDryCount

        // v3.1.14: 仅合并相邻水货片段，干货片段保留原始边界
        val merged = mutableListOf<com.radio.app.models.VoiceSegment>()
        for (seg in checkedSegments) {
            val last = merged.lastOrNull()
            if (last != null && !last.hasVoice && !seg.hasVoice) {
                last.end = seg.end
                last.label = "指纹水货"
            } else {
                merged.add(com.radio.app.models.VoiceSegment().apply {
                    this.start = seg.start
                    this.end = seg.end
                    this.hasVoice = seg.hasVoice
                    this.label = seg.label
                    this.isSimulated = false
                })
            }
        }

        if (matchedDryCount > 0) {
            val dryPct = if (drySegments > 0) "%.1f%%".format(matchedDryCount.toFloat() / drySegments * 100) else "0%"
            val mergedWaterCount = merged.count { !it.hasVoice }
            writeJitterLog(" applyFingerprintWithMerge: 匹配${matchedDryCount}个干货, 合并后${mergedWaterCount}段指纹水货, 原干货匹配率$dryPct")
        }
        return merged
    }

    // [v2.4.25] Classify a text segment as dry(content) or water(filler)
    // Uses keyword matching + text density (words per minute)
    private fun classifySegment(text: String, dryKeywords: List<String>, waterKeywords: List<String>, segmentDurationMs: Long): Boolean {
        // [就AI听] 先检查水货分段开头/结尾组合：若文本以某组合的开头开始且以结尾结束，直接判定为水货
        try {
            val combinations = AppSettings.getInstance(this).getWaterCombinations()
            val trimmedText = text.trim()
            for ((start, end) in combinations) {
                if (start.isNotBlank() && end.isNotBlank() &&
                    trimmedText.startsWith(start) && trimmedText.endsWith(end)) {
                    return false  // 水货
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        val textLower = text.lowercase()
        var dryScore = 0
        var waterScore = 0
        for (kw in dryKeywords) {
            if (textLower.contains(kw.lowercase())) dryScore++
        }
        for (kw in waterKeywords) {
            if (textLower.contains(kw.lowercase())) waterScore++
        }

        // [v2.4.25] Text density: words per minute
        // Normal speech ~150-200 Chinese chars/min. If < 30 chars/min, likely silence/filler.
        val segmentMinutes = segmentDurationMs / 60000.0
        val charsPerMin = if (segmentMinutes > 0) text.length / segmentMinutes else 0.0

        // [v2.4.25] Classification rules:
        // 1. If text is very short (< 30 chars total), mark as water
        if (text.length < 30) return false
        // 2. If text density is very low (< 20 chars/min), mark as water
        if (charsPerMin < 20) return false
        // 3. If water keywords found and dryScore <= waterScore, mark as water
        if (waterScore > 0 && dryScore <= waterScore) return false
        // 4. If no keywords match at all, use text density:
        //    Dense text (>50 chars/min) = likely content, Sparse = likely filler
        if (dryScore == 0 && waterScore == 0) {
            return charsPerMin > 50
        }
        // 5. Default: dry only if dryScore > waterScore
        return dryScore > waterScore
    }

    private fun updateSegmentsUI() {
        if (_binding == null) return
        segmentAdapter?.setSegments(voiceSegments)
        if (voiceSegments.isEmpty()) {
            binding.recyclerSegments.visibility = View.GONE
        } else {
            binding.recyclerSegments.visibility = View.VISIBLE
        }
        refreshSegmentMiniBadges()
    }

    /**
     * v3.2.128: 片段列表小节目徽标 —— 从 mini_programs 取当前节目的起止，后台查询后回主线程刷新。
     * 管理页删除/清理后返回播放页（onResume）也会走这里，保证徽标立即跟着变。
     */
    private fun refreshSegmentMiniBadges() {
        val adapter = segmentAdapter ?: return
        val epId = currentEpisode?.id
        if (epId.isNullOrBlank()) {
            adapter.setMiniProgramRanges(emptyList())
            return
        }
        Thread {
            val ranges = try {
                RadioDatabaseHelper.getInstance(this).getMiniPrograms(epId)
                    .map { it.startMs to (it.endMs ?: it.startMs) }
            } catch (e: Throwable) {
                emptyList<Pair<Long, Long>>()
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed) adapter.setMiniProgramRanges(ranges)
            }
        }.start()
    }

    override fun onBackPressed() {
        // Issue 7: Restore single-tap back to exit (pre-v2.0.32 behavior).
        // User explicitly requested: one back press exits to MainActivity playlist.
        // DO NOT use moveTaskToBack or double-tap - these were rejected by the user.
        writeJitterLog("onBackPressed: calling super.onBackPressed() to exit to MainActivity")
        super.onBackPressed()
    }

    override fun finish() {
        writeJitterLog("finish() called! stacktrace:\n${android.util.Log.getStackTraceString(Exception())}")
        super.finish()
    }

    // v2.4.58: Phantom click root fix - REPLACED dispatchKeyEvent approach.
    // The v2.4.57 dispatchKeyEvent override did NOT work because phantom clicks
    // don't come from key events. Stack trace shows they come from:
    //   View.performAccessibilityActionInternal -> performClickInternal -> performClick
    // The fix is PhantomSafeImageButton (custom view) which overrides performClick
    // to require a real touch event (ACTION_DOWN) before allowing the click.
    // No dispatchKeyEvent override needed anymore.

    override fun onResume() {
        super.onResume()
        onResumeTimestamp = System.currentTimeMillis()  // v2.4.55: Post-resume seek blackout
        writeJitterLog("onResume: subtitleProcessing=$subtitleProcessing, segmentProcessing=$segmentProcessing, serviceBound=$serviceBound")
        // [v2.4.9] Refresh subtitle scroll pause duration from settings (user may have changed it)
        subtitleScrollPauseDurationMs = AppSettings.getInstance(this).subtitleScrollPauseSeconds * 1000L
        // [v2.0.80] Issue 1 Fix: Notify service that Activity resumed to activate skip blackout window.
        // v2.0.79 bug: lastClientBindTime was only set in onBind (39s before onResume), so the
        // 3-second post-resume blackout never triggered. Skip storms started 159ms after onResume.
        // Now we update the timestamp on every onResume so the 3s blackout catches queued events.
        try { playbackService?.notifyActivityResumed() } catch (_: Exception) {}
        // v3.2.86: 开启主线程帧监控（仅界面可见时记录，避免后台误报）
        try { playbackService?.setUiVisible(true) } catch (_: Exception) {}
        // v3.2.128: 从小节目管理页返回时刷新片段列表的小节目徽标
        refreshSegmentMiniBadges()
        // [跨进程] 注册字幕广播接收器（服务运行在 ":subtitle" 进程，结果通过广播回传）
        if (!subtitleReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction("com.radio.app.SUBTITLE_GENERATED")
                addAction("com.radio.app.SUBTITLE_PROGRESS")
                addAction("com.radio.app.SUBTITLE_ERROR")
                addAction("com.radio.app.SUBTITLE_COMPLETE")
                addAction("com.radio.app.SUBTITLE_MODEL_INFO")
            }
            registerReceiver(subtitleReceiver, filter)
            subtitleReceiverRegistered = true
        }
        // 恢复处理状态持久化
        // v3.1.16: 防止 SharedPreferences 类型异常导致 app 启动崩溃
        try { restoreProcessingState() } catch (e: Exception) {
            android.util.Log.e("PlayerActivity", "restoreProcessingState in onResume failed: ${e.message}")
            subtitleProcessing = false
            segmentProcessing = false
            segmentTaskEpisodeId = null
            lastSegmentProgress = 0
        }
        
        // Feature B: start position update for highlighting
        positionUpdateHandler.post(positionUpdateRunnable)
        
        // Issue 9 (partial): If a processing flag is still set but the subtitle service is
        // NOT bound, the saved state is stale — the task was cancelled (e.g. via the
        // notification "取消" action) or the Activity was recreated without the running task.
        // Re-binding would either restart a cancelled task (spurious progress bar that races
        // to 100%) or attach to a running task whose callbacks point to the old, destroyed
        // Activity (stuck progress bar). Clear the stale subtitle state BEFORE showing any progress UI.
        // v2.4.138: AI segmentation runs in a background Thread independent of the subtitle service,
        // so do NOT cancel it just because the subtitle service is not bound.
        if (!subtitleServiceBound && subtitleProcessing) {
            android.util.Log.d("PlayerActivity", "onResume: subtitle service not bound but subtitleProcessing=true — treating subtitle as cancelled")
            writeJitterLog("onResume: stale subtitle processing state, hiding progress UI on cancel")
            subtitleProcessing = false
            if (_binding != null) {
                binding.progressSubtitle.visibility = View.GONE
                binding.tvSubtitleStatus.visibility = View.GONE
                binding.btnGenerateSubtitle.isEnabled = true
            }
        }

        // 根据处理状态恢复按钮和进度条
        if (_binding != null) {
            if (subtitleProcessing) {
                binding.btnGenerateSubtitle.isEnabled = false
                binding.progressSubtitle.visibility = View.VISIBLE
                binding.tvSubtitleStatus.visibility = View.VISIBLE
            } else {
                binding.btnGenerateSubtitle.isEnabled = true
            }
            // v3.2.67: 只有任务属于当前节目才恢复进度 UI；否则任务在后台继续，界面脱离。
            if (segmentProcessing && !segmentTaskEpisodeId.isNullOrBlank() && segmentTaskEpisodeId == currentEpisode?.id) {
                binding.btnAiSegment.isEnabled = false
                binding.progressAi.visibility = View.VISIBLE
                binding.progressAi.progress = lastSegmentProgress
                binding.tvAiStatus.visibility = View.VISIBLE
                // v2.4.145: Restore the progress text and notification when the user comes back.
                val restoreAiModel = AppSettings.getInstance(this).safeAiModel()
                val segEngineNameRestore = when (restoreAiModel) {
                    AppSettings.AI_MODEL_MNN_LLM -> "MNN-LLM"
                    AppSettings.AI_MODEL_AUDIO_VAD -> "VAD+YAMNet"
                    AppSettings.AI_MODEL_JIU_AI_TING -> "就AI听"
                    else -> "关键词"
                }
                // v2.4.150: Restore elapsed/ETA from prefs so the resumed UI/notification don't look frozen.
                val restoreProgressPrefs = getSharedPreferences(SEGMENT_PROGRESS_PREFS, MODE_PRIVATE)
                val restoreElapsedMs = restoreProgressPrefs.getLong(segmentElapsedKey(currentEpisode?.id), 0L)
                val restoreEtaMs = restoreProgressPrefs.getLong(segmentEtaKey(currentEpisode?.id), 0L)
                val restoreElapsedText = com.radio.app.utils.AudioSegmentAnalyzer.formatDurationMs(restoreElapsedMs)
                val restoreEtaText = com.radio.app.utils.AudioSegmentAnalyzer.formatDurationMs(restoreEtaMs)
                binding.tvAiStatus.text = "音频分段分析中($segEngineNameRestore) ${lastSegmentProgress}% (已用 $restoreElapsedText，预计剩余 $restoreEtaText)"
                updateSegmentNotification(lastSegmentProgress, restoreElapsedText, restoreEtaText)
                // v2.4.147: Start polling persisted progress in case the original callback was lost.
                startSegmentProgressPoller()
            } else if (segmentProcessing) {
                // v3.2.67: 任务属于其他节目——后台继续跑，当前界面不显示其进度。
                lastSegmentProgress = 0
                binding.btnAiSegment.isEnabled = true
                binding.progressAi.visibility = View.GONE
                if (isSegmentProgressText()) binding.tvAiStatus.visibility = View.GONE
            } else {
                binding.btnAiSegment.isEnabled = true
                // v2.4.148: Ensure completed episode's progress UI is hidden even if prefs
                // were updated while the Activity was destroyed.
                val currentEpisodeId = currentEpisode?.id
                val isComplete = getSharedPreferences(SEGMENT_PROGRESS_PREFS, MODE_PRIVATE)
                    .getBoolean(segmentCompleteKey(currentEpisodeId), false)
                if (isComplete) {
                    binding.progressAi.visibility = View.GONE
                    binding.tvAiStatus.visibility = if (voiceSegments.isNotEmpty()) View.VISIBLE else View.GONE
                }
            }
        }
        
        // Issue 9 (partial): the previous block re-bound the subtitle service here to resume
        // progress updates. That re-bind either restarted a cancelled task (spurious progress
        // bar racing to 100%) or attached to a running task whose callbacks were lost, leaving
        // a stuck progress bar. Stale processing state is now cleared above (cancelAiProcessing)
        // before any progress UI is shown, so no re-bind is needed here.

        // [v2.0.76] Issue 1 Fix: ALWAYS start stabilization on EVERY onResume, including config changes.
        // v2.0.75 bug: stabilization only started when serviceBound && playbackService!=null && cachedPos>0,
        // which failed during Activity recreation (config change), causing inStab=false and pos=0 to be
        // accepted as LEGIT BACK (delta=3809322 >= 300000), triggering seekTo(0) storm.
        lastOnResumeTimestampMs = System.currentTimeMillis()  // [v2.4.16] Track for stale callback detection
        val cachedPos = getSharedPreferences("player_position_cache", MODE_PRIVATE).getLong("cached_position", 0L)
        val cachedDur = getSharedPreferences("player_position_cache", MODE_PRIVATE).getLong("cached_duration", 0L)
        val cachedEpId = getSharedPreferences("player_position_cache", MODE_PRIVATE).getString("cached_episode_id", "")
        val syncTime = System.currentTimeMillis()

        // [v2.3.1] Fix progress regression/flicker on resume:
        // Check if service was already connected and had valid position BEFORE this onResume.
        // If so (normal background→foreground, Activity not destroyed), the callback was updating
        // lastDisplayedPositionMs continuously in the background, so the position is already
        // accurate. Use a SHORT stabilization (3s) instead of 5s to avoid "frozen progress" feel.
        // v2.4.41: Increased from 1s to 3s. 1s was too short - ExoPlayer may report
        // stale/zero positions for 2-3 seconds after coming back from background.
        // If service is NOT ready or position is 0 (fresh activity/recreate), use full 5s stabilization.
        val svcPos = if (serviceBound && playbackService != null) playbackService?.getCurrentPosition() ?: 0L else 0L
        val svcDur = if (serviceBound && playbackService != null) playbackService?.getDuration() ?: 0L else 0L
        val wasAlreadyConnected = serviceBound && svcPos > 2000
        jitterStabilizeMs = if (wasAlreadyConnected) 3000L else JITTER_STABILIZE_MS_DEFAULT  // v2.4.41: 1s→3s
        jitterSyncTimeMs = syncTime
        consecutiveBackwardJumps = 0
        writeJitterLog(" onResume: stabilization STARTED (${jitterStabilizeMs}ms), svcPos=$svcPos, cachedPos=$cachedPos, cachedEpId=$cachedEpId, serviceBound=$serviceBound, wasAlreadyConnected=$wasAlreadyConnected")

        // [v2.0.85] Fix: When service is not bound (svcPos=0), do NOT display stale cachedPos.
        // v2.0.76 would show cachedPos then snap to svcPos when service connects = visible flicker.
        // Now: only set UI if svcPos is valid. If service not bound yet, wait for onServiceConnected.
        // [v2.4.19] Also check if cachedEpId matches current episode - don't show stale pos from different episode
        if (svcPos > 2000) {
            // Service is bound and has valid position - sync UI immediately
            lastDisplayedPositionMs = svcPos
            jitterSyncBaseline = svcPos
            if (svcDur > 0 && _binding != null) {
                binding.seekBar.max = svcDur.toInt()
            }
            if (_binding != null) {
                binding.tvCurrentTime.text = "${formatTime(svcPos.toInt())} / ${if (svcDur > 0) formatTime(svcDur.toInt()) else "--:--"}"
                binding.seekBar.progress = svcPos.toInt()
            }
            writeJitterLog(" onResume: UI immediately synced to svcPos=$svcPos, dur=$svcDur")
        } else if (cachedPos > 0 && _binding != null && cachedEpId == currentEpisode?.id) {
            // [v2.3.1] Service not ready yet - show cached position (which we already pre-filled
            // in initViews) to prevent "00:00" gap. onServiceConnected will correct when ready.
            // [v2.4.19] Only show if cachedEpId matches current episode
            writeJitterLog(" onResume: service not ready (svcPos=$svcPos), keeping pre-filled cached=$cachedPos, waiting for onServiceConnected")
        } else {
            // [v2.4.19] Service not bound AND cached position is from a different episode (or no cache)
            // Don't show stale position - reset to 0 and wait for valid callback
            lastDisplayedPositionMs = 0
            writeJitterLog(" onResume: service not bound, cachedEpId=$cachedEpId != currentEpId=${currentEpisode?.id}, NOT showing stale cachedPos=$cachedPos")
        }

        // [v2.4.17] Sync title from service's currentEpisode to prevent stale title after background episode switch
        if (serviceBound && playbackService != null) {
            try {
                val svcEpisode = playbackService?.getCurrentEpisode()
                if (svcEpisode != null && svcEpisode.id != currentEpisode?.id) {
                    writeJitterLog(" onResume: syncing episode from service: ${svcEpisode.title} (id=${svcEpisode.id}), was: ${currentEpisode?.title}")
                    currentEpisode = svcEpisode
                    lastDisplayedPositionMs = 0
                    lastJitterEpisodeId = svcEpisode.id
                    val newIdx = episodeList.indexOfFirst { it.id == svcEpisode.id }
                    if (newIdx >= 0) currentEpisodeIndex = newIdx
                    updateUI()
                }
            } catch (e: Exception) {
                writeJitterLog(" onResume: failed to sync episode: ${e.message}")
            }
        }

        restoreBackgroundResults()

        // [v2.4.3] Delayed retry: if subtitles exist in DB but weren't loaded on first pass
        // (possible DB timing issue on cold start), retry after 1.5 seconds.
        positionUpdateHandler.postDelayed({
            if (_binding != null && subtitleTranscripts.isEmpty()) {
                val ep = currentEpisode
                if (ep != null) {
                    val dbHelper = RadioDatabaseHelper.getInstance(this)
                    val dbTranscripts = dbHelper.getTranscripts(ep.id)
                    if (dbTranscripts.isNotEmpty()) {
                        android.util.Log.d("PlayerActivity", "restoreSubtitles delayed retry: found ${dbTranscripts.size} transcripts")
                        subtitleTranscripts = dbTranscripts
                        subtitleBroadcastList.clear()
                        subtitleBroadcastList.addAll(dbTranscripts)
                        subtitleAdapter?.setTranscripts(subtitleTranscripts)
                        // [v2.4.12] Show engine info in subtitle title
                        // [v2.4.31] Append total processing time & speed ratio from DB
                        val retryInfo = dbHelper.getTranscriptEngineInfo(ep.id)
                        binding.tvSubtitleTitle.text = formatSubtitleTitle(retryInfo.engineName, retryInfo.processingTimeMs, retryInfo.audioDurationMs)
                        binding.tvSubtitleTitle.visibility = View.VISIBLE
                        binding.recyclerSubtitles.visibility = View.VISIBLE
                    }
                }
            }
        }, 1500)
    }

    private fun restoreBackgroundResults() {
        val episode = currentEpisode ?: return
        if (episode.id.isBlank()) return

        val dbHelper = RadioDatabaseHelper.getInstance(this)

        // 检查AI分段结果
        val dbSegments = dbHelper.getVoiceSegments(episode.id)
        if (dbSegments.isNotEmpty()) {
            val realSegments = dbSegments.filter { !it.isSimulated }
            // v2.4.159: DB is authoritative. Replace empty/simulated/in-memory segments with DB segments.
            if (realSegments.isNotEmpty() && (voiceSegments.isEmpty() || voiceSegments.all { it.isSimulated })) {
                voiceSegments = realSegments
                updateSegmentsUI()
            }
        }
        // v2.4.159: Always restore segment model info from DB, even if segments were already
        // loaded from intent. This fixes "sometimes model info shown, sometimes not".
        restoreSegmentModelInfo()

        // 检查字幕结果
        val dbTranscripts = dbHelper.getTranscripts(episode.id)
        android.util.Log.d("PlayerActivity", "restoreSubtitles: episode=${episode.id}, found=${dbTranscripts.size} transcripts")
        if (dbTranscripts.isNotEmpty()) {
            binding.subtitleView.visibility = View.GONE  // Hide overlay
            // Issue 10 Fix 1/4: Do NOT hide recyclerSegments here. Both segments and
            // subtitles should remain visible at the same time. Hiding segments when
            // subtitles exist previously caused segments to be permanently hidden.
            // Feature A: restore subtitle RecyclerView
            subtitleTranscripts = dbTranscripts
            // [跨进程] 将广播累积列表与数据库对齐：暂停期间漏收的广播结果已落盘到 DB，
            // 这里以 DB 为准重建累积列表，避免后续广播追加时把 DB 里的字幕丢掉。
            subtitleBroadcastList.clear()
            subtitleBroadcastList.addAll(dbTranscripts)
            subtitleAdapter?.setTranscripts(subtitleTranscripts)
            // [v2.4.12] Show engine info in subtitle title
            // [v2.4.31] Append total processing time & speed ratio from DB
            val engineInfo = dbHelper.getTranscriptEngineInfo(episode.id)
            binding.tvSubtitleTitle.text = formatSubtitleTitle(engineInfo.engineName, engineInfo.processingTimeMs, engineInfo.audioDurationMs)
            binding.tvSubtitleTitle.visibility = View.VISIBLE
            binding.recyclerSubtitles.visibility = View.VISIBLE
            // Keep segments visible too (do not touch recyclerSegments visibility).
        } else {
            // Issue 8: no subtitles for this episode — hide the subtitle RecyclerView and its
            // title so the subtitle area below the button is empty, while segments stay visible.
            // [跨进程] 无字幕时同步清空广播累积列表
            subtitleBroadcastList.clear()
            binding.recyclerSubtitles.visibility = View.GONE
            binding.tvSubtitleTitle.visibility = View.GONE
        }
    }

    // Issue 10 Fix 2: Clear old subtitles when switching episodes so each episode
    // only shows its own subtitles. Call this after every currentEpisode assignment
    // that changes the episode to prevent stale subtitles from the previous episode.
    private fun clearSubtitles() {
        subtitleTranscripts = emptyList()
        lastSubtitleHighlightIdx = -1
        // [v2.4.9] Reset scroll pause state when switching episodes
        isSubtitleScrollPaused = false
        lastUserScrollTimeMs = 0L
        subtitleAdapter?.setTranscripts(emptyList())
        // [跨进程] 同步清空广播累积列表
        subtitleBroadcastList.clear()
        // [v2.3.1] Do NOT reset lastDisplayedPositionMs=0 here.
        // clearSubtitles() is called during episode switches and service reconnects.
        // Resetting the displayed position to 0 causes the progress bar to briefly
        // show 00:00 before the next onPositionTick updates it, creating a visible flicker.
        // The position is properly reset in updateUI()/onServiceConnected when needed.
        if (_binding != null) {
            binding.subtitleView.visibility = View.GONE
            binding.tvSubtitleTitle.visibility = View.GONE
            binding.recyclerSubtitles.visibility = View.GONE
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        writeJitterLog("onNewIntent: action=${intent.action}, fromNotification=${intent.getBooleanExtra("from_notification", false)}, hasEpisode=${intent.hasExtra("episode")}")
        // Update the intent so that onCreate/getIntent can use the new intent
        setIntent(intent)

        val newEpisode = intent.getSerializableExtra("episode") as? Episode
        if (newEpisode == null) {
            // v3.1.136: 检查是否来自历史列表/播放计划的独立extra（episode_id + audio_url）
            val historyEpId = intent.getStringExtra("episode_id")
            val historyAudioUrl = intent.getStringExtra("audio_url")
            if (!historyEpId.isNullOrBlank() && !historyAudioUrl.isNullOrBlank()) {
                val historyEpisode = com.radio.app.models.Episode().apply {
                    id = historyEpId
                    audioUrl = historyAudioUrl
                    title = intent.getStringExtra("title") ?: ""
                    stationId = intent.getStringExtra("station_id") ?: ""
                    stationName = intent.getStringExtra("station_name") ?: ""
                    broadcastAt = intent.getStringExtra("broadcast_at") ?: ""
                    duration = intent.getIntExtra("duration", 0).toLong()
                    programName = intent.getStringExtra("program_name") ?: ""
                }
                writeJitterLog("onNewIntent: constructed episode from history extras: ${historyEpisode.title}")
                // 保存旧节目播放位置
                val oldId = currentEpisode?.id
                val oldPos = playbackService?.getCurrentPosition() ?: 0L
                if (oldId != null && oldPos > 1000 && playbackService?.isDelayPlayActive() != true) {
                    try {
                        val dbHelper = com.radio.app.database.RadioDatabaseHelper.getInstance(this)
                        dbHelper.savePlayProgress(com.radio.app.models.PlayProgress(episodeId = oldId, progress = oldPos, recordedAt = System.currentTimeMillis()))
                    } catch (_: Exception) {}
                }
                currentEpisode = historyEpisode
                clearSubtitles()
                val newIdx = episodeList.indexOfFirst { it.id == historyEpisode.id }
                if (newIdx >= 0) currentEpisodeIndex = newIdx
                saveLastEpisode()
                if (serviceBound && playbackService != null) {
                    playbackService?.playEpisode(historyEpisode, false)
                }
                val seekMs = intent.getLongExtra("seek_position_ms", -1L)
                if (seekMs > 0) {
                    pendingSeekMs = seekMs
                    writeJitterLog("onNewIntent: history episode, will seek to $seekMs ms after playback starts")
                }
                ensureSegmentsForCurrentEpisode()
                updateUI()
                setupPreCacheList()
                restoreBackgroundResults()
                return
            }
            // Issue 1: 通知点击带来的 intent 不含 episode（v2.0.30 起 createContentIntent 不再附带
            // episode）。此时只需与服务的当前播放状态同步，不要重启播放，避免通知更新引发的抖动循环。
            writeJitterLog("onNewIntent: no episode in intent, syncing to service state")
            if (serviceBound && playbackService != null) {
                val svcEpisode = playbackService?.getCurrentEpisode()
                if (svcEpisode != null && svcEpisode.id != currentEpisode?.id) {
                    currentEpisode = svcEpisode
                    clearSubtitles()
                    val newIdx = episodeList.indexOfFirst { it.id == svcEpisode.id }
                    if (newIdx >= 0) currentEpisodeIndex = newIdx
                    updateUI()
                    restoreBackgroundResults()
                    writeJitterLog("onNewIntent: synced to service episode: ${svcEpisode.title}")
                } else {
                    writeJitterLog("onNewIntent: service playing same episode or no episode, just update UI")
                    // v2.4.38: Update jitter guard baseline to current service position.
                    // Same fix as onServiceConnected - without this, the jitter guard
                    // compares against the stale pre-onPause position, causing jitter.
                    val svcPos = playbackService?.getCurrentPosition() ?: 0L
                    lastDisplayedPositionMs = svcPos
                    jitterSyncBaseline = svcPos
                    jitterSyncTimeMs = System.currentTimeMillis()
                    consecutiveBackwardJumps = 0
                    updateUI()
                }
            } else {
                writeJitterLog("onNewIntent: service not bound, just update UI")
                updateUI()
            }
            return
        }

        // Episode provided in intent (from program list click, etc.)
        currentEpisode = newEpisode
        // Issue 10 Fix 2: clear old subtitles when switching to a new episode via intent
        clearSubtitles()
        // Update episode list from intent
        val intentEpisodes = intent.getSerializableExtra("episode_list") as? ArrayList<com.radio.app.models.Episode>
        if (!intentEpisodes.isNullOrEmpty()) {
            episodeList = intentEpisodes
            android.util.Log.d("PlayerActivity", "onNewIntent: updated episodeList from intent, size=${episodeList.size}")
        }
        val intentIndex = intent.getIntExtra("episode_index", -1)
        if (intentIndex >= 0 && intentIndex < episodeList.size) {
            currentEpisodeIndex = intentIndex
        } else {
            val idx = episodeList.indexOfFirst { it.id == newEpisode.id }
            if (idx >= 0) currentEpisodeIndex = idx
        }
        writeJitterLog("onNewIntent: updated currentEpisode to ${newEpisode.title}")
        // [v2.1.8] Check if seek_position_ms was passed from search
        val seekMs = intent.getLongExtra("seek_position_ms", -1L)
        if (seekMs > 0) {
            pendingSeekMs = seekMs
            writeJitterLog("onNewIntent: will seek to $seekMs ms after playback starts")
        }
        // [v2.1.8] Compare by episode ID, not URL.
        // The old code used isSameEpisodePlaying(audioUrl) which compares URLs,
        // but the search-constructed URL might differ from the actual playing URL
        // even for the same episode, or match for different episodes.
        val targetEpisodeId = intent.getStringExtra("target_episode_id") ?: newEpisode.id
        val currentPlayingId = playbackService?.getCurrentEpisode()?.id ?: ""
        val sameEpisode = targetEpisodeId == currentPlayingId
        writeJitterLog("onNewIntent: targetEpisodeId=$targetEpisodeId, currentPlayingId=$currentPlayingId, sameEpisode=$sameEpisode")
        if (serviceBound && playbackService != null) {
            if (sameEpisode) {
                writeJitterLog("onNewIntent: same episode already playing, skip restart")
                // v3.1.117: 即使同节目，也应确保在播放历史中
                val savedPos = getSavedPositionForEpisode(this@PlayerActivity, newEpisode.id ?: "")
                PlayHistoryUtils.recordHistory(this@PlayerActivity, newEpisode, if (savedPos > 0) savedPos else 0L)
                writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] onNewIntent(same): recorded history for ${newEpisode.title}")
                restoreBackgroundResults()
                // [v2.1.8] If same episode, seek immediately
                if (pendingSeekMs > 0) {
                    // v2.4.41: Use seek lock
                    seekTargetPositionMs = pendingSeekMs
                    lastDisplayedPositionMs = pendingSeekMs
                    isUserSeeking = true
                    consecutiveBackwardJumps = 0
                    playbackService?.seekTo(pendingSeekMs)
                    writeJitterLog("onNewIntent: same episode, executing seek to $pendingSeekMs ms")
                    pendingSeekMs = -1L
                    window.decorView.removeCallbacks(resetSeekRunnable)
                    window.decorView.postDelayed(resetSeekRunnable, 5000L)
                }
            } else {
                // [v2.1.8] Different episode - MUST call playEpisode to switch
                // v2.4.127: CRITICAL FIX — When switching to a DIFFERENT episode,
                // NEVER use seekMs from the intent as startPos. The seekMs is the
                // OLD episode's position (passed from notification/widget), not the
                // new episode's position. Using it causes "90 min showing on new episode".
                // Always use the new episode's saved position.
                // v3.1.117: 保存旧节目播放位置到历史记录
                val oldId = currentEpisode?.id
                if (oldId != null) {
                    val oldPos = playbackService?.getCurrentPosition() ?: 0L
                    PlayHistoryUtils.updatePosition(this@PlayerActivity, oldId, oldPos)
                    writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] onNewIntent: saved old episode position, id=$oldId, pos=$oldPos")
                }
                val startPos = getSavedPositionForEpisode(this, newEpisode.id)
                writeJitterLog("onNewIntent: DIFFERENT episode, calling playEpisode with startPos=$startPos (seekMs=$seekMs IGNORED — it was old episode's position)")
                if (seekMs > 0) {
                    pendingSeekMs = -1L  // Clear pendingSeekMs — it was for the old episode
                }
                playbackService?.playEpisode(newEpisode, false, startPos)
                // v3.1.117: 记录播放历史
                PlayHistoryUtils.recordHistory(this@PlayerActivity, newEpisode, if (startPos > 0) startPos else 0L)
            }
        } else {
            // Service not bound yet - episode will be played when service connects
            writeJitterLog("onNewIntent: service not bound, will play when connected: ${newEpisode.title}")
            // v3.1.117: 服务未绑定时也先记录历史，避免服务连接后同步丢失
            val savedPos = getSavedPositionForEpisode(this@PlayerActivity, newEpisode.id ?: "")
            PlayHistoryUtils.recordHistory(this@PlayerActivity, newEpisode, if (savedPos > 0) savedPos else 0L)
            writeEpisodeLog("[${com.radio.app.RadioApplication.appVersionTag()}] onNewIntent(not bound): recorded history for ${newEpisode.title}")
        }
        updateUI()
    }

    override fun onPause() {
        super.onPause()
        writeJitterLog("onPause")
        // v3.2.86: 关闭主线程帧监控
        try { playbackService?.setUiVisible(false) } catch (_: Exception) {}
        // [跨进程] 注销字幕广播接收器（下次 onResume 会重新注册）
        if (subtitleReceiverRegistered) {
            try {
                unregisterReceiver(subtitleReceiver)
            } catch (_: Exception) {}
            subtitleReceiverRegistered = false
        }
        // Feature B: stop position update when activity is not visible
        positionUpdateHandler.removeCallbacks(positionUpdateRunnable)
        // [v2.0.73] Issue 1 Fix: Only cache position when player is prepared and position is valid.
        // During episode switches, player reports position=1197ms or 0ms which corrupts the cache,
        // causing resume to seek to beginning instead of last valid position.
        // [v2.0.84] Fix: Reverted v2.0.83's change to use lastDisplayedPositionMs.
        // v2.0.83 cached uiPos, but STAB-HOLD could pin uiPos at a stale forward position
        // (e.g., 44s ahead of svcPos after skipBackward), corrupting the cache.
        // Now cache svcPos (actual playback position), which is correct even after skipBackward.
        if (serviceBound && playbackService != null) {
            val isPrepared = playbackService?.isPrepared() ?: false
            var pos = playbackService?.getCurrentPosition() ?: 0L
            val dur = playbackService?.getDuration() ?: 0L
            val epId = currentEpisode?.id ?: ""
            // v2.4.49: Fix position going backward on app switch.
            // The service sometimes reports a momentary backward position (e.g., 6108984
            // when actual is 6213253) due to buffering or re-prepare. This wrong position
            // was saved to cache, causing "回退进度" on next app return.
            // Fix: If service position is >10s behind lastDisplayedPositionMs, use the
            // last displayed position instead (which was verified by jitter guard).
            if (isPrepared && pos > 0 && lastDisplayedPositionMs > pos + 10000L) {
                writeJitterLog(" onPause: service pos=$pos is behind display=$lastDisplayedPositionMs by ${lastDisplayedPositionMs - pos}ms, using display pos")
                pos = lastDisplayedPositionMs
            }
            // v2.4.35: Cache position even at 0 seconds - previously required pos > 5000
            // which meant if user was at the beginning, position was never cached.
            // Now only skip if not prepared or episode unknown.
            if (isPrepared && epId.isNotBlank()) {
                lastDisplayedPositionMs = pos
                if (playbackService?.isDelayPlayActive() == true) {
                    // v3.2.93: 延播 5 分钟期间不写该节目进度缓存（历史位置照常更新）
                    if (pos > 0) PlayHistoryUtils.updatePosition(this@PlayerActivity, epId, pos)
                    writeJitterLog("onPause: SKIP position cache (delay-play active, pos=$pos, epId=$epId)")
                } else {
                    getSharedPreferences("player_position_cache", MODE_PRIVATE).edit()
                        .putLong("cached_position", pos)
                        .putLong("cached_duration", dur)
                        .putString("cached_episode_id", epId)
                        .apply()
                    // v3.1.117: 更新播放历史中的最后播放位置
                    if (pos > 0) {
                        PlayHistoryUtils.updatePosition(this@PlayerActivity, epId, pos)
                    }
                    writeJitterLog("onPause: cached position=$pos (uiPos=$lastDisplayedPositionMs), duration=$dur, episodeId=$epId (prepared=true)")
                }
            } else {
                writeJitterLog("onPause: SKIPPED position cache (prepared=$isPrepared, pos=$pos, dur=$dur, epId=$epId) - keeping previous cache")
            }
        }
    }

    override fun onStop() {
        super.onStop()
        writeJitterLog("onStop: isFinishing=$isFinishing")
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        writeJitterLog("onSaveInstanceState: called")
    }

    override fun onDestroy() {
        super.onDestroy()
        // Issue 1 (partial) Fix 5: isFinishing=false means the system killed the Activity
        // (memory pressure / config change); isFinishing=true means the app/user finished it.
        writeJitterLog("onDestroy: isFinishing=$isFinishing")
        setPlaybackInProgress(this, null)
        try {
            LocalBroadcastManager.getInstance(this).unregisterReceiver(fingerprintResultReceiver)
        } catch (_: Exception) {}
        try {
            LocalBroadcastManager.getInstance(this).unregisterReceiver(episodeActionReceiver)
        } catch (_: Exception) {}
        // v2.4.45: Unregister segment cancel receiver
        try { unregisterReceiver(segmentCancelReceiver) } catch (_: Exception) {}
        // v2.4.140: If AI segmentation is still running, keep the notification alive so the user
        // can see background progress after exiting the player. Only cancel it when the task is
        // truly finished (handled by finishAiProcessing) or was not running at all.
        if (!segmentProcessing) {
            cancelSegmentNotification()
        } else {
            android.util.Log.d("PlayerActivity", "onDestroy: segmentProcessing=true, keeping segment notification alive")
            writeJitterLog("onDestroy: segmentProcessing=true, keeping segment notification alive")
        }
        try {
            LocalBroadcastManager.getInstance(this).unregisterReceiver(episodeChangedReceiver)
        } catch (_: Exception) {}
        cacheProgressRunnable?.let { cacheProgressHandler?.removeCallbacks(it) }
        // Feature B: stop position update
        positionUpdateHandler.removeCallbacks(positionUpdateRunnable)
        if (serviceBound) {
            playbackService?.setCallback(null)
            unbindService(serviceConnection)
            serviceBound = false
        }
        if (subtitleServiceBound) {
            unbindService(subtitleServiceConnection)
            subtitleServiceBound = false
        }
        _binding = null
    }

    // Feature B: update highlight for both subtitle and segment lists based on current playback position
    private fun updateCurrentPositionHighlight() {
        if (_binding == null) return
        val pos = currentPlaybackPositionMs

        // [v2.4.9] Check if subtitle scroll pause has expired
        if (isSubtitleScrollPaused) {
            val elapsed = System.currentTimeMillis() - lastUserScrollTimeMs
            if (elapsed >= subtitleScrollPauseDurationMs) {
                // Pause expired, resume auto-jump
                isSubtitleScrollPaused = false
            }
        }

        // Update subtitle highlight - only if index changed
        // [v2.4.9] Skip auto-scroll if user is manually scrolling (pause active)
        if (subtitleTranscripts.isNotEmpty()) {
            val subtitleIdx = findClosestTranscriptIndex(pos)
            if (subtitleIdx != lastSubtitleHighlightIdx) {
                lastSubtitleHighlightIdx = subtitleIdx
                subtitleAdapter?.setCurrentHighlightIndex(subtitleIdx)
                // Only auto-scroll to position if user is NOT in scroll-pause period
                if (subtitleIdx >= 0 && !isSubtitleScrollPaused) {
                    binding.recyclerSubtitles.post {
                        (binding.recyclerSubtitles.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(subtitleIdx, 0)
                    }
                }
            }
        }

        // Update segment highlight - only if index changed
        if (voiceSegments.isNotEmpty()) {
            val segIdx = findClosestSegmentIndex(pos)
            if (segIdx != lastSegmentHighlightIdx) {
                lastSegmentHighlightIdx = segIdx
                segmentAdapter?.setCurrentSegmentIndex(segIdx)
                if (segIdx >= 0) {
                    binding.recyclerSegments.post {
                        (binding.recyclerSegments.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(segIdx, 0)
                    }
                }
            }
        }
    }

    private fun findClosestTranscriptIndex(positionMs: Long): Int {
        // First, find transcript that contains the position
        for (i in subtitleTranscripts.indices) {
            val t = subtitleTranscripts[i]
            if (t.startTime <= positionMs && (t.endTime > positionMs || t.endTime == 0L)) {
                return i
            }
        }
        // Fallback: find closest start time
        var closestIdx = -1
        var closestDiff = Long.MAX_VALUE
        for (i in subtitleTranscripts.indices) {
            val t = subtitleTranscripts[i]
            val diff = kotlin.math.abs(t.startTime - positionMs)
            if (diff < closestDiff) {
                closestDiff = diff
                closestIdx = i
            }
        }
        return closestIdx
    }

    private fun findClosestSegmentIndex(positionMs: Long): Int {
        // First, find segment that contains the position
        for (i in voiceSegments.indices) {
            val s = voiceSegments[i]
            if (s.start <= positionMs && (s.end > positionMs || s.end == 0L)) {
                return i
            }
        }
        // Fallback: find closest start time
        var closestIdx = -1
        var closestDiff = Long.MAX_VALUE
        for (i in voiceSegments.indices) {
            val s = voiceSegments[i]
            val diff = kotlin.math.abs(s.start - positionMs)
            if (diff < closestDiff) {
                closestDiff = diff
                closestIdx = i
            }
        }
        return closestIdx
    }

    // Feature A: Subtitle entry adapter for RecyclerView
    inner class SubtitleEntryAdapter : RecyclerView.Adapter<SubtitleEntryAdapter.ViewHolder>() {

        private var transcripts: List<Transcript> = emptyList()
        private var highlightedIndex: Int = -1
        // [功能2] 使用函数类型替代 interface（interface 不允许在 inner class 中定义）
        private var itemLongClickListener: ((Int, Transcript) -> Unit)? = null

        /**
         * [功能2] 注册长按监听器。
         */
        fun setOnItemLongClickListener(listener: (Int, Transcript) -> Unit) {
            this.itemLongClickListener = listener
        }

        fun setTranscripts(transcripts: List<Transcript>) {
            // Issue 10 Fix 3: replace the list (do not append) and keep a defensive
            // copy so external mutations cannot affect the adapter's data set.
            this.transcripts = transcripts.toList()
            highlightedIndex = -1
            lastSubtitleHighlightIdx = -1
            notifyDataSetChanged()
        }

        fun setCurrentHighlightIndex(index: Int) {
            val old = this.highlightedIndex
            this.highlightedIndex = index
            if (old >= 0 && old < transcripts.size) notifyItemChanged(old)
            if (index >= 0 && index < transcripts.size) notifyItemChanged(index)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context).inflate(
                android.R.layout.simple_list_item_2, parent, false
            )
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val transcript = transcripts[position]
            holder.tvTimestamp.text = formatTimeMs(transcript.startTime)
            holder.tvText.text = transcript.text ?: ""

            val ctx = holder.itemView.context
            if (position == highlightedIndex) {
                holder.itemView.setBackgroundColor(ContextCompat.getColor(ctx, android.R.color.holo_blue_light))
            } else {
                holder.itemView.setBackgroundColor(Color.TRANSPARENT)
            }

            // Feature C: click to seek
            holder.itemView.setOnClickListener {
                // v2.4.41: Use seek lock to prevent jitter
                val targetPos = transcript.startTime
                isUserSeeking = true
                seekTargetPositionMs = targetPos
                lastDisplayedPositionMs = targetPos
                consecutiveBackwardJumps = 0
                writeJitterLog(" transcriptClick: seekTarget=$targetPos")
                playbackService?.seekTo(targetPos)
                window.decorView.removeCallbacks(resetSeekRunnable)
                window.decorView.postDelayed(resetSeekRunnable, 5000L)
            }
            // [功能2] 长按字幕提取关键词
            holder.itemView.setOnLongClickListener {
                itemLongClickListener?.invoke(position, transcript)
                true
            }
        }

        override fun getItemCount(): Int = transcripts.size

        private fun formatTimeMs(ms: Long): String {
            val totalSeconds = (ms / 1000).toInt()
            val hours = totalSeconds / 3600
            val minutes = (totalSeconds % 3600) / 60
            val seconds = totalSeconds % 60
            return String.format("%02d:%02d:%02d", hours, minutes, seconds)
        }

        inner class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val tvTimestamp: TextView = view.findViewById(android.R.id.text1)
            val tvText: TextView = view.findViewById(android.R.id.text2)
        }
    }
}