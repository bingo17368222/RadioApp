package com.radio.app.utils

import android.content.Context
import android.util.Log
import com.radio.app.RadioApplication
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * v3.2.124: 工作日/节假日统一判定（全项目唯一入口）。
 *
 * 背景：此前"是否工作日"只看固定周几（EpisodeApiService / RadioPlaybackService 共 3 处各写各的），
 * 周六周日一律当休息日，法定节假日、调休上班日全部判错：
 *  - 调休上班的周六周日被误判为周末（节目被自动打「无需预处理」，实际当天按工作日排播）；
 *  - 落在周一~周五的法定节假日被误判为工作日（实际按周末口径排播）。
 *
 * 本对象内置「当年 + 次年」放假/调休上班表，对外只暴露 [isNonWorkday] 一个判定入口；
 * 以后新增年份只需在 TABLES 里补一年的数据，不改调用方。
 *
 * 数据来源：holiday-cn 公开数据集（由国务院办公厅节假日安排通知整理），
 *  - 2026 年：https://www.gov.cn/zhengce/zhengceku/202511/content_7047091.htm
 *  - 2027 年：https://www.gov.cn/zhengce/zhengceku/202611/content_7085102.htm
 * 表内记录数据版本与生成日期，启动/首次判定时输出一行日志。
 * 表里没有的年份回退为"只看周几"，并打印回退日志。
 */
object WorkdayCalendar {

    private const val TAG = "WorkdayCalendar"

    /** 数据版本（holiday-cn 快照日期）。 */
    const val DATA_VERSION = "holiday-cn@2026-12-30"

    /** 表生成本地日期。 */
    const val DATA_GENERATED_AT = "2026-12-30"

    /** 数据来源说明（写进日志，便于核对年份与通知文号）。 */
    const val DATA_SOURCE =
        "holiday-cn(国务院办公厅通知: 2026年 zhengceku/202511/content_7047091, 2027年 zhengceku/202611/content_7085102)"

    private val TZ: TimeZone = TimeZone.getTimeZone("Asia/Shanghai")

    /** 放假日：yyyy-MM-dd -> 节日名。 */
    private val OFF_DAYS: Map<String, String> = HashMap<String, String>().apply {
        putAll(
            entries(
                2026,
                "01-01=元旦", "01-02=元旦", "01-03=元旦",
                "02-15=春节", "02-16=春节", "02-17=春节", "02-18=春节", "02-19=春节",
                "02-20=春节", "02-21=春节", "02-22=春节", "02-23=春节",
                "04-04=清明节", "04-05=清明节", "04-06=清明节",
                "05-01=劳动节", "05-02=劳动节", "05-03=劳动节", "05-04=劳动节", "05-05=劳动节",
                "06-19=端午节", "06-20=端午节", "06-21=端午节",
                "09-25=中秋节", "09-26=中秋节", "09-27=中秋节",
                "10-01=国庆节", "10-02=国庆节", "10-03=国庆节", "10-04=国庆节",
                "10-05=国庆节", "10-06=国庆节", "10-07=国庆节"
            )
        )
        putAll(
            entries(
                2027,
                "01-01=元旦", "01-02=元旦", "01-03=元旦",
                "02-05=春节", "02-06=春节", "02-07=春节", "02-08=春节", "02-09=春节",
                "02-10=春节", "02-11=春节", "02-12=春节", "02-13=春节",
                "04-03=清明节", "04-04=清明节", "04-05=清明节",
                "05-01=劳动节", "05-02=劳动节", "05-03=劳动节", "05-04=劳动节", "05-05=劳动节",
                "06-09=端午节",
                "09-15=中秋节",
                "10-01=国庆节", "10-02=国庆节", "10-03=国庆节", "10-04=国庆节",
                "10-05=国庆节", "10-06=国庆节", "10-07=国庆节"
            )
        )
    }

    /** 调休上班日（周末/节假日被调整为工作日）：yyyy-MM-dd -> 节日名。 */
    private val MAKEUP_WORKDAYS: Map<String, String> = HashMap<String, String>().apply {
        putAll(
            entries(
                2026,
                "01-04=元旦", "02-14=春节", "02-28=春节", "05-09=劳动节",
                "09-20=国庆节", "10-10=国庆节"
            )
        )
        putAll(
            entries(
                2027,
                "01-31=春节", "02-14=春节", "05-08=劳动节",
                "09-26=国庆节", "10-09=国庆节"
            )
        )
    }

    /** 表覆盖的年份。 */
    val COVERED_YEARS: List<Int> = listOf(2026, 2027)

    private fun entries(year: Int, vararg items: String): Map<String, String> {
        val map = HashMap<String, String>(items.size)
        for (item in items) {
            val idx = item.indexOf('=')
            if (idx <= 0) continue
            map["$year-${item.substring(0, idx)}"] = item.substring(idx + 1)
        }
        return map
    }

    @Volatile
    private var startupLogged = false

    @Volatile
    private var firstDecisionLogged = false

    private val fallbackYearsLogged = HashSet<Int>()

    /**
     * 启动日志（一行）：数据版本、生成日期、覆盖年份、数据量、来源。
     * 由 RadioApplication 启动时调用；首次判定时也会兜底调用一次。
     */
    fun ensureStartupLog(context: Context? = null) {
        if (startupLogged) return
        synchronized(this) {
            if (startupLogged) return
            startupLogged = true
            val msg = "[WorkdayCalendar] 节假日表加载 数据版本=$DATA_VERSION 生成日期=$DATA_GENERATED_AT " +
                "覆盖年份=${COVERED_YEARS.joinToString(",")} 放假日=${OFF_DAYS.size}天 调休上班日=${MAKEUP_WORKDAYS.size}天 " +
                "来源=$DATA_SOURCE"
            Log.i(TAG, msg)
            if (context != null) fileLog(context, msg)
        }
    }

    /**
     * 单一判定入口：true = 非工作日（周末 / 法定节假日 / 调休放假），false = 工作日。
     * 表内没有该年份时回退为"只看周几"，并打回退日志。
     */
    fun isNonWorkday(dateStr: String): Boolean {
        ensureStartupLog()
        val key = normalize(dateStr)
        if (key == null) {
            Log.w(TAG, "[WorkdayCalendar] 日期无法解析('$dateStr')，回退按周几判定=false")
            return false
        }
        val year = key.substring(0, 4).toIntOrNull()
        if (year == null || !COVERED_YEARS.contains(year)) {
            logFallback(year ?: -1, key)
            return isWeekendByKey(key)
        }
        OFF_DAYS[key]?.let {
            logFirstDecision(key, true, "法定/调休放假日($it)")
            return true
        }
        MAKEUP_WORKDAYS[key]?.let {
            logFirstDecision(key, false, "调休上班日($it)")
            return false
        }
        val weekend = isWeekendByKey(key)
        logFirstDecision(key, weekend, if (weekend) "普通周末" else "普通工作日")
        return weekend
    }

    /** 同上，入参为 Calendar。 */
    fun isNonWorkday(cal: Calendar): Boolean {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        fmt.timeZone = TZ
        return isNonWorkday(fmt.format(cal.time))
    }

    /** 同上，入参为 Date。 */
    fun isNonWorkday(date: Date): Boolean {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        fmt.timeZone = TZ
        return isNonWorkday(fmt.format(date))
    }

    /** 表内是否有该年份数据。 */
    fun hasYear(year: Int): Boolean = COVERED_YEARS.contains(year)

    /** 非工作日原因（用于日志/展示）；工作日返回 null。 */
    fun nonWorkdayReason(dateStr: String): String? {
        val key = normalize(dateStr) ?: return null
        OFF_DAYS[key]?.let { return "法定/调休放假日($it)" }
        if (MAKEUP_WORKDAYS.containsKey(key)) return null
        if (key.substring(0, 4).toIntOrNull()?.let { COVERED_YEARS.contains(it) } != true) return null
        return if (isWeekendByKey(key)) "普通周末" else null
    }

    /** 统一成 yyyy-MM-dd；支持 "yyyy-MM-dd" / "yyyy-MM-ddTHH:mm:ss"。 */
    private fun normalize(dateStr: String): String? {
        val s = dateStr.trim()
        if (s.length < 10) return null
        val head = s.substring(0, 10)
        if (!Regex("\\d{4}-\\d{2}-\\d{2}").matches(head)) return null
        return head
    }

    private fun isWeekendByKey(key: String): Boolean {
        return try {
            val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            fmt.timeZone = TZ
            fmt.isLenient = false
            val cal = Calendar.getInstance(TZ)
            cal.time = fmt.parse(key) ?: return false
            val dow = cal.get(Calendar.DAY_OF_WEEK)
            dow == Calendar.SATURDAY || dow == Calendar.SUNDAY
        } catch (_: Exception) {
            false
        }
    }

    private fun logFallback(year: Int, key: String) {
        val shouldLog = synchronized(fallbackYearsLogged) {
            fallbackYearsLogged.add(year)
        }
        if (shouldLog) {
            Log.w(
                TAG,
                "[WorkdayCalendar] 回退：$key 所属年份($year)不在内置节假日表" +
                    "（覆盖 ${COVERED_YEARS.joinToString(",")}），仅按周几判定"
            )
        }
    }

    private fun logFirstDecision(key: String, nonWorkday: Boolean, reason: String) {
        if (firstDecisionLogged) return
        synchronized(this) {
            if (firstDecisionLogged) return
            firstDecisionLogged = true
        }
        Log.i(TAG, "[WorkdayCalendar] 首次判定 $key => ${if (nonWorkday) "非工作日" else "工作日"}（$reason）")
    }

    private fun fileLog(context: Context, msg: String) {
        try {
            val dir = RadioApplication.getLogDir(context)
            if (!dir.exists()) dir.mkdirs()
            val f = File(dir, "workday_calendar.log")
            FileWriter(f, true).use { it.append("[$DATA_GENERATED_AT] $msg\n") }
            FileLogUtils.rotateIfTooLarge(f)
        } catch (_: Exception) {
        }
    }
}
