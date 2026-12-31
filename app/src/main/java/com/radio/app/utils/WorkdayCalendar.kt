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
 * v3.2.125: 表覆盖范围由「当年+次年」扩展到 2016–2027 共 12 年，历史日期同样参与判定。
 * v3.2.132: 内置表可被远程表覆盖/补充——启动时由 [HolidayRemoteSync] 依次尝试
 *            第三方节假日 API → 仓库 config/holidays.json（raw.githubusercontent / jsdelivr 轮流）
 *            → 内置表，任一级校验不过即整份降级；拉取成功落本地缓存，离线直接用缓存。
 *            远程年份与内置年份取并集参与判定，因此 2028 起不再必然退回「只按周几判定」。
 *
 * 背景：此前"是否工作日"只看固定周几（EpisodeApiService / RadioPlaybackService 共 3 处各写各的），
 * 周六周日一律当休息日，法定节假日、调休上班日全部判错：
 *  - 调休上班的周六周日被误判为周末（节目被自动打「无需预处理」，实际当天按工作日排播）；
 *  - 落在周一~周五的法定节假日被误判为工作日（实际按周末口径排播）。
 *
 * 本对象内置 2016–2027 放假/调休上班表，对外只暴露 [isNonWorkday] 一个判定入口；
 * 以后新增年份只需在表里补一年数据，不改调用方。
 *
 * 数据来源：holiday-cn 公开数据集（由国务院办公厅各年节假日安排通知整理），
 * 表内每年一条注释标注年份与通知依据，便于追溯；数据版本与生成日期见常量。
 * 表里没有的年份回退为"只看周几"，并打印回退日志。
 */
object WorkdayCalendar {

    private const val TAG = "WorkdayCalendar"

    /** 数据版本（holiday-cn 快照日期）。 */
    const val DATA_VERSION = "holiday-cn@2026-12-30"

    /** 表生成本地日期。 */
    const val DATA_GENERATED_AT = "2026-12-30"

    /** 数据来源说明（写进日志，便于核对年份与通知依据）。 */
    const val DATA_SOURCE =
        "holiday-cn(国务院办公厅 2015-2026 各年节假日安排通知, 共 12 年)"

    private val TZ: TimeZone = TimeZone.getTimeZone("Asia/Shanghai")

    /** 放假日：yyyy-MM-dd -> 节日名。每年一行注释标注年份与通知依据。 */
    private val OFF_DAYS: Map<String, String> = HashMap<String, String>().apply {
        // 2016 年：国务院办公厅 2015-12-10 通知（2015 年节假日安排）
        putAll(
            entries(
                2016,
                "01-01=元旦",
                "02-07=春节", "02-08=春节", "02-09=春节", "02-10=春节", "02-11=春节", "02-12=春节", "02-13=春节",
                "04-04=清明节",
                "05-01=劳动节", "05-02=劳动节",
                "06-09=端午节", "06-10=端午节", "06-11=端午节",
                "09-15=中秋节", "09-16=中秋节", "09-17=中秋节",
                "10-01=国庆节", "10-02=国庆节", "10-03=国庆节", "10-04=国庆节",
                "10-05=国庆节", "10-06=国庆节", "10-07=国庆节"
            )
        )
        // 2017 年：国务院办公厅 2016-12-01 通知
        putAll(
            entries(
                2017,
                "01-01=元旦", "01-02=元旦",
                "01-27=春节", "01-28=春节", "01-29=春节", "01-30=春节", "01-31=春节",
                "02-01=春节", "02-02=春节",
                "04-02=清明节", "04-03=清明节", "04-04=清明节",
                "05-01=劳动节",
                "05-28=端午节", "05-29=端午节", "05-30=端午节",
                "10-01=国庆节", "10-02=国庆节", "10-03=国庆节", "10-04=国庆节",
                "10-05=国庆节", "10-06=国庆节", "10-07=国庆节", "10-08=国庆节"
            )
        )
        // 2018 年：国务院办公厅 2017-11-30 通知；另含 2019 年通知中的跨年元旦 12-30、12-31
        putAll(
            entries(
                2018,
                "01-01=元旦",
                "02-15=春节", "02-16=春节", "02-17=春节", "02-18=春节", "02-19=春节",
                "02-20=春节", "02-21=春节",
                "04-05=清明节", "04-06=清明节", "04-07=清明节",
                "04-29=劳动节", "04-30=劳动节", "05-01=劳动节",
                "06-18=端午节",
                "09-24=中秋节",
                "10-01=国庆节", "10-02=国庆节", "10-03=国庆节", "10-04=国庆节",
                "10-05=国庆节", "10-06=国庆节", "10-07=国庆节",
                "12-30=元旦", "12-31=元旦"
            )
        )
        // 2019 年：国务院办公厅 2018-12-06 通知 + 2019-03-22 劳动节调整通知
        putAll(
            entries(
                2019,
                "01-01=元旦",
                "02-04=春节", "02-05=春节", "02-06=春节", "02-07=春节", "02-08=春节",
                "02-09=春节", "02-10=春节",
                "04-05=清明节",
                "05-01=劳动节", "05-02=劳动节", "05-03=劳动节", "05-04=劳动节",
                "06-07=端午节",
                "09-13=中秋节",
                "10-01=国庆节", "10-02=国庆节", "10-03=国庆节", "10-04=国庆节",
                "10-05=国庆节", "10-06=国庆节", "10-07=国庆节"
            )
        )
        // 2020 年：国务院办公厅 2019-11-21 通知 + 2020-01-27 延长春节假期通知
        putAll(
            entries(
                2020,
                "01-01=元旦",
                "01-24=春节", "01-25=春节", "01-26=春节", "01-27=春节", "01-28=春节",
                "01-29=春节", "01-30=春节", "01-31=春节", "02-01=春节", "02-02=春节",
                "04-04=清明节", "04-05=清明节", "04-06=清明节",
                "05-01=劳动节", "05-02=劳动节", "05-03=劳动节", "05-04=劳动节", "05-05=劳动节",
                "06-25=端午节", "06-26=端午节", "06-27=端午节",
                "10-01=国庆节、中秋节", "10-02=国庆节、中秋节", "10-03=国庆节、中秋节",
                "10-04=国庆节、中秋节", "10-05=国庆节、中秋节", "10-06=国庆节、中秋节",
                "10-07=国庆节、中秋节", "10-08=国庆节、中秋节"
            )
        )
        // 2021 年：国务院办公厅 2020-11-25 通知
        putAll(
            entries(
                2021,
                "01-01=元旦", "01-02=元旦", "01-03=元旦",
                "02-11=春节", "02-12=春节", "02-13=春节", "02-14=春节", "02-15=春节",
                "02-16=春节", "02-17=春节",
                "04-03=清明节", "04-04=清明节", "04-05=清明节",
                "05-01=劳动节", "05-02=劳动节", "05-03=劳动节", "05-04=劳动节", "05-05=劳动节",
                "06-12=端午节", "06-13=端午节", "06-14=端午节",
                "09-19=中秋节", "09-20=中秋节", "09-21=中秋节",
                "10-01=国庆节", "10-02=国庆节", "10-03=国庆节", "10-04=国庆节",
                "10-05=国庆节", "10-06=国庆节", "10-07=国庆节"
            )
        )
        // 2022 年：国务院办公厅 2021-10-25 通知；另含 2023 年通知中的跨年元旦 12-31
        putAll(
            entries(
                2022,
                "01-01=元旦", "01-02=元旦", "01-03=元旦",
                "01-31=春节", "02-01=春节", "02-02=春节", "02-03=春节", "02-04=春节",
                "02-05=春节", "02-06=春节",
                "04-03=清明节", "04-04=清明节", "04-05=清明节",
                "04-30=劳动节", "05-01=劳动节", "05-02=劳动节", "05-03=劳动节", "05-04=劳动节",
                "06-03=端午节", "06-04=端午节", "06-05=端午节",
                "09-10=中秋节", "09-11=中秋节", "09-12=中秋节",
                "10-01=国庆节", "10-02=国庆节", "10-03=国庆节", "10-04=国庆节",
                "10-05=国庆节", "10-06=国庆节", "10-07=国庆节",
                "12-31=元旦"
            )
        )
        // 2023 年：国务院办公厅 2022-12-08 通知
        putAll(
            entries(
                2023,
                "01-01=元旦", "01-02=元旦",
                "01-21=春节", "01-22=春节", "01-23=春节", "01-24=春节", "01-25=春节",
                "01-26=春节", "01-27=春节",
                "04-05=清明节",
                "04-29=劳动节", "04-30=劳动节", "05-01=劳动节", "05-02=劳动节", "05-03=劳动节",
                "06-22=端午节", "06-23=端午节", "06-24=端午节",
                "09-29=中秋节、国庆节", "09-30=中秋节、国庆节",
                "10-01=国庆节", "10-02=国庆节", "10-03=国庆节", "10-04=国庆节",
                "10-05=国庆节", "10-06=国庆节"
            )
        )
        // 2024 年：国务院办公厅 2023-10 通知
        putAll(
            entries(
                2024,
                "01-01=元旦",
                "02-10=春节", "02-11=春节", "02-12=春节", "02-13=春节", "02-14=春节",
                "02-15=春节", "02-16=春节", "02-17=春节",
                "04-04=清明节", "04-05=清明节", "04-06=清明节",
                "05-01=劳动节", "05-02=劳动节", "05-03=劳动节", "05-04=劳动节", "05-05=劳动节",
                "06-10=端午节",
                "09-15=中秋节", "09-16=中秋节", "09-17=中秋节",
                "10-01=国庆节", "10-02=国庆节", "10-03=国庆节", "10-04=国庆节",
                "10-05=国庆节", "10-06=国庆节", "10-07=国庆节"
            )
        )
        // 2025 年：国务院办公厅 2024-11 通知
        putAll(
            entries(
                2025,
                "01-01=元旦",
                "01-28=春节", "01-29=春节", "01-30=春节", "01-31=春节", "02-01=春节",
                "02-02=春节", "02-03=春节", "02-04=春节",
                "04-04=清明节", "04-05=清明节", "04-06=清明节",
                "05-01=劳动节", "05-02=劳动节", "05-03=劳动节", "05-04=劳动节", "05-05=劳动节",
                "05-31=端午节", "06-01=端午节", "06-02=端午节",
                "10-01=国庆节、中秋节", "10-02=国庆节、中秋节", "10-03=国庆节、中秋节",
                "10-04=国庆节、中秋节", "10-05=国庆节、中秋节", "10-06=国庆节、中秋节",
                "10-07=国庆节、中秋节", "10-08=国庆节、中秋节"
            )
        )
        // 2026 年：国务院办公厅 2025-11 通知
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
        // 2027 年：国务院办公厅 2026-11 通知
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

    /** 调休上班日（周末/节假日被调整为工作日）：yyyy-MM-dd -> 节日名。每年一行注释标注年份与通知依据。 */
    private val MAKEUP_WORKDAYS: Map<String, String> = HashMap<String, String>().apply {
        // 2016 年：国务院办公厅 2015-12-10 通知
        putAll(
            entries(
                2016,
                "02-06=春节", "02-14=春节", "06-12=端午节", "09-18=中秋节", "10-08=国庆节", "10-09=国庆节"
            )
        )
        // 2017 年：国务院办公厅 2016-12-01 通知
        putAll(
            entries(
                2017,
                "01-22=春节", "02-04=春节", "04-01=清明节", "05-27=端午节", "09-30=国庆节"
            )
        )
        // 2018 年：国务院办公厅 2017-11-30 通知；含 2019 年通知中的跨年调休 12-29
        putAll(
            entries(
                2018,
                "02-11=春节", "02-24=春节", "04-08=清明节", "04-28=劳动节",
                "09-29=国庆节", "09-30=国庆节", "12-29=元旦"
            )
        )
        // 2019 年：国务院办公厅 2018-12-06 通知 + 2019-03-22 劳动节调整通知
        putAll(
            entries(
                2019,
                "02-02=春节", "02-03=春节", "04-28=劳动节", "05-05=劳动节", "09-29=国庆节", "10-12=国庆节"
            )
        )
        // 2020 年：国务院办公厅 2019-11-21 通知 + 2020-01-27 延长春节假期通知
        putAll(
            entries(
                2020,
                "01-19=春节", "02-03=春节", "04-26=劳动节", "05-09=劳动节",
                "06-28=端午节", "09-27=国庆节、中秋节", "10-10=国庆节、中秋节"
            )
        )
        // 2021 年：国务院办公厅 2020-11-25 通知
        putAll(
            entries(
                2021,
                "02-07=春节", "02-20=春节", "04-25=劳动节", "05-08=劳动节",
                "09-18=中秋节", "09-26=国庆节", "10-09=国庆节"
            )
        )
        // 2022 年：国务院办公厅 2021-10-25 通知
        putAll(
            entries(
                2022,
                "01-29=春节", "01-30=春节", "04-02=清明节", "04-24=劳动节",
                "05-07=劳动节", "10-08=国庆节", "10-09=国庆节"
            )
        )
        // 2023 年：国务院办公厅 2022-12-08 通知
        putAll(
            entries(
                2023,
                "01-28=春节", "01-29=春节", "04-23=劳动节", "05-06=劳动节",
                "06-25=端午节", "10-07=国庆节", "10-08=国庆节"
            )
        )
        // 2024 年：国务院办公厅 2023-10 通知
        putAll(
            entries(
                2024,
                "02-04=春节", "02-18=春节", "04-07=清明节", "04-28=劳动节",
                "05-11=劳动节", "09-14=中秋节", "09-29=国庆节", "10-12=国庆节"
            )
        )
        // 2025 年：国务院办公厅 2024-11 通知
        putAll(
            entries(
                2025,
                "01-26=春节", "02-08=春节", "04-27=劳动节", "09-28=国庆节、中秋节", "10-11=国庆节、中秋节"
            )
        )
        // 2026 年：国务院办公厅 2025-11 通知
        putAll(
            entries(
                2026,
                "01-04=元旦", "02-14=春节", "02-28=春节", "05-09=劳动节",
                "09-20=国庆节", "10-10=国庆节"
            )
        )
        // 2027 年：国务院办公厅 2026-11 通知
        putAll(
            entries(
                2027,
                "01-31=春节", "02-14=春节", "05-08=劳动节",
                "09-26=国庆节", "10-09=国庆节"
            )
        )
    }

    /** 表覆盖的年份（内置部分）。 */
    val COVERED_YEARS: List<Int> = (2016..2027).toList()

    // ===================== v3.2.132: 远程表覆盖层 =====================
    // 内置表之外，允许由 HolidayRemoteSync 覆盖/补充（来源：第三方 API 或仓库 config/holidays.json）。
    // 覆盖层按日期精确覆盖内置值，年份取并集；表外年份仍然只按周几判定。

    @Volatile
    private var remoteOffDays: Map<String, String> = emptyMap()

    @Volatile
    private var remoteMakeupWorkdays: Map<String, String> = emptyMap()

    @Volatile
    private var remoteYears: Set<Int> = emptySet()

    /** 当前生效来源：builtin / api(...) / repo(...) / cache(...)，写进日志便于排查。 */
    @Volatile
    var activeSource: String = "builtin"
        private set

    /** 内置 + 远程覆盖的年份并集（升序）。 */
    fun coveredYears(): List<Int> {
        if (remoteYears.isEmpty()) return COVERED_YEARS
        return (COVERED_YEARS + remoteYears).distinct().sorted()
    }

    /** 该年份是否有表数据（内置或远程覆盖）。 */
    private fun isCovered(year: Int): Boolean =
        COVERED_YEARS.contains(year) || remoteYears.contains(year)

    /**
     * v3.2.132: 应用远程/缓存的节假日表（按日期覆盖内置值），并打一行生效日志。
     * 由 HolidayRemoteSync 在后台线程调用；只做纯内存替换，不影响调用方。
     */
    fun applyRemoteTable(
        offDays: Map<String, String>,
        makeupWorkdays: Map<String, String>,
        years: Set<Int>,
        origin: String
    ) {
        if (offDays.isEmpty() && makeupWorkdays.isEmpty()) return
        remoteOffDays = offDays
        remoteMakeupWorkdays = makeupWorkdays
        remoteYears = years
        activeSource = origin
        synchronized(fallbackYearsLogged) { fallbackYearsLogged.clear() }
        val years0 = coveredYears()
        val msg = "[WorkdayCalendar] 节假日表已更新 来源=$origin " +
            "远程年份=${years.sorted()} 覆盖年份=${years0.first()}-${years0.last()} " +
            "放假日=${offDays.size}天 调休上班日=${makeupWorkdays.size}天"
        Log.i(TAG, msg)
        try {
            val ctx = RadioApplication.instance
            val dir = RadioApplication.getLogDir(ctx)
            if (!dir.exists()) dir.mkdirs()
            val f = File(dir, "workday_calendar.log")
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            FileWriter(f, true).use { it.append("[$ts] $msg\n") }
            FileLogUtils.rotateIfTooLarge(f)
        } catch (_: Exception) {
        }
    }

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
                "覆盖年份=${COVERED_YEARS.first()}-${COVERED_YEARS.last()} 放假日=${OFF_DAYS.size}天 " +
                "调休上班日=${MAKEUP_WORKDAYS.size}天 来源=$DATA_SOURCE（远程更新=启动后后台尝试，见 holiday_remote.log）"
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
        // v3.2.132: 覆盖年份取「内置 ∪ 远程」并集，远程来源补上的年份同样参与判定
        if (year == null || !isCovered(year)) {
            logFallback(year ?: -1, key)
            return isWeekendByKey(key)
        }
        (remoteOffDays[key] ?: OFF_DAYS[key])?.let {
            logFirstDecision(key, true, "法定/调休放假日($it)")
            return true
        }
        (remoteMakeupWorkdays[key] ?: MAKEUP_WORKDAYS[key])?.let {
            logFirstDecision(key, false, "调休上班日($it)")
            return false
        }
        val weekend = isWeekendByKey(key)
        logFirstDecision(key, weekend, if (weekend) "普通周末" else "普通工作日")
        return weekend
    }

    /**
     * v3.2.125: 日期角标——周六/周日被调休成工作日返回「班」；周一~周五被调休成休息日返回「休」；
     * 普通周末、普通工作日、表外年份返回 null（不标）。判定与 [isNonWorkday] 完全同源。
     */
    fun workRestBadge(dateStr: String): String? {
        val key = normalize(dateStr) ?: return null
        val year = key.substring(0, 4).toIntOrNull() ?: return null
        if (!isCovered(year)) return null
        val weekend = isWeekendByKey(key)
        val nonWorkday = isNonWorkday(key)
        return when {
            weekend && !nonWorkday -> "班"
            !weekend && nonWorkday -> "休"
            else -> null
        }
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

    /** 表内是否有该年份数据（含远程覆盖层）。 */
    fun hasYear(year: Int): Boolean = isCovered(year)

    /** 非工作日原因（用于日志/展示）；工作日返回 null。 */
    fun nonWorkdayReason(dateStr: String): String? {
        val key = normalize(dateStr) ?: return null
        (remoteOffDays[key] ?: OFF_DAYS[key])?.let { return "法定/调休放假日($it)" }
        if (remoteMakeupWorkdays.containsKey(key) || MAKEUP_WORKDAYS.containsKey(key)) return null
        if (key.substring(0, 4).toIntOrNull()?.let { isCovered(it) } != true) return null
        return if (isWeekendByKey(key)) "普通周末" else null
    }

    /**
     * v3.2.125: 历史日期开始参与判定后的首次全量重判汇总（一行，避免逐条刷日志）。
     */
    fun logReconcileSummary(context: Context?, scanned: Int, added: Int, removed: Int) {
        val years = coveredYears()
        val msg = "[WorkdayCalendar] 全量重判完成：重判 $scanned 条（覆盖年份 ${years.first()}-${years.last()}，来源=$activeSource），" +
            "新增自动标记 $added 条，取消自动标记 $removed 条，手动标记/手动取消未动"
        Log.i(TAG, msg)
        if (context != null) fileLog(context, msg)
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
            val years = coveredYears()
            Log.w(
                TAG,
                "[WorkdayCalendar] 回退：$key 所属年份($year)不在节假日表" +
                    "（覆盖 ${years.first()}-${years.last()}，来源=$activeSource），仅按周几判定"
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
