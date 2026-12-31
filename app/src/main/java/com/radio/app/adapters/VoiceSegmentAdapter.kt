package com.radio.app.adapters

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.radio.app.R
import com.radio.app.models.VoiceSegment

class VoiceSegmentAdapter : RecyclerView.Adapter<VoiceSegmentAdapter.ViewHolder>() {

    private var segments: List<VoiceSegment> = emptyList()
    private var listener: OnSegmentClickListener? = null
    private var itemLongClickListener: OnItemLongClickListener? = null
    private var currentSegmentIndex = -1
    // v3.2.128: 当前节目已有小节目的起止区间，用于片段行"小节目"徽标
    private var miniRanges: List<Pair<Long, Long>> = emptyList()

    interface OnSegmentClickListener {
        fun onSegmentClick(position: Int, segment: VoiceSegment)
        fun onSegmentLongClick(position: Int, segment: VoiceSegment)
    }

    /**
     * [功能1] 独立的长按监听接口，用于弹出"标记为干货/水货"对话框。
     * 设置后将优先于 OnSegmentClickListener.onSegmentLongClick 触发。
     */
    interface OnItemLongClickListener {
        fun onItemLongClick(position: Int, segment: VoiceSegment)
    }

    fun setSegments(segments: List<VoiceSegment>?) {
        this.segments = segments ?: emptyList()
        notifyDataSetChanged()
    }

    /** v3.2.128: 小节目起止区间（与片段区间有任何重叠即显示"小节目"徽标） */
    fun setMiniProgramRanges(ranges: List<Pair<Long, Long>>) {
        miniRanges = ranges
        notifyDataSetChanged()
    }

    /**
     * [功能1] 注册长按监听器。长按分段时回调，由调用方弹出标记对话框。
     */
    fun setOnItemLongClickListener(listener: OnItemLongClickListener) {
        this.itemLongClickListener = listener
    }

    fun setCurrentSegmentIndex(index: Int) {
        val old = this.currentSegmentIndex
        this.currentSegmentIndex = index
        if (old >= 0 && old < segments.size) notifyItemChanged(old)
        if (index >= 0 && index < segments.size) notifyItemChanged(index)
    }

    fun setOnSegmentClickListener(listener: OnSegmentClickListener) {
        this.listener = listener
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_voice_segment, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val segment = segments[position]
        holder.tvTimeRange.text = "${formatTime(segment.start)} - ${formatTime(segment.end)}"
        holder.tvLabel.text = segment.label ?: ""

        val isDry = segment.isEffectiveDry()
        // v3.2.70: 分段详情标注判水原因——水分段显示"水分·指纹命中/模型判水/漏判召回/手动标记"
        // v3.2.75: 兜底切分段特殊标记——PCM缺失/再生失败时按上限等分切开的段，未做音频分析，
        // 用橙色文本"+兜底切分"醒目标注，与正常分析段区分
        val reason = if (isDry) null else segment.judgementReason()
        val baseType = if (isDry) "干货" else "水分·${reason ?: "未知"}"
        holder.tvType.text = if (segment.isFallbackSplit) "$baseType·兜底切分" else baseType

        // v3.2.77: 去重key不再显示在列表行（用户要求），改为长按菜单"复制指纹去重key"项，
        // 点击菜单复制。列表行恒隐藏，同时移除该行的点击/长按分发（v3.2.71/v3.2.72 逻辑退役）。
        holder.tvHitKey.visibility = View.GONE
        holder.tvHitKey.setOnClickListener(null)
        holder.tvHitKey.setOnLongClickListener(null)

        // v3.2.128: 片段落在任一小节目区间（含单点标注）内/有重叠 → 显示"小节目"徽标
        val hasMini = miniRanges.any { (s, e) ->
            val ee = if (e > s) e else s
            maxOf(segment.start, s) < minOf(segment.end, ee) || (s in segment.start..segment.end)
        }
        holder.tvMiniBadge.visibility = if (hasMini) View.VISIBLE else View.GONE

        val ctx = holder.itemView.context
        val typedValue = android.util.TypedValue()
        val theme = ctx.theme
        val successColor = if (theme.resolveAttribute(R.attr.appSuccess, typedValue, true)) typedValue.data else ContextCompat.getColor(ctx, android.R.color.holo_green_dark)
        val warningColor = if (theme.resolveAttribute(R.attr.appWarning, typedValue, true)) typedValue.data else ContextCompat.getColor(ctx, android.R.color.holo_orange_dark)
        // v3.2.75: 兜底切分段强制用警告色（橙），与正常绿(干货)/橙(水分)区分开的醒目提示
        holder.tvType.setTextColor(
            when {
                segment.isFallbackSplit -> warningColor
                isDry -> successColor
                else -> warningColor
            }
        )

        if (segment.isManuallyMarked) {
            holder.ivManualMark.visibility = View.VISIBLE
            holder.ivManualMark.setImageResource(if (isDry) R.drawable.ic_manual_dry else R.drawable.ic_manual_water)
        } else {
            holder.ivManualMark.visibility = View.GONE
        }

        if (position == currentSegmentIndex) {
            holder.itemView.alpha = 1.0f
            val primaryColor = if (theme.resolveAttribute(android.R.attr.colorPrimary, typedValue, true)) typedValue.data else 0
            holder.itemView.setBackgroundColor(primaryColor)
        } else {
            holder.itemView.alpha = 0.8f
            holder.itemView.setBackgroundColor(0)
        }

        holder.itemView.setOnClickListener {
            listener?.onSegmentClick(position, segment)
        }
        holder.itemView.setOnLongClickListener {
            // [功能1] 优先使用独立的 OnItemLongClickListener；未设置时回退到旧回调。
            if (itemLongClickListener != null) {
                itemLongClickListener?.onItemLongClick(position, segment)
            } else {
                listener?.onSegmentLongClick(position, segment)
            }
            true
        }
    }

    override fun getItemCount(): Int = segments.size

    private fun formatTime(ms: Long): String {
        val s = (ms / 1000).toInt()
        return String.format("%02d:%02d", s / 60, s % 60)
    }

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val tvTimeRange: TextView = view.findViewById(R.id.tv_time_range)
        val tvLabel: TextView = view.findViewById(R.id.tv_label)
        val tvType: TextView = view.findViewById(R.id.tv_type)
        val ivManualMark: ImageView = view.findViewById(R.id.iv_manual_mark)
        val tvHitKey: TextView = view.findViewById(R.id.tv_hit_key)
        // v3.2.128: 小节目徽标
        val tvMiniBadge: TextView = view.findViewById(R.id.tv_mini_badge)
    }
}
