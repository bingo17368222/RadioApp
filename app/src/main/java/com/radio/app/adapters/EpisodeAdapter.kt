package com.radio.app.adapters

import android.content.Context
import android.graphics.Color
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.radio.app.R
import com.radio.app.models.AppSettings
import com.radio.app.models.Episode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class EpisodeAdapter(
    private val ctx: Context,
    private val episodes: List<Episode>,
    private val listener: OnEpisodeClickListener?
) : RecyclerView.Adapter<EpisodeAdapter.ViewHolder>() {

    interface OnEpisodeClickListener {
        fun onEpisodeClick(e: Episode)
        fun onEpisodeLongClick(e: Episode)
    }

    // [v2.0.43] Issue 4: Currently playing episode ID for highlight
    var currentlyPlayingId: String? = null
    var currentlyPlayingUrl: String? = null

    private val dateIn = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.getDefault())
    private val dateOut = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val settings = AppSettings.getInstance(ctx)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(ctx).inflate(R.layout.item_episode, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val episode = episodes[position]
        // [v2.0.43] Issue 4: Highlight currently playing episode
        val isPlaying = episode.id == currentlyPlayingId || episode.audioUrl == currentlyPlayingUrl

        holder.tvTitle.text = if (isPlaying) "▶ ${episode.title}" else episode.title

        val timeText = try {
            val date: Date? = dateIn.parse(episode.broadcastAt)
            date?.let { dateOut.format(it) } ?: episode.broadcastAt
        } catch (_: Exception) {
            episode.broadcastAt
        }
        holder.tvTime.text = timeText

        // v3.1.119: 预缓存已将节目时长入库，若duration为0则从数据库获取
        var durationSec = episode.duration
        if (durationSec <= 0) {
            try {
                val dbHelper = com.radio.app.database.RadioDatabaseHelper.getInstance(ctx)
                val dbEp = dbHelper.getEpisodeInfo(episode.id ?: "")
                if (dbEp != null && dbEp.duration > 0) {
                    durationSec = dbEp.duration
                }
            } catch (_: Exception) {}
        }
        val durationMin = durationSec / 60
        // v3.1.40: Always prefer DB segment count over episode's in-memory segments.
        // API returns episodes with 8 dummy segments (generateSimpleSegments), which would
        // overwrite the actual segmentation count from patrol/pre-segmentation.
        // v3.1.168-fix: 优先查segment_analysis_info.segment_count，再查voiceSegments真实分段数，最后回退内存
        var segments = 0
        try {
            val dbHelper = com.radio.app.database.RadioDatabaseHelper.getInstance(ctx)
            // 1. 从segment_analysis_info表读取（分段完成后这里一定有值）
            val analysis = dbHelper.getSegmentAnalysisInfo(episode.id ?: "")
            if (analysis != null && analysis.segmentCount > 0) {
                segments = analysis.segmentCount
            }
            // v3.2.52-fix: analysis 记录存在但 segmentCount=0（清理/写入中断残留）时，
            // 原逻辑不再回退读 voiceSegments → segments=0，节目单页有分段却不显示片段数
            // （用户报 09-16-9"只显示已缓存"）。改为只要 analysis 没给出有效数就回退
            // 读 voiceSegments 真实分段，读到后回写 episode_info。
            if (segments == 0) {
                // 2. 从voiceSegments表读取真实分段（非模拟）
                val dbSegments = dbHelper.getVoiceSegments(episode.id)
                segments = dbSegments.filter { !it.isSimulated }.size
                // 3. 如果真实分段数>0，更新到episode_info表供后续读取
                if (segments > 0) {
                    dbHelper.updateEpisodeSegmentCount(episode.id ?: "", segments)
                }
            }
            // v3.2.53-fix: 第4级兜底读 episode_info.segment_count。
            // 该字段在每条分段完成路径（preSegmentAudio/postSegmentKeyword/PlayerActivity）
            // 都会同步写入，是 v2.4.44 设计的节目单显示字段，但适配器此前从未读取；
            // 上面两表任一查询失败或数据缺失时它仍可用，补上最后一级保证有分段必显示。
            if (segments == 0) {
                segments = dbHelper.getEpisodeSegmentCount(episode.id ?: "")
            }
            // v3.2.54-fix: 第5级——同音频另一版本 ID 兜底（ID 断层根因修复）。
            // 同一音频在 episode_info 可能存在构造版（预缓存序号）与 API 版两条记录、
            // audioUrl 相同但 ID 序号不同（如 09-16 下班路上：分段存 -9、节目单去重后
            // 行是 API 版序号）。按行 ID 四级全空时，用 audioUrl 找到另一版本 ID 再查
            // 分段，读到后回写主 ID 的段数，下次第4级直接命中。
            if (segments == 0) {
                val url = episode.audioUrl
                if (!url.isNullOrBlank()) {
                    val altId = dbHelper.getEpisodeIdByAudioUrl(url, episode.id)
                    if (!altId.isNullOrEmpty()) {
                        val altAnalysis = dbHelper.getSegmentAnalysisInfo(altId)
                        if (altAnalysis != null && altAnalysis.segmentCount > 0) {
                            segments = altAnalysis.segmentCount
                        } else {
                            segments = dbHelper.getVoiceSegments(altId).filter { !it.isSimulated }.size
                        }
                        if (segments > 0) {
                            dbHelper.updateEpisodeSegmentCount(episode.id ?: "", segments)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            // v3.2.53-fix: 异常原样静默吞掉 → 有分段也显示0且无从定位（用户报 09-16-9
            // "只显示已缓存"时无法判断是查询异常还是数据缺失）。记录日志便于复现时定位。
            Log.w("EpisodeAdapter", "load segment info failed: id=${episode.id}, ${e.message}")
        }
        if (segments == 0) {
            // Fallback to episode's in-memory segments if DB is empty
            segments = episode.voiceSegments?.size ?: 0
        }
        val desc = if (segments > 0) "${durationMin}分钟 · ${segments}片段" else "${durationMin}分钟"
        holder.tvDescription.text = desc

        // 不喜欢状态 - 按节目ID或名称判断（每天该节目都不喜欢）
        val isDisliked = settings.isDisliked(episode.id) || settings.isDislikedByTitle(episode.stationId, episode.title)
        if (isDisliked) {
            holder.itemView.alpha = 0.5f
            holder.tvTitle.setTextColor(Color.parseColor("#999999"))
            holder.tvDislikeIndicator.visibility = View.VISIBLE
        } else {
            holder.itemView.alpha = 1.0f
            holder.tvTitle.setTextColor(ctx.resources.getColor(android.R.color.black, null))
            holder.tvDislikeIndicator.visibility = View.GONE
        }

        // [v2.0.43] Issue 4: Apply highlight for currently playing episode (after dislike check)
        if (isPlaying) {
            val accentColor = try {
                val tv = android.util.TypedValue()
                ctx.theme.resolveAttribute(android.R.attr.colorPrimary, tv, true)
                tv.data
            } catch (_: Exception) { Color.parseColor("#7ED321") }
            val tint = Color.argb(180, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
            // v3.1.246: 保持卡片圆角，高亮用带圆角的背景（参考蜻蜓FM卡片选中态）
            val density = ctx.resources.displayMetrics.density
            val highlightBg = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = 12f * density
                setColor(tint)
            }
            holder.itemView.background = highlightBg
            holder.tvTitle.setTypeface(null, android.graphics.Typeface.BOLD)
            holder.tvTitle.setTextColor(accentColor)
            holder.tvPlayingIndicator.text = "正在播放"
            holder.tvPlayingIndicator.setTextColor(accentColor)
            holder.tvPlayingIndicator.visibility = View.VISIBLE
            holder.btnPlay.setImageResource(android.R.drawable.ic_media_pause)
            holder.btnPlay.setColorFilter(accentColor)
        } else {
            holder.itemView.background = holder.originalBackground
            holder.tvTitle.setTypeface(null, android.graphics.Typeface.NORMAL)
            holder.tvPlayingIndicator.visibility = View.GONE
            holder.btnPlay.clearColorFilter()
            // v3.2.132: 畸形地址（含 [ ] " 空格等）等同无音频，不显示「可播放」图标
            if (!com.radio.app.utils.PlayUrlSanity.isValid(episode.audioUrl)) {
                holder.btnPlay.setImageResource(android.R.drawable.ic_menu_info_details)
            } else {
                holder.btnPlay.setImageResource(android.R.drawable.ic_media_play)
            }
        }

        // 检查是否已缓存
        // v3.2.132: 畸形地址不当缓存文件名（否则会提取出带引号方括号的怪名字）
        val safeAudioUrl = com.radio.app.utils.PlayUrlSanity.sanitize(episode.audioUrl)
        val cacheFileName = if (safeAudioUrl == null) "" else try {
            val url = java.net.URL(safeAudioUrl)
            url.path.substringAfterLast("/")
        } catch (e: Exception) {
            safeAudioUrl.substringAfterLast("/")
        }
        // [v2.1.1] Use centralized cache dir from RadioApplication
        val cacheFile = java.io.File(com.radio.app.RadioApplication.getEpisodesCacheDir(ctx), cacheFileName)
        val isCached = cacheFileName.isNotBlank() && cacheFile.exists() && cacheFile.length() > 1024
        // v3.2.118: 第三态「缓存异常」——源文件结构损坏（缺 moov 等）已被判坏。
        // 与文件存在性解耦：文件可能已被删除腾空间，只要坏文件标记仍在有效期内就显示这一态；
        // 优先级高于「已缓存 / 缓存 5 分钟」——那个文件根本放不出来，不能再给用户"已备好"的错觉。
        val isBadCache = com.radio.app.services.RadioPlaybackService
            .isBadCacheFile(ctx, cacheFileName)
        if (isBadCache) {
            holder.tvCachedIndicator.text = "缓存异常"
            holder.tvCachedIndicator.setTextColor(Color.parseColor("#F44336"))
            holder.tvCachedIndicator.visibility = View.VISIBLE
        } else if (isCached) {
            // v3.2.106: 延播"只下载前 5 分钟"的缓存单独显示"缓存 5 分钟"，与整档"已缓存"区分
            val isPartialDelayCache = com.radio.app.services.RadioPlaybackService
                .isDelayPlayPartialCacheFile(ctx, cacheFileName)
            if (isPartialDelayCache) {
                holder.tvCachedIndicator.text = "缓存 5 分钟"
                holder.tvCachedIndicator.setTextColor(Color.parseColor("#00ACC1"))
            } else {
                holder.tvCachedIndicator.text = "已缓存"
                holder.tvCachedIndicator.setTextColor(Color.parseColor("#4CAF50"))
            }
            holder.tvCachedIndicator.visibility = View.VISIBLE
        } else {
            holder.tvCachedIndicator.visibility = View.GONE
        }

        // v3.2.124: 调休/时间冲突日的虚拟节目独立标识（位置与「缓存 5 分钟」「缓存异常」徽标对齐）；
        // 源站该时段无音频时同一徽标直接标注「无音频」，不伪造可播地址。
        val isVirtual = com.radio.app.utils.VirtualSchedule.isVirtualId(episode.id)
        if (isVirtual) {
            val noAudio = episode.audioUrl.isNullOrBlank()
            holder.tvVirtualIndicator.text = if (noAudio) "调休虚拟·无音频" else "调休虚拟"
            holder.tvVirtualIndicator.setTextColor(Color.parseColor(if (noAudio) "#9E9E9E" else "#7E57C2"))
            holder.tvVirtualIndicator.visibility = View.VISIBLE
        } else {
            holder.tvVirtualIndicator.visibility = View.GONE
        }

        // [v2.4.18] Check subtitle status: "完整字幕" (complete) vs "部分字幕" (incomplete) vs none
        val subtitleStatus = try {
            val dbHelper = com.radio.app.database.RadioDatabaseHelper.getInstance(ctx)
            when {
                dbHelper.hasCompleteSubtitles(episode.id) -> "complete"
                dbHelper.getTranscripts(episode.id).isNotEmpty() -> "partial"
                else -> "none"
            }
        } catch (e: Exception) {
            "none"
        }
        when (subtitleStatus) {
            "complete" -> {
                holder.tvSubtitleIndicator.text = "完整字幕"
                holder.tvSubtitleIndicator.setTextColor(android.graphics.Color.parseColor("#4CAF50"))
                holder.tvSubtitleIndicator.visibility = View.VISIBLE
            }
            "partial" -> {
                holder.tvSubtitleIndicator.text = "部分字幕"
                holder.tvSubtitleIndicator.setTextColor(android.graphics.Color.parseColor("#FF9800"))
                holder.tvSubtitleIndicator.visibility = View.VISIBLE
            }
            else -> {
                holder.tvSubtitleIndicator.visibility = View.GONE
            }
        }

        // [v2.4.14] Check if episode is marked as "no preprocessing needed"
        val isNoPreprocess = AppSettings.getInstance(ctx).isNoPreprocess(episode.id)
        if (isNoPreprocess) {
            holder.tvNoPreprocessIndicator.visibility = View.VISIBLE
        } else {
            holder.tvNoPreprocessIndicator.visibility = View.GONE
        }

        holder.itemView.setOnClickListener { listener?.onEpisodeClick(episode) }
        holder.itemView.setOnLongClickListener {
            listener?.onEpisodeLongClick(episode)
            true
        }
    }

    override fun getItemCount(): Int = episodes.size

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val originalBackground: android.graphics.drawable.Drawable = view.background
        val tvTime: TextView = view.findViewById(R.id.tv_time)
        val tvTitle: TextView = view.findViewById(R.id.tv_title)
        val tvDescription: TextView = view.findViewById(R.id.tv_description)
        val btnPlay: ImageView = view.findViewById(R.id.btn_play)
        val tvDislikeIndicator: TextView = view.findViewById(R.id.tv_dislike_indicator)
        val tvCachedIndicator: TextView = view.findViewById(R.id.tv_cached_indicator)
        val tvVirtualIndicator: TextView = view.findViewById(R.id.tv_virtual_indicator)
        val tvSubtitleIndicator: TextView = view.findViewById(R.id.tv_subtitle_indicator)
        val tvNoPreprocessIndicator: TextView = view.findViewById(R.id.tv_no_preprocess_indicator)
        val tvPlayingIndicator: TextView = view.findViewById(R.id.tv_playing_indicator)
    }
}