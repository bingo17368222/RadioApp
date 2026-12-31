package com.radio.app.activities

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.radio.app.R
import com.radio.app.database.MiniProgram
import com.radio.app.database.RadioDatabaseHelper
import com.radio.app.utils.MiniProgramDedup
import com.radio.app.utils.MiniProgramEditor
import com.radio.app.utils.MiniProgramFormat

/**
 * v3.2.126: 小节目管理页（设置 → 小节目管理）。
 * 形态对齐音频指纹管理：列表 + 搜索 + 来源筛选（全部/手动/自动），支持查看、编辑、删除。
 * 删除为软删除；返回播放页时片段徽标/入口状态由 PlayerActivity 自行刷新（onResume 重新拉取）。
 *
 * v3.2.129: 新增「按内容折叠」视图（顶部开关，默认关闭，状态持久化）：
 *  - 关闭：一行一条播出实例，与旧版完全一致；
 *  - 打开：按 dedup_group 归并，同组多条实例合成一行（内容名称/组号/播出次数/最早最晚日期/起止聚合），
 *    点组行展开逐条实例，实例仍可单独编辑（点）/删除（长按），删除后次数与日期范围随 reload 更新；
 *  - dedup_group 为空串的记录不参与归并，各占一行且外观不变；
 *  - 归并基于"当前筛选结果"（搜索/来源筛选先在实例层过滤），因此搜索命中组内任一实例即可带出整组。
 */
class MiniProgramManagementActivity : AppCompatActivity() {

    private lateinit var listView: ListView
    private lateinit var tvStats: TextView
    private lateinit var tvEmpty: TextView
    private lateinit var etSearch: EditText
    private lateinit var spSource: Spinner
    private lateinit var btnCheckDuplicates: Button
    private lateinit var switchCollapse: Switch

    /** 当前筛选（搜索 + 来源）后的播出实例，两种视图共用同一份数据 */
    private var items: List<MiniProgram> = emptyList()
    /** 当前列表行模型：折叠关闭时全是 Single；打开时是 Header/Member/Single 的混合 */
    private var rows: List<Row> = emptyList()
    private var totalCount = 0
    private var collapseByGroup = false
    /** 展开状态只在页面存活期内保留（开关状态才持久化） */
    private val expandedGroups = mutableSetOf<String>()
    private var selectedSource = "all"
    private val sourceKeys = arrayOf("all", "manual", "auto")
    private val sourceLabels = arrayOf("全部来源", "手动", "自动")

    /** 设置项沿用项目统一的 radio_app_settings 库；该键由本页独占，避免与 AppSettings 全量 save() 互相覆盖 */
    private val settingsPrefs by lazy { getSharedPreferences("radio_app_settings", MODE_PRIVATE) }

    private sealed class Row {
        /** 未折叠的单条实例，或 dedup_group 为空串的记录（外观与旧版一致） */
        data class Single(val p: MiniProgram) : Row()
        /** 折叠后的一条内容组行 */
        data class Header(val group: String, val instances: List<MiniProgram>, val expanded: Boolean) : Row()
        /** 展开后的组内单条实例 */
        data class Member(val p: MiniProgram) : Row()
    }

    private val adapter = object : BaseAdapter() {
        override fun getCount(): Int = rows.size
        override fun getItem(position: Int): Any = rows[position]
        override fun getItemViewType(position: Int): Int = when (rows[position]) {
            is Row.Single -> 0
            is Row.Header -> 1
            is Row.Member -> 2
        }
        override fun getViewTypeCount(): Int = 3
        override fun getItemId(position: Int): Long = when (val r = rows[position]) {
            is Row.Single -> r.p.id
            is Row.Member -> r.p.id
            is Row.Header -> 0L
        }
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View =
            when (val r = rows[position]) {
                is Row.Single -> bindInstance(r.p, convertView, parent)
                is Row.Header -> bindGroupHeader(r, convertView, parent)
                is Row.Member -> bindGroupMember(r.p, convertView, parent)
            }
    }

    /** 单条实例行：与 v3.2.128 完全一致（含「组 mg-xxx」尾巴） */
    private fun bindInstance(p: MiniProgram, convertView: View?, parent: ViewGroup?): View {
        val v = convertView ?: layoutInflater.inflate(R.layout.item_mini_program, parent, false)
        val title = v.findViewById<TextView>(R.id.tvMiniProgramName)
        val meta = v.findViewById<TextView>(R.id.tvMiniProgramMeta)
        val range = v.findViewById<TextView>(R.id.tvMiniProgramRange)
        title.text = p.name.ifBlank { MiniProgramFormat.autoName(p.programKey.ifBlank { p.episodeId }, p.anchor, p.startMs, p.endMs) }
        val srcCn = if (p.source == "auto") "自动" else "手动"
        val date = p.episodeDate ?: "日期未知"
        val group = if (p.dedupGroup.isNotBlank()) " · 组 ${p.dedupGroup}" else ""
        meta.text = "${p.episodeId} · ${MiniProgramFormat.anchorCn(p.anchor)} · $srcCn · $date$group"
        range.text = when (p.anchor) {
            "start" -> "开始 ${MiniProgramFormat.formatMs(p.startMs)}"
            "end" -> "结束 ${MiniProgramFormat.formatMs(p.endMs ?: p.startMs)}"
            else -> "${MiniProgramFormat.formatMs(p.startMs)} - ${MiniProgramFormat.formatMs(p.endMs ?: p.startMs)}"
        } + if (p.programKey.isNotBlank()) " · ${p.programKey}" else ""
        return v
    }

    /** 折叠组行：内容名称 + 播出次数 + 组号 + 最早/最晚日期 + 起止聚合 */
    private fun bindGroupHeader(row: Row.Header, convertView: View?, parent: ViewGroup?): View {
        val v = convertView ?: layoutInflater.inflate(R.layout.item_mini_program_group, parent, false)
        val bucket = row.instances
        v.findViewById<TextView>(R.id.tvGroupName).text = groupTitle(bucket)
        v.findViewById<TextView>(R.id.tvGroupCount).text = "播出 ${bucket.size} 次"
        v.findViewById<TextView>(R.id.tvGroupId).text = "组 ${row.group}"
        v.findViewById<TextView>(R.id.tvGroupDates).text = "播出日期 ${dateSummary(bucket)}"
        v.findViewById<TextView>(R.id.tvGroupRange).text = timeSummary(bucket)
        v.findViewById<TextView>(R.id.tvGroupToggle).text =
            if (row.expanded) "▾ 点击收起（实例：点编辑 · 长按删除）"
            else "▸ 点击展开 ${bucket.size} 条播出实例"
        return v
    }

    /** 组内单条实例行：节目名、播出日期、档位、起止毫秒、来源 */
    private fun bindGroupMember(p: MiniProgram, convertView: View?, parent: ViewGroup?): View {
        val v = convertView ?: layoutInflater.inflate(R.layout.item_mini_program_group_member, parent, false)
        val name = p.name.ifBlank { MiniProgramFormat.autoName(p.programKey.ifBlank { p.episodeId }, p.anchor, p.startMs, p.endMs) }
        v.findViewById<TextView>(R.id.tvMemberName).text = "↳ $name · ${p.episodeId}"
        val date = p.episodeDate?.takeIf { it.isNotBlank() } ?: "日期未知"
        val slot = p.slot.ifBlank { "未记" }
        val srcCn = if (p.source == "auto") "自动" else "手动"
        v.findViewById<TextView>(R.id.tvMemberMeta).text = "播出日期 $date · 档位 $slot · 来源 $srcCn"
        val end = p.endMs
        v.findViewById<TextView>(R.id.tvMemberRange).text = if (end == null) {
            "起 ${p.startMs} ms（${MiniProgramFormat.formatMs(p.startMs)}）· 止 未记"
        } else {
            "起 ${p.startMs} ms（${MiniProgramFormat.formatMs(p.startMs)}）· 止 $end ms（${MiniProgramFormat.formatMs(end)}）"
        }
        return v
    }

    /** 组标题：取组内第一条非空名称；组内名称不只一种时补一句提示 */
    private fun groupTitle(bucket: List<MiniProgram>): String {
        val main = bucket.firstOrNull { it.name.isNotBlank() } ?: bucket.first()
        val base = main.name.ifBlank {
            MiniProgramFormat.autoName(main.programKey.ifBlank { main.episodeId }, main.anchor, main.startMs, main.endMs)
        }
        val kinds = bucket.map { it.name.trim() }.filter { it.isNotBlank() }.distinct().size
        return if (kinds > 1) "$base 等 $kinds 种名称" else base
    }

    /** 日期聚合：最早 ~ 最晚（全同则只显示一个）；缺日期的条数单独提示 */
    private fun dateSummary(bucket: List<MiniProgram>): String {
        val known = bucket.mapNotNull { it.episodeDate?.takeIf { d -> d.isNotBlank() } }.sorted()
        val missing = bucket.size - known.size
        val base = when {
            known.isEmpty() -> "未知"
            known.first() == known.last() -> known.first()
            else -> "${known.first()} ~ ${known.last()}"
        }
        return if (missing > 0) "$base（含 $missing 条日期未知）" else base
    }

    /** 起止聚合：各次起止完全一致时直给；否则给"最早起 / 最晚止"并标明不一致 */
    private fun timeSummary(bucket: List<MiniProgram>): String {
        val pairs = bucket.map { it.startMs to (it.endMs ?: it.startMs) }
        val distinct = pairs.distinct()
        return if (distinct.size == 1) {
            "起止 ${MiniProgramFormat.formatMs(pairs.first().first)} - ${MiniProgramFormat.formatMs(pairs.first().second)}（各次一致）"
        } else {
            val minStart = pairs.minOf { it.first }
            val maxEnd = pairs.maxOf { it.second }
            "起止不一致（${distinct.size} 种）：最早起 ${MiniProgramFormat.formatMs(minStart)} · 最晚止 ${MiniProgramFormat.formatMs(maxEnd)}"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_mini_program_management)
        supportActionBar?.title = "小节目管理"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        listView = findViewById(R.id.listMiniPrograms)
        tvStats = findViewById(R.id.tvMiniProgramStats)
        tvEmpty = findViewById(R.id.tvMiniProgramEmpty)
        etSearch = findViewById(R.id.etMiniProgramSearch)
        spSource = findViewById(R.id.spMiniProgramSource)
        btnCheckDuplicates = findViewById(R.id.btnCheckDuplicates)
        switchCollapse = findViewById(R.id.switchMiniProgramCollapse)

        listView.adapter = adapter
        spSource.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, sourceLabels).also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        spSource.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                selectedSource = sourceKeys[position]
                reload()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { reload() }
        })

        // v3.2.129: 开关状态持久化（默认关闭）；先设初值再挂监听，避免进页面就触发一次多余 reload
        collapseByGroup = settingsPrefs.getBoolean(KEY_COLLAPSE_BY_GROUP, false)
        switchCollapse.isChecked = collapseByGroup
        switchCollapse.setOnCheckedChangeListener { _, checked ->
            if (collapseByGroup == checked) return@setOnCheckedChangeListener
            collapseByGroup = checked
            settingsPrefs.edit().putBoolean(KEY_COLLAPSE_BY_GROUP, checked).apply()
            rebuildRows()
            adapter.notifyDataSetChanged()
            updateStats()
            tvEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        }

        listView.setOnItemClickListener { _, _, position, _ ->
            when (val row = rows.getOrNull(position)) {
                is Row.Header -> toggleGroup(row.group)
                is Row.Single -> openEditor(row.p)
                is Row.Member -> openEditor(row.p)
                null -> {}
            }
        }
        listView.setOnItemLongClickListener { _, _, position, _ ->
            when (val row = rows.getOrNull(position)) {
                is Row.Single -> { confirmDelete(row.p); true }
                is Row.Member -> { confirmDelete(row.p); true }
                else -> false
            }
        }

        // v3.2.128: 手动触发"重复完整小节目"检查（跨全部完整小节目比指纹，结果与清理数量直接给出）
        btnCheckDuplicates.setOnClickListener { runDedupCheck() }
    }

    private fun toggleGroup(group: String) {
        if (!expandedGroups.remove(group)) expandedGroups.add(group)
        rebuildRows()
        adapter.notifyDataSetChanged()
        updateStats()
    }

    private fun openEditor(p: MiniProgram) {
        MiniProgramEditor.show(this, p) { ok, saved ->
            if (ok) {
                com.radio.app.utils.MiniProgramLog.log(
                    this, "rename", saved.episodeId, saved.name,
                    "start=${saved.startMs} end=${saved.endMs}", "ui",
                    "id=${p.id} 已更新 原名称=${p.name}"
                )
                reload()
                // v3.2.128: 完整小节目改完起止等于重新写入小节目库，后台再过一次重复检查
                if (saved.anchor == "both" && saved.endMs != null && saved.endMs > saved.startMs) {
                    Thread {
                        try { MiniProgramDedup.run(this, "ui-edit") } catch (_: Throwable) {}
                        runOnUiThread { if (!isFinishing && !isDestroyed) reload() }
                    }.start()
                }
            }
        }
    }

    private fun runDedupCheck() {
        btnCheckDuplicates.isEnabled = false
        tvStats.text = "正在检查重复…（后台比对指纹，不影响使用）"
        Thread {
            val stats = try {
                MiniProgramDedup.run(this, "ui")
            } catch (e: Throwable) {
                android.util.Log.w("MiniProgramManagement", "dedup failed: ${e.message}")
                null
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                btnCheckDuplicates.isEnabled = true
                if (stats == null) {
                    Toast.makeText(this, "重复检查失败，详见 miniprogram.log", Toast.LENGTH_LONG).show()
                } else if (stats.instanceDuplicates == 0 && stats.fingerprintsMerged == 0) {
                    Toast.makeText(this, "未发现重复：${stats.withFingerprint} 条可比对、${stats.comparedPairs} 对均已确认", Toast.LENGTH_LONG).show()
                } else {
                    AlertDialog.Builder(this)
                        .setTitle("重复检查完成")
                        .setMessage(
                            "同次播出重复软删：${stats.instanceDuplicates} 条\n" +
                                "合并金指纹：${stats.fingerprintsMerged} 条（改关联小节目 ${stats.repointedRecords} 条）\n" +
                                "内容组：${stats.groups} 个（跨节目/跨日期播出实例 ${stats.broadcastInstances} 条，保留不删）\n" +
                                "比对 ${stats.comparedPairs} 对，用时 ${stats.elapsedMs}ms"
                        )
                        .setPositiveButton("知道了", null)
                        .show()
                }
                reload()
            }
        }.start()
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) { finish(); return true }
        return super.onOptionsItemSelected(item)
    }

    private fun confirmDelete(p: MiniProgram) {
        AlertDialog.Builder(this)
            .setTitle("删除小节目")
            .setMessage("将删除「${p.name}」。只做软删除，不影响分段与播放。")
            .setPositiveButton("删除") { _, _ ->
                Thread {
                    val ok = RadioDatabaseHelper.getInstance(this).softDeleteMiniProgram(p.id)
                    com.radio.app.utils.MiniProgramLog.log(
                        this, "delete", p.episodeId, p.name,
                        "start=${p.startMs} end=${p.endMs}", "ui",
                        if (ok) "id=${p.id} 软删除成功" else "id=${p.id} 删除失败"
                    )
                    runOnUiThread {
                        Toast.makeText(this, if (ok) "已删除" else "删除失败", Toast.LENGTH_SHORT).show()
                        if (ok) reload()
                    }
                }.start()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun reload() {
        val keyword = etSearch.text?.toString()?.trim() ?: ""
        val source = selectedSource
        Thread {
            val db = RadioDatabaseHelper.getInstance(this)
            val list = db.searchMiniPrograms(keyword, source)
            val total = db.countMiniPrograms()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                items = list
                totalCount = total
                rebuildRows()
                adapter.notifyDataSetChanged()
                updateStats()
                tvEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
            }
        }.start()
    }

    /**
     * 依据当前 items 重算行模型。
     * 折叠关闭：一条实例一行（顺序即查询顺序，与旧版一致）。
     * 折叠打开：按 dedup_group 归并，行顺序按各组/单条在查询结果中首次出现的顺序，
     * 空组号记录仍各占一行，因此搜索/来源筛选的语义不变。
     */
    private fun rebuildRows() {
        if (!collapseByGroup) {
            rows = items.map { Row.Single(it) }
            return
        }
        val orderKeys = mutableListOf<String>()
        val buckets = LinkedHashMap<String, MutableList<MiniProgram>>()
        for (p in items) {
            val g = p.dedupGroup
            if (g.isBlank()) {
                orderKeys += "i:${p.id}"
            } else {
                val b = buckets[g]
                if (b == null) {
                    buckets[g] = mutableListOf(p)
                    orderKeys += "g:$g"
                } else {
                    b += p
                }
            }
        }
        // 组被删空或重建后不再存在时，顺手清掉过期的展开状态
        expandedGroups.retainAll(buckets.keys)
        val byId = items.associateBy { it.id }
        val out = mutableListOf<Row>()
        for (key in orderKeys) {
            if (key.startsWith("i:")) {
                val id = key.removePrefix("i:").toLongOrNull()
                byId[id]?.takeIf { it.dedupGroup.isBlank() }?.let { out += Row.Single(it) }
            } else {
                val g = key.removePrefix("g:")
                val bucket = buckets[g] ?: continue
                val expanded = expandedGroups.contains(g)
                out += Row.Header(g, bucket.toList(), expanded)
                if (expanded) bucket.forEach { out += Row.Member(it) }
            }
        }
        rows = out
    }

    private fun updateStats() {
        tvStats.text = if (!collapseByGroup) {
            "共 $totalCount 条 · 当前筛选 ${items.size} 条"
        } else {
            val groups = rows.count { it is Row.Header }
            "共 $totalCount 条 · 当前筛选 ${items.size} 条 · 归并 $groups 组（${rows.size} 行）"
        }
    }

    companion object {
        /** v3.2.129: 「按内容折叠」开关的持久化键（radio_app_settings） */
        private const val KEY_COLLAPSE_BY_GROUP = "mini_program_collapse_by_group"
    }
}
