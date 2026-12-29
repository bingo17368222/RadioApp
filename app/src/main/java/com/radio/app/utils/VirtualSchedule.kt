package com.radio.app.utils

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.radio.app.RadioApplication
import com.radio.app.database.RadioDatabaseHelper
import com.radio.app.models.Episode
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * v3.2.124: 调休/时间冲突日的「虚拟节目单」。
 *
 * 触发条件（只在一个方向使用）：
 *  - 该日被判为**工作日**（WorkdayCalendar.isNonWorkday=false）；
 *  - 源站当天给的却是周末式"按大时段打包"的整档文件（例如 15:00-18:00、18:00-24:00 各一个文件），
 *    与工作日模板的时段结构对不上。
 * 此时按工作日模板生成一套虚拟节目条目（时段、标题与平时一致），每条按"墙钟位置"映射到
 * 源站整档文件的时间区间，跨两个文件的就记录两段，播/缓存时本地拼接。
 *
 * 反向（工作日被放假）不做虚拟节目单：那种日子只做「无需预处理」标记，节目单按源站原样显示。
 *
 * 设计约束：
 *  - 模板不硬编码：从同电台最近一个"结构正常的工作日"（DB episode_info 历史）推导时段+标题；
 *  - 映射不硬编码 15-18/18-24：只用当天源站实际返回的节目 startTime/endTime 与文件名/接口时段；
 *  - 虚拟条目使用独立 ID 前缀 virt-，不与源站真实条目共用 id；
 *  - 映射持久化在 SharedPreferences（不新增数据库表、不做 DB 迁移），供下载切/拼、播放回退复用。
 */
object VirtualSchedule {

    private const val TAG = "VirtualSchedule"

    private const val PREFS = "virtual_schedule_v1"
    private const val KEY_DAY_PREFIX = "day_"

    /** 虚拟条目 ID 前缀。 */
    const val VIRTUAL_ID_PREFIX = "virt-"

    /** 节目单徽标文案。 */
    const val BADGE_TEXT = "调休虚拟"

    private val TZ: TimeZone = TimeZone.getTimeZone("Asia/Shanghai")
    private val gson = Gson()

    /** 源档切片：把虚拟条目的一段映射到某个源站整档文件的 [offsetMs, offsetMs+durationMs)。 */
    data class Span(
        var blockId: String = "",
        var blockUrl: String = "",
        var blockTitle: String = "",
        var blockStartMs: Long = 0L,
        var blockEndMs: Long = 0L,
        var offsetMs: Long = 0L,
        var durationMs: Long = 0L
    )

    /** 一个虚拟条目的完整映射（持久化用）。 */
    data class Spec(
        var id: String = "",
        var stationId: String = "",
        var date: String = "",
        var title: String = "",
        var startMs: Long = 0L,
        var endMs: Long = 0L,
        var spans: MutableList<Span> = mutableListOf()
    )

    private data class Slot(val startMin: Int, val endMin: Int, val title: String)

    fun isVirtualId(id: String?): Boolean = id?.startsWith(VIRTUAL_ID_PREFIX) == true

    fun isVirtualEpisode(ep: Episode?): Boolean = isVirtualId(ep?.id)

    /**
     * 对某日拉取到的节目列表做虚拟节目单注入。
     * 返回：源站真实条目 + 虚拟条目（按开始时间排序）；不满足条件时原样返回。
     */
    fun augment(
        context: Context,
        stationId: String,
        dateStr: String,
        source: List<Episode>
    ): List<Episode> {
        if (source.isEmpty()) return source
        val realSource = source.filter { !isVirtualId(it.id) }
        if (realSource.isEmpty()) return source
        if (WorkdayCalendar.isNonWorkday(dateStr)) {
            writeLog(context, "AUGMENT skip station=$stationId date=$dateStr 原因=非工作日（只标记无需预处理，不生成虚拟节目单）")
            return source
        }
        val template = loadWeekdayTemplate(context, stationId, dateStr)
        if (template.isNullOrEmpty()) {
            writeLog(context, "AUGMENT skip station=$stationId date=$dateStr 原因=DB 无可用工作日模板（需要该电台至少一个结构正常的工作日历史）")
            return source
        }
        val missing = countMissingBoundaries(template, realSource)
        if (missing < 2) {
            writeLog(context, "AUGMENT skip station=$stationId date=$dateStr 原因=工作日模板与源站结构匹配（缺失边界=$missing/模板${template.size}档）")
            return source
        }
        val specs = buildSpecs(context, stationId, dateStr, template, realSource)
        if (specs.isEmpty()) {
            writeLog(context, "AUGMENT skip station=$stationId date=$dateStr 原因=模板${template.size}档均无法映射到源档")
            return source
        }
        saveSpecs(context, stationId, dateStr, specs)
        val virtualEps = specs.map { toEpisode(it, realSource.firstOrNull()) }
        writeLog(
            context,
            "AUGMENT ok station=$stationId date=$dateStr 工作日模板=${template.size}档 缺失边界=$missing " +
                "源档=${realSource.size}个 生成虚拟=${virtualEps.size}条（无音频=${specs.count { it.spans.isEmpty() }}条）"
        )
        val merged = ArrayList<Episode>(realSource.size + virtualEps.size)
        merged.addAll(realSource)
        merged.addAll(virtualEps)
        return merged.sortedBy { it.startTime }
    }

    /**
     * 推导工作日模板：取该电台最近一个"结构正常"的工作日（5~40 档、单档 <=3 小时、无虚拟条目）。
     * 返回 null 表示历史数据不足，不做虚拟节目单（宁可不做，也不硬编码模板）。
     */
    private fun loadWeekdayTemplate(context: Context, stationId: String, targetDate: String): List<Slot>? {
        val history = try {
            RadioDatabaseHelper.getInstance(context).getEpisodeInfosByStation(stationId, 800)
        } catch (_: Exception) {
            emptyList()
        }
        if (history.isEmpty()) return null
        val targetMs = parseDate(targetDate) ?: return null
        val minDateMs = targetMs - 60L * 24 * 3600 * 1000
        val byDate = history
            .filter { !isVirtualId(it.id) }
            .filter { it.broadcastAt.orEmpty().length >= 10 }
            .groupBy { it.broadcastAt.take(10) }
        val candidates = byDate.entries
            .filter { it.key < targetDate }
            .filter { (parseDate(it.key) ?: 0L) >= minDateMs }
            .filter { !WorkdayCalendar.isNonWorkday(it.key) }
            .sortedByDescending { it.key }
        for ((date, raw) in candidates) {
            val eps = raw.filter { isTemplateCandidate(it) }.sortedBy { it.startTime }
            if (eps.size < 5) continue
            val slots = toSlots(eps)
            if (slots.size >= 5) {
                writeLog(context, "TEMPLATE station=$stationId sourceDate=$date slots=${slots.size} " +
                    "first=${slots.first().startMin / 60}:${"%02d".format(slots.first().startMin % 60)}-${slots.last().endMin / 60}:${"%02d".format(slots.last().endMin % 60)}")
                return slots
            }
        }
        return null
    }

    private fun isTemplateCandidate(ep: Episode): Boolean {
        if (ep.startTime <= 0 || ep.endTime <= ep.startTime) return false
        if (!isEffectiveTitle(ep.title)) return false
        val dur = ep.endTime - ep.startTime
        return dur in 5L * 60 * 1000..3L * 3600 * 1000
    }

    private fun toSlots(eps: List<Episode>): List<Slot> {
        val baseDate = eps.firstOrNull()?.broadcastAt?.take(10) ?: return emptyList()
        val baseMs = parseDate(baseDate) ?: return emptyList()
        val out = mutableListOf<Slot>()
        val seen = HashSet<Int>()
        for (ep in eps.sortedBy { it.startTime }) {
            val startMin = ((ep.startTime - baseMs) / 60000L).toInt()
            var endMin = ((ep.endTime - baseMs) / 60000L).toInt()
            if (startMin < 0 || startMin >= 1440) continue
            if (endMin <= startMin) continue
            if (endMin > 1440) endMin = 1440
            if (!seen.add(startMin)) continue
            val title = ep.title.trim()
            if (!isEffectiveTitle(title)) continue
            out.add(Slot(startMin, endMin, title))
        }
        return out
    }

    /**
     * 统计"模板边界"在源站当天的节目边界里缺失的个数。
     * 源站边界 = 每个节目的开始/结束分钟；容差 ±2 分钟（实测文件内切点无几十秒级偏移）。
     */
    private fun countMissingBoundaries(template: List<Slot>, source: List<Episode>): Int {
        val srcBase = source.firstOrNull()?.broadcastAt?.take(10) ?: return template.size * 2
        val srcBaseMs = parseDate(srcBase) ?: return template.size * 2
        val boundaries = HashSet<Int>()
        for (ep in source) {
            if (ep.startTime <= 0 || ep.endTime <= ep.startTime) continue
            val s = ((ep.startTime - srcBaseMs) / 60000L).toInt()
            var e = ((ep.endTime - srcBaseMs) / 60000L).toInt()
            if (s in 0..1439) boundaries.add(s)
            if (e in 0..1440 && e > s) boundaries.add(e)
        }
        if (boundaries.isEmpty()) return template.size * 2
        var missing = 0
        for (slot in template) {
            if (!hasBoundary(boundaries, slot.startMin)) missing++
            if (!hasBoundary(boundaries, slot.endMin)) missing++
        }
        return missing
    }

    private fun hasBoundary(boundaries: Set<Int>, minute: Int): Boolean {
        for (b in boundaries) {
            val diff = kotlin.math.abs(b - minute)
            if (diff <= 2 || diff >= 1438) return true
        }
        return false
    }

    private fun buildSpecs(
        context: Context,
        stationId: String,
        dateStr: String,
        template: List<Slot>,
        source: List<Episode>
    ): List<Spec> {
        val dayBaseMs = parseDate(dateStr) ?: return emptyList()
        val sourceSorted = source.sortedBy { it.startTime }
        val specs = mutableListOf<Spec>()
        for (slot in template) {
            val slotStart = dayBaseMs + slot.startMin * 60000L
            val slotEnd = dayBaseMs + slot.endMin * 60000L
            val spans = mutableListOf<Span>()
            for (ep in sourceSorted) {
                if (ep.startTime <= 0 || ep.endTime <= ep.startTime) continue
                if (ep.audioUrl.isBlank()) continue
                val overlapStart = maxOf(slotStart, ep.startTime)
                val overlapEnd = minOf(slotEnd, ep.endTime)
                if (overlapEnd - overlapStart < 1000L) continue
                spans.add(
                    Span(
                        blockId = ep.id,
                        blockUrl = ep.audioUrl,
                        blockTitle = ep.title,
                        blockStartMs = ep.startTime,
                        blockEndMs = ep.endTime,
                        offsetMs = overlapStart - ep.startTime,
                        durationMs = overlapEnd - overlapStart
                    )
                )
            }
            spans.sortBy { it.blockStartMs }
            val hhmm = "%02d%02d".format(slot.startMin / 60, slot.startMin % 60)
            val spec = Spec(
                id = "$VIRTUAL_ID_PREFIX$stationId-$dateStr-$hhmm",
                stationId = stationId,
                date = dateStr,
                title = slot.title,
                startMs = slotStart,
                endMs = slotEnd,
                spans = spans
            )
            specs.add(spec)
            if (spans.isEmpty()) {
                writeLog(context, "MAP ${spec.id} '${slot.title}' ${slot.startMin / 60}:${"%02d".format(slot.startMin % 60)}-" +
                    "${slot.endMin / 60}:${"%02d".format(slot.endMin % 60)} 源站无对应音频 → 标为无音频（不伪造）")
            } else {
                val desc = spans.joinToString(" + ") {
                    "block=${it.blockUrl.substringAfterLast('/')} offset=${it.offsetMs / 1000}s dur=${it.durationMs / 1000}s"
                }
                writeLog(context, "MAP ${spec.id} '${slot.title}' ${slot.startMin / 60}:${"%02d".format(slot.startMin % 60)}-" +
                    "${slot.endMin / 60}:${"%02d".format(slot.endMin % 60)} → $desc")
            }
        }
        return specs
    }

    private fun toEpisode(spec: Spec, sample: Episode?): Episode {
        val date = spec.date
        val startMin = ((spec.startMs - (parseDate(date) ?: spec.startMs)) / 60000L).toInt()
        val hhmm = "%02d:%02d".format(startMin / 60, startMin % 60)
        val endMin = ((spec.endMs - (parseDate(date) ?: spec.endMs)) / 60000L).toInt()
        val endHhmm = "%02d:%02d".format((endMin / 60) % 24, endMin % 60)
        val durationSec = if (spec.spans.isEmpty()) {
            (spec.endMs - spec.startMs) / 1000L
        } else {
            spec.spans.sumOf { it.durationMs } / 1000L
        }
        return Episode(
            id = spec.id,
            title = spec.title,
            broadcastAt = "${date}T$hhmm:00",
            duration = durationSec,
            startTime = spec.startMs,
            endTime = spec.endMs,
            description = "$hhmm-$endHhmm · $BADGE_TEXT（源档整档切片）",
            stationId = spec.stationId,
            stationName = sample?.stationName ?: "",
            audioUrl = syntheticUrl(spec),
            isLive = false,
            isCached = false,
            voiceSegments = emptyList(),
            transcripts = emptyList(),
            programName = BADGE_TEXT
        )
    }

    /**
     * 虚拟条目自己的 audioUrl：沿用源档同目录/同电台前缀，文件名加 virt_ 前缀 + 本条目时段，
     * 保证 ① 缓存文件名唯一可辨识（不与源站真实条目共用）② 既有 URL 日期/时段解析仍可用。
     */
    private fun syntheticUrl(spec: Spec): String {
        val first = spec.spans.firstOrNull() ?: return ""
        if (first.blockUrl.isBlank()) return ""
        val dateNoDash = spec.date.replace("-", "")
        val dirPrefix = first.blockUrl.substringBeforeLast('/').substringBeforeLast('/')
        val blockName = first.blockUrl.substringAfterLast('/')
        val stationPart = blockName.substringBefore('_').ifBlank { spec.stationId }
        val startMin = ((spec.startMs - (parseDate(spec.date) ?: spec.startMs)) / 60000L).toInt()
        val endMin = ((spec.endMs - (parseDate(spec.date) ?: spec.endMs)) / 60000L).toInt()
        val slot = "%02d%02d_%02d%02d".format(startMin / 60, startMin % 60, endMin / 60, endMin % 60)
        return "$dirPrefix/jmd_$dateNoDash/virt_${stationPart}_${dateNoDash}_$slot.mp4"
    }

    // ===== 映射持久化（SharedPreferences，无新增表/无迁移） =====

    private fun dayKey(stationId: String, date: String) = "$stationId|$date"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun saveSpecs(context: Context, stationId: String, date: String, specs: List<Spec>) {
        try {
            prefs(context).edit()
                .putString(KEY_DAY_PREFIX + dayKey(stationId, date), gson.toJson(specs))
                .apply()
        } catch (e: Exception) {
            writeLog(context, "SAVE-SPEC 失败 station=$stationId date=$date: ${e.message}")
        }
    }

    fun loadSpecsForDay(context: Context, stationId: String, date: String): List<Spec> {
        return try {
            val json = prefs(context).getString(KEY_DAY_PREFIX + dayKey(stationId, date), null) ?: return emptyList()
            val type = object : TypeToken<List<Spec>>() {}.type
            val parsed: List<Spec>? = gson.fromJson(json, type)
            parsed ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun loadSpec(context: Context, episodeId: String?): Spec? {
        val (stationId, date) = parseVirtualId(episodeId) ?: return null
        return loadSpecsForDay(context, stationId, date).firstOrNull { it.id == episodeId }
    }

    fun parseVirtualId(episodeId: String?): Pair<String, String>? {
        val id = episodeId ?: return null
        val m = Regex("^${Regex.escape(VIRTUAL_ID_PREFIX)}(.+)-(\\d{4}-\\d{2}-\\d{2})-(\\d{4})$").find(id) ?: return null
        return Pair(m.groupValues[1], m.groupValues[2])
    }

    // ===== 播放计划/播放回退 =====

    /**
     * 播放计划候选过滤：
     *  - 虚拟条目里"无音频"的不进计划（避免计划出现必然放不出的条目）；
     *  - 某日存在虚拟节目单时，被虚拟条目引用的源站整档文件不再作为独立节目进计划（避免同一段音频重复）。
     */
    fun filterScheduleCandidates(context: Context, list: List<Episode>): List<Episode> {
        if (list.isEmpty()) return list
        val virtualDays = HashMap<String, MutableList<Episode>>()
        for (ep in list) {
            if (!isVirtualId(ep.id)) continue
            val d = ep.broadcastAt.orEmpty().take(10)
            if (d.length != 10) continue
            virtualDays.getOrPut("${ep.stationId}|$d") { mutableListOf() }.add(ep)
        }
        if (virtualDays.isEmpty()) return list
        val sourceUrls = HashSet<String>()
        for ((key, eps) in virtualDays) {
            val stationId = eps.first().stationId
            val date = key.substringAfterLast('|')
            for (spec in loadSpecsForDay(context, stationId, date)) {
                for (span in spec.spans) if (span.blockUrl.isNotBlank()) sourceUrls.add(span.blockUrl)
            }
        }
        var droppedNoAudio = 0
        var droppedSource = 0
        val result = ArrayList<Episode>(list.size)
        for (ep in list) {
            if (isVirtualId(ep.id)) {
                if (ep.audioUrl.isNullOrBlank()) {
                    droppedNoAudio++
                    continue
                }
                result.add(ep)
            } else {
                if (sourceUrls.contains(ep.audioUrl)) {
                    droppedSource++
                    continue
                }
                result.add(ep)
            }
        }
        if (droppedNoAudio > 0 || droppedSource > 0) {
            writeLog(context, "SCHEDULE-FILTER 虚拟无音频剔除=${droppedNoAudio}条 源档整档剔除=${droppedSource}条")
        }
        return result
    }

    /** 虚拟条目本地切片缺失时的流式回退：返回 (源档 URL, 段内偏移毫秒)。 */
    fun resolveStreamingPlan(context: Context, ep: Episode): Pair<String, Long>? {
        val spec = loadSpec(context, ep.id) ?: return null
        val span = spec.spans.firstOrNull() ?: return null
        if (span.blockUrl.isBlank()) return null
        return Pair(span.blockUrl, span.offsetMs)
    }

    private fun parseDate(date: String): Long? {
        return try {
            val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            fmt.timeZone = TZ
            fmt.isLenient = false
            fmt.parse(date.substring(0, 10))?.time
        } catch (_: Exception) {
            null
        }
    }

    private fun isEffectiveTitle(t: String?): Boolean {
        val s = t?.trim().orEmpty()
        return s.isNotEmpty() && s != "节目" && s != "未知节目" &&
            !s.startsWith("广播节目录音") && s != "null"
    }

    private fun writeLog(context: Context, msg: String) {
        Log.i(TAG, msg)
        try {
            val dir = RadioApplication.getLogDir(context)
            if (!dir.exists()) dir.mkdirs()
            val f = File(dir, "virtual_schedule.log")
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(java.util.Date())
            FileWriter(f, true).use { it.append("[$ts][v3.2.124] $msg\n") }
            FileLogUtils.rotateIfTooLarge(f)
        } catch (_: Exception) {
        }
    }
}
