package com.radio.app.utils

import android.content.Context
import android.util.Log
import com.radio.app.BuildConfig
import com.radio.app.RadioApplication
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * v3.2.132: 节假日表远程更新（三级降级，全部在后台线程，不阻塞启动）。
 *
 * 加载顺序：第三方节假日 API（按年份） → 仓库 config/holidays.json（两个地址轮流试） → 内置表。
 * 任一级请求失败 / 格式非法 / 校验不过 → 整份弃用并降级到下一级；缓存作为「远程成功结果」的兜底，
 * 远程三级全部失败且存在有效缓存时直接用缓存，离线启动不再联网。
 *
 * 缓存策略：拉取成功即落盘（filesDir/holiday_remote_cache.json，包 origin + fetchedAt + 规范化后的表），
 * 缓存 7 天内不再联网；超过 7 天先按缓存生效，再在后台尝试刷新（刷新失败继续沿用缓存）。
 *
 * 日志：独立文件 logs/holiday_remote.log（与 virtual_schedule.log / miniprogram.log 同目录、同一轮转工具），
 * 每行前缀 [HOLIDAY]，事件分开记：请求失败（超时/网络/HTTP码）、返回格式非法、校验未通过（含具体规则）、
 * 命中缓存、最终使用内置表。
 *
 * 校验规则（任一条不过即整份弃用该来源）：
 *  R1 年份匹配：块声明年份 = 请求年份（API），且每个日期的年份前缀 = 块年份（仓库 JSON）
 *  R2 放假日总数落在 10~15 天（口径见 [netOffDays]，即法定节假日净增休息天数）
 *  R3 调休上班日 0~8 天
 *  R4 所有日期可按 yyyy-MM-dd 严格解析且落在目标年份内
 *  R5 只接受 https
 */
object HolidayRemoteSync {

    private const val TAG = "HolidayRemoteSync"
    private const val PREFIX = "[HOLIDAY]"
    private const val LOG_FILE = "holiday_remote.log"
    private const val CACHE_FILE = "holiday_remote_cache.json"

    /** 缓存有效期：7 天内不联网。 */
    private const val CACHE_TTL_MS = 7L * 24 * 60 * 60 * 1000

    /** 超时（写进交付说明）：连接 6 秒、读取 8 秒。 */
    private const val CONNECT_TIMEOUT_MS = 6000
    private const val READ_TIMEOUT_MS = 8000

    /** timor.tech 有 Cloudflare 盾，裸 curl UA 会被 403 challenge，必须带浏览器 UA。 */
    private const val UA =
        "Mozilla/5.0 (Linux; Android 12; Pixel 5) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"

    /** 第一级：第三方节假日 API（按年份返回放假日/调休上班日集合）。 */
    private const val API_TEMPLATE = "https://timor.tech/api/holiday/year/%d"

    /** 第二级：仓库 JSON，两个地址轮流试。 */
    private val REPO_URLS = listOf(
        "https://raw.githubusercontent.com/bingo17368222/RadioApp/main/config/holidays.json",
        "https://cdn.jsdelivr.net/gh/bingo17368222/RadioApp@main/config/holidays.json"
    )

    private val TZ: TimeZone = TimeZone.getTimeZone("Asia/Shanghai")

    @Volatile
    private var syncing = false

    /** 一年数据：放假日 / 调休上班日都是 date(yyyy-MM-dd) -> 节日名。 */
    class YearTable(
        val year: Int,
        val offDays: Map<String, String>,
        val makeupWorkdays: Map<String, String>
    )

    /** 一份来源的完整结果（可能覆盖多年）。 */
    class Table(val years: Map<Int, YearTable>) {
        fun toJson(): JSONObject {
            val arr = JSONArray()
            for (y in years.keys.sorted()) {
                val t = years[y] ?: continue
                val yObj = JSONObject()
                yObj.put("year", t.year)
                yObj.put("offDays", dayArray(t.offDays))
                yObj.put("makeupWorkdays", dayArray(t.makeupWorkdays))
                arr.put(yObj)
            }
            return JSONObject().apply {
                put("schemaVersion", 1)
                put("years", arr)
            }
        }

        private fun dayArray(map: Map<String, String>): JSONArray {
            val a = JSONArray()
            for (k in map.keys.sorted()) {
                a.put(JSONObject().put("date", k).put("name", map[k] ?: ""))
            }
            return a
        }
    }

    /** 启动入口：只起后台线程，绝不阻塞主流程。 */
    fun start(context: Context) {
        val ctx = context.applicationContext
        Thread {
            try {
                sync(ctx)
            } catch (e: Exception) {
                log("同步异常 ${e.javaClass.simpleName}: ${e.message}")
            }
        }.apply {
            name = "holiday-remote-sync"
            isDaemon = true
        }.start()
    }

    private fun sync(ctx: Context) {
        if (syncing) return
        syncing = true
        try {
            val target = targetYears()
            log(
                "开始同步：内置覆盖=${WorkdayCalendar.COVERED_YEARS.first()}-${WorkdayCalendar.COVERED_YEARS.last()} " +
                    "API目标年份=$target 缓存有效期=${CACHE_TTL_MS / 86400000}天 " +
                    "超时=connect ${CONNECT_TIMEOUT_MS}ms/read ${READ_TIMEOUT_MS}ms"
            )

            val cache = readCache(ctx)
            if (cache != null && System.currentTimeMillis() - cache.fetchedAt <= CACHE_TTL_MS) {
                applyTable(ctx, cache.table, "cache(${cache.origin})")
                log("命中缓存：origin=${cache.origin} fetchedAt=${fmtTime(cache.fetchedAt)} 本次不联网")
                return
            }

            val api = loadFromApi(target)
            if (api != null) {
                applyTable(ctx, api, "api(timor.tech)")
                writeCache(ctx, api, "api(timor.tech)")
                return
            }

            val repo = loadFromRepo()
            if (repo != null) {
                applyTable(ctx, repo, "repo(holidays.json)")
                writeCache(ctx, repo, "repo(holidays.json)")
                return
            }

            if (cache != null) {
                applyTable(ctx, cache.table, "cache(${cache.origin})")
                log(
                    "命中缓存（远程刷新未成功，沿用缓存）：origin=${cache.origin} " +
                        "fetchedAt=${fmtTime(cache.fetchedAt)} 已过期但仍可离线使用"
                )
                return
            }

            log(
                "最终使用内置表：内置覆盖 ${WorkdayCalendar.COVERED_YEARS.first()}-" +
                    "${WorkdayCalendar.COVERED_YEARS.last()}，表外年份仍只按周几判定"
            )
        } finally {
            syncing = false
        }
    }

    /** API 目标年份：内置表覆盖范围之后，到「当前年 + 1」。 */
    private fun targetYears(): List<Int> {
        val start = WorkdayCalendar.COVERED_YEARS.last() + 1
        val nowYear = Calendar.getInstance(TZ).get(Calendar.YEAR)
        val end = maxOf(start, nowYear + 1)
        return (start..end).toList()
    }

    // ===================== 第一级：第三方 API =====================

    private fun loadFromApi(target: List<Int>): Table? {
        if (target.isEmpty()) return null
        val out = HashMap<Int, YearTable>()
        for (y in target) {
            val tag = "api(timor.tech) $y"
            val url = String.format(Locale.US, API_TEMPLATE, y)
            val text = httpGetText(url, tag) ?: return null
            if (!text.trimStart().startsWith("{")) {
                log("$tag 返回格式非法（非 JSON，前 60 字：${oneLine(text, 60)}）")
                return null
            }
            val table = try {
                parseTimorYear(text, y)
            } catch (e: Exception) {
                log("$tag 返回格式非法（解析异常 ${e.javaClass.simpleName}: ${e.message}）")
                return null
            }
            if (table == null) {
                log("$tag 返回格式非法（code != 0 或缺少 holiday 字段）")
                return null
            }
            val err = validate(table, expectedYear = y, source = tag)
            if (err != null) {
                log("$tag 校验未通过：$err")
                return null
            }
            table.years[y]?.let { out[y] = it }
        }
        log("api(timor.tech) 拉取成功：年份=${out.keys.sorted()}")
        return Table(out)
    }

    /**
     * timor 返回形如 {"code":0,"holiday":{"01-01":{"holiday":true,"name":"元旦","date":"2027-01-01"},...}}，
     * 是「放假日 / 调休上班日集合」而非每天是否假日，所以直接按 holiday 布尔分桶即可转换：
     * holiday=true → 放假日；holiday=false → 调休上班日（name 形如「春节前补班」，取更贴切的 target 节日名）。
     */
    private fun parseTimorYear(text: String, year: Int): Table? {
        val obj = JSONObject(text)
        if (obj.has("code") && obj.optInt("code", 0) != 0) return null
        val holiday = obj.optJSONObject("holiday") ?: return null
        val off = HashMap<String, String>()
        val makeup = HashMap<String, String>()
        val keys = holiday.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val item = holiday.optJSONObject(key) ?: continue
            val date = item.optString("date", "").ifBlank { "$year-$key" }
            val isHoliday = item.optBoolean("holiday", false)
            val name = item.optString("name", "")
            val targetName = item.optString("target", "")
            val label = when {
                isHoliday && name.isNotBlank() -> name
                isHoliday && targetName.isNotBlank() -> targetName
                isHoliday -> "节假日"
                targetName.isNotBlank() -> targetName
                name.isNotBlank() -> name
                else -> "调休上班"
            }
            if (isHoliday) off[date] = label else makeup[date] = label
        }
        return Table(mapOf(year to YearTable(year, off, makeup)))
    }

    // ===================== 第二级：仓库 JSON =====================

    private fun loadFromRepo(): Table? {
        for ((idx, url) in REPO_URLS.withIndex()) {
            val tag = "repo#${idx + 1}"
            val text = httpGetText(url, tag) ?: continue
            if (!text.trimStart().startsWith("{")) {
                log("$tag 返回格式非法（非 JSON，前 60 字：${oneLine(text, 60)}）")
                continue
            }
            val table = try {
                parseRepoJson(text)
            } catch (e: Exception) {
                log("$tag 返回格式非法（解析异常 ${e.javaClass.simpleName}: ${e.message}）")
                continue
            }
            if (table == null) {
                log("$tag 返回格式非法（缺少 years 数组或每项缺 year/offDays）")
                continue
            }
            val err = validate(table, expectedYear = null, source = tag)
            if (err != null) {
                log("$tag 校验未通过：$err")
                continue
            }
            log(
                "$tag 拉取成功：年份=${table.years.keys.sorted()} " +
                    "放假日=${table.years.values.sumOf { it.offDays.size }}天 " +
                    "调休上班日=${table.years.values.sumOf { it.makeupWorkdays.size }}天 url=$url"
            )
            return table
        }
        return null
    }

    private fun parseRepoJson(text: String): Table? {
        val root = JSONObject(text)
        val arr = root.optJSONArray("years") ?: return null
        val out = HashMap<Int, YearTable>()
        for (i in 0 until arr.length()) {
            val yObj = arr.optJSONObject(i) ?: continue
            val year = yObj.optInt("year", 0)
            if (year <= 0) continue
            val off = readDayMap(yObj.optJSONArray("offDays"))
            val makeup = readDayMap(yObj.optJSONArray("makeupWorkdays"))
            out[year] = YearTable(year, off, makeup)
        }
        return if (out.isEmpty()) null else Table(out)
    }

    private fun readDayMap(arr: JSONArray?): Map<String, String> {
        val map = HashMap<String, String>()
        if (arr == null) return map
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val date = o.optString("date", "")
            if (date.isBlank()) continue
            map[date] = o.optString("name", "")
        }
        return map
    }

    // ===================== 校验 =====================

    /**
     * 整份校验：返回 null 表示通过，否则返回「规则号 + 说明」。
     * @param expectedYear 非空时要求块年份必须等于它（API 场景）
     */
    private fun validate(table: Table, expectedYear: Int?, source: String): String? {
        if (table.years.isEmpty()) return "R1 年份集合为空"
        for (year in table.years.keys.sorted()) {
            val t = table.years[year] ?: continue
            if (expectedYear != null && year != expectedYear) {
                return "R1 年份不匹配（请求 $expectedYear，返回 $year）"
            }
            if (t.offDays.isEmpty()) return "R1/R4 $year 无任何放假日"
            val allDates = t.offDays.keys + t.makeupWorkdays.keys
            for (d in allDates) {
                if (!Regex("\\d{4}-\\d{2}-\\d{2}").matches(d)) return "R4 日期格式非法（$d）"
                if (!d.startsWith("$year-")) return "R1 日期 $d 不在目标年份 $year 内"
                if (parseDay(d) == null) return "R4 日期无法解析（$d）"
            }
            val net = netOffDays(t)
            if (net !in 10..15) {
                return "R2 放假日净增天数=$net 不在 10~15（$year：放假日条目=${t.offDays.size} " +
                    "调休上班日=${t.makeupWorkdays.size}）"
            }
            if (t.makeupWorkdays.size !in 0..8) {
                return "R3 调休上班日=${t.makeupWorkdays.size} 不在 0~8（$year）"
            }
        }
        return null
    }

    /**
     * 「放假日总数」口径：法定节假日净增休息天数 = 放假日中落在周一~周五的天数 − 调休上班日天数。
     * 依据：现行安排下每年法定净增休息日恒为 11~13 天（2016~2024 为 11、2025 起为 13），落在 10~15；
     * 而「放假日条目数（含节日块内的周末）」真实值是 22~33 天，若直接按 10~15 校验会整份拒绝所有真实来源，
     * 校验也就失去意义，故按净增口径落地（同时阻断「只返回元旦一天」这类截断/串年份的坏数据）。
     */
    private fun netOffDays(t: YearTable): Int {
        var weekdayOff = 0
        for (d in t.offDays.keys) {
            if (!isWeekend(d)) weekdayOff++
        }
        return weekdayOff - t.makeupWorkdays.size
    }

    private fun isWeekend(date: String): Boolean {
        val cal = Calendar.getInstance(TZ)
        val ms = parseDay(date) ?: return false
        cal.timeInMillis = ms
        val dow = cal.get(Calendar.DAY_OF_WEEK)
        return dow == Calendar.SATURDAY || dow == Calendar.SUNDAY
    }

    private fun parseDay(date: String): Long? {
        return try {
            val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            fmt.timeZone = TZ
            fmt.isLenient = false
            val d = fmt.parse(date) ?: return null
            // 严格回读：拦掉 2028-02-30 这类被"顺延"的非法日期
            if (fmt.format(d) != date) return null
            d.time
        } catch (_: Exception) {
            null
        }
    }

    // ===================== 网络 =====================

    private fun httpGetText(urlStr: String, source: String): String? {
        if (!urlStr.startsWith("https://")) {
            log("$source 校验未通过：R5 只接受 https（url=$urlStr）")
            return null
        }
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Accept", "application/json,text/plain,*/*")
            }
            val code = conn.responseCode
            if (code != 200) {
                log("$source 请求失败（HTTP $code）url=$urlStr")
                return null
            }
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (e: SocketTimeoutException) {
            log(
                "$source 请求失败（超时：connect ${CONNECT_TIMEOUT_MS}ms / read ${READ_TIMEOUT_MS}ms）" +
                    "url=$urlStr err=${e.javaClass.simpleName}: ${e.message}"
            )
        } catch (e: Exception) {
            log("$source 请求失败（网络）url=$urlStr err=${e.javaClass.simpleName}: ${e.message}")
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
        return null
    }

    // ===================== 缓存 =====================

    private class CacheEntry(val table: Table, val origin: String, val fetchedAt: Long)

    private fun cacheFile(ctx: Context): File = File(ctx.filesDir, CACHE_FILE)

    private fun writeCache(ctx: Context, table: Table, origin: String) {
        try {
            val root = JSONObject()
            root.put("origin", origin)
            root.put("fetchedAt", System.currentTimeMillis())
            root.put("payload", table.toJson())
            cacheFile(ctx).writeText(root.toString(), Charsets.UTF_8)
            log("缓存已写入：${cacheFile(ctx).absolutePath} origin=$origin")
        } catch (e: Exception) {
            log("缓存写入失败：${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun readCache(ctx: Context): CacheEntry? {
        val f = cacheFile(ctx)
        if (!f.exists() || f.length() <= 0L) return null
        return try {
            val root = JSONObject(f.readText(Charsets.UTF_8))
            val origin = root.optString("origin", "unknown")
            val fetchedAt = root.optLong("fetchedAt", 0L)
            val payload = root.optJSONObject("payload")
            val table = payload?.let { parseRepoJson(it.toString()) }
            if (table == null) {
                log("命中缓存失败：缓存内容缺少 years（已忽略，继续走远程）")
                return null
            }
            val err = validate(table, expectedYear = null, source = "缓存")
            if (err != null) {
                log("缓存校验未通过：$err（已忽略该缓存）")
                return null
            }
            CacheEntry(table, origin, fetchedAt)
        } catch (e: Exception) {
            log("缓存读取失败：${e.javaClass.simpleName}: ${e.message}（已忽略）")
            null
        }
    }

    // ===================== 应用 / 日志 =====================

    private fun applyTable(ctx: Context, table: Table, origin: String) {
        val off = HashMap<String, String>()
        val makeup = HashMap<String, String>()
        for (t in table.years.values) {
            off.putAll(t.offDays)
            makeup.putAll(t.makeupWorkdays)
        }
        WorkdayCalendar.applyRemoteTable(off, makeup, table.years.keys.toSet(), origin)
        log(
            "生效来源=$origin 年份=${table.years.keys.sorted()} " +
                "放假日=${off.size}天 调休上班日=${makeup.size}天"
        )
    }

    private fun log(msg: String) {
        val line = "$PREFIX [v${BuildConfig.VERSION_NAME}] $msg"
        Log.i(TAG, line)
        try {
            val ctx = RadioApplication.instance
            val dir = RadioApplication.getLogDir(ctx)
            if (!dir.exists()) dir.mkdirs()
            val f = File(dir, LOG_FILE)
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            f.appendText("[$ts]$line\n", Charsets.UTF_8)
            FileLogUtils.rotateIfTooLarge(f)
        } catch (_: Exception) {
        }
    }

    private fun oneLine(s: String, max: Int): String =
        s.replace("\n", " ").replace("\r", " ").take(max)

    private fun fmtTime(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(ms))
}
