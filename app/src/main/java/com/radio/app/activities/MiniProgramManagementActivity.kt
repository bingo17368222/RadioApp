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
import android.widget.EditText
import android.widget.ListView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.radio.app.R
import com.radio.app.database.MiniProgram
import com.radio.app.database.RadioDatabaseHelper
import com.radio.app.utils.MiniProgramEditor
import com.radio.app.utils.MiniProgramFormat

/**
 * v3.2.126: 小节目管理页（设置 → 小节目管理）。
 * 形态对齐音频指纹管理：列表 + 搜索 + 来源筛选（全部/手动/自动），支持查看、编辑、删除。
 * 删除为软删除；返回播放页时片段徽标/入口状态由 PlayerActivity 自行刷新（onResume 重新拉取）。
 */
class MiniProgramManagementActivity : AppCompatActivity() {

    private lateinit var listView: ListView
    private lateinit var tvStats: TextView
    private lateinit var tvEmpty: TextView
    private lateinit var etSearch: EditText
    private lateinit var spSource: Spinner

    private var items: List<MiniProgram> = emptyList()
    private var selectedSource = "all"
    private val sourceKeys = arrayOf("all", "manual", "auto")
    private val sourceLabels = arrayOf("全部来源", "手动", "自动")

    private val adapter = object : BaseAdapter() {
        override fun getCount(): Int = items.size
        override fun getItem(position: Int): Any = items[position]
        override fun getItemId(position: Int): Long = items[position].id
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val v = convertView ?: layoutInflater.inflate(R.layout.item_mini_program, parent, false)
            val p = items[position]
            val title = v.findViewById<TextView>(R.id.tvMiniProgramName)
            val meta = v.findViewById<TextView>(R.id.tvMiniProgramMeta)
            val range = v.findViewById<TextView>(R.id.tvMiniProgramRange)
            title.text = p.name.ifBlank { MiniProgramFormat.autoName(p.programKey.ifBlank { p.episodeId }, p.anchor, p.startMs, p.endMs) }
            val srcCn = if (p.source == "auto") "自动" else "手动"
            val date = p.episodeDate ?: "日期未知"
            meta.text = "${p.episodeId} · ${MiniProgramFormat.anchorCn(p.anchor)} · $srcCn · $date"
            range.text = when (p.anchor) {
                "start" -> "开始 ${MiniProgramFormat.formatMs(p.startMs)}"
                "end" -> "结束 ${MiniProgramFormat.formatMs(p.endMs ?: p.startMs)}"
                else -> "${MiniProgramFormat.formatMs(p.startMs)} - ${MiniProgramFormat.formatMs(p.endMs ?: p.startMs)}"
            } + if (p.programKey.isNotBlank()) " · ${p.programKey}" else ""
            return v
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

        listView.setOnItemClickListener { _, _, position, _ ->
            val p = items.getOrNull(position) ?: return@setOnItemClickListener
            MiniProgramEditor.show(this, p) { ok, saved ->
                if (ok) {
                    com.radio.app.utils.MiniProgramLog.log(
                        this, "rename", saved.episodeId, saved.name,
                        "start=${saved.startMs} end=${saved.endMs}", "ui",
                        "id=${p.id} 已更新 原名称=${p.name}"
                    )
                    reload()
                }
            }
        }
        listView.setOnItemLongClickListener { _, _, position, _ ->
            val p = items.getOrNull(position) ?: return@setOnItemLongClickListener true
            confirmDelete(p)
            true
        }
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
                adapter.notifyDataSetChanged()
                tvStats.text = "共 $total 条 · 当前筛选 ${list.size} 条"
                tvEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            }
        }.start()
    }
}
